//! Общее ядро: HTTP-клиент, ключи сервисов, кэш ссылок на поток.
//! Команды интерфейса и локальный аудио-сервер ходят в сервисы только через него.

use crate::cred_sync::{commit as commit_credentials, Session as SyncSession};
use crate::providers::registry::{by_key, parse_ref, split_ref, RefKind, ServiceId, ServiceInfo, REGISTRY};
use crate::providers::{
  soundcloud, spotify, yandex, youtube, Account, Album, AlbumPage, Artist, ArtistPage, ArtistTrack, SearchResults, ServicePlaylist, Source, Track,
};
use crate::providers::unplayable::{preview_of, reason_of, unavailable, Reason, Unplayable};
use crate::secrets;
use anyhow::{anyhow, bail, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};
use tokio::sync::RwLock;

pub(crate) mod artist_header;
pub mod backfill;
pub mod fallback;
pub mod import;
pub mod priority;
pub mod share;
mod edition_route;
mod local;
mod provider;
mod starter;
mod sc;
mod sc_repair;
pub use sc_repair::Silent as ScSilent;
mod sp;
mod ym;
mod ym_lifecycle;
mod yt;
pub use provider::{AnyProvider, Provider};

/// Ссылки SoundCloud и Яндекса живут минуты — держим чуть меньше, при 403 берём заново.
const STREAM_TTL: Duration = Duration::from_secs(240);
const SC_PRIVATE_ACCESS: &str = "SoundCloud: для этого трека нужен личный вход";
const SC_GUEST_ACCESS: &str = "SoundCloud: трек недоступен без входа";
const YM_CHANGED: &str = "Сессия сменилась — повтори";

/// Что нашлось по ссылке из строки поиска.
#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum LinkItem {
  Track { track: Track },
  Album { album: Album },
  Artist { artist: Artist },
  Playlist { playlist: ServicePlaylist },
  /// Плейлист или альбом, который можно только перенести с подбором пар (Apple Music).
  Import { head: import::ImportHead },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Stored<C> {
  pub creds: C,
  pub account: Account,
  #[serde(default)]
  pub reauth_required: bool,
}

#[derive(Debug, Clone, Serialize, Default)]
pub struct ServiceStatus {
  pub connected: bool,
  pub reauth_required: bool,
  pub name: Option<String>,
  pub avatar_url: Option<String>,
  /// Платная подписка сервиса (Яндекс Плюс); None — сервис не говорит.
  pub premium: Option<bool>,
  /// Страница профиля на сайте сервиса; None — сервис адрес не отдал.
  pub profile_url: Option<String>,
}

/// Итог «Проверить сервисы» по одному сервису: `service` — ключ реестра (`soundcloud`, `yandex`…).
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct ServiceCheck {
  pub service: &'static str,
  pub ok: bool,
  pub ms: u64,
  pub error: Option<String>,
  /// Не прошёл сертификат — интерфейс подсказывает про VPN / антивирус (`tls.rs`, PACK_1 §3).
  pub cert: bool,
  /// Шаг «поток» (FIXES Э5в §3 п. 4): ссылка на поток первого найденного трека. None — не проверяли (поиск упал,
  /// пусто или сервис сам не играет); false — поиск жив, а поток нет, текст — в `error`.
  pub stream: Option<bool>,
}

/// Сколько треков поиска пробует шаг «поток»: отрывок или трек без прав — не сбой сервиса, берём следующий.
const CHECK_STREAM_TRIES: u32 = 3;

/// Итог проверки сервиса по двум шагам: ошибка поиска, иначе ошибка потока (`stream` — шаг потока: None — не было).
/// Правила — как iPhone `ServiceChecker.verdict` (`Core/Services/ServiceCheck.swift`).
fn check_verdict(search: Option<String>, stream: Option<Result<(), String>>) -> (bool, Option<String>, Option<bool>) {
  match (search, stream) {
    (Some(e), _) => (false, Some(e), None),
    (None, Some(Err(e))) => (false, Some(e), Some(false)),
    (None, Some(Ok(()))) => (true, None, Some(true)),
    (None, None) => (true, None, None),
  }
}

/// Ошибка убранного сервиса (VK, решение владельца 2026-11-25): «недоступен», чтобы резерв нашёл трек в другом.
fn retired(id: ServiceId) -> anyhow::Error {
  unavailable(format!("{} убрана из Sonar", crate::providers::registry::info(id).name))
}

/// Проверка сервиса — обычный поиск этой строки.
const CHECK_QUERY: &str = "music";
const CHECK_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Debug, Clone, Serialize, Default)]
pub struct ServicesStatus {
  pub soundcloud: ServiceStatus,
  pub yandex: ServiceStatus,
  pub youtube: ServiceStatus,
  pub spotify: ServiceStatus,
}

/// Сервис из реестра и состояние его подключения (команда `services_list`).
#[derive(Debug, Serialize)]
pub struct ServiceEntry {
  #[serde(flatten)]
  pub info: &'static ServiceInfo,
  pub connected: bool,
  pub reauth_required: bool,
  pub account_name: Option<String>,
  pub avatar_url: Option<String>,
  pub premium: Option<bool>,
}

/// Плейлист сервиса с треками.
#[derive(Debug, Clone, Serialize)]
pub struct PlaylistPage {
  pub playlist: ServicePlaylist,
  pub tracks: Vec<Track>,
}

pub struct Core {
  /// Клиент в сети (с пулом keep-alive); снаружи — только через `http()`.
  live: reqwest::Client,
  /// Клиент офлайна: без пула, каждое соединение — через ворота `net` (они откажут).
  dead: reqwest::Client,
  sc: RwLock<Option<Stored<soundcloud::Creds>>>,
  ym: RwLock<Option<Stored<yandex::Creds>>>,
  ym_lifecycle: ym_lifecycle::Lifecycle,
  ym_edition_lookup: Mutex<yandex::EditionLookup>,
  ym_edition_routes: Mutex<edition_route::EditionRoutes>,
  /// Cookie входа YouTube Music (каталог и поток работают и без него).
  yt: RwLock<Option<Stored<youtube::Creds>>>,
  /// `visitorData` гостя YouTube Music для `player` — одна на сессию.
  yt_visitor: RwLock<Option<String>>,
  sp: RwLock<Option<Stored<spotify::Creds>>>,
  /// Токен веб-плеера Spotify (живёт около часа) — общий для всех запросов.
  sp_token: tokio::sync::Mutex<Option<spotify::WebToken>>,
  /// Шифр TOTP для токена Spotify (`updates/spotify-totp.json`).
  sp_totp: spotify::TotpStore,
  /// Сырой JSON треков SoundCloud из поиска — в нём `transcodings` для потока.
  sc_raw: Mutex<HashMap<String, Value>>,
  /// Публичный client_id с soundcloud.com — когда своих ключей нет (поиск и открытые треки).
  sc_auto: RwLock<Option<String>>,
  sc_public_retry: tokio::sync::Mutex<Option<Instant>>,
  /// Тихий вход SoundCloud (скрытое окно, `login::soundcloud_silent`) и плашка «Войди заново» —
  /// ставит `lib.rs`, у ядра нет окна (services/sc_repair.rs).
  pub sc_hooks: std::sync::OnceLock<ScHooks>,
  /// Чинится один запрос за раз: остальные 401 ждут и берут уже новые ключи.
  sc_repair: tokio::sync::Mutex<()>,
  /// Починить не вышло — до нового входа плашку не повторяем и окно не открываем.
  sc_stale: AtomicBool,
  sc_epoch: AtomicU64,
  /// Отказы токена подряд, которые не починились (плашка — со второго, PACK_3 §2.4).
  sc_retry_at: Mutex<Option<Instant>>,
  sc_profile_verified_at: Mutex<Option<Instant>>,
  streams: Mutex<HashMap<String, (Source, Instant)>>,
  /// Для тестов: чем сервис отвечает по этому ref (`true` — только отрывок).
  #[cfg(test)]
  own_stub: Mutex<HashMap<String, (Source, bool)>>,
  /// Трек SoundCloud играть с Яндекса, если там есть тот же (`audio.sc_via_yandex`) — через резерв.
  pub sc_via_yandex: AtomicBool,
  /// Резервный сервис: порядок, найденные пары, что играет вместо чего (services/fallback.rs).
  pub fallback: fallback::Fallback,
  /// Локальные файлы: ref → путь (Хранилище → «Папки с музыкой»).
  pub local: crate::local::Index,
}

/// Тихий вход SoundCloud: на вход — прежний `oauth_token`, на выход — новый или None.
pub type ScRelogin = Box<dyn Fn(Option<String>) -> futures_util::future::BoxFuture<'static, sc_repair::Silent> + Send + Sync>;

/// Вход SoundCloud с сервера Sonar (`GET /services/credentials`) — шаг починки перед плашкой (IOS_COMPACT Э9).
pub type ScServer = Box<dyn Fn() -> futures_util::future::BoxFuture<'static, Result<Option<soundcloud::Creds>>> + Send + Sync>;

pub struct ScHooks {
  pub relogin: ScRelogin,
  /// Показать плашку «Войди в SoundCloud заново».
  pub notice: Box<dyn Fn() + Send + Sync>,
  pub server: ScServer,
}

fn status<C>(s: &Option<Stored<C>>) -> ServiceStatus {
  match s {
    Some(s) => ServiceStatus {
      connected: true,
      reauth_required: s.reauth_required,
      name: s.account.name.clone(),
      avatar_url: s.account.avatar_url.clone(),
      premium: s.account.premium,
      profile_url: s.account.profile_url.clone(),
    },
    None => ServiceStatus::default(),
  }
}

/// Reject the preview payload rather than returning a playable URL.
fn yandex_preview_unavailable() -> anyhow::Error {
  unavailable("Яндекс Музыка: полный трек недоступен")
}

impl Core {
  /// HTTP-клиент Sonar. В офлайне — клиент без пула: старое keep-alive соединение не переиспользуется,
  /// а новое не пускают ворота `net` (`docs/OFFLINE.md` §5.2).
  pub fn http(&self) -> &reqwest::Client {
    if crate::offline::is_on() { &self.dead } else { &self.live }
  }

  /// Клиент для сервера Sonar — всегда без пула: из России соединение с зарубежным хостингом замерзает после ~16 КБ
  /// (2026-12), а замёрзшее keep-alive соединение тянуло за собой все следующие запросы синка. Новое соединение на
  /// каждый запрос дороже на рукопожатие, зато один обрыв ломает один запрос. Ворота офлайна те же.
  pub fn sonar(&self) -> &reqwest::Client {
    &self.dead
  }

  pub fn new() -> Self {
    let sc: Option<Stored<soundcloud::Creds>> = secrets::load(ServiceId::Sc.key());
    let stale = sc.as_ref().is_some_and(|s| s.reauth_required && s.creds.oauth_token.as_deref().is_some_and(|t| !t.is_empty()));
    Self {
      live: crate::net::client(false),
      dead: crate::net::client(true),
      sc: RwLock::new(sc),
      ym: RwLock::new(secrets::load(ServiceId::Ym.key())),
      ym_lifecycle: ym_lifecycle::Lifecycle::default(),
      ym_edition_lookup: Mutex::default(),
      ym_edition_routes: Mutex::default(),
      yt: RwLock::new(secrets::load(ServiceId::Yt.key())),
      yt_visitor: RwLock::new(None),
      sp: RwLock::new(secrets::load(ServiceId::Sp.key())),
      sp_token: tokio::sync::Mutex::new(None),
      sp_totp: spotify::TotpStore::default(),
      sc_raw: Mutex::new(HashMap::new()),
      sc_auto: RwLock::new(None),
      sc_public_retry: tokio::sync::Mutex::new(None),
      sc_hooks: std::sync::OnceLock::new(),
      sc_repair: tokio::sync::Mutex::new(()),
      sc_stale: AtomicBool::new(stale),
      sc_epoch: AtomicU64::new(0),
      sc_retry_at: Mutex::new(None),
      sc_profile_verified_at: Mutex::new(None),
      streams: Mutex::new(HashMap::new()),
      #[cfg(test)]
      own_stub: Mutex::default(),
      // по умолчанию выключено (решение владельца 2026-11-17): на Яндексе треки бывают заблюрены
      sc_via_yandex: AtomicBool::new(false),
      fallback: fallback::Fallback::default(),
      local: crate::local::Index::default(),
    }
  }

  /// Ключи SoundCloud: свои из «Сервисов», иначе публичный client_id с сайта.
  /// Второе значение — true, если ключи публичные (их можно взять заново при 401/403).
  /// `renew` — выбросить старый публичный client_id и найти свежий.
  async fn sc_creds(&self, renew: bool) -> Result<(soundcloud::Creds, bool)> {
    if let Some(s) = self.sc.read().await.as_ref() {
      return Ok((s.creds.clone(), false));
    }
    self.sc_public_creds(renew).await.map(|c| (c, true))
  }

  async fn sc_public_creds(&self, renew: bool) -> Result<soundcloud::Creds> {
    let saved = self.sc.read().await.as_ref().map(|s| s.creds.client_id.clone());
    let mut auto = self.sc_auto.write().await;
    if !renew {
      if let Some(id) = auto.clone().or(saved) {
        return Ok(soundcloud::Creds { client_id: id, oauth_token: None });
      }
    }
    let id = soundcloud::public_client_id(&self.http()).await?;
    *auto = Some(id.clone());
    Ok(soundcloud::Creds { client_id: id, oauth_token: None })
  }

