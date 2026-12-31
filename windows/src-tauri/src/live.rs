//! Живые события сервера (WS `/api/live`, server/sonar/live.py): новые сообщения, правки, прочтения, позже — комнаты.
//! Одно соединение на ПК; каждое событие уходит во фронт как `live-event` (JSON как есть). Без входа и в офлайне
//! («ни байта», `offline.rs`) не подключаемся: включение офлайна и выход из аккаунта будят задачу (`wake`), и она
//! закрывает соединение сразу. Обрыв — переподключение с паузой 2…60 с; отказ сервера (4401 сессия отозвана, 4429
//! занято, 1008) — тоже с растущей паузой, а при 4401 ждём другую сессию. TLS — общий `tls::client_config` (один
//! провайдер aws-lc и встроенные корни, если антивирус подменяет сертификат). Тишина дольше двух пингов — соединение
//! полуоткрыто (сменили Wi‑Fi), рвём. Фронт без событий сам опрашивает REST — живое лишь ускоряет.
//!
//! Обратно, во фронт → сервер: `live_send` кладёт сообщение (`room.*` и `ping`) в очередь текущей сессии; нет связи —
//! ошибка `no_live`, фронт покажет текст и повторит `room.join` по событию `live-state` (комнаты, docs/ROOMS.md).
//! REST комнат и `GET /config` — `room_api`: путь из узкого белого списка, ошибка сервера уходит кодом `room:<code>`.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tauri::{Emitter, Manager, State};
use tokio::sync::mpsc::{channel, Sender};
use tokio::sync::Notify;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::Connector;

use crate::account::CallError;
use crate::commands::Db;
use crate::services::Core;

const PING_EVERY: Duration = Duration::from_secs(25);
const IDLE_WAIT: Duration = Duration::from_secs(20);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_BACKOFF: u64 = 60;
/// Сообщение фронта по сокету: комнатам хватает десятков байт.
const MAX_OUT_BYTES: usize = 4096;
/// Сколько сообщений фронта ждёт отправки: сокет не успевает — лишнее отклоняем (`no_live`), память не растёт.
const OUT_QUEUE: usize = 64;
const API_TIMEOUT: Duration = Duration::from_secs(15);

static CONNECTED: AtomicBool = AtomicBool::new(false);
static WAKE: LazyLock<Notify> = LazyLock::new(Notify::new);
/// Сессия, которую сервер отверг (4401): с ней не стучимся, ждём новую.
static REJECTED: Mutex<Option<u64>> = Mutex::new(None);
/// Очередь исходящих текущей сессии; вне сессии — `None`.
static OUT: Mutex<Option<Sender<String>>> = Mutex::new(None);

/// Можно ли слать это сообщение с фронта: объект с `type` — `ping` или `room.*`, не длиннее [`MAX_OUT_BYTES`].
/// Остальное (чаты, права) — только через REST; сервер сам игнорирует чужие типы, но лишнего не пускаем.
pub fn outgoing_ok(msg: &Value) -> Result<String, String> {
  let kind = msg.get("type").and_then(Value::as_str).unwrap_or("");
  if kind != "ping" && !kind.starts_with("room.") {
    return Err("bad_message".into());
  }
  let text = msg.to_string();
  if text.len() > MAX_OUT_BYTES {
    return Err("bad_message".into());
  }
  Ok(text)
}

/// Положить сообщение в очередь сессии из `slot`; сессии нет или она закрылась — `no_live`.
fn push(slot: &Mutex<Option<Sender<String>>>, msg: &Value) -> Result<(), String> {
  let text = outgoing_ok(msg)?;
  let guard = slot.lock().map_err(|_| "no_live".to_string())?;
  match guard.as_ref() {
    Some(tx) => tx.try_send(text).map_err(|_| "no_live".into()), // очередь полна или сессия закрылась
    None => Err("no_live".into()),
  }
}

/// Держатель очереди исходящих: снимает её из [`OUT`], когда сессия кончилась.
struct OutSlot;

impl OutSlot {
  fn set(tx: Sender<String>) -> Self {
    if let Ok(mut slot) = OUT.lock() {
      *slot = Some(tx);
    }
    OutSlot
  }
}

impl Drop for OutSlot {
  fn drop(&mut self) {
    if let Ok(mut slot) = OUT.lock() {
      *slot = None;
    }
  }
}

/// Фронт → сервер по живому сокету (`room.join`, `room.op`, `ping`…). Нет соединения — `Err("no_live")`.
#[tauri::command]
pub fn live_send(msg: Value) -> Result<(), String> {
  push(&OUT, &msg)
}

