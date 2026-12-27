//! Проверка черновика сета. Наружу уходят только номера физических файлов в рамках
//! одного ответа. Пути и сохранённые метаданные со сменой профиля не переиспользуем.
use super::{BlendRow, Store, offline::{KIND_CACHE, KIND_PINNED}};
use crate::{commands::{Db, search_write}, local, providers::Track, services::Core, track_cache};
use anyhow::{Result, ensure};
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use std::{collections::HashMap, hash::{BuildHasher, RandomState}, sync::LazyLock, time::UNIX_EPOCH, fs::File, io::{Read, Seek, SeekFrom}, path::{Path, PathBuf}, sync::Arc};
use tauri::Manager;

const MAX: usize = 100;
const PAGE: usize = 8;
const RETRY: &str = "Проверь файлы ещё раз.";

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Ready {
  file: usize,
  bytes: u64,
  direct: bool,
  duration_ms: u64,
  // Временная метка конкретного файла для сравнения между проверками. Путь не передаётся.
  stamp: String,
  identity: String,
}

#[derive(Serialize)]
pub struct Candidate { track: Track, analysis: Option<BlendRow> }

#[derive(Serialize)]
pub struct CandidatePage { rows: Vec<Candidate>, next: Option<usize> }

struct Cached {
  track: String,
  index: Option<(String, String, u64, u64, i64)>,
}

enum Source {
  Local(String, PathBuf, u64, u64, i64),
  Service(Vec<Cached>),
  Missing,
}

struct Inventory(Vec<Source>);

impl Store {
  #[cfg(test)]
  pub(crate) fn test_set_files(&self, refs: &[String], local: &local::Index) -> Vec<Option<Ready>> {
    self.set_sources(refs).unwrap().check(local, track_cache::peek_file)
  }

  fn set_sources(&self, refs: &[String]) -> Result<Inventory> {
    ensure!(refs.len() <= MAX + PAGE, RETRY);
    // Разные ref могут дать одно имя файла кэша. Без однозначной привязки
    // обещать этот файл нельзя. У alias строка одна, для фактического ref.
    let mut metadata = self.db.prepare_cached(
      "SELECT o.file, o.kind, o.bytes, coalesce(CASE WHEN json_valid(o.meta_json)
         THEN nullif(json_extract(o.meta_json, '$.duration_ms'),0) END, t.duration_ms, 0), o.added_at
       FROM offline_tracks o LEFT JOIN tracks t ON o.ref=t.ref
       WHERE o.ref=?1 AND NOT EXISTS (
         SELECT 1 FROM offline_tracks x WHERE x.file=o.file AND x.kind=o.kind AND x.ref<>o.ref)")?;
    let mut result = Vec::with_capacity(refs.len());
    for r in refs {
      if local::is_local_ref(r) {
        let row = self.local_file(r)?.filter(|row| row.size > 0);
        result.push(match row {
          Some(file) => Source::Local(r.clone(), file.path.into(), file.size as u64, file.duration_ms.max(0) as u64, file.mtime),
          None => Source::Missing,
        });
        continue;
      }
      let mut versions = vec![r.clone()];
      versions.extend(self.track_aliases(r)?.into_iter().filter_map(|a| a.alias_ref).filter(|a| !local::is_local_ref(a)));
      let mut cached = Vec::new();
      for track in versions {
        let index = metadata.query_row([&track], |row| Ok((row.get(0)?, row.get(1)?, row.get::<_,i64>(2)?.max(0) as u64, row.get::<_,i64>(3).unwrap_or(0).max(0) as u64, row.get(4)?))).optional()?;
        cached.push(Cached { track, index });
      }
      result.push(Source::Service(cached));
    }
    Ok(Inventory(result))
  }

