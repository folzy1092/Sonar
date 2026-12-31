//! Синхронизация на стороне клиента (SPEC §синхронизация, API.md §6) — с сервером Sonar или с хабом ПК по Wi‑Fi.
//!
//! Очереди операций отдельной таблицей нет: каждое изменение лайков, плейлистов, настроек, 👎,
//! настроек трека и журнала волны уже поднимает глобальный счётчик `sync_rev` и пишет его в `rev`
//! строки. «Не отправлено» = `rev` новее `pushed_rev` (в `sync_state`). Отправка собирает такие строки
//! в операции `POST /sync/push`; после ответа `pushed_rev` сдвигается.
//!
//! Пришедшее с сервера (`GET /sync/pull`) пишется с `rev = 0` — оно уже на сервере и обратно не
//! поедет. Если у строки есть своё неотправленное изменение — пришедшее пропускается: своё уйдёт
//! следующей отправкой, и сервер решит, кто позже (настройки — по `client_ts`).
//!
//! Прослушивания едут отдельно (`POST /plays`) — курсор `plays_uploaded_id`.

use super::{new_id, now_ms, Store, LOCAL_USER};
use anyhow::Result;
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

const DAY: i64 = 24 * 3600 * 1000;

/// Окно «массовое удаление разрешено» после явного действия пользователя. Сервер не применяет удаление больше
/// 50 лайков и 20% за 10 минут, пока в push нет `allow_mass_delete`; окно такое же.
/// Менять в обоих местах: server/sonar/sync.py MASS_DELETE_*, ios SyncJournal.massDelete*.
pub const MASS_DELETE_WINDOW_MS: i64 = 10 * 60 * 1000;

/// Таблицы, строки которых уходят в синк (`pending_ops`): у каждой свой `rev`.
const SYNCED_TABLES: &[&str] = &["likes", "playlists", "playlist_items", "settings", "dislikes", "track_prefs", "wave_events"];

/// Настройки, которые остаются на устройстве (SETTINGS.md, столбец sync = «нет», и всё системное).
const LOCAL_SETTINGS: &[&str] = &[
  "general.language",
  "general.offline",
  "general.offline_suggest",
  "service.yandex.censor_tracks",
  // Устаревшие параметры из синка старых клиентов остаются без влияния.
  "audio.quality",
  "audio.yt_quality",
  "audio.blend_length",
  "audio.blend_cut",
  "audio.blend_timing",
  "audio.blend_start_before",
  "audio.blend_tempo",
  "audio.blend_key",
  "audio.sc_via_yandex",
  "audio.output_device",
  "appearance.scale_window",
  "appearance.scale_fullscreen",
  "player.volume",
  "player.surface_material",
  "player.surface_opacity",
  "audio.eq",
  "player.speed_mode",
  "player.tempo",
  "audio.space",
  // наушники у ПК и телефона обычно разные — коррекция AutoEq своя на каждом (PACK_2 §2)
  "audio.headphones",
  "audio.headphones_on",
  "obs.token",
  "lyrics.view",
  // закрытые подсказки «Вкуса» — у каждого устройства свои (на iPhone — UserDefaults)
  "wave.taste_hidden",
  // порядок очереди и отметки автоплея для восстановления после перезапуска — только на этом устройстве
  "player.queue_extra",
];
const LOCAL_PREFIXES: &[&str] = &["system.", "update.", "storage.", "sync.", "remote.", "onboarding."];

pub fn setting_syncs(key: &str) -> bool {
  !LOCAL_SETTINGS.contains(&key) && !LOCAL_PREFIXES.iter().any(|p| key.starts_with(p))
}

/// Память «Новинок» (что уже видели / о чём уже был тост): списки строк, которые при синке объединяются, а не
/// заменяются. Менять в обоих местах: iPhone — `StoreAdapters.swift`, ПК-клиент — `new-releases.svelte.ts`.
const MEMORY_SETTINGS: &[&str] = &["notify.releases_seen", "notify.releases_toasted"];
/// Не длиннее — выпадают самые старые (как `SEEN_MAX` в `new-releases.svelte.ts`).
const MEMORY_MAX: usize = 300;

/// Пришедший список + локальные записи, которых в нём нет (сначала пришедшие, потом локальные, без повторов),
/// не длиннее `MEMORY_MAX`. Не-строки отбрасываются; пришло не списком — берётся как есть.
fn merge_memory(incoming: &Value, local_json: Option<&str>) -> Value {
  let Some(incoming) = incoming.as_array() else {
    return incoming.clone();
  };
  let local: Vec<Value> = local_json.and_then(|s| serde_json::from_str::<Value>(s).ok()).and_then(|v| v.as_array().cloned()).unwrap_or_default();
  let mut seen = std::collections::HashSet::new();
  let mut out: Vec<&str> = Vec::new();
  for s in incoming.iter().chain(local.iter()).filter_map(Value::as_str) {
    if seen.insert(s) {
      out.push(s);
    }
  }
  let skip = out.len().saturating_sub(MEMORY_MAX);
  Value::Array(out.into_iter().skip(skip).map(|s| json!(s)).collect())
}

/// Операция `POST /sync/push`. `value = null` — удалено (tombstone).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Op {
  /// Детерминированный: повтор после сбоя сети сервер узнаёт и не применяет дважды.
  pub op_id: String,
  #[serde(rename = "type")]
  pub kind: String,
  pub key: String,
  pub value: Option<Value>,
  pub client_ts: i64,
  /// Изменение порядка не возвращает удалённое на другом устройстве вхождение.
  #[serde(default, skip_serializing_if = "std::ops::Not::not")]
  pub move_only: bool,
  /// Локальный `rev` строки — для сдвига `pushed_rev`; на сервер не едет.
  #[serde(skip)]
  pub rev: i64,
}

/// Ошибка из-за самой строки (нарушено ограничение таблицы, значение не записывается), а не из-за недоступной базы.
/// Ошибки чтения (`FromSqlConversionFailure`, `InvalidColumnType`) сюда не входят: это сбой чтения своей базы, а не
/// битые входящие данные — пакет падает целиком, ревизия не двигается.
/// Текст ошибки SQLite содержимого строки не несёт, но в журнал идёт только он и тип с ключом.
fn is_bad_row(e: &anyhow::Error) -> bool {
  use rusqlite::{Error as E, ErrorCode};
  if e.downcast_ref::<serde_json::Error>().is_some() {
    return true;
  }
  match e.downcast_ref::<E>() {
    Some(E::SqliteFailure(f, _)) => f.code == ErrorCode::ConstraintViolation,
    Some(E::ToSqlConversionFailure(_) | E::IntegralValueOutOfRange(..)) => true,
    _ => false,
  }
}

/// Изменение из `GET /sync/pull`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Change {
  #[serde(rename = "type")]
  pub kind: String,
  pub key: String,
  pub value: Option<Value>,
  pub rev: i64,
}

/// Крупное значение, которое сервер отдал заглушкой `{"$blob", "bytes"}` и которое ещё надо докачать
/// (`GET /sync/blob/<sha>`). Живёт в `sync_state` (`pending_blobs`), пока не докачано или не заменено.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PendingBlob {
  #[serde(rename = "type")]
  pub kind: String,
  pub key: String,
  pub sha: String,
  pub bytes: u64,
  pub rev: i64,
}

/// Что отправить: операции по возрастанию `rev` и до какого `rev` они всё покрывают.
#[derive(Debug, Clone, Default)]
pub struct PushPlan {
  pub ops: Vec<Op>,
  pub upto: i64,
}

/// Прослушивание для `POST /plays`.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PlayUpload {
  #[serde(skip)]
  pub id: i64,
  #[serde(rename = "ref")]
  pub ref_: String,
  pub played_at: i64,
  pub listened_ms: i64,
  pub context: Option<String>,
}

impl Store {
  fn state(&self, key: &str) -> Result<Option<String>> {
    Ok(self.db.query_row("SELECT value FROM sync_state WHERE key = ?1", [key], |r| r.get(0)).optional()?)
  }

  fn set_state(&self, key: &str, value: &str) -> Result<()> {
    self.db.execute(
      "INSERT INTO sync_state (key, value) VALUES (?1, ?2) ON CONFLICT(key) DO UPDATE SET value = ?2",
      params![key, value],
    )?;
    Ok(())
  }

  fn state_i64(&self, key: &str) -> Result<i64> {
    Ok(self.state(key)?.and_then(|v| v.parse().ok()).unwrap_or(0))
  }

  // В этой базе ровно одна локальная медиатека. Смена адресата не является согласием
  // перенести в него старую очередь, историю и картинки. Привязка не меняет ни одной строки.
  pub(crate) fn sync_owner_matches(&self, owner: &str) -> Result<bool> {
    Ok(!owner.is_empty() && self.state("library_owner_v1")?.is_none_or(|saved| saved == owner))
  }

  pub(crate) fn bind_sync_owner(&self, owner: &str) -> Result<()> {
    if owner.is_empty() { anyhow::bail!("ожидание входа") }
    self.db.execute("INSERT OR IGNORE INTO sync_state(key,value) VALUES('library_owner_v1',?1)", [owner])?;
    if !self.sync_owner_matches(owner)? { anyhow::bail!("медиатека другого аккаунта") }
    Ok(())
  }

  pub(crate) fn primary_library_active(&self) -> bool {
    self.primary_library.is_none()
  }

