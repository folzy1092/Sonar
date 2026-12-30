//! История поиска (Система → Хранилище, строка поиска): запросы и открытые из поиска результаты —
//! только локально, в синк не идут. Повтор того же запроса или результата поднимает его наверх,
//! храним последние 100.

use super::{now_ms, Store};
use anyhow::Result;
use rusqlite::params;
use serde::{Deserialize, Serialize};

/// Запись истории: `query` — запрос; `result` — открытый трек / исполнитель / альбом / плейлист.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SearchEntry {
  pub kind: String,
  #[serde(default)]
  pub query: String,
  #[serde(rename = "ref", default)]
  pub ref_: Option<String>,
  #[serde(default)]
  pub title: Option<String>,
  #[serde(default)]
  pub subtitle: Option<String>,
  #[serde(default)]
  pub cover_url: Option<String>,
  #[serde(default)]
  pub at: i64,
}

const KEEP: i64 = 100;

impl Store {
  pub fn add_search(&self, owner: &str, e: &SearchEntry) -> Result<()> {
    let query = e.query.trim();
    if crate::providers::links::catalog_address(query) || (e.kind == "query" && query.is_empty()) {
      return Ok(());
    }
    // тот же запрос (без учёта регистра) или тот же результат — одна строка, свежая наверху
    if e.kind == "query" {
      self.db.execute(
        "DELETE FROM search_history WHERE user_id = ?1 AND kind = 'query' AND lower(query) = lower(?2)",
        params![owner, query],
      )?;
    } else {
      self.db.execute("DELETE FROM search_history WHERE user_id = ?1 AND kind = ?2 AND ref = ?3", params![owner, e.kind, e.ref_])?;
    }
    self.db.execute(
      "INSERT INTO search_history (user_id, kind, query, ref, title, subtitle, cover_url, at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
      params![owner, e.kind, query, e.ref_, e.title, e.subtitle, e.cover_url, now_ms()],
    )?;
    self.db.execute(
      "DELETE FROM search_history WHERE user_id = ?1 AND id NOT IN
         (SELECT id FROM search_history WHERE user_id = ?1 ORDER BY at DESC, id DESC LIMIT ?2)",
      params![owner, KEEP],
    )?;
    Ok(())
  }

