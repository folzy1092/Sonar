//! Снимок источника, карточки и строки плейлиста принимаются одной транзакцией.
//! Во время записи вызывающий код удерживает ту же блокировку, что и смена сессии.
use super::{LOCAL_USER, Store, new_id, now_ms};
use crate::providers::Track;
use anyhow::{Result, ensure};
use rusqlite::params;
use std::collections::HashSet;

pub(crate) const STALE_IMPORT: &str = "Аккаунт изменился. Начни перенос заново.";

pub(crate) const COPY_CHANGED: &str = "Плейлист изменился. Открой его заново.";

impl Store {
  /// Убираем только ту обычную привязанную копию, которую слушатель подтвердил.
  /// Проверка и пометка синхронизации атомарны; отказ не продвигает ревизию.
  pub(crate) fn remove_saved_copy(&mut self, id: &str, source: &str, revision: &str, updated: i64) -> Result<()> {
    ensure!(!id.is_empty() && !source.is_empty(), COPY_CHANGED);
    self.remove_reviewed_playlist(id, Some(source), revision, updated, None)
  }

  /// Для явного удаления из медиатеки допускается и совместный плейлист своего владельца.
  /// Ник проверяется вызывающей стороной по текущему подтвержденному аккаунту, не берется из интерфейса.
  pub(crate) fn remove_reviewed_playlist(&mut self, id: &str, source: Option<&str>, revision: &str, updated: i64, shared_owner: Option<&str>) -> Result<()> {
    let expected = revision.parse::<i64>().ok().filter(|n| n.to_string() == revision)
      .ok_or_else(|| anyhow::anyhow!(COPY_CHANGED))?;
    let tx = self.db.transaction()?;
    let raw_collab: Option<String> = if let Some(owner) = shared_owner {
      let raw: String = tx.query_row("SELECT collab_json FROM playlists WHERE id=?1 AND user_id=?2", params![id, LOCAL_USER], |r|r.get(0))?;
      let collab: super::Collab = serde_json::from_str(&raw)?;
      ensure!(collab.owner.as_ref().is_some_and(|m| m.username == owner) && !owner.is_empty(), COPY_CHANGED);
      Some(raw)
    } else { None };
    let rev: i64 = tx.query_row("UPDATE sync_rev SET value=value+1 WHERE id=1 RETURNING value", [], |r| r.get(0))?;
    let n = tx.execute(
      "UPDATE playlists SET deleted=1, updated_at=?6, rev=?7 WHERE user_id=?1 AND id=?2 AND source_ref IS ?3
       AND rev=?4 AND updated_at=?5 AND deleted=0 AND collab_json IS ?8",
      params![LOCAL_USER, id, source, expected, updated, now_ms(), rev, raw_collab],
    )?;
    ensure!(n == 1, COPY_CHANGED);
    tx.commit()?;
    Ok(())
  }

  /// Проверенный импорт дописывает отсутствующие строки. Повторное сохранение
  /// источника не меняет ни существующую копию, ни ее карточки.
  pub(crate) fn save_source_copy(&mut self, expected: &str, current: &str, source: &str, name: &str, tracks: &[Track]) -> Result<String> {
    ensure!(!source.is_empty(), COPY_CHANGED);
    self.write_import(expected, current, Some(source), name, tracks, None, true)
  }

  pub(crate) fn import_tracks(
    &mut self, expected: &str, current: &str, source: Option<&str>, name: &str, tracks: &[Track],
  ) -> Result<String> {
    self.import_reviewed(expected,current,source,name,tracks,None)
  }

  pub(crate) fn import_reviewed(
    &mut self, expected: &str, current: &str, source: Option<&str>, name: &str, tracks: &[Track],
    review: Option<(&str, &str, bool)>,
  ) -> Result<String> {
    self.write_import(expected, current, source, name, tracks, review, false)
  }

