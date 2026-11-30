//! Живые события сервера (WS `/api/live`, server/sonar/live.py): новые сообщения, правки, прочтения, позже — комнаты.
//! Одно соединение на ПК; каждое событие уходит во фронт как `live-event` (JSON как есть). Без входа и в офлайне
//! («ни байта», `offline.rs`) не подключаемся: включение офлайна и выход из аккаунта будят задачу (`wake`), и она
//! закрывает соединение сразу. Обрыв — переподключение с паузой 2…60 с; отказ сервера (4401 сессия отозвана, 4429
//! занято, 1008) — тоже с растущей паузой, а при 4401 ждём другую сессию. TLS — общий `tls::client_config` (один
//! провайдер aws-lc и встроенные корни, если антивирус подменяет сертификат). Тишина дольше двух пингов — соединение
//! полуоткрыто (сменили Wi‑Fi), рвём. Фронт без событий сам опрашивает REST — живое лишь ускоряет.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tauri::{Emitter, Manager};
use tokio::sync::Notify;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::Connector;

use crate::commands::Db;

const PING_EVERY: Duration = Duration::from_secs(25);
const IDLE_WAIT: Duration = Duration::from_secs(20);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_BACKOFF: u64 = 60;

static CONNECTED: AtomicBool = AtomicBool::new(false);
static WAKE: LazyLock<Notify> = LazyLock::new(Notify::new);
/// Сессия, которую сервер отверг (4401): с ней не стучимся, ждём новую.
static REJECTED: Mutex<Option<String>> = Mutex::new(None);

/// Подключено ли сейчас (для фронта: опрашивать REST чаще или нет).
#[tauri::command]
pub fn live_connected() -> bool {
  CONNECTED.load(Ordering::Relaxed)
}

/// Разбудить задачу: офлайн включили, вошли или вышли — решить заново, держать ли соединение.
pub fn wake() {
  WAKE.notify_one();
}

/// `https://try-sonar.ru/api` → `wss://try-sonar.ru/api/live`; не http(s) — None.
pub fn ws_url(base: &str) -> Option<String> {
  let b = base.trim_end_matches('/');
  if let Some(rest) = b.strip_prefix("https://") {
    Some(format!("wss://{rest}/live"))
  } else {
    b.strip_prefix("http://").map(|rest| format!("ws://{rest}/live"))
  }
}

/// Пауза перед попыткой `n` (с нуля): 2, 4, 8 … не больше минуты.
pub fn backoff(n: u32) -> Duration {
  Duration::from_secs((2u64 << n.min(5)).min(MAX_BACKOFF))
}

/// Чем кончилось соединение.
#[derive(Debug, PartialEq)]
pub enum End {
  /// Закрыли мы сами (офлайн, выход) или сервер ушёл штатно (перезапуск) — переподключение без роста паузы.
  Clean,
  /// Сессию не приняли — ждать другую.
  Unauthorized,
  /// Отказ или сбой — пауза растёт.
  Failed(String),
}

/// Код закрытия от сервера → итог.
pub fn close_end(code: Option<u16>) -> End {
  match code {
    Some(4401) => End::Unauthorized,
    Some(c) if c == 1008 || c == 1003 || (4000..5000).contains(&c) => End::Failed(format!("сервер закрыл: {c}")),
    _ => End::Clean,
  }
}

fn usable(token: &Option<String>) -> bool {
  match token {
    None => false,
    Some(t) => REJECTED.lock().map(|r| r.as_deref() != Some(t.as_str())).unwrap_or(true),
  }
}

async fn idle(d: Duration) {
  tokio::select! {
    _ = tokio::time::sleep(d) => {}
    _ = WAKE.notified() => {}
  }
}

pub async fn run(app: tauri::AppHandle) {
  let mut fails = 0u32;
  loop {
    let token = crate::account::token();
    if crate::offline::is_on() || !usable(&token) {
      idle(IDLE_WAIT).await;
      continue;
    }
    let token = token.unwrap_or_default();
    let base = {
      let Some(db) = app.try_state::<Db>() else {
        idle(IDLE_WAIT).await;
        continue;
      };
      crate::account::base(&db.0)
    };
    let Some(url) = ws_url(&base) else {
      idle(IDLE_WAIT).await;
      continue;
    };
    let end = session(&app, &url, &token).await;
    CONNECTED.store(false, Ordering::Relaxed);
    let _ = app.emit("live-state", false);
    match end {
      End::Clean => fails = 0,
      End::Unauthorized => {
        if let Ok(mut r) = REJECTED.lock() {
          *r = Some(token);
        }
        fails = fails.saturating_add(1);
      }
      End::Failed(e) => {
        log::debug!("live: {e}");
        fails = fails.saturating_add(1);
      }
    }
    idle(backoff(fails)).await;
  }
}