  // Запрашиваем карты только для одной страницы. На клиенте карту ещё проверит decodeAnalysis.
  fn set_candidates(&self, duration: u64, excluded: &[String], offset: usize) -> Result<CandidatePage> {
    ensure!(excluded.len() <= MAX && duration <= i64::MAX as u64 && offset <= i64::MAX as usize, RETRY);
    let mut query = self.db.prepare_cached(
      "WITH pool AS (
         SELECT o.ref, coalesce(CASE WHEN json_valid(o.meta_json)
           THEN nullif(json_extract(o.meta_json, '$.duration_ms'),0) END, t.duration_ms) AS ms,
           o.meta_json AS snapshot
         FROM offline_tracks o LEFT JOIN tracks t ON o.ref=t.ref
         WHERE o.bytes>0 AND coalesce(CASE WHEN json_valid(o.meta_json)
           THEN json_extract(o.meta_json, '$.available') END, 1)=1
         UNION ALL SELECT ref, duration_ms, NULL FROM local_files WHERE size>0
       )
       SELECT p.ref, p.snapshot, p.ms FROM pool p LEFT JOIN blend_analysis a ON a.ref=p.ref
       WHERE p.ms>0 AND p.ref NOT IN (SELECT value FROM json_each(?1))
       ORDER BY a.ref IS NULL, abs(p.ms-?2), p.ref LIMIT ?3 OFFSET ?4")?;
    let picked = query.query_map(params![serde_json::to_string(excluded)?, duration as i64, PAGE as i64, offset as i64], |row| {
      Ok((row.get::<_, String>(0)?, row.get::<_, Option<String>>(1)?, row.get::<_, i64>(2)?))
    })?.collect::<rusqlite::Result<Vec<_>>>()?;
    let next = if picked.len() == PAGE { offset.checked_add(PAGE) } else { None };
    let mut analyses = self.blend_get(&picked.iter().map(|(r, _, _)| r.clone()).collect::<Vec<_>>())?;
    let mut rows = Vec::new();
    for (r, json, duration_ms) in picked {
      let track = if local::is_local_ref(&r) {
        self.local_file(&r)?.map(|f| f.to_track(true))
      } else {
        match json.and_then(|j| serde_json::from_str::<Track>(&j).ok()).filter(|t| t.ref_ == r) {
          Some(t) => Some(t),
          None => self.tracks(std::slice::from_ref(&r))?.pop(),
        }
      };
      if let Some(mut track) = track {
        if track.duration_ms == 0 { track.duration_ms = duration_ms as u64 }
        rows.push(Candidate { track, analysis: analyses.remove(&r) });
      }
    }
    Ok(CandidatePage { rows, next })
  }
}

fn readable(path: &Path, size: u64, indexed_ms: i64, cached_at: Option<i64>) -> Option<(same_file::Handle, String, String)> {
  static STAMPS: LazyLock<RandomState> = LazyLock::new(RandomState::new);
  let meta = path.symlink_metadata().ok()?;
  if path.extension().is_some_and(|e| e.eq_ignore_ascii_case("part")) { return None }
  if !meta.is_file() || size != meta.len() || size == 0 { return None }
  let mut file = File::open(path).ok()?;
  let mut byte = [0];
  file.read_exact(&mut byte).ok()?;
  file.seek(SeekFrom::Start(size - 1)).ok()?;
  file.read_exact(&mut byte).ok()?;
  let actual = file.metadata().ok()?;
  if actual.len() != size { return None }
  let changed = actual.modified().ok()?;
  if indexed_ms > 0 && changed.duration_since(UNIX_EPOCH).ok()?.as_millis() != indexed_ms as u128 { return None }
  let key = same_file::Handle::from_file(file).ok()?;
  // lookup обновляет mtime автокэша при чтении. В нём проверяем время
  // записи в индекс, в локальных файлах и закреплённых загрузках — mtime.
  let identity = format!("{:016x}", STAMPS.hash_one((&key, size)));
  let written = cached_at.is_none().then_some(changed);
  let stamp = format!("{:016x}", STAMPS.hash_one((&identity, written, cached_at)));
  Some((key, stamp, identity))
}