  async fn sc_search(&self, creds: &soundcloud::Creds, q: &str, limit: u32) -> Result<Vec<(Track, Value)>> {
    soundcloud::SoundCloud { http: &self.http(), creds }.search(q, limit).await
  }

  // Every mode uses its own fresh provider metadata and authorization from the same
  // request context. No account-scoped cached JSON or URL crosses to anonymous playback.
  async fn sc_stream(&self, creds: &soundcloud::Creds, id: &str) -> Result<Source> {
    let sc = soundcloud::SoundCloud { http: &self.http(), creds };
    let json = sc.track_json(id).await?;
    check_sc_track(&json, id, creds.oauth_token.is_some())?;
    let src = sc.stream(&json).await?;
    if soundcloud::is_snippet(&json) {
      return Err(Unplayable::preview("SoundCloud: доступен только отрывок", src).into());
    }
    Ok(src)
  }

  /// Для тестов: ядро с ключами SoundCloud, без Диспетчера учётных данных.
  #[cfg(test)]
  pub fn with_soundcloud(creds: soundcloud::Creds) -> Self {
    let core = Self::new_empty();
    *core.sc.try_write().unwrap() = Some(Stored { creds, account: Account::default(), reauth_required: false });
    core
  }

  /// Для тестов: ответ сервиса по этому ref без сети; `preview` — только отрывок.
  #[cfg(test)]
  pub fn stub_own(&self, track_ref: &str, src: Source, preview: bool) {
    self.own_stub.lock().unwrap().insert(track_ref.to_owned(), (src, preview));
  }

  /// Для тестов других модулей: пустое ядро без keyring.
  #[cfg(test)]
  pub fn new_empty_for_tests() -> Self {
    Self::new_empty()
  }

  #[cfg(test)]
  fn new_empty() -> Self {
    Self {
      live: crate::net::client(false),
      dead: crate::net::client(true),
      sc: RwLock::new(None),
      ym: RwLock::new(None),
      ym_lifecycle: ym_lifecycle::Lifecycle::default(),
      ym_edition_lookup: Mutex::default(),
      ym_edition_routes: Mutex::default(),
      yt: RwLock::new(None),
      yt_visitor: RwLock::new(None),
      sp: RwLock::new(None),
      sp_token: tokio::sync::Mutex::new(None),
      sp_totp: spotify::TotpStore::default(),
      sc_raw: Mutex::new(HashMap::new()),
      sc_auto: RwLock::new(None),
      sc_public_retry: tokio::sync::Mutex::new(None),
      sc_hooks: std::sync::OnceLock::new(),
      sc_repair: tokio::sync::Mutex::new(()),
      sc_stale: AtomicBool::new(false),
      sc_epoch: AtomicU64::new(0),
      sc_retry_at: Mutex::new(None),
      sc_profile_verified_at: Mutex::new(None),
      streams: Mutex::new(HashMap::new()),
      #[cfg(test)]
      own_stub: Mutex::default(),
      sc_via_yandex: AtomicBool::new(false),
      fallback: fallback::Fallback::default(),
      local: crate::local::Index::default(),
    }
  }

  /// Аккаунты, сохранённые до поля `profile_url`, дочитываем один раз за запуск: у каждого подключённого
  /// сервиса без ссылки профиль спрашивается заново (все сразу, не дольше 8 с), найденная ссылка идёт
  /// в keyring. Сервис ссылку не отдал — остаётся None, повторно не спрашиваем. Офлайн — ничего не трогаем.
  pub async fn fill_profile_links(&self) {
    static TRIED: AtomicBool = AtomicBool::new(false);
    if crate::offline::is_on() || TRIED.swap(true, Ordering::Relaxed) {
      return;
    }
    async fn keep<C: Serialize + Clone>(slot: &RwLock<Option<Stored<C>>>, id: ServiceId, found: Option<String>) {
      let Some(url) = found else { return };
      let mut w = slot.write().await;
      let Some(s) = w.as_mut() else { return };
      s.account.profile_url = Some(url);
      if let Err(e) = secrets::save(id.key(), &*s) {
        log::warn!("профиль {}: ссылка не сохранилась: {e}", id.key());
      }
    }
    let lack = |a: &Account| a.profile_url.is_none();
    async fn wait(f: impl std::future::Future<Output = Result<Account>>) -> Option<Account> {
      tokio::time::timeout(Duration::from_secs(8), f).await.ok().and_then(|r| r.ok())
    }
    let http = self.http();
    let sc = self.sc.read().await.clone().filter(|s| lack(&s.account) && s.creds.oauth_token.as_deref().is_some_and(|t| !t.is_empty()));
    let (ym, ym_epoch) = {
      let slot = self.ym.read().await;
      (slot.clone().filter(|s| lack(&s.account)), self.ym_generation())
    };
    let yt = self.yt.read().await.clone().filter(|s| lack(&s.account));
    let sp = self.sp.read().await.clone().filter(|s| lack(&s.account));
    futures_util::join!(
      async {
        if let Some(s) = &sc {
          let a = wait(soundcloud::SoundCloud { http, creds: &s.creds }.account()).await;
          keep(&self.sc, ServiceId::Sc, a.and_then(|a| a.profile_url)).await;
        }
      },
      async {
        if let Some(s) = &ym {
          let a = wait(yandex::Yandex { http, creds: &s.creds }.account()).await;
          if let Some(url) = a.and_then(|a| a.profile_url) {
            let mut slot = self.ym.write().await;
            if self.ym_generation() == ym_epoch && let Some(current) = slot.as_mut() {
              current.account.profile_url = Some(url);
              if let Err(e) = secrets::save(ServiceId::Ym.key(), current) {
                log::warn!("профиль yandex: ссылка не сохранилась: {e}");
              }
            }
          }
        }
      },
      async {
        if let Some(s) = &yt {
          let a = wait(youtube::YouTube { http, creds: Some(&s.creds) }.account()).await;
          keep(&self.yt, ServiceId::Yt, a.and_then(|a| a.profile_url)).await;
        }
      },
      async {
        if let Some(s) = &sp {
          let a = wait(spotify::Spotify { http, creds: &s.creds, secret: &self.sp_totp, cache: &self.sp_token }.account()).await;
          keep(&self.sp, ServiceId::Sp, a.and_then(|a| a.profile_url)).await;
        }
      },
    );
  }

  pub async fn status(&self) -> ServicesStatus {
    ServicesStatus {
      soundcloud: {
        let mut st = status(&*self.sc.read().await);
        st.reauth_required = st.connected && self.sc_stale.load(Ordering::Acquire);
        st
      },
      yandex: status(&*self.ym.read().await),
      youtube: status(&*self.yt.read().await),
      spotify: status(&*self.sp.read().await),
    }
  }

  /// «Проверить сервисы»: у каждого подключённого — настоящий поиск на одну строку (ключ, сеть и сам
  /// сервис разом), потом свежая ссылка на поток первого найденного трека (без скачивания — API может быть жив,
  /// а поток нет), все параллельно, не дольше `CHECK_TIMEOUT` на сервис. Не подключённые не трогаем.
  pub async fn check_services(&self) -> Vec<ServiceCheck> {
    let st = self.status().await;
    let connected = |id: ServiceId| match id {
      ServiceId::Sc => st.soundcloud.connected,
      ServiceId::Ym => st.yandex.connected,
      ServiceId::Yt => st.youtube.connected,
      ServiceId::Sp => st.spotify.connected,
      _ => false,
    };
    let jobs = REGISTRY.iter().filter(|i| i.implemented && connected(i.id)).map(|info| async move {
      let started = Instant::now();
      let probe = async {
        let found = self.search(CHECK_QUERY, info.id.as_str(), CHECK_STREAM_TRIES).await?;
        // шаг «поток»: сбой — только когда сервис не отдал звук (`Reason::Failed`); отрывок, трек без прав или без
        // подписки — свойство трека, берём следующий; все такие — шага нет
        let mut stream: Option<anyhow::Result<()>> = None;
        for t in found.iter().filter(|_| info.caps.stream) {
          match self.resolve_own(&t.ref_, true).await {
            Ok(_) => {
              stream = Some(Ok(()));
              break;
            }
            Err(e) if reason_of(&e) == Reason::Failed => {
              stream = Some(Err(e));
              break;
            }
            Err(_) => {}
          }
        }
        anyhow::Ok(stream)
      };
      let (search, stream, cert) = match tokio::time::timeout(CHECK_TIMEOUT, probe).await {
        Ok(Ok(Some(Err(e)))) => (None, Some(Err(e.to_string())), crate::tls::is_cert_error(&e)),
        Ok(Ok(stream)) => (None, stream.map(|r| r.map_err(|e| e.to_string())), false),
        Ok(Err(e)) => (Some(e.to_string()), None, crate::tls::is_cert_error(&e)),
        Err(_) => (Some(format!("{}: не ответил за {} с", info.name, CHECK_TIMEOUT.as_secs())), None, false),
      };
      let (ok, error, stream) = check_verdict(search, stream);
      ServiceCheck { service: info.key, ok, ms: started.elapsed().as_millis() as u64, error, cert, stream }
    });
    futures_util::future::join_all(jobs).await
  }

  /// Все сервисы реестра по порядку; у работающих — подключён ли и чей аккаунт.
  pub async fn list(&self) -> Vec<ServiceEntry> {
    let ServicesStatus { soundcloud, yandex, youtube, spotify } = self.status().await;
    REGISTRY
      .iter()
      .map(|info| {
        let st = match info.id {
          ServiceId::Sc => soundcloud.clone(),
          ServiceId::Ym => yandex.clone(),
          ServiceId::Yt => youtube.clone(),
          ServiceId::Sp => spotify.clone(),
          _ => ServiceStatus::default(),
        };
        ServiceEntry { info, connected: st.connected, reauth_required: st.reauth_required, account_name: st.name, avatar_url: st.avatar_url, premium: st.premium }
      })
      .collect()
  }

  pub async fn connect_soundcloud(&self, creds: soundcloud::Creds) -> Result<ServiceStatus> {
    self.connect_soundcloud_for(creds, None).await
  }

  async fn connect_soundcloud_for(&self, creds: soundcloud::Creds, session: Option<&SyncSession<'_>>) -> Result<ServiceStatus> {
    if creds.client_id.trim().len() < 20 {
      bail!("client_id SoundCloud — строка из 32 символов");
    }
    let account = soundcloud::SoundCloud { http: &self.http(), creds: &creds }.account().await?;
    if creds.oauth_token.as_deref().is_some_and(|t| !t.is_empty()) && account.uid.as_deref().map_or(true, str::is_empty) {
      bail!(soundcloud::UNVERIFIED);
    }
    let stored = Stored { creds, account, reauth_required: false };
    let mut guard = self.sc.write().await;
    commit_credentials(session, || {
      secrets::save(ServiceId::Sc.key(), &stored)?;
      *guard = Some(stored.clone());
      self.sc_epoch.fetch_add(1, Ordering::AcqRel);
      self.sc_raw.lock().unwrap().clear();
      self.sc_stale.store(false, Ordering::Relaxed);
      *self.sc_retry_at.lock().unwrap() = None;
      *self.sc_profile_verified_at.lock().unwrap() = None;
      self.streams.lock().unwrap().clear();
      Ok(status(&Some(stored)))
    })
  }

  async fn verified_yandex(&self, creds: yandex::Creds) -> Result<Stored<yandex::Creds>> {
    if creds.token.trim().is_empty() {
      bail!("Вставь токен Яндекс Музыки");
    }
    let account = yandex::Yandex { http: &self.http(), creds: &creds }.account().await?;
    Ok(Stored { creds, account, reauth_required: false })
  }

  /// Start before token acquisition/verification, not when the network response comes back.
  pub(crate) async fn begin_yandex_login(&self) -> u64 {
    let _slot = self.ym.write().await;
    self.ym_lifecycle.begin()
  }

  pub async fn connect_yandex(&self, creds: yandex::Creds) -> Result<ServiceStatus> {
    let session = SyncSession::observe(&crate::settings_profile::PROFILE_REVIEWS)?;
    let attempt = self.begin_yandex_login().await;
    self.connect_yandex_started(creds, attempt, &session).await
  }

  pub(crate) async fn connect_yandex_started(&self, creds: yandex::Creds, attempt: u64, session: &SyncSession<'_>) -> Result<ServiceStatus> {
    self.check_yandex_login(attempt, session)?;
    let checked = self.verified_yandex(creds).await;
    // Even an error from a superseded verification belongs to the old attempt.
    self.check_yandex_login(attempt, session)?;
    let stored = checked?;
    self.commit_yandex(attempt, stored, Some(session), |stored| secrets::save(ServiceId::Ym.key(), stored)).await
  }

  pub(crate) fn check_yandex_login(&self, attempt:u64, session:&SyncSession<'_>) -> Result<()> {
    session.check()?;
    if !self.ym_lifecycle.latest(attempt) { bail!(YM_CHANGED); }
    crate::offline::guard().map_err(anyhow::Error::msg)
  }

