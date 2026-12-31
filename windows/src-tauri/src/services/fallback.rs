//! Резервный сервис (docs/NEXT_PROMPT.md, этап 4): свой поток трека не играет — тот же трек ищется
//! в других сервисах по порядку `audio.fallback_order` и играет оттуда. Сверка строгая
//! (`providers/matching.rs`): не нашлось точно того же — лучше не играть ничего, чем чужой ремикс.
//! «SoundCloud через Яндекс» (`audio.sc_via_yandex`) — тот же механизм, только Яндекс пробуется
//! первым, даже когда SoundCloud играет.
//! Правила менять во всех местах: Windows, iPhone (`Fallback.swift`), Android (`Fallback.kt`).
//!
//! «Играть из» (выбор пользователя на трек, `track_prefs.source`): закреплён другой сервис — двойник оттуда
//! пробуется первым (причина `Pinned`); закреплён свой — «SoundCloud через Яндекс» трек не трогает. Не
//! играет выбранное — дальше как в «Авто»: свой сервис, потом резерв.
//!
//! Найденные пары живут в памяти ядра; изменения копятся в `Fallback::take_writes`, на диск
//! (`track_alias`) их пишет команда `stream_url` — и когда замена нашлась, и когда нет.

use super::{yandex_preview_unavailable, Core, Provider};
use crate::providers::matching::Wanted;
use crate::providers::registry::{by_key, info, parse_ref, RefKind, ServiceId, REGISTRY};
use crate::providers::unplayable::{is_network, may_fall_back, preview_of, reason_of, Reason};
use crate::providers::{soundcloud, Source, Track};
use crate::store::{now_ms, TrackAlias};
use anyhow::{anyhow, Result};
use serde::Serialize;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

/// Сколько результатов поиска сверять на каждый запрос.
const SEARCH_LIMIT: u32 = 8;

/// «Играть из»: дольше одного сервиса меню не ждёт.
const SOURCES_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(5);

/// Трек играет не со своего сервиса: откуда, что и почему (поле `via` ответа `stream_url`).
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Via {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub service: ServiceId,
  pub from: ServiceId,
  pub reason: Reason,
}

/// Что играть. `found` — трек замены из поиска (в кэш `tracks`).
#[derive(Debug)]
pub struct Played {
  /// Признак самого потока. Via.reason относится к источнику, который заменили.
  pub preview: bool,
  pub source: Source,
  pub via: Option<Via>,
  pub found: Option<Track>,
}

/// Изменение `track_alias` для записи на диск.
#[derive(Debug, Clone, PartialEq)]
pub enum AliasWrite {
  /// Искали: нашли (`alias_ref`) или нет (None).
  Put(TrackAlias),
  /// Найденное перестало играть — забыть, в следующий раз искать заново.
  Drop { source_ref: String, service: String },
}

/// Positive persisted links are retained for existing offline files; live Yandex
/// availability and misses belong only to the current provider generation.
pub(crate) fn ym_pair(track_ref: &str, service: ServiceId) -> bool {
  track_ref.starts_with("ym:") || service == ServiceId::Ym
}

/// Настройки и память резервного сервиса.
pub struct Fallback {
  /// `audio.fallback` (по умолчанию включено).
  pub enabled: AtomicBool,
  order: Mutex<Vec<ServiceId>>,
  /// (исходный ref, сервис) → найденный ref; None — искали, не нашлось.
  aliases: Mutex<HashMap<(String, ServiceId), Option<String>>>,
  /// Что сейчас играет вместо исходного трека — `/file` и `/hls` берут поток замены.
  routed: Mutex<HashMap<String, Via>>,
  /// Изменения пар, ещё не записанные в `track_alias`.
  writes: Mutex<Vec<AliasWrite>>,
  /// Треки, чей свой поток уже раз сломался в плеере: второй сбой — повод для резерва (FIXES Э5в §3).
  broke_once: Mutex<std::collections::HashSet<String>>,
}

impl Default for Fallback {
  fn default() -> Self {
    Self {
      enabled: AtomicBool::new(true),
      order: Mutex::new(default_order()),
      aliases: Mutex::new(HashMap::new()),
      routed: Mutex::new(HashMap::new()),
      writes: Mutex::new(Vec::new()),
      broke_once: Mutex::new(std::collections::HashSet::new()),
    }
  }
}

impl Fallback {
  pub fn set_order(&self, order: Vec<ServiceId>) {
    *self.order.lock().unwrap() = order;
  }

  pub fn order(&self) -> Vec<ServiceId> {
    self.order.lock().unwrap().clone()
  }

  /// Пары из `track_alias` (команда `stream_url` подкладывает их перед поиском).
  pub fn remember(&self, rows: &[TrackAlias]) {
    let mut map = self.aliases.lock().unwrap();
    for r in rows {
      if let Some(s) = by_key(&r.service) && !ym_pair(&r.source_ref, s.id) {
        map.insert((r.source_ref.clone(), s.id), r.alias_ref.clone());
      }
    }
  }

  pub(super) fn known(&self, track_ref: &str, service: ServiceId) -> Option<Option<String>> {
    self.aliases.lock().unwrap().get(&(track_ref.to_owned(), service)).cloned()
  }

  pub(super) fn put(&self, track_ref: &str, service: ServiceId, alias: Option<String>) {
    self.aliases.lock().unwrap().insert((track_ref.to_owned(), service), alias.clone());
    if !ym_pair(track_ref, service) || alias.is_some() {
      let row = TrackAlias { source_ref: track_ref.to_owned(), service: service.as_str().to_owned(), alias_ref: alias, found_at: now_ms() };
      self.writes.lock().unwrap().push(AliasWrite::Put(row));
    }
  }

