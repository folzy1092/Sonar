//! Команды для интерфейса (`invoke` из src/lib/api.ts). Ошибки — строкой, по-русски.

use crate::lyrics::{self, Lyrics};
use crate::media::{self, Media, MediaInfo};
use crate::providers::registry::{by_key, is_kind, likes_ref, RefKind, ServiceId, ServiceInfo};
use crate::providers::{soundcloud, yandex, AlbumPage, ArtistPage, SearchResults, ServicePlaylist, Source, Track};
use crate::services::{Core, PlaylistPage, ServiceEntry, ServiceStatus, ServicesStatus};
use crate::store::{like_kind, ListTrack, Play, PlayerState, Playlist, SnapshotLoad, Store};
use serde::Serialize;
use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use tauri::{Emitter, Manager, State};

type Res<T> = Result<T, String>;

fn err(e: impl std::fmt::Display) -> String {
  e.to_string()
}

pub struct Db(pub Mutex<Store>);
pub struct StreamPort(pub u16);

fn search_scope(expected: Option<&str>) -> Res<String> {
  crate::settings_profile::PROFILE_REVIEWS.with_scoped_owner(|_, token| {
    if expected.is_some_and(|old| old != token) {
      return Err(crate::settings_profile_v2_codec::ProfileError::Stale);
    }
    Ok(token.to_owned())
  }).map_err(|_| "Аккаунт изменился. Повтори поиск.".to_owned())
}

// Единый порядок блокировок с импортом. Ни одна из них не удерживается во время запроса.
pub(crate) fn search_write<T>(
  owners: &crate::settings_profile_v2_scope::Reviews, db: &Db, token: &str,
  apply: impl FnOnce(&mut Store, &str) -> Res<T>,
) -> Res<T> {
  owners.with_expected_owner(token, |owner| {
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(apply(&mut store, owner))
  }).map_err(|_| "Аккаунт изменился. Повтори поиск.".to_owned())?
}

fn ym_source_scope(core: &Core, src: &str) -> Option<u64> {
  by_key(src).filter(|s| s.id == ServiceId::Ym).map(|_| core.ym_generation())
}
fn ym_ref_scope(core: &Core, r: &str) -> Option<u64> {
  crate::providers::registry::parse_ref(r).filter(|(s, _)| s.id == ServiceId::Ym).map(|_| core.ym_generation())
}

#[tauri::command]
pub async fn services_status(core: State<'_, Arc<Core>>) -> Res<ServicesStatus> {
  Ok(core.status().await)
}

/// Дочитать ссылки на профили у аккаунтов, сохранённых до этого поля (один раз за запуск), и вернуть статус.
#[tauri::command]
pub async fn services_fill_links(core: State<'_, Arc<Core>>) -> Res<ServicesStatus> {
  core.fill_profile_links().await;
  Ok(core.status().await)
}

/// Настройки → Сервисы → «Проверить»: живы ли ключи и отвечают ли сервисы прямо сейчас.
#[tauri::command]
pub async fn check_services(core: State<'_, Arc<Core>>) -> Res<Vec<crate::services::ServiceCheck>> {
  crate::offline::guard()?;
  Ok(core.check_services().await)
}

#[tauri::command]
pub async fn connect_soundcloud(
  core: State<'_, Arc<Core>>,
  client_id: String,
  oauth_token: Option<String>,
) -> Res<ServiceStatus> {
  crate::offline::guard()?;
  core.connect_soundcloud(sc_creds(&client_id, oauth_token.as_deref())).await.map_err(err)
}

#[tauri::command]
pub async fn connect_yandex(app: tauri::AppHandle, core: State<'_, Arc<Core>>, token: String) -> Res<ServiceStatus> {
  crate::offline::guard()?;
  let connected = core.connect_yandex(ym_creds(&token)).await.map_err(err)?;
  let _ = app.emit("services-changed", ());
  Ok(connected)
}

/// Ключи SoundCloud как их вставили: без пробелов по краям и без `OAuth ` перед токеном.
fn sc_creds(client_id: &str, oauth_token: Option<&str>) -> soundcloud::Creds {
  soundcloud::Creds {
    client_id: client_id.trim().to_owned(),
    oauth_token: oauth_token.map(|t| t.trim().trim_start_matches("OAuth ").to_owned()).filter(|t| !t.is_empty()),
  }
}

fn ym_creds(token: &str) -> yandex::Creds {
  yandex::Creds { token: token.trim().to_owned() }
}

/// Ключи из формы «Вставить ключ» для своего сервиса.
#[derive(Debug)]
enum KeyCreds {
  Sc(soundcloud::Creds),
  Ym(yandex::Creds),
  /// Cookie music.youtube.com как вставили; разбирает и проверяет `Core::connect_youtube`.
  Yt(String),
  /// Cookie `sp_dc` как есть: разбор и проверка — в Core::connect_spotify.
  Sp(String),
}

/// Поля формы → ключи сервиса. Нет обязательного поля — пустая строка, её отклонит проверка
/// в Core прежним текстом. Чужие поля не смотрим. Значения полей в ошибки не попадают.
fn key_creds(info: &ServiceInfo, fields: &HashMap<String, String>) -> Res<KeyCreds> {
  let field = |name: &str| fields.get(name).map(String::as_str);
  match info.id {
    ServiceId::Sc => Ok(KeyCreds::Sc(sc_creds(field("client_id").unwrap_or(""), field("oauth_token")))),
    ServiceId::Ym => Ok(KeyCreds::Ym(ym_creds(field("token").unwrap_or("")))),
    ServiceId::Yt => Ok(KeyCreds::Yt(field("cookie").unwrap_or("").to_owned())),
    ServiceId::Sp => Ok(KeyCreds::Sp(field("sp_dc").unwrap_or("").to_owned())),
    _ => Err(format!("{}: пока не поддерживается", info.name)),
  }
}

/// Все сервисы реестра с состоянием подключения.
#[tauri::command]
pub async fn services_list(core: State<'_, Arc<Core>>) -> Res<Vec<ServiceEntry>> {
  Ok(core.list().await)
}

/// Подключить сервис по вставленному ключу (`service` — `sc` или `soundcloud` и т. д.).
#[tauri::command]
pub async fn connect_service_key(app: tauri::AppHandle, core: State<'_, Arc<Core>>, service: String, fields: HashMap<String, String>) -> Res<ServiceStatus> {
  crate::offline::guard()?;
  let info = by_key(&service).ok_or_else(|| format!("Неизвестный сервис: {service}"))?;
  let connected = match key_creds(info, &fields)? {
    KeyCreds::Sc(creds) => core.connect_soundcloud(creds).await,
    KeyCreds::Ym(creds) => core.connect_yandex(creds).await,
    KeyCreds::Yt(cookie) => core.connect_youtube(&cookie).await,
    KeyCreds::Sp(sp_dc) => core.connect_spotify(&sp_dc).await,
  }.map_err(err)?;
  if info.id == ServiceId::Ym { let _ = app.emit("services-changed", ()); }
  Ok(connected)
}

/// Подключить сервис в один клик: окно входа самого сервиса, ключи Sonar забирает сам (login.rs).
#[tauri::command]
pub async fn login_service(app: tauri::AppHandle, core: State<'_, Arc<Core>>, db: State<'_, Db>, service: String) -> Res<ServiceStatus> {
  crate::offline::guard()?;
  let core = core.inner().clone();
  let notify = app.clone();
  let key = by_key(&service).map(|s| s.key).unwrap_or(service.as_str());
  let connected = match key {
    // Яндекс — в браузере по умолчанию по коду; вход по коду недоступен — прежнее окно
    "yandex" => {
      let device = db.0.lock().unwrap().device_id().unwrap_or_else(|_| if cfg!(target_os = "macos") { "sonar-macos".into() } else { "sonar-windows".into() });
      let session = crate::cred_sync::Session::observe(&crate::settings_profile::PROFILE_REVIEWS).map_err(err)?;
      let ticket = core.begin_yandex_login().await;
      match crate::login::yandex_device(&app, &core, &device, ticket, &session).await {
        Ok(Some(s)) => Ok(s),
        Ok(None) => crate::login::yandex(app, core, ticket, &session).await,
        Err(e) => Err(e),
      }
    }
    "soundcloud" => crate::login::soundcloud(app, core).await,
    "youtube" => crate::login::youtube(app, core).await,
    "spotify" => crate::login::spotify(app, core).await,
    _ => Err(anyhow::anyhow!("Неизвестный сервис: {service}")),
  }.map_err(err)?;
  if key == "yandex" { let _ = notify.emit("services-changed", ()); }
  Ok(connected)
}

/// «Отмена» входа через браузер (Яндекс по коду).
#[tauri::command]
pub async fn cancel_login(core: State<'_, Arc<Core>>) -> Res<()> {
  crate::login::cancel();
  // The token may already be undergoing verification, outside the browser poller.
  core.begin_yandex_login().await;
  Ok(())
}

#[tauri::command]
pub async fn disconnect_service(app: tauri::AppHandle, core: State<'_, Arc<Core>>, service: String) -> Res<()> {
  // Core сам понимает и `sc`, и `soundcloud`; неизвестное — прежний текст с тем, что прислали
  let disconnected = core.disconnect(&service).await;
  // Also notify after keyring/site cleanup errors: admission in memory may have changed.
  if by_key(&service).is_some_and(|s| s.id == ServiceId::Ym) { let _ = app.emit("services-changed", ()); }
  disconnected.map_err(err)?;
  // вместе с ключами стираем и вход на сайте сервиса в окне входа, иначе «Войти» подхватит старый аккаунт;
  // не вышло — ошибка наверх (сервис уже отключён, но «Другой аккаунт» не должен открывать вход на старом)
  if let Some(info) = by_key(&service) {
    crate::login::wipe_site_login(&app, info.key).await.map_err(err)?;
  }
  Ok(())
}

#[tauri::command]
pub async fn search(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  q: String,
  src: String,
  limit: Option<u32>,
  scope_token: Option<String>,
) -> Res<Vec<Track>> {
  crate::offline::guard()?;
  if crate::providers::links::catalog_address(&q) { return Err("Укажи название и исполнителя без ссылок (до 512 символов).".into()); }
  let token = search_scope(scope_token.as_deref())?;
  let epoch = ym_source_scope(&core, &src);
  let tracks = core.search_at(q.trim(), &src, limit.unwrap_or(30), epoch).await.map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, _| store.upsert_tracks(&tracks).map_err(err))?;
  Ok(tracks)
}

#[derive(Serialize)]
pub struct StreamUrl {
  /// Только сведения о звуке для плеера. Не передаём исходный URL или путь к файлу.
  signal: StreamSignal,
  preview: bool,
  kind: &'static str,
  url: String,
  /// Что реально играет: «AAC 160», «MP3 320», «FLAC», «Opus 160 · YouTube Music».
  quality: String,
  /// Играет не со своего сервиса: откуда и почему (для всплывашки «Играет из …»).
  via: Option<crate::services::fallback::Via>,
  /// Откуда играет — только когда у трека выбран «Играть из» (в «Авто» плашка как раньше): плашка пишет
  /// сервис и у своего. Из кэша — выбранный: при смене выбора копия в кэше удаляется.
  source: Option<ServiceId>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct StreamSignal {
  cached: bool,
  service: Option<ServiceId>,
  container: Option<&'static str>,
}

fn audio_container(mime: &str) -> Option<&'static str> {
  match mime.split(';').next()?.trim().to_ascii_lowercase().as_str() {
    "audio/x-flac" | "audio/flac" => Some("FLAC"),
    "audio/aac" | "audio/aacp" => Some("AAC"),
    "audio/mpeg" => Some("MPEG Audio"),
    "audio/mp4" | "audio/x-m4a" => Some("MP4"),
    "audio/webm" => Some("WebM"),
    "audio/ogg" | "application/ogg" => Some("Ogg"),
    "audio/wav" | "audio/x-wav" => Some("WAV"),
    _ => None,
  }
}

/// Адрес на локальном аудио-сервере для `<audio>` (file) или hls.js (hls). Свой сервис трек не
/// отдаёт — тот же трек из резервного (`audio.fallback`). `track` — трек из интерфейса: по нему
/// ищется замена, если в кэше треков его нет.
#[tauri::command]
pub async fn stream_url(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  port: State<'_, StreamPort>,
  track_ref: String,
  track: Option<Track>,
) -> Res<StreamUrl> {
  if let Some(stream) = cached_stream(&db, port.0, &track_ref, crate::offline::is_on()) {
    let epoch = core.ym_generation();
    let (meta, censor, pin) = {
      let db = db.0.lock().unwrap();
      let meta = track.clone().or_else(|| db.tracks(&[track_ref.clone()]).ok().and_then(|rows| rows.into_iter().next()));
      let censor = db.setting("service.yandex.censor_tracks").ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false);
      let pin = db.track_source(&track_ref).unwrap_or(None);
      (meta, censor, pin)
    };
    if meta.as_ref().is_some_and(|t| t.ref_ == track_ref &&
      crate::providers::yandex::defer_cached_edition(t, censor, crate::offline::is_on(), pin.is_some() && pin != Some(ServiceId::Ym),
        crate::track_cache::is_pinned(&track_ref))) {
      let preferred = playable_url(&core, &db, port.0, &track_ref, meta, false, None, true).await;
      if core.ym_generation() != epoch {
        return Err("Настройка источника изменилась, повтори загрузку.".into());
      }
      // A user download pinned while the lookup was pending keeps the exact selected audio.
      if crate::track_cache::is_pinned(&track_ref) || crate::offline::is_on() {
        return cached_stream(&db, port.0, &track_ref, crate::offline::is_on()).ok_or_else(|| OFFLINE_MISSING.into());
      }
      let (current, current_pin) = {
        let db = db.0.lock().unwrap();
        (db.setting("service.yandex.censor_tracks").ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false),
         db.track_source(&track_ref).unwrap_or(None))
      };
      if current != censor || current_pin != pin {
        return Err("Настройка источника изменилась, повтори загрузку.".into());
      }
      if !crate::offline::is_on() {
        if let Ok(alternate) = preferred { return Ok(alternate); }
      }
    }
    return Ok(stream);
  }
  // офлайн: свои файлы с диска играют, всё прочее — только из кэша (выше)
  if crate::offline::is_on() && !crate::local::is_local_ref(&track_ref) {
    return Err(OFFLINE_MISSING.into());
  }
  playable_url(&core, &db, port.0, &track_ref, track, false, None, false).await
}

/// Ошибка плеера в офлайне: трека нет на диске (не сетевая — `docs/OFFLINE.md` §6.6).
const OFFLINE_MISSING: &str = "Нет в офлайне — скачай трек, пока есть сеть";

pub(crate) fn cached_stream(db: &Db, port: u16, track_ref: &str, offline: bool) -> Option<StreamUrl> {
  let (cached_ref, mime) = cached_file(db, track_ref, offline)?;
  let quality = match mime.as_str() {
    "audio/flac" | "audio/x-flac" => "FLAC · кэш",
    "audio/mp4" | "audio/aac" => "AAC · кэш",
    "audio/webm" => "Opus · кэш",
    _ => "MP3 · кэш",
  };
  // /file читает кэш по одному ref без базы. Исходный ref остаётся в очереди и настройках.
  let url = crate::stream::track_url(port, "file", &cached_ref);
  let source = db.0.lock().unwrap().track_source(track_ref).unwrap_or(None);
  let service = if cached_ref != track_ref {
    crate::providers::registry::parse_ref(&cached_ref).map(|(i, _)| i.id)
  } else {
    // Кэш под исходным ref мог быть получен из резерва. Без сохранённого источника не угадываем сервис.
    source
  };
  let signal = StreamSignal { cached: true, service, container: audio_container(&mime) };
  Some(StreamUrl { signal, preview: false, kind: "file", url, quality: quality.into(), via: None, source })
}

/// В офлайне проигранная ранее замена может лежать под собственным ref.
fn cached_file(db: &Db, track_ref: &str, offline: bool) -> Option<(String, String)> {
  if crate::local::is_local_ref(track_ref) {
    return None;
  }
  let lookup = |r: &str| crate::track_cache::lookup(r).map(|(_, mime, _)| (r.to_owned(), mime));
  if let Some(hit) = lookup(track_ref) {
    return Some(hit);
  }
  if !offline {
    return None;
  }
  let aliases = db.0.lock().unwrap().track_aliases(track_ref).unwrap_or_else(|e| {
    log::warn!("[offline] track_alias {track_ref}: {e}");
    Vec::new()
  });
  aliases.iter().filter_map(|a| a.alias_ref.as_deref()).filter(|r| !crate::local::is_local_ref(r)).find_map(lookup)
}

/// Свой поток открылся, но не играет (ошибка `<audio>` после повтора) — тот же трек из резервного
/// сервиса. Замены нет — ошибка, и плеер идёт дальше по очереди.
#[tauri::command]
pub async fn stream_fallback(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  port: State<'_, StreamPort>,
  track_ref: String,
  track: Option<Track>,
  ended_preview: Option<String>,
) -> Res<StreamUrl> {
  crate::offline::guard()?;
  playable_url(&core, &db, port.0, &track_ref, track, true, ended_preview.as_deref(), false).await
}

/// «Поделиться»: тот же трек в YouTube Music, SoundCloud и Яндексе для ссылки на сайт
/// (`services/share.rs`, не дольше `SHARE_TIMEOUT`). В офлайне — пусто: делимся тем, что знаем.
#[tauri::command]
pub async fn share_twins(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  track_ref: String,
  track: Option<Track>,
) -> Res<crate::services::share::ShareTwins> {
  if crate::offline::is_on() {
    return Ok(Default::default());
  }
  let (known, meta) = {
    let db = db.0.lock().unwrap();
    let known = db.track_aliases(&track_ref).unwrap_or_default();
    let meta = track.or_else(|| db.tracks(std::slice::from_ref(&track_ref)).ok().and_then(|t| t.into_iter().next()));
    (known, meta)
  };
  let epoch = core.ym_generation();
  core.fallback.remember(&known);
  let mut twins = core.share_twins(&track_ref, meta.as_ref()).await;
  let _ym = core.ym_write_fence(Some(epoch)).await.map_err(err)?;
  let writes = core.fallback.take_writes();
  let mut db = db.0.lock().unwrap();
  if !writes.is_empty() {
    if let Err(e) = db.apply_track_alias_writes(&writes) {
      log::warn!("[share] track_alias {track_ref}: {e}");
    }
  }
  // у пар из памяти ссылки нет — берём из кэша треков
  let missing: Vec<String> = twins.refs.iter().filter(|(k, _)| !twins.urls.contains_key(*k)).map(|(_, r)| r.clone()).collect();
  if !missing.is_empty() {
    for t in db.tracks(&missing).unwrap_or_default() {
      if let (Some(url), Some(key)) = (t.url, twins.refs.iter().find(|(_, r)| **r == t.ref_).map(|(k, _)| k.clone())) {
        twins.urls.insert(key, url);
      }
    }
  }
  Ok(twins)
}

