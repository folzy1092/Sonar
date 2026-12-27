//! Локальная база `%APPDATA%/com.folzy.sonar/sonar.db` — те же таблицы и поля, что в docs/DB.md
//! (кроме чисто серверных: сессии, Telegram, ключи API), чтобы потом перенести на сервер без
//! переделок (SPEC §9.3). Пользователь в автономном режиме один — `u_local`.

use crate::providers::Track;
use anyhow::Result;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::path::Path;

mod alias;
mod artist_graph;
mod artist_saved;
mod backfill;
mod blend;
pub mod covers;
mod dupes;
mod hub;
pub(crate) mod import;
pub(crate) mod import_draft;
pub(crate) mod import_history;
pub(crate) mod listening;
pub(crate) mod local_files;
pub mod offline;
#[cfg(test)]
mod migration_recovery;
mod recap;
mod search;
pub(crate) mod set_files;
mod smart;
mod smart_rules;
mod snapshot;
mod stats;
mod sync;
pub(crate) mod versions;
mod system;
mod taste;
mod track_sound;
mod track_moods;
mod track_source;
mod wave;
mod wave_events;
pub use alias::TrackAlias;
pub use blend::BlendRow;
pub use dupes::{DupeList, Removed};
pub use local_files::LocalFile;
pub use offline::{KIND_CACHE as OFFLINE_KIND_CACHE, KIND_PINNED as OFFLINE_KIND_PINNED};
pub use recap::{Recap, RecapPeriods, RecapSpan};
pub use stats::Stats;
pub use taste::TasteSources;
pub use sync::{Change, Op, PendingBlob, PlayUpload};
#[cfg(test)]
pub use sync::MASS_DELETE_WINDOW_MS;
pub use search::SearchEntry;
pub use smart::{SmartPlaylist, SmartPreview};
pub use smart_rules::Rules as SmartRules;
pub use snapshot::SnapshotLoad;
pub use track_moods::{mood_fits, MOOD_KEYS};
pub use track_sound::TrackSound;
pub use wave::Taste;
pub use wave_events::{ServedEvent, WaveStats};

pub const LOCAL_USER: &str = "u_local";

/// Миграции по порядку; номер = `PRAGMA user_version`.
const MIGRATIONS: &[&str] = &[r#"
CREATE TABLE users (
  id TEXT PRIMARY KEY, number INTEGER UNIQUE NOT NULL, login TEXT UNIQUE NOT NULL COLLATE NOCASE,
  username TEXT UNIQUE NOT NULL COLLATE NOCASE, display_name TEXT NOT NULL, avatar_path TEXT,
  bg_path TEXT, bg_kind TEXT, password_hash TEXT, tg_id INTEGER UNIQUE, tg_username TEXT,
  is_admin INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL
);
CREATE TABLE tracks (
  ref TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, artists_json TEXT, album_json TEXT,
  duration_ms INTEGER NOT NULL, cover_url TEXT, url TEXT, fetched_at INTEGER NOT NULL
);
CREATE TABLE likes (
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, ref TEXT NOT NULL, kind TEXT NOT NULL,
  added_at INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL,
  PRIMARY KEY (user_id, ref)
);
CREATE TABLE playlists (
  id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, name TEXT NOT NULL,
  cover_path TEXT, hidden INTEGER NOT NULL DEFAULT 0, source_ref TEXT, created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL
);
CREATE TABLE playlist_items (
  id TEXT PRIMARY KEY, playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  ref TEXT NOT NULL, position REAL NOT NULL, added_at INTEGER NOT NULL,
  deleted INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL
);
CREATE INDEX playlist_items_pl ON playlist_items(playlist_id, position);
CREATE TABLE settings (
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, key TEXT NOT NULL,
  value_json TEXT NOT NULL, client_ts INTEGER NOT NULL, rev INTEGER NOT NULL, PRIMARY KEY (user_id, key)
);
CREATE TABLE player_state (
  user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, device_id TEXT, ref TEXT, context TEXT,
  is_playing INTEGER NOT NULL DEFAULT 0, position_ms INTEGER NOT NULL DEFAULT 0, queue_json TEXT,
  queue_index INTEGER, shuffle INTEGER NOT NULL DEFAULT 0, repeat TEXT NOT NULL DEFAULT 'off',
  updated_at INTEGER NOT NULL, rev INTEGER NOT NULL
);
CREATE TABLE plays (
  id INTEGER PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, ref TEXT NOT NULL,
  artist TEXT NOT NULL, context TEXT, played_at INTEGER NOT NULL, listened_ms INTEGER NOT NULL,
  scrobbled INTEGER NOT NULL DEFAULT 0, UNIQUE (user_id, ref, played_at)
);
CREATE INDEX plays_user_time ON plays(user_id, played_at);
CREATE TABLE track_prefs (
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, ref TEXT NOT NULL, speed REAL,
  lyrics_offset_ms INTEGER, deleted INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL,
  PRIMARY KEY (user_id, ref)
);
CREATE TABLE lyrics_cache (ref TEXT PRIMARY KEY, json TEXT, source TEXT, fetched_at INTEGER NOT NULL);
CREATE TABLE sync_rev (id INTEGER PRIMARY KEY CHECK (id = 1), value INTEGER NOT NULL);
INSERT INTO sync_rev (id, value) VALUES (1, 0);
INSERT INTO users (id, number, login, username, display_name, created_at)
  VALUES ('u_local', 0, 'local', 'local', 'Я', CAST(strftime('%s','now') AS INTEGER) * 1000);
"#, r#"
CREATE TABLE catalog (ref TEXT PRIMARY KEY, kind TEXT NOT NULL, json TEXT NOT NULL, fetched_at INTEGER NOT NULL);
CREATE INDEX likes_kind ON likes(user_id, kind, deleted, added_at);
"#, r#"
ALTER TABLE track_prefs ADD COLUMN eq_json TEXT;
"#, r#"
ALTER TABLE lyrics_cache ADD COLUMN used_at INTEGER;
UPDATE lyrics_cache SET used_at = fetched_at;
"#, r#"
CREATE TABLE dislikes (
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, ref TEXT NOT NULL, artist TEXT NOT NULL,
  added_at INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL, PRIMARY KEY (user_id, ref)
);
CREATE TABLE skips (
  id INTEGER PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, ref TEXT NOT NULL,
  artist TEXT NOT NULL, played_ms INTEGER NOT NULL, at INTEGER NOT NULL
);
CREATE INDEX skips_user_time ON skips(user_id, at);
"#, r#"
ALTER TABLE tracks ADD COLUMN tags TEXT;
"#, r#"
CREATE TABLE wave_events (
  id INTEGER PRIMARY KEY, user_id TEXT NOT NULL, session_id TEXT NOT NULL, ref TEXT NOT NULL,
  artist TEXT NOT NULL, mode TEXT NOT NULL, source TEXT NOT NULL, seed_ref TEXT, features_json TEXT,
  served_at INTEGER NOT NULL, reward REAL, listened_ms INTEGER, ended_at INTEGER
);
CREATE INDEX wave_events_time ON wave_events(user_id, served_at);
CREATE INDEX wave_events_ref ON wave_events(session_id, ref);
"#, r#"
CREATE TABLE sync_state (key TEXT PRIMARY KEY, value TEXT NOT NULL);
UPDATE sync_rev SET value = value + 1 WHERE id = 1;
CREATE TABLE wave_events_v8 (
  id TEXT PRIMARY KEY NOT NULL DEFAULT ('we_' || lower(hex(randomblob(12)))),
  user_id TEXT NOT NULL, device_id TEXT NOT NULL DEFAULT '', session_id TEXT NOT NULL, ref TEXT NOT NULL,
  artist TEXT NOT NULL, mode TEXT NOT NULL, source TEXT NOT NULL, seed_ref TEXT, features_json TEXT,
  served_at INTEGER NOT NULL, reward REAL, listened_ms INTEGER, ended_at INTEGER, rev INTEGER NOT NULL DEFAULT 0
);
INSERT INTO wave_events_v8 (id, user_id, session_id, ref, artist, mode, source, seed_ref, features_json, served_at,
  reward, listened_ms, ended_at, rev)
  SELECT 'we_' || id || '_' || lower(hex(randomblob(6))), user_id, session_id, ref, artist, mode, source, seed_ref,
    features_json, served_at, reward, listened_ms, ended_at, (SELECT value FROM sync_rev WHERE id = 1)
  FROM wave_events ORDER BY id;
DROP TABLE wave_events;
ALTER TABLE wave_events_v8 RENAME TO wave_events;
CREATE INDEX wave_events_time ON wave_events(user_id, served_at);
CREATE INDEX wave_events_ref ON wave_events(session_id, ref);
"#, r#"
CREATE TABLE search_history (
  id INTEGER PRIMARY KEY, user_id TEXT NOT NULL, kind TEXT NOT NULL, query TEXT NOT NULL DEFAULT '',
  ref TEXT, title TEXT, subtitle TEXT, cover_url TEXT, at INTEGER NOT NULL
);
CREATE INDEX search_history_time ON search_history(user_id, at);
"#, r#"
CREATE TABLE local_files (
  ref TEXT PRIMARY KEY, path TEXT UNIQUE NOT NULL, mtime INTEGER NOT NULL, size INTEGER NOT NULL,
  title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT, duration_ms INTEGER NOT NULL, cover_path TEXT
);
"#, r#"
CREATE TABLE track_alias (
  source_ref TEXT NOT NULL, service TEXT NOT NULL, alias_ref TEXT, found_at INTEGER NOT NULL,
  PRIMARY KEY (source_ref, service)
);
"#, r#"
CREATE TABLE smart_playlists (
  id TEXT PRIMARY KEY, user_id TEXT NOT NULL, name TEXT NOT NULL, rules_json TEXT NOT NULL,
  created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0,
  rev INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX smart_playlists_user ON smart_playlists(user_id, deleted);
"#, r#"
CREATE TABLE artist_follows (
  artist_ref TEXT PRIMARY KEY, follows_json TEXT NOT NULL, fetched_at INTEGER NOT NULL
);
CREATE TABLE artist_phantom_tracks (
  source_ref TEXT NOT NULL, ref TEXT NOT NULL, fetched_at INTEGER NOT NULL, PRIMARY KEY (source_ref, ref)
);
"#, r#"
ALTER TABLE track_prefs ADD COLUMN sound_json TEXT;
"#, r#"
ALTER TABLE playlists ADD COLUMN collab_json TEXT;
ALTER TABLE playlist_items ADD COLUMN added_by TEXT;
"#, r#"
CREATE TABLE offline_tracks (
  ref TEXT PRIMARY KEY, file TEXT NOT NULL, mime TEXT NOT NULL, bytes INTEGER NOT NULL, quality TEXT,
  kind TEXT NOT NULL, added_at INTEGER NOT NULL, last_played INTEGER, meta_json TEXT NOT NULL
);
CREATE INDEX offline_tracks_file ON offline_tracks(file);
"#, r#"
CREATE TABLE blend_analysis (
  ref TEXT PRIMARY KEY, version INTEGER NOT NULL, data_json TEXT NOT NULL, analyzed_at INTEGER NOT NULL
);
CREATE TABLE blend_ratings (
  id INTEGER PRIMARY KEY, from_ref TEXT NOT NULL, to_ref TEXT NOT NULL, kind TEXT NOT NULL,
  score INTEGER NOT NULL, at INTEGER NOT NULL
);
CREATE INDEX blend_ratings_kind ON blend_ratings(kind, at);
"#, r#"
CREATE TABLE hub_rows (
  kind TEXT NOT NULL, key TEXT NOT NULL, value_json TEXT, rev INTEGER NOT NULL, client_ts INTEGER NOT NULL,
  PRIMARY KEY (kind, key)
);
CREATE INDEX hub_rows_rev ON hub_rows(rev);
CREATE TABLE hub_ops (op_id TEXT PRIMARY KEY);
CREATE TABLE hub_peers (device_id TEXT PRIMARY KEY, last_sync INTEGER NOT NULL);
"#, r#"
ALTER TABLE track_prefs ADD COLUMN source TEXT;
"#, r#"
ALTER TABLE lyrics_cache ADD COLUMN translations TEXT;
"#, r#"
ALTER TABLE track_prefs ADD COLUMN moods TEXT;
"#, r#"
CREATE TABLE player_snapshots (
  account TEXT NOT NULL, slot TEXT NOT NULL CHECK (slot IN ('cur', 'prev')), seq INTEGER NOT NULL,
  body TEXT NOT NULL, sha256 TEXT NOT NULL, saved_at INTEGER NOT NULL, PRIMARY KEY (account, slot)
);
CREATE TABLE player_snapshot_meta (account TEXT PRIMARY KEY, attempts INTEGER NOT NULL DEFAULT 0);
"#, r#"
CREATE TABLE import_drafts (
  owner TEXT PRIMARY KEY, link_hash TEXT NOT NULL, draft_id TEXT NOT NULL UNIQUE,
  original TEXT NOT NULL, row_count INTEGER NOT NULL, updated_at INTEGER NOT NULL
);
CREATE TABLE import_draft_steps (
  draft_id TEXT NOT NULL REFERENCES import_drafts(draft_id) ON DELETE CASCADE,
  idx INTEGER NOT NULL, step TEXT NOT NULL, manual TEXT, PRIMARY KEY(draft_id,idx)
);
"#, r#"
CREATE TABLE import_batches (
  id TEXT PRIMARY KEY, owner TEXT NOT NULL, playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  rev INTEGER NOT NULL, created_at INTEGER NOT NULL, created INTEGER NOT NULL
);
CREATE INDEX import_batch_owner ON import_batches(owner, playlist_id, rev);
CREATE TABLE import_entries (
  batch_id TEXT NOT NULL REFERENCES import_batches(id) ON DELETE CASCADE,
  item_id TEXT NOT NULL, ref TEXT NOT NULL, PRIMARY KEY(batch_id,item_id)
);
"#, r#"
ALTER TABLE local_files ADD COLUMN fingerprint TEXT;
CREATE INDEX local_fingerprint ON local_files(fingerprint);
CREATE TABLE local_relinks (
  old_ref TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, selected TEXT
);
"#, r#"
CREATE TABLE playlist_versions (
  id TEXT PRIMARY KEY, playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  kind TEXT NOT NULL, created_at INTEGER NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, body TEXT NOT NULL
);
CREATE INDEX playlist_version_history ON playlist_versions(playlist_id, created_at DESC);
"#, r#"
CREATE TABLE listening_edits (
  play_id INTEGER PRIMARY KEY REFERENCES plays(id) ON DELETE CASCADE,
  listened_ms INTEGER CHECK (listened_ms>=0), excluded INTEGER NOT NULL DEFAULT 0
);
"#, r#"
CREATE VIEW listening_corrected AS
  SELECT p.id,p.user_id,p.ref,p.artist,p.context,p.played_at,COALESCE(e.listened_ms,p.listened_ms) AS listened_ms,
    p.scrobbled,p.listened_ms AS original_ms,COALESCE(e.excluded,0) AS excluded
  FROM plays p LEFT JOIN listening_edits e ON e.play_id=p.id;
CREATE VIEW recommendation_plays AS SELECT * FROM listening_corrected WHERE excluded=0;
"#, r#"
ALTER TABLE tracks ADD COLUMN release_year INTEGER;
"#, r#"
ALTER TABLE playlist_items ADD COLUMN move_rev INTEGER NOT NULL DEFAULT 0;
"#];

pub fn now_ms() -> i64 {
  std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

/// Состояние плеера — `PlayerState` из docs/API.md §5.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct PlayerState {
  pub device_id: Option<String>,
  #[serde(rename = "ref")]
  pub ref_: Option<String>,
  pub context: Option<String>,
  pub is_playing: bool,
  pub position_ms: i64,
  pub queue: Vec<String>,
  pub queue_index: Option<i64>,
  pub shuffle: bool,
  pub repeat: String,
  pub client_ts: i64,
}

/// Одно засчитанное прослушивание (`POST /plays` в API.md §5).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Play {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub artist: String,
  pub context: Option<String>,
  pub played_at: i64,
  pub listened_ms: i64,
}

/// Заглушка для строки списка без карточки в кэше: только `ref`, остальное пустое. Играется по ref (`sc:` / `ym:`);
/// у `yt:` / `sp:` дозаполнения нет, а запасное воспроизведение ищет по названию — их заглушка недоступна.
/// В кэш заглушка не кладётся никогда, а если попала в `upsert_tracks` — пустое название ничего не затирает.
fn stub_track(ref_: &str) -> Track {
  Track {
    ref_: ref_.to_owned(),
    title: String::new(),
    artist: String::new(),
    artists: Vec::new(),
    album: None,
    duration_ms: 0,
    cover_url: None,
    url: None,
    explicit: false,
    available: !(ref_.starts_with("yt:") || ref_.starts_with("sp:")),
    plays: None,
    tags: None,
    release_year: None,
  }
}

/// Трек в списке (Любимые или плейлист): сам трек + id строки и время добавления.
/// В JSON поля трека лежат на верхнем уровне — интерфейс работает с ним как с обычным `Track`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ListTrack {
  pub item_id: String,
  pub added_at: i64,
  /// Кто добавил трек в совместный плейлист (`@username`); в своём плейлисте и Любимых — нет.
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub added_by: Option<String>,
  #[serde(flatten)]
  pub track: Track,
}

