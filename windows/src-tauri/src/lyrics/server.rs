//! Тексты с сервера Sonar (docs/PACK_1.md §5, API.md «Тексты»): до lrclib → Genius спросить свой текст
//! (`GET /lyrics/<ref>` — для этого пользователя или общий), не нашлось нигде — сказать серверу (`POST /lyrics/misses`,
//! без личных данных), правила разбора перезаливов — `GET /lyrics/rules` (файл из репо — запасной, `rules.rs`).
//! Без входа и в офлайне — ничего не спрашиваем. Правила менять вместе с iPhone `Core/Lyrics/LyricsServer.swift`.
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{LazyLock, Mutex};
use std::time::Duration;

use serde_json::{json, Value};

use super::{parse_lrc, plain_lines, Lyrics};
use crate::store::Store;
use crate::providers::Track;

/// Подпись источника: интерфейс показывает «Текст добавлен в Sonar».
pub const SOURCE: &str = "sonar";
/// Сервер молчит дольше — ищем как обычно: lrclib не должен ждать зависшее соединение.
const TIMEOUT: Duration = Duration::from_secs(2);
/// После сетевого сбоя столько сервер про тексты не спрашиваем (404 — не сбой).
const PAUSE_MS: i64 = 5 * 60_000;
/// Текст из кэша сверяем с сервером не чаще (свой текст могли добавить, поменять или снять).
pub const RECHECK_MS: i64 = 6 * 3_600_000;

static DOWN_UNTIL: AtomicI64 = AtomicI64::new(0);
/// ref → когда в этот запуск сверяли кэш с сервером.
static CHECKED: LazyLock<Mutex<HashMap<String, i64>>> = LazyLock::new(Mutex::default);

/// Что ответил сервер.
#[derive(Debug, Clone, PartialEq)]
pub enum Own {
  Found(Lyrics),
  /// Своего текста нет (404).
  Missing,
  /// Не вошли, офлайн, сбой или пауза после сбоя — не знаем.
  Unknown,
}

/// Спрашивать ли сервер про этот трек: локальные файлы — никогда (текст никто не увидит, имя может быть личным).
pub fn asks_server(track_ref: &str) -> bool {
  !track_ref.starts_with("local:")
}

/// Пора ли сверить текст из кэша с сервером (раз в `RECHECK_MS` на трек за запуск).
pub fn recheck_due(last: Option<i64>, now: i64) -> bool {
  last.is_none_or(|at| now - at >= RECHECK_MS || at > now)
}

/// Отметить сверку; `true` — пора было (и теперь отмечено).
pub fn take_recheck(track_ref: &str, now: i64) -> bool {
  let mut map = CHECKED.lock().unwrap();
  if !recheck_due(map.get(track_ref).copied(), now) {
    return false;
  }
  map.insert(track_ref.to_string(), now);
  true
}

/// Ответ `GET /lyrics/<ref>` → текст для показа. Пустой или битый — `None`.
pub fn from_answer(v: &Value, track_len: f64) -> Option<Lyrics> {
  let text = v.get("text")?.as_str()?.trim();
  if text.is_empty() {
    return None;
  }
  let synced = v.get("synced").and_then(Value::as_bool).unwrap_or(false);
  let lines = if synced { parse_lrc(text, track_len) } else { plain_lines(text) };
  (!lines.is_empty()).then(|| Lyrics { is_synced: synced && lines.iter().any(|l| l.time > 0.0), source: SOURCE.into(), lines })
}

/// Тело `POST /lyrics/misses`: ссылка, исполнитель, название — больше ничего.
pub fn miss_body(t: &Track) -> Value {
  json!({ "misses": [{ "ref": t.ref_, "artist": t.artist, "title": t.title }] })
}

fn signed_in(db: &Mutex<Store>) -> Option<(String, String)> {
  if crate::offline::is_on() || crate::store::now_ms() < DOWN_UNTIL.load(Ordering::Relaxed) {
    return None;
  }
  crate::sync::configured(db)
}

