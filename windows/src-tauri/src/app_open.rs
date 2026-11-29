//! «Открыл плеер» для дашборда админки (docs/PACK_1.md §5а, API.md «POST /events»): ПК отмечает открытие при запуске
//! и раз в час, пока работает (день считает сервер в поясе админки — так ни один день не теряется, какой бы пояс ни был
//! у ПК); отметки копятся в `sync_state` (без сети, в офлайне, без входа) и уходят пачкой
//! после удачного обмена с сервером. Платформу и устройство сервер берёт из сессии, в теле — только время.
use serde_json::{json, Value};

/// Ключ в `sync_state` (локально, не синхронизируется).
pub const KEY: &str = "app_open_pending";
/// Старше недели сервер не примет (`events.PAST_MAX_MS`).
const MAX_AGE_MS: i64 = 7 * 86_400_000;
const MAX_KEEP: usize = 50;
/// Пока Sonar открыт, ещё одна отметка — не чаще.
pub const EVERY_MS: i64 = 3_600_000;

/// Разобрать очередь из строки; мусор — пустая.
pub fn parse(raw: Option<&str>) -> Vec<i64> {
  raw.and_then(|s| serde_json::from_str(s).ok()).unwrap_or_default()
}

/// Добавить отметку `now`, если прошлая была раньше `EVERY_MS` (или «в будущем» — часы перевели назад); старые и
/// лишние — вон. `None` — добавлять нечего.
pub fn note(mut list: Vec<i64>, last: i64, now: i64) -> Option<Vec<i64>> {
  if last > 0 && last <= now && now - last < EVERY_MS {
    return None;
  }
  list.push(now);
  Some(fresh(list, now))
}

/// Только то, что сервер ещё примет, и не больше `MAX_KEEP` последних.
pub fn fresh(mut list: Vec<i64>, now: i64) -> Vec<i64> {
  list.retain(|&at| at > now - MAX_AGE_MS && at <= now + 300_000);
  list.sort_unstable();
  list.dedup();
  if list.len() > MAX_KEEP {
    list.drain(..list.len() - MAX_KEEP);
  }
  list
}

pub fn body(list: &[i64]) -> Value {
  json!({ "events": list.iter().map(|at| json!({ "kind": "open", "at": at })).collect::<Vec<_>>() })
}

/// Отправить накопленное (зовёт `sync::background` после удачного обмена). Сбой — очередь остаётся до следующего раза.
pub async fn flush(core: &crate::services::Core, db: &std::sync::Mutex<crate::store::Store>) {
  let now = crate::store::now_ms();
  let pending = { db.lock().unwrap().app_opens(now) };
  if pending.is_empty() {
    return;
  }
  match crate::account::call(core, db, reqwest::Method::POST, "events", Some(body(&pending)), true).await {
    Ok(_) => {
      let _ = db.lock().unwrap().drop_app_opens(&pending);
    }
    Err(e) => log::debug!("отметки «открыл плеер» не ушли: {e}"),
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  const NOW: i64 = 1_795_000_000_000;

  #[test]
  fn note_once_per_hour() {
    assert_eq!(note(vec![], 0, NOW), Some(vec![NOW]), "первый запуск — отметка");
    assert_eq!(note(vec![NOW], NOW, NOW + 600_000), None, "через 10 минут — ещё рано");
    assert_eq!(note(vec![NOW], NOW, NOW + EVERY_MS), Some(vec![NOW, NOW + EVERY_MS]));
    assert_eq!(note(vec![], NOW + 86_400_000, NOW), Some(vec![NOW]), "часы перевели назад — не молчим сутки");
  }

  #[test]
  fn fresh_drops_old_future_and_extra() {
    let old = NOW - MAX_AGE_MS - 1;
    assert_eq!(fresh(vec![old, NOW, NOW, NOW + 3_600_000], NOW), vec![NOW], "неделя — предел, будущее и повторы — вон");
    let many: Vec<i64> = (0..80).map(|i| NOW - i * 1000).collect();
    let kept = fresh(many, NOW);
    assert_eq!(kept.len(), MAX_KEEP);
    assert_eq!(*kept.last().unwrap(), NOW, "остаются последние");
  }

  #[test]
  fn body_has_only_kind_and_time() {
    assert_eq!(body(&[NOW]), json!({"events": [{"kind": "open", "at": NOW}]}));
    assert_eq!(parse(Some("[1,2]")), vec![1, 2]);
    assert!(parse(Some("мусор")).is_empty() && parse(None).is_empty());
  }
}