/// Плейлист Sonar (`Playlist` в docs/API.md §4). `tracks` — только при открытии плейлиста.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Playlist {
  pub id: String,
  pub name: String,
  pub hidden: bool,
  pub source_ref: Option<String>,
  pub created_at: i64,
  pub updated_at: i64,
  /// Ревизия локального заголовка; текст сохраняет точность i64 в WebView.
  #[serde(default)]
  pub revision: String,
  pub track_count: i64,
  pub duration_ms: i64,
  /// До 4 обложек первых треков — для коллажа.
  pub covers: Vec<String>,
  pub tracks: Option<Vec<ListTrack>>,
  /// Совместный плейлист (docs/API.md §4 «Совместные плейлисты»): владелец и соавторы приходят с сервера.
  /// Обычный плейлист — `owner: null`, `collaborators: []`.
  #[serde(default)]
  pub owner: Option<Member>,
  #[serde(default)]
  pub collaborators: Vec<Member>,
}

/// Участник совместного плейлиста.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Member {
  pub username: String,
  #[serde(default)]
  pub display_name: Option<String>,
  #[serde(default)]
  pub avatar_url: Option<String>,
}

/// Что лежит в `playlists.collab_json`: участники совместного плейлиста.
#[derive(Debug, Default, Serialize, Deserialize)]
pub struct Collab {
  #[serde(default)]
  pub owner: Option<Member>,
  #[serde(default)]
  pub collaborators: Vec<Member>,
}

impl Collab {
  /// Из значения синка: соавторов нет — плейлист обычный, в базу кладём NULL.
  pub fn from_sync(v: &serde_json::Value) -> Option<String> {
    let collab: Collab = serde_json::from_value(v.clone()).ok()?;
    (!collab.collaborators.is_empty()).then(|| serde_json::to_string(&collab).ok()).flatten()
  }
}

/// Вид лайка по префиксу ref (реестр сервисов, и убранные тоже): `sc:`/`ym:` трек,
/// `scalb:`/`ymalb:` альбом, `sca:`/`yma:` артист. Плейлисты и прочее — None.
pub fn like_kind(r: &str) -> Option<&'static str> {
  use crate::providers::registry::{parse_ref, RefKind};
  // убранные сервисы (VK) — тоже: старый лайк должен сниматься и приезжать синком
  match parse_ref(r)?.1 {
    RefKind::Track => Some("track"),
    RefKind::Album => Some("album"),
    RefKind::Artist => Some("artist"),
    RefKind::Playlist => None,
  }
}

/// Первый элемент сохраняет обычный ключ ПК. При создании списка у намеренного
/// повтора тот же префикс, что в PlaylistOrder.itemId на телефонах, и номер от двух.
/// Действующие списки не перенумеровываем, даже если трек удаляли и вернули.
fn initial_item_id<'a>(playlist: &str, track: &'a str, occurrences: &mut std::collections::HashMap<&'a str, usize>) -> String {
  let count = occurrences.entry(track).or_default();
  *count += 1;
  if *count == 1 {
    return new_id("pi");
  }
  let mut hash = 0xcbf29ce484222325u64;
  for byte in playlist.bytes().chain([b'|']).chain(track.bytes()) {
    hash = (hash ^ u64::from(byte)).wrapping_mul(0x100000001b3);
  }
  format!("pi_{hash:x}_r{count}")
}

/// Id вида `pl_<26 символов>`: время в мс + случайная часть, сортируется по времени (как ULID).
pub fn new_id(prefix: &str) -> String {
  use std::hash::{BuildHasher, Hasher};
  const ABC: &[u8] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
  let mut h = std::collections::hash_map::RandomState::new().build_hasher();
  h.write_u128(std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0));
  let rnd = (h.finish() as u128) << 16;
  let v = ((now_ms() as u128) << 80) | (rnd & ((1u128 << 80) - 1));
  let s: String = (0..26).rev().map(|i| ABC[((v >> (i * 5)) & 31) as usize] as char).collect();
  format!("{prefix}_{s}")
}

pub struct Store {
  db: Connection,
  pub(crate) lyrics_jobs: crate::lyrics::cache::Jobs,
  /// Копия настроек рядом с базой (`settings-backup.json`): таблица настроек оказалась пустой —
  /// настройки восстанавливаются из неё (жалоба владельца 2026-11-16: «после обновления слетели»).
  backup: Option<std::path::PathBuf>,
  /// У дополнительной базы — путь к исходной и её первая подтверждённая область.
  /// Файл исходной базы остаётся на месте даже после входа на другом сервере.
  primary_library: Option<(std::path::PathBuf, String)>,
}