async fn playable_url(
  core: &Core, db: &Db, port: u16, track_ref: &str, track: Option<Track>, broken: bool, ended_preview: Option<&str>,
  edition_only: bool,
) -> Res<StreamUrl> {
  let (known, meta, pin, censor, edition_revision, edition_profile) = {
    let db = db.0.lock().unwrap();
    let known = db.track_aliases(track_ref).unwrap_or_else(|e| {
      log::warn!("[fallback] track_alias {track_ref}: {e}");
      Vec::new()
    });
    let meta = track.or_else(|| db.tracks(&[track_ref.to_owned()]).ok().and_then(|t| t.into_iter().next()));
    let pin = db.track_source(track_ref).unwrap_or_else(|e| {
      log::warn!("[fallback] track_prefs.source {track_ref}: {e}");
      None
    });
    let censor = db.setting("service.yandex.censor_tracks").ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false);
    (known, meta, pin, censor, core.edition_route_revision(), crate::account::playback_generation())
  };
  let epoch = core.ym_generation();
  core.fallback.remember(&known);
  // YouTube Music не открылся — ещё раз с новой visitorData, причина — в журнал ошибок
  let mut edition = None;
  if !broken && ended_preview.is_none() && (pin.is_none() || pin == Some(ServiceId::Ym)) {
    use crate::providers::yandex::{edition_query, needs_edition, needs_unmarked_probe, preferred_edition};
    if let Some(track) = meta.as_ref().filter(|t| t.ref_ == track_ref && needs_edition(t, censor)) {
      let query = edition_query(track);
      let result = if !censor && needs_unmarked_probe(track) {
        core.unmarked_edition_rows(&query, epoch).await
      } else {
        core.search_at(&query, "ym", 12, Some(epoch)).await
      };
      if let Ok(rows) = result {
        if let Some(alternate) = preferred_edition(track, rows, censor).filter(|_| {
          !crate::offline::is_on() && db.0.lock().unwrap().setting("service.yandex.censor_tracks")
            .ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false) == censor
        }) {
          if let Ok(src @ Source::File { .. }) = core.resolve_own_retrying_at(&alternate.ref_, Some(epoch)).await {
            if !crate::offline::is_on() && db.0.lock().unwrap().setting("service.yandex.censor_tracks")
              .ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false) == censor {
              edition = Some((alternate, src));
            }
          }
        }
      }
    }
  }
  if edition_only && edition.is_none() {
    return Err("Нет подтверждённой альтернативной редакции.".into());
  }
  let alternate_ref = edition.as_ref().map(|(track, _)| track.ref_.clone());
  let played = if let Some((track, source)) = edition {
    Ok(crate::services::fallback::Played {
      source, preview: false,
      via: Some(crate::services::fallback::Via { ref_: track.ref_.clone(), service: ServiceId::Ym,
        from: ServiceId::Ym, reason: crate::providers::unplayable::Reason::Preferred }),
      found: Some(track),
    })
  } else { match ended_preview {
    Some(ended) => core.after_preview(track_ref, meta.as_ref(), ended).await,
    None => core.resolve_playable(track_ref, meta.as_ref(), broken, pin).await,
  }};
  // Protect any Yandex source/alias result and linearize pending positive offline mappings.
  let ym_related = track_ref.starts_with("ym:") || ended_preview.is_some_and(|r|r.starts_with("ym:")) || played.as_ref().is_ok_and(|p| p.via.as_ref().is_some_and(|v| v.service == ServiceId::Ym));
  let _ym = core.ym_write_fence(ym_related.then_some(epoch)).await.map_err(err)?;
  let mut edition_ticket = None;
  if ym_related {
    let db = db.0.lock().unwrap();
    let current_censor = db.setting("service.yandex.censor_tracks").ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false);
    let current_pin = db.track_source(track_ref).unwrap_or(None);
    if !crate::providers::yandex::edition_request_current(censor, current_censor, current_pin == pin,
      crate::offline::is_on(), alternate_ref.is_some()) {
      return Err("Настройка источника изменилась, повтори загрузку.".into());
    }
    if let Some(alternate) = alternate_ref.as_deref() {
      if crate::track_cache::is_pinned(track_ref) {
        return Err("Настройка источника изменилась, повтори загрузку.".into());
      }
      edition_ticket = Some(core.issue_edition_route(track_ref, alternate, epoch, edition_profile, edition_revision).map_err(err)?);
      log::debug!("[ym-edition] selected {track_ref} -> {alternate}");
    }
  }
  // найденные пары, «не нашлось» и переставшие играть — на диск, даже когда замены нет
  let writes = core.fallback.take_writes();
  if !writes.is_empty() {
    if let Err(e) = db.0.lock().unwrap().apply_track_alias_writes(&writes) {
      log::warn!("[fallback] track_alias {track_ref}: {e}");
    }
  }
  let played = played.map_err(err)?;
  {
    let mut db = db.0.lock().unwrap();
    if let Some(t) = &played.found {
      if let Err(e) = db.upsert_tracks(std::slice::from_ref(t)) {
        log::warn!("[fallback] трек замены {}: {e}", t.ref_);
      }
    }
  }
  let local_container = match &played.source {
    Source::File { url, .. } if crate::local::is_local_ref(track_ref) =>
      audio_container(crate::local::audio_mime(std::path::Path::new(url))),
    _ => None,
  };
  let (kind, path, quality) = match played.source {
    Source::File { quality, .. } => ("file", "file", quality),
    Source::Hls { quality, .. } => ("hls", "hls", quality),
  };
  let own = crate::providers::registry::parse_ref(track_ref).map(|(i, _)| i.id);
  let source = pin.and_then(|_| played.via.as_ref().map(|v| v.service).or(own));
  let mut url = match edition_ticket {
    Some(ticket) => crate::stream::edition_url(port, &ticket),
    None => crate::stream::track_url(port, path, track_ref),
  };
  // Под исходным ref уже мог лежать прослушанный отрывок.
  if ended_preview.is_some() { url.push_str("&continuation=true"); }
  let service = played.via.as_ref().map(|v| v.service).or(own);
  let signal = StreamSignal {
    cached: false, service, container: local_container,
  };
  Ok(StreamUrl { signal, preview: played.preview, kind, url, quality, via: played.via, source })
}

#[derive(Serialize)]
pub struct TrackSources {
  /// Где трек есть: свой сервис (если отдаёт поток) и найденные двойники, в порядке реестра.
  services: Vec<ServiceId>,
  /// Что выбрано сейчас (None — «Авто»).
  pinned: Option<ServiceId>,
}

/// «Играть из» в меню трека: на каких сервисах он есть (двойники — как у резерва: пары из `track_alias` или
/// поиск, найденное — туда же). В офлайне не ищем: только выбранное.
#[tauri::command]
pub async fn track_sources(core: State<'_, Arc<Core>>, db: State<'_, Db>, track_ref: String, track: Option<Track>) -> Res<TrackSources> {
  let (known, meta, pinned) = {
    let db = db.0.lock().unwrap();
    let known = db.track_aliases(&track_ref).unwrap_or_default();
    let meta = track.or_else(|| db.tracks(std::slice::from_ref(&track_ref)).ok().and_then(|t| t.into_iter().next()));
    (known, meta, db.track_source(&track_ref).map_err(err)?)
  };
  if crate::offline::is_on() {
    return Ok(TrackSources { services: Vec::new(), pinned });
  }
  let epoch = core.ym_generation();
  core.fallback.remember(&known);
  let mut services = core.play_sources(&track_ref, meta.as_ref()).await;
  let _ym = core.ym_write_fence(Some(epoch)).await.map_err(err)?;
  let writes = core.fallback.take_writes();
  if !writes.is_empty() {
    if let Err(e) = db.0.lock().unwrap().apply_track_alias_writes(&writes) {
      log::warn!("[sources] track_alias {track_ref}: {e}");
    }
  }
  // выбранное, но сейчас не нашедшееся (поиск не успел, сервис отключили) — в списке, чтобы его было видно
  if let Some(p) = pinned.filter(|p| !services.contains(p)) {
    services.push(p);
  }
  Ok(TrackSources { services, pinned })
}

/// Общий поиск: двойники первых чужих строк выдачи в приоритетном сервисе (`search.preferred`).
/// Ответ — `{ "<ref исходного трека>": <Track двойника>, … }`; нет двойника — ключа нет. Закреплённые
/// «Играть из» треки не трогаем. Офлайн и неизвестный сервис — пустой ответ. Найденное — в `tracks`,
/// пары (и «нет») — в `track_alias`.
#[tauri::command]
pub async fn preferred_twins(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  tracks: Vec<Track>,
  service: String,
  scope_token: Option<String>,
) -> Res<BTreeMap<String, Track>> {
  let Some(svc) = by_key(&service).map(|s| s.id).filter(|s| *s != ServiceId::Local) else {
    return Ok(BTreeMap::new());
  };
  if crate::offline::is_on() {
    return Ok(BTreeMap::new());
  }
  let token = search_scope(scope_token.as_deref())?;
  let epoch = (svc == ServiceId::Ym || tracks.iter().any(|t| t.ref_.starts_with("ym:"))).then(|| core.ym_generation());
  let mut cached = BTreeMap::new();
  let mut rest: Vec<Track> = Vec::new();
  {
    let db = db.0.lock().unwrap();
    let free = crate::services::priority::unpinned(tracks, |r| matches!(db.track_source(r), Ok(Some(_))));
    for t in crate::services::priority::candidates(&free, svc) {
      core.fallback.remember(&db.track_aliases(&t.ref_).unwrap_or_default());
      let lookup = |r: &str| db.tracks(&[r.to_owned()]).ok().and_then(|v| v.into_iter().next());
      match crate::services::priority::cached_twin(&core.fallback, &t.ref_, svc, lookup) {
        Some(twin) => {
          cached.insert(t.ref_.clone(), twin);
        }
        None => rest.push(t.clone()),
      }
    }
  }
  let found = core.preferred_twins(&rest, svc).await;
  let _ym = core.ym_write_fence(epoch).await.map_err(err)?;
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |db, _| {
    let writes = core.fallback.take_writes();
    if !writes.is_empty() {
      if let Err(e) = db.apply_track_alias_writes(&writes) {
        log::warn!("[preferred] track_alias: {e}");
      }
    }
    let new: Vec<Track> = found.values().cloned().collect();
    if !new.is_empty() {
      if let Err(e) = db.upsert_tracks(&new) {
        log::warn!("[preferred] tracks: {e}");
      }
    }
    Ok(())
  })?;
  cached.extend(found);
  Ok(cached)
}

/// Закрепить сервис за треком (`service` — ключ, None — «Авто»). Поменялось — копия в автокэше уходит:
/// в ней звук прежнего сервиса.
#[tauri::command]
pub fn set_track_source(core: State<'_, Arc<Core>>, db: State<'_, Db>, track_ref: String, service: Option<String>) -> Res<()> {
  let pin = service.as_deref().and_then(crate::services::fallback::pin_of);
  let store = db.0.lock().unwrap();
  if store.set_track_source(&track_ref, pin).map_err(err)? {
    core.invalidate_edition_source(&track_ref);
    crate::track_cache::forget(&track_ref);
  }
  Ok(())
}

/// Свои теги настроения трека (меню трека → «Настроение»).
#[tauri::command]
pub fn track_moods(db: State<'_, Db>, track_ref: String) -> Res<Vec<String>> {
  db.0.lock().unwrap().track_moods(&track_ref).map_err(err)
}

/// Поставить свои теги настроения (пусто — снять все); неизвестные ключи отбрасываются.
#[tauri::command]
pub fn set_track_moods(db: State<'_, Db>, track_ref: String, moods: Vec<String>) -> Res<Vec<String>> {
  let store = db.0.lock().unwrap();
  store.set_track_moods(&track_ref, &moods).map_err(err)?;
  store.track_moods(&track_ref).map_err(err)
}

/// «Волна офлайн»: следующие треки волны — в кэш треков заранее (фоном, по одному; новый вызов
/// отменяет старый). Кэш выключен — ничего не делает.
#[tauri::command]
pub fn prefetch_tracks(core: State<'_, Arc<Core>>, refs: Vec<String>) {
  if !crate::track_cache::enabled() || crate::offline::is_on() {
    return;
  }
  let refs: Vec<String> = refs.into_iter().take(20).collect();
  tauri::async_runtime::spawn(crate::stream::prefetch(core.inner().clone(), refs));
}

#[tauri::command]
pub fn cache_tracks(db: State<'_, Db>, tracks: Vec<Track>) -> Res<()> {
  db.0.lock().unwrap().upsert_tracks(&tracks).map_err(err)
}

fn with_player<T>(db: &Db, account: &str, scope_token: &str, run: impl FnOnce(&Store) -> anyhow::Result<T>) -> Res<T> {
  crate::settings_profile::PROFILE_REVIEWS.with_player(scope_token, account, || {
    run(&db.0.lock().unwrap()).map_err(err)
  }).map_err(|_| "Сессия сменилась — повтори".to_string())?
}

/// Порядок и позиция относятся к тому же входу, что и запрос «сейчас играет».
#[tauri::command]
pub fn save_player_state(app: tauri::AppHandle, db: State<'_, Db>, state: PlayerState, duration_ms: Option<u64>,
  account: String, scope_token: String, extra: Option<serde_json::Value>) -> Res<()> {
  with_player(&db, &account, &scope_token, |s| {
    s.save_player_state(&state)?;
    if let Some(value) = &extra { s.set_setting("player.queue_extra", value)?; }
    Ok(())
  })?;
  crate::now_push::spawn(app, state, duration_ms, scope_token);
  Ok(())
}

#[tauri::command(async)]
pub fn player_snapshot_save(db: State<'_, Db>, account: String, scope_token: String, seq: u64, body: String) -> Res<bool> {
  with_player(&db, &account, &scope_token, |s| s.snapshot_save(&account, seq, &body))
}

/// Чтение увеличивает счётчик попыток. Проверка входа нужна и здесь.
#[tauri::command(async)]
pub fn player_snapshot_load(db: State<'_, Db>, account: String, scope_token: String) -> Res<SnapshotLoad> {
  with_player(&db, &account, &scope_token, |s| s.snapshot_load(&account))
}

#[tauri::command(async)]
pub fn player_snapshot_restored(db: State<'_, Db>, account: String, scope_token: String) -> Res<()> {
  with_player(&db, &account, &scope_token, |s| s.snapshot_restored(&account))
}

/// Общая очистка доступна только нативному выходу.
#[tauri::command(async)]
pub fn player_snapshot_clear(db: State<'_, Db>, account: String, scope_token: String) -> Res<()> {
  with_player(&db, &account, &scope_token, |s| s.snapshot_clear(Some(&account)))
}

/// Сколько ref берём за один вызов `fill_tracks` (фронт шлёт пачки по 20).
const FILL_TRACKS_MAX: usize = 50;

/// Дозаполнение обложки и длительности по ref (только `sc:` и `ym:`, тем же сервисом, что играет):
/// найденное — в кэш `tracks` (лайкнутые уходят синком), ответ — свежие карточки и ref, которые не спросились.
#[tauri::command]
pub async fn fill_tracks(core: State<'_, Arc<Core>>, db: State<'_, Db>, refs: Vec<String>) -> Res<crate::services::backfill::TrackMeta> {
  crate::offline::guard()?;
  let refs: Vec<String> = refs.into_iter().filter(|r| crate::services::backfill::can_backfill(r)).take(FILL_TRACKS_MAX).collect();
  if refs.is_empty() {
    return Ok(Default::default());
  }
  let epoch = refs.iter().any(|r| r.starts_with("ym:")).then(|| core.ym_generation());
  let mut meta = core.track_meta(&refs).await;
  let _ym = if epoch.is_some() {
    match core.ym_write_fence(epoch).await {
      Ok(guard) => Some(guard),
      Err(_) => {
        meta.tracks.retain(|t| !t.ref_.starts_with("ym:"));
        for r in refs.iter().filter(|r| r.starts_with("ym:")) {
          if !meta.failed.contains(r) { meta.failed.push(r.clone()); }
        }
        None
      }
    }
  } else { None };
  if !meta.tracks.is_empty() {
    db.0.lock().unwrap().apply_backfill(&meta.tracks).map_err(err)?;
  }
  Ok(meta)
}

#[derive(Serialize)]
pub struct Restored {
  state: PlayerState,
  tracks: Vec<Track>,
  extra: Option<serde_json::Value>,
}

/// Последнее состояние плеера + треки очереди из кэша (для «Восстановления при запуске»).
#[tauri::command]
pub fn load_player_state(db: State<'_, Db>, account: String, scope_token: String) -> Res<Option<Restored>> {
  with_player(&db, &account, &scope_token, |store| {
    let Some(state) = store.player_state()? else { return Ok(None) };
    let tracks = store.tracks(&state.queue)?;
    let extra = store.setting("player.queue_extra")?;
    Ok(Some(Restored { state, tracks, extra }))
  })
}

#[tauri::command]
pub fn record_play(db: State<'_, Db>, play: Play, account: String, scope_token: String) -> Res<()> {
  with_player(&db, &account, &scope_token, |s| s.add_play(&play))
}

#[tauri::command]
pub fn collection_folders(db: State<'_, Db>, scope_token: String, expected: Option<HashMap<String, String>>,
                          changes: Option<HashMap<String, String>>) -> Res<(bool, HashMap<String, String>)> {
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, |store, _| {
    let ok = match (expected, changes) {
      (Some(old), Some(edits)) => store.edit_collection_folders(&old, &edits).map_err(err)?,
      (None, None) => true,
      _ => false,
    };
    Ok((ok, store.collection_folders().map_err(err)?))
  })
}

#[tauri::command]
pub fn get_setting(db: State<'_, Db>, key: String) -> Res<Option<serde_json::Value>> {
  db.0.lock().unwrap().setting(&key).map_err(err)
}

/// Штатные runtime-параметры, которые относятся только к текущей установке. Вызывается
/// после коммита локального профиля, без обычного set_setting, синка и запуска источника.
pub(crate) fn apply_profile_runtime(
  window:&tauri::WebviewWindow,core:&Arc<Core>,settings:&crate::settings_profile_v2_codec::Pairs,
) {
  let app=window.app_handle();
  for (key,value) in settings {
    match key.as_str() {
      "appearance.scale_window" => {
        if let Some(percent)=value.as_f64() {crate::zoom::set(window,"window",percent)}
      }
      "appearance.scale_fullscreen" => {
        if let Some(percent)=value.as_f64() {crate::zoom::set(window,"fullscreen",percent)}
      }
      "appearance.app_icon" => crate::app_icon::apply(app,value.as_str().unwrap_or(crate::app_icon::DEFAULT)),
      "system.tray" => crate::tray::HIDE_ON_CLOSE.store(value.as_bool().unwrap_or(true),Ordering::Relaxed),
      "system.power_saving" => crate::background::set_enabled(crate::background::enabled_from_setting(Some(value)),Some(window)),
      "audio.sc_via_yandex" => core.sc_via_yandex.store(value.as_bool().unwrap_or(false),Ordering::Relaxed),
      "audio.fallback" => core.fallback.enabled.store(value.as_bool().unwrap_or(true),Ordering::Relaxed),
      "audio.fallback_order" => core.fallback.set_order(crate::services::fallback::parse_order(Some(value))),
      _ => {}
    }
  }
}

#[tauri::command]
pub fn set_setting(
  app: tauri::AppHandle,
  core: State<'_, Arc<Core>>,
  discord: State<'_, Arc<crate::discord::Discord>>,
  obs: State<'_, Arc<crate::obs::Obs>>,
  db: State<'_, Db>,
  key: String,
  value: serde_json::Value,
  scope_token: Option<String>,
) -> Res<()> {
  if matches!(key.as_str(), "notify.releases_seen" | "notify.releases_toasted") {
    return search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, scope_token.as_deref().unwrap_or(""),
      |store, _| store.set_setting(&key, &value).map_err(err));
  }
  if key == "sync.server" {
    // Смена origin инвалидирует уже показанное подтверждение и идет под тем же
    // замком, что нативный commit профиля. Обычная запись настроек не меняется.
    return crate::settings_profile::PROFILE_REVIEWS.session_update(||{
      let written=db.0.lock().unwrap().set_device_option(&key,&value).map_err(err);
      let owner=written.is_ok().then(||{
        crate::account::profile_origin_changed();
        crate::settings_profile_v2_scope::Owner::Unknown
      });
      (owner,written)
    });
  }
  let flag = |a: &std::sync::atomic::AtomicBool| {
    a.store(value.as_bool().unwrap_or(true), Ordering::Relaxed);
    discord.refresh();
  };
  match key.as_str() {
    "integrations.discord.enabled" => flag(&discord.enabled),
    "integrations.discord.cover" => flag(&discord.cover),
    "integrations.discord.progress" => flag(&discord.progress),
    "integrations.discord.artist_photo" => flag(&discord.artist_photo),
    "integrations.discord.show_paused" => flag(&discord.show_paused),
    "integrations.discord.button_listen" => flag(&discord.button_listen),
    "integrations.discord.button_download" => flag(&discord.button_download),
    "integrations.discord.status_format" => {
      let i = crate::discord::FORMATS.iter().position(|f| Some(*f) == value.as_str()).unwrap_or(0);
      discord.format.store(i as u8, Ordering::Relaxed);
      discord.refresh();
    }
    "system.tray" => crate::tray::HIDE_ON_CLOSE.store(value.as_bool().unwrap_or(true), Ordering::Relaxed),
    "system.power_saving" => {
      crate::background::set_enabled(crate::background::enabled_from_setting(Some(&value)), app.get_webview_window("main").as_ref())
    }
    "appearance.app_icon" => crate::app_icon::apply(&app, value.as_str().unwrap_or(crate::app_icon::DEFAULT)),
    "obs.token" => *obs.token.write().unwrap() = value.as_str().unwrap_or_default().to_owned(),
    "obs.style" => *obs.style.write().unwrap() = crate::obs::style_from(value.as_str(), None),
    "obs.lyrics" => obs.lyrics.store(value.as_bool().unwrap_or(false), Ordering::Relaxed),
    "obs.hide_paused" => obs.hide_paused.store(value.as_bool().unwrap_or(true), Ordering::Relaxed),
    _ => {}
  }
  if key == "audio.sc_via_yandex" {
    core.sc_via_yandex.store(value.as_bool().unwrap_or(false), Ordering::Relaxed);
  }
  if key == "audio.fallback" {
    core.fallback.enabled.store(value.as_bool().unwrap_or(true), Ordering::Relaxed);
  }
  if key == "audio.fallback_order" {
    core.fallback.set_order(crate::services::fallback::parse_order(Some(&value)));
  }
  {
    let store = db.0.lock().unwrap();
    let edition_changed = matches!(key.as_str(), "service.yandex.censor_tracks" | crate::offline::KEY)
      && store.setting(&key).ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false) != value.as_bool().unwrap_or(false);
    store.set_device_option(&key, &value).map_err(err)?;
    if edition_changed { core.invalidate_edition_preference(); }
    // Keep write and native effect ordered, including rapid Ctrl +/- keystrokes.
    // Profile edits have their own scoped transaction and apply_profile_runtime.
    if key == "appearance.scale_window" {
      if let (Some(percent),Some(window)) = (value.as_f64(), app.get_webview_window("main")) {
        crate::zoom::set(&window, "window", percent);
      }
    }
  }
  // офлайн-режим — после записи: флаг и база не расходятся, если запись упала
  if key == crate::offline::KEY {
    crate::offline::switch(&app, crate::offline::from_setting::<String>(Ok(Some(value))));
  }
  Ok(())
}

