//! Снимок плеера для восстановления очереди после аварии (docs/RELIABILITY_7.md): две ячейки на
//! аккаунт — `cur` (последний) и `prev` (предыдущий), у каждой свой sha256 тела. Лежит отдельно от
//! `player_state` (тот синхронизируется с сервером, снимок — только локальный). `attempts` считает
//! подряд неудачные восстановления: фронт, увидев большое значение, не восстанавливает снимок снова.

use super::{now_ms, Store};
use anyhow::{bail, Result};
use rusqlite::{params, OptionalExtension};
use serde::Serialize;
use sha2::{Digest, Sha256};

/// Больше тело снимка не принимаем.
pub const MAX_BODY_BYTES: usize = 4 * 1024 * 1024;
const MAX_ACCOUNT_LEN: usize = 128;

/// Ответ `player_snapshot_load`; поля в JSON — как в структуре (snake_case).
#[derive(Debug, Clone, Default, Serialize, PartialEq)]
pub struct SnapshotLoad {
  pub cur: Option<String>,
  pub prev: Option<String>,
  pub cur_seq: Option<u64>,
  /// Значение ДО увеличения на этом вызове.
  pub attempts: u32,
  /// Были ли у аккаунта строки в `player_snapshots` до этого вызова (даже битые): нет — снимков ещё не писали, и
  /// фронт может один раз поднять очередь из старого `player_state`.
  pub existed: bool,
}

