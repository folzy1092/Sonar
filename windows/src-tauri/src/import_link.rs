//! Команды импорта плейлиста по ссылке (этап 5, логика — `services/import.rs`): прочитать и сверить
//! (шаги — событием `import:progress`), отменить, сохранить итог смешанным плейлистом Sonar.

use crate::commands::Db;
use crate::providers::Track;
use crate::services::import::{cancel, ImportRun, ImportHead, ImportStep};
use crate::services::Core;
use crate::store::{Playlist, import::STALE_IMPORT};
use crate::settings_profile::PROFILE_REVIEWS;
use crate::settings_profile_v2_scope::Reviews;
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
pub async fn import_link(app: tauri::AppHandle, core: State<'_, Arc<Core>>, link: String, job: String, scope_token: String) -> Result<ImportResult, String> {
  crate::offline::guard()?;
  check_scope(&scope_token)?;
  let run = ImportRun::begin(&job).map_err(|e| e.to_string())?;
  let source = tokio::select! {
    biased;
    _ = run.wait() => return Err("Поиск остановлен".into()),
    result = tokio::time::timeout(READ_TIMEOUT, core.import_source(&link)) =>
      result.map_err(|_| "Сервис не ответил за минуту — попробуй ещё раз".to_string())?
        .map_err(|e| e.to_string())?,
  };
  check_scope(&scope_token)?;
  let _ = app.emit(PROGRESS_EVENT, Progress::Head { job: &job, head: &source.head, tracks: &source.tracks });
  let rows = source.tracks.iter().cloned().enumerate().collect();
  let steps = match_rows(&app, &core, &job, &scope_token, &run, rows).await?;
  Ok(ImportResult { head: source.head, tracks: source.tracks, steps })
}

/// Дочитать незавершённые строки того же снимка с исходными номерами. Источник повторно не читаем.
#[tauri::command]
pub async fn import_retry(app: tauri::AppHandle, core: State<'_, Arc<Core>>, job: String, scope_token: String,
  rows: Vec<(usize, Track)>) -> Result<Vec<ImportStep>, String> {
  crate::offline::guard()?;
  check_scope(&scope_token)?;
  let run = ImportRun::begin(&job).map_err(|e| e.to_string())?;
  match_rows(&app, &core, &job, &scope_token, &run, rows).await
}

async fn match_rows(app: &tauri::AppHandle, core: &Core, job: &str, scope_token: &str,
  run: &ImportRun, rows: Vec<(usize, Track)>) -> Result<Vec<ImportStep>, String> {
  let steps = core
    .import_match_all(run, rows, |step| {
      if check_scope(scope_token).is_err() {
        cancel(job);
        return;
      }
      let _ = app.emit(PROGRESS_EVENT, Progress::Step { job, step });
    })
    .await;
  check_scope(scope_token)?;
  Ok(steps)
}

/// Остановить подбор пар («Остановить» на экране импорта или новый импорт).
#[tauri::command]
pub fn import_cancel(job: String) {
  cancel(&job);
}

/// Сохранить найденное смешанным плейлистом. `source` — `head.source` (ref или адрес страницы):
/// тот же источник второй раз не создаёт копию, а дописывает в прежний плейлист новые треки.
#[tauri::command]
pub fn import_create(db: State<'_, Db>, name: String, source: String, tracks: Vec<Track>, scope_token: String, stamp: Option<String>, keep_repeats: Option<bool>, save_only: Option<bool>) -> Result<Playlist, String> {
  let name: String = name.trim().chars().take(MAX_NAME_CHARS).collect();
  if name.is_empty() {
    return Err("Назови плейлист".into());
  }
  if tracks.is_empty() {
    return Err("Переносить нечего: ни один трек не нашёлся".into());
  }
  // Ordinary save is idempotent and never appends to someone else's shared copy,
  // even when a second window or sync inserted it after the last UI read.
  if save_only == Some(true) {
    if stamp.is_some() || source.is_empty() { return Err(crate::store::import::COPY_CHANGED.to_owned()); }
    return scoped_db(&db, &scope_token, |store, _, current| {
      let id = store.save_source_copy(&scope_token, current, &source, &name, &tracks)?;
      store.playlist(&id)?.ok_or_else(||anyhow::anyhow!("import_changed"))
    });
  }
  if let Some(stamp) = stamp {
    return scoped_db(&db,&scope_token,|store,owner,current| {
      let id = store.import_reviewed(&scope_token,current,Some(&source),&name,&tracks,Some((owner,&stamp,keep_repeats.unwrap_or(false))))?;
      store.playlist(&id)?.ok_or_else(||anyhow::anyhow!("import_changed"))
    });
  }
  commit_import(&PROFILE_REVIEWS, &db, &scope_token, Some(&source), &name, &tracks)
}

