//! TRIAL21. Только синтетическая БД. Каждую миграцию прерываем до фиксации
//! и после неё, открываем повторно штатным Store, сверяем резервную копию.
use super::{Connection, MIGRATIONS, Store, new_id};
use std::fs;

fn version(db: &Connection) -> usize {
  db.query_row("PRAGMA user_version", [], |row| row.get::<_, u32>(0)).unwrap() as usize
}

fn verify(db: &Connection, expected: usize) {
  assert_eq!(version(db), expected);
  assert_eq!(db.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0)).unwrap(), "ok");
  assert!(!db.prepare("PRAGMA foreign_key_check").unwrap().exists([]).unwrap());
  let count = |sql: &str| db.query_row(sql, [], |r| r.get::<_, i64>(0)).unwrap();
  for (table, n) in [("tracks", 2), ("playlists", 1), ("playlist_items", 4), ("plays", 2), ("likes", 1)] {
    assert_eq!(count(&format!("SELECT COUNT(*) FROM {table}")), n, "{table}");
  }
  assert_eq!(count("SELECT COUNT(*) FROM plays WHERE (id=7 AND ref='sc:1' AND played_at=10 AND listened_ms=500)
    OR (id=9 AND ref='ym:2' AND played_at=11 AND listened_ms=600)"), 2);
  assert_eq!(count("SELECT COUNT(*) FROM playlists WHERE id='p' AND source_ref='scpl:7' AND name='Тест 🎧'"), 1);
  assert_eq!(count("SELECT COUNT(*) FROM likes WHERE ref='sc:1' AND deleted=0"), 1);
  let rows: String = db.query_row(
    "SELECT group_concat(v, ',') FROM (SELECT i.id || '/' || t.ref || '/' || i.deleted AS v
     FROM playlist_items i JOIN tracks t ON t.ref=i.ref WHERE i.playlist_id='p' ORDER BY i.position)",
    [], |row| row.get(0),
  ).unwrap();
  assert_eq!(rows, "a/sc:1/0,b/ym:2/0,a_r2/sc:1/0,d/ym:2/1");
}

#[test]
fn resume_each_library_migration_and_restore_original_copy() {
  let dir = std::env::temp_dir().join(new_id("studio-upgrade"));
  fs::create_dir(&dir).unwrap();
  let source = dir.join("v1.db");
  let db = Connection::open(&source).unwrap();
  db.execute_batch(MIGRATIONS[0]).unwrap();
  db.execute_batch("
    PRAGMA user_version=1;
    INSERT INTO tracks(ref,title,artist,duration_ms,fetched_at) VALUES ('sc:1','A','X',1000,1),('ym:2','B','Y',1500,1);
    INSERT INTO likes(user_id,ref,kind,added_at,rev) VALUES ('u_local','sc:1','track',2,1);
    INSERT INTO playlists(id,user_id,name,source_ref,created_at,updated_at,rev) VALUES ('p','u_local','Тест 🎧','scpl:7',1,2,2);
    INSERT INTO playlist_items(id,playlist_id,ref,position,added_at,deleted,rev) VALUES
      ('a','p','sc:1',0,1,0,3),('b','p','ym:2',1,2,0,4),('a_r2','p','sc:1',2.5,3,0,5),('d','p','ym:2',3,4,1,6);
    INSERT INTO plays(id,user_id,ref,artist,played_at,listened_ms) VALUES (7,'u_local','sc:1','X',10,500),(9,'u_local','ym:2','Y',11,600);
    UPDATE sync_rev SET value=6;
  ").unwrap();
  verify(&db, 1);
  drop(db);
  // Отдельные закрытые копии. Рабочих баз, привязок и файлов пользователя здесь нет.
  let stage = dir.join("stage.db");
  fs::copy(&source, &stage).unwrap();
  for (n, sql) in MIGRATIONS.iter().enumerate().skip(1) {
    let next = n + 1;
    for commit in [false, true] {
      let path = dir.join(format!("upgrade-{next}-{commit}.db"));
      fs::copy(&stage, &path).unwrap();
      let db = Connection::open(&path).unwrap();
      db.execute_batch(&format!("PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;
        BEGIN; {sql} PRAGMA user_version={next};")).unwrap();
      if commit {
        db.execute_batch("COMMIT;").unwrap();
      } else {
        // Потеря соединения при незавершённой транзакции, включая запись user_version.
        assert!(!db.is_autocommit());
      }
      drop(db);
      let interrupted = Connection::open(&path).unwrap();
      verify(&interrupted, if commit { next } else { n });
      drop(interrupted);
      if commit {
        fs::copy(&path, &stage).unwrap();
      }
      for _ in 0..2 {
        let store = Store::open(&path).unwrap();
        verify(&store.db, MIGRATIONS.len());
        assert_eq!(store.playlist("p").unwrap().unwrap().tracks.unwrap().len(), 3);
      }
      let restored = dir.join(format!("restore-{next}-{commit}.db"));
      fs::copy(&source, &restored).unwrap();
      verify(&Connection::open(restored).unwrap(), 1);
    }
  }
  fs::remove_dir_all(&dir).unwrap();
}