  async fn commit_yandex(&self, attempt: u64, stored: Stored<yandex::Creds>, session: Option<&SyncSession<'_>>,
    save: impl FnOnce(&Stored<yandex::Creds>) -> Result<()>) -> Result<ServiceStatus> {
    let mut slot = self.ym.write().await;
    commit_credentials(session, || {
      if !self.ym_lifecycle.latest(attempt) || crate::offline::is_on() { bail!(YM_CHANGED); }
      save(&stored)?;
      *slot = Some(stored.clone());
      self.ym_lifecycle.changed();
      self.invalidate_yandex_online();
      Ok(status(&Some(stored)))
    })
  }

  fn invalidate_yandex_online(&self) {
    self.invalidate_edition_preference();
    *self.ym_edition_lookup.lock().unwrap() = yandex::EditionLookup::default();
    self.streams.lock().unwrap().retain(|r, _| !r.starts_with("ym:"));
    self.fallback.invalidate_ym();
  }

  async fn verified_youtube(&self, cookie: &str) -> Result<Stored<youtube::Creds>> {
    let creds = youtube::Creds { cookie: youtube::auth::normalize_cookie(cookie)? };
    let account = youtube::YouTube { http: &self.http(), creds: Some(&creds) }.account().await?;
    Ok(Stored { creds, account, reauth_required: false })
  }

  /// YouTube Music по cookie браузера: проверить вход (`account_menu`) и сохранить в keyring.
  pub async fn connect_youtube(&self, cookie: &str) -> Result<ServiceStatus> {
    let stored = self.verified_youtube(cookie).await?;
    secrets::save(ServiceId::Yt.key(), &stored)?;
    *self.yt.write().await = Some(stored.clone());
    Ok(status(&Some(stored)))
  }

  /// Входы для синка (`cred_sync.rs`): сервис → поля как на сервере (обрезанные, без пустых) и имя аккаунта.
  pub async fn cred_snapshot(&self) -> BTreeMap<String, (BTreeMap<String, String>, Option<String>)> {
    fn fields(pairs: &[(&str, Option<&str>)]) -> BTreeMap<String, String> {
      pairs
        .iter()
        .filter_map(|(k, v)| v.map(str::trim).filter(|v| !v.is_empty()).map(|v| (k.to_string(), v.to_owned())))
        .collect()
    }
    let mut out = BTreeMap::new();
    let mut put = |svc: ServiceId, f: BTreeMap<String, String>, name: &Option<String>| {
      if !f.is_empty() {
        out.insert(svc.key().to_owned(), (f, name.clone()));
      }
    };
    if let Some(s) = self.sc.read().await.as_ref() {
      put(ServiceId::Sc, fields(&[("client_id", Some(&s.creds.client_id)), ("oauth_token", s.creds.oauth_token.as_deref())]), &s.account.name);
    }
    if let Some(s) = self.ym.read().await.as_ref() {
      put(ServiceId::Ym, fields(&[("token", Some(&s.creds.token))]), &s.account.name);
    }
    if let Some(s) = self.yt.read().await.as_ref() {
      put(ServiceId::Yt, fields(&[("cookie", Some(&s.creds.cookie))]), &s.account.name);
    }
    if let Some(s) = self.sp.read().await.as_ref() {
      put(ServiceId::Sp, fields(&[("sp_dc", Some(&s.creds.sp_dc))]), &s.account.name);
    }
    out
  }

  /// Для входа с другого устройства проверяем аккаунт как при ручном подключении.
  /// После сети и ожидания блокировки повторно проверяем поколение перед самой записью.
  pub(crate) async fn apply_creds(&self, service: &str, f: &BTreeMap<String, String>, session: &SyncSession<'_>) -> Result<()> {
    let get = |k: &str| f.get(k).cloned().unwrap_or_default();
    match by_key(service).map(|i| i.id) {
      Some(ServiceId::Sc) => {
        let creds = soundcloud::Creds { client_id: get("client_id"), oauth_token: f.get("oauth_token").cloned() };
        self.connect_soundcloud_for(creds, Some(session)).await.map(|_| ())
      }
      Some(ServiceId::Ym) => {
        let attempt = self.begin_yandex_login().await;
        self.connect_yandex_started(yandex::Creds { token: get("token") }, attempt, session).await.map(|_| ())
      }
      Some(ServiceId::Yt) => {
        let stored = self.verified_youtube(&get("cookie")).await?;
        let mut guard = self.yt.write().await;
        commit_credentials(Some(session), || {
          secrets::save(ServiceId::Yt.key(), &stored)?;
          *guard = Some(stored);
          Ok(())
        })
      }
      Some(ServiceId::Sp) => self.apply_spotify_synced(&get("sp_dc"), session).await,
      _ => bail!("неизвестный сервис {service}"),
    }
  }

  /// Сменилось качество потока — старые ссылки больше не годятся.
  pub fn forget_streams(&self) {
    self.streams.lock().unwrap().clear();
  }

  pub async fn disconnect(&self, service: &str) -> Result<()> {
    self.disconnect_with(service, secrets::delete).await
  }

  pub(crate) async fn disconnect_with(&self, service: &str, erase: impl FnOnce(&str) -> Result<()>) -> Result<()> {
    self.disconnect_checked(service, erase, None).await
  }

  pub(crate) async fn disconnect_synced(&self, service: &str, session: &SyncSession<'_>) -> Result<()> {
    self.disconnect_checked(service, secrets::delete, Some(session)).await
  }

  async fn disconnect_checked(
    &self, service: &str, erase: impl FnOnce(&str) -> Result<()>, session: Option<&SyncSession<'_>>,
  ) -> Result<()> {
    let Some(info) = by_key(service) else { bail!("неизвестный сервис {service}") };
    match info.id {
      ServiceId::Sc => {
        let mut guard = self.sc.write().await;
        commit_credentials(session, || {
          *guard = None;
          self.sc_epoch.fetch_add(1, Ordering::AcqRel);
          self.sc_raw.lock().unwrap().clear();
          self.forget_streams();
          self.sc_stale.store(false, Ordering::Release);
          *self.sc_retry_at.lock().unwrap() = None;
          *self.sc_profile_verified_at.lock().unwrap() = None;
          if session.is_none() { drop(guard); }
          erase(info.key)
        })
      }
      ServiceId::Ym => {
        let mut guard = self.ym.write().await;
        commit_credentials(session, || {
          *guard = None;
          self.ym_lifecycle.revoked();
          self.invalidate_yandex_online();
          // The same lock covers erase: a new login cannot save before this deletion finishes.
          erase(info.key)
        })
      }
      ServiceId::Yt => {
        let mut guard = self.yt.write().await;
        commit_credentials(session, || {
          *guard = None;
          if session.is_none() { drop(guard); }
          erase(info.key)
        })
      }
      ServiceId::Sp if session.is_none() => {
        self.forget_spotify().await;
        erase(info.key)
      }
      ServiceId::Sp => {
        let mut guard = self.sp.write().await;
        let mut token = self.sp_token.lock().await;
        commit_credentials(session, || {
          *guard = None;
          *token = None;
          erase(info.key)
        })
      }
      _ => bail!("неизвестный сервис {service}"),
    }
  }