impl Inventory {
  fn check(&self, local: &local::Index, peek: impl Fn(&str) -> Option<(PathBuf, &'static str)>) -> Vec<Option<Ready>> {
    let mut files = HashMap::new();
    self.0.iter().map(|source| {
      let (path, bytes, duration_ms, direct, mtime, cached_at) = match source {
        Source::Missing => return None,
        Source::Local(r, path, bytes, duration, mtime) => {
          if local.get(r).as_ref() != Some(path) { return None }
          (path.clone(), *bytes, *duration, true, *mtime, None)
        }
        Source::Service(versions) => {
          // Плеер остановится на первом найденном файле, даже если запись о нём уже устарела.
          let (row, (path, kind)) = versions.iter().find_map(|row| peek(&row.track).map(|hit| (row, hit)))?;
          let (file, recorded, bytes, duration, added_at) = row.index.as_ref()?;
          if !matches!(kind, KIND_CACHE | KIND_PINNED) || kind != recorded ||
              path.file_name()?.to_str()? != file || *file != format!("{}.audio", track_cache::key(&row.track)) {
            return None;
          }
          (path, *bytes, *duration, row.track == versions.first()?.track, 0, (kind == KIND_CACHE).then_some(*added_at))
        }
      };
      let (key, stamp, identity) = readable(&path, bytes, mtime, cached_at)?;
      let n = files.len();
      Some(Ready { file: *files.entry(key).or_insert(n), bytes, duration_ms, direct, stamp, identity })
    }).collect()
  }
}

fn scoped<T>(app: &tauri::AppHandle, stamp: &str, get: impl FnOnce(&Store) -> Result<T>) -> Result<T, String> {
  let db = app.state::<Db>();
  search_write(&crate::settings_profile::PROFILE_REVIEWS, &db, stamp, |store, _| get(store).map_err(|_| RETRY.to_owned()))
    .map_err(|_| RETRY.to_owned())
}

#[tauri::command]
pub async fn offline_set_files(
  app: tauri::AppHandle, refs: Vec<String>, scope_token: String,
) -> Result<Vec<Option<Ready>>, String> {
  tauri::async_runtime::spawn_blocking(move || {
    let inventory = scoped(&app, &scope_token, |store| store.set_sources(&refs))?;
    let core = app.state::<Arc<Core>>();
    let result = inventory.check(&core.local, track_cache::peek_file);
    scoped(&app, &scope_token, |_| Ok(result))
  }).await.map_err(|_| RETRY.to_owned())?
}

#[tauri::command]
pub async fn offline_set_candidates(
  app: tauri::AppHandle, duration_ms: u64, excluded: Vec<String>, offset: usize, scope_token: String,
) -> Result<CandidatePage, String> {
  tauri::async_runtime::spawn_blocking(move || {
    scoped(&app, &scope_token, |store| store.set_candidates(duration_ms, &excluded, offset))
  }).await.map_err(|_| RETRY.to_owned())?
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::local::fixtures::{temp_dir, write_wav};
  use crate::services::fallback::AliasWrite;
  use crate::store::{LocalFile, TrackAlias, now_ms, stub_track};

  fn indexed(path: &Path) -> LocalFile {
    LocalFile {
      ref_: local::local_ref(path), path: path.to_string_lossy().into_owned(),
      mtime: 0, size: std::fs::metadata(path).unwrap().len() as i64, duration_ms: 500,
      title: "Тест".into(), artist: "Локально".into(), album: None, cover_path: None, fingerprint: None,
    }
  }

  #[test]
  fn set_checks_bytes_and_index_again_after_disk_or_library_changes() {
    let mut store = Store::memory().unwrap();
    let folder = temp_dir("set-file");
    let path = folder.join("track.wav");
    let index = local::Index::default();
    write_wav(&path, 500);
    let row = indexed(&path);
    let key = row.ref_.clone();
    store.apply_local_scan(std::slice::from_ref(&row), &[]).unwrap();
    let inventory = store.set_sources(&[key.clone(), key.clone(), "local:missing".into()]).unwrap();
    let check = || inventory.check(&index, |_| None);
    assert_eq!(check().len(), 3);
    assert!(check().iter().all(Option::is_none));
    index.replace(&[row.clone()]);
    let ready = check();
    let first = ready[0].as_ref().unwrap();
    assert!(first.direct && first.file == 0 && first.duration_ms == 500 && first.bytes == row.size as u64);
    assert_eq!(ready[0], ready[1]);
    assert!(ready[2].is_none());
    assert_eq!(ready, check());
    // Другой файл того же размера и с прежним именем. Даже если время совпало,
    // открыты разные физические объекты.
    let old_path = folder.join("old.wav");
    std::fs::rename(&path, &old_path).unwrap();
    write_wav(&path, 500);
    assert_ne!(first.stamp, check()[0].as_ref().unwrap().stamp);
    let mut stale = row.clone();
    stale.mtime = 1;
    store.apply_local_scan(&[stale], &[]).unwrap();
    assert!(store.set_sources(&[key.clone()]).unwrap().check(&index, |_| None)[0].is_none());
    for bytes in [1, 0] {
      std::fs::File::options().write(true).open(&path).unwrap().set_len(bytes).unwrap();
      assert!(store.offline_refs().unwrap().contains(&key));
      assert!(check().iter().all(Option::is_none));
    }
    std::fs::remove_file(&path).unwrap();
    assert!(check().iter().all(Option::is_none));
    std::fs::remove_dir_all(folder).unwrap();
  }

  #[test]
  fn cache_requires_exact_file_kind_and_size_and_aliases_share_one_file() {
    let mut store = Store::memory().unwrap();
    let folder = temp_dir("set-cache");
    let path = folder.join("sc_1.audio");
    std::fs::write(&path, b"sample").unwrap();
    store.offline_put("sc:1", "sc_1.audio", "audio/mpeg", 6, KIND_PINNED).unwrap();
    store.apply_track_alias_writes(&[AliasWrite::Put(TrackAlias {
      source_ref: "ym:1".into(), service: "sc".into(), alias_ref: Some("sc:1".into()), found_at: now_ms(),
    })]).unwrap();
    let index = local::Index::default();
    let inventory = store.set_sources(&["ym:1".into(), "sc:1".into()]).unwrap();
    let hit = |kind: &'static str| inventory.check(&index, |r| (r == "sc:1").then(|| (path.clone(), kind)));
    let result = hit(KIND_PINNED);
    let alias = result[0].as_ref().unwrap();
    let direct = result[1].as_ref().unwrap();
    assert!(direct.direct && !alias.direct && direct.bytes == 6);
    assert_eq!(direct.file, alias.file);
    assert_eq!(direct.stamp, alias.stamp);
    assert_eq!(hit(KIND_CACHE), vec![None, None]);
    assert_eq!(inventory.check(&index, |_| Some((path.clone(), KIND_PINNED)))[0], None);
    std::fs::write(&path, b"cut").unwrap();
    assert_eq!(hit(KIND_PINNED), vec![None,None]);
    std::fs::remove_dir_all(folder).unwrap();
  }

  #[test]
  fn touching_automatic_cache_does_not_replace_a_song() {
    let store = Store::memory().unwrap();
    let folder = temp_dir("set-cache-touch");
    let path = folder.join("sc_1.audio");
    std::fs::write(&path, b"sample").unwrap();
    store.offline_put("sc:1", "sc_1.audio", "audio/mpeg", 6, KIND_CACHE).unwrap();
    let index = local::Index::default();
    let inventory = store.set_sources(&["sc:1".into()]).unwrap();
    let check = || inventory.check(&index, |_| Some((path.clone(), KIND_CACHE)));
    let before = check();
    assert!(before[0].is_some());
    let file = File::options().write(true).open(&path).unwrap();
    file.set_modified(UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000)).unwrap();
    assert_eq!(before, check());
    drop(file);
    std::fs::remove_dir_all(folder).unwrap();
  }