/// Свой текст трека с сервера (`Own::Unknown` — ищем как обычно).
pub async fn ask(http: &reqwest::Client, db: &Mutex<Store>, track: &Track) -> Own {
  if !asks_server(&track.ref_) {
    return Own::Unknown;
  }
  let Some((base, token)) = signed_in(db) else { return Own::Unknown };
  rules_from(Some(base.clone()));
  let url = format!("{base}/lyrics/{}", urlencoding::encode(&track.ref_));
  let r = match http.get(url).bearer_auth(token).timeout(TIMEOUT).send().await {
    Ok(r) => r,
    Err(_) => {
      DOWN_UNTIL.store(crate::store::now_ms() + PAUSE_MS, Ordering::Relaxed);
      return Own::Unknown;
    }
  };
  match r.status().as_u16() {
    404 => Own::Missing,
    200 => match r.json::<Value>().await.ok().and_then(|v| from_answer(&v, track.duration_ms as f64 / 1000.0)) {
      Some(l) => Own::Found(l),
      None => Own::Missing,
    },
    _ => Own::Unknown,
  }
}

/// Свой текст трека с сервера или `None` (нет, не вошли, офлайн, сбой — ищем как обычно).
pub async fn own(http: &reqwest::Client, db: &Mutex<Store>, track: &Track) -> Option<Lyrics> {
  match ask(http, db, track).await {
    Own::Found(l) => Some(l),
    _ => None,
  }
}

/// Текст не нашёлся нигде — серверу, чтобы трек попал в «Треки без текста» админки. Фоном, сбой — молча.
/// Инструментал из правил (там текста не ищем вовсе) и локальные файлы — не промах.
pub fn report_miss(http: &reqwest::Client, db: &Mutex<Store>, track: &Track) {
  if !asks_server(&track.ref_) || super::rules::current().is_ignored(&track.ref_) {
    return;
  }
  let Some((base, token)) = signed_in(db) else { return };
  let (http, body) = (http.clone(), miss_body(track));
  tauri::async_runtime::spawn(async move {
    let _ = http.post(format!("{base}/lyrics/misses")).bearer_auth(token).json(&body).timeout(TIMEOUT).send().await;
  });
}

/// Откуда читать правила: адрес сервера, когда вошли (`rules.rs` спрашивает его раньше файла на GitHub).
pub fn rules_from(base: Option<String>) {
  super::rules::use_server(base);
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn answer_synced_and_plain() {
    let l = from_answer(&json!({"synced": true, "text": "[00:01.00]Раз\n[00:03.00]Два", "source": "sonar"}), 10.0).unwrap();
    assert!(l.is_synced && l.source == SOURCE && l.lines.len() == 2 && l.lines[1].time == 3.0);
    let p = from_answer(&json!({"synced": false, "text": "Раз\n\nДва"}), 0.0).unwrap();
    assert!(!p.is_synced && p.lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>() == ["Раз", "", "Два"]);
    assert!(from_answer(&json!({"synced": false, "text": "  "}), 0.0).is_none());
    assert!(from_answer(&json!({"error": "not_found"}), 0.0).is_none());
  }

  #[test]
  fn recheck_once_per_six_hours_and_never_for_local() {
    let now = 1_795_000_000_000;
    assert!(recheck_due(None, now));
    assert!(!recheck_due(Some(now - 60_000), now));
    assert!(recheck_due(Some(now - RECHECK_MS), now));
    assert!(recheck_due(Some(now + 3_600_000), now), "часы назад — сверяем");
    assert!(!asks_server("local:abc") && asks_server("sc:1"));
    assert!(take_recheck("sc:test-recheck", now) && !take_recheck("sc:test-recheck", now + 1));
  }

  #[test]
  fn miss_has_no_personal_data() {
    let t: Track = serde_json::from_value(json!({
      "ref": "sc:1", "title": "cold room", "artist": "kyle", "artists": [], "album": null, "duration_ms": 1000,
      "cover_url": null, "url": null, "explicit": false, "available": true
    }))
    .unwrap();
    assert_eq!(miss_body(&t), json!({"misses": [{"ref": "sc:1", "artist": "kyle", "title": "cold room"}]}));
  }
}
