//! Календарь берёт только локальные прослушивания. Время, длительность и состав
//! артистов достаточны для расчёта. Пути файлов, URL и контекст не нужны.
use super::{initial_item_id, new_id, now_ms, Store, LOCAL_USER};
use crate::providers::ArtistRef;
use anyhow::{ensure, Result};
use rusqlite::{params, OptionalExtension};
use serde::Serialize;
use std::collections::{HashMap, HashSet};

const HIDDEN: &str = "privacy.hidden_playlists";
const PAGE: usize = 512;

#[derive(Debug, Serialize)]
pub(crate) struct ListeningRow {
  id: i64,
  #[serde(rename = "ref")]
  ref_: String,
  played_at: i64,
  listened_ms: i64,
  original_ms: i64,
  excluded: bool,
  title: Option<String>,
  artist: String,
  artists: Vec<String>,
}

#[derive(Debug, Serialize)]
pub(crate) struct ListeningPage {
  rows: Vec<ListeningRow>,
  through: i64,
  more: bool,
}

#[derive(Debug, serde::Deserialize)]
pub(crate) struct ListeningEdit {
  id: i64,
  #[serde(rename = "ref")]
  ref_: String,
  played_at: i64,
  expected_ms: i64,
  expected_excluded: bool,
  listened_ms: i64,
  excluded: bool,
}

impl Store {
  /// Новые записи во время чтения оставляем следующему снимку.
  pub(crate) fn listening_page(&self, after: i64, through: Option<i64>) -> Result<ListeningPage> {
    let through = match through {
      Some(id) => id,
      None => self.db.query_row("SELECT COALESCE(MAX(id),0) FROM plays WHERE user_id=?1", [LOCAL_USER], |r| r.get(0))?,
    };
    let mut st = self.db.prepare(
      "SELECT p.id, p.ref, p.played_at, p.listened_ms, t.title, p.artist, t.artists_json, p.original_ms, p.excluded
       FROM listening_corrected p LEFT JOIN tracks t ON t.ref=p.ref
       WHERE p.user_id=?1 AND p.id>?2 AND p.id<=?3 AND p.listened_ms>0 AND p.played_at>=0
       ORDER BY p.id LIMIT ?4",
    )?;
    let mut rows = st.query_map(params![LOCAL_USER, after, through, PAGE as i64 + 1], |r| {
      let credits: Option<String> = r.get(6)?;
      let artists = credits.and_then(|json| serde_json::from_str::<Vec<ArtistRef>>(&json).ok())
        .unwrap_or_default().into_iter().map(|a| a.name).collect();
      Ok(ListeningRow {
        id: r.get(0)?, ref_: r.get(1)?, played_at: r.get(2)?, listened_ms: r.get(3)?,
        title: r.get(4)?, artist: r.get(5)?, artists, original_ms: r.get(7)?, excluded: r.get(8)?,
      })
    })?.collect::<rusqlite::Result<Vec<_>>>()?;
    let more = rows.len() > PAGE;
    rows.truncate(PAGE);
    Ok(ListeningPage { rows, through, more })
  }

  /// Сохраняем накладку только для просмотренной записи. Удаление накладки
  /// возвращает исходное время. Синхронизация видит только оригинал в plays.
  pub(crate) fn edit_listening(&mut self, edit: &ListeningEdit) -> Result<()> {
    let tx = self.db.transaction()?;
    let original: i64 = tx.query_row(
      "SELECT original_ms FROM listening_corrected WHERE id=?1 AND user_id=?2 AND ref=?3
       AND played_at=?4 AND listened_ms=?5 AND excluded=?6",
      params![edit.id, LOCAL_USER, edit.ref_, edit.played_at, edit.expected_ms, edit.expected_excluded], |r| r.get(0),
    )?;
    let latest = now_ms().saturating_sub(edit.played_at).max(original);
    ensure!(edit.listened_ms > 0 && edit.listened_ms <= latest, "Неверная длительность");
    if !edit.excluded && edit.listened_ms == original {
      tx.execute("DELETE FROM listening_edits WHERE play_id=?1", [edit.id])?;
    } else {
      let ms = (edit.listened_ms != original).then_some(edit.listened_ms);
      tx.execute(
        "INSERT INTO listening_edits (play_id,listened_ms,excluded) VALUES (?1,?2,?3)
         ON CONFLICT(play_id) DO UPDATE SET listened_ms=?2,excluded=?3", params![edit.id, ms, edit.excluded],
      )?;
    }
    tx.commit()?;
    Ok(())
  }

