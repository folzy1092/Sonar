//! Снимок источника, карточки и строки плейлиста принимаются одной транзакцией.
//! Во время записи вызывающий код удерживает ту же блокировку, что и смена сессии.
use super::{LOCAL_USER, Store, new_id, now_ms};
use crate::providers::Track;
use anyhow::{Result, ensure};
use rusqlite::{OptionalExtension, params};
use std::collections::HashSet;

pub(crate) const STALE_IMPORT: &str = "Аккаунт изменился. Начни перенос заново.";

impl Store {
  pub(crate) fn import_tracks(
    &mut self, expected: &str, current: &str, source: Option<&str>, name: &str, tracks: &[Track],
  ) -> Result<String> {
    self.import_reviewed(expected,current,source,name,tracks,None)
  }

  pub(crate) fn import_reviewed(
    &mut self, expected: &str, current: &str, source: Option<&str>, name: &str, tracks: &[Track],
    review: Option<(&str, &str, bool)>,
  ) -> Result<String> {
    let tx = self.db.transaction()?;
    ensure!(!expected.is_empty() && expected == current, STALE_IMPORT);
    let planned = if let Some((_,stamp,keep_repeats)) = review {
      let plan = super::import_history::preview(&tx,source.unwrap_or_default(),tracks,keep_repeats)?;
      ensure!(plan.stamp == stamp, "import_changed");
      Some(plan)
    } else { None };
    Self::upsert_tracks_on(&tx, tracks)?;
    let existing: Option<String> = tx.query_row(
      "SELECT id FROM playlists WHERE user_id=?1 AND source_ref=?2 AND deleted=0",
      params![LOCAL_USER, source], |r| r.get(0),
    ).optional()?;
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