  fn write_import(
    &mut self, expected: &str, current: &str, source: Option<&str>, name: &str, tracks: &[Track],
    review: Option<(&str, &str, bool)>, save_only: bool,
  ) -> Result<String> {
    let tx = self.db.transaction()?;
    ensure!(!expected.is_empty() && expected == current, STALE_IMPORT);
    let planned = if let Some((_,stamp,keep_repeats)) = review {
      let plan = super::import_history::preview(&tx,source.unwrap_or_default(),tracks,keep_repeats)?;
      ensure!(plan.stamp == stamp, "import_changed");
      Some(plan)
    } else { None };
    let existing=super::import_history::find_copy(&tx,source)?;
    if save_only && let Some(id) = existing.as_ref() {
      tx.commit()?;
      return Ok(id.clone());
    }
    Self::upsert_tracks_on(&tx, tracks)?;
    let id = existing.clone().unwrap_or_else(|| new_id("pl"));
    let mut seen = HashSet::new();
    let mut position: Option<f64> = None;
    if existing.is_some() {
      let mut rows = tx.prepare("SELECT ref, position FROM playlist_items WHERE playlist_id=?1 AND deleted=0")?;
      for row in rows.query_map([&id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, f64>(1)?)))? {
        let (track, pos) = row?;
        if planned.is_none() { seen.insert(track); }
        position = Some(position.map_or(pos, |old| old.max(pos)));
      }
    }
    let added: Vec<_> = if let Some(plan) = planned {
      ensure!(plan.playlist == existing, "import_changed");
      plan.added.into_iter().map(|i| &tracks[i]).collect()
    } else {
      tracks.iter().filter(|t| source.is_none() || seen.insert(t.ref_.clone())).collect()
    };
    // Повтор того же импорта обновляет только кэш, без лишней операции синхронизации.
    if existing.is_none() || !added.is_empty() {
      let now = now_ms();
      let rev: i64 = tx.query_row("UPDATE sync_rev SET value=value+1 WHERE id=1 RETURNING value", [], |r| r.get(0))?;
      if existing.is_some() {
        tx.execute("UPDATE playlists SET updated_at=?2,rev=?3 WHERE id=?1", params![id,now,rev])?;
      } else {
        tx.execute("INSERT INTO playlists (id,user_id,name,source_ref,created_at,updated_at,rev) VALUES (?1,?2,?3,?4,?5,?5,?6)",
          params![id,LOCAL_USER,name.trim(),source,now,rev])?;
      }
      let batch = new_id("im");
      if let Some((owner,_,_)) = review {
        tx.execute("INSERT INTO import_batches(id,owner,playlist_id,rev,created_at,created) VALUES (?1,?2,?3,?4,?5,?6)",
          params![batch,owner,id,rev,now,existing.is_none()])?;
      }
      let first = position.map_or(0.0, |p| p + 1.0);
      let mut insert = tx.prepare("INSERT INTO playlist_items (id,playlist_id,ref,position,added_at,rev) VALUES (?1,?2,?3,?4,?5,?6)")?;
      let mut occurrences = std::collections::HashMap::new();
      for (i, track) in added.iter().enumerate() {
        // Копия сета создаётся сразу целиком. Повтор в ней имеет общий для клиентов ключ.
        let key = if source.is_none() { super::initial_item_id(&id, &track.ref_, &mut occurrences) } else { new_id("pi") };
        insert.execute(params![key,id,track.ref_,first + i as f64,now,rev])?;
        if review.is_some() {
          tx.execute("INSERT INTO import_entries(batch_id,item_id,ref) VALUES(?1,?2,?3)",params![batch,key,track.ref_])?;
        }
      }
    }
    tx.commit()?;
    Ok(id)
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use super::super::stub_track;

