//! У Dock и строки меню одни команды и названия, включая состояние паузы.
use std::sync::{OnceLock, atomic::{AtomicBool, Ordering}};
use tauri::{AppHandle, Emitter, Wry, menu::{CheckMenuItem, MenuItem}};

unsafe extern "C" {
  fn sonar_setup_dock(callback: extern "C" fn(i32)) -> bool;
  fn sonar_dock_labels(data: *const u8, size: usize);
  fn sonar_reply_quit();
  fn sonar_notification_preference(change: i32) -> i32;
  fn sonar_notify(kind: i32, body: *const u8, size: usize);
}

struct Menu {
  app: AppHandle,
  items: [MenuItem<Wry>; 5],
  offline: CheckMenuItem<Wry>,
}
static MENU: OnceLock<Menu> = OnceLock::new();
static DOCK_READY: AtomicBool = AtomicBool::new(false);
static QUIT_REQUESTED: AtomicBool = AtomicBool::new(false);

extern "C" fn perform(action: i32) {
  let Some(menu) = MENU.get() else { return };
  let app = &menu.app;
  match action {
    0 => crate::tray::show_main(app),
    1..=3 => { let _ = app.emit("media-control", ["previous", "toggle", "next"][(action - 1) as usize]); }
    4 => {
      QUIT_REQUESTED.store(true, Ordering::Release);
      crate::sync::flush_and_exit(app);
    }
    _ => {}
  }
}

pub fn setup(app: &AppHandle, items: [MenuItem<Wry>; 5], offline: CheckMenuItem<Wry>) {
  if MENU.set(Menu { app: app.clone(), items, offline }).is_err() { return; }
  // Обработчики делегата устанавливаются один раз на основном потоке.
  DOCK_READY.store(unsafe { sonar_setup_dock(perform) }, Ordering::Release);
}

pub fn ready() -> bool { DOCK_READY.load(Ordering::Acquire) }

pub fn update(labels: [String; 6]) {
  let Some(menu) = MENU.get() else { return };
  for (item, title) in menu.items.iter().zip(&labels) { let _ = item.set_text(title); }
  let _ = menu.offline.set_text(&labels[5]);
  if let Ok(json) = serde_json::to_vec(&labels) {
    unsafe { sonar_dock_labels(json.as_ptr(), json.len()) }
  }
}

// Для Cmd+Q, выхода через Dock или завершения сеанса отвечаем AppKit только после общей синхронизации.
pub fn finish_quit() -> bool {
  if !QUIT_REQUESTED.swap(false, Ordering::AcqRel) { return false; }
  unsafe { sonar_reply_quit() }
  true
}

#[tauri::command]
pub async fn mac_notification_preference(window: tauri::WebviewWindow, enabled: Option<bool>) -> &'static str {
  if window.label() != "main" { return "unavailable"; }
  let change = enabled.map_or(-1, i32::from);
  // Только прямое действие пользователя может запросить разрешение.
  match tauri::async_runtime::spawn_blocking(move || unsafe { sonar_notification_preference(change) }).await {
    Ok(0) => "off",
    Ok(1) => "on",
    Ok(2) => "denied",
    _ => "unavailable",
  }
}

#[tauri::command]
pub fn mac_notify(window: tauri::WebviewWindow, kind: i32, body: String) {
  if window.label() != "main" || !(0..=2).contains(&kind) || body.is_empty() || body.len() > 256 { return; }
  unsafe { sonar_notify(kind, body.as_ptr(), body.len()) }
}