  /// Последние записи (свежие первыми).
  pub fn search_history(&self, owner: &str, limit: usize) -> Result<Vec<SearchEntry>> {
    let mut st = self.db.prepare(
      "SELECT kind, query, ref, title, subtitle, cover_url, at FROM search_history WHERE user_id = ?1
       ORDER BY at DESC, id DESC LIMIT ?2",
    )?;
    let rows = st.query_map(params![owner, limit as i64], |r| {
      Ok(SearchEntry { kind: r.get(0)?, query: r.get(1)?, ref_: r.get(2)?, title: r.get(3)?, subtitle: r.get(4)?, cover_url: r.get(5)?, at: r.get(6)? })
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
  }

  pub fn search_history_count(&self, owner: &str) -> Result<i64> {
    Ok(self.db.query_row("SELECT COUNT(*) FROM search_history WHERE user_id = ?1", [owner], |r| r.get(0))?)
  }

  pub fn clear_search_history(&self, owner: &str) -> Result<()> {
    self.db.execute("DELETE FROM search_history WHERE user_id = ?1", [owner])?;
    Ok(())
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  fn q(text: &str) -> SearchEntry {
    SearchEntry { kind: "query".into(), query: text.into(), ref_: None, title: None, subtitle: None, cover_url: None, at: 0 }
  }

  #[test]
  fn dedup_and_order() {
    let s = Store::memory().unwrap();
    s.add_search("owner", &q("lil peep")).unwrap();
    s.add_search("owner", &q("  ")).unwrap();
    s.add_search("owner", &SearchEntry { kind: "track".into(), query: "lil".into(), ref_: Some("sc:1".into()), title: Some("Star Shopping".into()), subtitle: Some("Lil Peep".into()), cover_url: None, at: 0 }).unwrap();
    s.add_search("owner", &q("Lil Peep")).unwrap();
    let h = s.search_history("owner", 10).unwrap();
    assert_eq!(h.len(), 2, "пустой не пишется, повтор запроса — одна строка");
    assert_eq!(h[0].query, "Lil Peep");
    assert_eq!(h[1].ref_.as_deref(), Some("sc:1"));
    assert_eq!(s.search_history_count("owner").unwrap(), 2);
    s.clear_search_history("owner").unwrap();
    assert!(s.search_history("owner", 10).unwrap().is_empty());
  }

  #[test]
  fn catalog_addresses_do_not_enter_history() {
    let s = Store::memory().unwrap();
    s.add_search("owner", &q("MUSIC.APPLE.COM/us/album/sample/123?access_token=SYNTHETIC")).unwrap();
    s.add_search("owner", &q("https://vk.com/music/playlist/1_2_private")).unwrap();
    s.add_search("owner", &q("ordinary music")).unwrap();
    assert_eq!(s.search_history("owner",10).unwrap().iter().map(|e|e.query.as_str()).collect::<Vec<_>>(),vec!["ordinary music"]);
  }

  #[test]
  fn keeps_last_hundred() {
    let s = Store::memory().unwrap();
    for i in 0..120 {
      s.add_search("owner", &q(&format!("q{i}"))).unwrap();
    }
    assert_eq!(s.search_history_count("owner").unwrap(), KEEP);
    assert_eq!(s.search_history("owner", 1).unwrap()[0].query, "q119");
  }
  #[test]
  fn late_search_and_import_do_not_write_after_switch_or_restart() {
    use crate::commands::{Db, search_write};
    use crate::settings_profile_v2_scope::{Owner, Reviews};
    let dir = crate::local::fixtures::temp_dir("late-search");
    let path = dir.join("library.db");
    let owners = Reviews::default();
    let login = |id: &str| {
      owners.change(Owner::Account { namespace: "test".into(), id: id.into() }).unwrap();
      owners.with_scoped_owner(|key, stamp| Ok((key.to_owned(), stamp.to_owned()))).unwrap()
    };
    let db = Db(std::sync::Mutex::new(Store::open(&path).unwrap()));
    let (key_a, stamp) = login("A");
    let tracks = [super::super::stub_track("sc:178")];
    let write = |key: &str, query: &str| search_write(&owners, &db, key,
      |s, owner| s.add_search(owner, &q(query)).map_err(|e| e.to_string()));
    write(&stamp, "first").unwrap();
    let (key_b, next) = login("B");
    write(&next, "second").unwrap();
    for _ in 0..2 {
      assert!(write(&stamp, "late").is_err());
      assert!(search_write(&owners, &db, &stamp, |store, _| store.upsert_tracks(&tracks).map_err(|e| e.to_string())).is_err());
      assert!(crate::import_link::commit_import(&owners, &db, &stamp, Some("scpl:7"), "test", &tracks).is_err());
      login("A");
    }
    drop(db);
    let store = Store::open(&path).unwrap();
    for (key, text) in [(&key_a, "first"), (&key_b, "second")] {
      let rows = store.search_history(key, 20).unwrap();
      assert_eq!(rows.len(), 1);
      assert_eq!(rows[0].query, text);
    }
    assert!(store.tracks(&["sc:178".to_owned()]).unwrap().is_empty());
    assert!(store.playlist_by_source("scpl:7").unwrap().is_none());
    // TRIAL13. После повторного открытия нет и косвенных следов в подборе.
    assert!(store.recent_recommendation_refs(250).unwrap().is_empty());
    assert!(store.wave_style_reserve("sc").unwrap().is_empty());
    assert_eq!(store.starter_play_count().unwrap(), 0);
    drop(store);
    let _ = std::fs::remove_dir_all(dir);
  }

}
