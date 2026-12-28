//! Локальные снимки конфликтующих списков. Синхронизация не передаёт сами снимки.
use super::{new_id, now_ms, sync::Change, Store, LOCAL_USER};
use anyhow::Result;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

#[derive(Debug, Serialize, Deserialize, Clone, PartialEq)]
struct Item {
  id: String,
  track: String,
  at: i64,
  position: f64,
}
#[derive(Serialize, Deserialize, Clone, PartialEq)]
struct List {
  name: String,
  items: Vec<Item>,
}
fn current(db: &Connection, id: &str) -> Result<List> {
  let name = db.query_row(
    "SELECT name FROM playlists WHERE id=?1 AND user_id=?2 AND deleted=0 AND collab_json IS NULL",
    params![id, LOCAL_USER],
    |r| r.get(0),
  )?;
  let mut q = db.prepare(
    "SELECT id,ref,added_at,position FROM playlist_items WHERE playlist_id=?1 AND deleted=0 ORDER BY position,added_at,id",
  )?;
  let items = q
    .query_map([id], |r| {
      Ok(Item {
        id: r.get(0)?,
        track: r.get(1)?,
        at: r.get(2)?,
        position: r.get(3)?,
      })
    })?
    .collect::<rusqlite::Result<_>>()?;
  Ok(List { name, items })
}
fn save(db: &Connection, id: &str, kind: &str, list: &List) -> Result<()> {
  let body = serde_json::to_string(list)?;
  db.execute(
    "INSERT INTO playlist_versions(id,playlist_id,kind,created_at,name,size,body) VALUES(?1,?2,?3,?4,?5,?6,?7)",
    params![new_id("pv"), id, kind, now_ms(), list.name, list.items.len() as i64, body],
  )?;
  db.execute(
    "DELETE FROM playlist_versions WHERE rowid IN
    (SELECT rowid FROM playlist_versions WHERE playlist_id=?1 ORDER BY rowid DESC LIMIT -1 OFFSET 20)",
    [id],
  )?;
  db.execute(
    "DELETE FROM playlist_versions WHERE rowid IN
    (SELECT k FROM (SELECT rowid k, sum(size+1) OVER (ORDER BY rowid DESC) n FROM playlist_versions)
    WHERE n>64000 AND k<>(SELECT max(rowid) FROM playlist_versions))",
    [],
  )?;
  Ok(())
}

impl Store {

  // Восстанавливаем вариант с входящими изменениями той же страницы, даже
  // если защита несохранённой локальной строки отклонит отдельные операции.
  pub(super) fn snapshot_conflicts(&self, changes: &[Change], pushed: i64) -> Result<()> {
    let mut grouped: HashMap<String, Vec<&Change>> = HashMap::new();
    let mut lookup = self.db.prepare("SELECT playlist_id FROM playlist_items WHERE id=?1")?;
    for c in changes {
      let id = match c.kind.as_str() {
        "playlist" => Some(c.key.clone()),
        "playlist_item" => match &c.value {
          Some(v) => v["playlist_id"].as_str().map(str::to_owned),
          None => lookup.query_row([&c.key], |r| r.get(0)).optional()?,
        },
        _ => continue,
      };
      if let Some(id) = id {
        grouped.entry(id).or_default().push(c);
      }
    }
    for (id, ops) in grouped {
      let dirty: bool = self.db.query_row(
        "SELECT EXISTS(SELECT 1 FROM playlists WHERE id=?1 AND user_id=?2 AND deleted=0 AND collab_json IS NULL
        AND (rev>?3 OR EXISTS(SELECT 1 FROM playlist_items WHERE playlist_id=?1 AND rev>?3)))",
        params![id, LOCAL_USER, pushed],
        |r| r.get(0),
      )?;
      if !dirty {
        continue;
      }
      let before = current(&self.db, &id)?;
      let mut items: HashMap<_, _> = before.items.iter().map(|x| (x.id.clone(), x.clone())).collect();
      let mut name = before.name.clone();
      for c in ops {
        match (c.kind.as_str(), &c.value) {
          ("playlist", Some(v)) => {
            if let Some(n) = v["name"].as_str() {
              name = n.into()
            }
          }
          ("playlist_item", None) => {
            items.remove(&c.key);
          }
          ("playlist_item", Some(v)) => {
            if let Some(track) = v["ref"].as_str().filter(|s| !s.is_empty()) {
              items.insert(
                c.key.clone(),
                Item {
                  id: c.key.clone(),
                  track: track.into(),
                  position: v["position"].as_f64().unwrap_or_default(),
                  at: v["added_at"].as_i64().unwrap_or_default(),
                },
              );
            }
          }
          _ => {}
        }
      }
      let mut items = items.into_values().collect::<Vec<_>>();
      items.sort_by(|a, b| a.position.total_cmp(&b.position).then(a.at.cmp(&b.at)).then(a.id.cmp(&b.id)));
      let after = List { name, items };
      if before != after {
        save(&self.db, &id, "local", &before)?;
        save(&self.db, &id, "conflict", &after)?;
      }
    }
    Ok(())
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::json;

  fn setup() -> (Store, String) {
    let mut s = Store::memory().unwrap();
    let id = s
      .create_playlist("one", &["sc:1".into(), "sc:1".into(), "ym:3".into()], None)
      .unwrap();
    (s, id)
  }


  fn copies(s: &Store, id: &str) -> Vec<(String, List)> {
    let mut q = s.db.prepare("SELECT kind, body FROM playlist_versions WHERE playlist_id=?1 ORDER BY rowid DESC").unwrap();
    let rows = q.query_map([id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))).unwrap();
    rows.map(|row| {
      let (kind, body) = row.unwrap();
      (kind, serde_json::from_str(&body).unwrap())
    }).collect()
  }

  #[test]
  fn pushed_before_pull_keeps_local_copy_and_excludes_later_unrelated_changes() {
    let (mut s, id) = setup();
    let upto = s.pending_ops(100).unwrap().upto;
    s.mark_pushed(upto).unwrap();
    let incoming = |name: &str, rev| Change {
      kind: "playlist".into(),
      key: id.clone(),
      value: Some(json!({"name":name})),
      rev,
    };
    s.apply_changes(&[incoming("two", 1)]).unwrap();
    let list = copies(&s, &id);
    assert_eq!(list.len(), 2);
    assert_eq!(list[1].0, "local");
    assert_eq!(list[1].1.name, "one");
    assert_eq!(list[0].0, "conflict");
    assert_eq!(list[0].1.name, "two");
    assert_eq!(list[1].1.items.iter().filter(|x| x.track == "sc:1").count(), 2);
    s.version_pull_complete(upto).unwrap();
    s.apply_changes(&[incoming("three", 2)]).unwrap();
    assert_eq!(copies(&s, &id).len(), 2);
  }

  #[test]
  fn history_is_bounded() {
    let (s, id) = setup();
    for _ in 0..23 {
      save(&s.db, &id, "local", &current(&s.db, &id).unwrap()).unwrap();
    }
    assert_eq!(copies(&s, &id).len(), 20);
  }
}