impl Store {
  /// Профиль v2 работает с отдельной таблицей, не с обычным writer/sync.
  pub(crate) fn settings_profile_database(&mut self) -> std::result::Result<&mut Connection, crate::settings_profile_v2_codec::ProfileError> {
    crate::settings_profile_v2_overlay::init(&self.db)?;
    Ok(&mut self.db)
  }

  pub fn open(path: &Path) -> Result<Self> {
    let mut store = Self::init(Connection::open(path)?)?;
    store.backup = Some(path.with_file_name("settings-backup.json"));
    match store.restore_settings_if_empty() {
      Ok(n) if n > 0 => log::warn!("настройки были пустыми — восстановлено из копии: {n}"),
      Ok(_) => store.backup_settings(),
      Err(e) => log::warn!("копия настроек не читается: {e}"),
    }
    Ok(store)
  }

  #[cfg(test)]
  pub fn memory() -> Result<Self> {
    Self::init(Connection::open_in_memory()?)
  }

  fn init(db: Connection) -> Result<Self> {
    db.execute_batch("PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;")?;
    let version: i64 = db.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    for (i, sql) in MIGRATIONS.iter().enumerate().skip(version as usize) {
      db.execute_batch(&format!("BEGIN; {sql} PRAGMA user_version = {}; COMMIT;", i + 1))?;
    }
    let store = Self { db, lyrics_jobs: Default::default(), backup: None, primary_library: None };
    // у устройства свой id (журнал волны и синк знают, откуда событие); старые события — с него же
    let device = store.device_id()?;
    store.db.execute("UPDATE wave_events SET device_id = ?1 WHERE device_id = ''", [&device])?;
    // журнал волны хранится полгода
    store.prune_wave_events()?;
    store.prune_similar()?;
    store.prune_track_aliases()?;
    store.bump_like_cards()?;
    Ok(store)
  }

  /// Следующее значение глобального счётчика синхронизации (`sync_rev`).
  pub(crate) fn next_rev(&self) -> Result<i64> {
    Ok(self.db.query_row("UPDATE sync_rev SET value = value + 1 WHERE id = 1 RETURNING value", [], |r| r.get(0))?)
  }

  pub fn upsert_tracks(&mut self, tracks: &[Track]) -> Result<()> {
    let tx = self.db.transaction()?;
    Self::upsert_tracks_on(&tx, tracks)?;
    tx.commit()?;
    Ok(())
  }

  /// То же без своей транзакции: вызывается внутри уже открытой (`SAVEPOINT` синка, где `BEGIN` не вложится).
  pub(crate) fn upsert_tracks_on(db: &Connection, tracks: &[Track]) -> Result<()> {
    {
      let mut st = db.prepare(
        // теги, обложка, длительность, название и артист: пустое значение известное не затирает (трек из кэша или очереди
        // приходит без тегов, перенесённая карточка — без обложки и длительности, заглушка — без названия, а
        // дозаполненную может перебить эхо синка)
        "INSERT INTO tracks (ref, title, artist, artists_json, album_json, duration_ms, cover_url, url, fetched_at, tags, release_year)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, NULLIF(?10, ''), ?11)
         ON CONFLICT(ref) DO UPDATE SET title = COALESCE(NULLIF(?2, ''), title), artist = COALESCE(NULLIF(?3, ''), artist),
           artists_json = CASE WHEN ?3 = '' OR (?4 = '[]' AND ?3 = artist) THEN artists_json ELSE ?4 END, album_json = COALESCE(?5, album_json),
           duration_ms = CASE WHEN ?6 > 0 THEN ?6 ELSE duration_ms END,
           cover_url = COALESCE(NULLIF(?7, ''), cover_url), url = COALESCE(NULLIF(?8, ''), url), fetched_at = ?9,
           tags = COALESCE(NULLIF(?10, ''), tags), release_year = COALESCE(?11, release_year)",
      )?;
      let mut old = db.prepare_cached(
        "SELECT artists_json FROM tracks WHERE ref = ?1 AND artists_json IS NOT NULL AND artists_json <> '[]'",
      )?;
      let now = now_ms();
      for t in tracks {
        st.execute(params![
          t.ref_,
          t.title,
          t.artist,
          artist_saved::track_credits(t, &mut old)?,
          t.album.as_ref().map(serde_json::to_string).transpose()?,
          t.duration_ms as i64,
          t.cover_url,
          t.url,
          now,
          t.tags.as_deref().map(str::trim),
          t.release_year.filter(|year| (1000..=9999).contains(year))
        ])?;
      }
    }
    Ok(())
  }

