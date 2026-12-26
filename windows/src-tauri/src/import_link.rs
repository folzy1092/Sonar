//! Команды импорта плейлиста по ссылке (этап 5, логика — `services/import.rs`): прочитать и сверить
//! (шаги — событием `import:progress`), отменить, сохранить итог смешанным плейлистом Sonar.

use crate::commands::Db;
use crate::providers::Track;
use crate::services::import::{cancel, forget_job, ImportHead, ImportStep};
use crate::services::Core;
use crate::settings_profile::PROFILE_REVIEWS;
use crate::settings_profile_v2_codec::ProfileError;
use crate::settings_profile_v2_scope::Reviews;
use crate::store::{Playlist, Store};
use serde::Serialize;
use std::sync::Arc;
use std::time::Duration;
use tauri::{Emitter, State};

/// Сколько ждать чтения источника (сам поиск пар не ограничен: он идёт шагами и виден).
const READ_TIMEOUT: Duration = Duration::from_secs(60);
/// Самое длинное имя нового плейлиста.
const MAX_NAME_CHARS: usize = 200;
/// Событие прогресса для экрана импорта.
const PROGRESS_EVENT: &str = "import:progress";

/// Событие `import:progress`: сначала шапка и треки источника, потом шаг на каждый трек.
#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Progress<'a> {
  Head { job: &'a str, head: &'a ImportHead, tracks: &'a [Track] },
  Step { job: &'a str, step: &'a ImportStep },
}

/// Итог: источник, его треки и шаг на каждый трек (по порядку источника).
#[derive(Debug, Clone, Serialize)]
pub struct ImportResult {
  pub head: ImportHead,
  pub tracks: Vec<Track>,
  pub steps: Vec<ImportStep>,
}

/// Прочитать источник по ссылке (или ref) и подобрать пары. `job` — id задачи из интерфейса:
/// по нему фильтруются события и работает `import_cancel`.
#[tauri::command]
pub async fn import_link(app: tauri::AppHandle, core: State<'_, Arc<Core>>, link: String, job: String) -> Result<ImportResult, String> {
  crate::offline::guard()?;
  let read = tokio::time::timeout(READ_TIMEOUT, core.import_source(&link))
    .await
    .map_err(|_| "Сервис не ответил за минуту — попробуй ещё раз".to_string())
    .and_then(|r| r.map_err(|e| e.to_string()));
  let source = match read {
    Ok(source) => source,
    Err(e) => {
      // отмена, пришедшая во время чтения, больше не нужна
      forget_job(&job);
      return Err(e);
    }
  };
  let _ = app.emit(PROGRESS_EVENT, Progress::Head { job: &job, head: &source.head, tracks: &source.tracks });
  let steps = core
    .import_match_all(&job, &source.tracks, |step| {
      let _ = app.emit(PROGRESS_EVENT, Progress::Step { job: &job, step });
    })
    .await;
  Ok(ImportResult { head: source.head, tracks: source.tracks, steps })
}

/// Остановить подбор пар («Остановить» на экране импорта или новый импорт).
#[tauri::command]
pub fn import_cancel(job: String) {
  cancel(&job);
}

/// Сохранить найденное смешанным плейлистом. `source` — `head.source` (ref или адрес страницы):
/// тот же источник второй раз не создаёт копию, а дописывает в прежний плейлист новые треки.
#[tauri::command]
pub fn import_create(
  db: State<'_, Db>, name: String, source: String, tracks: Vec<Track>, scope_token: String,
) -> Result<Playlist, String> {
  let name: String = name.trim().chars().take(MAX_NAME_CHARS).collect();
  if name.is_empty() {
    return Err("Назови плейлист".into());
  }
  if tracks.is_empty() {
    return Err("Переносить нечего: ни один трек не нашёлся".into());
  }
  commit_import(&PROFILE_REVIEWS, &db, &scope_token, &source, &name, &tracks)
}

/// Поколение проверяется под тем же замком, что вход и выход. До конца записи
/// сменить аккаунт нельзя. Сетевые запросы и подбор треков проходят до захвата.
pub(crate) fn commit_import(
  reviews: &Reviews, db: &Db, scope_token: &str, source: &str, name: &str, tracks: &[Track],
) -> Result<Playlist, String> {
  reviews.with_expected_owner(scope_token, |_| {
    let mut store = db.0.lock().map_err(|_| ProfileError::Unavailable)?;
    let result = save_import(&mut store, source, name, tracks)
      .and_then(|id| store.playlist(&id))
      .map_err(|e| e.to_string())
      .and_then(|p| p.ok_or_else(|| "плейлист пропал".into()));
    Ok(result)
  }).map_err(|e| e.code().to_owned())?
}

/// Треки — в кэш, плейлист с `source_ref = source`: новый или уже перенесённый (дописать недостающее).
/// Общий путь «Перенести в Sonar» фантомного плейлиста и импорта по ссылке.
pub fn save_import(store: &mut Store, source: &str, name: &str, tracks: &[Track]) -> anyhow::Result<String> {
  let mut refs = unique_refs(tracks);
  let existing = store.playlist_by_source(source)?;
  if let Some(id) = &existing {
    let old = store.playlist(id)?.and_then(|p| p.tracks).unwrap_or_default();
    let have: std::collections::HashSet<&str> = old.iter().map(|t| t.track.ref_.as_str()).collect();
    refs.retain(|r| !have.contains(r.as_str()));
  } else {
    anyhow::ensure!(!refs.is_empty(), "Переносить нечего: ни один трек не нашёлся");
  }
  store.write_source_playlist(existing, name, &refs, source, tracks)
}