/// REST комнат (API.md «Комнаты») и `GET /config` (`room_limit`) — только эти пути и методы.
pub fn room_route_ok(method: &str, path: &str) -> bool {
  let p = path.strip_prefix('/').unwrap_or(path);
  let segs: Vec<&str> = p.split('/').collect();
  let id_ok = |s: &str| !s.is_empty() && s.len() <= 64 && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-');
  match (method.to_ascii_uppercase().as_str(), segs.as_slice()) {
    ("GET", ["config"]) => true,
    ("GET" | "POST", ["rooms"]) => true,
    ("POST", ["rooms", "queue", "part" | "create"]) => true,
    ("POST", ["rooms", id, "queue", "part" | "finish" | "resolve"]) => id_ok(id),
    ("GET", ["rooms", id, "queue", "proposals"]) => id_ok(id),
    ("GET", ["rooms", id]) => id_ok(id),
    ("GET" | "POST", ["rooms", id, "access"]) => id_ok(id),
    ("POST", ["rooms", id, "invite" | "enter" | "remove"]) => id_ok(id),
    _ => false,
  }
}

/// Ошибка комнатного запроса для фронта: вход закончился — как везде (`signed_out`, `banned:`), ответ сервера —
/// `room:<code>` (код фронт переводит в текст), сеть и офлайн — готовым текстом.
fn room_front(e: CallError) -> String {
  match e {
    CallError::Api(api) => {
      let code = api.code.clone();
      let front = CallError::Api(api).into_front();
      if crate::account::session_ended(&front) { front } else { format!("room:{code}") }
    }
    other => other.into_front(),
  }
}

#[tauri::command]
pub async fn room_api(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, method: String, path: String, body: Option<Value>) -> Result<Value, String> {
  if !room_route_ok(&method, &path) {
    return Err("bad_path".into());
  }
  let m = if method.eq_ignore_ascii_case("POST") { reqwest::Method::POST } else { reqwest::Method::GET };
  // `config` открыт и без входа; комнаты — с сессией
  let auth = !path.trim_start_matches('/').starts_with("config");
  crate::account::request(&core, &db.0, m, &path, body, auth, API_TIMEOUT).await.map_err(room_front)
}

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