  #[test]
  fn candidates_are_paged_and_prioritize_maps_then_duration_without_returning_the_pool() {
    let mut store = Store::memory().unwrap();
    for i in 0..25 {
      let r = format!("sc:{i}");
      let mut track = stub_track(&r);
      track.duration_ms = 1000 + i * 10;
      store.upsert_tracks(&[track]).unwrap();
      store.offline_put(&r, &format!("sc_{i}.audio"), "audio/mpeg", 6, KIND_CACHE).unwrap();
    }
    store.blend_put("sc:24", 2, "{}").unwrap();
    let omitted = ["sc:1".to_owned(), "sc:3".to_owned()];
    let mut result = Vec::new();
    for offset in [0, PAGE, PAGE * 2] {
      let page = store.set_candidates(1000, &omitted, offset).unwrap();
      assert!(page.rows.len() <= PAGE);
      for item in page.rows { result.push(item.track.ref_) }
    }
    assert_eq!(&result[..3], &["sc:24", "sc:0", "sc:2"]);
    result.sort(); result.dedup();
    assert_eq!(result.len(), 23);
    assert!(omitted.iter().all(|r| !result.contains(r)));
  }
  #[test]
  fn same_physical_file_and_conflicting_cache_keys() {
    let mut store = Store::memory().unwrap();
    let dir = temp_dir("hard-link");
    let a = dir.join("a.wav");
    let b = dir.join("b.wav");
    write_wav(&a, 1000);
    std::fs::hard_link(&a, &b).unwrap();
    let index = local::Index::default();
    let rows = [indexed(&a), indexed(&b)];
    index.replace(&rows);
    store.apply_local_scan(&rows, &[]).unwrap();
    let found = store.set_sources(&rows.map(|r| r.ref_)).unwrap().check(&index, |_| None);
    assert_eq!(found[0], found[1]);
    assert!(found[0].is_some());

    let path = dir.join("yt_123456789_J.audio");
    std::fs::write(&path, b"sample").unwrap();
    let refs = ["yt:123456789-J".to_string(), "yt:123456789_J".to_string()];
    for r in &refs { store.offline_put(r, "yt_123456789_J.audio", "audio/mpeg", 6, KIND_PINNED).unwrap() }
    let checked = store.set_sources(&refs).unwrap().check(&index, |_| Some((path.clone(), KIND_PINNED)));
    assert_eq!(checked, [None, None]);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn older_snapshot_does_not_hide_a_new_duration_or_break_an_unrelated_row() {
    let mut store = Store::memory().unwrap();
    for (i, r) in ["sc:11", "sc:12"].into_iter().enumerate() {
      let mut track = stub_track(r);
      store.upsert_tracks(&[track.clone()]).unwrap();
      store.offline_put(r, &format!("sc_{i}.audio"), "audio/mpeg", 5, KIND_CACHE).unwrap();
      track.duration_ms = 126_000;
      store.upsert_tracks(&[track]).unwrap();
    }
    store.db.execute("UPDATE offline_tracks SET meta_json='{' WHERE ref='sc:11'", []).unwrap();
    let picked = store.set_candidates(125_000, &[], 0).unwrap();
    assert_eq!(picked.rows.len(), 2);
    assert!(picked.rows.iter().all(|it| it.track.duration_ms == 126_000));
  }
  #[test]
  fn cursor_moves_past_old_incomplete_records() {
    let mut store = Store::memory().unwrap();
    for i in 0..PAGE {
      store.offline_put(&format!("sc:{i}"), &format!("sc_{i}.audio"), "audio/mpeg", 8, KIND_CACHE).unwrap();
    }
    store.db.execute("UPDATE offline_tracks SET meta_json=?1", [r#"{"duration_ms":1000}"#]).unwrap();
    let mut track = stub_track("sc:99");
    track.duration_ms = 1010;
    store.upsert_tracks(&[track]).unwrap();
    store.offline_put("sc:99", "sc_99.audio", "audio/mpeg", 8, KIND_CACHE).unwrap();
    let first = store.set_candidates(1000, &[], 0).unwrap();
    assert!(first.rows.is_empty());
    let last = store.set_candidates(1000, &[], first.next.unwrap()).unwrap();
    assert_eq!(last.rows[0].track.ref_, "sc:99");
    assert_eq!(last.next, None);
  }
}