  /// Клиент сервиса по id; убранный сервис (VK) — «недоступен», чтобы трек ушёл в резерв.
  pub fn provider(&self, id: ServiceId) -> Result<AnyProvider<'_>> {
    match id {
      ServiceId::Sc => Ok(AnyProvider::Sc(sc::ScProvider { core: self })),
      ServiceId::Ym => Ok(AnyProvider::Ym(ym::YmProvider { core: self })),
      ServiceId::Yt => Ok(AnyProvider::Yt(yt::YtProvider { core: self })),
      ServiceId::Vk => Err(retired(id)),
      ServiceId::Local => Ok(AnyProvider::Local(local::LocalProvider { core: self })),
      ServiceId::Sp => Ok(AnyProvider::Sp(sp::SpProvider { core: self })),
    }
  }

  /// Сервис по `src` поиска — только короткий id (`sc`, `ym`), как и раньше.
  fn source(&self, src: &str) -> Result<AnyProvider<'_>> {
    let info = by_key(src).filter(|s| s.id.as_str() == src).ok_or_else(|| anyhow!("неизвестный источник {src}"))?;
    self.provider(info.id)
  }

  /// Сервис и id объекта по ref вида `kind`. Без `:` — «плохой ref», убранный сервис — «недоступен»
  /// (резерв ищет трек в другом сервисе), чужой вид или неработающий сервис — `{unknown} {ref}`.
  fn route<'r>(&self, r: &'r str, kind: RefKind, unknown: &str) -> Result<(AnyProvider<'_>, &'r str)> {
    let (_, id) = split_ref(r).ok_or_else(|| anyhow!("плохой ref {r}"))?;
    match parse_ref(r) {
      Some((s, k)) if k == kind && s.implemented => Ok((self.provider(s.id)?, id)),
      Some((s, k)) if k == kind && s.id == ServiceId::Vk => Err(retired(s.id)),
      _ => bail!("{unknown} {r}"),
    }
  }

  pub async fn search(&self, q: &str, src: &str, limit: u32) -> Result<Vec<Track>> {
    self.search_at(q, src, limit, None).await
  }

  pub(crate) async fn search_at(&self, q:&str, src:&str, limit:u32, epoch:Option<u64>) -> Result<Vec<Track>> {
    if src == "ym" {
      return self.with_ym_at(epoch, |s| async move { yandex::Yandex { http:self.http(), creds:&s.creds }.search(q,limit).await }).await;
    }
    self.source(src)?.search(q, limit).await
  }

  /// Сырой JSON треков SoundCloud → модели; JSON запоминаем для потока.
  fn sc_keep(&self, raw: Vec<Value>) -> Vec<Track> {
    let mut cache = self.sc_raw.lock().unwrap();
    if cache.len() > 5000 {
      cache.clear();
    }
    raw
      .into_iter()
      .filter_map(|j| {
        let t = soundcloud::track_from_json(&j)?;
        if soundcloud::public_playback_metadata(&j) {
          cache.insert(t.ref_.clone(), soundcloud::catalog_metadata(&j));
        }
        Some(t)
      })
      .collect()
  }

  /// Вызов SoundCloud с починкой ключей при 401/403: публичный client_id — берём свежий; свои
  /// ключи — свежий client_id, тихий вход, иначе плашка (services/sc_repair.rs).
  async fn with_sc_public<T, F, Fut>(&self, f: F) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    self.with_sc_public_using(f, |renew| self.sc_public_creds(renew)).await
  }

  async fn with_sc_public_using<T, F, Fut, C, CFut>(&self, f: F, credentials: C) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>>,
        C: Fn(bool) -> CFut, CFut: std::future::Future<Output = Result<soundcloud::Creds>> {
    let creds = credentials(false).await?;
    match f(creds.clone()).await {
      Err(e) if is_auth_error(&e) => {
        let mut retry = self.sc_public_retry.lock().await;
        let current = credentials(false).await?;
        let next = if current.client_id != creds.client_id { current } else {
          if retry.is_some_and(|at| at.elapsed() < Duration::from_secs(30)) { return Err(e); }
          *retry = Some(Instant::now());
          credentials(true).await?
        };
        drop(retry);
        if next.client_id == creds.client_id { Err(e) } else { f(next).await }
      }
      result => result,
    }
  }

  async fn with_sc_catalog<T, F, Fut>(&self, f: F) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    let epoch = self.sc_epoch.load(Ordering::Acquire);
    match self.with_sc_public(&f).await {
      Err(e) if is_auth_error(&e) || e.to_string().contains("HTTP 404") => {
        self.check_sc_epoch(epoch)?;
        let account = self.sc.read().await.as_ref().is_some_and(|s| s.creds.oauth_token.as_deref().is_some_and(|t| !t.is_empty()));
        if !account || self.sc_stale.load(Ordering::Acquire) { return Err(e); }
        let result = self.with_sc_at(f, epoch).await;
        self.check_sc_epoch(epoch)?;
        result
      }
      r => r,
    }
  }

  async fn with_sc_personal<T, F, Fut>(&self, uid: &str, f: F) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    let epoch = self.sc_epoch.load(Ordering::Acquire);
    let account = self.sc.read().await.clone().ok_or_else(sc_repair::relogin_error)?;
    if account.account.uid.as_deref() != Some(uid) || account.creds.oauth_token.as_deref().map_or(true, str::is_empty) {
      return Err(sc_repair::relogin_error());
    }
    self.check_sc_epoch(epoch)?;
    let creds = account.creds;
    if self.sc_stale.load(Ordering::Acquire) { return Err(sc_repair::relogin_error()); }
    let result = f(creds.clone()).await;
    self.check_sc_epoch(epoch)?;
    match result {
      Err(e) if is_auth_error(&e) => self.sc_fix(creds, e, &f, epoch).await,
      r => r,
    }
  }

  async fn with_sc<T, F, Fut>(&self, f: F) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    self.with_sc_at(f, self.sc_epoch.load(Ordering::Acquire)).await
  }

  async fn with_sc_at<T, F, Fut>(&self, f: F, epoch: u64) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    self.check_sc_epoch(epoch)?;
    let (creds, public) = self.sc_creds(false).await?;
    self.check_sc_epoch(epoch)?;
    if public || creds.oauth_token.as_deref().map_or(true, str::is_empty) {
      let result = self.with_sc_public(f).await;
      self.check_sc_epoch(epoch)?;
      return result;
    }
    if self.sc_stale.load(Ordering::Acquire) { return Err(sc_repair::relogin_error()) }
    let result = f(creds.clone()).await;
    self.check_sc_epoch(epoch)?;
    match result {
      Err(e) if is_auth_error(&e) => self.sc_fix(creds, e, &f, epoch).await,
      r => r,
    }
  }

  fn check_sc_epoch(&self, epoch: u64) -> Result<()> {
    if self.sc_epoch.load(Ordering::Acquire) != epoch {
      bail!("SoundCloud: аккаунт изменился");
    }
    Ok(())
  }

  async fn sc_fix<T, F, Fut>(&self, failed: soundcloud::Creds, err: anyhow::Error, f: &F, epoch: u64) -> Result<T>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    let session = SyncSession::observe(&crate::settings_profile::PROFILE_REVIEWS)?;
    let _one = self.sc_repair.lock().await;
    self.check_sc_epoch(epoch)?;
    let Some(stored) = self.sc.read().await.clone() else { return Err(err) };
    self.check_sc_epoch(epoch)?;
    let current = stored.creds;
    if self.sc_stale.load(Ordering::Acquire) { return Err(sc_repair::relogin_error()) }
    if self.sc_retry_at.lock().unwrap().is_some_and(|at| at.elapsed() < Duration::from_secs(30)) { return Err(sc_repair::retry_error()); }
    if current.client_id != failed.client_id || current.oauth_token != failed.oauth_token {
      let result = f(current).await;
      self.check_sc_epoch(epoch)?;
      return result;
    }
    // Coalesce bursts of resource-level denials after a successful /me.
    if self.sc_profile_verified_at.lock().unwrap().is_some_and(|at| at.elapsed() < Duration::from_secs(30)) {
      return Err(err);
    }
    // A resource-specific rejection is not an account rejection. Confirm /me and
    // verify every replacement against the same account before saving anything.
    let uid = stored.account.uid.ok_or_else(|| anyhow!(soundcloud::UNVERIFIED))?;
    let verify = |c: soundcloud::Creds| {
      let uid = uid.clone();
      async move {
        let account = soundcloud::SoundCloud { http: &self.http(), creds: &c }.account().await?;
        if account.uid.as_deref() != Some(uid.as_str()) { bail!(soundcloud::UNVERIFIED) }
        Ok(())
      }
    };
    let refusal = match verify(failed.clone()).await {
      Ok(()) => {
        self.check_sc_epoch(epoch)?;
        *self.sc_retry_at.lock().unwrap() = None;
        *self.sc_profile_verified_at.lock().unwrap() = Some(Instant::now());
        let result = f(failed).await;
        self.check_sc_epoch(epoch)?;
        return result;
      }
      Err(e) if is_auth_error(&e) => e,
      Err(e) => { self.check_sc_epoch(epoch)?; *self.sc_retry_at.lock().unwrap() = Some(Instant::now()); return Err(e); },
    };
    self.check_sc_epoch(epoch)?;
    let hooks = self.sc_hooks.get();
    let old_token = failed.oauth_token.clone();
    let out = sc_repair::repair(
      &failed, refusal, &verify,
      || soundcloud::public_client_id(&self.http()),
      || async move { match hooks { Some(h) => (h.relogin)(old_token).await, None => sc_repair::Silent::WindowFailed } },
      || async {
        session.check()?;
        let found = match hooks { Some(h) => (h.server)().await, None => Ok(None) };
        session.check()?;
        found
      },
    ).await;
    self.check_sc_epoch(epoch)?;
    session.check()?;
    for note in &out.notes { crate::crashlog::write("info", note); }
    if let Some((creds, fix)) = out.save {
      let mut guard = self.sc.write().await;
      self.check_sc_epoch(epoch)?;
      let Some(current) = guard.as_mut() else { return Err(err) };
      let next = Stored { creds: creds.clone(), account: current.account.clone(), reauth_required: false };
      commit_credentials((fix == sc_repair::Fix::Server).then_some(&session), || {
        secrets::save(ServiceId::Sc.key(), &next)?;
        *current = next;
        self.sc_raw.lock().unwrap().clear();
        *self.sc_retry_at.lock().unwrap() = None;
        *self.sc_profile_verified_at.lock().unwrap() = Some(Instant::now());
        self.streams.lock().unwrap().clear();
        Ok(())
      })?;
      crate::crashlog::write("info", fix.journal());
      drop(guard);
      if fix == sc_repair::Fix::Server { session.check()?; }
      let result = f(creds).await;
      self.check_sc_epoch(epoch)?;
      if fix == sc_repair::Fix::Server { session.check()?; }
      return result;
    }
    if out.relogin {
      let mut guard = self.sc.write().await;
      self.check_sc_epoch(epoch)?;
      commit_credentials(Some(&session), || {
        if let Some(stored) = guard.as_mut() {
          stored.reauth_required = true;
          if secrets::save(ServiceId::Sc.key(), stored).is_err() {
            crate::crashlog::write("warn", "SoundCloud: не сохранился статус входа");
          }
        }
        crate::crashlog::write("warn", sc_repair::JOURNAL_RELOGIN);
        self.sc_stale.store(true, Ordering::Release);
        *self.sc_profile_verified_at.lock().unwrap() = None;
        Ok(())
      })?;
      drop(guard);
      if let Some(h) = hooks { (h.notice)(); }
    }
    commit_credentials(Some(&session), || {
      *self.sc_retry_at.lock().unwrap() = Some(Instant::now());
      Ok(())
    })?;
    Err(out.result.err().unwrap_or_else(sc_repair::retry_error))
  }

  pub(crate) fn ym_generation(&self) -> u64 { self.ym_lifecycle.generation() }

  pub(crate) fn edition_route_revision(&self) -> u64 { self.ym_edition_routes.lock().unwrap().revision() }

  pub(crate) fn invalidate_edition_preference(&self) { self.ym_edition_routes.lock().unwrap().invalidate(); }

  pub(crate) fn invalidate_edition_source(&self, original: &str) {
    self.ym_edition_routes.lock().unwrap().invalidate_source(original);
  }

  /// Caller has already verified the full authorized own source and final preference
  /// while holding the provider generation fence. Never accept arbitrary URLs.
  pub(crate) fn issue_edition_route(&self, original: &str, alternate: &str, epoch: u64, profile: u64, revision: u64) -> Result<String> {
    self.check_ym_generation(Some(epoch))?;
    crate::offline::guard().map_err(anyhow::Error::msg)?;
    if !yandex::numeric_yandex_track_ref(original) || !yandex::numeric_yandex_track_ref(alternate) {
      bail!("Недопустимая редакция трека");
    }
    if profile != crate::account::playback_generation() { bail!("Профиль изменился"); }
    self.ym_edition_routes.lock().unwrap().issue(original, alternate, (epoch, profile), revision, Instant::now())
      .ok_or_else(|| anyhow!("Настройка источника изменилась, повтори загрузку."))
  }

  pub(crate) fn edition_ticket_current(&self, token: &str) -> bool {
    let scope = (self.ym_generation(), crate::account::playback_generation());
    !crate::offline::is_on() && self.ym_edition_routes.lock().unwrap().get(token, scope, Instant::now())
      .is_some_and(|route| !crate::track_cache::is_pinned(&route.original))
  }

  #[cfg(test)]
  pub(crate) fn edition_ticket_expiry(&self, token: &str) -> Option<Instant> {
    self.ym_edition_routes.lock().unwrap().expires_at(token)
  }

  pub(crate) fn touch_edition_ticket(&self, token: &str) -> bool {
    let scope = (self.ym_generation(), crate::account::playback_generation());
    if crate::offline::is_on() { return false }
    let mut routes = self.ym_edition_routes.lock().unwrap();
    let now = Instant::now();
    routes.get(token, scope, now).is_some_and(|route| !crate::track_cache::is_pinned(&route.original))
      && routes.touch(token, scope, now)
  }

  pub(crate) async fn resolve_edition_ticket(&self, token: &str, fresh: bool) -> Result<Source> {
    crate::offline::guard().map_err(anyhow::Error::msg)?;
    if !self.edition_ticket_current(token) { bail!("Редакция больше недоступна"); }
    let scope = (self.ym_generation(), crate::account::playback_generation());
    let route = self.ym_edition_routes.lock().unwrap().get(token, scope, Instant::now())
      .ok_or_else(|| anyhow!("Редакция больше недоступна"))?;
    // Own-source resolution bypasses fallback.routed_ref and the downloaded
    // audio cache. Its provider rights, generation and preview checks still apply.
    let src = self.resolve_own_at(&route.alternate, fresh, Some(route.scope.0)).await
      .map_err(|_| anyhow!("Редакция больше недоступна"))?;
    if !self.edition_ticket_current(token) || !matches!(&src, Source::File { .. }) {
      bail!("Редакция больше недоступна");
    }
    Ok(src)
  }


  pub(crate) async fn unmarked_edition_rows(&self, query: &str, epoch: u64) -> Result<Vec<Track>> {
    use yandex::EditionAdmission;
    crate::offline::guard().map_err(anyhow::Error::msg)?;
    let admission = {
      let _fence = self.ym_write_fence(Some(epoch)).await?;
      self.ym_edition_lookup.lock().unwrap().begin(query, epoch, Instant::now())
    };
    let rows = match admission {
      EditionAdmission::Rows(cached) => cached,
      EditionAdmission::Unavailable => vec![],
      EditionAdmission::Probe(ticket) => {
        let result = tokio::time::timeout(std::time::Duration::from_secs(2), self.search_at(query, "ym", 12, Some(epoch)))
          .await.ok().and_then(Result::ok);
        let _fence = self.ym_write_fence(Some(epoch)).await?;
        crate::offline::guard().map_err(anyhow::Error::msg)?;
        self.ym_edition_lookup.lock().unwrap().finish(query.to_owned(), epoch, ticket, result.clone(), Instant::now());
        result.unwrap_or_default()
      }
    };
    self.check_ym_generation(Some(epoch))?;
    crate::offline::guard().map_err(anyhow::Error::msg)?;
    Ok(rows)
  }

  pub(crate) async fn ym_write_fence(&self, expected: Option<u64>) -> Result<tokio::sync::RwLockReadGuard<'_, Option<Stored<yandex::Creds>>>> {
    let slot = self.ym.read().await;
    self.check_ym_generation(expected)?;
    Ok(slot)
  }

  fn check_ym_generation(&self, expected: Option<u64>) -> Result<()> {
    if expected.is_some_and(|epoch| epoch != self.ym_generation()) { bail!(YM_CHANGED); }
    Ok(())
  }

  // Do not hold credential locks across the provider request. Results from an older
  // provider generation can't become the newest catalog or a reusable stream.
  async fn with_ym<T, F, Fut>(&self, load: F) -> Result<T>
  where F: FnOnce(Stored<yandex::Creds>) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    self.with_ym_at(None, load).await
  }

  async fn with_ym_at<T, F, Fut>(&self, expected:Option<u64>, load:F) -> Result<T>
  where F: FnOnce(Stored<yandex::Creds>) -> Fut, Fut: std::future::Future<Output = Result<T>> {
    let (stored, epoch) = {
      let slot = self.ym_write_fence(expected).await?;
      (slot.clone().ok_or_else(|| anyhow!("Яндекс Музыка не подключена — открой Настройки → Сервисы"))?, self.ym_generation())
    };
    let result = load(stored).await;
    if epoch != self.ym_generation() { bail!(YM_CHANGED); }
    crate::offline::guard().map_err(anyhow::Error::msg)?;
    result
  }

  pub async fn search_page(
    &self, q: &str, src: &str, kind: crate::providers::SearchKind, cursor: u32, epoch:Option<u64>,
  ) -> Result<(SearchResults, Option<u32>)> {
    use crate::providers::SearchKind;
    if q.is_empty() { bail!("Пустой запрос поиска"); }
    let http = &self.http();
    match self.source(src)? {
      AnyProvider::Ym(_) => {
        return self.with_ym_at(epoch, |stored| async move { yandex::Yandex { http, creds: &stored.creds }.search_page(q, kind, cursor).await }).await;
      }
      AnyProvider::Sp(provider) => return provider.search_page(q, kind, cursor).await,
      AnyProvider::Sc(_) => {}
      _ => bail!("Источник не поддерживает страницы поиска"),
    }
    let (raw, next) = self.with_sc_public(|creds| async move {
      soundcloud::SoundCloud { http, creds: &creds }.search_page(q, kind, cursor).await
    }).await?;
    let mut items = SearchResults::default();
    match kind {
      SearchKind::Tracks => items.tracks = self.sc_keep(raw),
      SearchKind::Artists => items.artists = raw.iter().filter_map(soundcloud::artist_from_json).collect(),
      SearchKind::Albums => items.albums = raw.iter().filter_map(soundcloud::album_from_json).collect(),
      SearchKind::Playlists => items.playlists = raw.iter().filter_map(soundcloud::playlist_from_json).collect(),
    }
    Ok((items, next))
  }

  /// Исполнители, альбомы, плейлисты для вкладок поиска.
  pub async fn search_more(&self, q: &str, src: &str, limit: u32) -> Result<SearchResults> {
    self.source(src)?.search_more(q, limit).await
  }

  pub async fn artist_page(&self, artist_ref: &str) -> Result<ArtistPage> {
    let (p, id) = self.route(artist_ref, RefKind::Artist, "неизвестный исполнитель")?;
    p.artist_page(id).await
  }

  /// Все треки исполнителя для вкладки «Треки» (до 1000), сначала самые прослушиваемые.
  pub async fn artist_tracks(&self, artist_ref: &str) -> Result<Vec<ArtistTrack>> {
    let (p, id) = self.route(artist_ref, RefKind::Artist, "неизвестный исполнитель")?;
    p.artist_tracks(id).await
  }

  /// Репосты исполнителя (раздел «Репосты»): у SoundCloud — что он репостнул, у остальных сервисов
  /// репостов нет — пусто.
  pub async fn artist_reposts(&self, artist_ref: &str, limit: u32) -> Result<Vec<Track>> {
    let (p, id) = self.route(artist_ref, RefKind::Artist, "неизвестный исполнитель")?;
    match p {
      AnyProvider::Sc(sc) => sc.artist_reposts(id, limit).await,
      _ => Ok(Vec::new()),
    }
  }

  /// Похожие исполнители от сервиса (IOS_COMPACT §4): SoundCloud и Яндекс; у остальных — пусто.
  pub async fn artist_similar(&self, artist_ref: &str) -> Result<Vec<Artist>> {
    let (p, id) = self.route(artist_ref, RefKind::Artist, "неизвестный исполнитель")?;
    match p {
      AnyProvider::Sc(sc) => sc.similar_artists(id).await,
      AnyProvider::Ym(ym) => ym.similar_artists(id).await,
      _ => Ok(Vec::new()),
    }
  }

  pub async fn album_page(&self, album_ref: &str) -> Result<AlbumPage> {
    let (p, id) = self.route(album_ref, RefKind::Album, "неизвестный альбом")?;
    p.album_page(id).await
  }

  /// Похожие на трек (`sc:` — related SoundCloud, `ym:` — similar Яндекса). Для волны и «Похожего».
  pub async fn similar(&self, track_ref: &str, limit: u32) -> Result<Vec<Track>> {
    let (p, id) = self.route(track_ref, RefKind::Track, "неизвестный трек")?;
    p.similar(id, limit).await
  }

  /// Популярные треки исполнителя — «знакомое» для своей волны (одна просьба к сервису).
  pub async fn artist_top(&self, artist_ref: &str, limit: u32) -> Result<Vec<Track>> {
    let (p, id) = self.route(artist_ref, RefKind::Artist, "неизвестный исполнитель")?;
    p.artist_top(id, limit).await
  }

  /// На кого подписан исполнитель SoundCloud (`sca:<id>`) — связи карты исполнителей.
  pub async fn sc_followings(&self, artist_ref: &str, max: usize) -> Result<Vec<Artist>> {
    let id = artist_ref.strip_prefix("sca:").ok_or_else(|| anyhow!("не исполнитель SoundCloud: {artist_ref}"))?;
    let http = &self.http();
    self.with_sc_public(|c| async move { soundcloud::SoundCloud { http, creds: &c }.followings(id, max).await }).await
  }

  /// Свежие треки исполнителя SoundCloud (`sca:<id>`) с датой выхода — для «Новинок» (на SoundCloud
  /// новое выходит треками, а не альбомами). Новые первыми.
  pub async fn sc_recent_tracks(&self, artist_ref: &str, limit: usize) -> Result<Vec<ArtistTrack>> {
    let id = artist_ref.strip_prefix("sca:").ok_or_else(|| anyhow!("не исполнитель SoundCloud: {artist_ref}"))?;
    let http = &self.http();
    let raw = self.with_sc_public(|c| async move { soundcloud::SoundCloud { http, creds: &c }.user_tracks(id, limit).await }).await?;
    let dates: HashMap<String, String> = raw
      .iter()
      .filter_map(|j| {
        let date = j["release_date"].as_str().or(j["display_date"].as_str()).or(j["created_at"].as_str())?;
        Some((format!("sc:{}", j["id"].as_u64()?), date.chars().take(10).collect()))
      })
      .collect();
    let mut out: Vec<ArtistTrack> = self
      .sc_keep(raw)
      .into_iter()
      .map(|t| {
        let released = dates.get(&t.ref_).cloned();
        ArtistTrack { track: t, likes: None, released }
      })
      .collect();
    out.sort_by(|a, b| b.released.cmp(&a.released));
    Ok(out)
  }

  /// Яндекс подключён — можно брать его похожие и новинки.
  pub async fn has_yandex(&self) -> bool {
    self.ym.read().await.is_some()
  }

  /// Альбомы исполнителя (для «Релизов» на главной).
  pub async fn artist_albums(&self, artist_ref: &str) -> Result<Vec<Album>> {
    let (p, id) = self.route(artist_ref, RefKind::Artist, "неизвестный исполнитель")?;
    p.artist_albums(id).await
  }

  pub async fn home_artist_albums(&self, artist_ref: &str) -> Result<Vec<Album>> {
    let Some(id) = artist_ref.strip_prefix("sca:") else { return self.artist_albums(artist_ref).await };
    let http = self.http();
    self.with_sc_public(|c| async move { soundcloud::SoundCloud { http, creds: &c }.released_albums(id).await }).await
  }

  /// Новинки Яндекса — когда у любимых исполнителей свежего нет.
  pub async fn yandex_new_releases(&self) -> Result<Vec<Album>> {
    self.with_ym(|s| async move { yandex::Yandex { http: &self.http(), creds: &s.creds }.new_releases().await }).await
  }

  /// id своего аккаунта в сервисе: из сохранённого, иначе спросить у сервиса.
  async fn sc_uid(&self) -> Result<Option<(soundcloud::Creds, String)>> {
    self.sc_uid_with(|creds| async move {
      soundcloud::SoundCloud { http: &self.http(), creds: &creds }.account().await
    }).await
  }

  async fn sc_uid_with<F, Fut>(&self, profile: F) -> Result<Option<(soundcloud::Creds, String)>>
  where F: FnOnce(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<Account>> {
    let epoch = self.sc_epoch.load(Ordering::Acquire);
    let Some(s) = self.sc.read().await.clone() else { return Ok(None) };
    self.check_sc_epoch(epoch)?;
    if s.creds.oauth_token.as_deref().map_or(true, str::is_empty) {
      return Ok(None);
    }
    if self.sc_stale.load(Ordering::Acquire) { return Err(sc_repair::relogin_error()); }
    if let Some(uid) = s.account.uid.filter(|u| !u.is_empty()) {
      return Ok(Some((s.creds, uid)));
    }

    // Старые подключения не содержали uid. Одновременно его могут запросить
    // список плейлистов и Любимые. Сеть не держит замок смены аккаунта.
    let _one = self.sc_repair.lock().await;
    let Some(current) = self.sc.read().await.clone() else { return Err(sc_repair::relogin_error()) };
    self.check_sc_epoch(epoch)?;
    if self.sc_stale.load(Ordering::Acquire) { return Err(sc_repair::relogin_error()); }
    if let Some(uid) = current.account.uid.filter(|u| !u.is_empty()) {
      return Ok(Some((current.creds, uid)));
    }
    let uid = profile(current.creds).await?.uid.filter(|u| !u.trim().is_empty())
      .ok_or_else(|| anyhow!("SoundCloud: не узнал id аккаунта"))?;
    let mut guard = self.sc.write().await;
    self.check_sc_epoch(epoch)?;
    let stored = guard.as_mut().ok_or_else(sc_repair::relogin_error)?;
    stored.account.uid = Some(uid.clone());
    Ok(Some((stored.creds.clone(), uid)))
  }

  async fn ym_uid(&self, s: &Stored<yandex::Creds>) -> Result<String> {
    match s.account.uid.clone() {
      Some(u) => Ok(u),
      None => yandex::Yandex { http: &self.http(), creds: &s.creds }.account().await?.uid
        .ok_or_else(|| anyhow!("Яндекс Музыка: не узнал id аккаунта")),
    }
  }

  /// Фантомные плейлисты подключённых аккаунтов: сначала «Лайки» сервиса, потом свои плейлисты.
  /// `service` — короткий id (`sc`) или ключ (`soundcloud`).
  pub async fn service_playlists(&self, service: &str) -> Result<Vec<ServicePlaylist>> {
    let info = by_key(service).ok_or_else(|| anyhow!("неизвестный сервис {service}"))?;
    if !info.implemented {
      return Ok(Vec::new());
    }
    self.provider(info.id)?.playlists().await
  }

  /// Плейлист сервиса с треками (`scpl:<id>`, `scpl:likes`, `ympl:<uid>:<kind>`, `ympl:likes`).
  pub async fn service_playlist(&self, pl_ref: &str) -> Result<PlaylistPage> {
    let (p, id) = self.route(pl_ref, RefKind::Playlist, "неизвестный плейлист")?;
    p.playlist(id).await
  }

  /// Ссылка из строки поиска → трек, альбом, артист или плейлист (providers/links.rs).
  pub async fn resolve_link(&self, raw: &str) -> Result<LinkItem> {
    use crate::providers::links::{parse, Link};
    let link = parse(raw).ok_or_else(|| anyhow!("Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса"))?;
    match link {
      Link::Ref(r) => {
        let (svc, kind) = parse_ref(&r).ok_or_else(|| anyhow!("плохая ссылка"))?;
        match kind {
          RefKind::Album => Ok(LinkItem::Album { album: self.album_page(&r).await?.album }),
          RefKind::Artist => Ok(LinkItem::Artist { artist: self.artist_page(&r).await?.artist }),
          RefKind::Playlist => Ok(LinkItem::Playlist { playlist: self.service_playlist(&r).await?.playlist }),
          RefKind::Track if svc.id == ServiceId::Ym => {
            let (_, id) = split_ref(&r).ok_or_else(|| anyhow!("плохая ссылка"))?;
            let t = self.with_ym(|s| async move {
              yandex::Yandex { http: &self.http(), creds: &s.creds }.tracks(&[id.to_owned()]).await
            }).await?;
            let track = t.into_iter().next().ok_or_else(|| anyhow!("Яндекс Музыка: трек не найден"))?;
            Ok(LinkItem::Track { track })
          }
          RefKind::Track if svc.id == ServiceId::Yt => {
            let (_, id) = split_ref(&r).ok_or_else(|| anyhow!("плохая ссылка"))?;
            let creds = self.yt.read().await.as_ref().map(|s| s.creds.clone());
            let track = crate::providers::youtube::YouTube { http: self.http(), creds: creds.as_ref() }.shared_track(id).await?;
            Ok(LinkItem::Track { track })
          }
          RefKind::Track if svc.id == ServiceId::Sp => {
            let (_, id) = split_ref(&r).ok_or_else(|| anyhow!("плохая ссылка"))?;
            Ok(LinkItem::Track { track: self.sp_track(id).await? })
          }
          RefKind::Track => bail!("{}: ссылки на отдельные треки пока не открываются — вставь ссылку на плейлист или альбом", svc.name),
        }
      }
      Link::Apple(_) => bail!(crate::import_apple_catalog::SIGN_IN),
      Link::SoundCloud(url) => {
        let http = &self.http();
        // короткая on.soundcloud.com: `/resolve` отвечает на неё 404 («удалено»), сначала раскрываем переходом
        let long = if crate::providers::links::is_short_soundcloud(&url) {
          let landed = http.get(&url).send().await.map_err(|e| anyhow!("SoundCloud: короткая ссылка не открылась — {}", crate::net::why(&e)))?;
          crate::providers::links::expanded_soundcloud(landed.url().as_str()).ok_or_else(|| anyhow!("SoundCloud: по ссылке ничего не нашлось"))?
        } else {
          url
        };
        let url = &long;
        let v = self.with_sc_catalog(|c| async move { soundcloud::SoundCloud { http, creds: &c }.resolve(url).await }).await?;
        let none = || anyhow!("SoundCloud: по ссылке ничего не нашлось");
        match v["kind"].as_str() {
          Some("track") => Ok(LinkItem::Track { track: soundcloud::track_from_json(&v).ok_or_else(none)? }),
          Some("playlist") => {
            let album = matches!(v["set_type"].as_str(), Some("album" | "ep" | "single" | "compilation")) || v["is_album"].as_bool() == Some(true);
            if album {
              Ok(LinkItem::Album { album: soundcloud::album_from_json(&v).ok_or_else(none)? })
            } else {
              Ok(LinkItem::Playlist { playlist: soundcloud::playlist_from_json(&v).ok_or_else(none)? })
            }
          }
          Some("user") => Ok(LinkItem::Artist { artist: soundcloud::artist_from_json(&v).ok_or_else(none)? }),
          _ => Err(none()),
        }
      }
    }
  }

  /// Ссылка на поток для `sc:123` / `ym:456` (`/file`, `/hls`, предзагрузка). `fresh` — не брать из
  /// кэша (ссылка протухла). Трек сейчас играет с резервного сервиса (`resolve_playable`) — поток
  /// замены; свой сервис отдаёт только отрывок — отрывок, кроме Яндекс Музыки.
  pub async fn resolve(&self, track_ref: &str, fresh: bool) -> Result<Source> {
    Ok(self.resolve_marked(track_ref, fresh).await?.0)
  }

  /// Как `resolve`, но говорит, что это только разрешённый отрывок (`true`): играть его можно, а класть в кэш под ref
  /// трека — нет.
  pub async fn resolve_marked(&self, track_ref: &str, fresh: bool) -> Result<(Source, bool)> {
    let epoch = self.ym_generation();
    let alias = self.fallback.routed_ref(track_ref);
    let selected = alias.as_deref().unwrap_or(track_ref);
    let scope = (selected.starts_with("ym:") || track_ref.starts_with("ym:")).then_some(epoch);
    let resolved = self.resolve_own_at(selected, fresh, scope).await;
    self.check_ym_generation(scope)?;
    if alias.is_some() { return Ok((resolved?, false)); }
    match resolved {
      Ok(src) => Ok((src, false)),
      Err(e) if selected.starts_with("ym:") && reason_of(&e) == Reason::Preview => Err(yandex_preview_unavailable()),
      Err(e) => preview_of(&e).map(|src| (src, true)).ok_or(e),
    }
  }

  /// Keep the prior credential admission for explicit file acquisition (downloads,
  /// offline cache and blend scratch). Anonymous playback is not new download permission.
  pub async fn resolve_for_download(&self, track_ref: &str) -> Result<Source> {
    let ym_epoch = self.ym_generation();
    let routed = self.fallback.routed_ref(track_ref);
    let r = routed.as_deref().unwrap_or(track_ref);
    let ym_scope = (r.starts_with("ym:") || track_ref.starts_with("ym:")).then_some(ym_epoch);
    self.check_ym_generation(ym_scope)?;
    if let Some((info, RefKind::Track)) = parse_ref(r) {
      if info.id == ServiceId::Sc {
        let (_, id) = split_ref(r).ok_or_else(|| anyhow!("SoundCloud: плохой ref"))?;
        let epoch = self.sc_epoch.load(Ordering::Acquire);
        let source = self.with_sc_at(|c| async move { self.sc_stream(&c, id).await }, epoch).await?;
        self.check_sc_epoch(epoch)?;
        self.check_ym_generation(ym_scope)?;
        return Ok(source);
      }
    }
    // отрывок сюда не годится: на диск он лёг бы как целый трек
    let result = self.resolve_own_at(r, false, ym_scope).await;
    self.check_ym_generation(ym_scope)?;
    result
  }

  /// Поток со своего сервиса трека, без резерва.
  async fn resolve_own(&self, track_ref: &str, fresh: bool) -> Result<Source> {
    self.resolve_own_at(track_ref,fresh,None).await
  }

  async fn resolve_own_at(&self, track_ref:&str, fresh:bool, expected:Option<u64>) -> Result<Source> {
    self.check_ym_generation(expected)?;
    #[cfg(test)]
    if let Some((src, preview)) = self.own_stub.lock().unwrap().get(track_ref).cloned() {
      return if preview { Err(Unplayable::preview("доступен только отрывок", src).into()) } else { Ok(src) };
    }
    let is_sc = crate::providers::registry::is_kind(track_ref, ServiceId::Sc, RefKind::Track);
    let is_ym = crate::providers::registry::is_kind(track_ref, ServiceId::Ym, RefKind::Track);
    let ym_epoch = if is_ym {
      let slot = self.ym_write_fence(expected).await?;
      if slot.is_none() { bail!("Яндекс Музыка не подключена"); }
      if !fresh && let Some((src, at)) = self.streams.lock().unwrap().get(track_ref) {
        if at.elapsed() < STREAM_TTL { return Ok(src.clone()); }
      }
      Some(self.ym_generation())
    } else { None };
    if !fresh && !is_sc && !is_ym {
      if let Some((src, at)) = self.streams.lock().unwrap().get(track_ref) {
        if at.elapsed() < STREAM_TTL {
          return Ok(src.clone());
        }
      }
    }
    let (p, id) = self.route(track_ref, RefKind::Track, "неизвестный источник в")?;
    let src = if is_ym {
      self.with_ym_at(ym_epoch, |s| async move { yandex::Yandex { http:self.http(), creds:&s.creds }.stream(id).await }).await?
    } else { p.stream(id, fresh).await? };
    self.check_ym_generation(expected)?;
    // путь к файлу не протухает, а файл могли переместить — локальные не кэшируем
    if p.id() != ServiceId::Local && !is_sc {
      // A late resolved URL cannot re-enter the cache after disconnect or re-login.
      let _ym = if ym_epoch.is_some() { Some(self.ym_write_fence(ym_epoch).await?) } else { None };
      self.streams.lock().unwrap().insert(track_ref.to_owned(), (src.clone(), Instant::now()));
    }
    Ok(src)
  }

  /// Свой поток не играет — ссылку из кэша больше не отдаём.
  fn forget_stream(&self, track_ref: &str) {
    self.streams.lock().unwrap().remove(track_ref);
  }

  /// Как `resolve_own`, но YouTube Music, не открывшийся с первого раза, пробует ещё раз с новой
  /// visitorData; не помогло — причина в журнал ошибок. У остальных сервисов ошибки не временные
  /// (нет входа, нет трека) — повтор ничего не даст. В тексте ошибок нет ни cookie, ни подписанных ссылок.
  pub(crate) async fn resolve_own_retrying_at(&self, track_ref: &str, expected:Option<u64>) -> Result<Source> {
    match self.resolve_own_at(track_ref, false, expected).await {
      Err(e) if retries_resolve(track_ref) => {
        log::warn!("поток {track_ref}: {e}; пробую ещё раз");
        self.resolve_own_at(track_ref, true, expected).await.inspect_err(|e| log::error!("поток {track_ref}: {e}"))
      }
      r => r,
    }
  }

  /// Поток SoundCloud как есть (публичный client_id обновляется при 401/403).
  async fn sc_resolve(&self, track_ref: &str, id: &str, fresh: bool) -> Result<Source> {
    self.sc_resolve_using(track_ref, fresh, |c| async move { self.sc_stream(&c, id).await }).await
  }

  async fn sc_resolve_using<F, Fut>(&self, track_ref: &str, fresh: bool, load: F) -> Result<Source>
  where F: Fn(soundcloud::Creds) -> Fut, Fut: std::future::Future<Output = Result<Source>> {
    let epoch = self.sc_epoch.load(Ordering::Acquire);
    // Only successful anonymous full streams enter this cache. Signed-in URLs
    // are never cached here and this cache is never consulted for file downloads.
    if !fresh {
      if let Some((src, at)) = self.streams.lock().unwrap().get(track_ref) {
        if at.elapsed() < STREAM_TTL { self.check_sc_epoch(epoch)?; return Ok(src.clone()); }
      }
    }
    let public = self.with_sc_public(&load).await;
    self.check_sc_epoch(epoch)?;
    match public {
      Ok(src) => {
        let _guard = self.sc.read().await;
        self.check_sc_epoch(epoch)?;
        self.streams.lock().unwrap().insert(track_ref.to_owned(), (src.clone(), Instant::now()));
        Ok(src)
      },
      Err(e) => {
        // No anonymous bypass of rights: the only alternative here is an already
        // connected account's normal entitled path. Never try it for transport errors.
        let eligible = sc_account_eligible(&e);
        let account = self.sc.read().await.as_ref().is_some_and(|s| s.creds.oauth_token.as_deref().is_some_and(|t| !t.is_empty()));
        if !eligible || !account || self.sc_stale.load(Ordering::Acquire) { return Err(e) }
        let result = self.with_sc_at(load, epoch).await;
        self.check_sc_epoch(epoch)?;
        match result { Err(_) if preview_of(&e).is_some() => Err(e), r => r }
      }
    }
  }
}