/// Включён ли офлайн-режим (`general.offline`) — для зеркала `lib/offline.svelte.ts` при запуске.
#[tauri::command]
pub fn offline_state() -> bool {
  crate::offline::is_on()
}

/// Что играет без сети: ref'ы кэша, локальных файлов и треков, чей двойник в кэше. Меняется — событие `offline-index-changed`.
#[tauri::command]
pub fn offline_refs(db: State<'_, Db>, core: State<'_, Arc<Core>>) -> Res<Vec<String>> {
  let mut refs = db.0.lock().unwrap().offline_refs().map_err(err)?;
  refs.extend(core.local.queue_refs());
  Ok(refs)
}

/// Треки из кэша (снимки) — офлайн-поиск и списки; локальные файлы — `local_tracks`.
#[tauri::command]
pub fn offline_tracks(db: State<'_, Db>) -> Res<Vec<Track>> {
  db.0.lock().unwrap().offline_cached_tracks().map_err(err)
}

/// Сколько попыток выйти в сеть отбито с включения офлайн-режима («Сеть» в настройках).
#[tauri::command]
pub fn offline_blocked() -> u64 {
  crate::offline::blocked()
}

/// Местные сигналы для «Sonar Mix офлайн» (`lib/offline-mix.ts`): прослушивания, пропуски, теги — без сети.
#[tauri::command]
pub fn offline_mix_signals(db: State<'_, Db>, refs: Vec<String>) -> Res<crate::store::offline::MixSignals> {
  db.0.lock().unwrap().offline_mix_signals(&refs).map_err(err)
}

// ——— каталог: поиск артистов/альбомов/плейлистов, страницы ———

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchPage {
  items: SearchResults,
  next_cursor: Option<u32>,
  exhausted: bool,
}

#[tauri::command]
pub async fn search_page(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  q: String,
  src: String,
  kind: crate::providers::SearchKind,
  cursor: u32,
) -> Res<SearchPage> {
  crate::offline::guard()?;
  if crate::providers::links::catalog_address(&q) { return Err("Укажи название и исполнителя без ссылок (до 512 символов).".into()); }
  let token = search_scope(None)?;
  let epoch = ym_source_scope(&core, &src);
  let (items, next_cursor) = core.search_page(q.trim(), &src, kind, cursor, epoch).await.map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, _| {
    if !items.tracks.is_empty() { store.upsert_tracks(&items.tracks).map_err(err)?; }
    Ok(())
  })?;
  Ok(SearchPage { items, next_cursor, exhausted: next_cursor.is_none() })
}

#[tauri::command]
pub async fn search_more(core: State<'_, Arc<Core>>, q: String, src: String, limit: Option<u32>) -> Res<SearchResults> {
  crate::offline::guard()?;
  if crate::providers::links::catalog_address(&q) { return Err("Укажи название и исполнителя без ссылок (до 512 символов).".into()); }
  core.search_more(q.trim(), &src, limit.unwrap_or(12)).await.map_err(err)
}

#[tauri::command]
pub async fn artist_page(core: State<'_, Arc<Core>>, db: State<'_, Db>, artist_ref: String) -> Res<ArtistPage> {
  crate::offline::guard()?;
  let epoch = ym_ref_scope(&core, &artist_ref);
  let page = core.artist_page(&artist_ref).await.map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  let mut store = db.0.lock().unwrap();
  let _ = store.put_catalog(&page.artist.ref_, "artist", &serde_json::to_value(&page.artist).map_err(err)?);
  store.upsert_tracks(&page.top).map_err(err)?;
  Ok(page)
}

/// Только метаданные подтверждённого артиста. Кэш — без сети; online только SC user.
#[tauri::command]
pub async fn artist_header(core: State<'_, Arc<Core>>, db: State<'_, Db>, artist_ref: String, cached_only: bool, scope_token: String) -> Res<Option<crate::providers::Artist>> {
  use crate::services::artist_header::{canonical_artist_ref, usable_header};
  if canonical_artist_ref(&artist_ref).is_none() { return Ok(None); }
  let token = search_scope(Some(&scope_token))?;
  if cached_only {
    return search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, _| {
      Ok(store.saved_artist(&artist_ref).map_err(err)?.and_then(|a| usable_header(a, &artist_ref)))
    });
  }
  crate::offline::guard()?;
  let header = core.profile_artist_header(&artist_ref).await.map_err(err)?;
  crate::offline::guard()?;
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, _| {
    if let Some(ref a) = header {
      store.put_catalog(&artist_ref, "artist", &serde_json::to_value(a).map_err(err)?).map_err(err)?;
    }
    Ok(header)
  })
}

/// Страница исполнителя из сохранённого, когда сервис не отвечает (PACK_3 §2.5): без сети, `null` — ничего нет.
#[tauri::command]
pub async fn artist_page_saved(db: State<'_, Db>, artist_ref: String) -> Res<Option<ArtistPage>> {
  db.0.lock().unwrap().saved_artist_page(&artist_ref).map_err(err)
}

#[tauri::command]
pub async fn album_page(core: State<'_, Arc<Core>>, db: State<'_, Db>, album_ref: String) -> Res<AlbumPage> {
  crate::offline::guard()?;
  let epoch = ym_ref_scope(&core, &album_ref);
  let page = core.album_page(&album_ref).await.map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  let mut store = db.0.lock().unwrap();
  let _ = store.put_catalog(&page.album.ref_, "album", &serde_json::to_value(&page.album).map_err(err)?);
  store.upsert_tracks(&page.tracks).map_err(err)?;
  Ok(page)
}

#[tauri::command]
pub async fn service_playlists(core: State<'_, Arc<Core>>, service: String) -> Res<Vec<ServicePlaylist>> {
  crate::offline::guard()?;
  core.service_playlists(&service).await.map_err(err)
}

#[tauri::command]
pub async fn service_playlist(core: State<'_, Arc<Core>>, db: State<'_, Db>, pl_ref: String, scope_token: String) -> Res<PlaylistPage> {
  crate::offline::guard()?;
  crate::import_link::check_scope(&scope_token)?;
  let epoch = ym_ref_scope(&core, &pl_ref);
  let page = core.service_playlist(&pl_ref).await.map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  crate::settings_profile::PROFILE_REVIEWS.with_expected_owner(&scope_token, |_| {
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(store.upsert_tracks(&page.tracks).map_err(err))
  }).map_err(|_| crate::store::import::STALE_IMPORT.to_owned())??;
  Ok(page)
}

/// Перенести плейлист сервиса в Sonar (`POST /services/{svc}/playlists/{id}/import`).
/// Уже перенесённый дополняется новыми треками с сохранением пользовательского порядка.
#[tauri::command]
pub async fn import_playlist(core: State<'_, Arc<Core>>, db: State<'_, Db>, pl_ref: String, name: Option<String>, scope_token: String) -> Res<Playlist> {
  crate::offline::guard()?;
  crate::import_link::check_scope(&scope_token)?;
  let epoch = ym_ref_scope(&core, &pl_ref);
  let page = core.service_playlist(&pl_ref).await.map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  let title = name.filter(|n| !n.trim().is_empty()).unwrap_or(page.playlist.title);
  crate::import_link::commit_import(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, Some(&pl_ref), &title, &page.tracks)
}

// ——— медиатека: лайки и плейлисты Sonar ———

/// Лайк трека, альбома или исполнителя. `item` — его JSON (Track / Album / Artist), чтобы показать
/// в медиатеке без похода в сервис.
#[tauri::command]
pub fn set_like(db: State<'_, Db>, item_ref: String, on: bool, item: Option<serde_json::Value>) -> Res<()> {
  let mut store = db.0.lock().unwrap();
  if let (true, Some(item)) = (on, item) {
    match like_kind(&item_ref) {
      Some("track") => {
        let t: Track = serde_json::from_value(item).map_err(err)?;
        store.upsert_tracks(&[t]).map_err(err)?;
      }
      Some(kind) => store.put_catalog(&item_ref, kind, &item).map_err(err)?,
      None => {}
    }
  }
  store.set_like(&item_ref, on).map_err(err)
}

/// Все лайкнутые ref (для сердечек в списках).
#[tauri::command]
pub fn liked_refs(db: State<'_, Db>) -> Res<Vec<String>> {
  let store = db.0.lock().unwrap();
  let mut out = Vec::new();
  for kind in ["track", "album", "artist"] {
    out.extend(store.likes(kind).map_err(err)?.into_iter().map(|(r, _)| r));
  }
  Ok(out)
}

/// «Очистить Любимые»: снять все лайки треков; вернёт, сколько убрано.
#[tauri::command]
pub fn clear_favorites(db: State<'_, Db>) -> Res<usize> {
  db.0.lock().unwrap().clear_track_likes().map_err(err)
}

/// Явное массовое снятие лайков (пачка из режима выбора): ближайшие отправки разрешают серверу применить удаление.
#[tauri::command]
pub fn sync_allow_mass_delete(db: State<'_, Db>) -> Res<()> {
  db.0.lock().unwrap().allow_mass_delete().map_err(err)
}

#[tauri::command]
pub fn favorites(db: State<'_, Db>) -> Res<Vec<ListTrack>> {
  db.0.lock().unwrap().favorites().map_err(err)
}

#[tauri::command]
pub fn liked_catalog(db: State<'_, Db>, kind: String) -> Res<Vec<serde_json::Value>> {
  db.0.lock().unwrap().liked_catalog(&kind).map_err(err)
}

#[tauri::command]
pub fn playlists(db: State<'_, Db>) -> Res<Vec<Playlist>> {
  db.0.lock().unwrap().playlists().map_err(err)
}

#[tauri::command]
pub fn playlist(db: State<'_, Db>, id: String) -> Res<Playlist> {
  db.0.lock().unwrap().playlist(&id).map_err(err)?.ok_or_else(|| "Плейлист не найден".into())
}

#[tauri::command]
pub fn create_playlist(db: State<'_, Db>, name: String, tracks: Option<Vec<Track>>, scope_token: String) -> Res<Playlist> {
  let name = name.trim();
  if name.is_empty() {
    return Err("Дай плейлисту название".into());
  }
  let tracks = tracks.unwrap_or_default();
  crate::import_link::commit_import(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, None, name, &tracks)
}

#[tauri::command]
pub fn update_playlist(db: State<'_, Db>, id: String, name: Option<String>, hidden: Option<bool>) -> Res<()> {
  db.0.lock().unwrap().update_playlist(&id, name.as_deref(), hidden).map_err(err)
}

#[tauri::command]
pub fn delete_playlist(db: State<'_, Db>, id: String, source: Option<String>, revision: String, updated_at: i64, shared_owner: Option<String>, scope_token: String) -> Res<()> {
  use crate::store::import::{COPY_CHANGED, STALE_IMPORT};
  crate::settings_profile::PROFILE_REVIEWS.with_expected_owner(&scope_token, |scope| {
    if shared_owner.as_deref().is_some_and(|name| !crate::account::owns_reviewed_list(scope, name)) {
      return Ok(Err(COPY_CHANGED.to_owned()))
    }
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(store.remove_reviewed_playlist(&id, source.as_deref(), &revision, updated_at, shared_owner.as_deref()).map_err(err))
  }).map_err(|_| STALE_IMPORT.to_owned())?
}

/// Добавить треки; `position` — "start" или "end" (настройка `library.add_position`).
#[tauri::command]
pub fn add_to_playlist(db: State<'_, Db>, id: String, tracks: Vec<Track>, position: Option<String>) -> Res<()> {
  let mut store = db.0.lock().unwrap();
  store.upsert_tracks(&tracks).map_err(err)?;
  let refs: Vec<String> = tracks.iter().map(|t| t.ref_.clone()).collect();
  store.add_to_playlist(&id, &refs, position.as_deref() == Some("start")).map_err(err)
}

#[tauri::command]
pub fn remove_from_playlist(db: State<'_, Db>, id: String, item_ids: Vec<String>) -> Res<()> {
  db.0.lock().unwrap().remove_from_playlist(&id, &item_ids).map_err(err)
}

#[tauri::command]
pub fn reorder_playlist(db: State<'_, Db>, id: String, item_ids: Vec<String>) -> Res<()> {
  db.0.lock().unwrap().reorder_playlist(&id, &item_ids).map_err(err)
}

#[tauri::command]
pub fn media_update(
  media: State<'_, Media>,
  discord: State<'_, Arc<crate::discord::Discord>>,
  obs: State<'_, Arc<crate::obs::Obs>>,
  mut info: MediaInfo,
  hide_activity: Option<bool>,
) {
  media::update(&media, &info);
  // Оставляем системные кнопки. В сторонние интеграции отправляем пустое состояние.
  if hide_activity.unwrap_or(false) {
    info = MediaInfo {
      title: None, artist: None, album: None, cover_url: None, artist_avatar: None, duration_ms: None,
      position_ms: None, track_ref: None, active: false, playing: false, rate: 1.0,
    };
  }
  discord.update(&info);
  obs.update(&info);
}

/// Плашка OBS: строки синхронного текста текущего трека и цвет акцента (lib/obs-feed.svelte.ts).
#[tauri::command]
pub fn obs_feed(obs: State<'_, Arc<crate::obs::Obs>>, feed: crate::obs::ObsFeed) {
  obs.set_feed(feed);
}

/// Плашка OBS: сверка с часами плеера — звук пошёл, встал, перемотан или сменил скорость.
#[tauri::command]
pub fn obs_clock(obs: State<'_, Arc<crate::obs::Obs>>, position_ms: u64, playing: bool, rate: f64) {
  obs.clock(position_ms, playing, rate);
}

/// Плашка OBS: адрес для источника «Браузер» и работает ли (порт мог быть занят).
#[tauri::command]
pub fn obs_status(obs: State<'_, Arc<crate::obs::Obs>>) -> serde_json::Value {
  serde_json::json!({
    "url": obs.url(),
    "ok": !obs.failed.load(Ordering::Relaxed),
  })
}

/// Новый токен плашки OBS: старая ссылка перестаёт работать (засветил на стриме — сбросил).
#[tauri::command]
pub fn obs_new_token(obs: State<'_, Arc<crate::obs::Obs>>, db: State<'_, Db>) -> Res<serde_json::Value> {
  let t = crate::obs::new_token();
  db.0.lock().unwrap().set_setting("obs.token", &serde_json::json!(t)).map_err(err)?;
  *obs.token.write().unwrap() = t;
  Ok(serde_json::json!({ "url": obs.url(), "ok": !obs.failed.load(Ordering::Relaxed) }))
}

/// Видит ли Sonar запущенный Discord (для «Ожидание Discord…» в настройках).
#[tauri::command]
pub fn discord_status(discord: State<'_, Arc<crate::discord::Discord>>) -> serde_json::Value {
  serde_json::json!({
    "enabled": discord.enabled.load(Ordering::Relaxed),
    "connected": discord.connected.load(Ordering::Relaxed),
  })
}

// ——— тексты песен (SPEC §3.7б, docs/LYRICS.md) ———

/// Изменился текст на диске: панель получает такой же снимок, как по прямому запросу.
pub const LYRICS_UPGRADED_EVENT: &str = "lyrics:upgraded";

/// Текст трека: SQLite → Sonar → lrclib и другие источники. «Найти заново» обходит кэш
/// поставщиков, но не удаляет последний рабочий текст: меняем его только после пригодного ответа.
#[tauri::command]
pub async fn lyrics(
  app: tauri::AppHandle,
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  track: Track,
  refresh: Option<bool>,
) -> Res<lyrics::cache::Snapshot> {
  use lyrics::cache::RefreshOutcome;
  let refresh = refresh == Some(true);
  let (before, job) = {
    let store = db.0.lock().unwrap();
    let row = store.lyrics_cached(&track.ref_).map_err(err)?;
    let before = lyrics::cache::decode(row.as_ref());
    let offline = crate::offline::is_on();
    if refresh {
      // Даже офлайн ручной поиск отменяет прежний незаконченный поиск.
      let job = lyrics::cache::begin(&store, &track.ref_, true).expect("ручной поиск получает новый запрос");
      if offline {
        return Ok(before.for_refresh(true, RefreshOutcome::Error));
      }
      (before, job)
    } else {
      if offline {
        return Ok(before);
      }
      let now = crate::store::now_ms();
      if let Some(cached) = &before.lyrics {
        if let Some(job) = lyrics::cache::begin(&store, &track.ref_, false) {
          let own = lyrics::server::asks_server(&track.ref_) && lyrics::server::take_recheck(&track.ref_, now);
          let upgrade = lyrics::wants_synced_upgrade(cached, now - before.revision);
          if upgrade {
            if let Some((Some(json), _)) = row.as_ref() {
              store.put_lyrics(&track.ref_, Some(json), Some(&cached.source)).map_err(err)?;
            }
          }
          if own || upgrade {
            tauri::async_runtime::spawn(recheck_lyrics(app.clone(), core.inner().clone(), track.clone(), job, own, upgrade));
          }
        }
        return Ok(before);
      }
      if matches!(&row, Some((None, at)) if now - *at < lyrics::RECHECK_TTL_MS) {
        return Ok(before);
      }
      // Открытый трек важнее фоновой предзагрузки для скачивания.
      let job = lyrics::cache::begin(&store, &track.ref_, true).expect("поиск на экране получает новый запрос");
      (before, job)
    }
  };

  let (found, unavailable) = match lyrics::server::ask(&core.http(), &db.0, &track).await {
    lyrics::server::Own::Found(own) => (Ok(Some(own)), false),
    _ if lyrics::cache::uses_provider_fallback(before.lyrics.as_ref()) && !crate::offline::is_on() => {
      (lyrics::fetch_track(&core.http(), &track, refresh).await, false)
    }
    lyrics::server::Own::Unknown => (Ok(None), lyrics::server::asks_server(&track.ref_)),
    lyrics::server::Own::Missing => (Ok(None), false),
  };
  if crate::offline::is_on() || (refresh && unavailable) {
    return lyrics::cache::fallback(&db.0.lock().unwrap(), &track.ref_)
      .map(|latest| latest.for_refresh(refresh, RefreshOutcome::Error)).map_err(err);
  }
  let found = match found {
    Ok(value) => value,
    Err(e) => {
      let latest = lyrics::cache::fallback(&db.0.lock().unwrap(), &track.ref_).map_err(err)?;
      return if refresh || latest.lyrics.is_some() {
        Ok(latest.for_refresh(refresh, RefreshOutcome::Error))
      } else {
        Err(err(e))
      };
    }
  };
  let miss = found.is_none() && before.lyrics.is_none();
  let (snapshot, changed, outcome) =
    lyrics::cache::finish_with_outcome(&db.0.lock().unwrap(), &track.ref_, &job, found, miss).map_err(err)?;
  if changed {
    emit_lyrics_snapshot(&app, &track.ref_, &snapshot);
  }
  if miss && snapshot.lyrics.is_none() && lyrics::cache::owns(&db.0.lock().unwrap(), &track.ref_, &job) {
    lyrics::server::report_miss(&core.http(), &db.0, &track);
  }
  Ok(snapshot.for_refresh(refresh, outcome))
}