  /// Найденная пара не играет — забыть (в памяти и на диске), чтобы в следующий раз искать заново.
  fn forget(&self, track_ref: &str, service: ServiceId) {
    if self.aliases.lock().unwrap().remove(&(track_ref.to_owned(), service)).is_some() && !ym_pair(track_ref, service) {
      let row = AliasWrite::Drop { source_ref: track_ref.to_owned(), service: service.as_str().to_owned() };
      self.writes.lock().unwrap().push(row);
    }
  }

  /// Called with the Yandex credential write lock. Do not remove user's offline files
  /// or existing DB links; only current online state and not-yet-persisted writes.
  pub(super) fn invalidate_ym(&self) {
    self.aliases.lock().unwrap().retain(|(source, service), _| !ym_pair(source, *service));
    self.routed.lock().unwrap().retain(|source, via| !ym_pair(source, via.service));
    self.broke_once.lock().unwrap().retain(|source| !source.starts_with("ym:"));
    self.writes.lock().unwrap().retain(|write| {
      let (source, service) = match write {
        AliasWrite::Put(row) => (&row.source_ref, &row.service),
        AliasWrite::Drop { source_ref, service } => (source_ref, service),
      };
      !source.starts_with("ym:") && by_key(service).is_none_or(|s| s.id != ServiceId::Ym)
    });
  }

  /// Изменения пар для `track_alias` (по порядку); забирает их.
  pub fn take_writes(&self) -> Vec<AliasWrite> {
    std::mem::take(&mut *self.writes.lock().unwrap())
  }

  /// Замена ещё разрешена настройками: «SoundCloud через Яндекс» — своим ключом, «Играть из» — выбором
  /// (`pin`), остальное — `audio.fallback`. Закреплён другой сервис — прежняя замена не годится, если только
  /// закреплён свой и он не играет (тогда резерв — по беде, а не по выбору).
  fn allows(&self, via: &Via, sc_via_yandex: bool, pin: Option<ServiceId>) -> bool {
    if let Some(p) = pin {
      let own_failed = p == via.from && !matches!(via.reason, Reason::Preferred | Reason::Pinned);
      if p != via.service && !own_failed {
        return false;
      }
    }
    match via.reason {
      Reason::Pinned => pin == Some(via.service),
      Reason::Preferred => sc_via_yandex,
      _ => self.enabled.load(Ordering::Relaxed),
    }
  }

  /// Трек сейчас играет заменой после сбоя своего потока: такую замену не кладём в кэш треков под его ref —
  /// иначе «Вернуть» и следующий запуск сыграют из кэша ту же замену (FIXES Э5в §3 п. 3).
  pub fn routed_after_failure(&self, track_ref: &str) -> bool {
    self.routed.lock().unwrap().get(track_ref).is_some_and(|v| v.reason == Reason::Failed)
  }

  /// ref замены, если трек сейчас играет с другого сервиса.
  pub fn routed_ref(&self, track_ref: &str) -> Option<String> {
    self.routed.lock().unwrap().get(track_ref).map(|v| v.ref_.clone())
  }
}

/// Может быть резервом: работает в Sonar, ищет и отдаёт поток (по реестру; Spotify без потока — нет).
pub fn can_back_up(id: ServiceId) -> bool {
  let i = info(id);
  i.implemented && i.caps.search && i.caps.stream
}

/// «Играть из»: ключ сервиса (`sc`, `ym`, `yt` или ключ реестра) → сервис, который можно закрепить за
/// треком (как резерв: ищет и отдаёт поток). Неизвестное — «Авто» (None).
pub fn pin_of(key: &str) -> Option<ServiceId> {
  by_key(key).map(|i| i.id).filter(|id| can_back_up(*id))
}

/// Порядок по умолчанию — порядок реестра.
pub fn default_order() -> Vec<ServiceId> {
  REGISTRY.iter().map(|i| i.id).filter(|id| can_back_up(*id)).collect()
}

/// `audio.fallback_order` (массив id или ключей; телефон прежней версии присылал строку через запятую) →
/// порядок: неизвестные и повторы — прочь, забытые сервисы — в конец в порядке реестра (новый сервис сам
/// встаёт в очередь).
pub fn parse_order(v: Option<&serde_json::Value>) -> Vec<ServiceId> {
  let mut out: Vec<ServiceId> = Vec::new();
  let saved: Vec<&str> = match v {
    Some(serde_json::Value::Array(items)) => items.iter().filter_map(|x| x.as_str()).collect(),
    Some(serde_json::Value::String(line)) => line.split(',').map(str::trim).collect(),
    _ => Vec::new(),
  };
  for s in saved {
    if let Some(i) = by_key(s).filter(|i| can_back_up(i.id) && !out.contains(&i.id)) {
      out.push(i.id);
    }
  }
  for id in default_order() {
    if !out.contains(&id) {
      out.push(id);
    }
  }
  out
}

/// Прежняя замена ещё играет при новом запросе потока: после сбоя своего потока — только пока это тот же запуск
/// (`broken` — повтор плеера), новый запуск трека сначала пробует свой поток (FIXES Э5в §3 п. 3). Те же правила —
/// iPhone `FallbackGate.keepsRoute`.
pub fn keeps_route(reason: Reason, broken: bool) -> bool {
  broken || reason != Reason::Failed
}