fn check_sc_track(json: &Value, id: &str, signed_in: bool) -> Result<()> {
  if json["id"].as_u64().map(|n| n.to_string()).as_deref() != Some(id) || json["policy"] == "BLOCK" {
    return Err(unavailable("SoundCloud: трек недоступен"));
  }
  if !signed_in && !soundcloud::public_playback_metadata(json) {
    return Err(unavailable(if json["sharing"] == "private" { SC_PRIVATE_ACCESS } else { SC_GUEST_ACCESS }));
  }
  Ok(())
}

// Отказ гостю допускает отдельный запрос от уже подключённого аккаунта.
// BLOCK, чужой id и ошибка самой ссылки к таким отказам не относятся.
fn sc_account_eligible(e: &anyhow::Error) -> bool {
  is_auth_error(e) || e.to_string().contains("HTTP 404") || reason_of(e) == Reason::Preview
    || e.downcast_ref::<Unplayable>().is_some_and(|u| {
      u.reason == Reason::Unavailable && matches!(u.message.as_str(), SC_PRIVATE_ACCESS | SC_GUEST_ACCESS)
    })
}

/// 401/403 от сервиса — ключ не подошёл (публичный client_id SoundCloud время от времени меняется).
fn is_auth_error(e: &anyhow::Error) -> bool {
  let t = e.to_string();
  t.contains("HTTP 401") || t.contains("HTTP 403")
}