pub(crate) fn emit_lyrics_snapshot(app: &tauri::AppHandle, track_ref: &str, snapshot: &lyrics::cache::Snapshot) {
  let _ = app.emit(LYRICS_UPGRADED_EVENT, serde_json::json!({ "ref": track_ref, "snapshot": snapshot }));
}

/// Фоновый приоритет: выбранный в Sonar текст, затем только синхронное улучшение, никогда промах.
async fn recheck_lyrics(app: tauri::AppHandle, core: Arc<Core>, track: Track, job: lyrics::cache::Job, own: bool, upgrade: bool) {
  let db = app.state::<Db>();
  let curated = if own { lyrics::server::own(&core.http(), &db.0, &track).await } else { None };
  let fresh = if curated.is_some() {
    curated
  } else if upgrade && !crate::offline::is_on() {
    match lyrics::fetch_track(&core.http(), &track, false).await {
      Ok(l) => l.filter(|l| l.is_synced),
      Err(e) => return log::warn!("[lyrics] фоновая перепроверка {}: {e}", track.ref_),
    }
  } else {
    None
  };
  if fresh.is_some() && !crate::offline::is_on() {
    let saved = lyrics::cache::finish(&db.0.lock().unwrap(), &track.ref_, &job, fresh, false);
    match saved {
      Ok((snapshot, true)) => emit_lyrics_snapshot(&app, &track.ref_, &snapshot),
      Ok(_) => {}
      Err(e) => log::warn!("[lyrics] не сохранил текст {}: {e}", track.ref_),
    }
  }
}

/// Показ перезалива (TITLE_SPLIT «Показ»): настоящий артист и чистое название или `None` — показывать как есть.
/// Правила в памяти; раз в сутки сначала перечитывает их (пара из админки доходит и без поиска текста), офлайн — без сети.
#[tauri::command]
pub async fn reupload_view(
  core: State<'_, Arc<Core>>,
  track_ref: String,
  artist: String,
  title: String,
) -> Res<Option<lyrics::display::ReuploadView>> {
  lyrics::rules::refresh_if_due(&core.http()).await;
  Ok(lyrics::display::reupload_view(&lyrics::rules::current(), &track_ref, &artist, &title))
}

/// Варианты доступны по запросу пользователя. Сам выбор хранится локально в его профиле.
#[tauri::command]
pub async fn lyrics_editions(core: State<'_, Arc<Core>>, track: Track) -> Res<Vec<lyrics::lrclib::Edition>> {
  crate::offline::guard()?;
  lyrics::lrclib::alternatives(&core.http(), &lyrics::Meta::of(&track)).await.map_err(err)
}

/// Аннотации Genius к тексту трека (строки фрагмента + пояснение). Нет на Genius — пустой список.
#[tauri::command]
pub async fn lyrics_annotations(core: State<'_, Arc<Core>>, track: Track) -> Res<Vec<lyrics::genius::Annotation>> {
  crate::offline::guard()?;
  let m = lyrics::Meta::of(&track);
  lyrics::genius::annotations(&core.http(), &m.artist, &m.title).await.map_err(err)
}

/// Перевод строк текста на язык интерфейса (меню текста → «Перевести»).
#[tauri::command]
pub async fn lyrics_translate(core: State<'_, Arc<Core>>, lines: Vec<String>, to: String) -> Res<lyrics::translate::Translation> {
  crate::offline::guard()?;
  lyrics::translate::translate(&core.http(), &lines, &to).await.map_err(err)
}

/// Перевод и транслитерация с сервера Sonar (PACK_2 §3, `POST /lyrics/translate`, вход обязателен). Ответ хранится вместе
/// с текстом (`lyrics_cache.translations`): тот же трек и язык — без сети, в офлайне — сохранённый. Нет сохранённого и
/// нет сети / входа — ошибка (фронт берёт прежний перевод Google).
#[tauri::command]
pub async fn lyrics_translate_server(core: State<'_, Arc<Core>>, db: State<'_, Db>, track_ref: String, lang: String, lines: Vec<String>) -> Res<serde_json::Value> {
  let saved = {
    let store = db.0.lock().unwrap();
    if lyrics::cache::matches_translation(&store, &track_ref, &lines).map_err(err)? {
      store.lyrics_translation(&track_ref, &lang).map_err(err)?
    } else {
      None
    }
  };
  if let Some(v) = saved.filter(|v| v["lines"].as_array().is_some_and(|a| a.len() == lines.len())) {
    return Ok(v);
  }
  let body = serde_json::json!({ "ref": track_ref, "lang": lang, "lines": &lines });
  // Groq на длинный текст отвечает дольше обычных 15 с — как на iPhone, 45 с
  let wait = std::time::Duration::from_secs(45);
  let v = crate::account::call_with(&core, &db.0, reqwest::Method::POST, "lyrics/translate", Some(body), true, wait).await?;
  if v["lines"].as_array().is_some_and(|a| a.len() == lines.len()) {
    let store = db.0.lock().unwrap();
    if lyrics::cache::matches_translation(&store, &track_ref, &lines).unwrap_or(false) {
      let _ = store.put_lyrics_translation(&track_ref, &lang, &v);
    }
  }
  Ok(v)
}

/// Доступность клипов в этой сборке; тот же файл читает интерфейс.
fn guard_clip_release() -> Res<()> {
  if include_str!("../../src/lib/clips/release-enabled.json").trim() == "true" {
    Ok(())
  } else {
    Err("clip_search_disabled".into())
  }
}

/// Кандидаты клипа с сервера Sonar или из гостевого каталога YouTube Music.
#[tauri::command]
pub async fn clip_search(
  app: tauri::AppHandle,
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  title: String,
  artists: Vec<String>,
  duration_ms: Option<u64>,
) -> Res<serde_json::Value> {
  guard_clip_release()?;
  crate::offline::guard()?;
  crate::remote_flags::guard_clips(&app)?;
  let query = clip_query(&title, &artists);
  if query.is_empty() {
    return Ok(serde_json::json!({ "items": [] }));
  }
  let body = clip_search_body(&title, &artists, duration_ms);
  let wait = std::time::Duration::from_secs(20);
  match crate::account::request(&core, &db.0, reqwest::Method::POST, "clips/search", Some(body), true, wait).await {
    Ok(items) => {
      crate::remote_flags::guard_clips(&app)?;
      return Ok(items);
    }
    Err(e) if use_guest_clips(&e) => {}
    Err(e) => return Err(clip_search_error(e)),
  }
  guard_clip_release()?;
  crate::offline::guard()?;
  crate::remote_flags::guard_clips(&app)?;
  let found = tokio::time::timeout(
    std::time::Duration::from_secs(8),
    crate::providers::youtube::YouTube::search_clips(core.http(), &query),
  ).await;
  guard_clip_release()?;
  crate::offline::guard()?;
  crate::remote_flags::guard_clips(&app)?;
  match found {
    Ok(Ok(items)) => Ok(serde_json::json!({ "items": items })),
    _ => Err("clip_search_unavailable".into()),
  }
}

fn clip_query(title: &str, artists: &[String]) -> String {
  let mut parts = Vec::new();
  for artist in artists.iter().map(|a| a.trim()).filter(|a| !a.is_empty()) {
    if !parts.contains(&artist) {
      parts.push(artist);
    }
    if parts.len() == 3 { break; }
  }
  let credits = parts.join(" ").chars().take(99).collect::<String>();
  let title = title.trim().chars().take(200).collect::<String>();
  format!("{credits} {title}").trim().to_owned()
}
/// Тело `POST /clips/search` в пределах сервера: название ≤ 200 знаков, до 8 исполнителей по 100, длительность ≤ 6 ч.
fn clip_search_body(title: &str, artists: &[String], duration_ms: Option<u64>) -> serde_json::Value {
  let cut = |s: &str, n: usize| s.trim().chars().take(n).collect::<String>();
  let artists: Vec<String> = artists.iter().map(|a| cut(a, 100)).filter(|a| !a.is_empty()).take(8).collect();
  let duration = duration_ms.filter(|ms| *ms > 0 && *ms <= 6 * 3600 * 1000);
  serde_json::json!({ "title": cut(title, 200), "artists": artists, "duration_ms": duration })
}

/// Решение принимаем до преобразования ошибки в текст. Квота сервера (503) и лимит
/// пользователя (429) — разные случаи, запрет поиска нельзя заменять гостевым запросом.
fn use_guest_clips(error: &crate::account::CallError) -> bool {
  use crate::account::{CallError, is_unauthorized};
  match error {
    CallError::SignedOut | CallError::Transport => true,
    CallError::Api(e) => {
      if matches!(e.code.as_str(), "account_banned" | "clip_search_disabled" | "clip_search_limit" | "too_many") {
        return false;
      }
      is_unauthorized(e.status, &e.code) || (500..600).contains(&e.status)
    }
    CallError::Other(_) => false,
  }
}

fn clip_search_error(e: crate::account::CallError) -> String {
  match e {
    crate::account::CallError::Api(a) if a.status == 429 => "clip_search_limit".into(),
    crate::account::CallError::Api(a) if a.code.starts_with("clip_search_") => a.code,
    other => other.into_front(),
  }
}

#[tauri::command]
pub fn lyrics_offset(db: State<'_, Db>, track_ref: String) -> Res<i64> {
  db.0.lock().unwrap().lyrics_offset(&track_ref).map_err(err)
}

#[tauri::command]
pub fn set_lyrics_offset(db: State<'_, Db>, track_ref: String, ms: i64) -> Res<()> {
  db.0.lock().unwrap().set_lyrics_offset(&track_ref, ms).map_err(err)
}

// ——— звук трека: скорость, тон, реверб и эквалайзер «Для этого трека» (store/track_sound.rs) ———

#[tauri::command]
pub fn track_sound(db: State<'_, Db>, track_ref: String) -> Res<Option<crate::store::TrackSound>> {
  db.0.lock().unwrap().track_sound(&track_ref).map_err(err)
}

#[tauri::command]
pub fn set_track_sound(db: State<'_, Db>, track_ref: String, sound: Option<crate::store::TrackSound>) -> Res<()> {
  db.0.lock().unwrap().set_track_sound(&track_ref, sound).map_err(err)
}

/// Все ref со своим звуком — значок в списках треков одним запросом.
#[tauri::command]
pub fn track_sound_refs(db: State<'_, Db>) -> Res<Vec<String>> {
  db.0.lock().unwrap().track_sound_refs().map_err(err)
}

// ——— главная и своя волна (SPEC §3.7) ———

#[derive(serde::Deserialize)]
pub struct WaveRequest {
  #[serde(default)]
  starter_artists: Vec<crate::providers::ArtistRef>,
  /// Уже выданные в этой сессии волны.
  #[serde(default)]
  exclude: Vec<String>,
  /// Фактический хвост очереди в порядке воспроизведения; старые клиенты берут хвост exclude.
  repeat_history: Option<Vec<String>>,
  /// Артисты на паузе до конца сессии (два пропуска подряд).
  #[serde(default)]
  paused_artists: Vec<String>,
  /// «Волна по треку»: стиль сессии — похожие на этот трек (во всех порциях сессии).
  seed: Option<Track>,
  /// Дослушанные / лайкнутые в этой сессии — сиды следующей порции (волна учится на ходу).
  #[serde(default)]
  session: Vec<Track>,
  /// Артисты, пропущенные в сессии хотя бы раз.
  #[serde(default)]
  skipped_artists: Vec<String>,
  /// Пропущенные в сессии треки (оценка исхода < 0): их теги идут в минус следующим порциям.
  #[serde(default)]
  skipped_tracks: Vec<Track>,
  /// Артисты всех выданных в сессии треков (с повторами, по порядку).
  #[serde(default)]
  served_artists: Vec<String>,
  n: Option<usize>,
  /// Режим волны (`wave::MODES`), по умолчанию «своя».
  #[serde(default)]
  mode: Option<String>,
  discovery: Option<String>,
  source: Option<ServiceId>,
  track_language: Option<String>,
  genre: Option<String>,
  /// Смещение часового пояса (`Date.getTimezoneOffset()`) — для времени суток.
  #[serde(default)]
  tz_min: Option<i64>,
  /// Сессия волны (создаёт интерфейс) — выданные треки пишутся в журнал `wave_events` под этим id.
  #[serde(default)]
  session_id: Option<String>,
}

/// Следующая порция своей волны.
/// Ссылка в строке поиска → что это (трек кладётся в кэш, чтобы лайк и плейлист его знали).
#[tauri::command]
pub async fn resolve_link(core: State<'_, Arc<Core>>, db: State<'_, Db>, url: String, scope_token: Option<String>) -> Res<crate::services::LinkItem> {
  crate::offline::guard()?;
  // Официальный каталог может догружать несколько страниц; остальные провайдеры ждём до 20 с.
  let token = search_scope(scope_token.as_deref())?;
  let parsed = crate::providers::links::parse(&url);
  let apple = matches!(&parsed,Some(crate::providers::links::Link::Apple(_)));
  let epoch = match &parsed { Some(crate::providers::links::Link::Ref(r)) => ym_ref_scope(&core,r), _ => None };
  let item = tokio::time::timeout(std::time::Duration::from_secs(if apple { 45 } else { 20 }), async {
    if apple {
      crate::import_apple_catalog::source(&core,&db,&url,&token).await
        .map(|s| crate::services::LinkItem::Import { head:s.head })
    } else { core.resolve_link(&url).await }
  })
    .await
    .map_err(|_| if apple { "Сервис не ответил — попробуй ещё раз" } else { "Сервис не ответил за 20 секунд — попробуй ещё раз" }.to_owned())?
    .map_err(err)?;
  let _ym = if epoch.is_some() { Some(core.ym_write_fence(epoch).await.map_err(err)?) } else { None };
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, _| {
    if let crate::services::LinkItem::Track { track } = &item {
      store.upsert_tracks(std::slice::from_ref(track)).map_err(err)?;
    }
    Ok(())
  })?;
  Ok(item)
}

/// Мини-окно поверх всех окон: показать / закрыть (кнопка в плеере). Вернёт, открыто ли.
/// `async` обязательно: синхронная команда, создающая окно, на Windows виснет (документация Tauri).
#[tauri::command]
pub async fn mini_window(app: tauri::AppHandle, show: bool) -> Res<bool> {
  crate::mini::toggle(&app, show).map_err(err)
}

/// Оверлей (Интерфейс → Оверлей): показать / переставить по `layout` / закрыть. Вернёт, открыт ли.
#[tauri::command]
pub async fn overlay_window(app: tauri::AppHandle, show: bool, layout: Option<crate::mini::Layout>) -> Res<bool> {
  crate::mini::overlay(&app, show, &layout.unwrap_or_default()).map_err(err)
}

/// Все мониторы, как они расставлены (Интерфейс → Оверлей → «Положение на экране»): название модели,
/// разрешение, частота, рабочая область, масштаб, основной ли — `monitors.rs`.
#[tauri::command]
pub async fn list_monitors(app: tauri::AppHandle) -> Res<Vec<crate::monitors::MonitorInfo>> {
  Ok(crate::monitors::list(&app))
}

/// Кнопки «назад / пауза / вперёд» в превью окна на панели задач: `icons` — prev, play, pause, next
/// (RGBA 32×32, рисует интерфейс из наших значков).
#[tauri::command]
pub fn thumbbar_init(app: tauri::AppHandle, icons: Vec<Vec<u8>>, playing: bool) -> Res<()> {
  #[cfg(target_os = "macos")]
  if !crate::macos::menu::ready() { return Err("Dock".into()); }
  #[cfg(windows)]
  crate::thumbbar::init(&app, icons, playing).map_err(err)?;
  #[cfg(not(windows))]
  let _ = (app, icons, playing);
  Ok(())
}

#[tauri::command]
pub fn thumbbar_state(app: tauri::AppHandle, playing: bool, labels: Option<[String; 6]>) {
  #[cfg(target_os = "macos")]
  if let Some(labels) = labels { crate::macos::menu::update(labels); }
  #[cfg(not(target_os = "macos"))]
  let _ = labels;
  #[cfg(windows)]
  crate::thumbbar::set_playing(&app, playing);
  #[cfg(not(windows))]
  let _ = (app, playing);
}

/// Показать главное окно (из мини-окна: двойной клик по обложке).
#[tauri::command]
pub fn show_main(app: tauri::AppHandle) {
  crate::tray::show_main(&app);
}

/// Все треки исполнителя (вкладка «Треки» на его странице): сначала самые прослушиваемые.
#[tauri::command]
pub async fn artist_tracks(core: State<'_, Arc<Core>>, db: State<'_, Db>, artist_ref: String) -> Res<Vec<crate::providers::ArtistTrack>> {
  crate::offline::guard()?;
  let list = core.artist_tracks(&artist_ref).await.map_err(err)?;
  let tracks: Vec<Track> = list.iter().map(|t| t.track.clone()).collect();
  db.0.lock().unwrap().upsert_tracks(&tracks).map_err(err)?;
  Ok(list)
}

/// Репосты исполнителя SoundCloud (раздел «Репосты» на его странице); у других сервисов — пусто.
#[tauri::command]
pub async fn artist_reposts(core: State<'_, Arc<Core>>, db: State<'_, Db>, artist_ref: String) -> Res<Vec<Track>> {
  crate::offline::guard()?;
  let list = core.artist_reposts(&artist_ref, REPOSTS_LIMIT).await.map_err(err)?;
  db.0.lock().unwrap().upsert_tracks(&list).map_err(err)?;
  Ok(list)
}

/// Похожие исполнители от сервиса — «Похожие» под «Репостами» (IOS_COMPACT §4); свои связи по общим трекам
/// интерфейс берёт из карты исполнителей (`artist_graph`). Не ответил сервис — пусто, страница без раздела.
#[tauri::command]
pub async fn artist_similar(core: State<'_, Arc<Core>>, artist_ref: String) -> Res<Vec<crate::providers::Artist>> {
  crate::offline::guard()?;
  Ok(core.artist_similar(&artist_ref).await.unwrap_or_default())
}

/// Сколько репостов берём для страницы исполнителя (свёрнуто видно 5, остальное — «Показать все»).
const REPOSTS_LIMIT: u32 = 50;

/// Синхронизация сейчас (API.md §6): отправить своё, забрать с других устройств. Без входа — ошибка
/// «Войди в аккаунт Sonar».
#[tauri::command]
pub async fn sync_now(app: tauri::AppHandle, core: State<'_, Arc<Core>>, db: State<'_, Db>,
                      only: Option<crate::sync::QueueKind>, session: Option<String>) -> Res<crate::sync::SyncReport> {
  use tauri::Emitter;
  crate::offline::guard()?;
  let result = crate::sync::sync_requested(core.sonar(), &db.0, only, session.as_deref()).await.map_err(err)?;
  if result.pulled > 0 { let _ = app.emit("sync-applied", result.pulled); }
  Ok(result)
}

#[tauri::command(async)]
pub fn sync_status(db: State<'_, Db>) -> Res<crate::sync::SyncStatus> {
  crate::sync::status(&db.0).map_err(err)
}

/// Отчёт прошлого запуска (было падение или ошибки) — для плашки «Sonar закрылся с ошибкой».
#[tauri::command]
pub fn report_pending() -> Option<crate::crashlog::Pending> {
  crate::crashlog::pending()
}