/// Где искать замену: по порядку, без исходного сервиса и уже не сработавших.
pub fn candidates(order: &[ServiceId], from: ServiceId, skip: &[ServiceId]) -> Vec<ServiceId> {
  order.iter().copied().filter(|s| *s != from && !skip.contains(s)).collect()
}

impl Played {
  fn own(source: Source) -> Self {
    Self { source, via: None, found: None, preview: false }
  }
}

impl Core {
  /// Поток трека с резервом: свой сервис, а не играет (нет трека, превью, нужна подписка, не открылся
  /// после повтора) — тот же трек в другом сервисе. `meta` — трек из интерфейса или кэша (по нему ищем);
  /// `broken` — то, что играло, открылось, но не играет (ошибка `<audio>`): своё — сразу к замене,
  /// замена — свой сервис ещё раз, потом другие. `pin` — «Играть из» этого трека (None — «Авто»).
  pub async fn resolve_playable(
    &self,
    track_ref: &str,
    meta: Option<&Track>,
    broken: bool,
    pin: Option<ServiceId>,
  ) -> Result<Played> {
    let from = parse_ref(track_ref).filter(|(_, k)| *k == RefKind::Track).map(|(s, _)| s.id);
    let Some(from) = from.filter(|id| *id != ServiceId::Local) else {
      return Ok(Played::own(self.resolve(track_ref, false).await?));
    };
    let ym_epoch = self.ym_generation();
    let own_scope = (from == ServiceId::Ym).then_some(ym_epoch);
    let mut skip = Vec::new();
    let mut own_broken = broken;
    let routed = {
      let _ym = self.ym_write_fence(own_scope).await?;
      if !broken {
        // трек начали заново — счёт сбоев своего потока с нуля
        self.fallback.broke_once.lock().unwrap().remove(track_ref);
      }
      let mut routes = self.fallback.routed.lock().unwrap();
      if routes.get(track_ref).is_some_and(|v| ym_pair(track_ref,v.service)) { self.check_ym_generation(Some(ym_epoch))?; }
      routes.remove(track_ref)
    };
    // настройку выключили — замена больше не играет, трек снова со своего сервиса;
    // замена после сбоя живёт до конца трека: при новом запуске сначала свой поток
    let routed = routed.filter(|v| keeps_route(v.reason, broken));
    if let Some(via) = routed.filter(|v| self.fallback.allows(v, self.sc_via_yandex.load(Ordering::Relaxed), pin)) {
      let scope = ym_pair(track_ref, via.service).then_some(ym_epoch);
      if broken {
        let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await?) } else { None };
        // сломалась замена, а не свой поток
        own_broken = false;
        self.forget_stream(&via.ref_);
      } else if let Ok(src) = self.resolve_own_retrying_at(&via.ref_, scope).await {
        let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await?) } else { None };
        self.fallback.routed.lock().unwrap().insert(track_ref.to_owned(), via.clone());
        return Ok(Played { preview: false, source: src, via: Some(via), found: None });
      }
      let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await?) } else { None };
      self.fallback.forget(track_ref, via.service);
      skip.push(via.service);
    }
    if own_broken {
      let _ym = if own_scope.is_some() { Some(self.ym_write_fence(own_scope).await?) } else { None };
      self.forget_stream(track_ref);
    }
    let mut wanted: Option<Option<Wanted>> = None;
    // «Играть из» другого сервиса: двойник оттуда первым; не нашёлся или не играет — как в «Авто»
    if let Some(p) = pin.filter(|p| *p != from && !skip.contains(p)) {
      self.check_ym_generation(ym_pair(track_ref,p).then_some(ym_epoch))?;
      if self.can_search(p).await {
        let w = wanted.get_or_insert(self.wanted(track_ref, meta).await);
        if let Some(w) = w.as_ref() {
          if let Some(played) = self.try_alias(track_ref, w, p, from, Reason::Pinned, ym_epoch).await? {
            return Ok(played);
          }
        }
      }
      skip.push(p);
    }
    // «SoundCloud через Яндекс»: Яндекс первым, даже когда SoundCloud играет (только в «Авто»)
    let preferred = pin.is_none()
      && from == ServiceId::Sc && self.sc_via_yandex.load(Ordering::Relaxed) && !skip.contains(&ServiceId::Ym);
    if !own_broken && preferred { self.check_ym_generation(Some(ym_epoch))?; }
    if !own_broken && preferred && self.can_search(ServiceId::Ym).await {
      let w = wanted.get_or_insert(self.wanted(track_ref, meta).await);
      if let Some(w) = w.as_ref() {
        if let Some(p) = self.try_alias(track_ref, w, ServiceId::Ym, from, Reason::Preferred, ym_epoch).await? {
          return Ok(p);
        }
      }
      skip.push(ServiceId::Ym);
    }
    // сколько раз подряд не открылся свой поток: резерв по сбою — только со второго раза (FIXES Э5в §3)
    let mut attempts = 1;
    let already_broken = if own_broken {
      let _ym = if own_scope.is_some() { Some(self.ym_write_fence(own_scope).await?) } else { None };
      !self.fallback.broke_once.lock().unwrap().insert(track_ref.to_owned())
    } else { false };
    let err = if already_broken {
      attempts = 2;
      anyhow!("поток {} не открылся", info(from).name)
    } else {
      let first = if own_broken {
        // первый сбой в плеере — свежая ссылка своего потока, а не другой сервис
        Err(anyhow!("поток {} не открылся", info(from).name))
      } else {
        self.resolve_own_retrying_at(track_ref, own_scope).await
      };
      self.check_ym_generation(own_scope)?;
      match first {
        Ok(src) => return Ok(Played::own(src)),
        Err(e) if reason_of(&e) == Reason::Failed && !is_network(&e) => {
          attempts = 2;
          let retry = self.resolve_own_at(track_ref, true, own_scope).await;
          self.check_ym_generation(own_scope)?;
          match retry {
            Ok(src) => return Ok(Played::own(src)),
            Err(e) => e,
          }
        }
        Err(e) => e,
      }
    };
    let reason = reason_of(&err);
    let network = is_network(&err);
    if !may_fall_back(reason, attempts, network) {
      log::warn!("[fallback] {track_ref}: без резерва ({reason:?}, попытка {attempts}, сеть {network}): {err}");
    } else if self.fallback.enabled.load(Ordering::Relaxed) {
      if wanted.is_none() {
        wanted = Some(self.wanted(track_ref, meta).await);
      }
      if let Some(w) = wanted.flatten() {
        for svc in candidates(&self.fallback.order(), from, &skip) {
          self.check_ym_generation(ym_pair(track_ref, svc).then_some(ym_epoch))?;
          if !self.can_search(svc).await {
            continue;
          }
          if let Some(p) = self.try_alias(track_ref, &w, svc, from, reason, ym_epoch).await? {
            log::info!("[fallback] {track_ref}: {} → {} ({reason:?}: {err})", info(from).name, info(svc).name);
            return Ok(p);
          }
        }
      }
    }
    // Замены нет: явно маркированные отрывки Яндекса не воспроизводим.
    // Для других сервисов прежнее правило сохранено.
    self.check_ym_generation(own_scope)?;
    if reason == Reason::Preview && (from == ServiceId::Ym || pin == Some(ServiceId::Ym)) {
      return Err(yandex_preview_unavailable());
    }
    match preview_of(&err) {
      Some(src) => Ok(Played { preview: true, ..Played::own(src) }),
      None => Err(err),
    }
  }

  /// На настоящем конце отрывка повтор ссылки того же источника бесполезен.
  /// В отличие от обычного сбоя, ищем только полный поток и не возвращаем preview_of.
  pub async fn after_preview(&self, track_ref: &str, meta: Option<&Track>, ended_ref: &str) -> Result<Played> {
    let track_service = |r: &str| parse_ref(r)
      .filter(|(svc, kind)| *kind == RefKind::Track && svc.id != ServiceId::Local)
      .map(|(svc, _)| svc.id);
    let (Some(from), Some(ended)) = (track_service(track_ref), track_service(ended_ref)) else {
      return Err(anyhow!("неизвестный источник отрывка"));
    };
    if !self.fallback.enabled.load(Ordering::Relaxed) {
      return Err(anyhow!("резерв выключен"));
    }
    let ym_epoch = self.ym_generation();
    let scope = (from == ServiceId::Ym || ended == ServiceId::Ym).then_some(ym_epoch);
    {
      let _ym = self.ym_write_fence(scope).await?;
      self.fallback.routed.lock().unwrap().remove(track_ref);
    }
    // Если закончилась замена, исходный сервис мог быть доступен (например, при закреплении).
    if from != ended {
      let result = self.resolve_own_retrying_at(track_ref, scope).await;
      self.check_ym_generation(scope)?;
      if let Ok(src) = result { return Ok(Played::own(src)); }
    }
    if let Some(wanted) = self.wanted(track_ref, meta).await {
      for svc in candidates(&self.fallback.order(), from, &[ended]) {
        if !self.fallback.enabled.load(Ordering::Relaxed) { break; }
        self.check_ym_generation(scope.or_else(|| ym_pair(track_ref,svc).then_some(ym_epoch)))?;
        if self.can_search(svc).await {
          if let Some(full) = self.try_alias(track_ref, &wanted, svc, from, Reason::Preview, ym_epoch).await? {
            return Ok(full);
          }
        }
      }
    }
    self.check_ym_generation(scope)?;
    Err(anyhow!("только отрывок"))
  }

  /// Сервис может искать замену прямо сейчас: SoundCloud (публичный client_id) и YouTube Music
  /// (гость) — всегда, остальные — когда подключены.
  pub(super) async fn can_search(&self, id: ServiceId) -> bool {
    match id {
      ServiceId::Sc | ServiceId::Yt => true,
      ServiceId::Ym => self.ym.read().await.is_some(),
      ServiceId::Sp | ServiceId::Vk | ServiceId::Local => false,
    }
  }

  /// Что искать: у SoundCloud — по сырому JSON (артист из метаданных точнее ника), у остальных —
  /// по треку из интерфейса или кэша. Ничего нет — искать нечего.
  pub(super) async fn wanted(&self, track_ref: &str, meta: Option<&Track>) -> Option<Wanted> {
    let sc_id = crate::providers::registry::is_kind(track_ref, ServiceId::Sc, RefKind::Track)
      .then(|| track_ref.split_once(':').map(|(_, id)| id.to_owned()))
      .flatten();
    let cached = self.sc_raw.lock().unwrap().get(track_ref).cloned();
    let json = match (cached, &sc_id, meta) {
      (Some(j), _, _) => Some(j),
      (None, Some(id), None) => {
        let creds = self.sc_public_creds(false).await.ok()?;
        soundcloud::SoundCloud { http: &self.http(), creds: &creds }.track_json(id).await.ok()
      }
      _ => None,
    };
    if let Some(j) = json.filter(|_| sc_id.is_some()) {
      return Some(Wanted::soundcloud(
        j["user"]["username"].as_str().unwrap_or(""),
        j["publisher_metadata"]["artist"].as_str(),
        j["title"].as_str().unwrap_or(""),
        j["full_duration"].as_u64().or(j["duration"].as_u64()).unwrap_or(0),
      ));
    }
    meta.filter(|t| !t.title.trim().is_empty()).map(Wanted::from_track)
  }

  /// Замена в сервисе `svc`: пара из памяти или поиск (новая пара — в `searched`), потом поток.
  async fn try_alias(
    &self, track_ref: &str, wanted: &Wanted, svc: ServiceId, from: ServiceId, reason: Reason, ym_epoch: u64,
  ) -> Result<Option<Played>> {
    let scope = ym_pair(track_ref, svc).then_some(ym_epoch);
    self.check_ym_generation(scope)?;
    let (alias, found) = match self.fallback.known(track_ref, svc) {
      Some(alias) => (alias, None),
      None => {
        let result = self.search_twin_at(wanted, svc, scope).await;
        self.check_ym_generation(scope)?;
        let t = match result {
          Ok(t) => t,
          // сеть или ключи — не «нет трека»: не запоминаем
          Err(e) => {
            log::warn!("[fallback] поиск {} для {track_ref}: {e}", info(svc).name);
            return Ok(None);
          }
        };
        let alias = t.as_ref().map(|t| t.ref_.clone());
        let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await?) } else { None };
        self.fallback.put(track_ref, svc, alias.clone());
        (alias, t)
      }
    };
    let Some(alias) = alias else { return Ok(None) };
    let resolved = self.resolve_own_retrying_at(&alias, scope).await;
    let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await?) } else { None };
    match resolved {
      Ok(src) => {
        let via = Via { ref_: alias, service: svc, from, reason };
        self.fallback.routed.lock().unwrap().insert(track_ref.to_owned(), via.clone());
        Ok(Some(Played { preview: false, source: src, via: Some(via), found }))
      }
      Err(e) => {
        log::warn!("[fallback] поток {alias}: {e}");
        self.fallback.forget(track_ref, svc);
        Ok(None)
      }
    }
  }

  /// «Играть из»: на каких сервисах трек есть — свой (если сервис отдаёт поток) и найденные двойники, в
  /// порядке реестра. Двойники — из памяти пар или поиском (каждый сервис — не дольше `SOURCES_TIMEOUT`).
  pub async fn play_sources(&self, track_ref: &str, meta: Option<&Track>) -> Vec<ServiceId> {
    let from = parse_ref(track_ref).filter(|(_, k)| *k == RefKind::Track).map(|(s, _)| s.id);
    let Some(from) = from.filter(|id| *id != ServiceId::Local) else { return Vec::new() };
    let epoch = self.ym_generation();
    let others: Vec<ServiceId> = default_order().into_iter().filter(|s| *s != from).collect();
    let wanted = if others.iter().any(|s| self.fallback.known(track_ref, *s).is_none()) {
      self.wanted(track_ref, meta).await
    } else {
      None
    };
    let found = futures_util::future::join_all(others.iter().map(|svc| async {
      tokio::time::timeout(SOURCES_TIMEOUT, self.twin_in(track_ref, wanted.as_ref(), *svc, epoch)).await.ok().flatten()
    }))
    .await;
    default_order()
      .into_iter()
      .filter(|id| *id == from || others.iter().zip(&found).any(|(s, f)| s == id && f.is_some()))
      .collect()
  }

  /// Двойник в `svc`: известная пара или поиск (найденное и «нет» — в `track_alias`, как у резерва).
  async fn twin_in(&self, track_ref: &str, wanted: Option<&Wanted>, svc: ServiceId, epoch:u64) -> Option<String> {
    let scope = ym_pair(track_ref, svc).then_some(epoch);
    self.check_ym_generation(scope).ok()?;
    if svc == ServiceId::Ym && !self.can_search(svc).await { return None; }
    if let Some(known) = self.fallback.known(track_ref, svc) {
      return known;
    }
    if !self.can_search(svc).await {
      return None;
    }
    match self.search_twin_at(wanted?, svc, scope).await {
      Ok(t) => {
        let alias = t.map(|t| t.ref_);
        let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await.ok()?) } else { None };
        self.fallback.put(track_ref, svc, alias.clone());
        alias
      }
      Err(e) => {
        log::warn!("[sources] поиск {} для {track_ref}: {e}", info(svc).name);
        None
      }
    }
  }

  /// Тот же трек в выдаче сервиса (не больше двух запросов). Им же ищет пары импорт по ссылке (`import.rs`).
  pub(super) async fn search_twin(&self, wanted: &Wanted, svc: ServiceId) -> Result<Option<Track>> {
    let epoch = (svc == ServiceId::Ym).then(|| self.ym_generation());
    self.search_twin_at(wanted,svc,epoch).await
  }

  pub(super) async fn search_twin_at(&self, wanted:&Wanted, svc:ServiceId, scope:Option<u64>) -> Result<Option<Track>> {
    let p = self.provider(svc)?;
    for q in wanted.queries() {
      self.check_ym_generation(scope)?;
      let found = if svc == ServiceId::Ym { self.search_at(&q,svc.as_str(),SEARCH_LIMIT,scope).await? }
         else { p.search(&q,SEARCH_LIMIT).await? };
      self.check_ym_generation(scope)?;
      if let Some(t) = wanted.best(&found) {
        return Ok(Some(t.clone()));
      }
    }
    Ok(None)
  }
}