/// Ошибку потока стоит повторить с `fresh`: только YouTube Music (протухшая или помеченная
/// visitorData, временный LOGIN_REQUIRED плеера).
pub fn retries_resolve(track_ref: &str) -> bool {
  crate::providers::registry::is_kind(track_ref, ServiceId::Yt, RefKind::Track)
}

#[cfg(test)]
mod tests {
  use super::*;

  #[tokio::test]
  async fn pending_synced_disconnect_leaves_the_new_session_and_storage_intact() {
    use crate::settings_profile_v2_scope::{Owner, Reviews};
    let reviews = Reviews::default();
    let owner = Owner::Account { namespace: "https://example.invalid".into(), id: "a".into() };
    reviews.change(owner.clone()).unwrap();
    let session = SyncSession::observe(&reviews).unwrap();
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "fixture".into(), oauth_token: None });
    let held = core.sc.read().await;
    let mut erased = false;
    let (result, _) = tokio::join!(biased;
      core.disconnect_checked("soundcloud", |_| { erased = true; Ok(()) }, Some(&session)),
      async {
        reviews.change(Owner::Guest).unwrap();
        reviews.change(owner).unwrap();
        drop(held);
      }
    );
    assert!(result.is_err());
    assert!(!erased);
    assert!(core.status().await.soundcloud.connected);
    core.disconnect_with("soundcloud", |_| { erased = true; Ok(()) }).await.unwrap();
    assert!(erased);
    assert!(!core.status().await.soundcloud.connected);
  }

  fn err_text<T>(r: Result<T>) -> String {
    match r {
      Ok(_) => panic!("ожидалась ошибка"),
      Err(e) => e.to_string(),
    }
  }

  #[tokio::test]
  async fn sc_missing_guest_access_can_use_the_connected_account() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "test".into(), oauth_token: Some("fixture".into()) });
    let calls = Mutex::new(Vec::new());
    let load = |creds: soundcloud::Creds| {
      let signed_in = creds.oauth_token.is_some();
      calls.lock().unwrap().push(signed_in);
      async move {
        let mut track = serde_json::json!({"id":7, "sharing":"public", "policy":"ALLOW"});
        if signed_in { track["streamable"] = Value::Bool(true); }
        check_sc_track(&track, "7", signed_in)?;
        Ok(Source::Hls { url: "fixture-account".into(), quality: "fixture".into() })
      }
    };
    for _ in 0..2 {
      let src = core.sc_resolve_using("sc:7", false, load).await.unwrap();
      assert!(matches!(src, Source::Hls { url, .. } if url == "fixture-account"));
      assert!(core.streams.lock().unwrap().is_empty());
    }
    assert_eq!(*calls.lock().unwrap(), [false, true, false, true]);
  }

  #[tokio::test]
  async fn sc_guest_denial_keeps_anonymous_and_expired_sessions_anonymous() {
    for token in [None, Some(String::new()), Some("expired".into())] {
      let stale = token.as_deref() == Some("expired");
      let core = Core::with_soundcloud(soundcloud::Creds { client_id: "test".into(), oauth_token: token });
      core.sc_stale.store(stale, Ordering::Release);
      let result = core.sc_resolve_using("sc:7", false, |c| async move {
        assert!(c.oauth_token.is_none());
        check_sc_track(&serde_json::json!({"id":7,"sharing":"public","policy":"ALLOW","streamable":false}), "7", false)?;
        panic!("гостевой запрос должен вернуть ошибку")
      }).await;
      assert_eq!(err_text(result), "SoundCloud: трек недоступен без входа");
    }
  }

  #[tokio::test]
  async fn sc_account_change_discards_the_pending_stream() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "test".into(), oauth_token: Some("fixture".into()) });
    let epoch = &core.sc_epoch;
    let result = core.sc_resolve_using("sc:7", false, |c| async move {
      if c.oauth_token.is_none() { return Err(unavailable(SC_GUEST_ACCESS)); }
      epoch.fetch_add(1, Ordering::AcqRel);
      Ok(Source::File { url: "fixture-obsolete".into(), quality: "fixture".into() })
    }).await;
    assert_eq!(err_text(result), "SoundCloud: аккаунт изменился");
    assert!(core.streams.lock().unwrap().is_empty());
  }

  #[test]
  fn account_fallback_never_treats_block_or_bad_authority_as_entitlement() {
    for signed_in in [false, true] {
      for track in [serde_json::json!({"id":7,"policy":"BLOCK"}), serde_json::json!({"id":8,"sharing":"private"})] {
        let denial = check_sc_track(&track, "7", signed_in).unwrap_err();
        assert!(!sc_account_eligible(&denial));
      }
    }
    assert!(!sc_account_eligible(&anyhow!(SC_GUEST_ACCESS)));
    assert!(!sc_account_eligible(&unavailable("SoundCloud: трек недоступен")));
    assert!(!sc_account_eligible(&unavailable("SoundCloud: поток недоступен без входа")));
    assert!(sc_account_eligible(&unavailable(SC_PRIVATE_ACCESS)));
    assert!(sc_account_eligible(&anyhow!("HTTP 404")));
    assert!(sc_account_eligible(&anyhow!("HTTP 401")));
    assert!(!sc_account_eligible(&anyhow!("HTTP 429")));
    assert!(!sc_account_eligible(&anyhow!("HTTP 451")));
    assert!(!sc_account_eligible(&anyhow!("HTTP 503")));
  }

  #[tokio::test]
  async fn stale_personal_account_stays_connected_and_public_creds_are_anonymous() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "fixture-id".into(), oauth_token: Some("fixture-token".into()) });
    core.sc_stale.store(true, Ordering::Release);
    let status = core.status().await;
    assert!(status.soundcloud.connected && status.soundcloud.reauth_required);
    let creds = core.sc_public_creds(false).await.unwrap();
    assert_eq!(creds.client_id, "fixture-id");
    assert!(creds.oauth_token.is_none());
    assert!(core.sc_uid().await.is_err());
  }

  #[tokio::test]
  async fn parallel_catalog_401s_share_one_refresh_without_using_personal_access() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "old".into(), oauth_token: Some("fixture".into()) });
    let calls = AtomicU64::new(0);
    let renewals = AtomicU64::new(0);
    let ready = tokio::sync::Barrier::new(8);
    let credentials = |renew: bool| {
      let (core, renewals) = (&core, &renewals);
      async move {
        if renew {
          renewals.fetch_add(1, Ordering::SeqCst);
          *core.sc_auto.write().await = Some("fresh".into());
        }
        core.sc_public_creds(false).await
      }
    };
    let request = |c: soundcloud::Creds| {
      assert!(c.oauth_token.is_none());
      let first = c.client_id == "old";
      let (calls, ready) = (&calls, &ready);
      async move {
        calls.fetch_add(1, Ordering::SeqCst);
        if first {
          ready.wait().await;
          bail!("HTTP 401");
        }
        Ok(())
      }
    };
    let results = futures_util::future::join_all((0..8).map(|_| core.with_sc_public_using(request, credentials))).await;
    assert!(results.into_iter().all(|r| r.is_ok()));
    assert_eq!(renewals.load(Ordering::SeqCst), 1);
    assert_eq!(calls.load(Ordering::SeqCst), 16);
    assert!(core.status().await.soundcloud.connected);
    core.disconnect_with("sc", |_| Ok(())).await.unwrap();
    assert!(core.sc_uid().await.unwrap().is_none());
    assert!(core.with_sc_personal::<(), _, _>("42", |_| async { panic!("личный импорт у гостя") }).await.is_err());
    core.with_sc_catalog(request).await.unwrap();
    assert_eq!(calls.load(Ordering::SeqCst), 17);
  }

  #[tokio::test]
  async fn legacy_sc_uid_allows_personal_request_without_a_second_profile_fetch() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "fixture".into(), oauth_token: Some("fixture".into()) });
    let (_, uid) = core.sc_uid_with(|_| async {
      Ok(Account { uid: Some("42".into()), ..Account::default() })
    }).await.unwrap().unwrap();
    let result = core.with_sc_personal(&uid, |creds| async move { Ok(creds.oauth_token.is_some()) }).await;
    assert!(result.unwrap());
    assert_eq!(core.sc_uid_with(|_| async { panic!("повторный запрос профиля") }).await.unwrap().unwrap().1, uid);
    assert!(core.with_sc_personal("43", |_| async { Ok(()) }).await.is_err());
  }

  #[tokio::test]
  async fn legacy_sc_uid_coalesces_simultaneous_library_requests() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "fixture".into(), oauth_token: Some("fixture".into()) });
    let calls = AtomicU64::new(0);
    let lookup = |_| async {
      calls.fetch_add(1, Ordering::Relaxed);
      tokio::task::yield_now().await;
      Ok(Account { uid: Some("42".into()), ..Account::default() })
    };
    let (a, b) = tokio::join!(core.sc_uid_with(lookup), core.sc_uid_with(lookup));
    assert_eq!(a.unwrap().unwrap().1, "42");
    assert_eq!(b.unwrap().unwrap().1, "42");
    assert_eq!(calls.load(Ordering::Relaxed), 1);
  }

  #[tokio::test]
  async fn legacy_sc_uid_discards_profile_after_disconnect() {
    let core = Core::with_soundcloud(soundcloud::Creds { client_id: "fixture".into(), oauth_token: Some("fixture".into()) });
    let result = core.sc_uid_with(|_| async {
      core.disconnect_with("soundcloud", |_| Ok(())).await?;
      Ok(Account { uid: Some("42".into()), ..Account::default() })
    }).await;
    assert!(result.is_err());
    assert!(core.sc.read().await.is_none());
  }

  #[test]
  fn old_stored_json_defaults_to_not_stale() {
    let value = serde_json::json!({"creds":{"client_id":"fixture-id","oauth_token":null},
      "account":Account::default()});
    let stored: Stored<soundcloud::Creds> = serde_json::from_value(value).unwrap();
    assert!(!stored.reauth_required);
  }

  #[test]
  fn provider_dispatch_by_id() {
    let core = Core::new_empty();
    assert_eq!(core.provider(ServiceId::Sc).unwrap().id(), ServiceId::Sc);
    assert_eq!(core.provider(ServiceId::Ym).unwrap().id(), ServiceId::Ym);
    assert_eq!(core.provider(ServiceId::Yt).unwrap().id(), ServiceId::Yt);
    assert!(core.provider(ServiceId::Vk).is_err(), "VK убран");
    assert_eq!(core.provider(ServiceId::Local).unwrap().id(), ServiceId::Local);
    assert_eq!(core.provider(ServiceId::Sp).unwrap().id(), ServiceId::Sp);
  }

  #[tokio::test]
  async fn local_stream_only_from_index() {
    use crate::local::fixtures::{temp_dir, write_wav};
    let core = Core::new_empty();
    let dir = temp_dir("svc-local");
    let path = dir.join("a.flac");
    write_wav(&path, 100);
    let r = crate::local::local_ref(&path);
    // не в индексе — «Файл не найден», путь из ref не читается
    assert_eq!(err_text(core.resolve(&r, false).await), local::NOT_FOUND);
    let f = crate::store::LocalFile {
      ref_: r.clone(),
      path: path.to_string_lossy().into_owned(),
      mtime: 0,
      size: 0,
      title: "T".into(),
      artist: String::new(),
      album: None,
      duration_ms: 0,
      cover_path: None, fingerprint: None,
    };
    core.local.replace(&[f]);
    match core.resolve(&r, false).await.unwrap() {
      Source::File { url, quality } => {
        assert_eq!(url, path.to_string_lossy());
        assert_eq!(quality, "FLAC · файл");
      }
      other => panic!("{other:?}"),
    }
    // файл удалили — сразу «не найден», без кэша
    std::fs::remove_file(&path).unwrap();
    assert_eq!(err_text(core.resolve(&r, false).await), local::NOT_FOUND);
    // у локальных нет страниц и похожих
    assert!(core.similar(&r, 5).await.unwrap().is_empty());
    assert!(core.search("x", "local", 5).await.unwrap().is_empty());
    let _ = std::fs::remove_dir_all(dir);
  }

  /// Яндекс: ни воспроизведение маркированного отрывка, ни его загрузка под ref целого трека.
  #[tokio::test]
  async fn yandex_preview_is_not_played_or_downloaded() {
    let core = Core::new_empty();
    let src = Source::File { url: "https://example.invalid/preview.mp3".into(), quality: "отрывок".into() };
    core.stub_own("ym:1", src, true);
    let e = core.resolve("ym:1", false).await.unwrap_err();
    assert_eq!(reason_of(&e), Reason::Unavailable);
    assert!(preview_of(&e).is_none());
    core.fallback.enabled.store(false, Ordering::Relaxed);
    let e = core.resolve_playable("ym:1", None, false, None).await.unwrap_err();
    assert_eq!(reason_of(&e), Reason::Unavailable);
    assert!(preview_of(&e).is_none());
    let e = core.resolve_for_download("ym:1").await.unwrap_err();
    assert_eq!(reason_of(&e), Reason::Preview);
  }

  #[tokio::test]
  async fn search_unknown_src_text() {
    let core = Core::new_empty();
    assert_eq!(err_text(core.search("x", "zz", 5).await), "неизвестный источник zz");
    // как и раньше, поиск принимает только короткий id
    assert_eq!(err_text(core.search("x", "soundcloud", 5).await), "неизвестный источник soundcloud");
    assert_eq!(err_text(core.search_more("x", "", 5).await), "неизвестный источник ");
  }

  #[tokio::test]
  async fn ref_dispatch_errors_unchanged() {
    let core = Core::new_empty();
    assert_eq!(err_text(core.artist_page("nocolon").await), "плохой ref nocolon");
    assert_eq!(err_text(core.artist_page("xx:1").await), "неизвестный исполнитель xx:1");
    assert_eq!(err_text(core.artist_tracks("sc:1").await), "неизвестный исполнитель sc:1");
    assert_eq!(err_text(core.artist_reposts("scalb:1", 20).await), "неизвестный исполнитель scalb:1");
    assert_eq!(err_text(core.artist_top("spalb:1", 5).await), "неизвестный исполнитель spalb:1");
    assert_eq!(err_text(core.artist_albums("scalb:1").await), "неизвестный исполнитель scalb:1");
    assert_eq!(err_text(core.album_page("sca:1").await), "неизвестный альбом sca:1");
    assert_eq!(err_text(core.album_page("spa:1").await), "неизвестный альбом spa:1");
    assert_eq!(err_text(core.similar("scpl:1", 5).await), "неизвестный трек scpl:1");
    assert_eq!(err_text(core.similar("sppl:1", 5).await), "неизвестный трек sppl:1");
    assert_eq!(err_text(core.service_playlist("pl_x").await), "плохой ref pl_x");
    assert_eq!(err_text(core.service_playlist("sc:1").await), "неизвестный плейлист sc:1");
    assert_eq!(err_text(core.service_playlist("sp:1").await), "неизвестный плейлист sp:1");
    assert_eq!(err_text(core.resolve("nocolon", false).await), "плохой ref nocolon");
    assert_eq!(err_text(core.resolve("scalb:1", false).await), "неизвестный источник в scalb:1");
    assert_eq!(err_text(core.resolve("spalb:1", false).await), "неизвестный источник в spalb:1");
  }

  /// Без Яндекса ветки ym дают понятную подсказку подключения, неверный ref остается ошибкой — без сети.
  #[tokio::test]
  async fn ym_dispatch_without_account() {
    let core = Core::new_empty();
    let not_connected = "Яндекс Музыка не подключена — открой Настройки → Сервисы";
    assert_eq!(err_text(core.search("x", "ym", 5).await), not_connected);
    assert_eq!(err_text(core.search_more("x", "ym", 5).await), not_connected);
    assert_eq!(err_text(core.artist_page("yma:1").await), not_connected);
    assert_eq!(err_text(core.artist_tracks("yma:1").await), not_connected);
    assert_eq!(err_text(core.artist_top("yma:1", 5).await), not_connected);
    assert_eq!(err_text(core.artist_albums("yma:1").await), not_connected);
    assert_eq!(err_text(core.album_page("ymalb:1").await), not_connected);
    assert_eq!(err_text(core.similar("ym:1", 5).await), not_connected);
    assert_eq!(err_text(core.service_playlist("ympl:42:1003").await), not_connected);
    // Лайки и обычный плейлист используют одну проверку подключенного аккаунта.
    assert_eq!(err_text(core.service_playlist("ympl:likes").await), not_connected);
    assert_eq!(err_text(core.service_playlist("ympl:42").await), "плохой ref ympl:42");
    assert_eq!(err_text(core.resolve("ym:1", false).await), "Яндекс Музыка не подключена");
    assert_eq!(err_text(core.resolve("ym:1", true).await), "Яндекс Музыка не подключена");
  }

  /// Убранный VK: старые `vk:` и `vkpl:` не ходят в сеть, а отвечают «недоступен» — резерв берёт трек
  /// в другом сервисе; поиск по VK — неизвестный источник.
  #[tokio::test]
  async fn retired_vk_is_unavailable() {
    let core = Core::new_empty();
    let gone = "VK Музыка убрана из Sonar";
    let e = core.resolve_own("vk:-1_2", false).await.unwrap_err();
    assert_eq!(e.to_string(), gone);
    assert_eq!(crate::providers::unplayable::reason_of(&e), crate::providers::unplayable::Reason::Unavailable, "резерв видит причину");
    assert_eq!(err_text(core.service_playlist("vkpl:1_2").await), gone);
    assert_eq!(err_text(core.album_page("vkalb:-1_2_ab").await), gone);
    assert_eq!(err_text(core.search("x", "vk", 5).await), gone);
    assert!(core.service_playlists("vk").await.unwrap().is_empty());
    assert!(core.disconnect("vk").await.is_err());
  }

  #[tokio::test]
  async fn service_playlists_accepts_short_id_and_key() {
    let core = Core::new_empty();
    for s in ["sc", "soundcloud", "ym", "yandex", "yt", "youtube", "vk"] {
      assert!(core.service_playlists(s).await.unwrap().is_empty(), "{s}");
    }
    assert_eq!(err_text(core.service_playlists("zz").await), "неизвестный сервис zz");
    // лайки SoundCloud без OAuth-токена — прежний текст
    assert_eq!(err_text(core.service_playlist("scpl:likes").await), "Нужен OAuth-токен SoundCloud");
  }

  #[tokio::test]
  async fn list_shape_empty() {
    let list = Core::new_empty().list().await;
    let ids: Vec<ServiceId> = list.iter().map(|e| e.info.id).collect();
    assert_eq!(ids, [ServiceId::Sc, ServiceId::Ym, ServiceId::Yt, ServiceId::Vk, ServiceId::Sp, ServiceId::Local]);
    assert!(list.iter().all(|e| !e.connected && e.account_name.is_none() && e.avatar_url.is_none() && e.premium.is_none()));
    let json = serde_json::to_value(&list).unwrap();
    let keys = [
      "id", "key", "name", "color", "icon", "icon_mono", "prefixes", "caps", "implemented", "connected", "account_name",
      "avatar_url", "premium", "reauth_required",
    ];
    for entry in json.as_array().unwrap() {
      let obj = entry.as_object().unwrap();
      let mut got: Vec<&str> = obj.keys().map(String::as_str).collect();
      let mut want = keys.to_vec();
      got.sort_unstable();
      want.sort_unstable();
      assert_eq!(got, want);
      assert_eq!(obj.get("reauth_required"), Some(&Value::Bool(false)));
    }
    assert_eq!(json[0]["id"], "sc");
    assert_eq!(json[0]["key"], "soundcloud");
    assert_eq!(json[0]["prefixes"]["playlist"], "scpl");
    assert_eq!(json[2]["caps"]["key"], true);
    assert_eq!(json[2]["implemented"], true);
    assert_eq!(json[3]["implemented"], false, "VK убран");
    assert_eq!(json[4]["implemented"], true);
    assert_eq!(json[5]["icon"], Value::Null);
    assert_eq!(json[5]["prefixes"]["album"], Value::Null);
  }

  #[tokio::test]
  async fn list_with_soundcloud() {
    let creds = soundcloud::Creds { client_id: "id".into(), oauth_token: None };
    let core = Core::with_soundcloud(creds);
    *core.sc.write().await = Some(Stored {
      creds: soundcloud::Creds { client_id: "id".into(), oauth_token: None },
      account: Account { name: Some("dj".into()), ..Account::default() },
      reauth_required: false,
    });
    let list = core.list().await;
    assert!(list[0].connected);
    assert_eq!(list[0].account_name.as_deref(), Some("dj"));
    assert!(!list[1].connected);
    assert!(list[2..].iter().all(|e| !e.connected));
    let st = core.status().await;
    assert!(st.soundcloud.connected && st.soundcloud.premium.is_none());
  }

  #[test]
  fn status_carries_premium() {
    let stored = Some(Stored { creds: (), account: Account { premium: Some(true), ..Account::default() }, reauth_required: false });
    assert_eq!(status(&stored).premium, Some(true));
    assert_eq!(status::<()>(&None).premium, None);
  }

  /// Без ключа Spotify ветки sp доходят до провайдера и отвечают «не подключён» — без сети.
  #[tokio::test]
  async fn sp_dispatch_without_account() {
    let core = Core::new_empty();
    let nc = spotify::NOT_CONNECTED;
    assert_eq!(err_text(core.search("x", "sp", 5).await), nc);
    assert_eq!(err_text(core.search_more("x", "sp", 5).await), nc);
    assert_eq!(err_text(core.artist_page("spa:1").await), nc);
    assert_eq!(err_text(core.artist_tracks("spa:1").await), nc);
    assert_eq!(err_text(core.album_page("spalb:1").await), nc);
    assert_eq!(err_text(core.service_playlist("sppl:1").await), nc);
    assert_eq!(err_text(core.service_playlist("sppl:likes").await), nc);
    // плейлисты аккаунта без ключа — пусто, похожих у Spotify нет
    assert!(core.service_playlists("spotify").await.unwrap().is_empty());
    assert!(core.similar("sp:1", 5).await.unwrap().is_empty());
  }

  /// Трек Spotify без Premium-сборки не играет, а просит резервный сервис — без паники и сети.
  #[cfg(not(feature = "spotify-playback"))]
  #[tokio::test]
  async fn sp_stream_needs_fallback() {
    let core = Core::new_empty();
    assert_eq!(err_text(core.resolve("sp:4uLU6hMCjMI75M1A2tKUQC", false).await), spotify::NEEDS_FALLBACK);
    *core.sp.write().await = Some(Stored {
      creds: spotify::Creds { sp_dc: "x".repeat(40) },
      account: Account { premium: Some(true), ..Account::default() },
      reauth_required: false,
    });
    assert_eq!(err_text(core.resolve("sp:4uLU6hMCjMI75M1A2tKUQC", true).await), spotify::NEEDS_FALLBACK);
  }

  #[test]
  fn check_verdict_tells_search_from_stream() {
    assert_eq!(check_verdict(Some("HTTP 401".into()), None), (false, Some("HTTP 401".into()), None));
    assert_eq!(check_verdict(None, Some(Err("HTTP 403".into()))), (false, Some("HTTP 403".into()), Some(false)), "API жив, поток нет");
    assert_eq!(check_verdict(None, Some(Ok(()))), (true, None, Some(true)));
    assert_eq!(check_verdict(None, None), (true, None, None), "сервис без потока — только поиск");
  }

  /// Без подключённых сервисов проверять нечего — и в сеть не ходим.
  #[tokio::test]
  async fn check_services_skips_disconnected() {
    assert!(Core::new_empty().check_services().await.is_empty());
  }

  #[tokio::test]
  async fn connect_spotify_rejects_garbage_without_network() {
    let core = Core::new_empty();
    assert_eq!(err_text(core.connect_spotify("  ").await), "Вставь значение cookie sp_dc с open.spotify.com");
    assert_eq!(err_text(core.connect_spotify("sp_dc=a b").await), "Вставь значение cookie sp_dc с open.spotify.com");
  }

  #[tokio::test]
  async fn status_and_list_show_spotify() {
    let core = Core::new_empty();
    *core.sp.write().await = Some(Stored {
      creds: spotify::Creds { sp_dc: "x".repeat(40) },
      account: Account { name: Some("F".into()), premium: Some(false), ..Account::default() },
      reauth_required: false,
    });
    let st = core.status().await;
    assert!(st.spotify.connected && st.spotify.premium == Some(false));
    let list = core.list().await;
    let sp = list.iter().find(|e| e.info.id == ServiceId::Sp).unwrap();
    assert!(sp.connected && sp.account_name.as_deref() == Some("F"));
    let json = serde_json::to_value(&st).unwrap();
    assert_eq!(json["spotify"]["name"], "F");
  }

  #[tokio::test]
  async fn disconnect_accepts_short_id() {
    let core = Core::new_empty();
    assert_eq!(err_text(core.disconnect("zz").await), "неизвестный сервис zz");
    assert_eq!(err_text(core.disconnect("").await), "неизвестный сервис ");
  }

  /// Без входа в YouTube Music библиотека пуста, «Лайки» просят подключить — без сети.
  #[tokio::test]
  async fn yt_library_without_account() {
    let core = Core::new_empty();
    assert!(core.service_playlists("youtube").await.unwrap().is_empty());
    assert_eq!(err_text(core.service_playlist("ytpl:likes").await), "YouTube Music не подключён — открой Настройки → Сервисы");
    assert!(!core.status().await.youtube.connected);
  }

  #[test]
  fn only_youtube_stream_is_retried() {
    assert!(retries_resolve("yt:q7mwXbOw58g"));
    for r in ["sc:1", "ym:2", "ytalb:MPREb_x", "ytpl:likes", "", "yt"] {
      assert!(!retries_resolve(r), "{r}");
    }
  }
}