/// ref по порядку без повторов: две строки источника могут найти один и тот же трек.
fn unique_refs(tracks: &[Track]) -> Vec<String> {
  let mut seen = std::collections::HashSet::new();
  tracks.iter().filter(|t| seen.insert(t.ref_.as_str())).map(|t| t.ref_.clone()).collect()
}

#[cfg(test)]
mod tests {
  use super::*;

  fn track(r: &str) -> Track {
    Track {
      ref_: r.into(),
      title: format!("t {r}"),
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
    }
  }

  #[test]
  fn queued_import_rejects_switch_back_and_same_account_relogin() {
    use crate::settings_profile_v2_scope::Owner;
    let reviews = Reviews::default();
    let db = Db(std::sync::Mutex::new(Store::memory().unwrap()));
    let owner = |id: &str| Owner::Account { namespace: "fixture".into(), id: id.into() };
    let stamp = || reviews.with_runtime_owner(|_, token| Ok(token.to_owned())).unwrap();
    let save = |token: &str| commit_import(&reviews, &db, token, "scpl:1", "Список", &[track("sc:1")]);
    assert_eq!(save(&stamp()).unwrap_err(), "profile_unavailable");
    reviews.change(owner("A")).unwrap();
    let mut queued = stamp();
    for next in [owner("B"), owner("A"), owner("A"), Owner::Guest] {
      let previous = stamp();
      reviews.change(next).unwrap();
      assert_eq!(save(&queued).unwrap_err(), "profile_stale");
      assert_eq!(save(&previous).unwrap_err(), "profile_stale");
      let store = db.0.lock().unwrap();
      assert!(!store.playlist_source_seen("scpl:1").unwrap());
      assert!(store.tracks(&["sc:1".into()]).unwrap().is_empty());
      assert!(!store.has_unpushed().unwrap());
    }
    queued = stamp();
    let guest = save(&queued).unwrap();
    assert_eq!(guest.track_count, 1);
    reviews.change(owner("A")).unwrap();
    assert_eq!(save(&queued).unwrap_err(), "profile_stale");
    assert_eq!(save(&stamp()).unwrap(), guest);
  }

  #[test]
  fn unique_refs_keep_first_order() {
    let refs = unique_refs(&[track("sc:1"), track("ym:2"), track("sc:1")]);
    assert_eq!(refs, vec!["sc:1".to_string(), "ym:2".to_string()]);
  }

  #[test]
  fn same_source_appends_instead_of_copy() {
    let mut store = Store::memory().unwrap();
    let src = "https://music.apple.com/us/playlist/x/pl.1";
    let first = save_import(&mut store, src, "Микс", &[track("sc:1"), track("ym:2")]).unwrap();
    let again = save_import(&mut store, src, "Другое имя", &[track("ym:2"), track("yt:3")]).unwrap();
    assert_eq!(first, again);
    let p = store.playlist(&first).unwrap().unwrap();
    assert_eq!(p.name, "Микс");
    let refs: Vec<String> = p.tracks.unwrap().into_iter().map(|t| t.track.ref_).collect();
    assert_eq!(refs, vec!["sc:1", "ym:2", "yt:3"]);
  }

  #[tokio::test]
  async fn reimport_after_restart_keeps_local_edits_and_has_no_spurious_sync() {
    let dir = crate::local::fixtures::temp_dir("import-restart");
    let db = dir.join("library.db");
    let mut store = Store::open(&db).unwrap();
    let source = "scpl:42";
    let id = save_import(&mut store, source, "Список", &[track("sc:1"), track("ym:2")]).unwrap();
    let other = save_import(&mut store, "scpl:43", "Второй", &[track("sc:1")]).unwrap();
    store.update_playlist(&id, Some("Своё имя"), None).unwrap();
    store.set_like("sc:1", true).unwrap();
    store.offline_put("sc:1", "fixture", "audio/mpeg", 100, crate::store::OFFLINE_KIND_PINNED).unwrap();
    let original = store.playlist(&id).unwrap().unwrap();
    store.mark_pushed(store.pending_ops(500).unwrap().upto).unwrap();
    let core = Core::with_soundcloud(crate::providers::soundcloud::Creds {
      client_id: "fixture".into(), oauth_token: None,
    });
    assert!(core.status().await.soundcloud.connected);
    core.disconnect_with("soundcloud", |key| {
      assert_eq!(key, "soundcloud");
      Ok(())
    }).await.unwrap();
    assert!(!core.status().await.soundcloud.connected);
    assert_eq!(store.playlist(&id).unwrap().unwrap(), original);
    drop(store);

    let mut store = Store::open(&db).unwrap();
    assert!(!store.has_unpushed().unwrap());
    for partial in [vec![], vec![track("ym:2")], vec![track("sc:1"), track("sc:1"), track("ym:2")]] {
      assert_eq!(save_import(&mut store, source, "Источник", &partial).unwrap(), id);
      assert!(store.pending_ops(500).unwrap().ops.is_empty());
      assert_eq!(store.playlist(&id).unwrap().unwrap(), original);
    }
    assert_eq!(store.playlist(&other).unwrap().unwrap().track_count, 1);
    assert_eq!(store.likes("track").unwrap()[0].0, "sc:1");
    assert_eq!(store.offline_pinned_refs().unwrap(), ["sc:1"]);
    drop(store);
    std::fs::remove_dir_all(dir).unwrap();
  }
}