  /// Только под общей блокировкой смены профиля. Собираем новую базу целиком до замены.
  /// Первому подтверждённому владельцу оставляем его старые данные и путь без миграции.
  /// У гостя после выхода собственная база. Ошибка открытия не даёт доступа к текущей.
  pub(crate) fn prepare_library(&self, tag: Option<&str>) -> Result<Option<Self>> {
    if let Some(t) = tag && (t.len() != 64 || !t.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())) {
      anyhow::bail!("неизвестная область медиатеки")
    }
    let active = self.state("library_owner_v1")?;
    if active.as_deref() == tag || (active.is_none() && self.primary_library_active()) {
      return Ok(None)
    }
    let (root, first) = if let Some(home) = &self.primary_library {
      home.clone()
    } else {
      let root = self.db.path().filter(|s| !s.is_empty()).ok_or_else(|| anyhow::anyhow!("нет пути медиатеки"))?;
      (std::path::PathBuf::from(root), active.unwrap())
    };
    let primary = tag == Some(first.as_str());
    let path = if primary {
      root.clone()
    } else {
      let dir = root.with_file_name("libraries").join(tag.unwrap_or("guest"));
      std::fs::create_dir_all(&dir)?;
      dir.join("sonar.db")
    };
    // Утерянный основной файл не создаём молча поверх отсутствующего.
    if primary && !path.is_file() { anyhow::bail!("исходная медиатека недоступна") }
    let mut next = Self::open(&path)?;
    if !primary {
      next.primary_library = Some((root, first));
      next.set_state("installation_id", &self.installation_id()?)?;
    }
    match tag {
      Some(t) => next.bind_sync_owner(t)?,
      None if next.state("library_owner_v1")?.is_some() => anyhow::bail!("неверная гостевая медиатека"),
      None => {}
    }
    // Настройки, черновики, идентификатор устройства, история и резервная копия — раздельные.
    // Адрес и сетевой режим должны оставаться теми же, что у уже начатой авторизации.
    for key in ["sync.server", crate::offline::KEY] {
      let value = self.setting(key)?;
      let prev = next.setting(key)?;
      if value != prev {
        let value = value.unwrap_or_else(|| if key == crate::offline::KEY { serde_json::json!(false) } else { serde_json::Value::Null });
        next.set_setting(key, &value)?;
      }
    }
    Ok(Some(next))
  }

  pub(crate) fn select_library(&mut self, tag: Option<&str>) -> Result<()> {
    if let Some(next) = self.prepare_library(tag)? {
      crate::artist_graph::invalidate();
      *self = next;
    }
    else if let Some(t) = tag { self.bind_sync_owner(t)?; }
    Ok(())
  }

  /// При уже состоявшемся выходе нельзя оставить читаемой прежнюю базу, даже если
  /// не хватает места на новую. Запись в запасную базу отклоняем явно. При следующем
  /// успешном выборе открываем настоящий файл с диска.
  pub(crate) fn select_or_isolate(&mut self, tag: Option<&str>) -> Result<()> {
    let Err(error) = self.select_library(tag) else { return Ok(()) };
    let home = self.primary_library.clone().or_else(|| {
      Some((self.db.path()?.into(), self.state("library_owner_v1").ok()??))
    });
    let mut isolated = Self::init(rusqlite::Connection::open_in_memory()?)?;
    isolated.primary_library = home;
    if let Ok(id) = self.installation_id() { isolated.set_state("installation_id", &id)?; }
    for key in ["sync.server", crate::offline::KEY] {
      if let Ok(Some(value)) = self.setting(key) { isolated.set_setting(key, &value)?; }
    }
    isolated.set_state("library_owner_v1", "unavailable")?;
    isolated.db.execute_batch("PRAGMA query_only=ON")?;
    crate::artist_graph::invalidate();
    *self = isolated;
    Err(error)
  }

  /// При отказе локального входа привязку старой базы откатываем вместе с ним.
  pub(crate) fn install_library(&mut self, tag: &str, save: impl FnOnce() -> Result<()>) -> Result<()> {
    if let Some(prepared) = self.prepare_library(Some(tag))? {
      save()?;
      crate::artist_graph::invalidate();
      *self = prepared;
      return Ok(())
    }
    let tx = self.db.unchecked_transaction()?;
    self.bind_sync_owner(tag)?;
    save()?;
    tx.commit()?;
    Ok(())
  }

  pub(crate) fn sync_success(&self, at: i64) -> Result<()> {
    self.set_state("server_success_ms", &at.to_string())
  }

  pub(crate) fn sync_last_success(&self) -> Result<Option<i64>> {
    Ok(self.state("server_success_ms")?.and_then(|v| v.parse().ok()))
  }

  /// Без формирования карточек и JSON тел. Те же семь видов строк, что в pending_ops.
  pub(crate) fn sync_queue_sizes(&self) -> Result<(usize, usize, usize)> {
    let since = self.pushed_rev()?;
    let mut library: usize = self.db.query_row(
      "SELECT (SELECT COUNT(*) FROM likes WHERE user_id = ?1 AND rev > ?2)
        + (SELECT COUNT(*) FROM playlists WHERE user_id = ?1 AND rev > ?2)
        + (SELECT COUNT(*) FROM playlist_items i JOIN playlists p ON p.id = i.playlist_id WHERE p.user_id = ?1 AND i.rev > ?2)
        + (SELECT COUNT(*) FROM dislikes WHERE user_id = ?1 AND rev > ?2)
        + (SELECT COUNT(*) FROM track_prefs WHERE user_id = ?1 AND rev > ?2)
        + (SELECT COUNT(*) FROM wave_events WHERE user_id = ?1 AND rev > ?2)",
      params![LOCAL_USER, since], |r| r.get::<_, i64>(0))? as usize;
    let mut st = self.db.prepare("SELECT key FROM settings WHERE user_id = ?1 AND rev > ?2")?;
    for key in st.query_map(params![LOCAL_USER, since], |r| r.get::<_, String>(0))? {
      library += usize::from(setting_syncs(&key?));
    }
    let plays = self.db.query_row("SELECT COUNT(*) FROM plays WHERE user_id = ?1 AND id > ?2",
                                params![LOCAL_USER, self.state_i64("plays_uploaded_id")?], |r| r.get::<_, i64>(0))? as usize;
    Ok((library, plays, self.pending_blobs().len()))
  }

  /// Отметить «открыл плеер» (`app_open.rs`): при запуске и раз в час, пока работает.
  pub fn note_app_open(&self, now: i64) -> Result<()> {
    let last = self.state_i64("app_open_last")?;
    let list = crate::app_open::parse(self.state(crate::app_open::KEY)?.as_deref());
    if let Some(list) = crate::app_open::note(list, last, now) {
      self.set_state(crate::app_open::KEY, &serde_json::to_string(&list)?)?;
      self.set_state("app_open_last", &now.to_string())?;
    }
    Ok(())
  }

  /// Неотправленные отметки, которые сервер ещё примет.
  pub fn app_opens(&self, now: i64) -> Vec<i64> {
    let raw = self.state(crate::app_open::KEY).ok().flatten();
    crate::app_open::fresh(crate::app_open::parse(raw.as_deref()), now)
  }

  /// Вышли из аккаунта: чужие открытия не должны уйти от имени следующего.
  pub fn clear_app_opens(&self) -> Result<()> {
    self.set_state(crate::app_open::KEY, "[]")
  }

  /// Ушли на сервер — убрать (добавленные за время отправки остаются).
  pub fn drop_app_opens(&self, sent: &[i64]) -> Result<()> {
    let mut list = crate::app_open::parse(self.state(crate::app_open::KEY)?.as_deref());
    list.retain(|at| !sent.contains(at));
    self.set_state(crate::app_open::KEY, &serde_json::to_string(&list)?)
  }

  /// Один раз: живые лайки альбомов и исполнителей, у которых есть карточка в `catalog`, получают новый `rev` —
  /// раньше они уходили на сервер без карточки, теперь уйдут с ней. Вернёт, сколько поднято.
  pub fn bump_like_cards(&self) -> Result<usize> {
    if self.state("like_cards_bumped")?.is_some() {
      return Ok(0);
    }
    let refs: Vec<String> = self
      .db
      .prepare(
        "SELECT ref FROM likes WHERE user_id = ?1 AND deleted = 0 AND kind IN ('album', 'artist')
           AND ref IN (SELECT ref FROM catalog) ORDER BY rowid",
      )?
      .query_map([LOCAL_USER], |r| r.get(0))?
      .collect::<rusqlite::Result<_>>()?;
    // каждой строке свой rev, как в `sync_target`: пачка отправки режется по границе rev
    for r in &refs {
      let rev = self.next_rev()?;
      self.db.execute("UPDATE likes SET rev = ?3 WHERE user_id = ?1 AND ref = ?2", params![LOCAL_USER, r, rev])?;
    }
    self.set_state("like_cards_bumped", "1")?;
    Ok(refs.len())
  }

  /// Ожидающие докачки крупные значения (битая запись — пустой список).
  pub fn pending_blobs(&self) -> Vec<PendingBlob> {
    self.state("pending_blobs").ok().flatten().and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default()
  }

  pub fn set_pending_blobs(&self, list: &[PendingBlob]) -> Result<()> {
    self.set_state("pending_blobs", &serde_json::to_string(list)?)
  }

  /// При входе и повторной авторизации серверу нужен постоянный id установки.
  /// Счётчики операций и device_id журналов остаются отдельными для каждой базы.
  pub(crate) fn installation_id(&self) -> Result<String> {
    if let Some(value) = self.state("installation_id")? { return Ok(value) }
    self.device_id()
  }

  /// Id этого устройства (`d_…`), создаётся при первом запуске.
  pub fn device_id(&self) -> Result<String> {
    if let Some(id) = self.state("device_id")? {
      return Ok(id);
    }
    let id = new_id("d");
    self.set_state("device_id", &id)?;
    Ok(id)
  }

  /// До какого серверного `rev` уже получено (`GET /sync/pull?since=`).
  pub fn pulled_rev(&self) -> Result<i64> {
    self.state_i64("pulled_rev")
  }

  pub fn set_pulled_rev(&self, rev: i64) -> Result<()> {
    self.set_state("pulled_rev", &rev.to_string())
  }

  /// Явное массовое снятие лайков («Очистить Любимые», пачка из режима выбора, дубли в Любимых): следующие
  /// отправки в течение окна несут `allow_mass_delete`. Метка хранится в базе и переживёт перезапуск.
  pub fn allow_mass_delete(&self) -> Result<()> {
    self.allow_mass_delete_at(now_ms())
  }

  pub(crate) fn allow_mass_delete_at(&self, now: i64) -> Result<()> {
    self.set_state("mass_delete_allowed_until", &(now + MASS_DELETE_WINDOW_MS).to_string())
  }

  /// Идёт ли окно разрешения (по часам сейчас).
  pub fn mass_delete_allowed(&self) -> Result<bool> {
    self.mass_delete_allowed_at(now_ms())
  }

  pub(crate) fn mass_delete_allowed_at(&self, now: i64) -> Result<bool> {
    Ok(now < self.state_i64("mass_delete_allowed_until")?)
  }

  pub(crate) fn pushed_rev(&self) -> Result<i64> {
    self.state_i64("pushed_rev")
  }

  /// Неотправленные изменения, не больше `limit` операций (по возрастанию `rev`).
  pub fn pending_ops(&self, limit: usize) -> Result<PushPlan> {
    let since = self.pushed_rev()?;
    let device = self.device_id()?;
    let mut ops: Vec<Op> = Vec::new();
    let mut push = |kind: &str, key: String, value: Option<Value>, ts: i64, rev: i64, move_only: bool| {
      ops.push(Op { op_id: format!("{device}:{kind}:{key}:{rev}"), kind: kind.into(), key, value, client_ts: ts, rev, move_only });
    };

    let mut st = self.db.prepare("SELECT ref, kind, added_at, deleted, rev FROM likes WHERE user_id = ?1 AND rev > ?2")?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?, r.get::<_, bool>(3)?, r.get::<_, i64>(4)?))
    })? {
      let (r, kind, at, deleted, rev) = row?;
      let value = (!deleted).then(|| {
        let mut v = json!({ "kind": kind, "added_at": at });
        // карточка альбома / исполнителя едет вместе с лайком, иначе другое устройство покажет пустоту
        if kind == "album" || kind == "artist" {
          if let Some(card) = self.catalog_card(&r) {
            v[kind.as_str()] = card;
          }
        }
        v
      });
      push("like", r, value, at, rev, false);
    }

    let mut st = self.db.prepare(
      "SELECT id, name, hidden, source_ref, created_at, updated_at, deleted, rev FROM playlists WHERE user_id = ?1 AND rev > ?2",
    )?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((
        r.get::<_, String>(0)?,
        r.get::<_, String>(1)?,
        r.get::<_, bool>(2)?,
        r.get::<_, Option<String>>(3)?,
        r.get::<_, i64>(4)?,
        r.get::<_, i64>(5)?,
        r.get::<_, bool>(6)?,
        r.get::<_, i64>(7)?,
      ))
    })? {
      let (id, name, hidden, source, created, updated, deleted, rev) = row?;
      let value = (!deleted).then(|| json!({ "name": name, "hidden": hidden, "source_ref": source, "created_at": created, "updated_at": updated }));
      push("playlist", id, value, updated, rev, false);
    }

    let mut st = self.db.prepare(
      "SELECT i.id, i.playlist_id, i.ref, i.position, i.added_at, i.deleted, i.rev, i.move_rev = i.rev FROM playlist_items i
       JOIN playlists p ON p.id = i.playlist_id WHERE p.user_id = ?1 AND i.rev > ?2",
    )?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((
        r.get::<_, String>(0)?,
        r.get::<_, String>(1)?,
        r.get::<_, String>(2)?,
        r.get::<_, f64>(3)?,
        r.get::<_, i64>(4)?,
        r.get::<_, bool>(5)?,
        r.get::<_, i64>(6)?,
        r.get::<_, bool>(7)?,
      ))
    })? {
      let (id, pl, r, pos, at, deleted, rev, moved) = row?;
      push("playlist_item", id, (!deleted).then(|| json!({ "playlist_id": pl, "ref": r, "position": pos, "added_at": at })), at, rev, moved && !deleted);
    }

    let mut st = self.db.prepare("SELECT key, value_json, client_ts, rev FROM settings WHERE user_id = ?1 AND rev > ?2")?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?, r.get::<_, i64>(3)?))
    })? {
      let (key, raw, ts, rev) = row?;
      if setting_syncs(&key) {
        push("setting", key, serde_json::from_str(&raw).ok(), ts, rev, false);
      }
    }

    let mut st = self.db.prepare("SELECT ref, artist, added_at, deleted, rev FROM dislikes WHERE user_id = ?1 AND rev > ?2")?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?, r.get::<_, bool>(3)?, r.get::<_, i64>(4)?))
    })? {
      let (r, artist, at, deleted, rev) = row?;
      push("dislike", r, (!deleted).then(|| json!({ "artist": artist, "added_at": at })), at, rev, false);
    }

    // звук трека (`sound`) — скорость, тон, реверб, эквалайзер; `speed` рядом для старых клиентов;
    // `source` — «Играть из» (ключ сервиса, null — «Авто»); `moods` — свои теги настроения (store/track_moods.rs)
    let mut st = self.db.prepare(
      "SELECT ref, speed, lyrics_offset_ms, sound_json, deleted, rev, source, moods FROM track_prefs WHERE user_id = ?1 AND rev > ?2",
    )?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((
        r.get::<_, String>(0)?,
        r.get::<_, Option<f64>>(1)?,
        r.get::<_, Option<i64>>(2)?,
        r.get::<_, Option<String>>(3)?,
        r.get::<_, bool>(4)?,
        r.get::<_, i64>(5)?,
        r.get::<_, Option<String>>(6)?,
        r.get::<_, Option<String>>(7)?,
      ))
    })? {
      let (r, speed, offset, sound, deleted, rev, source, moods) = row?;
      let sound: Option<Value> = sound.and_then(|j| serde_json::from_str(&j).ok());
      let moods: Option<Value> = moods.and_then(|j| serde_json::from_str(&j).ok());
      let empty = speed.is_none() && offset.is_none() && sound.is_none() && source.is_none() && moods.is_none();
      push(
        "track_pref",
        r,
        (!deleted && !empty)
          .then(|| json!({ "speed": speed, "lyrics_offset_ms": offset, "sound": sound, "source": source, "moods": moods })),
        now_ms(),
        rev,
        false,
      );
    }

    // журнал волны — без features_json (WAVE.md §3а): их можно пересчитать, а весят они больше всего
    let mut st = self.db.prepare(
      "SELECT id, device_id, session_id, ref, artist, mode, source, seed_ref, served_at, reward, listened_ms, ended_at, rev
       FROM wave_events WHERE user_id = ?1 AND rev > ?2",
    )?;
    for row in st.query_map(params![LOCAL_USER, since], |r| {
      Ok((
        r.get::<_, String>(0)?,
        json!({
          "device_id": r.get::<_, String>(1)?, "session_id": r.get::<_, String>(2)?, "ref": r.get::<_, String>(3)?,
          "artist": r.get::<_, String>(4)?, "mode": r.get::<_, String>(5)?, "source": r.get::<_, String>(6)?,
          "seed_ref": r.get::<_, Option<String>>(7)?, "served_at": r.get::<_, i64>(8)?, "reward": r.get::<_, Option<f64>>(9)?,
          "listened_ms": r.get::<_, Option<i64>>(10)?, "ended_at": r.get::<_, Option<i64>>(11)?,
        }),
        r.get::<_, i64>(8)?,
        r.get::<_, i64>(12)?,
      ))
    })? {
      let (id, value, at, rev) = row?;
      push("wave_event", id, Some(value), at, rev, false);
    }

    // карточка трека — с лайком и элементом плейлиста: на другом устройстве её может не быть в кэше
    let refs: Vec<String> = ops
      .iter()
      .filter_map(|o| match (o.kind.as_str(), &o.value) {
        ("like", Some(_)) => Some(o.key.clone()),
        ("playlist_item", Some(v)) => v["ref"].as_str().map(str::to_owned),
        _ => None,
      })
      .collect();
    if !refs.is_empty() {
      let cards: std::collections::HashMap<String, Value> = self
        .tracks(&refs)?
        .into_iter()
        // карточка без названия (заглушка) на сервер не идёт: элемент уходит без неё
        .filter(|t| !t.title.trim().is_empty())
        .filter_map(|t| serde_json::to_value(&t).ok().map(|v| (t.ref_.clone(), v)))
        .collect();
      for o in ops.iter_mut() {
        let r = match (o.kind.as_str(), &o.value) {
          ("like", Some(_)) => o.key.clone(),
          ("playlist_item", Some(v)) => v["ref"].as_str().unwrap_or_default().to_owned(),
          _ => continue,
        };
        if let (Some(card), Some(v)) = (cards.get(&r), o.value.as_mut()) {
          v["track"] = card.clone();
        }
      }
    }

    ops.sort_by_key(|o| o.rev);
    // режем по границе rev: операции с одним rev (порция волны) уходят вместе
    let mut upto = ops.last().map(|o| o.rev).unwrap_or(since);
    if ops.len() > limit {
      let cut = ops[limit].rev;
      if ops[0].rev == cut {
        // первая группа одного rev больше лимита — берём её целиком, иначе отправка встанет навсегда
        ops.retain(|o| o.rev == cut);
        upto = cut;
      } else {
        ops.retain(|o| o.rev < cut);
        upto = cut - 1;
      }
    }
    Ok(PushPlan { ops, upto })
  }

  /// С кем синхронизируемся: `server` (сервер Sonar) или `lan` (ПК сам себе хаб по Wi‑Fi, `store/hub.rs`).
  /// Сменился — курсоры обнуляются: новой стороне нужна вся история, а не хвост после чужого `rev`.
  /// Строки с `rev = 0` (пришедшие и наше же эхо от прежней стороны) получают свежий `rev` — иначе сброс
  /// `pushed_rev` их не поднимет и новая сторона их не увидит. Повтор безопасен: сторона узнаёт значение.
  pub fn sync_target(&mut self, target: &str) -> Result<()> {
    if self.state("sync_target")?.as_deref() == Some(target) {
      return Ok(());
    }
    let tx = self.db.transaction()?;
    tx.execute("UPDATE playlist_items SET move_rev=0 WHERE move_rev<>0", [])?;
    for table in SYNCED_TABLES {
      let ids: Vec<i64> =
        tx.prepare(&format!("SELECT rowid FROM {table} WHERE rev = 0 ORDER BY rowid"))?.query_map([], |r| r.get(0))?.collect::<Result<_, _>>()?;
      for id in ids {
        let rev: i64 = tx.query_row("UPDATE sync_rev SET value = value + 1 WHERE id = 1 RETURNING value", [], |r| r.get(0))?;
        tx.execute(&format!("UPDATE {table} SET rev = ?1 WHERE rowid = ?2"), params![rev, id])?;
      }
    }
    tx.commit()?;
    self.set_state("pushed_rev", "0")?;
    self.set_state("pulled_rev", "0")?;
    self.set_pending_blobs(&[])?; // докачка прежней стороны здесь не нужна
    self.set_state("sync_target", target)
  }

  /// Сервер принял отправку — всё до `upto` отправлено.
  pub fn mark_pushed(&self, upto: i64) -> Result<()> {
    if upto > self.pushed_rev()? {
      self.set_state("pushed_rev", &upto.to_string())?;
    }
    Ok(())
  }

  /// Есть ли что отправить — по тем же таблицам и фильтрам, что `pending_ops`. Глобальный `sync_rev` для этого не
  /// годится: его поднимают и строки, которые на сервер не уходят (состояние плеера раз в 30 с, локальные настройки,
  /// умные плейлисты), — «есть что слать» тогда не гасло бы никогда. `sync::background` спрашивает раз в 5 с.
  pub fn has_unpushed(&self) -> Result<bool> {
    let since = self.pushed_rev()?;
    for sql in [
      "SELECT EXISTS(SELECT 1 FROM likes WHERE user_id = ?1 AND rev > ?2)",
      "SELECT EXISTS(SELECT 1 FROM playlists WHERE user_id = ?1 AND rev > ?2)",
      "SELECT EXISTS(SELECT 1 FROM playlist_items i JOIN playlists p ON p.id = i.playlist_id WHERE p.user_id = ?1 AND i.rev > ?2)",
      "SELECT EXISTS(SELECT 1 FROM dislikes WHERE user_id = ?1 AND rev > ?2)",
      "SELECT EXISTS(SELECT 1 FROM track_prefs WHERE user_id = ?1 AND rev > ?2)",
      "SELECT EXISTS(SELECT 1 FROM wave_events WHERE user_id = ?1 AND rev > ?2)",
    ] {
      if self.db.query_row(sql, params![LOCAL_USER, since], |r| r.get::<_, bool>(0))? {
        return Ok(true);
      }
    }
    let mut st = self.db.prepare("SELECT key FROM settings WHERE user_id = ?1 AND rev > ?2")?;
    let keys = st.query_map(params![LOCAL_USER, since], |r| r.get::<_, String>(0))?;
    for key in keys {
      if setting_syncs(&key?) {
        return Ok(true);
      }
    }
    Ok(false)
  }

  /// Есть ли у строки своё неотправленное изменение.
  fn local_pending(&self, sql: &str, key: &str) -> Result<bool> {
    let rev: Option<i64> = self.db.query_row(sql, params![LOCAL_USER, key], |r| r.get(0)).optional()?;
    Ok(rev.is_some_and(|r| r > self.pushed_rev().unwrap_or(0)))
  }

  /// Применить пришедшие изменения; вернёт, сколько применено. Неизвестные типы пропускаются —
  /// сервер новее клиента. Плохая строка (данные, которые база не принимает) — в журнал и мимо: иначе одна такая
  /// строка не пускала бы ревизию вперёд и все следующие плейлисты не применялись бы никогда. Сбой самой базы
  /// (занята, диск, повреждена) — по-прежнему ошибка всего пакета: ревизия не двигается, пакет придёт снова.
  pub fn apply_changes(&mut self, changes: &[Change]) -> Result<usize> {
    // Снимки и курсор фиксируются вместе. Пропущенные строки по-прежнему изолированы ниже.
    // Push обычно завершён до начала pull. Сравниваем с последней полностью
    // дочитанной серией, иначе мгновенно теряется факт локальной правки.
    let pushed = self.state_i64("versions_seen_rev")?.min(self.pushed_rev()?);
    self.db.execute_batch("SAVEPOINT pull_versions")?;
    let result = self.snapshot_conflicts(changes, pushed)
      .and_then(|_| self.apply_changes_with(changes, Self::apply_one));
    if result.is_err() { self.db.execute_batch("ROLLBACK TO pull_versions")?; }
    self.db.execute_batch("RELEASE pull_versions")?;
    result
  }

  pub(crate) fn version_pull_complete(&self, sent: i64) -> Result<()> {
    if sent > self.state_i64("versions_seen_rev")? {
      self.set_state("versions_seen_rev", &sent.to_string())?;
    }
    Ok(())
  }

  fn apply_changes_with(&mut self, changes: &[Change], mut apply: impl FnMut(&mut Self, &Change) -> Result<bool>) -> Result<usize> {
    let mut applied = 0;
    for c in changes {
      // каждая строка — в своём SAVEPOINT: пропущенная или упавшая строка не оставляет полузаписи
      // (например, заглушку «Плейлист» без элементов)
      self.db.execute_batch("SAVEPOINT sync_row")?;
      let result = apply(self, c);
      let close = if result.is_ok() { "RELEASE sync_row" } else { "ROLLBACK TO sync_row; RELEASE sync_row" };
      if let Err(e) = self.db.execute_batch(close) {
        log::warn!("синк: не закрыть SAVEPOINT строки {} {} — {e}", c.kind, c.key);
        result?;
        return Err(e.into());
      }
      match result {
        Ok(true) => applied += 1,
        Ok(false) => {}
        Err(e) if is_bad_row(&e) => log::warn!("синк: строка {} {} пропущена — {e}", c.kind, c.key),
        Err(e) => return Err(e),
      }
    }
    let max = changes.iter().map(|c| c.rev).max().unwrap_or(0);
    if max > self.pulled_rev()? {
      self.set_pulled_rev(max)?;
    }
    Ok(applied)
  }

  fn apply_one(&mut self, c: &Change) -> Result<bool> {
    let v = c.value.as_ref();
    // карточка трека, если приехала, — в кэш (иначе лайк и плейлист на этом устройстве без названий)
    if let Some(t) = v.and_then(|v| v.get("track")) {
      match serde_json::from_value::<crate::providers::Track>(t.clone()) {
        Ok(card) => Self::upsert_tracks_on(&self.db, std::slice::from_ref(&card))?,
        // карточка не разобралась — лайк и элемент всё равно применяются; в журнал только тип и ключ
        Err(_) => log::warn!("синк: карточка трека в {} {} не разобралась", c.kind, c.key),
      }
    }
    let get_i = |k: &str| v.and_then(|v| v[k].as_i64()).unwrap_or_else(now_ms);
    match c.kind.as_str() {
      "like" => {
        // карточку пишем всегда: она лайку не мешает
        if let Some(kind) = super::like_kind(&c.key).filter(|k| *k != "track") {
          if let Some(card) = v.and_then(|v| v.get(kind)).filter(|card| card["ref"].as_str() == Some(c.key.as_str())) {
            self.put_catalog(&c.key, kind, card)?;
          }
        }
        if self.local_pending("SELECT rev FROM likes WHERE user_id = ?1 AND ref = ?2", &c.key)? {
          return Ok(false);
        }
        let Some(kind) = super::like_kind(&c.key) else { return Ok(false) };
        self.db.execute(
          "INSERT INTO likes (user_id, ref, kind, added_at, deleted, rev) VALUES (?1, ?2, ?3, ?4, ?5, 0)
           ON CONFLICT(user_id, ref) DO UPDATE SET added_at = ?4, deleted = ?5, rev = 0",
          params![LOCAL_USER, c.key, kind, get_i("added_at"), v.is_none()],
        )?;
      }
      "playlist" => {
        if self.local_pending("SELECT rev FROM playlists WHERE user_id = ?1 AND id = ?2", &c.key)? {
          return Ok(false);
        }
        match v {
          Some(v) => {
            self.db.execute(
              // участников совместного плейлиста ведёт сервер: приходят всегда целиком, нет соавторов — NULL
              "INSERT INTO playlists (id, user_id, name, hidden, source_ref, created_at, updated_at, collab_json, deleted, rev)
               VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 0, 0)
               ON CONFLICT(id) DO UPDATE SET name = ?3, hidden = ?4, source_ref = ?5, updated_at = ?7, collab_json = ?8,
               deleted = 0, rev = 0",
              params![
                c.key,
                LOCAL_USER,
                v["name"].as_str().unwrap_or("Плейлист"),
                v["hidden"].as_bool().unwrap_or(false),
                v["source_ref"].as_str(),
                get_i("created_at"),
                get_i("updated_at"),
                super::Collab::from_sync(v),
              ],
            )?;
          }
          None => {
            self.db.execute("UPDATE playlists SET deleted = 1, rev = 0 WHERE user_id = ?1 AND id = ?2", params![LOCAL_USER, c.key])?;
          }
        }
      }
      "playlist_item" => {
        let pending: Option<i64> =
          self.db.query_row("SELECT rev FROM playlist_items WHERE id = ?1", [&c.key], |r| r.get(0)).optional()?;
        if pending.is_some_and(|r| r > self.pushed_rev().unwrap_or(0)) {
          return Ok(false);
        }
        match v {
          Some(v) => {
            let pl = v["playlist_id"].as_str().unwrap_or_default();
            // элемент плейлиста, которого здесь ещё нет (порядок pull не гарантирован), — заглушка;
            // сам плейлист придёт своим изменением и перезапишет её
            self.db.execute(
              "INSERT OR IGNORE INTO playlists (id, user_id, name, created_at, updated_at, rev) VALUES (?1, ?2, 'Плейлист', ?3, ?3, 0)",
              params![pl, LOCAL_USER, now_ms()],
            )?;
            self.db.execute(
              "INSERT INTO playlist_items (id, playlist_id, ref, position, added_at, added_by, deleted, rev)
               VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0, 0)
               ON CONFLICT(id) DO UPDATE SET playlist_id = ?2, ref = ?3, position = ?4, added_at = ?5, added_by = ?6, deleted = 0, rev = 0",
              params![
                c.key,
                pl,
                v["ref"].as_str().unwrap_or_default(),
                v["position"].as_f64().unwrap_or(0.0),
                get_i("added_at"),
                v["added_by"].as_str(),
              ],
            )?;
          }
          None => {
            self.db.execute("UPDATE playlist_items SET deleted = 1, rev = 0 WHERE id = ?1", [&c.key])?;
          }
        }
      }
      "setting" => {
        if !setting_syncs(&c.key) {
          return Ok(false);
        }
        let pending = self.local_pending("SELECT rev FROM settings WHERE user_id = ?1 AND key = ?2", &c.key)?;
        let memory = MEMORY_SETTINGS.contains(&c.key.as_str());
        // своё неотправленное значение пришедшим не затирается; память «Новинок» — исключение: она объединяется
        if pending && !memory {
          return Ok(false);
        }
        match v {
          Some(v) => {
            // память «Новинок»: то, что уже видели здесь, не затирается тем, что прислало другое устройство
            let value = if memory {
              let local: Option<String> = self
                .db
                .query_row("SELECT value_json FROM settings WHERE user_id = ?1 AND key = ?2", params![LOCAL_USER, c.key], |r| r.get(0))
                .optional()?;
              merge_memory(v, local.as_deref())
            } else {
              v.clone()
            };
            if pending {
              // запись ещё не ушла на сервер: оставляем её в очереди с новым `rev`, чтобы отправилось объединение
              // (а не то, что успело уйти в уже идущей отправке)
              let rev = self.next_rev()?;
              self.db.execute(
                "UPDATE settings SET value_json = ?3, client_ts = ?4, rev = ?5 WHERE user_id = ?1 AND key = ?2",
                params![LOCAL_USER, c.key, value.to_string(), now_ms(), rev],
              )?;
            } else {
              self.db.execute(
                "INSERT INTO settings (user_id, key, value_json, client_ts, rev) VALUES (?1, ?2, ?3, ?4, 0)
                 ON CONFLICT(user_id, key) DO UPDATE SET value_json = ?3, client_ts = ?4, rev = 0",
                params![LOCAL_USER, c.key, value.to_string(), now_ms()],
              )?;
            }
          }
          None if pending => return Ok(false),
          None => {
            self.db.execute("DELETE FROM settings WHERE user_id = ?1 AND key = ?2", params![LOCAL_USER, c.key])?;
          }
        }
      }
      "dislike" => {
        if self.local_pending("SELECT rev FROM dislikes WHERE user_id = ?1 AND ref = ?2", &c.key)? {
          return Ok(false);
        }
        self.db.execute(
          "INSERT INTO dislikes (user_id, ref, artist, added_at, deleted, rev) VALUES (?1, ?2, ?3, ?4, ?5, 0)
           ON CONFLICT(user_id, ref) DO UPDATE SET added_at = ?4, deleted = ?5, rev = 0",
          params![LOCAL_USER, c.key, v.and_then(|v| v["artist"].as_str()).unwrap_or_default(), get_i("added_at"), v.is_none()],
        )?;
      }
      "track_pref" => {
        if self.local_pending("SELECT rev FROM track_prefs WHERE user_id = ?1 AND ref = ?2", &c.key)? {
          return Ok(false);
        }
        // звук: `sound`, у старых клиентов — из `speed` (store/track_sound.rs)
        let sound = v.and_then(super::TrackSound::from_sync);
        // «Играть из»: неизвестный сервис — «Авто»
        let source = v.and_then(|v| v["source"].as_str()).and_then(crate::services::fallback::pin_of);
        // теги настроения: неизвестные ключи — мимо
        let moods = v.map(|v| super::track_moods::moods_from_sync(&v["moods"])).and_then(|m| super::track_moods::moods_json(&m));
        let before = self.track_source(&c.key)?;
        self.db.execute(
          "INSERT INTO track_prefs (user_id, ref, speed, lyrics_offset_ms, sound_json, deleted, rev, source, moods)
           VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0, ?7, ?8)
           ON CONFLICT(user_id, ref) DO UPDATE SET speed = ?3, lyrics_offset_ms = ?4, sound_json = ?5, deleted = ?6, rev = 0,
             source = ?7, moods = ?8",
          params![
            LOCAL_USER,
            c.key,
            sound.as_ref().map(|s| s.rate),
            v.and_then(|v| v["lyrics_offset_ms"].as_i64()),
            sound.as_ref().map(serde_json::to_string).transpose()?,
            v.is_none(),
            source.map(|s| s.as_str()),
            moods
          ],
        )?;
        // в автокэше лежит звук прежнего сервиса — следующий раз трек играет из нового
        if before != source {
          crate::track_cache::forget(&c.key);
        }
      }
      "wave_event" => {
        let Some(v) = v else { return Ok(false) };
        // старше полугода — уже подрезано локально, не возвращаем
        if get_i("served_at") < now_ms() - super::wave_events::KEEP_DAYS * DAY {
          return Ok(false);
        }
        let s = |k: &str| v[k].as_str().map(str::to_owned);
        // события неизменяемы, кроме исхода: строка с исходом важнее строки без него
        self.db.execute(
          "INSERT INTO wave_events (id, user_id, device_id, session_id, ref, artist, mode, source, seed_ref, served_at,
             reward, listened_ms, ended_at, rev)
           VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, 0)
           ON CONFLICT(id) DO UPDATE SET reward = COALESCE(reward, ?11), listened_ms = COALESCE(listened_ms, ?12),
             ended_at = COALESCE(ended_at, ?13)",
          params![
            c.key,
            LOCAL_USER,
            s("device_id").unwrap_or_default(),
            s("session_id").unwrap_or_default(),
            s("ref").unwrap_or_default(),
            s("artist").unwrap_or_default(),
            s("mode").unwrap_or_else(|| "own".into()),
            s("source").unwrap_or_else(|| "similar".into()),
            s("seed_ref"),
            get_i("served_at"),
            v["reward"].as_f64(),
            v["listened_ms"].as_i64(),
            v["ended_at"].as_i64(),
          ],
        )?;
      }
      _ => return Ok(false),
    }
    Ok(true)
  }

  /// Прослушивания, ещё не отправленные в `POST /plays` (по возрастанию id).
  pub fn plays_to_upload(&self, limit: usize) -> Result<Vec<PlayUpload>> {
    let since = self.state_i64("plays_uploaded_id")?;
    let mut st = self.db.prepare(
      "SELECT id, ref, played_at, listened_ms, context FROM plays WHERE user_id = ?1 AND id > ?2 ORDER BY id LIMIT ?3",
    )?;
    let rows = st.query_map(params![LOCAL_USER, since, limit as i64], |r| {
      Ok(PlayUpload { id: r.get(0)?, ref_: r.get(1)?, played_at: r.get(2)?, listened_ms: r.get(3)?, context: r.get(4)? })
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
  }

  pub fn mark_plays_uploaded(&self, upto_id: i64) -> Result<()> {
    if upto_id > self.state_i64("plays_uploaded_id")? {
      self.set_state("plays_uploaded_id", &upto_id.to_string())?;
    }
    Ok(())
  }
}

#[cfg(test)]
mod unpushed_tests {
  use super::*;

  #[test]
  fn like_is_unpushed_until_marked() {
    let s = Store::memory().unwrap();
    assert!(!s.has_unpushed().unwrap(), "пустая база — отправлять нечего");
    s.set_like("sc:1", true).unwrap();
    assert!(s.has_unpushed().unwrap(), "лайк ждёт отправки");
    let plan = s.pending_ops(500).unwrap();
    s.mark_pushed(plan.upto).unwrap();
    assert!(!s.has_unpushed().unwrap(), "отправили — чисто");
  }

  #[test]
  fn old_album_like_with_card_is_resent_once() {
    let s = Store::memory().unwrap();
    s.put_catalog("scalb:1", "album", &serde_json::json!({ "ref": "scalb:1", "title": "А" })).unwrap();
    s.set_like("scalb:1", true).unwrap();
    s.set_like("sca:2", true).unwrap(); // карточки нет — не трогаем
    let plan = s.pending_ops(500).unwrap();
    s.mark_pushed(plan.upto).unwrap();
    assert!(s.pending_ops(500).unwrap().ops.is_empty());
    // «до правки»: флага ещё нет
    s.db.execute("DELETE FROM sync_state WHERE key = 'like_cards_bumped'", []).unwrap();
    assert_eq!(s.bump_like_cards().unwrap(), 1);
    let ops = s.pending_ops(500).unwrap().ops;
    assert_eq!(ops.len(), 1);
    assert_eq!(ops[0].key, "scalb:1");
    assert_eq!(ops[0].value.as_ref().unwrap()["album"]["title"], "А");
    assert_eq!(s.bump_like_cards().unwrap(), 0, "второй раз ничего");
  }

  #[test]
  fn switching_sync_target_clears_pending_blobs() {
    let mut s = Store::memory().unwrap();
    s.sync_target("server").unwrap();
    s.set_pending_blobs(&[PendingBlob { kind: "setting".into(), key: "profile.avatar".into(), sha: "aa".into(), bytes: 1, rev: 1 }]).unwrap();
    s.sync_target("hub").unwrap();
    assert!(s.pending_blobs().is_empty());
  }

  #[test]
  fn six_hundred_bumped_album_likes_go_out_and_cursor_reaches_the_end() {
    let s = Store::memory().unwrap();
    for i in 0..600 {
      s.put_catalog(&format!("scalb:{i}"), "album", &serde_json::json!({ "ref": format!("scalb:{i}") })).unwrap();
      s.set_like(&format!("scalb:{i}"), true).unwrap();
    }
    let plan = s.pending_ops(500).unwrap();
    s.mark_pushed(plan.upto).unwrap();
    s.db.execute("DELETE FROM sync_state WHERE key = 'like_cards_bumped'", []).unwrap();
    assert_eq!(s.bump_like_cards().unwrap(), 600);
    let revs: std::collections::HashSet<i64> = s.pending_ops(10_000).unwrap().ops.iter().map(|o| o.rev).collect();
    assert_eq!(revs.len(), 600, "у каждой строки свой rev");
    let mut sent = 0;
    for _ in 0..5 {
      let plan = s.pending_ops(500).unwrap();
      if plan.ops.is_empty() {
        break;
      }
      sent += plan.ops.len();
      s.mark_pushed(plan.upto).unwrap();
    }
    assert_eq!(sent, 600);
    assert!(!s.has_unpushed().unwrap());
  }

  #[test]
  fn first_same_rev_group_bigger_than_limit_is_taken_whole() {
    let s = Store::memory().unwrap();
    for i in 0..600 {
      s.set_like(&format!("sc:{i}"), true).unwrap();
    }
    s.db.execute("UPDATE likes SET rev = 99999", []).unwrap();
    let plan = s.pending_ops(500).unwrap();
    assert_eq!((plan.ops.len(), plan.upto), (600, 99999), "не пустой план и не вечный цикл");
    s.mark_pushed(plan.upto).unwrap();
    assert!(!s.has_unpushed().unwrap());
  }

  #[test]
  fn releases_memory_syncs() {
    // что увидел или о чём уже сказал телефон, ПК второй раз не покажет — и наоборот (FIXES Э5в §2)
    assert!(setting_syncs("notify.releases_seen"));
    assert!(setting_syncs("notify.releases_toasted"));
    let s = Store::memory().unwrap();
    s.set_setting("notify.releases_seen", &serde_json::json!(["album:ym:album:1", "ym:1"])).unwrap();
    assert!(s.has_unpushed().unwrap(), "память «Новинок» уходит синком");
  }

  fn setting_change(key: &str, value: Value) -> Change {
    Change { kind: "setting".into(), key: key.into(), value: Some(value), rev: 5 }
  }

  #[test]
  fn old_audio_preferences_do_not_override_the_current_mode_or_sync_back() {
    let mut s = Store::memory().unwrap();
    s.set_setting("audio.quality", &json!("low")).unwrap();
    assert!(!s.has_unpushed().unwrap());
    let batch = [
      setting_change("audio.quality", json!("medium")),
      setting_change("audio.yt_quality", json!("normal")),
      setting_change("audio.blend_timing", json!("startBefore")),
      setting_change("audio.blend", json!(true)),
      setting_change("audio.blend_type", json!("filter")),
    ];
    assert_eq!(s.apply_changes(&batch).unwrap(), 2);
    assert_eq!(s.setting("audio.quality").unwrap(), Some(json!("low")));
    assert_eq!(s.setting("audio.yt_quality").unwrap(), None);
    assert_eq!(s.setting("audio.blend_timing").unwrap(), None);
    assert_eq!(s.setting("audio.blend").unwrap(), Some(json!(true)));
    assert_eq!(s.setting("audio.blend_type").unwrap(), Some(json!("filter")));
  }

  #[test]
  fn incoming_releases_memory_is_merged_with_local() {
    let mut s = Store::memory().unwrap();
    s.set_setting("notify.releases_seen", &json!(["b", "c", "x"])).unwrap();
    let plan = s.pending_ops(500).unwrap();
    s.mark_pushed(plan.upto).unwrap();
    // пришедшие первыми, потом локальные, которых нет; повторы и не-строки выпадают
    s.apply_changes(&[setting_change("notify.releases_seen", json!(["a", "b", 7, "c", "a"]))]).unwrap();
    assert_eq!(s.setting("notify.releases_seen").unwrap().unwrap(), json!(["a", "b", "c", "x"]));
    // второй раз то же самое — ничего не меняется
    s.apply_changes(&[setting_change("notify.releases_seen", json!(["a", "b", "c"]))]).unwrap();
    assert_eq!(s.setting("notify.releases_seen").unwrap().unwrap(), json!(["a", "b", "c", "x"]));
    assert!(!s.has_unpushed().unwrap(), "слияние само ничего не отправляет");
  }

  #[test]
  fn incoming_releases_memory_is_merged_even_while_local_is_unsent() {
    let mut s = Store::memory().unwrap();
    // своя запись ещё не ушла на сервер, а с сервера уже пришла чужая: объединение, и оно уходит дальше
    s.set_setting("notify.releases_seen", &json!(["b", "x"])).unwrap();
    assert_eq!(s.apply_changes(&[setting_change("notify.releases_seen", json!(["a", "b"]))]).unwrap(), 1);
    assert_eq!(s.setting("notify.releases_seen").unwrap().unwrap(), json!(["a", "b", "x"]));
    assert!(s.has_unpushed().unwrap(), "запись осталась в очереди отправки");
    let plan = s.pending_ops(500).unwrap();
    let op = plan.ops.iter().find(|o| o.key == "notify.releases_seen").expect("запись в отправке");
    assert_eq!(op.value, Some(json!(["a", "b", "x"])), "на сервер уходит объединение");
    s.mark_pushed(plan.upto).unwrap();
    assert!(!s.has_unpushed().unwrap());
  }

  #[test]
  fn unsent_local_value_of_other_settings_still_wins() {
    let mut s = Store::memory().unwrap();
    s.set_setting("notify.other_list", &json!(["x"])).unwrap();
    assert_eq!(s.apply_changes(&[setting_change("notify.other_list", json!(["y"]))]).unwrap(), 0);
    assert_eq!(s.setting("notify.other_list").unwrap().unwrap(), json!(["x"]));
  }

  #[test]
  fn incoming_releases_toasted_without_local_is_taken_and_capped() {
    let mut s = Store::memory().unwrap();
    let many: Vec<String> = (0..350).map(|i| format!("r{i}")).collect();
    s.apply_changes(&[setting_change("notify.releases_toasted", json!(many))]).unwrap();
    let got = s.setting("notify.releases_toasted").unwrap().unwrap();
    let got = got.as_array().unwrap();
    assert_eq!(got.len(), 300, "не длиннее 300");
    assert_eq!(got[0], "r50", "выпадают самые старые");
    assert_eq!(got[299], "r349");
  }

  #[test]
  fn other_settings_are_still_replaced_not_merged() {
    let mut s = Store::memory().unwrap();
    s.set_setting("notify.other_list", &json!(["x"])).unwrap();
    let plan = s.pending_ops(500).unwrap();
    s.mark_pushed(plan.upto).unwrap();
    s.apply_changes(&[setting_change("notify.other_list", json!(["y"]))]).unwrap();
    assert_eq!(s.setting("notify.other_list").unwrap().unwrap(), json!(["y"]));
  }

  #[test]
  fn merge_memory_keeps_incoming_when_it_is_not_a_list() {
    assert_eq!(merge_memory(&json!("oops"), Some(r#"["a"]"#)), json!("oops"));
    assert_eq!(merge_memory(&json!(["a"]), Some("не json")), json!(["a"]));
  }

  #[test]
  fn local_only_writes_are_not_unpushed() {
    let s = Store::memory().unwrap();
    s.set_setting("player.volume", &serde_json::json!(0.4)).unwrap();
    assert!(!setting_syncs("player.volume"), "громкость — локальная настройка");
    assert!(!setting_syncs("player.queue_extra"), "порядок очереди — локальный");
    s.set_setting("player.surface_material", &json!("glass")).unwrap();
    s.set_setting("player.surface_opacity", &json!(35)).unwrap();
    assert!(!setting_syncs("player.surface_material") && !setting_syncs("player.surface_opacity"));
    assert!(!setting_syncs("audio.headphones") && !setting_syncs("audio.headphones_on"), "наушники у каждого устройства свои");
    assert!(!setting_syncs("onboarding.done") && !setting_syncs("onboarding.tips"), "первый запуск — у каждого устройства свой");
    assert!(!s.has_unpushed().unwrap(), "локальная настройка на сервер не уходит — слать нечего");
    // состояние плеера пишется раз в 30 с, пока играет, и тоже поднимает общий счётчик — это не повод для обмена
    let st = crate::store::PlayerState {
      device_id: None,
      ref_: Some("sc:1".into()),
      context: None,
      is_playing: true,
      position_ms: 1000,
      queue: vec!["sc:1".into()],
      queue_index: Some(0),
      shuffle: false,
      repeat: "off".into(),
      client_ts: 0,
    };
    s.save_player_state(&st).unwrap();
    assert!(!s.has_unpushed().unwrap(), "состояние плеера синком не отправляется");
  }
}

#[cfg(test)]
mod like_card_tests {
  use super::*;

  const FIXTURE: &str = include_str!("../../../src/lib/like-sync.fixture.json");

  fn changes(rows: &Value) -> Vec<Change> {
    rows
      .as_array()
      .unwrap()
      .iter()
      .enumerate()
      .map(|(i, r)| Change {
        kind: r["type"].as_str().unwrap().into(),
        key: r["key"].as_str().unwrap().into(),
        value: (!r["value"].is_null()).then(|| r["value"].clone()),
        rev: i as i64 + 1,
      })
      .collect()
  }

  #[test]
  fn album_like_goes_out_with_card() {
    let s = Store::memory().unwrap();
    s.put_catalog("ymalb:9", "album", &json!({ "ref": "ymalb:9", "title": "Come Over" })).unwrap();
    s.set_like("ymalb:9", true).unwrap();
    s.set_like("yma:5", true).unwrap(); // карточки нет — уходит без поля
    let plan = s.pending_ops(500).unwrap();
    let album = plan.ops.iter().find(|o| o.key == "ymalb:9").unwrap();
    assert_eq!(album.value.as_ref().unwrap()["album"]["title"], "Come Over");
    let artist = plan.ops.iter().find(|o| o.key == "yma:5").unwrap();
    assert!(artist.value.as_ref().unwrap().get("artist").is_none());
  }

  #[test]
  fn fixture_rows_fill_library_and_removal_clears_it() {
    let f: Value = serde_json::from_str(FIXTURE).unwrap();
    let mut s = Store::memory().unwrap();
    let rows = changes(&f["rows"]);
    s.apply_changes(&rows).unwrap();
    assert_eq!(s.liked_catalog("album").unwrap()[0]["title"], "Come Over");
    let artists = s.liked_catalog("artist").unwrap();
    assert!(artists.iter().any(|a| a["name"] == "Gentle Bones"));
    // повтор той же строки не дублирует
    s.apply_changes(&rows).unwrap();
    assert_eq!(s.liked_catalog("album").unwrap().len(), 1);
    assert_eq!(s.liked_catalog("artist").unwrap().len(), 1);
    // снятие лайка
    let removed = changes(&json!([f["removed"].clone()]));
    s.apply_changes(&removed).unwrap();
    assert!(s.liked_catalog("album").unwrap().is_empty());
  }
}

#[cfg(test)]
mod app_open_tests {
  use super::*;

  #[test]
  fn opens_pile_up_and_leave_after_send() {
    let s = Store::memory().unwrap();
    let now = 1_795_000_000_000;
    s.note_app_open(now).unwrap();
    s.note_app_open(now + 60_000).unwrap(); // через минуту — та же отметка
    assert_eq!(s.app_opens(now + 60_000), vec![now]);
    let later = now + crate::app_open::EVERY_MS;
    s.note_app_open(later).unwrap();
    s.drop_app_opens(&[now]).unwrap();
    assert_eq!(s.app_opens(later), vec![later], "ушедшие убраны, новые остались");
    s.clear_app_opens().unwrap();
    assert!(s.app_opens(later).is_empty());
  }
}

#[cfg(test)]
mod playlist_apply_tests {
  use super::*;
  use serde_json::json;

  fn change(kind: &str, key: &str, value: Option<Value>, rev: i64) -> Change {
    Change { kind: kind.into(), key: key.into(), value, rev }
  }

  fn playlist(id: &str, rev: i64) -> Change {
    change("playlist", id, Some(json!({ "name": "Из очереди", "created_at": 1, "updated_at": 1 })), rev)
  }

  fn item(id: &str, pl: &str, r: &str, pos: f64, rev: i64) -> Change {
    change("playlist_item", id, Some(json!({ "playlist_id": pl, "ref": r, "position": pos, "added_at": 1 })), rev)
  }

  /// Триггер «базе не нравится строка с этим ref» — настоящее нарушение ограничения, как от битых данных.
  fn reject_ref(s: &Store, r: &str) {
    s.db
      .execute_batch(&format!(
        "CREATE TRIGGER bad_item BEFORE INSERT ON playlist_items WHEN NEW.ref = '{r}' BEGIN SELECT RAISE(ABORT, 'bad'); END;"
      ))
      .unwrap();
  }

  #[test]
  fn bad_row_is_skipped_and_the_rest_applies_and_revision_moves() {
    let mut s = Store::memory().unwrap();
    reject_ref(&s, "sc:bad");
    let batch = [item("i0", "pl", "sc:bad", 0.0, 1), playlist("pl", 2), item("i1", "pl", "sc:1", 1.0, 3)];

    let applied = s.apply_changes(&batch).unwrap();

    assert_eq!(applied, 2, "битая строка не посчитана");
    assert_eq!(s.pulled_rev().unwrap(), 3);
    let p = s.playlist("pl").unwrap().unwrap();
    assert_eq!(p.name, "Из очереди");
    assert_eq!(p.tracks.unwrap().iter().map(|t| t.track.ref_.as_str()).collect::<Vec<_>>(), ["sc:1"]);
  }

  #[test]
  fn database_failure_still_fails_the_batch_and_keeps_revision() {
    let mut s = Store::memory().unwrap();
    s.db.execute_batch("DROP TABLE likes").unwrap();
    let batch = [playlist("pl", 4), change("like", "sc:1", Some(json!({ "added_at": 1 })), 5)];

    assert!(s.apply_changes(&batch).is_err());
    assert_eq!(s.pulled_rev().unwrap(), 0);
    assert!(s.playlist("pl").unwrap().is_none());
  }

  #[test]
  fn bad_row_classification_separates_data_from_database() {
    let s = Store::memory().unwrap();
    reject_ref(&s, "x");
    let constraint: anyhow::Error = s
      .db
      .execute("INSERT INTO playlist_items (id, playlist_id, ref, position, added_at, rev) VALUES ('a', 'p', 'x', 0, 0, 0)", [])
      .unwrap_err()
      .into();
    assert!(is_bad_row(&constraint));
    let missing_table: anyhow::Error = s.db.execute("DELETE FROM nope", []).unwrap_err().into();
    assert!(!is_bad_row(&missing_table));
    assert!(!is_bad_row(&anyhow::anyhow!("что-то другое")));
  }

  #[test]
  fn skipped_row_leaves_no_half_written_placeholder_playlist() {
    let mut s = Store::memory().unwrap();
    reject_ref(&s, "sc:bad");
    let batch = [item("i0", "pl_bad", "sc:bad", 0.0, 1), item("i1", "pl_ok", "sc:1", 0.0, 2)];

    assert_eq!(s.apply_changes(&batch).unwrap(), 1);

    let count = |id: &str| -> i64 { s.db.query_row("SELECT COUNT(*) FROM playlists WHERE id = ?1", [id], |r| r.get(0)).unwrap() };
    assert_eq!(count("pl_bad"), 0, "заглушка «Плейлист» от пропущенной строки откатилась");
    assert_eq!(count("pl_ok"), 1);
  }

  #[test]
  fn read_failure_of_own_database_fails_the_batch() {
    let mut s = Store::memory().unwrap();
    let batch = [playlist("pl", 4)];
    let read_failure = |_: &mut Store, _: &Change| -> Result<bool> {
      Err(rusqlite::Error::InvalidColumnType(0, "x".into(), rusqlite::types::Type::Null).into())
    };

    assert!(s.apply_changes_with(&batch, read_failure).is_err());
    assert_eq!(s.pulled_rev().unwrap(), 0, "ревизия не сдвинулась");
    let conversion: anyhow::Error =
      rusqlite::Error::FromSqlConversionFailure(0, rusqlite::types::Type::Text, "x".into()).into();
    assert!(!is_bad_row(&conversion));
  }

  #[test]
  fn card_without_title_is_not_attached_to_outgoing_ops() {
    let mut s = Store::memory().unwrap();
    let mut stub = crate::providers::Track {
      ref_: "sc:1".into(),
      title: String::new(),
      artist: String::new(),
      artists: vec![],
      album: None,
      duration_ms: 0,
      cover_url: None,
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    };
    s.upsert_tracks(&[stub.clone()]).unwrap();
    s.set_like("sc:1", true).unwrap();
    assert!(s.pending_ops(100).unwrap().ops[0].value.as_ref().unwrap().get("track").is_none(), "пустое название — без карточки");
    stub.title = "Имя".into();
    s.upsert_tracks(&[stub]).unwrap();
    assert!(s.pending_ops(100).unwrap().ops[0].value.as_ref().unwrap().get("track").is_some());
  }

  #[test]
  fn playlist_item_without_card_keeps_place_and_order() {
    let mut s = Store::memory().unwrap();
    let card = crate::providers::Track {
      ref_: "sc:2".into(),
      title: "Второй".into(),
      artist: "a".into(),
      artists: vec![],
      album: None,
      duration_ms: 1000,
      cover_url: None,
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    };
    s.upsert_tracks(&[card]).unwrap();
    let batch = [
      playlist("pl", 1),
      item("i1", "pl", "sc:1", 0.0, 2),
      item("i2", "pl", "sc:2", 1.0, 3),
      item("i3", "pl", "ym:3", 2.0, 4),
    ];
    s.apply_changes(&batch).unwrap();

    let tracks = s.playlist("pl").unwrap().unwrap().tracks.unwrap();

    assert_eq!(tracks.iter().map(|t| t.track.ref_.as_str()).collect::<Vec<_>>(), ["sc:1", "sc:2", "ym:3"]);
    assert_eq!(tracks.iter().map(|t| t.item_id.as_str()).collect::<Vec<_>>(), ["i1", "i2", "i3"]);
    assert_eq!(tracks[0].track.title, "", "карточки нет — заглушка");
    assert_eq!(tracks[1].track.title, "Второй");
  }

  #[test]
  fn new_set_copy_sends_explicit_repetitions_and_keeps_original_keys() {
    let mut s = Store::memory().unwrap();
    let mut numbers = std::collections::HashMap::new();
    let _ = crate::store::initial_item_id("pl_1", "sc:1", &mut numbers);
    assert_eq!(crate::store::initial_item_id("pl_1", "sc:1", &mut numbers), "pi_3b27cfa0e90d7434_r2");
    let refs = ["sc:1", "sc:2", "sc:1", "sc:1"].map(String::from);
    let id = s.create_playlist("Сет", &refs, None).unwrap();
    let rows = s.playlist(&id).unwrap().unwrap().tracks.unwrap();
    let mut hash = 0xcbf29ce484222325u64;
    for byte in format!("{id}|sc:1").bytes() {
      hash = (hash ^ u64::from(byte)).wrapping_mul(0x100000001b3);
    }
    assert_eq!(rows.len(), 4);
    assert_ne!(rows[0].item_id, rows[2].item_id);
    assert_eq!(rows[2].item_id, format!("pi_{hash:x}_r2"));
    assert_eq!(rows[3].item_id, format!("pi_{hash:x}_r3"));
    let pending = s.pending_ops(100).unwrap();
    for row in rows {
      assert!(pending.ops.iter().any(|op| op.kind == "playlist_item" && op.key == row.item_id));
    }
  }

  #[test]
  fn repeated_mobile_set_entries_survive_replay_and_exact_deletion() {
    let mut s = Store::memory().unwrap();
    // Ключи двух телефонов для pl_1 и sc:1, sc:2. Повтор может прийти до исходной записи.
    let a = "pi_3b27cfa0e90d7434";
    let b = "pi_3b27d2a0e90d794d";
    let copy = "pi_3b27cfa0e90d7434_r2";
    let batch = [
      item(copy, "pl_1", "sc:1", 2.0, 1),
      playlist("pl_1", 2),
      item(b, "pl_1", "sc:2", 1.0, 3),
      item(a, "pl_1", "sc:1", 0.0, 4),
    ];
    for _ in 0..2 {
      s.apply_changes(&batch).unwrap();
      let rows = s.playlist("pl_1").unwrap().unwrap().tracks.unwrap();
      assert_eq!(rows.iter().map(|t| t.item_id.as_str()).collect::<Vec<_>>(), [a, b, copy]);
      assert_eq!(rows.iter().map(|t| t.track.ref_.as_str()).collect::<Vec<_>>(), ["sc:1", "sc:2", "sc:1"]);
    }
    s.apply_changes(&[change("playlist_item", a, None, 5)]).unwrap();
    let rows = s.playlist("pl_1").unwrap().unwrap().tracks.unwrap();
    assert_eq!(rows.iter().map(|t| t.item_id.as_str()).collect::<Vec<_>>(), [b, copy]);
  }

  #[test]
  fn q18_free_boundary_after_reconnect() {
    let Some(folder) = std::env::var_os("SONAR_Q18_DIR").map(std::path::PathBuf::from) else { return };
    let dir = crate::local::fixtures::temp_dir("q18-pc");
    let path = dir.join("library.db");
    for phase in ["before", "after"] {
      let read = |name| std::fs::read(folder.join(format!("{phase}-{name}.json"))).unwrap();
      let changes: Vec<Change> = serde_json::from_slice(&read("rows")).unwrap();
      let expected: Vec<String> = serde_json::from_slice(&read("ids")).unwrap();
      Store::open(&path).unwrap().apply_changes(&changes).unwrap();
      let pc = Store::open(&path).unwrap();
      let rows = pc.playlist("pl_1").unwrap().unwrap().tracks.unwrap();
      assert_eq!(rows.len(), expected.len());
      for (row, id) in rows.iter().zip(&expected) {
        assert_eq!(&row.item_id, id);
      }
      assert!(!pc.has_unpushed().unwrap());
      let actual: Vec<_> = rows.iter().map(|row| &row.item_id).collect();
      std::fs::write(folder.join(format!("{phase}-pc.json")), serde_json::to_vec(&actual).unwrap()).unwrap();
    }
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn trial15_reorder_survives_restart_and_exchange() {
    let original: Vec<Change> = serde_json::from_str(include_str!("../../../../docs/fixtures/trial15.json")).unwrap();
    let folder = std::env::var_os("SONAR_TRIAL15_DIR").map(std::path::PathBuf::from);
    let answers: Vec<Vec<Change>> = folder.as_ref().map(|dir| dir.join("answers.json")).filter(|p| p.exists())
      .map(|p| serde_json::from_slice(&std::fs::read(p).unwrap()).unwrap()).unwrap_or_else(|| vec![vec![]]);
    assert!(!answers.is_empty());
    for answer in answers {
      let dir = crate::local::fixtures::temp_dir("trial15-pc");
      let path = dir.join("library.db");
      let mut pc = Store::open(&path).unwrap();
      let id = "pl_1";
      pc.apply_changes(&original).unwrap();
      pc.reorder_playlist(id, &[original[3].key.clone(), original[2].key.clone(), original[1].key.clone()]).unwrap();
      let plan = pc.pending_ops(100).unwrap();
      let items: Vec<_> = plan.ops.iter().filter(|o| o.kind == "playlist_item").collect();
      assert_eq!(items.len(), 2);
      assert!(items.iter().all(|o| o.move_only));
      drop(pc);
      let mut pc = Store::open(&path).unwrap();
      assert_eq!(pc.pending_ops(100).unwrap().ops, plan.ops);
      if let Some(dir) = &folder {
        std::fs::write(dir.join("pc.json"), serde_json::to_vec(&plan.ops).unwrap()).unwrap();
      }
      if !answer.is_empty() {
        pc.mark_pushed(plan.upto).unwrap();
        pc.apply_changes(&answer).unwrap();
        drop(pc);
        pc = Store::open(&path).unwrap();
        let rows = pc.playlist(id).unwrap().unwrap().tracks.unwrap();
        assert_eq!(rows.iter().map(|r| r.track.ref_.as_str()).collect::<Vec<_>>(), ["sc:1", "sc:2", "sc:3"]);
        assert_eq!(rows[0].item_id, original[3].key);
        assert!(!pc.has_unpushed().unwrap());
      }
      drop(pc);
      std::fs::remove_dir_all(dir).unwrap();
    }
  }

  #[test]
  fn offline_reorder_cannot_revive_a_deleted_occurrence() {
    let mut pc = Store::memory().unwrap();
    let mut hub = Store::memory().unwrap();
    let id = "pl_1";
    let a = "pi_3b27cfa0e90d7434";
    let b = "pi_3b27d2a0e90d794d";
    let copy = "pi_3b27cfa0e90d7434_r2";
    pc.apply_changes(&[
      playlist(id, 1), item(a, id, "sc:1", 0.0, 2), item(b, id, "sc:2", 1.0, 3),
      item(copy, id, "sc:1", 2.0, 4),
    ]).unwrap();
    pc.reorder_playlist(id, &[b.into(), a.into(), copy.into()]).unwrap();
    let first = pc.pending_ops(100).unwrap();
    let changed = first.ops.iter().filter(|o| o.kind == "playlist_item").collect::<Vec<_>>();
    assert_eq!(changed.len(), 2);
    assert!(changed.iter().all(|o| o.move_only && o.key != copy));
    pc.reorder_playlist(id, &[copy.into(), b.into(), a.into()]).unwrap();
    let plan = pc.pending_ops(100).unwrap();
    assert!(plan.ops.iter().filter(|o| o.kind == "playlist_item").all(|o| o.move_only));
    let removed: Op = serde_json::from_value(json!({
      "op_id":"phone:1","type":"playlist_item","key":a,"value":null,"client_ts":4
    })).unwrap();
    let (cursor, _) = hub.hub_push(&[removed]).unwrap();
    let (last, _) = hub.hub_push(&plan.ops).unwrap();
    assert_eq!(hub.hub_push(&plan.ops).unwrap().0, last);
    pc.mark_pushed(plan.upto).unwrap();
    let answer = hub.hub_pull(cursor, 65536).unwrap();
    assert!(answer.changes.iter().any(|c| c.key == a && c.value.is_none()));
    pc.apply_changes(&answer.changes).unwrap();
    let rows = pc.playlist(id).unwrap().unwrap().tracks.unwrap();
    assert_eq!(rows.iter().map(|r| r.item_id.as_str()).collect::<Vec<_>>(), [copy, b]);
    pc.add_to_playlist(id, &["sc:9".into()], false).unwrap();
    let added = pc.playlist(id).unwrap().unwrap().tracks.unwrap().last().unwrap().item_id.clone();
    pc.reorder_playlist(id, &[added.clone(), b.into(), copy.into()]).unwrap();
    let pending = pc.pending_ops(100).unwrap();
    let insert = pending.ops.iter().find(|x| x.key == added).unwrap();
    assert!(serde_json::to_value(insert).unwrap().get("move_only").is_none());
    pc.sync_target("different").unwrap();
    assert!(pc.pending_ops(100).unwrap().ops.iter().all(|o| !o.move_only));
  }

  #[test]
  fn applying_the_same_batch_twice_makes_no_duplicates() {
    let mut s = Store::memory().unwrap();
    let batch = [playlist("pl", 1), item("i1", "pl", "sc:1", 0.0, 2), item("i2", "pl", "sc:2", 1.0, 3)];

    s.apply_changes(&batch).unwrap();
    s.apply_changes(&batch).unwrap();

    assert_eq!(s.playlists().unwrap().len(), 1);
    let ids: Vec<String> = s.playlist("pl").unwrap().unwrap().tracks.unwrap().into_iter().map(|t| t.item_id).collect();
    assert_eq!(ids, ["i1", "i2"]);
  }
}


#[cfg(test)]
mod library_files {
  use super::*;
  #[test]
  fn owner_is_installed_only_after_success_and_guest_isolated_even_on_disk_error() {
    let dir = std::env::temp_dir().join(new_id("sonar-guest"));
    std::fs::create_dir(&dir).unwrap();
    let mut db = Store::open(&dir.join("sonar.db")).unwrap();
    let installation = db.installation_id().unwrap();
    let a = "a".repeat(64);
    let b = "b".repeat(64);
    assert!(db.install_library("../unknown", || panic!()).is_err());
    assert!(db.install_library(&b, || anyhow::bail!("cancelled")).is_err());
    assert!(db.primary_library_active() && db.sync_owner_matches(&a).unwrap());
    db.install_library(&a, || Ok(())).unwrap();
    db.set_setting("sync.server", &json!("https://example.invalid/api")).unwrap();
    db.set_setting(crate::offline::KEY, &json!(true)).unwrap();
    db.set_like("sc:1", true).unwrap();
    let block = dir.join("libraries");
    std::fs::write(&block, b"occupied").unwrap();
    assert!(db.install_library(&b, || panic!()).is_err());
    assert_eq!(db.likes("track").unwrap().len(), 1);
    assert!(db.select_or_isolate(None).is_err());
    assert!(db.likes("track").unwrap().is_empty());
    assert!(db.set_like("sc:2", true).is_err());
    assert!(!db.sync_owner_matches(&a).unwrap());
    std::fs::remove_file(block).unwrap();
    db.select_or_isolate(None).unwrap();
    assert!(!db.primary_library_active());
    assert_eq!(db.installation_id().unwrap(), installation);
    assert_ne!(db.device_id().unwrap(), installation);
    db.set_like("sc:3", true).unwrap();
    assert_eq!(db.setting(crate::offline::KEY).unwrap(), Some(json!(true)));
    db.set_device_option(crate::offline::KEY, &json!(false)).unwrap();
    db.set_device_option("appearance.scale_window", &json!(125)).unwrap();
    assert_eq!(db.setting("appearance.scale_window").unwrap(), Some(json!(125)));
    assert!(db.install_library(&b, || anyhow::bail!("cancelled")).is_err());
    assert_eq!(db.likes("track").unwrap()[0].0, "sc:3");
    db.install_library(&b, || Ok(())).unwrap();
    assert!(db.likes("track").unwrap().is_empty());
    assert!(!db.primary_library_active());
    assert_eq!(db.installation_id().unwrap(), installation);
    db.install_library(&a, || Ok(())).unwrap();
    assert_eq!(db.installation_id().unwrap(), installation);
    assert!(db.primary_library_active());
    assert_eq!(db.likes("track").unwrap()[0].0, "sc:1");
    drop(db);
    let db = Store::open(&dir.join("sonar.db")).unwrap();
    assert_eq!(db.setting(crate::offline::KEY).unwrap(), Some(json!(false)));
    assert_eq!(db.setting("appearance.scale_window").unwrap(), None);
    drop(db);
    std::fs::remove_dir_all(dir).unwrap();
  }
}