#[cfg(test)]
mod live_twin {
  use super::*;

  #[tokio::test]
  #[ignore = "живые SoundCloud и Яндекс на ключах из keyring: печатает только формат"]
  async fn sc_tracks_play_from_yandex() {
    let core = Core::new();
    for q in ["EsDeeKid 4 Raws", "ONDA ANDAR FIRE", "kizaru дежавю", "lil peep star shopping"] {
      let found = core.search(q, "sc", 3).await.unwrap();
      let Some(t) = found.first() else { continue };
      let src = core.resolve(&t.ref_, false).await.unwrap();
      let quality = match src {
        Source::File { quality, .. } | Source::Hls { quality, .. } => quality,
      };
      println!("{q}: SC «{} — {}» → {quality}", t.artist, t.title);
    }
  }
}

#[cfg(test)]
mod yandex_lifecycle_tests {
  use super::*;

  fn stored(uid:&str) -> Stored<yandex::Creds> {
    Stored { creds:yandex::Creds {token:format!("fixture-{uid}")},
      account:Account {uid:Some(uid.into()), name:Some(uid.into()), ..Account::default()}, reauth_required:false }
  }

  async fn install(core:&Core, uid:&str) {
    let attempt=core.begin_yandex_login().await;
    core.commit_yandex(attempt,stored(uid),None,|_|Ok(())).await.unwrap();
  }