/// «Отправить лог»: через сервер Sonar, не вышло — прямо в Telegram ботом отчётов, не вышло — в «Загрузки».
#[tauri::command]
pub async fn report_send(core: State<'_, Arc<Core>>, db: State<'_, Db>, context: Option<crate::crashlog::Context>) -> Res<crate::crashlog::Sent> {
  crate::offline::guard()?;
  let device = db.0.lock().unwrap().device_id().map_err(err)?;
  // сначала через сервер Sonar: он пересылает лог ботом, а прямой Telegram у многих закрыт
  let server = crate::crashlog::Server {
    base: crate::account::base(&db.0),
    token: crate::sync::configured(&db.0).map(|(_, token)| token),
  };
  let sent = crate::crashlog::send(core.sonar(), Some(&server), &device, &context.unwrap_or_default()).await.map_err(err)?;
  if let crate::crashlog::Sent::Saved { path } = &sent {
    // показать файл в Проводнике — его останется переслать
    #[cfg(windows)]
    let _ = std::process::Command::new("explorer").arg(format!("/select,{path}")).spawn();
    #[cfg(target_os = "macos")]
    if let Err(e) = crate::macos::system::open(std::ffi::OsStr::new(path), true) {
      log::warn!("Finder: {e}");
    }
  }
  Ok(sent)
}

/// «Отправить журнал» в «О приложении»: конец журнала этого запуска через сервер Sonar, в ответ — код `SN-XXXXX`.
/// Без запасного пути в «Загрузки»: код нужен только от сервера, ошибка уходит в интерфейс.
#[tauri::command]
pub async fn report_send_now(core: State<'_, Arc<Core>>, db: State<'_, Db>) -> Res<String> {
  crate::offline::guard()?;
  let device = db.0.lock().unwrap().device_id().map_err(err)?;
  let server = crate::crashlog::Server {
    base: crate::account::base(&db.0),
    token: crate::sync::configured(&db.0).map(|(_, token)| token),
  };
  crate::crashlog::send_now(core.sonar(), &server, &device).await.map_err(err)
}

#[tauri::command]
pub fn report_dismiss() {
  crate::crashlog::dismiss()
}

/// Ошибка интерфейса — в журнал сессии.
#[tauri::command]
pub fn log_frontend(level: String, message: String) {
  crate::crashlog::frontend(&level, &message)
}

/// Вес сида при выборе (docs/WAVE.md 4.3): `0.85 ^ место` (0 — самый свежий), × 1.5 — и лайкнут, и
/// дослушан, × 0.3 — его предложения в волне чаще всего пропускали.
fn seed_weights(fresh: &[String], both: &[String], weak: &std::collections::HashSet<String>) -> Vec<(String, f64)> {
  fresh
    .iter()
    .enumerate()
    .map(|(i, r)| {
      let mut w = 0.85f64.powi(i as i32);
      if both.contains(r) {
        w *= 1.5;
      }
      if weak.contains(r) {
        w *= 0.3;
      }
      (r.clone(), w)
    })
    .collect()
}

/// Сиды волны и автоплея: у локальных файлов (`local:…`) похожих нет — такой сид только занял бы
/// место, а «все сиды локальные» отключили бы запасной старт от лайков сервиса.
fn seedable(refs: Vec<String>) -> Vec<String> {
  refs.into_iter().filter(|r| !crate::local::is_local_ref(r)).collect()
}

/// Запрос волны связан с конкретным входом, включая гостя. На время ожидания
/// каталога оба замка свободны. При возврате проверяем поколение под замком смены медиатеки.
struct WaveScope<'a> {
  owners: &'a crate::settings_profile_v2_scope::Reviews,
  db: &'a Db,
  stamp: String,
}

impl<'a> WaveScope<'a> {
  const STALE: &'static str = "Сессия сменилась — повтори";

  fn capture(owners: &'a crate::settings_profile_v2_scope::Reviews, db: &'a Db, expected: Option<&str>) -> Res<Self> {
    let stamp = owners.with_scoped_owner(|_, current| {
      if expected != Some(current) {
        return Err(crate::settings_profile_v2_codec::ProfileError::Stale);
      }
      Ok(current.to_owned())
    }).map_err(|_| Self::STALE.to_owned())?;
    Ok(Self { owners, db, stamp })
  }

  fn guarded<T>(&self, apply: impl FnOnce() -> Res<T>) -> Res<T> {
    self.owners.with_expected_owner(&self.stamp, |_| Ok(apply())).map_err(|_| Self::STALE.to_owned())?
  }

  fn store<T>(&self, apply: impl FnOnce(&mut Store) -> Res<T>) -> Res<T> {
    self.guarded(|| {
      let mut store = self.db.0.lock().map_err(err)?;
      apply(&mut store)
    })
  }

  fn check(&self) -> Res<()> { self.guarded(|| Ok(())) }

  fn save_similar(&self, reference: &str, tracks: &[Track]) -> Res<()> {
    self.store(|store| {
      if let Err(e) = store.put_similar(reference, tracks) {
        log::warn!("кэш похожих: {e}");
      }
      Ok(())
    })
  }

  fn save_portion(
    &self, tracks: &[Track], mode: &str, served: Option<(&str, Vec<crate::store::ServedEvent>)>, seed_refs: &[String],
  ) -> Res<HashMap<String, Track>> {
    self.store(|store| {
      store.upsert_tracks(tracks).map_err(err)?;
      // Приватная выдача не имеет сессии журнала. Сбой журнала не отменяет воспроизведение.
      if let Some((sid, items)) = served {
        if let Err(e) = store.log_wave_served(sid, mode, &items) {
          log::warn!("журнал волны: {e}");
        }
      }
      Ok(store.tracks(seed_refs).unwrap_or_default().into_iter().map(|t| (t.ref_.clone(), t)).collect())
    })
  }
}

/// «Похожие» через кэш на сутки (docs/WAVE.md 4.4): повторная порция от тех же сидов не ходит в сеть.
/// Берём с запасом (40) и режем до `limit`; ошибки сети не кэшируются.
async fn similar_cached(core: &Core, scope: &WaveScope<'_>, r: &str, limit: u32) -> Res<Vec<Track>> {
  const DAY_MS: i64 = 24 * 3600 * 1000;
  let cached = scope.store(|store| Ok(store.cached_similar(r, DAY_MS).ok().flatten()))?;
  let mut list = match cached {
    Some(v) => v,
    None => {
      let v = core.similar(r, limit.max(40)).await.map_err(err)?;
      scope.save_similar(r, &v)?;
      v
    }
  };
  list.truncate(limit as usize);
  Ok(list)
}

/// Сервис, от которого стартует волна (`general.platform`): Яндекс — если выбран и подключён,
/// иначе SoundCloud (и для оставшегося в настройках `vk` — VK убран).
fn platform_service(platform: Option<&str>, has_ym: bool) -> ServiceId {
  match platform {
    Some(k) if has_ym && k == ServiceId::Ym.key() => ServiceId::Ym,
    _ => ServiceId::Sc,
  }
}

/// Артисты, выбранные при регистрации (docs/WAVE.md): знакомыми считаются **все** выбранные — по точному ID сервиса,
/// как на iPhone и Android; стартовую порцию дают первые два из тех, что не в «Не предлагать» и действительно артисты.
fn starter_split<'a>(
  artists: &'a [crate::providers::ArtistRef],
  never: &std::collections::HashSet<String>,
) -> (Vec<String>, Vec<&'a crate::providers::ArtistRef>) {
  let known = artists.iter().map(|a| a.ref_.clone()).collect();
  let pool = artists.iter().filter(|a| {
    !never.contains(&a.name.trim().to_lowercase()) &&
      [ServiceId::Sc, ServiceId::Ym, ServiceId::Sp, ServiceId::Yt].into_iter().any(|s| is_kind(&a.ref_, s, RefKind::Artist))
  }).take(2).collect();
  (known, pool)
}

#[tauri::command]
pub async fn wave_portion(
  app: tauri::AppHandle, core: State<'_, Arc<Core>>, db: State<'_, Db>, req: WaveRequest, scope_token: Option<String>,
) -> Res<Vec<serde_json::Value>> {
  let scope = WaveScope::capture(&crate::settings_profile::PROFILE_REVIEWS, &db, scope_token.as_deref())?;
  crate::offline::guard()?;
  use crate::store::ServedEvent;
  use crate::wave::{artist_key, pick_with_stats, tag_set, Filter, Origin, Rng, Session, PORTION};
  let mut rng = Rng::new(crate::store::now_ms() as u64);
  // что зашло в сессии — свежие в конце; берём до трёх последних
  let live: Vec<String> = seedable(req.session.iter().rev().map(|t| t.ref_.clone()).collect()).into_iter().take(3).collect();
  let mut session = Session {
    skipped_artists: req.skipped_artists.iter().map(|a| a.to_lowercase()).collect(),
    recent_artists: req.served_artists.iter().map(|a| a.to_lowercase()).collect(),
    ..Default::default()
  };
  for a in &session.recent_artists {
    *session.served.entry(a.clone()).or_insert(0) += 1;
  }
  for (i, t) in req.session.iter().rev().enumerate() {
    // свежее зашедшее весит больше
    let w = 1.0 / (1.0 + i as f64 * 0.5);
    for tag in tag_set(t) {
      *session.tags.entry(tag).or_insert(0.0) += w;
    }
  }
  // теги пропущенных — в минус, вдвое слабее, чем теги зашедших (докажет ещё один пропуск — потянет сильнее)
  for (i, t) in req.skipped_tracks.iter().rev().enumerate() {
    let w = 0.5 / (1.0 + i as f64 * 0.5);
    for tag in tag_set(t) {
      *session.tags.entry(tag).or_insert(0.0) -= w;
    }
  }
  let mode = req.mode.as_deref().filter(|m| crate::wave::MODES.contains(m)).unwrap_or("own").to_owned();
  // История повторов исполнителей: у исключений и фактического стыка с живой очередью разный смысл.
  // Сохраняем порядок, включая повторные позиции, добавленные пользователем вручную.
  let history = req.repeat_history.as_deref().unwrap_or(&req.exclude);
  let history_refs: Vec<String> = history.iter().rev().take(crate::wave::repeats::WINDOW - 1).rev().cloned().collect();
  let (seeds, taste, filter, platform, fav_artists, style) = scope.store(|store| {
    let known: std::collections::HashMap<String, Track> =
      store.tracks(&history_refs).unwrap_or_default().into_iter().map(|t| (t.ref_.clone(), t)).collect();
    // неизвестный трек — пустая группа, чтобы не сдвинуть окно
    let history = history_refs.iter().map(|r| known.get(r).map(crate::wave::repeats::track_keys).unwrap_or_default()).collect();
    // волна по треку: его исполнители — смысл волны, правило повторов к ним не применяется
    let exempt = req.seed.as_ref().map(|s| { let k = crate::wave::repeats::track_keys(s); k.strong.into_iter().chain(k.weak).collect() }).unwrap_or_default();
    session.repeats = crate::wave::repeats::Repeats::new(history, exempt);
    if !req.session.is_empty() {
      store.upsert_tracks(&req.session).map_err(err)?;
    }
    // сиды, чьи предложения в волне чаще всего пропускали (по журналу за 30 дней)
    let weak = store.weak_seeds(30).unwrap_or_default();
    let seeds = match &req.seed {
      // стиль «по треку» держится всю сессию; зашедшее в ней понемногу его уточняет
      Some(s) => {
        store.upsert_tracks(std::slice::from_ref(s)).map_err(err)?;
        let mut v = seedable(vec![s.ref_.clone()]);
        v.extend(live.iter().filter(|r| **r != s.ref_).take(2).cloned());
        v
      }
      None if !live.is_empty() => {
        // волна учится на ходу: зашедшее в сессии + немного общего вкуса и разведки
        let mut v = live.clone();
        let fresh = seedable(store.recent_like_refs(15).map_err(err)?);
        let fresh: Vec<String> = fresh.into_iter().filter(|r| !v.contains(r)).collect();
        v.extend(rng.weighted_sample(&seed_weights(&fresh, &[], &weak), 2));
        let old = seedable(store.old_like_refs(15, 300).map_err(err)?);
        v.extend(rng.sample(&old, 1));
        v
      }
      None => {
        let likes = seedable(store.recent_like_refs(15).map_err(err)?);
        let finished = seedable(store.recent_finished_refs(10).map_err(err)?);
        let mut fresh = likes.clone();
        for r in &finished {
          if !fresh.contains(r) {
            fresh.push(r.clone());
          }
        }
        if fresh.is_empty() {
          fresh = seedable(store.recent_recommendation_refs(10).map_err(err)?);
        }
        // настроение — больше сидов, чтобы было из чего выбрать подходящее
        let wide = req.mode.as_deref().is_some_and(|m| m != "own");
        // свежее — чаще, «и лайкнут, и дослушан» — ещё чаще, сид с провальными предложениями — реже
        let both: Vec<String> = likes.iter().filter(|r| finished.contains(r)).cloned().collect();
        let mut seeds = rng.weighted_sample(&seed_weights(&fresh, &both, &weak), if wide { 8 } else { 5 });
        // 10–20 % «разведки»: похожие от случайного старого лайка
        let old = seedable(store.old_like_refs(15, 300).map_err(err)?);
        seeds.extend(rng.sample(&old, 1));
        seeds
      }
    };
    let (_, min_plays_unknown) = crate::wave::familiarity(&mode, req.seed.is_some(), 0);
    let raw = store.setting("wave.discovery").ok().flatten();
    let discovery = crate::wave_discovery::Discovery::from_setting(req.discovery.as_deref().or_else(|| raw.as_ref().and_then(|v| v.as_str())));
    // экран «Вкус»: «Больше» / «Меньше» — в оценку, «Никогда» — в фильтр
    let (artist_pref, never_artists) = crate::wave::artist_prefs(store.setting("wave.artist_prefs").ok().flatten().as_ref());
    let filter = Filter {
      never_artists,
      recent: store.played_since_days(7).map_err(err)?,
      banned: store.disliked_refs().map_err(err)?.into_iter().collect(),
      exclude: req.exclude.into_iter().collect(),
      paused_artists: req.paused_artists.iter().map(|a| a.to_lowercase()).collect(),
      discovery: Some(discovery),
      min_plays_unknown,
      ..Default::default()
    };
    // знакомое в котёл: популярные треки 1–2 любимых / слушаемых артистов, у волны по треку —
    // артиста этого трека (его другие треки)
    let fav_artists: Vec<String> = match &req.seed {
      Some(s) => s.artists.first().map(|a| vec![a.ref_.clone()]).unwrap_or_default(),
      None => {
        let all = store.favorite_artist_refs(15).unwrap_or_default();
        rng.sample(&all, if matches!(mode.as_str(), "own" | "popular") { 2 } else { 1 })
      }
    };
    let platform = store.setting("general.platform").ok().flatten().and_then(|v| v.as_str().map(str::to_owned));
    let mut taste = store.taste().map_err(err)?;
    taste.hour_share = store.hour_share(req.tz_min.unwrap_or(0)).unwrap_or_default();
    // профили тегов: общий и (для настроений) режима — по ним `profile_fit` / `mode_profile`; сбой не ломает волну
    taste.tag_profile = store.tag_profile(None).unwrap_or_default();
    if crate::wave::is_mood(&mode) {
      taste.mode_tag_profile = store.tag_profile(Some(&mode)).unwrap_or_default();
    }
    // соседи по карте исполнителей (граф кэшируется на минуту); сбой не ломает волну
    taste.scene = crate::artist_graph::scene_for(store).unwrap_or_default();
    taste.artist_pref = artist_pref;
    taste.own_moods = store.all_track_moods().unwrap_or_default();
    let language = store.setting("wave.track_language").ok().flatten();
    let genre = store.setting("wave.genre").ok().flatten();
    let style = crate::wave_style::Policy::new(
      req.track_language.as_deref().or_else(|| language.as_ref().and_then(|v| v.as_str())),
      req.genre.as_deref().or_else(|| genre.as_ref().and_then(|v| v.as_str())),
    );
    Ok((seeds, taste, filter, platform, fav_artists, style))
  })?;

  let (starter_known, starter) = starter_split(&req.starter_artists, &filter.never_artists);
  let has_ym = core.has_yandex().await;
  scope.check()?;
  // старые лайки VK похожих не дают — сервис убран
  let mut seeds: Vec<String> = seedable(seeds)
    .into_iter()
    .filter(|r| (has_ym || !is_kind(r, ServiceId::Ym, RefKind::Track)) && !is_kind(r, ServiceId::Vk, RefKind::Track))
    .collect();
  let source = req.source;
  if matches!(source, Some(ServiceId::Local | ServiceId::Vk)) || (source == Some(ServiceId::Ym) && !has_ym) {
    return Err("wave_provider_unavailable".into());
  }
  let platform = source.unwrap_or_else(|| platform_service(platform.as_deref(), has_ym));
  let mut taste = taste;
  taste.starter_refs.extend(starter_known);
  let mut starter_pool = Vec::new();
  if mode == "own" && req.seed.is_none() && !starter.is_empty() {
    let (slots, liked) = scope.store(|store| {
      let count = store.starter_play_count().unwrap_or(20);
      let slots = (4 * 20usize.saturating_sub(count) + 19) / 20;
      let liked = if slots == 0 { Vec::new() } else { store.favorites().unwrap_or_default() };
      Ok((slots, liked))
    })?;
    if slots > 0 {
      let allowed = |t: &Track| t.available && !filter.banned.contains(&t.ref_) &&
        !crate::wave::artist_keys(t).iter().any(|k| filter.never_artists.contains(k));
      let (catalog, library, liked) = (&**core, &scope, &liked);
      let rows = futures_util::future::join_all(starter.iter().copied().map(|a| async move {
        let local = liked.iter().map(|l| &l.track).find(|t| allowed(t) && t.artists.iter().any(|credit| credit.ref_ == a.ref_)).cloned();
        let seed = match local {
          Some(t) => t,
          None => match catalog.artist_top(&a.ref_, 5).await.unwrap_or_default().into_iter()
            .find(|t| allowed(t) && t.artists.iter().any(|credit| credit.ref_ == a.ref_)) { Some(t) => t, None => return Vec::new() },
        };
        let similar = similar_cached(catalog, library, &seed.ref_, 9).await.unwrap_or_default();
        std::iter::once(seed).chain(similar.into_iter().filter(allowed)).collect::<Vec<_>>()
      })).await;
      scope.check()?;
      let mut seen = std::collections::HashSet::new();
      for i in 0..rows.iter().map(Vec::len).max().unwrap_or(0) {
        for t in rows.iter().filter_map(|row| row.get(i)) {
          if starter_pool.len() < slots && !filter.exclude.contains(&t.ref_) && seen.insert(t.ref_.clone()) { starter_pool.push(t.clone()); }
        }
      }
    }
  }
  // «Свежее» (docs/PACK_2.md §4): новинки исполнителей не старше 30 дней, которых нет в `plays`. Хватает —
  // только они; мало — честная плашка у интерфейса (`why.kind` ≠ `fresh`) и добор похожими, которых тоже нет в `plays`
  let played = if mode == "fresh" { scope.store(|s| Ok(s.played_refs_all().unwrap_or_default()))? } else { Default::default() };
  let (fresh, fresh_provider_failed) = if mode == "fresh" {
    fresh_candidates(core.inner(), &scope, has_ym, &played, &filter).await?
  } else { (Vec::new(), false) };
  // Raw release count does not establish a requested language/genre. Keep the
  // standard unplayed fallback available for typed filters until evidence is checked.
  let fresh_only = !style.active() && fresh.len() >= crate::wave::FRESH_MIN;
  if fresh_only {
    seeds.clear();
  }
  // Новичок: в Sonar ни лайков, ни прослушиваний — волна стартует от лайков (а если их нет —
  // от плейлистов) в выбранном сервисе. Их артисты считаются любимыми.
  if seeds.is_empty() && !fresh_only && starter_pool.is_empty() {
    let id = platform;
    let svc = id.key();
    let pl = likes_ref(id).expect("sc/ym have likes");
    let mut pool: Vec<Track> = core.service_playlist(&pl).await.map(|p| p.tracks).unwrap_or_default();
    scope.check()?;
    if pool.is_empty() {
      if let Ok(lists) = core.service_playlists(svc).await {
        for l in lists.iter().filter(|l| !l.ref_.ends_with("likes")).take(3) {
          scope.check()?;
          if let Ok(p) = core.service_playlist(&l.ref_).await {
            pool.extend(p.tracks);
          }
        }
      }
    }
    scope.check()?;
    pool.truncate(300);
    for t in &pool {
      taste.liked_artists.extend(crate::wave::artist_keys(t));
    }
    let refs: Vec<String> = pool.iter().take(60).map(|t| t.ref_.clone()).collect();
    seeds = rng.sample(&refs, 6);
  }
  if seeds.is_empty() && !fresh_only && starter_pool.is_empty() && !style.active() {
    return Err("Волне пока не от чего оттолкнуться — лайкни или послушай пару треков.".into());
  }
  let limit = if filter.discovery == Some(crate::wave_discovery::Discovery::High) { 40 } else if mode == "own" { 25 } else { 35 };
  let fav_artists: Vec<String> =
    fav_artists.into_iter().filter(|r| !fresh_only && (has_ym || !is_kind(r, ServiceId::Ym, RefKind::Artist))).collect();
  let (results, tops) = futures_util::join!(
    futures_util::future::join_all(seeds.iter().map(|r| similar_cached(&core, &scope, r, limit))),
    futures_util::future::join_all(fav_artists.iter().map(|a| core.artist_top(a, 10))),
  );
  scope.check()?;
  let mut cands = starter_pool;
  let mut origin = Origin::default();
  let mut first_err = None;
  let mut provider_failed = fresh_provider_failed;
  for (seed, r) in seeds.iter().zip(results) {
    match r {
      Ok(v) => {
        origin.add(seed, &v, live.contains(seed));
        cands.extend(v)
      }
      Err(e) => {
        provider_failed = true;
        first_err.get_or_insert_with(|| e.to_string());
      }
    }
  }
  for (artist, top) in fav_artists.iter().zip(tops) {
    match top {
      Ok(v) => { origin.add_artist(artist, &v); cands.extend(v); }
      Err(_) => provider_failed = true,
    }
  }
  if mode == "fresh" {
    // добор — только то, чего нет в `plays`; свежие — первыми
    cands.retain(|t| !played.contains(&t.ref_));
    cands.splice(0..0, fresh.iter().cloned());
  }
  if cands.is_empty() && !style.active() {
    return Err(first_err.unwrap_or_else(|| "Похожих треков не нашлось — попробуй лайкнуть что-нибудь ещё.".into()));
  }
  // второй шаг (разведка, docs/WAVE.md 4.2): похожие от лучших кандидатов незнакомых артистов —
  // «Обычное» — 1 запрос, настроения и волна по треку — без него
  let hops = match mode.as_str() {
    _ if req.seed.is_some() => 0,
    "own" => 1,
    _ => 0,
  };
  if hops > 0 {
    let unknown = |t: &Track| {
      crate::wave::artist_keys(t)
        .iter()
        .all(|k| !taste.liked_artists.contains(k) && taste.plays.get(k).is_none_or(|p| *p <= 0.0))
    };
    let mut best: Vec<&Track> = cands.iter().filter(|t| unknown(t) && !filter.banned.contains(&t.ref_)).collect();
    best.sort_by(|a, b| {
      let r = |t: &Track| origin.rank.get(&t.ref_).copied().unwrap_or(0.0);
      r(b).partial_cmp(&r(a)).unwrap_or(std::cmp::Ordering::Equal)
    });
    let mut artists = std::collections::HashSet::new();
    let hop_refs: Vec<String> = best
      .into_iter()
      .filter(|t| artists.insert(artist_key(t)))
      .take(hops)
      .map(|t| t.ref_.clone())
      .collect();
    let more = futures_util::future::join_all(hop_refs.iter().map(|r| similar_cached(&core, &scope, r, 20))).await;
    scope.check()?;
    for (r, res) in hop_refs.iter().zip(more) {
      match res {
        Ok(v) => { origin.add_hop(r, &v); cands.extend(v); }
        Err(_) => provider_failed = true,
      }
    }
  }
  let prefer = platform.as_str();
  let n = req.n.unwrap_or(PORTION);
  let mut filter = filter;
  filter.fresh = fresh.iter().map(|t| t.ref_.clone()).collect();
  // свои забытые лайки (docs/WAVE.md 4.1): «Обычное» — 3 из 10, настроение — до 2, на места 2, 5, 8
  let k = crate::wave::liked_share(&mode, req.seed.is_some());
  let mut pool = if k > 0 {
    scope.store(|store| {
      let mut pool = store.forgotten_likes(30, 40).unwrap_or_default();
      // треки со своим тегом под это настроение — туда же, даже если не в Любимых (кроме недавно игравших)
      let tagged = crate::wave::own_mood_refs(&taste.own_moods, &mode, &filter.recent);
      if !tagged.is_empty() {
        pool.extend(store.tracks(&tagged).unwrap_or_default());
      }
      Ok(pool)
    })?
  } else { Vec::new() };
  let allowed_source = |track: &Track| source.is_none_or(|s| is_kind(&track.ref_, s, RefKind::Track));
  pool.retain(allowed_source);
  cands.retain(allowed_source);
  if style.active() {
    // A selected track remains a related-only seed, and "fresh" remains release-date based.
    let can_widen = req.seed.is_none() && mode != "fresh";
    let sources = source.map_or_else(|| wave_style_sources(platform, has_ym), |s| vec![s]);
    if can_widen {
      let cached = scope.store(|store| {
        Ok(sources.iter().flat_map(|source| store.wave_style_reserve(source.as_str()).unwrap_or_default()).collect::<Vec<_>>())
      })?;
      cands.extend(cached);
    }
    let mut ranks = score_wave_style(&app, &scope.stamp, style, &filter, &cands, &pool).await?;
    if can_widen && !wave_has_variety(cands.iter().chain(&pool), &ranks, n) {
      scope.check()?;
      crate::offline::guard()?;
      let queries = style.supplement_queries(&mode);
      let routes = sources.iter().flat_map(|source| queries.iter().map(move |query| (*source, query.as_str())));
      let mut artists = std::collections::HashSet::new();
      let compatible_anchors = cands.iter().chain(&pool)
        .filter(|t| ranks.get(&t.ref_).is_some_and(|rank| *rank < 6))
        .filter(|t| artists.insert(crate::wave::artist_key(t)))
        .take(2).map(|t| t.ref_.clone()).collect::<Vec<_>>();
      let budget = std::time::Duration::from_secs(5);
      let (extra, near) = futures_util::join!(
        futures_util::future::join_all(routes.map(|(source, query)| {
          let core = &**core;
          async move { tokio::time::timeout(budget, core.search(query, source.as_str(), 30)).await }
        })),
        futures_util::future::join_all(compatible_anchors.iter().map(|anchor| {
          tokio::time::timeout(budget, similar_cached(&core, &scope, anchor, 24))
        })),
      );
      crate::offline::guard()?;
      for result in extra {
        match result {
          Ok(Ok(tracks)) => cands.extend(tracks),
          Ok(Err(_)) | Err(_) => provider_failed = true,
        }
      }
      for (anchor, result) in compatible_anchors.iter().zip(near) {
        match result {
          Ok(Ok(tracks)) => { origin.add_hop(anchor, &tracks); cands.extend(tracks); }
          Ok(Err(_)) | Err(_) => provider_failed = true,
        }
      }
      ranks = score_wave_style(&app, &scope.stamp, style, &filter, &cands, &pool).await?;
    }
    filter.evidence = Some(ranks);
  }
  if k > 0 {
    let liked = crate::wave::pick_liked(pool, &taste, &session, &filter, &mode, k, &mut rng);
    filter.forgotten = liked.iter().map(|p| p.track.ref_.clone()).collect();
    cands.extend(liked.into_iter().map(|p| p.track));
  }
  // Добор из соседей и резерва тоже подчиняется явному выбору сервиса.
  cands.retain(allowed_source);
  let constrained = style.active() || source.is_some();
  let (mut out, mut repeats) = pick_with_stats(cands.clone(), &taste, &origin, &session, &filter, Some(prefer), &mode, n, false, &mut rng);
  let minimum = if constrained { n } else { n.min(3) };
  if out.len() < minimum && mode != "fresh" {
    let relaxed = pick_with_stats(cands, &taste, &origin, &session, &filter, Some(prefer), &mode, n, true, &mut rng);
    if relaxed.0.len() > out.len() { (out, repeats) = relaxed; }
  }
  // повторы исполнителей: только локальный журнал — нехватка альтернатив (`short`) или их не пустили другие правила (`blocked`)
  if repeats.relaxed_gap + repeats.relaxed_cap > 0 {
    log::info!("волна: повторы ослаблены — интервал {}, лимит {}, нехватка {}, не пустили правила {}", repeats.relaxed_gap, repeats.relaxed_cap, repeats.short, repeats.blocked);
  }
  let unknown = out.iter().filter(|p| !crate::wave::is_known(&p.track, &taste)).count();
  let discovery_short = filter.discovery.is_some_and(|d| d.short(out.len(), unknown));
  let shortage = (constrained && out.len() < n).then_some(if provider_failed { "provider" } else { "matches" });
  if out.is_empty() && constrained {
    return Err(if provider_failed { "wave_provider_unavailable" } else { "Мало совпадений. Попробуй другой язык или жанр" }.into());
  }
  let tracks: Vec<Track> = out.iter().map(|p| p.track.clone()).collect();
  let served = req.session_id.as_deref().filter(|s| !s.is_empty()).map(|sid| {
    let items: Vec<ServedEvent> = out
      .iter()
      .map(|p| ServedEvent {
        ref_: p.track.ref_.clone(),
        artist: artist_key(&p.track),
        source: p.source.into(),
        seed_ref: origin.seed_of.get(&p.track.ref_).cloned(),
        features_json: serde_json::to_string(&p.features).ok(),
      })
      .collect();
    (sid, items)
  });
  // «Почему этот трек»: к каждому — `why` { kind, title?, artist? } (сид — название и артист, у `artist` — имя)
  let by_seed = req.seed.as_ref().map(|s| s.ref_.clone());
  let fresh_refs: std::collections::HashSet<String> = fresh.iter().map(|t| t.ref_.clone()).collect();
  let reasons: Vec<(&str, Option<String>)> = out.iter().map(|p| crate::wave::why(p, &origin, by_seed.as_deref())).collect();
  let seed_refs: Vec<String> = reasons.iter().filter(|r| r.0 != "artist").filter_map(|r| r.1.clone()).collect();
  let seeds = scope.save_portion(&tracks, &mode, served, &seed_refs)?;
  Ok(
    tracks
      .into_iter()
      .zip(reasons)
      .enumerate()
      .map(|(index, (t, (kind, seed)))| {
        let kind = if fresh_refs.contains(&t.ref_) { "fresh" } else { kind };
        let mut why = serde_json::json!({ "kind": kind });
        match (kind, seed) {
          ("artist", Some(a)) => {
            let name = t.artists.iter().find(|x| x.ref_ == a).map(|x| x.name.clone()).unwrap_or_else(|| t.artist.clone());
            why["artist"] = name.into();
          }
          (_, Some(r)) => {
            if let Some(s) = seeds.get(&r) {
              why["title"] = s.title.clone().into();
              why["artist"] = s.artist.clone().into();
            }
          }
          _ => {}
        }
        let mut v = serde_json::to_value(&t).unwrap_or_default();
        v["why"] = why;
        if index == 0 {
          if let Some(reason) = shortage { v["wave_shortage"] = reason.into(); }
          if discovery_short { v["wave_discovery_short"] = true.into(); }
        }
        v
      })
      .collect(),
  )
}