#[cfg(test)]
mod route_tests {
  use super::*;

  #[tokio::test]
  async fn preview_skips_spent_service_without_retrying_it() {
    let core = Core::new_empty();
    core.fallback.set_order(vec![ServiceId::Sc, ServiceId::Yt]);
    let preview = Source::Hls { url: "fragment".into(), quality: "MP3 128".into() };
    let full = Source::File { url: "full".into(), quality: "AAC 160".into() };
    let meta: Track = serde_json::from_value(serde_json::json!({
      "ref":"ym:1", "title":"Wormganger", "artist":"G19", "artists":[], "duration_ms":180000,
      "explicit":false, "available":true
    })).unwrap();
    for (svc, alias, src) in [(ServiceId::Sc, "sc:2", preview), (ServiceId::Yt, "yt:3", full.clone())] {
      core.fallback.put("ym:1", svc, Some(alias.into()));
      core.streams.lock().unwrap().insert(alias.into(), (src, std::time::Instant::now()));
    }
    core.fallback.enabled.store(false, Ordering::Relaxed);
    assert!(core.after_preview("ym:1", Some(&meta), "sc:2").await.is_err());
    core.fallback.enabled.store(true, Ordering::Relaxed);
    let played = core.after_preview("ym:1", Some(&meta), "sc:2").await.unwrap();
    assert!(!played.preview);
    assert_eq!(played.source, full);
    let via = played.via.unwrap();
    assert_eq!((via.from, via.service, via.ref_.as_str()), (ServiceId::Ym, ServiceId::Yt, "yt:3"));
    core.fallback.set_order(vec![ServiceId::Sc]);
    assert!(core.after_preview("sc:2", Some(&meta), "sc:2").await.is_err());
  }