  #[tokio::test]
  async fn delayed_login_never_overwrites_newer_or_disconnected_account() {
    let core=Core::new_empty_for_tests();
    let old=core.begin_yandex_login().await;
    install(&core,"B").await;
    assert!(core.commit_yandex(old,stored("A"),None,|_|panic!("stale keyring write")).await.is_err());
    assert_eq!(core.ym.read().await.as_ref().unwrap().account.uid.as_deref(),Some("B"));
    let pending=core.begin_yandex_login().await;
    core.disconnect_with("ym",|_|Ok(())).await.unwrap();
    assert!(core.commit_yandex(pending,stored("C"),None,|_|panic!("stale keyring write")).await.is_err());
    assert!(core.ym.read().await.is_none());
  }

  #[tokio::test]
  async fn failed_keyring_write_preserves_admitted_generation() {
    let core=Core::new_empty_for_tests();
    install(&core,"A").await;
    let old=core.ym_generation();
    let ticket=core.begin_yandex_login().await;
    assert!(core.commit_yandex(ticket,stored("B"),None,|_|Err(anyhow!("fixture failure"))).await.is_err());
    assert_eq!(core.ym_generation(),old);
    assert_eq!(core.ym.read().await.as_ref().unwrap().account.uid.as_deref(),Some("A"));
  }

  #[tokio::test]
  async fn old_metadata_is_rejected_after_disconnect_reconnect_even_same_uid() {
    let core=Core::new_empty_for_tests();
    install(&core,"A").await;
    let old=core.ym_generation();
    let core_ref=&core;
    let delayed=core.with_ym(|snapshot| async move {
      assert_eq!(snapshot.account.uid.as_deref(),Some("A"));
      core_ref.disconnect_with("ym",|_|Ok(())).await.unwrap();
      install(core_ref,"A").await;
      Ok("old metadata")
    }).await;
    assert!(delayed.is_err());
    assert!(core.with_ym_at(Some(old),|_|async {panic!("old request must not start with the new token"); #[allow(unreachable_code)] Ok::<_,anyhow::Error>(())}).await.is_err());
    assert!(core.ym_write_fence(Some(old)).await.is_err());
  }

  #[tokio::test]
  async fn disconnected_cache_cannot_return_old_signed_url_or_stale_route() {
    let core=Core::new_empty_for_tests();
    install(&core,"A").await;
    let epoch=core.ym_generation();
    let url=Source::File {url:"https://fixture.invalid/signed-a".into(), quality:"fixture".into()};
    core.streams.lock().unwrap().insert("ym:42".into(),(url.clone(),Instant::now()));
    core.streams.lock().unwrap().insert("yt:fixture".into(),(url.clone(),Instant::now()));
    assert_eq!(core.resolve_own("ym:42",false).await.unwrap(),url);
    core.disconnect_with("ym",|_|Ok(())).await.unwrap();
    assert!(core.resolve_own("ym:42",false).await.is_err());
    assert_eq!(core.resolve_own("yt:fixture",false).await.unwrap(),url);
    install(&core,"B").await;
    assert!(core.resolve_own_at("ym:42",false,Some(epoch)).await.is_err());
    assert!(!core.streams.lock().unwrap().contains_key("ym:42"));
  }
}