/// Search only playable catalogs, including alternatives to the preferred starting service.
fn wave_style_sources(preferred: ServiceId, has_ym: bool) -> Vec<ServiceId> {
  let mut out = vec![preferred, ServiceId::Sc, ServiceId::Yt];
  if has_ym { out.push(ServiceId::Ym); }
  let mut seen = std::collections::HashSet::new();
  out.retain(|source| (*source != ServiceId::Ym || has_ym) && seen.insert(*source));
  out
}

async fn score_wave_style(
  app: &tauri::AppHandle, stamp: &str, style: crate::wave_style::Policy, filter: &crate::wave::Filter,
  candidates: &[Track], forgotten: &[Track],
) -> Res<HashMap<String, u8>> {
  let tracks = candidates.iter().chain(forgotten)
    .filter(|t| t.available && !filter.banned.contains(&t.ref_) && !filter.exclude.contains(&t.ref_)
      && !filter.paused_artists.contains(&crate::wave::artist_key(t)) && !filter.is_never(t))
    .map(|track| (track.ref_.clone(), track.tags.clone())).collect::<Vec<_>>();
  let app = app.clone();
  let stamp = stamp.to_owned();
  tauri::async_runtime::spawn_blocking(move || {
    let state = app.state::<Db>();
    let scope = WaveScope::capture(&crate::settings_profile::PROFILE_REVIEWS, &state, Some(&stamp))?;
    wave_style_ranks(&scope, style, &tracks)
  }).await.map_err(err)?
}

fn wave_has_variety<'a>(candidates: impl Iterator<Item = &'a Track>, ranks: &HashMap<String, u8>, n: usize) -> bool {
  let mut recordings = std::collections::HashSet::new();
  let mut artists = std::collections::HashSet::new();
  for t in candidates.filter(|t| ranks.contains_key(&t.ref_)) {
    let key = crate::wave::styled_recording_key(t);
    artists.insert(key.1.clone());
    recordings.insert(key);
    if recordings.len() >= n && artists.len() >= n.div_ceil(2) { return true; }
  }
  false
}

fn wave_style_ranks(
  scope: &WaveScope<'_>,
  style: crate::wave_style::Policy,
  tracks: &[(String, Option<String>)],
) -> Res<std::collections::HashMap<String, u8>> {
  use crate::wave_style::{Language, Memo};
  use std::collections::{HashMap, HashSet};
  static MEMO: std::sync::LazyLock<Mutex<Memo>> = std::sync::LazyLock::new(|| Mutex::new(Memo::default()));
  let mut by_ref: BTreeMap<_, _> = BTreeMap::new();
  for (reference, tags) in tracks {
    by_ref.entry(reference).and_modify(|saved: &mut &Option<String>| {
      if saved.as_deref().is_none_or(str::is_empty) { *saved = tags; }
    }).or_insert(tags);
  }
  let tracks: Vec<_> = by_ref.into_iter().collect();
  let cached = if style.needs_lyrics() {
    scope.store(|store| Ok(tracks.iter().map(|(r, _)| store.lyrics_cached(r).ok().flatten()).collect::<Vec<_>>()))?
  } else { Vec::new() };
  let mut memo = MEMO.lock().unwrap();
  let mut out = HashMap::new();
  for (i, (reference, tags)) in tracks.into_iter().enumerate() {
    let original = cached.get(i).and_then(Option::as_ref)
      .and_then(|row| crate::lyrics::cache::decode(Some(row)).lyrics)
      .map(|lyrics| {
        let mut timestamps = HashSet::new();
        let lines: Vec<String> = lyrics.lines.iter()
          .filter(|line| !line.is_background && !line.text.trim().is_empty())
          .filter(|line| !lyrics.is_synced || timestamps.insert(((line.time * 1000.0).round() as i64, line.text.as_str())))
          .take(300).map(|line| line.text.chars().take(500).collect()).collect();
        memo.assess(reference, &lines)
      }).unwrap_or(Language::Unknown);
    if let Some(rank) = style.rank(reference, tags.as_deref().unwrap_or_default(), original) {
      out.insert(reference.clone(), rank);
    }
  }
  Ok(out)
}

/// Кандидаты «Свежего» держатся полчаса: каждая порция не должна заново обходить всех исполнителей.
const FRESH_TTL: std::time::Duration = std::time::Duration::from_secs(30 * 60);
/// Подбор зависит от истории конкретного входа и подключения Яндекса.
struct FreshMemo {
  stamp: String,
  at: std::time::Instant,
  has_ym: bool,
  tracks: Vec<(Track, Option<String>)>,
}
static FRESH_MEMO: Mutex<Option<FreshMemo>> = Mutex::new(None);

impl WaveScope<'_> {
  fn fresh(&self, memo: &Mutex<Option<FreshMemo>>, has_ym: bool) -> Res<Option<Vec<(Track, Option<String>)>>> {
    self.guarded(|| Ok(memo.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
      .filter(|m| m.stamp == self.stamp && m.has_ym == has_ym && m.at.elapsed() < FRESH_TTL)
      .map(|m| m.tracks.clone())))
  }

  fn remember_fresh(&self, memo: &Mutex<Option<FreshMemo>>, has_ym: bool, tracks: &[(Track, Option<String>)]) -> Res<()> {
    self.guarded(|| {
      *memo.lock().unwrap_or_else(|e| e.into_inner()) = Some(FreshMemo {
        stamp: self.stamp.clone(), at: std::time::Instant::now(), has_ym, tracks: tracks.to_vec(),
      });
      Ok(())
    })
  }
}

/// Новинки для «Свежего» (docs/PACK_2.md §4): исполнители лайков и самые слушаемые (`release_artist_refs`) и соседи
/// по карте (`artist_graph::neighbor_refs`); у SoundCloud — свежие треки с датой, у альбомов и синглов не старше
/// 30 дней — их треки. Отбор по дате и `plays` — `wave::fresh_pool`; дата неизвестна — не берём.
async fn fresh_candidates(
  core: &Arc<Core>, scope: &WaveScope<'_>, has_ym: bool, played: &std::collections::HashSet<String>, filter: &crate::wave::Filter,
) -> Res<(Vec<Track>, bool)> {
  let today = crate::wave::today(crate::store::now_ms());
  let cached = scope.fresh(&FRESH_MEMO, has_ym)?;
  let (all, provider_failed) = match cached {
    Some(v) => (v, false),
    None => {
      let artists = scope.store(|store| {
        let mut v = store.release_artist_refs(24).unwrap_or_default();
        for r in crate::artist_graph::neighbor_refs(store, 8).unwrap_or_default() {
          if !v.contains(&r) {
            v.push(r);
          }
        }
        Ok(v)
      })?;
      let artists: Vec<String> = artists.into_iter().filter(|r| has_ym || is_kind(r, ServiceId::Sc, RefKind::Artist)).collect();
      let lists = futures_util::future::try_join_all(artists.iter().map(|r| {
        let core = core.clone();
        async move {
          // При смене входа не продолжать обход каталога по артистам старой медиатеки.
          scope.check()?;
          let mut out: Vec<(Track, Option<String>)> = Vec::new();
          let mut failed = false;
          if is_kind(r, ServiceId::Sc, RefKind::Artist) {
            for t in fresh_provider_rows(core.sc_recent_tracks(r, 6).await, &mut failed) {
              out.push((t.track, t.released));
            }
            scope.check()?;
          }
          for a in fresh_provider_rows(core.artist_albums(r).await, &mut failed).into_iter().take(3) {
            if !crate::wave::is_fresh(a.released.as_deref(), today) {
              continue;
            }
            scope.check()?;
            match core.album_page(&a.ref_).await {
              Ok(page) => out.extend(page.tracks.into_iter().take(12).map(|t| (t, a.released.clone()))),
              Err(_) => failed = true,
            }
          }
          Ok::<_, String>((out, failed))
        }
      }))
      .await?;
      scope.check()?;
      let provider_failed = lists.iter().any(|(_, failed)| *failed);
      let v: Vec<(Track, Option<String>)> = lists.into_iter().flat_map(|(rows, _)| rows).collect();
      // Never memoize a partial or empty result: retry must be able to reach providers again.
      if !provider_failed && !v.is_empty() {
        scope.remember_fresh(&FRESH_MEMO, has_ym, &v)?;
      }
      (v, provider_failed)
    }
  };
  // уже выданные в этой сессии — не кандидаты: иначе, когда новинки кончились, порог `FRESH_MIN` всё равно
  // проходил по выданным, и волна вставала вместо добора незнакомым
  Ok((crate::wave::fresh_pool(all, today, played, filter).into_iter().filter(|t| !filter.exclude.contains(&t.ref_)).collect(), provider_failed))
}

fn fresh_provider_rows<T, E>(rows: Result<Vec<T>, E>, failed: &mut bool) -> Vec<T> {
  match rows {
    Ok(rows) => rows,
    Err(_) => { *failed = true; Vec::new() }
  }
}