  #[tokio::test]
  async fn yandex_preview_uses_only_permitted_full_replacement() {
    let core = Core::new_empty();
    let clip = Source::File { url: "clip".into(), quality: "preview".into() };
    let full = Source::File { url: "full".into(), quality: "AAC 160".into() };
    let meta: Track = serde_json::from_value(serde_json::json!({
      "ref":"ym:1", "title":"Synthetic", "artist":"Fixture", "artists":[], "duration_ms":180000,
      "explicit":false, "available":true
    })).unwrap();
    core.stub_own("ym:1", clip.clone(), true);
    core.stub_own("yt:2", full.clone(), false);
    core.fallback.put("ym:1", ServiceId::Yt, Some("yt:2".into()));
    core.fallback.set_order(vec![ServiceId::Yt]);
    core.fallback.enabled.store(true, Ordering::Relaxed);
    let result = core.resolve_playable("ym:1", Some(&meta), false, None).await.unwrap();
    assert!(!result.preview);
    assert_eq!(result.source, full);
    assert_eq!(result.via.unwrap().ref_, "yt:2");
    core.fallback.enabled.store(false, Ordering::Relaxed);
    assert!(core.resolve_playable("ym:1", Some(&meta), false, None).await.is_err());
    // Non-Yandex preview policies are unchanged.
    core.stub_own("sc:3", clip.clone(), true);
    let result = core.resolve_playable("sc:3", None, false, None).await.unwrap();
    assert!(result.preview);
    assert_eq!(result.source, clip);
    // Selecting Yandex must not silently end at a marked snippet of another provider.
    let err = core.resolve_playable("sc:3", None, false, Some(ServiceId::Ym)).await.unwrap_err();
    assert_eq!(reason_of(&err), Reason::Unavailable);
    assert!(preview_of(&err).is_none());
  }