pub(crate) fn check_scope(token: &str) -> Result<(), String> {
  PROFILE_REVIEWS.with_expected_owner(token, |_| Ok(())).map_err(|_| STALE_IMPORT.to_owned())
}

/// Порядок блокировок совпадает со входом и выходом. Вызов провайдера остаётся вне обеих.
pub(crate) fn commit_import(
  owners: &Reviews, db: &Db, expected: &str, source: Option<&str>, name: &str, tracks: &[Track],
) -> Result<Playlist, String> {
  owners.with_scoped_owner(|_, current| {
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(store.import_tracks(expected, current, source, name, tracks)
      .and_then(|id| store.playlist(&id)?.ok_or_else(|| anyhow::anyhow!("плейлист пропал")))
      .map_err(|e| e.to_string()))
  }).map_err(|_| STALE_IMPORT.to_owned())?
}

/// Блокировка поколения удерживается до конца SQLite-транзакции, в том же порядке, что при входе.
fn commit_saved_removal(owners: &Reviews, db: &Db, token: &str, id: &str, source: &str, revision: &str, updated: i64) -> Result<(), String> {
  owners.with_expected_owner(token, |_| {
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(store.remove_saved_copy(id, source, revision, updated).map_err(|e| e.to_string()))
  }).map_err(|_| STALE_IMPORT.to_owned())?
}