  /// Треки из кэша в том же порядке, что `refs`; которых нет — пропускаются.
  pub fn tracks(&self, refs: &[String]) -> Result<Vec<Track>> {
    let mut st = self.db.prepare(
      "SELECT ref, title, artist, artists_json, album_json, duration_ms, cover_url, url, tags, release_year FROM tracks WHERE ref = ?1",
    )?;
    let mut out = Vec::with_capacity(refs.len());
    for r in refs {
      let row = st
        .query_row([r], |row| {
          Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
            row.get::<_, Option<String>>(3)?,
            row.get::<_, Option<String>>(4)?,
            row.get::<_, i64>(5)?,
            row.get::<_, Option<String>>(6)?,
            row.get::<_, Option<String>>(7)?,
            row.get::<_, Option<String>>(8)?,
            row.get::<_, Option<u32>>(9)?,
          ))
        })
        .optional()?;
      if let Some((ref_, title, artist, artists, album, dur, cover_url, url, tags, release_year)) = row {
        // локальный файл: серый, если его нет в индексе или на диске («Файл не найден»)
        let available = !crate::local::is_local_ref(&ref_) || self.local_file(&ref_)?.is_some_and(|f| f.exists());
        out.push(Track {
          ref_,
          title,
          artist,
          artists: artists.and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default(),
          album: album.and_then(|s| serde_json::from_str(&s).ok()),
          duration_ms: dur.max(0) as u64,
          cover_url,
          url,
          explicit: false,
          available,
          plays: None,
          tags,
          release_year,
        });
      }
    }
    Ok(out)
  }

  pub fn save_player_state(&self, s: &PlayerState) -> Result<()> {
    let rev = self.next_rev()?;
    self.db.execute(
      "INSERT INTO player_state (user_id, device_id, ref, context, is_playing, position_ms, queue_json,
         queue_index, shuffle, repeat, updated_at, rev)
       VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)
       ON CONFLICT(user_id) DO UPDATE SET device_id = ?2, ref = ?3, context = ?4, is_playing = ?5,
         position_ms = ?6, queue_json = ?7, queue_index = ?8, shuffle = ?9, repeat = ?10,
         updated_at = ?11, rev = ?12",
      params![
        LOCAL_USER,
        s.device_id,
        s.ref_,
        s.context,
        s.is_playing,
        s.position_ms,
        serde_json::to_string(&s.queue)?,
        s.queue_index,
        s.shuffle,
        s.repeat,
        now_ms(),
        rev
      ],
    )?;
    Ok(())
  }

  pub fn player_state(&self) -> Result<Option<PlayerState>> {
    Ok(self
      .db
      .query_row(
        "SELECT device_id, ref, context, is_playing, position_ms, queue_json, queue_index, shuffle, repeat,
           updated_at FROM player_state WHERE user_id = ?1",
        [LOCAL_USER],
        |r| {
          Ok(PlayerState {
            device_id: r.get(0)?,
            ref_: r.get(1)?,
            context: r.get(2)?,
            is_playing: r.get(3)?,
            position_ms: r.get(4)?,
            queue: r.get::<_, Option<String>>(5)?.and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default(),
            queue_index: r.get(6)?,
            shuffle: r.get(7)?,
            repeat: r.get(8)?,
            client_ts: r.get(9)?,
          })
        },
      )
      .optional()?)
  }

  /// Повторная запись того же прослушивания (ref + played_at) не дублирует строку.
  pub fn add_play(&self, p: &Play) -> Result<()> {
    self.db.execute(
      "INSERT OR IGNORE INTO plays (user_id, ref, artist, context, played_at, listened_ms)
       VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
      params![LOCAL_USER, p.ref_, p.artist, p.context, p.played_at, p.listened_ms],
    )?;
    Ok(())
  }

  #[cfg(test)]
  pub fn plays_count(&self) -> Result<i64> {
    Ok(self.db.query_row("SELECT COUNT(*) FROM plays WHERE user_id = ?1", [LOCAL_USER], |r| r.get(0))?)
  }

  pub fn setting(&self, key: &str) -> Result<Option<serde_json::Value>> {
    let raw: Option<String> = self
      .db
      .query_row("SELECT value_json FROM settings WHERE user_id = ?1 AND key = ?2", [LOCAL_USER, key], |r| r.get(0))
      .optional()?;
    Ok(raw.and_then(|s| serde_json::from_str(&s).ok()))
  }

  /// Весь подтверждённый профиль в одной транзакции; снимок делаем только после COMMIT.
  pub(crate) fn set_settings_profile(&mut self, values: &[(&str, serde_json::Value)]) -> Result<()> {
    let tx=self.db.transaction()?;
    for (key,value) in values {
      let rev:i64=tx.query_row("UPDATE sync_rev SET value=value+1 WHERE id=1 RETURNING value",[],|r|r.get(0))?;
      tx.execute("INSERT INTO settings (user_id,key,value_json,client_ts,rev) VALUES (?1,?2,?3,?4,?5) ON CONFLICT(user_id,key) DO UPDATE SET value_json=excluded.value_json,client_ts=excluded.client_ts,rev=excluded.rev",params![LOCAL_USER,key,value.to_string(),now_ms(),rev])?;
    }
    tx.commit()?;
    self.backup_settings();
    Ok(())
  }

  pub fn forget_wave_choices(&self) -> Result<()> {
    self.db.execute("DELETE FROM settings WHERE user_id = ?1 AND key IN ('wave.discovery','wave.track_language','wave.genre')", [LOCAL_USER])?;
    self.backup_settings();
    Ok(())
  }

  /// Адрес и глобальный офлайн читаются из исходной базы ещё до выбора пользователя.
  pub(crate) fn set_device_option(&self, key: &str, value: &serde_json::Value) -> Result<()> {
    if matches!(key, "sync.server" | crate::offline::KEY) && let Some((path, first)) = &self.primary_library {
      if !path.is_file() { anyhow::bail!("исходная медиатека недоступна") }
      let primary = Self::open(path)?;
      if !primary.sync_owner_matches(first)? { anyhow::bail!("исходная медиатека сменилась") }
      primary.set_setting(key, value)?;
    }
    self.set_setting(key, value)
  }

  pub fn set_setting(&self, key: &str, value: &serde_json::Value) -> Result<()> {
    let rev = self.next_rev()?;
    self.db.execute(
      "INSERT INTO settings (user_id, key, value_json, client_ts, rev) VALUES (?1, ?2, ?3, ?4, ?5)
       ON CONFLICT(user_id, key) DO UPDATE SET value_json = ?3, client_ts = ?4, rev = ?5",
      params![LOCAL_USER, key, value.to_string(), now_ms(), rev],
    )?;
    self.backup_settings();
    Ok(())
  }

  // ——— лайки ———

  /// Поставить или снять лайк (снятый остаётся строкой с `deleted = 1` — для синка).
  pub fn set_like(&self, r: &str, on: bool) -> Result<()> {
    let kind = like_kind(r).ok_or_else(|| anyhow::anyhow!("нельзя лайкнуть {r}"))?;
    let rev = self.next_rev()?;
    if on {
      self.db.execute(
        "INSERT INTO likes (user_id, ref, kind, added_at, deleted, rev) VALUES (?1, ?2, ?3, ?4, 0, ?5)
         ON CONFLICT(user_id, ref) DO UPDATE SET added_at = CASE WHEN deleted = 1 THEN ?4 ELSE added_at END,
           deleted = 0, rev = ?5",
        params![LOCAL_USER, r, kind, now_ms(), rev],
      )?;
    } else {
      self.db.execute(
        "UPDATE likes SET deleted = 1, rev = ?3 WHERE user_id = ?1 AND ref = ?2",
        params![LOCAL_USER, r, rev],
      )?;
    }
    Ok(())
  }

  /// Снять все лайки треков разом («Очистить Любимые»): строки остаются с `deleted = 1` для синка.
  /// Вернёт, сколько треков убрано.
  pub fn clear_track_likes(&self) -> Result<usize> {
    let rev = self.next_rev()?;
    let n = self.db.execute(
      "UPDATE likes SET deleted = 1, rev = ?2 WHERE user_id = ?1 AND kind = 'track' AND deleted = 0",
      params![LOCAL_USER, rev],
    )?;
    if n > 0 {
      self.allow_mass_delete()?;
    }
    Ok(n)
  }

  /// Лайкнутое одного вида: (ref, added_at), новые первыми.
  pub fn likes(&self, kind: &str) -> Result<Vec<(String, i64)>> {
    let mut st = self.db.prepare(
      "SELECT ref, added_at FROM likes WHERE user_id = ?1 AND kind = ?2 AND deleted = 0 ORDER BY added_at DESC",
    )?;
    let rows = st.query_map([LOCAL_USER, kind], |r| Ok((r.get(0)?, r.get(1)?)))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
  }

  /// Любимые треки с данными из кэша `tracks`.
  pub fn favorites(&self) -> Result<Vec<ListTrack>> {
    let likes = self.likes("track")?;
    let refs: Vec<String> = likes.iter().map(|(r, _)| r.clone()).collect();
    let by_ref: std::collections::HashMap<String, Track> =
      self.tracks(&refs)?.into_iter().map(|t| (t.ref_.clone(), t)).collect();
    Ok(likes
      .into_iter()
      .filter_map(|(r, added_at)| by_ref.get(&r).map(|t| ListTrack { item_id: r, added_at, added_by: None, track: t.clone() }))
      .collect())
  }

  // ——— кэш альбомов и исполнителей (для вкладок медиатеки) ———

  pub fn put_catalog(&self, r: &str, kind: &str, json: &serde_json::Value) -> Result<()> {
    let merged;
    let json = if kind == "artist" {
      let Some(card) = self.merge_artist_card(r, json)? else { return Ok(()) };
      merged = card;
      &merged
    } else {
      json
    };
    self.db.execute(
      "INSERT INTO catalog (ref, kind, json, fetched_at) VALUES (?1, ?2, ?3, ?4)
       ON CONFLICT(ref) DO UPDATE SET json = ?3, fetched_at = ?4",
      params![r, kind, json.to_string(), now_ms()],
    )?;
    Ok(())
  }

  /// Одна карточка каталога по ref (для синка лайков альбомов и исполнителей).
  pub fn catalog_card(&self, r: &str) -> Option<serde_json::Value> {
    let s: String = self.db.query_row("SELECT json FROM catalog WHERE ref = ?1", [r], |row| row.get(0)).optional().ok()??;
    serde_json::from_str(&s).ok()
  }

  /// Лайкнутые альбомы или исполнители — сохранённый JSON, новые первыми.
  pub fn liked_catalog(&self, kind: &str) -> Result<Vec<serde_json::Value>> {
    let mut st = self.db.prepare(
      "SELECT c.json FROM likes l JOIN catalog c ON c.ref = l.ref
       WHERE l.user_id = ?1 AND l.kind = ?2 AND l.deleted = 0 ORDER BY l.added_at DESC",
    )?;
    let rows = st.query_map([LOCAL_USER, kind], |r| r.get::<_, String>(0))?;
    Ok(rows.filter_map(|r| r.ok().and_then(|s| serde_json::from_str(&s).ok())).collect())
  }

  // ——— плейлисты ———

  pub fn create_playlist(&mut self, name: &str, refs: &[String], source_ref: Option<&str>) -> Result<String> {
    let id = new_id("pl");
    let rev = self.next_rev()?;
    let now = now_ms();
    self.db.execute(
      "INSERT INTO playlists (id, user_id, name, source_ref, created_at, updated_at, rev) VALUES (?1, ?2, ?3, ?4, ?5, ?5, ?6)",
      params![id, LOCAL_USER, name.trim(), source_ref, now, rev],
    )?;
    self.insert_playlist_items(&id, refs, false, true)?;
    Ok(id)
  }

  /// Плейлист, перенесённый из сервиса (`scpl:…` / `ympl:…`), если он уже есть.
  pub fn playlist_by_source(&self, source_ref: &str) -> Result<Option<String>> {
    Ok(self
      .db
      .query_row(
        "SELECT id FROM playlists WHERE user_id = ?1 AND source_ref = ?2 AND deleted = 0",
        [LOCAL_USER, source_ref],
        |r| r.get(0),
      )
      .optional()?)
  }

  /// Keep the deleted source marker so another old source-less duplicate is not silently adopted.
  pub fn playlist_source_seen(&self, source: &str) -> Result<bool> {
    Ok(self.db.query_row(
      "SELECT EXISTS(SELECT 1 FROM playlists WHERE user_id = ?1 AND source_ref = ?2)",
      [LOCAL_USER, source], |r| r.get(0),
    )?)
  }

  /// A snapshot and its source marker become visible together; even failed item insertion rolls back.
  pub fn create_recommendation(&mut self, name: &str, refs: &[String], source: &str, tracks: &[Track]) -> Result<String> {
    self.write_source_playlist(None, name, refs, source, tracks)
  }

  /// Карточки, отметка источника, ревизия и новые строки сохраняются вместе.
  /// При повторном импорте дописываем только новые ref после последней живой строки.
  pub(crate) fn write_source_playlist(
    &mut self, existing: Option<String>, name: &str, refs: &[String], source: &str, tracks: &[Track],
  ) -> Result<String> {
    let now = now_ms();
    let tx = self.db.transaction()?;
    Self::upsert_tracks_on(&tx, tracks)?;
    if let Some(id) = &existing {
      if refs.is_empty() {
        tx.commit()?;
        return Ok(id.clone());
      }
    }
    let rev: i64 = tx.query_row("UPDATE sync_rev SET value = value + 1 WHERE id = 1 RETURNING value", [], |r| r.get(0))?;
    let (id, first) = if let Some(id) = existing {
      let n = tx.execute(
        "UPDATE playlists SET updated_at=?4, rev=?5 WHERE id=?1 AND user_id=?2 AND source_ref=?3 AND deleted=0",
        params![id, LOCAL_USER, source, now, rev],
      )?;
      anyhow::ensure!(n == 1, "плейлист не найден");
      let last: Option<f64> = tx.query_row(
        "SELECT MAX(position) FROM playlist_items WHERE playlist_id=?1 AND deleted=0", [&id], |r| r.get(0),
      )?;
      (id, last.map_or(0.0, |p| p + 1.0))
    } else {
      let id = new_id("pl");
      tx.execute("INSERT INTO playlists (id,user_id,name,source_ref,created_at,updated_at,rev) VALUES (?1,?2,?3,?4,?5,?5,?6)",
        params![id, LOCAL_USER, name.trim(), source, now, rev])?;
      (id, 0.0)
    };
    {
      let mut st = tx.prepare("INSERT INTO playlist_items (id,playlist_id,ref,position,added_at,rev) VALUES (?1,?2,?3,?4,?5,?6)")?;
      for (i, r) in refs.iter().enumerate() {
        st.execute(params![new_id("pi"), id, r, first + i as f64, now, rev])?;
      }
    }
    tx.commit()?;
    Ok(id)
  }

  /// Explicit removal of a verified recommendation copy, including a legacy source-less copy.
  pub fn delete_recommendation(&mut self, id: &str, source: &str) -> Result<()> {
    let tx = self.db.transaction()?;
    let rev: i64 = tx.query_row("UPDATE sync_rev SET value = value + 1 WHERE id = 1 RETURNING value", [], |r| r.get(0))?;
    let n=tx.execute("UPDATE playlists SET deleted=1, source_ref=?3, updated_at=?4, rev=?5 WHERE user_id=?1 AND id=?2 AND deleted=0",
      params![LOCAL_USER,id,source,now_ms(),rev])?;
    anyhow::ensure!(n==1,"плейлист не найден");
    tx.commit()?;
    Ok(())
  }

  fn summary(&self, row: &rusqlite::Row) -> rusqlite::Result<Playlist> {
    let collab: Collab =
      row.get::<_, Option<String>>(6)?.and_then(|j| serde_json::from_str(&j).ok()).unwrap_or_default();
    Ok(Playlist {
      id: row.get(0)?,
      name: row.get(1)?,
      hidden: row.get(2)?,
      source_ref: row.get(3)?,
      created_at: row.get(4)?,
      updated_at: row.get(5)?,
      revision: row.get::<_, i64>(7)?.to_string(),
      track_count: 0,
      duration_ms: 0,
      covers: vec![],
      tracks: None,
      owner: collab.owner,
      collaborators: collab.collaborators,
    })
  }

  fn fill_stats(&self, p: &mut Playlist) -> Result<()> {
    let (count, dur): (i64, i64) = self.db.query_row(
      "SELECT COUNT(*), COALESCE(SUM(t.duration_ms), 0) FROM playlist_items i LEFT JOIN tracks t ON t.ref = i.ref
       WHERE i.playlist_id = ?1 AND i.deleted = 0",
      [&p.id],
      |r| Ok((r.get(0)?, r.get(1)?)),
    )?;
    p.covers = self.playlist_collage(&p.id)?;
    p.track_count = count;
    p.duration_ms = dur;
    Ok(())
  }

  /// Обложки коллажа плейлиста без повторов (`covers.rs`): идём по трекам по порядку, пока не наберём 4 разные.
  fn playlist_collage(&self, id: &str) -> Result<Vec<String>> {
    let mut st = self.db.prepare(
      "SELECT t.cover_url, t.artist, t.album_json FROM playlist_items i JOIN tracks t ON t.ref = i.ref
       WHERE i.playlist_id = ?1 AND i.deleted = 0 AND t.cover_url IS NOT NULL ORDER BY i.position, i.added_at, i.id",
    )?;
    let mut rows = st.query([id])?;
    let mut items: Vec<(String, String, Option<String>)> = Vec::new();
    while let Some(r) = rows.next()? {
      let album: Option<String> = r.get(2)?;
      let album_ref = album.and_then(|j| serde_json::from_str::<crate::providers::AlbumRef>(&j).ok()).map(|a| a.ref_);
      items.push((r.get(0)?, r.get(1)?, album_ref));
      // хватит читать, как только набралось 4 разные (проверяем пачками, длинный плейлист не читаем целиком)
      if items.len() % 8 == 0 && covers::distinct(Self::cover_sources(&items), covers::COLLAGE_SIZE).len() >= covers::COLLAGE_SIZE {
        break;
      }
    }
    Ok(covers::collage(Self::cover_sources(&items)))
  }

  fn cover_sources(items: &[(String, String, Option<String>)]) -> impl Iterator<Item = covers::CoverSource<'_>> {
    items.iter().map(|(url, artist, album)| covers::CoverSource { cover_url: url, artist, album_ref: album.as_deref() })
  }

  /// Все плейлисты без треков, новые сверху.
  pub fn playlists(&self) -> Result<Vec<Playlist>> {
    let mut st = self.db.prepare(
      "SELECT id, name, hidden, source_ref, created_at, updated_at, collab_json, rev FROM playlists
       WHERE user_id = ?1 AND deleted = 0 ORDER BY created_at DESC",
    )?;
    let mut list: Vec<Playlist> = st.query_map([LOCAL_USER], |r| self.summary(r))?.collect::<rusqlite::Result<_>>()?;
    for p in &mut list {
      self.fill_stats(p)?;
    }
    Ok(list)
  }

  pub fn playlist(&self, id: &str) -> Result<Option<Playlist>> {
    let p = self
      .db
      .query_row(
        "SELECT id, name, hidden, source_ref, created_at, updated_at, collab_json, rev FROM playlists
         WHERE user_id = ?1 AND id = ?2 AND deleted = 0",
        [LOCAL_USER, id],
        |r| self.summary(r),
      )
      .optional()?;
    let Some(mut p) = p else { return Ok(None) };
    self.fill_stats(&mut p)?;
    let mut st = self.db.prepare(
      "SELECT id, ref, added_at, added_by FROM playlist_items WHERE playlist_id = ?1 AND deleted = 0 ORDER BY position, added_at, id",
    )?;
    let items: Vec<(String, String, i64, Option<String>)> =
      st.query_map([id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))?.collect::<rusqlite::Result<_>>()?;
    let refs: Vec<String> = items.iter().map(|i| i.1.clone()).collect();
    let by_ref: std::collections::HashMap<String, Track> =
      self.tracks(&refs)?.into_iter().map(|t| (t.ref_.clone(), t)).collect();
    // Карточки нет (элемент приехал раньше карточки или она не дошла) — не теряем строку и порядок: заглушка с одним
    // ref. Название и исполнителя дотянет `track-backfill` (только `sc:` / `ym:`), по ref трек играет и так.
    p.tracks = Some(
      items
        .into_iter()
        .filter(|(_, r, _, _)| !r.is_empty())
        .map(|(item_id, r, added_at, added_by)| {
          let track = by_ref.get(&r).cloned().unwrap_or_else(|| stub_track(&r));
          ListTrack { item_id, added_at, added_by, track }
        })
        .collect(),
    );
    Ok(Some(p))
  }

  fn touch(&self, id: &str) -> Result<()> {
    let rev = self.next_rev()?;
    let n = self.db.execute(
      "UPDATE playlists SET updated_at = ?3, rev = ?4 WHERE user_id = ?1 AND id = ?2 AND deleted = 0",
      params![LOCAL_USER, id, now_ms(), rev],
    )?;
    if n == 0 {
      anyhow::bail!("плейлист не найден");
    }
    Ok(())
  }

  pub fn update_playlist(&self, id: &str, name: Option<&str>, hidden: Option<bool>) -> Result<()> {
    self.touch(id)?;
    if let Some(n) = name.map(str::trim).filter(|n| !n.is_empty()) {
      self.db.execute("UPDATE playlists SET name = ?2 WHERE id = ?1", params![id, n])?;
    }
    if let Some(h) = hidden {
      self.db.execute("UPDATE playlists SET hidden = ?2 WHERE id = ?1", params![id, h])?;
    }
    Ok(())
  }

  pub fn delete_playlist(&self, id: &str) -> Result<()> {
    self.touch(id)?;
    self.db.execute("UPDATE playlists SET deleted = 1 WHERE id = ?1", [id])?;
    Ok(())
  }

  /// Добавить треки в начало или в конец (дробные позиции — без перенумерации).
  pub fn add_to_playlist(&mut self, id: &str, refs: &[String], at_start: bool) -> Result<()> {
    self.insert_playlist_items(id, refs, at_start, false)
  }

  fn insert_playlist_items(&mut self, id: &str, refs: &[String], at_start: bool, new_list: bool) -> Result<()> {
    self.touch(id)?;
    let rev = self.next_rev()?;
    let tx = self.db.transaction()?;
    {
      let (lo, hi): (Option<f64>, Option<f64>) = tx.query_row(
        "SELECT MIN(position), MAX(position) FROM playlist_items WHERE playlist_id = ?1 AND deleted = 0",
        [id],
        |r| Ok((r.get(0)?, r.get(1)?)),
      )?;
      let n = refs.len() as f64;
      let first = if at_start { lo.unwrap_or(0.0) - n } else { hi.map_or(0.0, |h| h + 1.0) };
      let mut st = tx.prepare(
        "INSERT INTO playlist_items (id, playlist_id, ref, position, added_at, rev) VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
      )?;
      let now = now_ms();
      let mut occurrences = std::collections::HashMap::new();
      for (i, r) in refs.iter().enumerate() {
        let key = if new_list { initial_item_id(id, r, &mut occurrences) } else { new_id("pi") };
        st.execute(params![key, id, r, first + i as f64, now, rev])?;
      }
    }
    tx.commit()?;
    Ok(())
  }

  pub fn remove_from_playlist(&self, id: &str, item_ids: &[String]) -> Result<()> {
    self.touch(id)?;
    let rev = self.next_rev()?;
    for item in item_ids {
      self.db.execute(
        "UPDATE playlist_items SET deleted = 1, rev = ?3 WHERE playlist_id = ?1 AND id = ?2",
        params![id, item, rev],
      )?;
    }
    Ok(())
  }

  /// Полный новый порядок строк.
  pub fn reorder_playlist(&mut self, id: &str, item_ids: &[String]) -> Result<()> {
    self.touch(id)?;
    let rev = self.next_rev()?;
    let pushed = self.pushed_rev()?;
    let tx = self.db.transaction()?;
    {
      // Не отправлять неизменённые строки. Перенос ещё не отправленной вставки
      // остаётся вставкой, повторный перенос известной строки остаётся переносом.
      let mut move_item = tx.prepare(
        "UPDATE playlist_items SET position = ?3, rev = ?4,
          move_rev = CASE WHEN rev <= ?5 OR move_rev = rev THEN ?4 ELSE 0 END
          WHERE playlist_id = ?1 AND id = ?2 AND deleted = 0 AND position <> ?3",
      )?;
      for (i, item) in item_ids.iter().enumerate() {
        move_item.execute(params![id, item, i as f64, rev, pushed])?;
      }
    }
    tx.commit()?;
    Ok(())
  }

  // ——— тексты: кэш и сдвиг на трек (LYRICS.md §5, §7) ———

  /// Кэш текста: `Some((json, fetched_at))`, json `None` — «не найдено». Попадание продлевает
  /// срок хранения (`used_at`, см. `prune_lyrics`).
  pub fn lyrics_cached(&self, r: &str) -> Result<Option<(Option<String>, i64)>> {
    let hit: Option<(Option<String>, i64)> = self
      .db
      .query_row("SELECT json, fetched_at FROM lyrics_cache WHERE ref = ?1", [r], |row| Ok((row.get(0)?, row.get(1)?)))
      .optional()?;
    if hit.is_some() {
      self.db.execute("UPDATE lyrics_cache SET used_at = ?2 WHERE ref = ?1", params![r, now_ms()])?;
    }
    Ok(hit)
  }

  /// Тексты хранятся на компьютере **неделю** с последнего прослушивания, у треков из Любимых —
  /// **две недели** (решение владельца 2026-11-15); тексты скачанного (`offline_tracks`, `pinned`) — навсегда,
  /// пока трек скачан (`docs/OFFLINE.md` §8.2). Вызывается при запуске; возвращает, сколько удалено.
  pub fn prune_lyrics(&self, now: i64) -> Result<usize> {
    const DAY: i64 = 86_400_000;
    Ok(self.db.execute(
      "DELETE FROM lyrics_cache WHERE ref NOT IN (SELECT ref FROM offline_tracks WHERE kind = ?4)
         AND (COALESCE(used_at, fetched_at) < ?1
              OR (COALESCE(used_at, fetched_at) < ?2
                  AND ref NOT IN (SELECT ref FROM likes WHERE user_id = ?3 AND deleted = 0)))",
      params![now - 14 * DAY, now - 7 * DAY, LOCAL_USER, offline::KIND_PINNED],
    )?)
  }

  pub fn put_lyrics(&self, r: &str, json: Option<&str>, source: Option<&str>) -> Result<()> {
    self.put_lyrics_with_translation(r, json, source, false)
  }

  /// Если изменились только метки времени/источник, сохранённый перевод всё ещё относится к тем же строкам.
  pub(crate) fn put_lyrics_with_translation(&self, r: &str, json: Option<&str>, source: Option<&str>, same_words: bool) -> Result<()> {
    self.db.execute(
      "INSERT INTO lyrics_cache (ref, json, source, fetched_at, used_at) VALUES (?1, ?2, ?3, ?4, ?4)
       ON CONFLICT(ref) DO UPDATE SET
         translations = CASE WHEN ?5 OR json IS ?2 THEN translations ELSE NULL END,
         json = ?2, source = ?3, fetched_at = MAX(fetched_at + 1, ?4), used_at = ?4",
      params![r, json, source, now_ms(), same_words],
    )?;
    Ok(())
  }

  /// Перевод текста с сервера (PACK_2 §3), сохранённый вместе с текстом: `{язык: ответ}` в `lyrics_cache.translations`.
  /// Текста в кэше нет — перевода тоже; новый текст стирает старые переводы (`put_lyrics`).
  pub fn lyrics_translation(&self, r: &str, lang: &str) -> Result<Option<serde_json::Value>> {
    let raw: Option<Option<String>> =
      self.db.query_row("SELECT translations FROM lyrics_cache WHERE ref = ?1", [r], |row| row.get(0)).optional()?;
    let map: serde_json::Value = raw.flatten().and_then(|s| serde_json::from_str(&s).ok()).unwrap_or(serde_json::Value::Null);
    Ok(map.get(lang).cloned())
  }

  pub fn put_lyrics_translation(&self, r: &str, lang: &str, value: &serde_json::Value) -> Result<()> {
    let raw: Option<Option<String>> =
      self.db.query_row("SELECT translations FROM lyrics_cache WHERE ref = ?1", [r], |row| row.get(0)).optional()?;
    let Some(raw) = raw else { return Ok(()) };
    let mut map: serde_json::Map<String, serde_json::Value> = raw.and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default();
    map.insert(lang.to_owned(), value.clone());
    self.db.execute("UPDATE lyrics_cache SET translations = ?2 WHERE ref = ?1", params![r, serde_json::Value::Object(map).to_string()])?;
    Ok(())
  }

  /// Сдвиг текста для трека в мс (0 — нет).
  pub fn lyrics_offset(&self, r: &str) -> Result<i64> {
    let v: Option<Option<i64>> = self
      .db
      .query_row(
        "SELECT lyrics_offset_ms FROM track_prefs WHERE user_id = ?1 AND ref = ?2 AND deleted = 0",
        [LOCAL_USER, r],
        |row| row.get(0),
      )
      .optional()?;
    Ok(v.flatten().unwrap_or(0))
  }

  /// Записать сдвиг; 0 → поле `NULL`, пустая запись помечается удалённой (для синка).
  pub fn set_lyrics_offset(&self, r: &str, ms: i64) -> Result<()> {
    let ms = ms.clamp(-15_000, 15_000);
    let value = (ms != 0).then_some(ms);
    let rev = self.next_rev()?;
    self.db.execute(
      "INSERT INTO track_prefs (user_id, ref, lyrics_offset_ms, deleted, rev) VALUES (?1, ?2, ?3, 0, ?4)
       ON CONFLICT(user_id, ref) DO UPDATE SET lyrics_offset_ms = ?3, deleted = 0, rev = ?4",
      params![LOCAL_USER, r, value, rev],
    )?;
    self.db.execute(track_sound::MARK_EMPTY, [LOCAL_USER, r])?;
    Ok(())
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::providers::ArtistRef;

  #[test]
  fn like_kind_unchanged() {
    for (r, want) in [
      ("sc:1", Some("track")),
      ("ym:1", Some("track")),
      ("scalb:1", Some("album")),
      ("ymalb:1", Some("album")),
      ("sca:1", Some("artist")),
      ("yma:1", Some("artist")),
      ("scpl:likes", None),
      ("ympl:42:3", None),
      ("yt:1", Some("track")),
      ("yta:1", Some("artist")),
      ("ytalb:1", Some("album")),
      ("ytpl:likes", None),
      ("vk:1", Some("track")),
      ("sp:1", Some("track")),
      ("local:1", Some("track")),
      ("pl_x", None),
      ("similar:sc:1", None),
      ("sc", None),
      ("", None),
    ] {
      assert_eq!(like_kind(r), want, "{r}");
    }
  }

  fn track(r: &str) -> Track {
    Track {
      ref_: r.into(),
      title: "t".into(),
      artist: "a".into(),
      artists: vec![ArtistRef { ref_: "sca:1".into(), name: "a".into(), avatar_url: None }],
      album: None,
      duration_ms: 1000,
      cover_url: None,
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    }
  }

  /// Одноразовая гостевая база для замера установленного приложения. Запись только в новый файл.
  #[test]
  #[ignore = "T08: нужен путь к новой базе во временной папке"]
  fn startup_fixture_t08() -> Result<()> {
    let dir = std::path::PathBuf::from(std::env::var_os("SONAR_T08_FIXTURE").expect("временная папка"));
    assert!(dir.is_absolute());
    let path = dir.join("t08-guest.db");
    std::fs::File::create_new(&path)?;
    {
      let mut s = Store::open(&path)?;
      s.set_setting("system.tray", &serde_json::json!(true))?;
      s.set_setting("general.offline", &serde_json::json!(true))?;
      s.set_setting("general.language", &serde_json::json!("en"))?;
      for k in 0..100 {
        let rows: Vec<_> = (k * 100..(k + 1) * 100).map(|i| Track {
          title: format!("T08 {i}"), artist: "T08".into(), artists: Vec::new(),
          duration_ms: 120_000, ..track(&format!("sc:t08-{i}"))
        }).collect();
        s.upsert_tracks(&rows)?;
        let refs: Vec<_> = rows.into_iter().map(|t| t.ref_).collect();
        s.create_playlist(&format!("T08 {k:03}"), &refs, None)?;
      }
    }
    let s = Store::open(&path)?;
    let lists = s.playlists()?;
    assert_eq!(lists.len(), 100);
    assert!(lists.iter().all(|p| p.track_count == 100));
    assert_eq!(s.db.query_row("SELECT count(*) FROM tracks", [], |r| r.get::<_, i64>(0))?, 10_000);
    Ok(())
  }

  fn save_import(store: &mut Store, source: &str, name: &str, tracks: &[Track]) -> anyhow::Result<String> {
    store.import_tracks("scope", "scope", Some(source), name, tracks)
  }

  #[test]
  fn import_sparse_duplicates_keep_album_and_permalink() {

    let mut store = Store::memory().unwrap();
    let mut full = track("sc:1");
    full.album = Some(crate::providers::AlbumRef { ref_: "scalb:1".into(), title: "Альбом".into() });
    full.url = Some("https://example.org/track".into());
    let id = save_import(&mut store, "scpl:1", "Список", &[full.clone(), track("sc:1")]).unwrap();
    let before = store.playlist(&id).unwrap().unwrap();
    let entries = before.tracks.as_ref().unwrap();
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].track.album, full.album);
    assert_eq!(entries[0].track.url, full.url);
    save_import(&mut store, "scpl:1", "Новое имя", &[track("sc:1")]).unwrap();
    assert_eq!(store.playlist(&id).unwrap().unwrap(), before);
  }

  #[test]
  fn import_failed_item_rolls_back_marker_metadata_and_sync() {

    let mut store = Store::memory().unwrap();
    let id = save_import(&mut store, "scpl:1", "Список", &[track("sc:1")]).unwrap();
    let before = store.playlist(&id).unwrap().unwrap();
    store.mark_pushed(store.pending_ops(500).unwrap().upto).unwrap();
    store.db.execute_batch("CREATE TRIGGER fail_import BEFORE INSERT ON playlist_items WHEN NEW.ref='sc:3'
      BEGIN SELECT RAISE(ABORT,'fixture'); END;").unwrap();
    let mut changed = track("sc:1");
    changed.title = "Новая версия".into();
    let page = [changed, track("sc:2"), track("sc:3")];
    for source in ["scpl:2", "scpl:1"] {
      assert!(save_import(&mut store, source, "Источник", &page).is_err());
      assert!(!store.playlist_source_seen("scpl:2").unwrap());
      assert_eq!(store.playlist(&id).unwrap().unwrap(), before);
      assert!(!store.has_unpushed().unwrap());
    }
    store.db.execute_batch("DROP TRIGGER fail_import").unwrap();
    assert_eq!(save_import(&mut store, "scpl:1", "Источник", &page).unwrap(), id);
    let after = store.playlist(&id).unwrap().unwrap();
    assert_eq!(after.track_count, 3);
    assert_eq!(after.name, before.name);
    assert_eq!(after.tracks.unwrap()[0].item_id, before.tracks.unwrap()[0].item_id);
  }

  #[test]
  fn partial_artist_sync_keeps_photos_by_exact_service_id() {
    let mut store = Store::memory().unwrap();
    let mut a = track("sc:1");
    a.artists[0].avatar_url = Some("first".into());
    a.artists.push(ArtistRef { ref_: "sca:2".into(), name: "b".into(), avatar_url: Some("second".into()) });
    store.upsert_tracks(&[a.clone()]).unwrap();
    let sync = |t: &Track, rev| sync::Change {
      kind: "like".into(), key: t.ref_.clone(), rev, value: Some(serde_json::json!({"track":t,"added_at":99})),
    };
    a.artists.reverse();
    a.artists[0].avatar_url = Some(" ".into());
    a.artists[1].avatar_url = None;
    store.apply_changes(&[sync(&a, 1)]).unwrap();
    let saved = store.tracks(&["sc:1".into()]).unwrap().remove(0);
    assert_eq!(saved.artists[0].avatar_url.as_deref(), Some("second"));
    assert_eq!(saved.artists[1].avatar_url.as_deref(), Some("first"));
    a.artists[1].ref_ = "sca:99".into();
    store.apply_changes(&[sync(&a, 2)]).unwrap();
    assert_eq!(store.artist_face("a").unwrap(), (Some("sca:99".into()), None));
    a.artists[1].avatar_url = Some("replacement".into());
    store.apply_changes(&[sync(&a, 3)]).unwrap();
    assert_eq!(store.artist_face("a").unwrap(), (Some("sca:99".into()), Some("replacement".into())));
  }

  #[test]
  fn partial_artist_sync_prefers_the_opened_card_and_keeps_it_when_incomplete() {
    let mut store = Store::memory().unwrap();
    let mut a = track("sc:1");
    a.artists[0].avatar_url = Some("old".into());
    store.upsert_tracks(&[a]).unwrap();
    let key = "sca:1";
    let full = serde_json::json!({"ref":key,"name":"a","avatar_url":"new","followers":30,"url":"profile"});
    store.put_catalog(key, "artist", &full).unwrap();
    assert_eq!(store.artist_face("a").unwrap(), (Some(key.into()), Some("new".into())));
    let sync = |card: serde_json::Value, rev| sync::Change {
      kind: "like".into(), key: key.into(), rev, value: Some(serde_json::json!({"artist":card,"added_at":99})),
    };
    for card in [
      serde_json::json!({"ref":key,"name":"a","avatar_url":null}),
      serde_json::json!({"ref":key}),
      serde_json::json!({"ref":"sca:2","name":"a","avatar_url":"wrong"}),
    ] {
      store.apply_changes(&[sync(card, 1)]).unwrap();
      assert_eq!(store.catalog_card(key).unwrap(), full);
    }
    store.apply_changes(&[sync(serde_json::json!({"ref":key,"name":"a","avatar_url":"updated"}), 2)]).unwrap();
    assert_eq!(store.artist_face("a").unwrap(), (Some(key.into()), Some("updated".into())));
    assert_eq!(store.catalog_card(key).unwrap()["followers"], 30);
  }

  #[test]
  fn sparse_track_sync_keeps_existing_artist_credits_only_for_same_name() {
    let mut store = Store::memory().unwrap();
    let mut original = track("sc:1");
    original.artists[0].avatar_url = Some("verified-avatar".into());
    store.upsert_tracks(&[original.clone()]).unwrap();
    let mut sparse = original.clone();
    sparse.artists.clear();
    store.upsert_tracks(&[sparse.clone()]).unwrap();
    assert_eq!(store.tracks(&["sc:1".into()]).unwrap()[0].artists, original.artists);
    sparse.artist = "other".into();
    store.upsert_tracks(&[sparse]).unwrap();
    assert!(store.tracks(&["sc:1".into()]).unwrap()[0].artists.is_empty());
  }

  #[test]
  fn tags_saved_and_not_wiped_by_empty() {
    let mut s = Store::memory().unwrap();
    let mut t = track("sc:1");
    t.tags = Some("\"drift phonk\" trap".into());
    s.upsert_tracks(&[t.clone()]).unwrap();
    t.tags = None;
    s.upsert_tracks(&[t.clone()]).unwrap();
    t.tags = Some("  ".into());
    s.upsert_tracks(&[t]).unwrap();
    assert_eq!(s.tracks(&["sc:1".into()]).unwrap()[0].tags.as_deref(), Some("\"drift phonk\" trap"));
  }

  #[test]
  fn migration_from_old_schema_adds_tags() {
    // база со схемой до колонки тегов (5 миграций): трек сохраняется, теги появляются пустыми
    let db = Connection::open_in_memory().unwrap();
    for (i, sql) in MIGRATIONS.iter().take(5).enumerate() {
      db.execute_batch(&format!("BEGIN; {sql} PRAGMA user_version = {}; COMMIT;", i + 1)).unwrap();
    }
    db.execute(
      "INSERT INTO tracks (ref, title, artist, duration_ms, fetched_at) VALUES ('sc:1', 't', 'a', 1000, 0)",
      [],
    )
    .unwrap();
    let mut s = Store::init(db).unwrap();
    let old = s.tracks(&["sc:1".into()]).unwrap();
    assert_eq!(old.len(), 1);
    assert_eq!(old[0].tags, None);
    assert_eq!(old[0].release_year, None);
    let mut dated = old[0].clone();
    dated.release_year = Some(2024);
    s.upsert_tracks(&[dated]).unwrap();
    s.upsert_tracks(&old).unwrap();
    assert_eq!(s.tracks(&["sc:1".into()]).unwrap()[0].release_year, Some(2024));
    let mut t = track("sc:1");
    t.tags = Some("lofi".into());
    s.upsert_tracks(&[t]).unwrap();
    assert_eq!(s.tracks(&["sc:1".into()]).unwrap()[0].tags.as_deref(), Some("lofi"));
  }

  #[test]
  fn migration_from_tags_schema_adds_wave_events() {
    // база на схеме с тегами (6 миграций): журнал волны появляется пустым, старые данные целы
    let db = Connection::open_in_memory().unwrap();
    for (i, sql) in MIGRATIONS.iter().take(6).enumerate() {
      db.execute_batch(&format!("BEGIN; {sql} PRAGMA user_version = {}; COMMIT;", i + 1)).unwrap();
    }
    db.execute(
      "INSERT INTO tracks (ref, title, artist, duration_ms, fetched_at, tags) VALUES ('sc:1', 't', 'a', 1000, 0, 'lofi')",
      [],
    )
    .unwrap();
    let mut s = Store::init(db).unwrap();
    assert_eq!(s.tracks(&["sc:1".into()]).unwrap()[0].tags.as_deref(), Some("lofi"));
    let version: i64 = s.db.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
    assert_eq!(version as usize, MIGRATIONS.len());
    assert!(s.wave_stats(30).unwrap().by_mode.is_empty());
    s.log_wave_served(
      "s",
      "own",
      &[ServedEvent { ref_: "sc:1".into(), artist: "a".into(), source: "similar".into(), seed_ref: None, features_json: None }],
    )
    .unwrap();
    assert_eq!(s.wave_stats(30).unwrap().by_mode[0].served, 1);
  }

  #[test]
  fn upsert_with_empty_title_and_artist_keeps_known_ones() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:1")]).unwrap();

    s.upsert_tracks(&[Track { title: String::new(), artist: String::new(), artists: vec![], ..track("sc:1") }]).unwrap();

    let got = &s.tracks(&["sc:1".into()]).unwrap()[0];
    assert_eq!((got.title.as_str(), got.artist.as_str()), ("t", "a"));
    assert_eq!(got.artists[0].name, "a", "список исполнителей тоже остался");
  }

  #[test]
  fn stub_of_yt_and_sp_is_unavailable() {
    assert!(stub_track("sc:1").available && stub_track("ym:1:2").available);
    assert!(!stub_track("yt:abc").available && !stub_track("sp:abc").available);
  }

  #[test]
  fn tracks_roundtrip_keeps_order() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:1"), track("ym:2")]).unwrap();
    let got = s.tracks(&["ym:2".into(), "nope".into(), "sc:1".into()]).unwrap();
    assert_eq!(got.iter().map(|t| t.ref_.as_str()).collect::<Vec<_>>(), ["ym:2", "sc:1"]);
    assert_eq!(got[1].artists[0].name, "a");
  }

  #[test]
  fn player_state_roundtrip() {
    let s = Store::memory().unwrap();
    assert!(s.player_state().unwrap().is_none());
    let st = PlayerState {
      device_id: None,
      ref_: Some("sc:1".into()),
      context: Some("search".into()),
      is_playing: true,
      position_ms: 41000,
      queue: vec!["sc:1".into(), "ym:2".into()],
      queue_index: Some(0),
      shuffle: false,
      repeat: "all".into(),
      client_ts: 0,
    };
    s.save_player_state(&st).unwrap();
    s.save_player_state(&st).unwrap();
    let got = s.player_state().unwrap().unwrap();
    assert_eq!(got.queue, st.queue);
    assert_eq!(got.repeat, "all");
    assert!(got.is_playing);
  }

  #[test]
  fn plays_are_not_duplicated() {
    let s = Store::memory().unwrap();
    let p = Play { ref_: "sc:1".into(), artist: "a".into(), context: None, played_at: 5, listened_ms: 31000 };
    s.add_play(&p).unwrap();
    s.add_play(&p).unwrap();
    assert_eq!(s.plays_count().unwrap(), 1);
  }

  #[test]
  fn likes_toggle_and_favorites_order() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:1"), track("ym:2")]).unwrap();
    s.set_like("sc:1", true).unwrap();
    std::thread::sleep(std::time::Duration::from_millis(3));
    s.set_like("ym:2", true).unwrap();
    s.set_like("scalb:9", true).unwrap();
    let fav = s.favorites().unwrap();
    assert_eq!(fav.iter().map(|t| t.track.ref_.as_str()).collect::<Vec<_>>(), ["ym:2", "sc:1"]);
    s.set_like("ym:2", false).unwrap();
    assert_eq!(s.favorites().unwrap().len(), 1);
    // «Очистить Любимые» снимает только треки, лайки альбомов и артистов остаются
    s.set_like("scalb:9", true).unwrap();
    assert_eq!(s.clear_track_likes().unwrap(), 1);
    assert!(s.favorites().unwrap().is_empty());
    assert_eq!(s.likes("album").unwrap().len(), 1);
    assert_eq!(s.likes("album").unwrap().len(), 1);
    assert!(s.set_like("pl_x", true).is_err());
  }

  #[test]
  fn liked_albums_come_from_catalog() {
    let s = Store::memory().unwrap();
    s.put_catalog("ymalb:9", "album", &serde_json::json!({"ref": "ymalb:9", "title": "Come Over"})).unwrap();
    s.set_like("ymalb:9", true).unwrap();
    assert_eq!(s.liked_catalog("album").unwrap()[0]["title"], "Come Over");
  }

  #[test]
  fn playlist_lifecycle() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:1"), track("ym:2"), track("sc:3")]).unwrap();
    let id = s.create_playlist(" Микс ", &["sc:1".into(), "ym:2".into()], Some("scpl:5")).unwrap();
    assert!(id.starts_with("pl_") && id.len() == 29);
    assert_eq!(s.playlist_by_source("scpl:5").unwrap().as_deref(), Some(id.as_str()));

    s.add_to_playlist(&id, &["sc:3".into()], true).unwrap();
    let p = s.playlist(&id).unwrap().unwrap();
    let refs = |p: &Playlist| p.tracks.as_ref().unwrap().iter().map(|t| t.track.ref_.clone()).collect::<Vec<_>>();
    assert_eq!(p.name, "Микс");
    assert_eq!(refs(&p), ["sc:3", "sc:1", "ym:2"]);
    assert_eq!((p.track_count, p.duration_ms), (3, 3000));

    let items: Vec<String> = p.tracks.unwrap().iter().map(|t| t.item_id.clone()).collect();
    s.reorder_playlist(&id, &[items[2].clone(), items[1].clone(), items[0].clone()]).unwrap();
    s.remove_from_playlist(&id, &[items[1].clone()]).unwrap();
    assert_eq!(refs(&s.playlist(&id).unwrap().unwrap()), ["ym:2", "sc:3"]);

    s.update_playlist(&id, Some("Новое"), Some(true)).unwrap();
    let list = s.playlists().unwrap();
    assert_eq!((list[0].name.as_str(), list[0].hidden, list[0].track_count), ("Новое", true, 2));
    s.delete_playlist(&id).unwrap();
    assert!(s.playlists().unwrap().is_empty());
    assert!(s.playlist(&id).unwrap().is_none());
  }

  #[test]
  fn ids_are_unique_and_sorted() {
    let a = new_id("pl");
    std::thread::sleep(std::time::Duration::from_millis(2));
    let b = new_id("pl");
    assert!(a < b);
  }

  #[test]
  fn settings_profile_rolls_back_every_value_and_revision_if_one_write_fails() {
    let mut store = Store::memory().unwrap();
    store.set_setting("wave.mode", &serde_json::json!("own")).unwrap();
    let before: i64 = store.db.query_row("SELECT value FROM sync_rev WHERE id=1", [], |r| r.get(0)).unwrap();
    store.db.execute_batch("CREATE TRIGGER stop_profile BEFORE INSERT ON settings WHEN NEW.key='lyrics.mode' BEGIN SELECT RAISE(ABORT,'test failure'); END;").unwrap();
    let values = [("wave.mode", serde_json::json!("focus")), ("lyrics.mode", serde_json::json!("lines"))];
    assert!(store.set_settings_profile(&values).is_err());
    assert_eq!(store.setting("wave.mode").unwrap(), Some(serde_json::json!("own")));
    assert_eq!(store.setting("lyrics.mode").unwrap(), None);
    assert_eq!(store.db.query_row::<i64,_,_>("SELECT value FROM sync_rev WHERE id=1", [], |r| r.get(0)).unwrap(), before);
    store.db.execute_batch("DROP TRIGGER stop_profile").unwrap();
    store.set_settings_profile(&values).unwrap();
    assert_eq!(store.setting("wave.mode").unwrap(), Some(serde_json::json!("focus")));
    assert_eq!(store.setting("lyrics.mode").unwrap(), Some(serde_json::json!("lines")));
  }

  #[test]
  fn settings_roundtrip() {
    let s = Store::memory().unwrap();
    s.set_setting("player.volume", &serde_json::json!(0.5)).unwrap();
    s.set_setting("player.volume", &serde_json::json!(0.7)).unwrap();
    assert_eq!(s.setting("player.volume").unwrap(), Some(serde_json::json!(0.7)));
  }

  #[test]
  fn lyrics_translation_lives_with_text() {
    let s = Store::memory().unwrap();
    let v = serde_json::json!({ "lines": [{ "tr": "Привет", "translit": null }], "same": false });
    s.put_lyrics_translation("sc:1", "ru", &v).unwrap();
    assert_eq!(s.lyrics_translation("sc:1", "ru").unwrap(), None, "текста в кэше нет — перевод не держим");
    s.put_lyrics("sc:1", Some("{\"a\":1}"), Some("lrclib")).unwrap();
    s.put_lyrics_translation("sc:1", "ru", &v).unwrap();
    s.put_lyrics_translation("sc:1", "en", &serde_json::json!({ "lines": [], "same": true })).unwrap();
    assert_eq!(s.lyrics_translation("sc:1", "ru").unwrap(), Some(v.clone()));
    s.put_lyrics("sc:1", Some("{\"a\":1}"), Some("lrclib")).unwrap();
    assert_eq!(s.lyrics_translation("sc:1", "ru").unwrap(), Some(v), "тот же текст — перевод остаётся");
    s.put_lyrics("sc:1", Some("{\"a\":2}"), Some("lrclib")).unwrap();
    assert_eq!(s.lyrics_translation("sc:1", "ru").unwrap(), None, "новый текст — старые переводы мимо");
  }

  #[test]
  fn lyrics_cache_and_offset() {
    let s = Store::memory().unwrap();
    assert!(s.lyrics_cached("sc:1").unwrap().is_none());
    s.put_lyrics("sc:1", None, None).unwrap();
    assert_eq!(s.lyrics_cached("sc:1").unwrap().unwrap().0, None);
    s.put_lyrics("sc:1", Some("{}"), Some("lrclib")).unwrap();
    assert_eq!(s.lyrics_cached("sc:1").unwrap().unwrap().0.as_deref(), Some("{}"));
    assert_eq!(s.lyrics_offset("sc:1").unwrap(), 0);
    s.set_lyrics_offset("sc:1", 250).unwrap();
    assert_eq!(s.lyrics_offset("sc:1").unwrap(), 250);
    s.set_lyrics_offset("sc:1", 99_999).unwrap();
    assert_eq!(s.lyrics_offset("sc:1").unwrap(), 15_000);
    s.set_lyrics_offset("sc:1", 0).unwrap();
    assert_eq!(s.lyrics_offset("sc:1").unwrap(), 0);
  }

  #[test]
  fn lyrics_kept_week_or_two_for_likes() {
    let s = Store::memory().unwrap();
    const DAY: i64 = 86_400_000;
    let now = now_ms();
    s.put_lyrics("sc:old", Some("{}"), Some("lrclib")).unwrap();
    s.put_lyrics("sc:liked", Some("{}"), Some("lrclib")).unwrap();
    s.put_lyrics("sc:fresh", Some("{}"), Some("lrclib")).unwrap();
    s.set_like("sc:liked", true).unwrap();
    // через 8 дней: обычный удалён, лайкнутый живёт
    assert_eq!(s.prune_lyrics(now + 8 * DAY).unwrap(), 2);
    assert!(s.lyrics_cached("sc:liked").unwrap().is_some());
    // прослушивание продлевает срок: через 15 дней от записи, но 1 день от прослушивания — живёт
    s.db.execute("UPDATE lyrics_cache SET used_at = ?1 WHERE ref = 'sc:liked'", [now + 14 * DAY]).unwrap();
    assert_eq!(s.prune_lyrics(now + 15 * DAY).unwrap(), 0);
    assert_eq!(s.prune_lyrics(now + 29 * DAY).unwrap(), 1);
  }

  #[test]
  fn migration_8_turns_wave_events_into_sync_rows() {
    // база на схеме 7: журнал с числовыми id — после миграции текстовые id, свой device_id, rev
    let db = Connection::open_in_memory().unwrap();
    for (i, sql) in MIGRATIONS.iter().take(7).enumerate() {
      db.execute_batch(&format!("BEGIN; {sql} PRAGMA user_version = {}; COMMIT;", i + 1)).unwrap();
    }
    db.execute(
      "INSERT INTO wave_events (user_id, session_id, ref, artist, mode, source, served_at, reward, ended_at)
       VALUES ('u_local', 's', 'sc:1', 'a', 'own', 'similar', ?1, 1.0, ?1)",
      [now_ms()],
    )
    .unwrap();
    let s = Store::init(db).unwrap();
    let (id, device): (String, String) = s.db.query_row("SELECT id, device_id FROM wave_events", [], |r| Ok((r.get(0)?, r.get(1)?))).unwrap();
    assert!(id.starts_with("we_1_"), "{id}");
    assert_eq!(device, s.device_id().unwrap());
    // старое событие ждёт отправки
    let plan = s.pending_ops(10).unwrap();
    assert!(plan.ops.iter().any(|o| o.kind == "wave_event" && o.key == id));
    assert!(plan.ops.iter().all(|o| o.value.as_ref().is_none_or(|v| v.get("features_json").is_none())));
  }

  #[test]
  fn migration_13_adds_artist_map_tables() {
    // база на схеме 12 (умные плейлисты): таблицы карты появляются пустыми, старые данные целы
    let db = Connection::open_in_memory().unwrap();
    for (i, sql) in MIGRATIONS.iter().take(12).enumerate() {
      db.execute_batch(&format!("BEGIN; {sql} PRAGMA user_version = {}; COMMIT;", i + 1)).unwrap();
    }
    db.execute(
      "INSERT INTO tracks (ref, title, artist, duration_ms, fetched_at) VALUES ('sc:1', 't', 'a', 1000, 0)",
      [],
    )
    .unwrap();
    let mut s = Store::init(db).unwrap();
    let version: i64 = s.db.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
    assert_eq!(version as usize, MIGRATIONS.len());
    assert_eq!(s.tracks(&["sc:1".into()]).unwrap().len(), 1);
    assert!(s.follow_cache().unwrap().is_empty());
    s.put_phantom("scpl:likes", &["sc:1".into()]).unwrap();
    assert!(s.graph_tracks().unwrap().iter().any(|g| g.track.ref_ == "sc:1" && g.in_library));
  }

  #[test]
  fn collab_playlist_comes_from_sync_with_members_and_adders() {
    use super::sync::Change;
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:1"), track("sc:2")]).unwrap();
    let member = |u: &str| serde_json::json!({ "username": u, "display_name": null, "avatar_url": null });
    let playlist = |collaborators: serde_json::Value| Change {
      kind: "playlist".into(),
      key: "pl_c".into(),
      value: Some(serde_json::json!({
        "name": "Вместе", "hidden": false, "source_ref": null, "created_at": 1, "updated_at": 2,
        "owner": member("folzy"), "collaborators": collaborators,
      })),
      rev: 1,
    };
    let item = |id: &str, r: &str, by: Option<&str>| Change {
      kind: "playlist_item".into(),
      key: id.into(),
      value: Some(serde_json::json!({ "playlist_id": "pl_c", "ref": r, "position": 1.0, "added_at": 3, "added_by": by })),
      rev: 2,
    };
    s.apply_changes(&[playlist(serde_json::json!([member("friend")])), item("i1", "sc:1", Some("friend")), item("i2", "sc:2", None)])
      .unwrap();

    let p = s.playlist("pl_c").unwrap().unwrap();
    assert_eq!(p.owner.as_ref().map(|m| m.username.as_str()), Some("folzy"));
    assert_eq!(p.collaborators.iter().map(|m| m.username.as_str()).collect::<Vec<_>>(), ["friend"]);
    let by: Vec<_> = p.tracks.unwrap().into_iter().map(|t| t.added_by).collect();
    assert_eq!(by, [Some("friend".to_string()), None]);
    // в списке плейлистов участники тоже есть
    assert_eq!(s.playlists().unwrap()[0].collaborators.len(), 1);

    // соавторов убрали — плейлист снова обычный
    s.apply_changes(&[playlist(serde_json::json!([]))]).unwrap();
    let p = s.playlist("pl_c").unwrap().unwrap();
    assert!(p.owner.is_none() && p.collaborators.is_empty());
    let json = serde_json::to_value(&p).unwrap();
    assert!(json["tracks"][1].get("added_by").is_none(), "added_by без значения не уходит в JSON");
  }
}

