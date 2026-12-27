//! Снимки живут в отдельной медиатеке владельца. В синхронизацию уходит только
//! восстановленный список с обычными ревизиями, включая удалённые вхождения.
use super::{new_id, now_ms, sync::Change, Store, LOCAL_USER};
use anyhow::{ensure, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};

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
#[derive(Serialize)]
pub struct Version {
  id: String,
  kind: String,
  at: i64,
  name: String,
  count: i64,
}
#[derive(Serialize)]
pub struct Row {
  id: String,
  track: String,
  title: String,
  before: Option<usize>,
  after: Option<usize>,
  previous: Option<String>,
}
#[derive(Serialize)]
pub struct Review {
  stamp: String,
  name: String,
  target: String,
  rows: Vec<Row>,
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
fn read(db: &Connection, id: &str, key: &str) -> Result<List> {
  let raw: String = db.query_row(
    "SELECT body FROM playlist_versions WHERE playlist_id=?1 AND id=?2",
    params![id, key],
    |r| r.get(0),
  )?;
  Ok(serde_json::from_str(&raw)?)
}
fn stamp(id: &str, key: &str, list: &List) -> Result<String> {
  Ok(format!("{:x}", Sha256::digest(serde_json::to_vec(&(id, key, list))?)))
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
  pub fn versions(&mut self, id: &str, capture: bool) -> Result<Vec<Version>> {
    let tx = self.db.transaction()?;
    let list = current(&tx, id)?;
    if capture {
      save(&tx, id, "manual", &list)?;
    }
    let versions = {
      let mut q =
        tx.prepare("SELECT id,kind,created_at,name,size FROM playlist_versions WHERE playlist_id=?1 ORDER BY rowid DESC")?;
      let rows = q.query_map([id], |r| {
        Ok(Version {
          id: r.get(0)?,
          kind: r.get(1)?,
          at: r.get(2)?,
          name: r.get(3)?,
          count: r.get(4)?,
        })
      })?;
      rows.collect::<rusqlite::Result<Vec<_>>>()?
    };
    tx.commit()?;
    Ok(versions)
  }

  pub fn review_version(&self, id: &str, key: &str) -> Result<Review> {
    let from = current(&self.db, id)?;
    let to = read(&self.db, id, key)?;
    let mut old: HashMap<_, _> = from.items.iter().enumerate().map(|(i, x)| (&x.id, i)).collect();
    let mut q = self
      .db
      .prepare("SELECT CASE WHEN artist='' THEN title ELSE artist || ' — ' || title END FROM tracks WHERE ref=?1")?;
    let mut rows = vec![];
    let mut append = |x: &Item, before: Option<usize>, after: Option<usize>| -> Result<()> {
      let title = q
        .query_row([&x.track], |r| r.get(0))
        .optional()?
        .unwrap_or_else(|| x.track.clone());
      let previous = before.map(|i| from.items[i].track.clone()).filter(|r| r != &x.track);
      rows.push(Row {
        id: x.id.clone(),
        track: x.track.clone(),
        title,
        before,
        after,
        previous,
      });
      Ok(())
    };
    for (i, x) in to.items.iter().enumerate() {
      append(x, old.remove(&x.id), Some(i))?;
    }
    for (i, x) in from.items.iter().enumerate() {
      if old.contains_key(&x.id) {
        append(x, Some(i), None)?;
      }
    }
    Ok(Review {
      stamp: stamp(id, key, &from)?,
      name: from.name,
      target: to.name,
      rows,
    })
  }

  pub fn restore_version(&mut self, id: &str, key: &str, expected: &str) -> Result<()> {
    let tx = self.db.transaction()?;
    let from = current(&tx, id)?;
    ensure!(stamp(id, key, &from)? == expected, "version_changed");
    let to = read(&tx, id, key)?;
    save(&tx, id, "undo", &from)?;
    let rev: i64 = tx.query_row("UPDATE sync_rev SET value=value+1 WHERE id=1 RETURNING value", [], |r| {
      r.get(0)
    })?;
    let wanted: HashSet<_> = to.items.iter().map(|x| &x.id).collect();
    ensure!(wanted.len() == to.items.len(), "version_changed");
    {
      let mut del = tx.prepare("UPDATE playlist_items SET deleted=1,rev=?1 WHERE playlist_id=?2 AND id=?3")?;
      for x in &from.items {
        if !wanted.contains(&x.id) {
          del.execute(params![rev, id, x.id])?;
        }
      }
      let mut put = tx.prepare(
        "INSERT INTO playlist_items(id,playlist_id,ref,position,added_at,deleted,rev)
        VALUES(?1,?2,?3,?4,?5,0,?6) ON CONFLICT(id) DO UPDATE SET ref=?3,position=?4,added_at=?5,deleted=0,rev=?6
        WHERE playlist_id=?2",
      )?;
      for (i, x) in to.items.iter().enumerate() {
        ensure!(
          put.execute(params![x.id, id, x.track, i as f64, x.at, rev])? == 1,
          "version_changed"
        );
      }
    }
    tx.execute(
      "UPDATE playlists SET rev=?1,updated_at=?2,name=?3 WHERE id=?4",
      params![rev, now_ms(), to.name, id],
    )?;
    tx.commit()?;
    Ok(())
  }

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

  #[test]
  fn conflict_preview_preserves_duplicate_removed_track_and_undo() {
    let (mut s, id) = setup();
    let from = current(&s.db, &id).unwrap();
    let op = |key: &str, value, rev| Change {
      kind: "playlist_item".into(),
      key: key.into(),
      value,
      rev,
    };
    s.apply_changes(&[
      op(&from.items[0].id, None, 1),
      op(
        "extra",
        Some(json!({"playlist_id":id,"ref":"sc:404","position":-1,"added_at":7})),
        2,
      ),
      Change {
        kind: "playlist".into(),
        key: id.clone(),
        value: Some(json!({"name":"two"})),
        rev: 3,
      },
    ])
    .unwrap();
    let v = s.versions(&id, false).unwrap();
    assert_eq!(v.len(), 2);
    assert_eq!(v[0].kind, "conflict");
    let r = s.review_version(&id, &v[0].id).unwrap();
    assert_eq!(r.name, "one");
    assert_eq!(r.target, "two");
    assert_eq!(r.rows[0].title, "sc:404");
    assert_eq!(r.rows.iter().find(|x| x.id == from.items[0].id).unwrap().after, None);
    assert!(r.rows.iter().find(|x| x.id == from.items[1].id).unwrap().after.is_some());
    s.restore_version(&id, &v[0].id, &r.stamp).unwrap();
    assert_eq!(current(&s.db, &id).unwrap().items.len(), 3);
    let undo = s.versions(&id, false).unwrap().remove(0);
    assert_eq!(undo.kind, "undo");
    s.restore_version(&id, &undo.id, &s.review_version(&id, &undo.id).unwrap().stamp)
      .unwrap();
    assert_eq!(current(&s.db, &id).unwrap().items.len(), 4);
    assert_eq!(current(&s.db, &id).unwrap().name, "one");
    let local = s.review_version(&id, &v[1].id).unwrap();
    s.restore_version(&id, &v[1].id, &local.stamp).unwrap();
    let final_list = current(&s.db, &id).unwrap();
    assert_eq!(final_list.items, from.items);
    assert!(s
      .pending_ops(100)
      .unwrap()
      .ops
      .iter()
      .any(|x| x.key == "extra" && x.value.is_none()));
  }

  #[test]
  fn stale_wrong_list_shared_and_failed_write_are_safe() {
    let (mut s, id) = setup();
    let key = s.versions(&id, true).unwrap().remove(0).id;
    let r = s.review_version(&id, &key).unwrap();
    let other = s.create_playlist("other", &[], None).unwrap();
    assert!(s.review_version(&other, &key).is_err());
    s.db.execute("UPDATE playlists SET name='new' WHERE id=?1", [&id]).unwrap();
    assert!(s.restore_version(&id, &key, &r.stamp).is_err());
    let r = s.review_version(&id, &key).unwrap();
    s.db
      .execute_batch("CREATE TRIGGER fail BEFORE UPDATE ON playlists BEGIN SELECT RAISE(ABORT,'disk'); END;")
      .unwrap();
    assert!(s.restore_version(&id, &key, &r.stamp).is_err());
    assert_eq!(s.versions(&id, false).unwrap().len(), 1);
    assert_eq!(s.review_version(&id, &key).unwrap().stamp, r.stamp);
    s.db
      .execute_batch("DROP TRIGGER fail; UPDATE playlists SET collab_json='{}';")
      .unwrap();
    assert!(s.restore_version(&id, &key, &r.stamp).is_err());
    assert!(s.versions(&id, true).is_err());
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
    let list = s.versions(&id, false).unwrap();
    assert_eq!(list.len(), 2);
    assert_eq!(list[1].name, "one");
    s.version_pull_complete(upto).unwrap();
    s.apply_changes(&[incoming("three", 2)]).unwrap();
    assert_eq!(s.versions(&id, false).unwrap().len(), 2);
  }

  #[test]
  fn history_is_bounded() {
    let (mut s, id) = setup();
    for _ in 0..23 {
      s.versions(&id, true).unwrap();
    }
    assert_eq!(s.versions(&id, false).unwrap().len(), 20);
  }
}