/// Сигнал волне: `dislike` / `undislike` (👎 и отмена), `skip` (ручной пропуск с оценкой < 0),
/// `end` — исход трека волны для журнала (`session_id`, `reward` по `reward.ts`, `played_ms`).
#[tauri::command]
pub fn wave_feedback(
  db: State<'_, Db>,
  event: String,
  track: Track,
  played_ms: Option<i64>,
  session_id: Option<String>,
  reward: Option<f64>,
  scope_token: Option<String>,
) -> Res<()> {
  let scope = WaveScope::capture(&crate::settings_profile::PROFILE_REVIEWS, &db, scope_token.as_deref())?;
  apply_wave_feedback(&scope, &event, &track, played_ms, session_id.as_deref(), reward)
}

fn apply_wave_feedback(
  scope: &WaveScope<'_>, event: &str, track: &Track, played_ms: Option<i64>, session_id: Option<&str>, reward: Option<f64>,
) -> Res<()> {
  scope.store(|store| match event {
    "dislike" | "undislike" => {
      store.upsert_tracks(std::slice::from_ref(track)).map_err(err)?;
      store.set_dislike(&track.ref_, &track.artist, event == "dislike").map_err(err)
    }
    "skip" => store.add_skip(&track.ref_, &track.artist, played_ms.unwrap_or(0)).map_err(err),
    "end" => {
      // без сессии или оценки (старый клиент) писать нечего
      if let (Some(sid), Some(r)) = (session_id.filter(|s| !s.is_empty()), reward) {
        store.finish_wave_event(sid, &track.ref_, r, played_ms.unwrap_or(0)).map_err(err)?;
      }
      Ok(())
    }
    _ => Err(format!("неизвестный сигнал {event}")),
  })
}

#[cfg(test)]
mod wave_scope_tests {
  use super::*;
  use crate::settings_profile_v2_scope::{Owner, Reviews};
  use crate::store::ServedEvent;

  fn account(id: &str) -> Owner { Owner::Account { namespace: "test".into(), id: id.into() } }
  fn track() -> Track {
    Track {
      ref_: "sc:42".into(), title: "Тест".into(), artist: "A".into(), artists: vec![], album: None,
      duration_ms: 180_000, cover_url: None, url: None, explicit: false, available: true, plays: None, tags: None, release_year: None,
    }
  }
  fn served() -> Option<(&'static str, Vec<ServedEvent>)> {
    Some(("session", vec![ServedEvent {
      ref_: "sc:42".into(), artist: "a".into(), source: "similar".into(), seed_ref: Some("sc:1".into()), features_json: None,
    }]))
  }

  fn current_scope<'a>(owners: &'a Reviews, db: &'a Db) -> WaveScope<'a> {
    let stamp = owners.with_scoped_owner(|_, stamp| Ok(stamp.to_owned())).unwrap();
    WaveScope::capture(owners, db, Some(&stamp)).unwrap()
  }

  #[test]
  fn unconfirmed_window_cannot_adopt_a_newly_installed_library() {
    let owners = Reviews::default();
    let db = Db(Mutex::new(Store::memory().unwrap()));
    for owner in [Owner::Guest, account("A"), account("B")] {
      owners.change(owner).unwrap();
      assert!(WaveScope::capture(&owners, &db, None).is_err());
      assert!(WaveScope::capture(&owners, &db, Some("")).is_err());
      current_scope(&owners, &db).check().unwrap();
    }
  }

  #[test]
  fn late_portion_and_feedback_cannot_cross_owner_or_relogin() {
    let owners = Reviews::default();
    let db = Db(Mutex::new(Store::memory().unwrap()));
    assert!(WaveScope::capture(&owners, &db, None).is_err());
    owners.change(account("A")).unwrap();
    let old = current_scope(&owners, &db);
    let t = track();
    // Между запросом каталога и ответом сменили вход. В том числе вернулись к тому же id.
    for owner in [account("B"), account("A"), Owner::Unknown, Owner::Guest] {
      owners.change(owner).unwrap();
      assert!(WaveScope::capture(&owners, &db, Some(&old.stamp)).is_err());
      assert!(old.save_similar("sc:1", &[t.clone()]).is_err());
      assert!(old.save_portion(&[t.clone()], "own", served(), &[]).is_err());
      for event in ["dislike", "undislike", "skip", "end"] {
        assert!(apply_wave_feedback(&old, event, &t, Some(800), Some("session"), Some(-1.0)).is_err());
      }
      let store = db.0.lock().unwrap();
      assert!(store.cached_similar("sc:1", 60_000).unwrap().is_none());
      assert!(store.tracks(&[t.ref_.clone()]).unwrap().is_empty());
      assert!(store.wave_stats(1).unwrap().by_mode.is_empty());
      assert!(store.disliked_refs().unwrap().is_empty());
      assert!(store.taste().unwrap().track_skips.is_empty());
      assert!(!store.has_unpushed().unwrap());
    }
  }

  #[test]
  fn guest_and_current_account_keep_feedback_and_private_portion_has_no_event() {
    for owner in [Owner::Guest, account("A")] {
      let owners = Reviews::default();
      let db = Db(Mutex::new(Store::memory().unwrap()));
      owners.change(owner.clone()).unwrap();
      let old = current_scope(&owners, &db);
      owners.change(owner).unwrap();
      let stamp = owners.with_scoped_owner(|_, stamp| Ok(stamp.to_owned())).unwrap();
      let scope = WaveScope::capture(&owners, &db, Some(&stamp)).unwrap();
      let t = track();
      scope.save_portion(&[t.clone()], "own", None, &[]).unwrap();
      assert!(db.0.lock().unwrap().wave_stats(1).unwrap().by_mode.is_empty());
      scope.save_similar("sc:1", &[t.clone()]).unwrap();
      scope.save_portion(&[t.clone()], "own", served(), &[]).unwrap();
      assert!(apply_wave_feedback(&old, "end", &t, Some(800), Some("session"), Some(-1.0)).is_err());
      assert_eq!(db.0.lock().unwrap().wave_stats(1).unwrap().by_mode[0].played, 0);
      apply_wave_feedback(&scope, "end", &t, Some(160_000), Some("session"), Some(1.0)).unwrap();
      apply_wave_feedback(&scope, "dislike", &t, None, None, None).unwrap();
      apply_wave_feedback(&scope, "skip", &t, Some(800), None, None).unwrap();
      let store = db.0.lock().unwrap();
      let stats = store.wave_stats(1).unwrap();
      let row = &stats.by_mode[0];
      assert_eq!((row.served, row.played, row.avg_reward), (1, 1, 1.0));
      assert_eq!(store.disliked_refs().unwrap(), [t.ref_.clone()]);
      assert!(store.taste().unwrap().track_skips.contains_key(&t.ref_));
      assert_eq!(store.cached_similar("sc:1", 60_000).unwrap().unwrap(), [t]);
    }
  }

  #[test]
  fn fresh_memo_does_not_survive_account_change_or_accept_late_update() {
    let owners = Reviews::default();
    let db = Db(Mutex::new(Store::memory().unwrap()));
    let memo = Mutex::new(None);
    owners.change(account("A")).unwrap();
    let old = current_scope(&owners, &db);
    old.remember_fresh(&memo, true, &[(track(), None)]).unwrap();
    assert!(old.fresh(&memo, true).unwrap().is_some());
    assert!(old.fresh(&memo, false).unwrap().is_none());
    for owner in [account("B"), account("A")] {
      owners.change(owner).unwrap();
      let current = current_scope(&owners, &db);
      assert!(current.fresh(&memo, true).unwrap().is_none());
      assert!(old.remember_fresh(&memo, true, &[(track(), None)]).is_err());
      current.remember_fresh(&memo, true, &[(track(), None)]).unwrap();
    }
  }
}

/// Сводка по журналу волны: по режимам и по источникам — сыграно, доля ранних пропусков, доля
/// дослушанных, средняя оценка. Экрана нет (docs/WAVE.md, этап 6), только команда.
#[tauri::command]
pub fn wave_stats(db: State<'_, Db>, days: Option<i64>) -> Res<crate::store::WaveStats> {
  db.0.lock().unwrap().wave_stats(days.unwrap_or(30)).map_err(err)
}

#[tauri::command]
pub fn disliked_refs(db: State<'_, Db>) -> Res<Vec<String>> {
  db.0.lock().unwrap().disliked_refs().map_err(err)
}

/// Похожие на трек — ряд «Похожее» на главной.
#[tauri::command]
pub async fn similar_tracks(
  core: State<'_, Arc<Core>>, db: State<'_, Db>, track_ref: String, limit: Option<u32>, scope_token: Option<String>,
) -> Res<Vec<Track>> {
  let scope = WaveScope::capture(&crate::settings_profile::PROFILE_REVIEWS, &db, scope_token.as_deref())?;
  crate::offline::guard()?;
  let banned: std::collections::HashSet<String> = scope.store(|s| s.disliked_refs().map_err(err))?.into_iter().collect();
  let tracks: Vec<Track> = similar_cached(&core, &scope, &track_ref, limit.unwrap_or(20))
    .await?
    .into_iter()
    .filter(|t| t.available && !banned.contains(&t.ref_))
    .collect();
  scope.store(|store| store.upsert_tracks(&tracks).map_err(err))?;
  Ok(tracks)
}

/// Треки из локального кэша по ref (в том же порядке).
#[tauri::command]
pub fn cached_tracks(db: State<'_, Db>, refs: Vec<String>) -> Res<Vec<Track>> {
  db.0.lock().unwrap().tracks(&refs).map_err(err)
}

/// Недавно игравшие треки (свежие первыми, без повторов).
#[tauri::command]
pub fn recent_tracks(db: State<'_, Db>, limit: Option<usize>) -> Res<Vec<Track>> {
  let store = db.0.lock().unwrap();
  let refs = store.recent_play_refs(limit.unwrap_or(20)).map_err(err)?;
  store.tracks(&refs).map_err(err)
}

/// Подборка на главной под время суток («Добрый вечер»): что слушаешь в эти часы + лайки.
#[tauri::command]
pub fn daypart_mix(db: State<'_, Db>, tz_min: Option<i64>, limit: Option<usize>) -> Res<Vec<Track>> {
  let store = db.0.lock().unwrap();
  let refs = store.daypart_refs(tz_min.unwrap_or(0), limit.unwrap_or(24)).map_err(err)?;
  store.tracks(&refs).map_err(err)
}

/// Семь местных календарных дат из того же окна, которое выводит подписи на Главной.
#[tauri::command]
pub async fn home_releases(core: State<'_, Arc<Core>>, db: State<'_, Db>, days: [String; 7]) -> Res<Vec<crate::providers::Album>> {
  crate::offline::guard()?;
  let artists = db.0.lock().unwrap().release_artist_refs(16).map_err(err)?;
  let has_ym = core.has_yandex().await;
  let artists: Vec<String> = artists.into_iter().filter(|r| has_ym || is_kind(r, ServiceId::Sc, RefKind::Artist)).collect();
  let lists = futures_util::future::join_all(artists.iter().map(|r| core.home_artist_albums(r))).await;
  let mut albums = lists.into_iter().flatten().flatten().collect();
  select_home_releases(&mut albums, &days);
  if albums.len() < 4 && has_ym {
    if let Ok(more) = core.yandex_new_releases().await {
      albums.extend(more);
      select_home_releases(&mut albums, &days);
    }
  }
  Ok(albums)
}

fn select_home_releases(albums: &mut Vec<crate::providers::Album>, days: &[String]) {
  albums.retain(|a| a.released.as_ref().is_some_and(|d| days.contains(d)));
  albums.sort_by(|a, b| b.released.cmp(&a.released));
  let mut seen = std::collections::HashSet::new();
  albums.retain(|a| seen.insert(a.ref_.clone()));
  albums.truncate(20);
}

/// Новинка исполнителя для колокольчика «Новинки» (`lib/new-releases.svelte.ts`): альбом или сингл
/// (`kind: album`, открывается страница альбома) либо трек SoundCloud (`kind: track`, играет сразу).
#[derive(serde::Serialize)]
pub struct ReleaseItem {
  #[serde(rename = "ref")]
  ref_: String,
  kind: &'static str,
  title: String,
  artist: String,
  cover_url: Option<String>,
  /// `YYYY-MM-DD`.
  released: String,
  /// Трек целиком — у `kind: track`, чтобы его сыграть.
  track: Option<Track>,
}

/// Лента новинок любимых исполнителей (лайкнутые исполнители и исполнители любимых треков): альбомы и
/// синглы всех сервисов + свежие треки SoundCloud. Только с датой выхода, новые первыми; что из этого
/// уже видели и что свежее недели — решает клиент.
#[tauri::command]
pub async fn release_feed(
  core: State<'_, Arc<Core>>,
  db: State<'_, Db>,
  allow: Option<Vec<String>>,
  block: Option<Vec<String>>,
) -> Res<Vec<ReleaseItem>> {
  crate::offline::guard()?;
  // TASTE_AUTO §2.5: чьи новинки — считает фронт по оттенкам (`taste-shades.ts` `releaseArtistKeys`); нет списка — как раньше
  let allow: Option<std::collections::HashSet<String>> = allow.map(|v| v.into_iter().map(|k| k.trim().to_lowercase()).collect());
  let block: std::collections::HashSet<String> = block.unwrap_or_default().into_iter().map(|k| k.trim().to_lowercase()).collect();
  let artists = db.0.lock().unwrap().release_artist_refs_for(24, allow.as_ref(), &block).map_err(err)?;
  let has_ym = core.has_yandex().await;
  let artists: Vec<String> = artists.into_iter().filter(|r| has_ym || is_kind(r, ServiceId::Sc, RefKind::Artist)).collect();
  let core = core.inner().clone();
  let lists = futures_util::future::join_all(artists.iter().map(|r| {
    let core = core.clone();
    async move {
      let mut out: Vec<ReleaseItem> = Vec::new();
      for a in core.artist_albums(r).await.unwrap_or_default().into_iter().take(4) {
        if let Some(released) = a.released.clone() {
          out.push(ReleaseItem { ref_: a.ref_, kind: "album", title: a.title, artist: a.artist, cover_url: a.cover_url, released, track: None });
        }
      }
      if is_kind(r, ServiceId::Sc, RefKind::Artist) {
        for t in core.sc_recent_tracks(r, 6).await.unwrap_or_default() {
          if let Some(released) = t.released {
            let tr = t.track;
            out.push(ReleaseItem { ref_: tr.ref_.clone(), kind: "track", title: tr.title.clone(), artist: tr.artist.clone(), cover_url: tr.cover_url.clone(), released, track: Some(tr) });
          }
        }
      }
      out
    }
  }))
  .await;
  let mut seen = std::collections::HashSet::new();
  let mut items: Vec<ReleaseItem> = lists.into_iter().flatten().filter(|i| seen.insert(i.ref_.clone())).collect();
  items.sort_by(|a, b| b.released.cmp(&a.released));
  items.truncate(60);
  Ok(items)
}

/// Сырьё «Вкуса» (TASTE_AUTO): артисты за 90 дней — прослушивания, лайки, ранние пропуски, обложки — и пары соавторов.
#[tauri::command]
pub async fn taste_sources(db: State<'_, Db>) -> Res<crate::store::TasteSources> {
  // async — не на главном потоке: разбор 90 дней прослушиваний не должен подвешивать окно
  db.0.lock().unwrap().taste_sources().map_err(err)
}

/// Статистика из локальной истории (`GET /stats` в API.md §5). `tz_min` — смещение часового пояса.
#[tauri::command]
pub fn stats(db: State<'_, Db>, period: String, tz_min: Option<i64>) -> Res<crate::store::Stats> {
  db.0.lock().unwrap().stats(&period, tz_min.unwrap_or(0)).map_err(err)
}

#[tauri::command]
pub(crate) async fn listening_page(db: State<'_, Db>, scope_token: String, after: i64, through: Option<i64>)
  -> Res<crate::store::listening::ListeningPage> {
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, |store, _| {
    store.listening_page(after, through).map_err(err)
  })
}

#[tauri::command]
pub(crate) async fn edit_listening(db: State<'_, Db>, scope_token: String, edit: crate::store::listening::ListeningEdit) -> Res<()> {
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, |store, _| {
    store.edit_listening(&edit).map_err(err)
  })
}

#[tauri::command]
pub(crate) async fn save_returns(db: State<'_, Db>, scope_token: String, name: String, refs: Vec<String>) -> Res<String> {
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, |store, _| {
    store.save_returns(&name, &refs).map_err(err)
  })
}

/// Итоги месяца (`kind` = `month`, `month` 1–12) или года (`year`) — карточки итогов (этап 11).
#[tauri::command]
pub fn recap(db: State<'_, Db>, kind: String, year: i64, month: Option<u32>, tz_min: Option<i64>) -> Res<crate::store::Recap> {
  let span = crate::store::RecapSpan::parse(&kind, year, month).map_err(err)?;
  db.0.lock().unwrap().recap(span, tz_min.unwrap_or(0)).map_err(err)
}

/// Месяцы и годы с прослушиваниями — список итогов и приглашение на Главной.
#[tauri::command]
pub fn recap_periods(db: State<'_, Db>, tz_min: Option<i64>) -> Res<crate::store::RecapPeriods> {
  db.0.lock().unwrap().recap_periods(tz_min.unwrap_or(0)).map_err(err)
}

/// Порт локального сервера — для `/cover` (цвет темы из обложки).
#[tauri::command]
pub fn stream_port(port: State<'_, StreamPort>) -> u16 {
  port.0
}

// ——— настройки, хранилище, система ———

#[tauri::command]
pub fn all_settings(db: State<'_, Db>) -> Res<std::collections::HashMap<String, serde_json::Value>> {
  let store = db.0.lock().unwrap();
  let mut values = store.all_settings().map_err(err)?;
  // Только исходная медиатека может унаследовать отметки из старого WebView.
  values.insert("__primary_library".to_owned(), serde_json::json!(store.primary_library_active()));
  Ok(values)
}

#[tauri::command]
pub fn reset_settings(app: tauri::AppHandle, core: State<'_, Arc<Core>>, db: State<'_, Db>) -> Res<()> {
  {
    let store = db.0.lock().unwrap();
    store.reset_settings().map_err(err)?;
    core.invalidate_edition_preference();
    // офлайн-режим сброс не выключает: в роуминге «Сбросить всё» не должно молча пустить в сеть
    if crate::offline::is_on() {
      store.set_setting(crate::offline::KEY, &serde_json::json!(true)).map_err(err)?;
    }
  }
  // «Экономия ресурсов» — снова по умолчанию (включена)
  crate::background::set_enabled(true, app.get_webview_window("main").as_ref());
  core.sc_via_yandex.store(false, Ordering::Relaxed);
  core.fallback.enabled.store(true, Ordering::Relaxed);
  core.fallback.set_order(crate::services::fallback::default_order());
  // значок приложения (`appearance.app_icon`) — снова основной, а не тот, что стоял до сброса
  crate::app_icon::apply(&app, crate::app_icon::DEFAULT);
  Ok(())
}

#[derive(Serialize)]
pub struct StorageUsage {
  covers_free: u64,
  lyrics_clearable: i64,
  tracks_free: u64,
  blend_audio_bytes: u64,
  covers: u64,
  covers_bytes: u64,
  tracks: u64,
  tracks_bytes: u64,
  /// Скачанное руками («Скачать»).
  downloaded: u64,
  downloaded_bytes: u64,
  /// Короткая память последних треков (`recent_cache.rs`): «Временно: N МБ».
  recent_bytes: u64,
  lyrics: i64,
  lyrics_bytes: i64,
  track_prefs: i64,
  /// Анализ для сведения (`blend_analysis`).
  blend: i64,
  blend_bytes: i64,
  db_bytes: u64,
}

/// Экран «Хранилище»: сколько занято обложками, текстами, базой.
#[tauri::command]
pub async fn storage_usage(app: tauri::AppHandle, db: State<'_, Db>, protected_refs: Option<Vec<String>>) -> Res<StorageUsage> {
  use tauri::Manager;
  let crate::track_cache::storage_map::Usage {
    covers, covers_bytes, covers_free, tracks, tracks_bytes, tracks_free,
    downloaded, downloaded_bytes, recent_bytes, blend_audio_bytes,
  } = tauri::async_runtime::spawn_blocking(move || {
    crate::track_cache::storage_map::usage(protected_refs.as_deref().unwrap_or_default())
  }).await.map_err(err)?;
  let store = db.0.lock().unwrap();
  let (lyrics, lyrics_bytes) = store.lyrics_usage().map_err(err)?;
  let lyrics_clearable = store.lyrics_clearable().map_err(err)?;
  let (blend, blend_bytes) = store.blend_usage().map_err(err)?;
  let db_bytes = app
    .path()
    .app_data_dir()
    .ok()
    .and_then(|d| std::fs::metadata(d.join("sonar.db")).ok())
    .map(|m| m.len())
    .unwrap_or(0);
  Ok(StorageUsage { covers, covers_bytes, tracks, tracks_bytes, downloaded, downloaded_bytes, recent_bytes, blend_audio_bytes, covers_free, tracks_free, lyrics_clearable, lyrics, lyrics_bytes, track_prefs: store.track_prefs_count().map_err(err)?, blend, blend_bytes, db_bytes })
}