  #[test]
  fn localized_apple_links_preserve_legacy_copies_and_do_not_mix_storefronts() {
    let mut store=Store::memory().unwrap();
    let first=store.import_tracks("a","a",Some("https://music.apple.com/gb/album/old/42"),"Original",&[stub_track("sc:1")]).unwrap();
    let canonical="https://music.apple.com/gb/album/-/42";
    let next=store.import_tracks("a","a",Some(canonical),"Renamed",&[stub_track("sc:2")]).unwrap();
    assert_eq!(first,next); assert_eq!(store.playlist(&first).unwrap().unwrap().track_count,2);
    let us=store.import_tracks("a","a",Some("https://music.apple.com/us/album/old/42"),"Other",&[stub_track("sc:1")]).unwrap();
    assert_ne!(first,us);
  }
  #[test]
  fn shared_or_unknown_collaboration_never_removes_copy_or_advances_revision() {
    let mut store = Store::memory().unwrap();
    let id = store.import_tracks("a", "a", Some("ympl:1"), "Один", &[stub_track("ym:1")]).unwrap();
    let p = store.playlist(&id).unwrap().unwrap();
    let rev = |s: &Store| s.db.query_row("SELECT value FROM sync_rev WHERE id=1", [], |r| r.get::<_, i64>(0)).unwrap();
    let original = rev(&store);
    for metadata in [r#"{"owner":{"username":"test"},"collaborators":[]}"#, "{}", "bad"] {
      store.db.execute("UPDATE playlists SET collab_json=?1 WHERE id=?2", params![metadata,id]).unwrap();
      assert!(store.remove_saved_copy(&id, "ympl:1", &p.revision, p.updated_at).is_err());
      assert_eq!(rev(&store), original);
      assert_eq!(store.playlist(&id).unwrap().unwrap().track_count, 1);
    }
  }

  #[test]
  fn shared_list_keeps_explicit_owner_delete_but_not_ordinary_remove_or_wrong_owner() {
    let mut store = Store::memory().unwrap();
    let id = store.save_source_copy("fixture", "fixture", "scpl:12", "Общий", &[stub_track("sc:12")]).unwrap();
    let p = store.playlist(&id).unwrap().unwrap();
    store.db.execute("UPDATE playlists SET collab_json=?1 WHERE id=?2",
      params![r#"{"owner":{"username":"owner"},"collaborators":[{"username":"guest"}]}"#,id]).unwrap();
    for actor in [None, Some("guest")] {
      assert!(store.remove_reviewed_playlist(&id, Some("scpl:12"), &p.revision, p.updated_at, actor).is_err());
    }
    assert!(store.remove_reviewed_playlist(&id, Some("scpl:12"), &p.revision, p.updated_at, Some("owner")).is_ok());
    assert!(store.playlist(&id).unwrap().is_none());
  }

  #[test]
  fn repeated_save_after_another_window_or_sync_never_appends_to_their_copy() {
    let mut store = Store::memory().unwrap();
    let id = store.save_source_copy("a", "a", "scpl:1", "Один", &[stub_track("sc:1")]).unwrap();
    store.db.execute("UPDATE playlists SET collab_json=?1 WHERE id=?2",
      params![r#"{"owner":{"username":"someone"},"collaborators":[{"username":"fixture"}]}"#,id]).unwrap();
    let before = store.playlist(&id).unwrap().unwrap();
    assert!(store.save_source_copy("old", "a", "scpl:1", "Другой", &[stub_track("sc:2")]).is_err());
    assert_eq!(store.save_source_copy("a", "a", "scpl:1", "Другой", &[stub_track("sc:2")]).unwrap(), id);
    assert_eq!(store.playlist(&id).unwrap().unwrap(), before);
    assert!(store.tracks(&["sc:2".into()]).unwrap().is_empty());
  }

  #[test]
  fn abort_mid_import_rolls_back_cache_header_rows_and_revision() {
    let mut s = Store::memory().unwrap();
    let initial = s.import_tracks("a", "a", Some("existing"), "Плейлист", &[stub_track("sc:1")]).unwrap();
    let before = s.playlist(&initial).unwrap().unwrap();
    let revision = |s: &Store| s.db.query_row("SELECT value FROM sync_rev WHERE id=1", [], |r| r.get::<_,i64>(0)).unwrap();
    let rev = revision(&s);
    s.db.execute_batch("CREATE TEMP TRIGGER fail_import BEFORE INSERT ON playlist_items WHEN NEW.ref='sc:3'
      BEGIN SELECT RAISE(ABORT,'test abort'); END;").unwrap();
    for source in ["existing", "new"] {
      let result = s.import_tracks("a", "a", Some(source), "Импорт", &[stub_track("sc:2"), stub_track("sc:3")]);
      assert!(result.unwrap_err().to_string().contains("test abort"));
      assert_eq!(s.playlist(&initial).unwrap().unwrap(), before);
      assert!(s.playlist_by_source("new").unwrap().is_none());
      assert!(s.tracks(&["sc:2".into(), "sc:3".into()]).unwrap().is_empty());
      assert_eq!(revision(&s), rev);
    }
  }
}
