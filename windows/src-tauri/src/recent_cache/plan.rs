//! Какие треки держит короткая память (docs/COMMUNITY.md Э8) — чистая функция без диска и состояния.
//! **Правила менять в обоих местах**: iPhone — `RecentCachePlan` в `ios/Sonar/Playback/RecentCache.swift`,
//! общий пример — `windows/src/lib/recent-cache.fixture.json`.
//!
//! Кольцо по числу треков, не по времени: текущий, до `BACK` последних сыгранных до него (только те, что ещё в
//! очереди: сменили очередь целиком — старое кольцо уходит; повторы считаются один раз) и до `AHEAD` следующих по
//! очереди. Лежащее сверх `limit` байт уходит: сначала самые старые сыгранные, потом дальние следующие; текущий —
//! никогда.

/// Сыгранных до текущего.
pub const BACK: usize = 2;
/// Следующих по очереди.
pub const AHEAD: usize = 2;
/// Предел суммарного размера, байт.
pub const LIMIT_BYTES: u64 = 300 * 1024 * 1024;

#[derive(Debug, Default, PartialEq, Eq)]
pub struct Plan {
  /// Кого держим, по важности: текущий, сыгранные (от свежего), следующие (от ближнего).
  pub ring: Vec<String>,
  /// Что из лежащего на диске остаётся (порядок — как в `ring`).
  pub keep: Vec<String>,
  /// Что удалить (порядок — как в `files`).
  pub drop: Vec<String>,
}

/// `queue` — порядок игры, `pos` — позиция текущего в нём, `history` — сыгранные по порядку (последний — свежий),
/// `files` — что лежит: (ref, байт).
pub fn plan(queue: &[String], pos: i64, history: &[String], files: &[(String, u64)], limit: u64) -> Plan {
  let current = usize::try_from(pos).ok().filter(|&p| p < queue.len());
  let mut ring: Vec<String> = Vec::new();
  let mut back: Vec<String> = Vec::new();
  let mut ahead: Vec<String> = Vec::new();
  if let Some(p) = current {
    let cur = &queue[p];
    ring.push(cur.clone());
    for h in history.iter().rev() {
      if back.len() == BACK {
        break;
      }
      if h == cur || back.contains(h) || !queue.contains(h) {
        continue;
      }
      back.push(h.clone());
    }
    ring.extend(back.iter().cloned());
    for r in queue.iter().skip(p + 1).take(AHEAD) {
      if !ring.contains(r) {
        ring.push(r.clone());
        ahead.push(r.clone());
      }
    }
  }
  let size = |r: &str| files.iter().find(|(f, _)| f == r).map(|(_, b)| *b);
  let mut total: u64 = ring.iter().filter_map(|r| size(r)).sum();
  // вытесняем: самые старые сыгранные, затем дальние следующие
  let order = back.iter().rev().chain(ahead.iter().rev());
  let mut evicted: Vec<&String> = Vec::new();
  for r in order {
    if total <= limit {
      break;
    }
    if let Some(b) = size(r) {
      total -= b;
      evicted.push(r);
    }
  }
  let keep: Vec<String> = ring.iter().filter(|r| size(r).is_some() && !evicted.contains(r)).cloned().collect();
  let drop = files.iter().map(|(f, _)| f).filter(|f| !keep.contains(f)).cloned().collect();
  Plan { ring, keep, drop }
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::Value;

  const FIXTURE: &str = include_str!("../../../src/lib/recent-cache.fixture.json");

  fn strings(v: &Value) -> Vec<String> {
    v.as_array().unwrap().iter().map(|s| s.as_str().unwrap().to_owned()).collect()
  }

  #[test]
  fn constants_match_fixture() {
    let f: Value = serde_json::from_str(FIXTURE).unwrap();
    assert_eq!(f["limit_bytes"].as_u64(), Some(LIMIT_BYTES));
    assert_eq!(f["back"].as_u64(), Some(BACK as u64));
    assert_eq!(f["ahead"].as_u64(), Some(AHEAD as u64));
  }

  #[test]
  fn fixture_cases() {
    let f: Value = serde_json::from_str(FIXTURE).unwrap();
    let cases = f["cases"].as_array().unwrap();
    assert!(cases.len() >= 8);
    for c in cases {
      let name = c["name"].as_str().unwrap();
      let files: Vec<(String, u64)> =
        c["files"].as_array().unwrap().iter().map(|x| (x["ref"].as_str().unwrap().to_owned(), x["bytes"].as_u64().unwrap())).collect();
      let got = plan(&strings(&c["queue"]), c["pos"].as_i64().unwrap(), &strings(&c["history"]), &files, c["limit"].as_u64().unwrap());
      assert_eq!(got.ring, strings(&c["ring"]), "{name}: ring");
      assert_eq!(got.keep, strings(&c["keep"]), "{name}: keep");
      assert_eq!(got.drop, strings(&c["drop"]), "{name}: drop");
    }
  }

  #[test]
  fn never_more_than_five() {
    let q: Vec<String> = (0..20).map(|i| format!("t{i}")).collect();
    let files: Vec<(String, u64)> = q.iter().map(|r| (r.clone(), 1)).collect();
    let p = plan(&q, 10, &q[..=10], &files, LIMIT_BYTES);
    assert_eq!(p.keep.len(), 1 + BACK + AHEAD);
    assert_eq!(p.drop.len(), 20 - 5);
  }
}