  /// Настройку и новый список сохраняем вместе. У настройки меньший rev, поэтому
  /// даже при разделении на порции синхронизация отправит её раньше плейлиста.
  pub(crate) fn save_returns(&mut self, name: &str, refs: &[String]) -> Result<String> {
    ensure!(!name.trim().is_empty() && !refs.is_empty(), "Пустой список");
    let tx = self.db.transaction()?;
    let raw: Option<String> = tx.query_row(
      "SELECT value_json FROM settings WHERE user_id=?1 AND key=?2", params![LOCAL_USER, HIDDEN], |r| r.get(0),
    ).optional()?;
    let mut hidden: Vec<String> = serde_json::from_str(raw.as_deref().unwrap_or("[]"))?;
    let id = new_id("pl");
    hidden.push(id.clone());
    let now = now_ms();
    let rev: i64 = tx.query_row("UPDATE sync_rev SET value=value+2 WHERE id=1 RETURNING value", [], |r| r.get(0))?;
    tx.execute(
      "INSERT INTO settings (user_id,key,value_json,client_ts,rev) VALUES (?1,?2,?3,?4,?5)
       ON CONFLICT(user_id,key) DO UPDATE SET value_json=?3,client_ts=?4,rev=?5",
      params![LOCAL_USER, HIDDEN, serde_json::to_string(&hidden)?, now, rev - 1],
    )?;
    tx.execute(
      "INSERT INTO playlists (id,user_id,name,created_at,updated_at,rev) VALUES (?1,?2,?3,?4,?4,?5)",
      params![id, LOCAL_USER, name.trim(), now, rev],
    )?;
    {
      let mut eligible = tx.prepare(
        "SELECT EXISTS(SELECT 1 FROM plays WHERE user_id=?1 AND ref=?2 AND listened_ms>0 LIMIT 1 OFFSET 1)",
      )?;
      let mut insert = tx.prepare(
        "INSERT INTO playlist_items (id,playlist_id,ref,position,added_at,rev) VALUES (?1,?2,?3,?4,?5,?6)",
      )?;
      let mut occurrences = HashMap::new();
      let mut seen = HashSet::new();
      for (position, track) in refs.iter().enumerate() {
        ensure!(seen.insert(track) && eligible.query_row(params![LOCAL_USER, track], |r| r.get::<_,bool>(0))?,
          "История изменилась");
        insert.execute(params![initial_item_id(&id, track, &mut occurrences), id, track, position as f64, now, rev])?;
      }
    }
    tx.commit()?;
    self.backup_settings();
    Ok(id)
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::json;

  fn add(s: &Store, t: i64) {
    s.db.execute("INSERT INTO plays(user_id,ref,artist,played_at,listened_ms) VALUES(?1,'sc:1','A',?2,50000)",
      params![LOCAL_USER, t]).unwrap();
  }

  #[test]
  fn listening_snapshot_uses_id_and_survives_missing_metadata() {
    let s = Store::memory().unwrap();
    for i in 0..=PAGE { add(&s, i as i64 * 1000); }
    let first = s.listening_page(0, None).unwrap();
    assert!(first.more);
    assert_eq!(first.rows.len(), PAGE);
    add(&s, 999_999);
    let last = s.listening_page(first.rows.last().unwrap().id, Some(first.through)).unwrap();
    assert!(!last.more);
    assert_eq!(last.rows.len(), 1);
    assert!(last.rows[0].title.is_none());
    assert!(last.rows[0].artists.is_empty());
  }

  #[test]
  fn listening_private_setting_precedes_playlist_in_first_push() {
    let mut s = Store::memory().unwrap();
    add(&s, 1);
    add(&s, 40 * 86_400_000);
    s.set_setting(HIDDEN, &json!(["existing"])).unwrap();
    let id = s.save_returns("Возвращения", &["sc:1".into()]).unwrap();
    let expected = json!(["existing", id]);
    assert_eq!(s.setting(HIDDEN).unwrap().unwrap(), expected);
    let pl = s.playlist(&id).unwrap().unwrap();
    assert!(!pl.hidden);
    assert_eq!(pl.track_count, 1);
    let ops = s.pending_ops(1).unwrap().ops;
    assert_eq!(ops.len(), 1);
    assert_eq!(ops[0].key, HIDDEN);
    assert_eq!(ops[0].value.as_ref(), Some(&expected));
  }

  #[test]
  fn listening_failure_rolls_back_rows_and_visibility() {
    let mut s = Store::memory().unwrap();
    s.set_setting(HIDDEN, &json!(["existing"])).unwrap();
    add(&s, 1);
    add(&s, 40 * 86_400_000);
    assert!(s.save_returns("Тест", &["sc:1".into(), "sc:2".into()]).is_err());
    assert!(s.playlists().unwrap().is_empty());
    assert_eq!(s.setting(HIDDEN).unwrap().unwrap(), json!(["existing"]));
  }

  #[test]
  fn listening_edit_keeps_original_stats_and_recommendations_separate() {
    let mut s = Store::memory().unwrap();
    let at = now_ms() - 180_000;
    add(&s, at);
    let row = s.listening_page(0,None).unwrap().rows.remove(0);
    let mut edit = ListeningEdit { id: row.id, ref_: row.ref_, played_at: at, expected_ms: 50_000,
      expected_excluded: false, listened_ms: 15_000, excluded: true };
    s.edit_listening(&edit).unwrap();
    assert!(s.edit_listening(&edit).is_err());
    let changed = s.listening_page(0,None).unwrap().rows.remove(0);
    assert_eq!((changed.listened_ms, changed.original_ms, changed.excluded), (15_000, 50_000, true));
    assert_eq!(s.stats("all",0).unwrap().total_ms, 15_000);
    assert_eq!(s.recent_play_refs(2).unwrap(), vec!["sc:1"]);
    assert!(s.recent_recommendation_refs(2).unwrap().is_empty());
    assert_eq!(s.starter_play_count().unwrap(), 0);
    assert!(s.taste_sources().unwrap().artists.is_empty());
    assert!(s.pending_ops(100).unwrap().ops.is_empty());
    edit.expected_ms = 15_000;
    edit.expected_excluded = true;
    edit.listened_ms = -1;
    assert!(s.edit_listening(&edit).is_err());
    edit.listened_ms = 50_000;
    edit.excluded = false;
    s.edit_listening(&edit).unwrap();
    assert_eq!(s.stats("all",0).unwrap().total_ms, 50_000);
    assert_eq!(s.recent_recommendation_refs(2).unwrap(), vec!["sc:1"]);
    assert_eq!(s.starter_play_count().unwrap(), 1);
    assert_eq!(s.db.query_row("SELECT COUNT(*) FROM listening_edits", [], |r| r.get::<_,i64>(0)).unwrap(),0);
  }
}