fn should_stay() -> bool {
  !crate::offline::is_on() && crate::account::token().is_some()
}

async fn session(app: &tauri::AppHandle, url: &str, token: &str) -> End {
  let mut req = match url.into_client_request() {
    Ok(r) => r,
    Err(e) => return End::Failed(e.to_string()),
  };
  match HeaderValue::from_str(&format!("Bearer {token}")) {
    Ok(v) => {
      req.headers_mut().insert("Authorization", v);
    }
    Err(e) => return End::Failed(e.to_string()),
  }
  let tls = match crate::tls::client_config() {
    Ok(c) => Connector::Rustls(Arc::new(c)),
    Err(e) => return End::Failed(e.to_string()),
  };
  let connect = tokio_tungstenite::connect_async_tls_with_config(req, None, false, Some(tls));
  let ws = match tokio::time::timeout(CONNECT_TIMEOUT, connect).await {
    Ok(Ok((ws, _))) => ws,
    Ok(Err(e)) => return End::Failed(e.to_string()),
    Err(_) => return End::Failed("подключение дольше 15 с".into()),
  };
  let (mut tx, mut rx) = ws.split();
  CONNECTED.store(true, Ordering::Relaxed);
  let _ = app.emit("live-state", true);
  let mut ping = tokio::time::interval(PING_EVERY);
  let mut heard = Instant::now();
  loop {
    tokio::select! {
      _ = WAKE.notified() => {
        if !should_stay() {
          let _ = tx.send(Message::Close(None)).await;
          return End::Clean;
        }
      }
      _ = ping.tick() => {
        if !should_stay() {
          let _ = tx.send(Message::Close(None)).await;
          return End::Clean;
        }
        // на каждый ping сервер отвечает pong: два интервала тишины — TCP полуоткрыт (сменилась сеть)
        if heard.elapsed() > PING_EVERY * 2 {
          return End::Failed("сервер молчит — соединение потеряно".into());
        }
        let t0 = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0);
        if let Err(e) = tx.send(Message::Text(json!({"type": "ping", "t0": t0}).to_string().into())).await {
          return End::Failed(e.to_string());
        }
      }
      msg = rx.next() => {
        heard = Instant::now();
        match msg {
          Some(Ok(Message::Text(text))) => {
            if let Ok(v) = serde_json::from_str::<Value>(&text) {
              let _ = app.emit("live-event", v);
            }
          }
          Some(Ok(Message::Close(frame))) => return close_end(frame.map(|f| u16::from(f.code))),
          None => return End::Clean,
          Some(Ok(_)) => {}
          Some(Err(e)) => return End::Failed(e.to_string()),
        }
      }
    }
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn ws_url_from_api_base() {
    assert_eq!(ws_url("https://try-sonar.ru/api").as_deref(), Some("wss://try-sonar.ru/api/live"));
    assert_eq!(ws_url("http://127.0.0.1:8080/api/").as_deref(), Some("ws://127.0.0.1:8080/api/live"));
    assert_eq!(ws_url("ftp://x"), None);
  }

  #[test]
  fn backoff_grows_and_caps() {
    assert_eq!(backoff(0), Duration::from_secs(2));
    assert_eq!(backoff(2), Duration::from_secs(8));
    assert_eq!(backoff(30), Duration::from_secs(60));
  }

  #[test]
  fn server_refusals_are_not_clean() {
    assert_eq!(close_end(Some(4401)), End::Unauthorized);
    assert!(matches!(close_end(Some(4429)), End::Failed(_)));
    assert!(matches!(close_end(Some(1008)), End::Failed(_)));
    assert_eq!(close_end(Some(1000)), End::Clean);
    assert_eq!(close_end(Some(1012)), End::Clean);
    assert_eq!(close_end(None), End::Clean);
  }

  #[test]
  fn rejected_session_is_skipped_until_it_changes() {
    *REJECTED.lock().unwrap() = Some("old".into());
    assert!(!usable(&Some("old".into())));
    assert!(usable(&Some("new".into())));
    assert!(!usable(&None));
    *REJECTED.lock().unwrap() = None;
  }

  #[test]
  fn tls_config_builds_without_global_provider() {
    // ring (из tauri-plugin-updater) и aws-lc в одном дереве: `ClientConfig::builder()` тут паникует, наш — нет
    assert!(crate::tls::client_config().is_ok());
  }
}