fn sha_hex(body: &str) -> String {
  Sha256::digest(body.as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

fn check_account(account: &str) -> Result<()> {
  if account.is_empty() || account.len() > MAX_ACCOUNT_LEN {
    bail!("аккаунт снимка пустой или длиннее {MAX_ACCOUNT_LEN} знаков");
  }
  Ok(())
}

impl Store {
  /// `false` — запись запоздала (`seq` не больше уже лежащего в `cur`), ничего не менялось.
  pub fn snapshot_save(&self, account: &str, seq: u64, body: &str) -> Result<bool> {
    check_account(account)?;
    if body.len() > MAX_BODY_BYTES {
      bail!("снимок плеера больше {MAX_BODY_BYTES} байт");
    }
    let seq = i64::try_from(seq)?;
    let tx = self.db.unchecked_transaction()?;
    let cur: Option<i64> = tx
      .query_row("SELECT seq FROM player_snapshots WHERE account = ?1 AND slot = 'cur'", [account], |r| r.get(0))
      .optional()?;
    if cur.is_some_and(|c| seq <= c) {
      return Ok(false);
    }
    tx.execute("DELETE FROM player_snapshots WHERE account = ?1 AND slot = 'prev'", [account])?;
    tx.execute("UPDATE player_snapshots SET slot = 'prev' WHERE account = ?1 AND slot = 'cur'", [account])?;
    tx.execute(
      "INSERT INTO player_snapshots (account, slot, seq, body, sha256, saved_at) VALUES (?1, 'cur', ?2, ?3, ?4, ?5)",
      params![account, seq, body, sha_hex(body), now_ms()],
    )?;
    tx.commit()?;
    Ok(true)
  }

  /// Обе ячейки (с битой суммой — `None`) и счётчик попыток; счётчик за этот же вызов растёт на 1.
  pub fn snapshot_load(&self, account: &str) -> Result<SnapshotLoad> {
    check_account(account)?;
    let tx = self.db.unchecked_transaction()?;
    let attempts: i64 = tx
      .query_row("SELECT attempts FROM player_snapshot_meta WHERE account = ?1", [account], |r| r.get(0))
      .optional()?
      .unwrap_or(0);
    tx.execute(
      "INSERT INTO player_snapshot_meta (account, attempts) VALUES (?1, 1)
       ON CONFLICT(account) DO UPDATE SET attempts = attempts + 1",
      [account],
    )?;
    let rows: i64 = tx.query_row("SELECT COUNT(*) FROM player_snapshots WHERE account = ?1", [account], |r| r.get(0))?;
    let mut out = SnapshotLoad {
      attempts: u32::try_from(attempts.max(0)).unwrap_or(u32::MAX),
      existed: rows > 0,
      ..Default::default()
    };
    for slot in ["cur", "prev"] {
      let row: Option<(i64, String, String)> = tx
        .query_row("SELECT seq, body, sha256 FROM player_snapshots WHERE account = ?1 AND slot = ?2", params![account, slot], |r| {
          Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })
        .optional()?;
      let Some((seq, body, sha)) = row else { continue };
      if sha_hex(&body) != sha {
        log::warn!("снимок плеера ({slot}): сумма не сошлась — ячейка пропущена");
        continue;
      }
      if slot == "cur" {
        out.cur = Some(body);
        out.cur_seq = u64::try_from(seq).ok();
      } else {
        out.prev = Some(body);
      }
    }
    tx.commit()?;
    Ok(out)
  }

  /// Восстановление прошло — счётчик попыток с нуля.
  pub fn snapshot_restored(&self, account: &str) -> Result<()> {
    check_account(account)?;
    self.db.execute("UPDATE player_snapshot_meta SET attempts = 0 WHERE account = ?1", [account])?;
    Ok(())
  }

  /// Снимки и счётчик одного аккаунта; `None` — всех.
  pub fn snapshot_clear(&self, account: Option<&str>) -> Result<()> {
    let tx = self.db.unchecked_transaction()?;
    match account {
      Some(a) => {
        tx.execute("DELETE FROM player_snapshots WHERE account = ?1", [a])?;
        tx.execute("DELETE FROM player_snapshot_meta WHERE account = ?1", [a])?;
      }
      None => {
        tx.execute("DELETE FROM player_snapshots", [])?;
        tx.execute("DELETE FROM player_snapshot_meta", [])?;
      }
    }
    tx.commit()?;
    Ok(())
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::store::MIGRATIONS;
  use rusqlite::Connection;

  fn store() -> Store {
    Store::memory().unwrap()
  }

  #[test]
  fn save_then_load_returns_cur() {
    let s = store();
    assert!(s.snapshot_save("a", 1, "one").unwrap());
    let l = s.snapshot_load("a").unwrap();
    assert_eq!((l.cur.as_deref(), l.prev, l.cur_seq, l.attempts), (Some("one"), None, Some(1), 0));
  }

  #[test]
  fn load_of_unknown_account_is_empty() {
    assert_eq!(store().snapshot_load("a").unwrap(), SnapshotLoad::default());
  }

  #[test]
  fn existed_tells_whether_account_had_snapshot_rows() {
    let s = store();
    assert!(!s.snapshot_load("a").unwrap().existed, "строк не было — старый путь разрешён");
    assert!(!s.snapshot_load("a").unwrap().existed, "счётчик попыток строк не создаёт");
    s.snapshot_save("a", 1, "one").unwrap();
    assert!(s.snapshot_load("a").unwrap().existed);
    assert!(!s.snapshot_load("b").unwrap().existed, "строки другого аккаунта не считаются");
    s.db.execute("UPDATE player_snapshots SET body = 'tampered' WHERE account = 'a'", []).unwrap();
    let l = s.snapshot_load("a").unwrap();
    assert!(l.existed && l.cur.is_none(), "битая ячейка — всё равно «были»");
    s.snapshot_clear(Some("a")).unwrap();
    assert!(!s.snapshot_load("a").unwrap().existed);
  }

  #[test]
  fn late_seq_is_rejected_and_cur_stays() {
    let s = store();
    assert!(s.snapshot_save("a", 5, "five").unwrap());
    assert!(!s.snapshot_save("a", 5, "same").unwrap());
    assert!(!s.snapshot_save("a", 3, "old").unwrap());
    let l = s.snapshot_load("a").unwrap();
    assert_eq!((l.cur.as_deref(), l.prev, l.cur_seq), (Some("five"), None, Some(5)));
  }

  #[test]
  fn second_save_moves_cur_to_prev() {
    let s = store();
    s.snapshot_save("a", 1, "one").unwrap();
    s.snapshot_save("a", 2, "two").unwrap();
    s.snapshot_save("a", 3, "three").unwrap();
    let l = s.snapshot_load("a").unwrap();
    assert_eq!((l.cur.as_deref(), l.prev.as_deref(), l.cur_seq), (Some("three"), Some("two"), Some(3)));
  }

  #[test]
  fn corrupted_cur_is_none_and_prev_is_given() {
    let s = store();
    s.snapshot_save("a", 1, "one").unwrap();
    s.snapshot_save("a", 2, "two").unwrap();
    s.db.execute("UPDATE player_snapshots SET body = 'tampered' WHERE account = 'a' AND slot = 'cur'", []).unwrap();
    let l = s.snapshot_load("a").unwrap();
    assert_eq!((l.cur, l.prev.as_deref(), l.cur_seq), (None, Some("one"), None));
  }

  #[test]
  fn attempts_grow_on_each_load_and_reset_on_restored() {
    let s = store();
    s.snapshot_save("a", 1, "one").unwrap();
    let seen: Vec<u32> = (0..3).map(|_| s.snapshot_load("a").unwrap().attempts).collect();
    assert_eq!(seen, [0, 1, 2]);
    s.snapshot_restored("a").unwrap();
    assert_eq!(s.snapshot_load("a").unwrap().attempts, 0);
    assert_eq!(s.snapshot_load("a").unwrap().attempts, 1);
  }

  #[test]
  fn clear_by_account_and_all() {
    let s = store();
    s.snapshot_save("a", 1, "a1").unwrap();
    s.snapshot_save("b", 1, "b1").unwrap();
    s.snapshot_load("a").unwrap();
    s.snapshot_clear(Some("a")).unwrap();
    assert_eq!(s.snapshot_load("a").unwrap(), SnapshotLoad::default(), "счётчик попыток тоже стёрт");
    assert_eq!(s.snapshot_load("b").unwrap().cur.as_deref(), Some("b1"));
    s.snapshot_clear(None).unwrap();
    assert_eq!(s.snapshot_load("b").unwrap(), SnapshotLoad::default());
    assert!(s.snapshot_save("a", 1, "again").unwrap(), "после очистки seq снова с единицы");
  }

  #[test]
  fn accounts_are_isolated() {
    let s = store();
    s.snapshot_save("a", 7, "a7").unwrap();
    assert!(s.snapshot_save("b", 1, "b1").unwrap(), "seq другого аккаунта не мешает");
    s.snapshot_load("a").unwrap();
    assert_eq!(s.snapshot_load("b").unwrap().attempts, 0);
    assert_eq!(s.snapshot_load("b").unwrap().cur.as_deref(), Some("b1"));
  }

  #[test]
  fn bad_account_and_oversized_body_are_errors() {
    let s = store();
    assert!(s.snapshot_save("", 1, "x").is_err());
    assert!(s.snapshot_save(&"a".repeat(129), 1, "x").is_err());
    assert!(s.snapshot_save("a", 1, &"x".repeat(MAX_BODY_BYTES + 1)).is_err());
    assert!(s.snapshot_save("a", 1, &"x".repeat(MAX_BODY_BYTES)).unwrap());
    assert!(s.snapshot_load("").is_err());
  }

  #[test]
  fn migration_adds_snapshot_tables_to_old_schema() {
    let db = Connection::open_in_memory().unwrap();
    let before = MIGRATIONS.len() - 1;
    for (i, sql) in MIGRATIONS.iter().take(before).enumerate() {
      db.execute_batch(&format!("BEGIN; {sql} PRAGMA user_version = {}; COMMIT;", i + 1)).unwrap();
    }
    let s = Store::init(db).unwrap();
    let version: i64 = s.db.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
    assert_eq!(version as usize, MIGRATIONS.len());
    assert!(s.snapshot_save("a", 1, "one").unwrap());
    assert_eq!(s.snapshot_load("a").unwrap().cur.as_deref(), Some("one"));
  }

  #[test]
  fn slot_check_refuses_unknown_slot() {
    let s = store();
    let r = s.db.execute("INSERT INTO player_snapshots VALUES ('a', 'x', 1, 'b', 's', 0)", []);
    assert!(r.is_err());
  }
}