  #[test]
  fn new_start_drops_route_after_failure() {
    assert!(!keeps_route(Reason::Failed, false), "новый запуск — сначала свой поток («Вернуть»)");
    assert!(keeps_route(Reason::Failed, true), "повтор плеера внутри запуска — замена остаётся");
    assert!(keeps_route(Reason::Unavailable, false), "трека нет на сервисе — замена держится");
    assert!(keeps_route(Reason::Premium, false));
  }

  #[test]
  fn route_after_failure_is_not_cached() {
    let f = Fallback::default();
    let via = |reason| Via { ref_: "ym:2".into(), service: ServiceId::Ym, from: ServiceId::Sc, reason };
    f.routed.lock().unwrap().insert("sc:1".into(), via(Reason::Failed));
    assert!(f.routed_after_failure("sc:1"));
    f.routed.lock().unwrap().insert("sc:1".into(), via(Reason::Unavailable));
    assert!(!f.routed_after_failure("sc:1"));
    assert!(!f.routed_after_failure("sc:9"));
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn default_order_follows_registry_and_skips_non_streaming() {
    assert_eq!(default_order(), vec![ServiceId::Sc, ServiceId::Ym, ServiceId::Yt]);
    assert!(!can_back_up(ServiceId::Vk), "VK убран");
    assert!(!can_back_up(ServiceId::Sp));
    assert!(!can_back_up(ServiceId::Local));
  }

  #[test]
  fn parse_order_keeps_user_order_and_appends_missing() {
    let v = serde_json::json!(["yt", "yandex", "sp", "yt", "nope", 5]);
    assert_eq!(parse_order(Some(&v)), vec![ServiceId::Yt, ServiceId::Ym, ServiceId::Sc]);
    assert_eq!(parse_order(None), default_order());
    assert_eq!(parse_order(Some(&serde_json::json!("sc"))), default_order());
    // телефон прежней версии присылает порядок строкой через запятую
    assert_eq!(parse_order(Some(&serde_json::json!("yt, yandex,sc"))), vec![ServiceId::Yt, ServiceId::Ym, ServiceId::Sc]);
  }

  #[test]
  fn candidates_skip_source_and_failed() {
    let order = [ServiceId::Yt, ServiceId::Ym, ServiceId::Sc, ServiceId::Vk];
    assert_eq!(candidates(&order, ServiceId::Sc, &[ServiceId::Yt]), vec![ServiceId::Ym, ServiceId::Vk]);
    assert_eq!(candidates(&order, ServiceId::Sp, &[]), order.to_vec());
  }

  #[test]
  fn put_and_forget_queue_writes_in_order() {
    let f = Fallback::default();
    f.put("sp:1", ServiceId::Sc, Some("sc:2".into()));
    f.put("sp:1", ServiceId::Yt, None);
    f.forget("sp:1", ServiceId::Sc);
    // чего не знали — забывать нечего
    f.forget("sp:1", ServiceId::Vk);
    let w = f.take_writes();
    assert_eq!(w.len(), 3);
    assert!(matches!(&w[0], AliasWrite::Put(r) if r.service == "sc" && r.alias_ref.as_deref() == Some("sc:2")));
    assert!(matches!(&w[1], AliasWrite::Put(r) if r.service == "yt" && r.alias_ref.is_none()));
    assert_eq!(w[2], AliasWrite::Drop { source_ref: "sp:1".into(), service: "sc".into() });
    assert!(f.take_writes().is_empty());
    assert_eq!(f.known("sp:1", ServiceId::Sc), None);
  }

  #[test]
  fn routed_follows_settings() {
    let f = Fallback::default();
    let via = |reason| Via { ref_: "ym:2".into(), service: ServiceId::Ym, from: ServiceId::Sc, reason };
    assert!(f.allows(&via(Reason::Unavailable), false, None));
    assert!(!f.allows(&via(Reason::Preferred), false, None));
    assert!(f.allows(&via(Reason::Preferred), true, None));
    f.enabled.store(false, Ordering::Relaxed);
    assert!(!f.allows(&via(Reason::Unavailable), true, None));
    assert!(f.allows(&via(Reason::Preferred), true, None));
  }

  #[test]
  fn routed_follows_pin() {
    let f = Fallback::default();
    let via = |service, reason| Via { ref_: "x:2".into(), service, from: ServiceId::Sc, reason };
    // закрепили SoundCloud — повышение качества с Яндекса больше не играет
    assert!(!f.allows(&via(ServiceId::Ym, Reason::Preferred), true, Some(ServiceId::Sc)));
    // а резерв по беде (свой не играет) — играет
    assert!(f.allows(&via(ServiceId::Ym, Reason::Unavailable), true, Some(ServiceId::Sc)));
    // закреплён YouTube — замена с Яндекса не годится даже по беде: сначала пробуем выбранное
    assert!(!f.allows(&via(ServiceId::Ym, Reason::Unavailable), true, Some(ServiceId::Yt)));
    // выбор держится, пока он тот же — и при выключенном резерве
    f.enabled.store(false, Ordering::Relaxed);
    assert!(f.allows(&via(ServiceId::Ym, Reason::Pinned), false, Some(ServiceId::Ym)));
    // вернули «Авто» — замена по выбору больше не играет
    assert!(!f.allows(&via(ServiceId::Ym, Reason::Pinned), true, None));
  }

  #[test]
  fn pin_accepts_only_streaming_services() {
    assert_eq!(pin_of("sc"), Some(ServiceId::Sc));
    assert_eq!(pin_of("ym"), Some(ServiceId::Ym));
    assert_eq!(pin_of("yt"), Some(ServiceId::Yt));
    assert_eq!(pin_of("sp"), None);
    assert_eq!(pin_of("vk"), None);
    assert_eq!(pin_of("local"), None);
    assert_eq!(pin_of("???"), None);
  }

  #[tokio::test]
  async fn pinned_twin_that_does_not_play_falls_back_to_auto() {
    let core = Core::new_empty();
    core.fallback.set_order(vec![]);
    // двойник известен, но это несуществующий файл: выбор не сработал — дальше как в «Авто»
    core.fallback.remember(&[TrackAlias { source_ref: "sp:1".into(), service: "yt".into(), alias_ref: Some("local:x".into()), found_at: 1 }]);
    let meta = Track {
      ref_: "sp:1".into(),
      title: "Song".into(),
      artist: "Artist".into(),
      artists: Vec::new(),
      album: None,
      duration_ms: 200_000,
      cover_url: None,
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    };
    let e = core.resolve_playable("sp:1", Some(&meta), false, Some(ServiceId::Yt)).await.unwrap_err();
    assert_eq!(e.to_string(), crate::providers::spotify::NEEDS_FALLBACK);
    assert_eq!(core.fallback.known("sp:1", ServiceId::Yt), None, "неиграющая пара забыта");
  }

  #[tokio::test]
  async fn play_sources_lists_own_and_known_twins() {
    let core = Core::new_empty();
    core.fallback.put("ym:1", ServiceId::Sc, Some("sc:2".into()));
    core.fallback.put("ym:1", ServiceId::Yt, None);
    assert_eq!(core.play_sources("ym:1", None).await, vec![ServiceId::Sc, ServiceId::Ym]);
    assert!(core.play_sources("local:abc", None).await.is_empty());
    assert!(core.play_sources("scpl:1", None).await.is_empty());
  }

  #[tokio::test]
  async fn routed_is_dropped_when_fallback_turned_off() {
    let core = Core::new_empty();
    core.fallback.set_order(vec![]);
    let via = Via { ref_: "local:x".into(), service: ServiceId::Ym, from: ServiceId::Sp, reason: Reason::Premium };
    core.fallback.routed.lock().unwrap().insert("sp:1".into(), via);
    core.fallback.enabled.store(false, Ordering::Relaxed);
    let e = core.resolve_playable("sp:1", None, false, None).await.unwrap_err();
    assert_eq!(e.to_string(), crate::providers::spotify::NEEDS_FALLBACK);
    assert_eq!(core.fallback.routed_ref("sp:1"), None);
  }

  #[test]
  fn remembers_rows_from_store() {
    let f = Fallback::default();
    f.remember(&[
      TrackAlias { source_ref: "sc:1".into(), service: "ym".into(), alias_ref: Some("ym:2".into()), found_at: 1 },
      TrackAlias { source_ref: "sc:1".into(), service: "youtube".into(), alias_ref: None, found_at: 1 },
      TrackAlias { source_ref: "sc:1".into(), service: "???".into(), alias_ref: None, found_at: 1 },
    ]);
    assert_eq!(f.known("sc:1", ServiceId::Ym), None, "persisted alias is not current Yandex availability");
    assert_eq!(f.known("sc:1", ServiceId::Yt), Some(None));
    assert_eq!(f.known("sc:1", ServiceId::Vk), None);
  }

  #[test]
  fn yandex_epoch_rotates_online_hints_but_keeps_positive_offline_mapping() {
    let f = Fallback::default();
    f.put("sc:1", ServiceId::Ym, Some("ym:2".into()));
    f.put("ym:3", ServiceId::Sc, None);
    let writes = f.take_writes();
    assert_eq!(writes.len(), 1);
    assert!(matches!(&writes[0], AliasWrite::Put(row) if row.alias_ref.as_deref()==Some("ym:2")));
    f.put("sp:4", ServiceId::Yt, None);
    f.put("ym:5", ServiceId::Yt, Some("yt:6".into()));
    f.routed.lock().unwrap().insert("sc:1".into(), Via { ref_:"ym:2".into(), service:ServiceId::Ym, from:ServiceId::Sc, reason:Reason::Preferred });
    assert_eq!(f.known("ym:3", ServiceId::Sc), Some(None));
    f.invalidate_ym();
    assert!(f.known("ym:3", ServiceId::Sc).is_none() && f.known("ym:5", ServiceId::Yt).is_none());
    assert!(f.known("sc:1", ServiceId::Ym).is_none() && f.routed_ref("sc:1").is_none());
    assert_eq!(f.known("sp:4", ServiceId::Yt), Some(None));
    assert_eq!(f.take_writes().len(), 1, "discard only the pending write from the old Yandex epoch");
  }

  #[tokio::test]
  async fn spotify_without_fallback_match_keeps_error() {
    let core = Core::new_empty();
    core.fallback.set_order(vec![]);
    let e = core.resolve_playable("sp:4uLU6hMCjMI75M1A2tKUQC", None, false, None).await.unwrap_err();
    assert_eq!(e.to_string(), crate::providers::spotify::NEEDS_FALLBACK);
  }

  #[tokio::test]
  async fn edition_ticket_ignores_stale_routed_alias_and_rejects_preview() {
    let _lock = crate::offline::tests::FLAG.lock().unwrap_or_else(|p| p.into_inner());
    crate::offline::set_on(false);
    let core = Core::new_empty();
    let actual = Source::File { url: "https://example.invalid/selected".into(), quality: "synthetic".into() };
    let stale = Source::File { url: "https://example.invalid/old".into(), quality: "synthetic".into() };
    core.stub_own("ym:2", actual, false);
    core.stub_own("ym:3", stale, false);
    core.fallback.routed.lock().unwrap().insert("ym:2".into(), Via {
      ref_: "ym:3".into(), service: ServiceId::Ym, from: ServiceId::Ym, reason: Reason::Preferred,
    });
    let epoch = core.ym_generation();
    let ticket = core.issue_edition_route("ym:1", "ym:2", epoch, crate::account::playback_generation(), core.edition_route_revision()).unwrap();
    assert!(matches!(core.resolve_edition_ticket(&ticket, false).await.unwrap(), Source::File { url, .. } if url.ends_with("/selected")));
    assert!(matches!(core.resolve_edition_ticket(&ticket, true).await.unwrap(), Source::File { url, .. } if url.ends_with("/selected")));
    core.stub_own("ym:2", Source::File { url: "https://example.invalid/preview".into(), quality: "synthetic".into() }, true);
    assert!(core.resolve_edition_ticket(&ticket, true).await.is_err());
    core.invalidate_edition_preference();
    assert!(core.resolve_edition_ticket(&ticket, false).await.is_err());
  }

  #[tokio::test]
  async fn routed_alias_feeds_plain_resolve() {
    let core = Core::new_empty();
    let via = Via { ref_: "local:x".into(), service: ServiceId::Ym, from: ServiceId::Sp, reason: Reason::Premium };
    core.fallback.routed.lock().unwrap().insert("sp:1".into(), via);
    assert_eq!(core.fallback.routed_ref("sp:1").as_deref(), Some("local:x"));
    // замена — несуществующий локальный файл: resolve идёт к ней, а не к Spotify
    let e = core.resolve("sp:1", false).await.unwrap_err().to_string();
    assert_ne!(e, crate::providers::spotify::NEEDS_FALLBACK);
  }
}