#[tauri::command]
pub fn remove_saved_playlist(db: State<'_, Db>, scope_token: String, id: String, source: String, revision: String, updated_at: i64) -> Result<(), String> {
  commit_saved_removal(&PROFILE_REVIEWS, &db, &scope_token, &id, &source, &revision, updated_at)
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::settings_profile_v2_scope::Owner;
  use crate::store::Store;

  fn save_import(store: &mut Store, source: &str, name: &str, tracks: &[Track]) -> anyhow::Result<String> {
    store.import_tracks("scope", "scope", Some(source), name, tracks)
  }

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
      release_year: None,
    }
  }

  #[test]
  fn queued_saved_removal_guards_generation_source_and_reviewed_row() {
    let owners = Reviews::default();
    let db = Db(std::sync::Mutex::new(Store::memory().unwrap()));
    let account = |id: &str| Owner::Account { namespace: "fixture".into(), id: id.into() };
    owners.change(account("a")).unwrap();
    let stamp = || owners.with_scoped_owner(|_, token| Ok(token.to_owned())).unwrap();
    let old = stamp();
    let save = |src: &str| commit_import(&owners, &db, &stamp(), Some(src), "Одно имя", &[track("sc:1")]).unwrap();
    let p = save("scpl:a");
    let other = save("ympl:a");
    let remove = |token: &str, id: &str, source: &str, rev: &str, updated: i64|
      commit_saved_removal(&owners, &db, token, id, source, rev, updated);
    owners.change(account("b")).unwrap();
    for owner in [account("a"), account("a"), Owner::Guest, account("a")] {
      assert_eq!(remove(&old, &p.id, "scpl:a", &p.revision, p.updated_at).unwrap_err(), STALE_IMPORT);
      owners.change(owner).unwrap();
    }
    let fresh = stamp();
    assert!(remove(&fresh, &other.id, "scpl:a", &p.revision, p.updated_at).is_err());
    assert!(remove(&fresh, &p.id, "ympl:a", &p.revision, p.updated_at).is_err());
    assert!(remove(&fresh, &p.id, "scpl:a", "bad", p.updated_at).is_err());
    assert!(remove(&fresh, &p.id, "scpl:a", &p.revision, p.updated_at + 1).is_err());
    db.0.lock().unwrap().update_playlist(&p.id, Some("Новое имя"), None).unwrap();
    let edited = db.0.lock().unwrap().playlist(&p.id).unwrap().unwrap();
    assert!(remove(&fresh, &p.id, "scpl:a", &p.revision, edited.updated_at).is_err());
    assert!(remove(&fresh, &p.id, "scpl:a", &edited.revision, edited.updated_at).is_ok());
    assert!(remove(&fresh, &p.id, "scpl:a", &edited.revision, edited.updated_at).is_err());
    assert_eq!(db.0.lock().unwrap().playlist(&other.id).unwrap().unwrap(), other);
  }

  #[test]
  fn queued_import_rejects_switch_back_and_same_account_relogin() {
    use crate::settings_profile_v2_scope::Owner;
    let reviews = Reviews::default();
    let db = Db(std::sync::Mutex::new(Store::memory().unwrap()));
    let owner = |id: &str| Owner::Account { namespace: "fixture".into(), id: id.into() };
    let stamp = || reviews.with_runtime_owner(|_, token| Ok(token.to_owned())).unwrap();
    let save = |token: &str| commit_import(&reviews, &db, token, Some("scpl:1"), "Список", &[track("sc:1")]);
    assert_eq!(save(&stamp()).unwrap_err(), STALE_IMPORT);
    reviews.change(owner("A")).unwrap();
    let mut queued = stamp();
    for next in [owner("B"), owner("A"), owner("A"), Owner::Guest] {
      let previous = stamp();
      reviews.change(next).unwrap();
      assert_eq!(save(&queued).unwrap_err(), STALE_IMPORT);
      assert_eq!(save(&previous).unwrap_err(), STALE_IMPORT);
      let store = db.0.lock().unwrap();
      assert!(!store.playlist_source_seen("scpl:1").unwrap());
      assert!(store.tracks(&["sc:1".into()]).unwrap().is_empty());
      assert!(!store.has_unpushed().unwrap());
    }
    queued = stamp();
    let guest = save(&queued).unwrap();
    assert_eq!(guest.track_count, 1);
    reviews.change(owner("A")).unwrap();
    assert_eq!(save(&queued).unwrap_err(), STALE_IMPORT);
    assert_eq!(save(&stamp()).unwrap(), guest);
  }

  #[test]
  fn late_provider_result_cannot_cross_accounts_or_relogin() {
    let owners = Reviews::default();
    let db = Db(std::sync::Mutex::new(Store::memory().unwrap()));
    let account = |id: &str| Owner::Account { namespace: "test".into(), id: id.into() };
    owners.change(account("A")).unwrap();
    let token = owners.with_scoped_owner(|_, current| Ok(current.to_owned())).unwrap();
    let result = [track("sc:1"), track("ym:2"), track("sc:1")];
    for owner in [account("B"), account("A"), Owner::Unknown, Owner::Guest] {
      owners.change(owner).unwrap();
      assert_eq!(commit_import(&owners, &db, &token, Some("scpl:1"), "Тест", &result).unwrap_err(), STALE_IMPORT);
      assert_eq!(commit_import(&owners, &db, &token, None, "Сет", &result).unwrap_err(), STALE_IMPORT);
      let store = db.0.lock().unwrap();
      assert!(store.playlists().unwrap().is_empty());
      assert!(store.tracks(&["sc:1".into(), "ym:2".into()]).unwrap().is_empty());
      assert!(!store.has_unpushed().unwrap());
    }
    let fresh = owners.with_scoped_owner(|_, t| Ok(t.to_owned())).unwrap();
    let p = commit_import(&owners, &db, &fresh, Some("scpl:1"), "Тест", &result).unwrap();
    let copy = commit_import(&owners, &db, &fresh, None, "Копия", &result).unwrap();
    assert_eq!(copy.track_count, 3);
    assert!(copy.source_ref.is_none());
    let rows = copy.tracks.unwrap();
    assert_ne!(rows[0].item_id, rows[2].item_id);
    assert!(rows[2].item_id.ends_with("_r2"));
    assert_eq!(p.tracks.unwrap().into_iter().map(|t| t.track.ref_).collect::<Vec<_>>(), ["sc:1", "ym:2"]);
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

/// Владелец известен только локальному хранилищу. После повторного входа
/// старый обработчик не может сохранить страницу поверх нового снимка.
#[tauri::command]
pub fn import_checkpoint(db: State<'_, Db>, scope_token: String,
  op: crate::store::import_draft::Checkpoint) -> Result<Option<crate::store::import_draft::Draft>,String> {
  PROFILE_REVIEWS.with_expected_owner(&scope_token, |owner| {
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(store.import_checkpoint(owner,op).map_err(|_| "import_checkpoint".to_string()))
  }).map_err(|_| STALE_IMPORT.to_owned())?
}

/// Перепроверка перед продолжением не запускает новый поиск по готовым строкам.
#[tauri::command]
pub async fn import_refresh(core: State<'_, Arc<Core>>, link: String, scope_token: String)
  -> Result<(ImportHead, Vec<Track>),String> {
  crate::offline::guard()?;
  check_scope(&scope_token)?;
  let source = tokio::time::timeout(READ_TIMEOUT, core.import_source(&link)).await
    .map_err(|_| "Сервис не ответил за минуту — попробуй ещё раз".to_string())?
    .map_err(|e| e.to_string())?;
  check_scope(&scope_token)?;
  Ok((source.head,source.tracks))
}

fn scoped_db<T>(db:&Db, token:&str, run:impl FnOnce(&mut crate::store::Store,&str,&str)->anyhow::Result<T>) -> Result<T,String> {
  PROFILE_REVIEWS.with_scoped_owner(|owner,current| {
    let mut store = db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    if token!=current { return Ok(Err(STALE_IMPORT.to_owned())) }
    Ok(run(&mut store,owner,current).map_err(|e| if e.to_string()=="version_changed" {
      "version_changed".to_owned()
    } else if e.to_string()=="import_changed" {
      "Источник изменился. Проверь список перед импортом.".to_owned()
    } else { "Не удалось выполнить операцию".to_owned() }))
  }).map_err(|_| STALE_IMPORT.to_owned())?
}

#[tauri::command]
pub fn import_preview(db:State<'_,Db>, scope_token:String, source:String, tracks:Vec<Track>, keep_repeats:Option<bool>)
    -> Result<crate::store::import_history::ImportPreview,String> {
  scoped_db(&db,&scope_token,|store,_,_|store.preview_import(&source,&tracks,keep_repeats.unwrap_or(false)))
}

#[tauri::command]
pub fn import_batches(db:State<'_,Db>, scope_token:String, id:String)
    -> Result<Vec<crate::store::import_history::Batch>,String> {
  scoped_db(&db,&scope_token,|store,owner,_|store.import_batches(owner,&id))
}

#[tauri::command]
pub fn import_undo(db:State<'_,Db>, scope_token:String, id:String, batch:String)
    -> Result<crate::store::import_history::Undone,String> {
  scoped_db(&db,&scope_token,|store,owner,_|store.undo_import(owner,&id,&batch))
}

#[tauri::command]
pub fn playlist_versions(db:State<'_,Db>,scope_token:String,id:String,capture:bool)
    ->Result<Vec<crate::store::versions::Version>,String>{
  scoped_db(&db,&scope_token,|s,_,_|s.versions(&id,capture))
}

#[tauri::command]
pub fn review_version(db:State<'_,Db>,scope_token:String,id:String,key:String)
    ->Result<crate::store::versions::Review,String>{
  scoped_db(&db,&scope_token,|s,_,_|s.review_version(&id,&key))
}

#[tauri::command]
pub fn restore_version(db:State<'_,Db>,scope_token:String,id:String,key:String,stamp:String)->Result<(),String>{
  scoped_db(&db,&scope_token,|s,_,_|s.restore_version(&id,&key,&stamp))
}