/// Очистить: `covers` | `tracks` | `lyrics` | `track_prefs` | `blend` | `all` (обложки, треки и тексты).
#[tauri::command]
pub async fn clear_storage(db: State<'_, Db>, kind: String, protected_refs: Option<Vec<String>>) -> Res<u64> {
  let tracks = matches!(kind.as_str(), "all" | "tracks");
  let covers = matches!(kind.as_str(), "all" | "covers");
  let freed = if tracks || covers {
    tauri::async_runtime::spawn_blocking(move || {
      crate::track_cache::storage_map::clear(protected_refs.as_deref().unwrap_or_default(), tracks, covers)
    }).await.map_err(err)?
  } else { 0 };
  // Удаление строк не уменьшает физический размер SQLite до переупаковки.
  let store = db.0.lock().unwrap();
  match kind.as_str() {
    "covers" | "tracks" => (),
    "lyrics" | "all" => store.clear_lyrics_cache().map_err(err)?,
    "track_prefs" => store.reset_track_prefs().map_err(err)?,
    "blend" => store.blend_clear().map_err(err)?,
    _ => return Err(format!("неизвестно, что чистить: {kind}")),
  }
  Ok(freed)
}

/// История поиска: записать запрос или открытый из поиска результат.
#[tauri::command]
pub fn add_search_history(db: State<'_, Db>, entry: crate::store::SearchEntry, scope_token: Option<String>) -> Res<()> {
  let token = search_scope(scope_token.as_deref())?;
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, owner| store.add_search(owner, &entry).map_err(err))
}

#[tauri::command]
pub fn search_history(db: State<'_, Db>, limit: Option<usize>, scope_token: Option<String>) -> Res<Vec<crate::store::SearchEntry>> {
  let token = search_scope(scope_token.as_deref())?;
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, owner| store.search_history(owner, limit.unwrap_or(20)).map_err(err))
}

#[tauri::command]
pub fn search_history_count(db: State<'_, Db>, scope_token: Option<String>) -> Res<i64> {
  let token = search_scope(scope_token.as_deref())?;
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, owner| store.search_history_count(owner).map_err(err))
}

#[tauri::command]
pub fn clear_search_history(db: State<'_, Db>, scope_token: Option<String>) -> Res<()> {
  let token = search_scope(scope_token.as_deref())?;
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &token, |store, owner| store.clear_search_history(owner).map_err(err))
}

/// Кэш треков (Хранилище): включить / выключить и лимит, МБ.
#[tauri::command]
pub fn set_track_cache(on: bool, limit_mb: u64, admission_mb: Option<u64>) {
  crate::track_cache::configure(on, limit_mb, admission_mb);
}

/// Открыть ссылку в браузере (только https; «О приложении»: канал, сайт).
#[tauri::command]
pub fn open_url(url: String) -> Res<()> {
  crate::offline::guard()?;
  crate::login::open_in_browser(&url).map_err(err)
}

/// Ярлык Sonar в меню «Пуск» — `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Sonar.lnk`.
/// Установщик обычно уже создаёт его; готовый ярлык не трогаем (он может вести на установленную копию,
/// а не на exe, из которого запущен этот Sonar). Вернёт путь и `true`, если ярлык создан сейчас.
#[cfg(windows)]
fn ensure_start_shortcut() -> Res<(std::path::PathBuf, bool)> {
  use std::os::windows::process::CommandExt;
  const CREATE_NO_WINDOW: u32 = 0x0800_0000;
  let appdata = std::env::var("APPDATA").map_err(err)?;
  let lnk = std::path::PathBuf::from(appdata).join(r"Microsoft\Windows\Start Menu\Programs\Sonar.lnk");
  if lnk.exists() {
    return Ok((lnk, false));
  }
  let exe = std::env::current_exe().map_err(err)?;
  let dir = exe.parent().map(|p| p.to_path_buf()).unwrap_or_default();
  // одинарные кавычки PowerShell экранируются удвоением (в имени пользователя может быть «'»)
  let q = |p: &std::path::Path| p.to_string_lossy().replace('\'', "''");
  let script = format!(
    "$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{}');$s.TargetPath='{}';$s.WorkingDirectory='{}';$s.IconLocation='{},0';$s.Description='Sonar';$s.Save()",
    q(&lnk),
    q(&exe),
    q(&dir),
    q(&exe)
  );
  let out = std::process::Command::new("powershell")
    .args(["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", &script])
    .creation_flags(CREATE_NO_WINDOW)
    .output()
    .map_err(err)?;
  if !out.status.success() || !lnk.exists() {
    return Err(format!("не удалось создать ярлык: {}", String::from_utf8_lossy(&out.stderr).trim()));
  }
  Ok((lnk, true))
}

/// «Добавить в меню Пуск»: ярлык Sonar в «Все приложения». Вернёт `true`, если создан сейчас, и `false`,
/// если уже был.
#[tauri::command]
pub fn add_to_start_menu() -> Res<bool> {
  #[cfg(windows)]
  {
    ensure_start_shortcut().map(|(_, created)| created)
  }
  #[cfg(target_os = "macos")]
  { crate::macos::system::add_shortcut().map_err(err) }
  #[cfg(not(any(windows, target_os = "macos")))]
  {
    Err("только для Windows".into())
  }
}

/// «Закрепить на панели задач»: Windows не даёт программе закрепить себя тихо (нужна идентичность
/// MSIX-пакета), поэтому — ярлык в Проводнике, дальше «ПКМ → Закрепить на панели задач».
#[tauri::command]
pub fn reveal_start_shortcut() -> Res<()> {
  #[cfg(windows)]
  {
    let (lnk, _) = ensure_start_shortcut()?;
    std::process::Command::new("explorer").arg(format!("/select,{}", lnk.display())).spawn().map_err(err)?;
    Ok(())
  }
  #[cfg(target_os = "macos")]
  { crate::macos::system::open(crate::macos::system::app_bundle().map_err(err)?.as_os_str(), true).map_err(err) }
  #[cfg(not(any(windows, target_os = "macos")))]
  {
    Err("только для Windows".into())
  }
}

/// Масштаб: `kind` — `window` (в окне) или `fullscreen` (развёрнуто), `percent` — 75–125.
#[tauri::command]
pub fn set_zoom(window: tauri::WebviewWindow, kind: String, percent: f64) {
  crate::zoom::set(&window, &kind, percent);
}

/// Фоновое обслуживание после первого интерактивного кадра. Очистка относится
/// к подтверждённой библиотеке и не нужна, если музыку слушают без сети.
#[tauri::command]
pub async fn prune_old_lyrics(window: tauri::WebviewWindow, scope_token: String) -> Res<()> {
  if window.label() != "main" || crate::offline::is_on() { return Ok(()) }
  let app = window.app_handle().clone();
  tauri::async_runtime::spawn_blocking(move || {
    let db = app.state::<Db>();
    search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, &scope_token, |store, _| {
      if !crate::offline::is_on() {
        let n = store.prune_lyrics(crate::store::now_ms()).map_err(err)?;
        if n > 0 { log::info!("[lyrics] удалено старых текстов: {n}"); }
      }
      Ok(())
    })
  }).await.map_err(err)?
}

/// Заставка нарисовала первый кадр — можно показать главное окно (tray.rs `show_first`).
#[tauri::command]
pub fn first_paint(app: tauri::AppHandle) {
  crate::tray::show_first(&app);
  // с этого кадра спрятанную страницу можно не рисовать (background.rs); автозапуск в трей — сразу и прячем
  crate::background::painted(app.get_webview_window("main").as_ref());
}

/// Автозапуск с Windows (`system.autostart`): `HKCU…\Run\Sonar` = `"<exe>" --autostart` (autostart.rs).
#[tauri::command]
pub fn set_autostart(on: bool) -> Res<()> {
  crate::autostart::set(on).map_err(err)
}

#[tauri::command]
pub fn autostart_enabled() -> Res<bool> {
  crate::autostart::enabled().map_err(err)
}

/// `system.tray`: крестик прячет в трей (true) или закрывает Sonar (false).
#[tauri::command]
pub fn set_tray_mode(on: bool) {
  crate::tray::HIDE_ON_CLOSE.store(on, Ordering::Relaxed);
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn signal_uses_only_known_audio_types() {
    assert_eq!(audio_container("audio/mp4; codecs=mp4a.40.2"), Some("MP4"));
    assert_eq!(audio_container(" Audio/X-FLAC "), Some("FLAC"));
    assert_eq!(audio_container("audio/ogg"), Some("Ogg"));
    assert_eq!(audio_container("application/octet-stream"), None);
    let signal = StreamSignal { cached: true, service: None, container: None };
    let payload = serde_json::to_value(signal).unwrap();
    assert!(payload["cached"].as_bool().unwrap());
    assert!(payload.get("url").is_none());
  }

  #[test]
  fn home_releases_filters_before_dedup_and_limit() {
    let album = |id: u32, date: &str| yandex::album_from_json(&serde_json::json!({
      "id": id, "title": "GTA 666 GOLDEN EDITION", "releaseDate": date
    })).unwrap();
    let mut list: Vec<_> = (1..=60).map(|id| album(id, "2033-11-27")).collect();
    list.extend([album(1, "2026-12-20"), album(1, "2026-12-19"), album(2, "2026-12-21"), album(3, "2025-03-30")]);
    let days: Vec<_> = (15..=21).map(|d| format!("2026-12-{d}")).collect();
    select_home_releases(&mut list, &days);
    assert_eq!(list, [album(2, "2026-12-21"), album(1, "2026-12-20")]);
  }

  use crate::providers::registry::info;

  #[test]
  fn fresh_provider_empty_success_is_distinct_from_failed_request() {
    let mut failed = false;
    assert!(fresh_provider_rows::<u8, ()>(Ok(Vec::new()), &mut failed).is_empty());
    assert!(!failed);
    assert!(fresh_provider_rows::<u8, ()>(Err(()), &mut failed).is_empty());
    assert_eq!(fresh_provider_rows::<u8, ()>(Ok(vec![1]), &mut failed), [1]);
    assert!(failed, "a later successful route must not hide an earlier outage");
  }

  #[test]
  fn starter_artists_are_all_known_and_two_seed_the_pool() {
    // то же правило, что iOS `MyWave` и Android `MyWave.kt`: знакомы все выбранные, стартовая порция — от первых двух
    let artist = |r: &str, name: &str| crate::providers::ArtistRef { ref_: r.into(), name: name.into(), avatar_url: None };
    let picked = vec![artist("sca:1", "Banned "), artist("sca:2", "Two"), artist("sc:9", "A track, not an artist"), artist("sca:3", "Three"),
      artist("sca:4", "Four")];
    let never: std::collections::HashSet<String> = ["banned".to_string()].into();
    let (known, pool) = starter_split(&picked, &never);
    assert_eq!(known, ["sca:1", "sca:2", "sc:9", "sca:3", "sca:4"]);
    assert_eq!(pool.iter().map(|a| a.ref_.as_str()).collect::<Vec<_>>(), ["sca:2", "sca:3"]);
    assert!(starter_split(&[], &never).0.is_empty());
  }

  fn fields(pairs: &[(&str, &str)]) -> HashMap<String, String> {
    pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
  }

  #[test]
  fn clip_release_blocks_direct_native_search() {
    assert_eq!(guard_clip_release().unwrap_err(), "clip_search_disabled");
  }

  #[test]
  fn clip_search_sends_only_bounded_title_artists_duration() {
    let long = "я".repeat(250);
    let body = clip_search_body(&format!("  {long} "), &[" A ".into(), "".into(), "B".repeat(150)], Some(164_000));
    assert_eq!(body["title"].as_str().unwrap().chars().count(), 200);
    assert_eq!(body["artists"], serde_json::json!(["A", "B".repeat(100)]));
    assert_eq!(body["duration_ms"], 164_000);
    assert_eq!(body.as_object().unwrap().len(), 3);
    let many: Vec<String> = (0..12).map(|i| format!("a{i}")).collect();
    assert_eq!(clip_search_body("x", &many, Some(0))["artists"].as_array().unwrap().len(), 8);
    assert!(clip_search_body("x", &[], Some(0))["duration_ms"].is_null());
  }

  #[test]
  fn clip_search_guest_only_for_missing_sign_in_or_unavailable_service() {
    use crate::account::{ApiError, CallError};
    let api = |status, code: &str| CallError::Api(ApiError {
      status, code: code.into(), message: "signed_out".into(), until: None, reason: None,
    });
    assert!(use_guest_clips(&CallError::SignedOut));
    assert!(use_guest_clips(&CallError::Transport));
    for (status, code) in [
      (401, "unauthorized"), (503, "clip_search_unconfigured"), (503, "clip_search_quota"),
      (502, "clip_search_unavailable"), (500, "error"), (504, "error"),
    ] {
      assert!(use_guest_clips(&api(status, code)), "{status} {code}");
    }
    for (status, code) in [
      (403, "account_banned"), (403, "forbidden"), (401, "error"), (401, "bad_credentials"),
      (429, "clip_search_limit"), (429, "too_many"), (429, "clip_search_quota"), (400, "bad_request"),
      (403, "clip_search_disabled"), (503, "clip_search_disabled"),
      (503, "clip_search_limit"), (503, "account_banned"),
    ] {
      assert!(!use_guest_clips(&api(status, code)), "{status} {code}");
    }
    for message in ["offline", "signed_out", "clip_search_quota", crate::account::UNREADABLE] {
      assert!(!use_guest_clips(&CallError::Other(message.into())));
    }
    assert_eq!(clip_search_error(api(429, "too_many")), "clip_search_limit");
    assert_eq!(clip_search_error(CallError::SignedOut), "signed_out");
  }

  #[test]
  fn clip_search_errors_keep_their_code() {
    let api = |status: u16, code: &str| {
      crate::account::CallError::Api(crate::account::ApiError {
        status,
        code: code.into(),
        message: "Текст".into(),
        until: None,
        reason: None,
      })
    };
    assert_eq!(clip_search_error(api(503, "clip_search_unconfigured")), "clip_search_unconfigured");
    assert_eq!(clip_search_error(api(503, "clip_search_quota")), "clip_search_quota");
    assert_eq!(clip_search_error(api(400, "bad_request")), "Текст");
    assert_eq!(clip_search_error(api(401, "unauthorized")), "signed_out");
    assert_eq!(clip_search_error(crate::account::CallError::Other("offline".into())), "offline");
  }

  #[test]
  fn local_files_are_not_wave_seeds() {
    let local = |c: char| format!("local:{}", c.to_string().repeat(40));
    // всё лайкнутое — локальное: сидов нет, волна стартует запасным путём (лайки сервиса)
    assert!(seedable(vec![local('a'), local('b')]).is_empty());
    assert_eq!(seedable(vec![local('a'), "sc:1".into(), "ym:2".into(), local('b')]), ["sc:1", "ym:2"]);
  }

  #[test]
  fn wave_platform_needs_connected_service() {
    assert_eq!(platform_service(Some("vk"), true), ServiceId::Sc, "VK убран");
    assert_eq!(platform_service(Some("yandex"), true), ServiceId::Ym);
    assert_eq!(platform_service(Some("yandex"), false), ServiceId::Sc);
    assert_eq!(platform_service(Some("soundcloud"), true), ServiceId::Sc);
    assert_eq!(platform_service(None, true), ServiceId::Sc);
  }

  #[test]
  fn sc_creds_normalises() {
    let c = sc_creds("  abc  ", Some(" OAuth tok "));
    assert_eq!(c.client_id, "abc");
    assert_eq!(c.oauth_token.as_deref(), Some("tok"));
    assert_eq!(sc_creds("abc", Some("  ")).oauth_token, None);
    assert_eq!(sc_creds("abc", None).oauth_token, None);
    assert_eq!(ym_creds("  y0_tok \n").token, "y0_tok");
  }

  #[test]
  fn key_creds_fields_per_service() {
    let sc = key_creds(info(ServiceId::Sc), &fields(&[("client_id", " id "), ("oauth_token", "OAuth t"), ("token", "x")])).unwrap();
    let KeyCreds::Sc(c) = sc else { panic!("ожидался SoundCloud") };
    assert_eq!((c.client_id.as_str(), c.oauth_token.as_deref()), ("id", Some("t")));
    // нет обязательного поля — пустая строка, её отклонит Core прежним текстом
    let KeyCreds::Sc(c) = key_creds(info(ServiceId::Sc), &fields(&[])).unwrap() else { panic!("ожидался SoundCloud") };
    assert_eq!((c.client_id.as_str(), c.oauth_token), ("", None));
    let KeyCreds::Ym(c) = key_creds(info(ServiceId::Ym), &fields(&[("token", " t ")])).unwrap() else { panic!("ожидался Яндекс") };
    assert_eq!(c.token, "t");
    let KeyCreds::Ym(c) = key_creds(info(ServiceId::Ym), &fields(&[("client_id", "x")])).unwrap() else { panic!("ожидался Яндекс") };
    assert_eq!(c.token, "");
    assert_eq!(key_creds(info(ServiceId::Vk), &fields(&[("token", "vk1.a.t")])).unwrap_err(), "VK Музыка: пока не поддерживается");
    let KeyCreds::Sp(v) = key_creds(info(ServiceId::Sp), &fields(&[("sp_dc", "sp_dc=AQ")])).unwrap() else { panic!("ожидался Spotify") };
    assert_eq!(v, "sp_dc=AQ");
  }

  #[test]
  fn key_creds_unimplemented_service() {
    let e = key_creds(info(ServiceId::Local), &fields(&[("token", "SECRET123")])).unwrap_err();
    assert_eq!(e, "Локальные файлы: пока не поддерживается");
  }

  #[test]
  fn key_creds_youtube_takes_cookie_field() {
    let KeyCreds::Yt(c) = key_creds(info(ServiceId::Yt), &fields(&[("cookie", "SAPISID=a"), ("token", "x")])).unwrap() else {
      panic!("ожидался YouTube")
    };
    assert_eq!(c, "SAPISID=a");
    let KeyCreds::Yt(c) = key_creds(info(ServiceId::Yt), &fields(&[])).unwrap() else { panic!("ожидался YouTube") };
    assert_eq!(c, "");
  }

  /// Ключ в текст ошибки не попадает: ни из формы, ни из проверки Core.
  #[tokio::test]
  async fn connect_key_error_hides_secret() {
    let secret = "SECRET123";
    let core = Core::new_empty_for_tests();
    let KeyCreds::Sc(creds) = key_creds(info(ServiceId::Sc), &fields(&[("client_id", secret)])).unwrap() else {
      panic!("ожидался SoundCloud")
    };
    let e = core.connect_soundcloud(creds).await.map_err(err).unwrap_err();
    assert!(!e.contains(secret), "{e}");
    assert_eq!(e, "client_id SoundCloud — строка из 32 символов");
    let KeyCreds::Ym(creds) = key_creds(info(ServiceId::Ym), &fields(&[("token", "   ")])).unwrap() else { panic!("ожидался Яндекс") };
    assert_eq!(core.connect_yandex(creds).await.map_err(err).unwrap_err(), "Вставь токен Яндекс Музыки");
    let e = core.connect_youtube("SID=SECRET123; HSID=x").await.map_err(err).unwrap_err();
    assert!(!e.contains(secret), "{e}");
    assert_eq!(e, "В cookie нет SAPISID — войди на music.youtube.com и скопируй cookie заново");
    let KeyCreds::Sp(raw) = key_creds(info(ServiceId::Sp), &fields(&[("sp_dc", secret)])).unwrap() else { panic!("ожидался Spotify") };
    let e = core.connect_spotify(&raw).await.map_err(err).unwrap_err();
    assert!(!e.contains(secret), "{e}");
  }
}