fn usable(generation: Option<u64>) -> bool {
  generation.is_some() && REJECTED.lock().map(|r| *r != generation).unwrap_or(false)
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
    let generation = token.as_deref().and_then(crate::account::live_generation);
    if crate::offline::is_on() || !usable(generation) {
      idle(IDLE_WAIT).await;
      continue;
    }
    let (Some(token), Some(generation)) = (token, generation) else { continue };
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
    let end = session(&app, &url, &token, generation).await;
    CONNECTED.store(false, Ordering::Relaxed);
    let _ = app.emit("live-state", false);
    match end {
      End::Clean => fails = 0,
      End::Unauthorized => {
        if let Ok(mut r) = REJECTED.lock() {
          *r = Some(generation);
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

fn should_stay(token: &str, generation: u64) -> bool {
  !crate::offline::is_on() && crate::account::live_generation(token) == Some(generation)
}

async fn session(app: &tauri::AppHandle, url: &str, token: &str, generation: u64) -> End {
  let current = || should_stay(token, generation);
  if !current() {
    return End::Clean;
  }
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
  if !current() {
    return End::Clean;
  }
  let (mut tx, mut rx) = ws.split();
  let (out_tx, mut out_rx) = channel::<String>(OUT_QUEUE);
  // очередь живёт, пока живёт сессия (при любом `return` ниже — снимется); неотправленное не копим: после
  // переподключения фронт сам повторит `room.join`
  let _out = OutSlot::set(out_tx);
  CONNECTED.store(true, Ordering::Relaxed);
  let _ = app.emit("live-state", true);
  let mut ping = tokio::time::interval(PING_EVERY);
  let mut heard = Instant::now();
  loop {
    tokio::select! {
      _ = WAKE.notified() => {
        if !current() {
          let _ = tx.send(Message::Close(None)).await;
          return End::Clean;
        }
      }
      Some(text) = out_rx.recv() => {
        if !current() {
          return End::Clean;
        }
        if let Err(e) = tx.send(Message::Text(text.into())).await {
          return End::Failed(e.to_string());
        }
      }
      _ = ping.tick() => {
        if !current() {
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
        if !current() {
          return End::Clean;
        }
        heard = Instant::now();
        match msg {
          Some(Ok(Message::Text(text))) => {
            if let Ok(v) = serde_json::from_str::<Value>(&text) {
              if !current() {
                return End::Clean;
              }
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
    *REJECTED.lock().unwrap() = Some(7);
    assert!(!usable(Some(7)));
    assert!(usable(Some(8)));
    assert!(!usable(None));
    *REJECTED.lock().unwrap() = None;
  }

  #[test]
  fn live_send_without_session_is_an_error_not_a_panic() {
    let none = Mutex::new(None);
    assert_eq!(push(&none, &json!({"type": "room.join", "room": "r_1"})), Err("no_live".into()));
    // сессия закрылась (приёмник брошен) — тоже ошибка
    let (tx, rx) = channel::<String>(OUT_QUEUE);
    drop(rx);
    assert_eq!(push(&Mutex::new(Some(tx)), &json!({"type": "ping", "t0": 1})), Err("no_live".into()));
  }

  #[test]
  fn live_send_rejects_when_queue_is_full() {
    let (tx, mut rx) = channel::<String>(2);
    let slot = Mutex::new(Some(tx));
    let ping = json!({"type": "ping", "t0": 1});
    assert_eq!(push(&slot, &ping), Ok(()));
    assert_eq!(push(&slot, &ping), Ok(()));
    assert_eq!(push(&slot, &ping), Err("no_live".into()));
    rx.try_recv().unwrap();
    assert_eq!(push(&slot, &ping), Ok(()));
  }

  #[test]
  fn live_send_queues_only_room_and_ping_messages() {
    let (tx, mut rx) = channel::<String>(OUT_QUEUE);
    let slot = Mutex::new(Some(tx));
    assert_eq!(push(&slot, &json!({"type": "room.op", "room": "r_1", "op": {"type": "next"}, "client_rev": 3})), Ok(()));
    let sent: Value = serde_json::from_str(&rx.try_recv().unwrap()).unwrap();
    assert_eq!(sent["op"]["type"], "next");
    assert_eq!(push(&slot, &json!({"type": "dm.message"})), Err("bad_message".into()));
    assert_eq!(push(&slot, &json!({"room": "r_1"})), Err("bad_message".into()));
    assert_eq!(push(&slot, &json!({"type": "room.suggest", "ref": "x".repeat(5000)})), Err("bad_message".into()));
    assert!(rx.try_recv().is_err());
  }

  #[test]
  fn room_bridge_allows_only_room_routes() {
    assert!(room_route_ok("POST", "rooms"));
    assert!(room_route_ok("GET", "rooms/abc/access"));
    assert!(room_route_ok("POST", "rooms/abc/access"));
    assert!(room_route_ok("POST", "rooms/abc/remove"));
    assert!(!room_route_ok("GET", "rooms/abc/remove"));
    assert!(!room_route_ok("POST", "rooms/abc/remove/extra"));
    assert!(room_route_ok("POST", "rooms/abc/enter"));
    assert!(!room_route_ok("GET", "rooms/abc/enter"));
    assert!(!room_route_ok("POST", "rooms/../access"));
    assert!(!room_route_ok("POST", "rooms/abc/enter/extra"));
    assert!(room_route_ok("POST", "rooms/queue/part"));
    assert!(room_route_ok("POST", "rooms/queue/create"));
    assert!(room_route_ok("POST", "rooms/r_1/queue/part"));
    assert!(room_route_ok("POST", "rooms/r_1/queue/finish"));
    assert!(room_route_ok("POST", "rooms/r_1/queue/resolve"));
    assert!(room_route_ok("GET", "rooms/r_1/queue/proposals"));
    assert!(!room_route_ok("POST", "rooms/../queue/finish"));
    assert!(!room_route_ok("GET", "rooms/r_1/queue/part"));
    assert!(!room_route_ok("POST", "rooms/r_1/queue/proposals"));
    assert!(!room_route_ok("POST", "rooms/r_1/queue/finish/extra"));
    assert!(!room_route_ok("GET", "rooms/queue/part"));
    assert!(!room_route_ok("POST", "rooms/queue/create/x"));
    assert!(!room_route_ok("POST", "rooms/queue/other"));
    assert!(room_route_ok("GET", "/rooms"));
    assert!(room_route_ok("GET", "rooms/r_abc-1"));
    assert!(room_route_ok("post", "rooms/r_abc-1/invite"));
    assert!(room_route_ok("GET", "config"));
    assert!(!room_route_ok("POST", "config"));
    assert!(!room_route_ok("DELETE", "rooms/r_1"));
    assert!(!room_route_ok("GET", "rooms/../me"));
    assert!(!room_route_ok("GET", "rooms/r_1/invite"));
    assert!(!room_route_ok("GET", "rooms/r_1/x/y"));
    assert!(!room_route_ok("GET", "rooms//"));
    assert!(!room_route_ok("GET", "me/devices"));
  }

  #[test]
  fn tls_config_builds_without_global_provider() {
    // ring (из tauri-plugin-updater) и aws-lc в одном дереве: `ClientConfig::builder()` тут паникует, наш — нет
    assert!(crate::tls::client_config().is_ok());
  }
}