#[cfg(test)]
mod recommendation_atomic_tests {
  use super::*;

  #[test]
  fn recommendation_create_and_delete_rollback_on_failure() {
    let mut s=Store::memory().unwrap();
    let refs=vec!["sc:1".to_owned(),"sc:2".to_owned()];
    let source="sonar:reco/v1/discoveries/fixture";
    s.db.execute_batch("CREATE TRIGGER fail_reco_item BEFORE INSERT ON playlist_items WHEN NEW.ref='sc:2' BEGIN SELECT RAISE(ABORT,'fixture'); END;").unwrap();
    assert!(s.create_recommendation("Подборка",&refs,source,&[]).is_err());
    assert!(!s.playlist_source_seen(source).unwrap());
    assert!(s.playlists().unwrap().is_empty());
    s.db.execute_batch("DROP TRIGGER fail_reco_item").unwrap();
    let id=s.create_recommendation("Подборка",&refs,source,&[]).unwrap();
    assert_eq!(s.playlist(&id).unwrap().unwrap().track_count,2);
    s.db.execute_batch("CREATE TRIGGER fail_reco_delete BEFORE UPDATE OF deleted ON playlists BEGIN SELECT RAISE(ABORT,'fixture'); END;").unwrap();
    assert!(s.delete_recommendation(&id,source).is_err());
    assert_eq!(s.playlist(&id).unwrap().unwrap().track_count,2);
    s.db.execute_batch("DROP TRIGGER fail_reco_delete").unwrap();
    s.delete_recommendation(&id,source).unwrap();
    assert!(s.playlist(&id).unwrap().is_none());
    assert!(s.playlist_source_seen(source).unwrap());
  }
}
