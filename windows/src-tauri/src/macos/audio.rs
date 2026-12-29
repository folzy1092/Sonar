//! WKWebView не умеет выбирать выход у AudioContext. Только для явно выбранного
//! устройства после общего графа работает AudioQueue. Системный выход остаётся у WebKit.
use std::ffi::{CStr, CString, c_char, c_void};
use std::sync::{Mutex, OnceLock, mpsc::{self, SyncSender, TrySendError}};
use std::time::Duration;
use tauri::{AppHandle, Emitter, WebviewWindow, async_runtime, ipc::{InvokeBody, Request}};

unsafe extern "C" {
  fn sonar_outputs() -> *mut c_char;
  fn free(ptr: *mut c_void);
  fn sonar_input_busy() -> bool;
  fn sonar_watch_audio(event: extern "C" fn(i32));
  fn sonar_open_output(key: *const c_char, rate: f64) -> *mut c_void;
  fn sonar_output_write(queue: *mut c_void, samples: *const c_void, size: usize) -> bool;
  fn sonar_close_output(queue: *mut c_void);
  fn sonar_output_idle(queue: *mut c_void);
}

pub fn input_busy() -> bool {
  // Запрашивается только состояние входа, без открытия микрофона.
  unsafe { sonar_input_busy() }
}

#[tauri::command]
pub async fn mac_call_active() -> Result<bool, String> {
  // HAL может ожидать системный аудиодрайвер. Не блокируем AppKit и WebKit на старте.
  async_runtime::spawn_blocking(input_busy).await.map_err(|e| e.to_string())
}

static APP: OnceLock<AppHandle> = OnceLock::new();
pub fn watch(app: &AppHandle) {
  extern "C" fn changed(kind: i32) {
    if let Some(app) = APP.get() {
      let event = match kind { 1 => "sleep", 2 => "wake", _ => "devices" };
      let _ = app.emit_to("main", "mac:audio", event);
    }
  }
  if APP.set(app.clone()).is_ok() {
    // Оба обработчика живут до завершения приложения.
    unsafe { sonar_watch_audio(changed) };
  }
}

#[derive(serde::Serialize, serde::Deserialize)]
pub struct Device {
  id: String,
  label: String,
  primary: bool,
}

#[tauri::command]
pub async fn mac_outputs() -> Result<Vec<Device>, String> {
  // Перечисление устройств и запросы их свойств у HAL не должны задерживать UI.
  async_runtime::spawn_blocking(read_outputs).await.map_err(|e| e.to_string())?
}

fn read_outputs() -> Result<Vec<Device>, String> {
  // Audio.m отдаёт копию JSON из strndup. Разбираем до освобождения.
  unsafe {
    let bytes = sonar_outputs();
    if bytes.is_null() { return Err("Core Audio".into()); }
    let result = serde_json::from_slice(CStr::from_ptr(bytes).to_bytes());
    free(bytes.cast());
    result.map_err(|e| e.to_string())
  }
}

struct Session {
  serial: u32,
  packets: SyncSender<Vec<u8>>,
}
static OUTPUT: Mutex<Option<Session>> = Mutex::new(None);
const PACKET: usize = 1024 * 2 * size_of::<f32>();

fn validate(id: &str, rate: f64) -> bool {
  id.strip_prefix("mac:").is_some_and(|key| key.len() == 64 && key.bytes().all(|b| b.is_ascii_hexdigit()))
    && (8000.0..=192000.0).contains(&rate)
}

#[tauri::command]
pub async fn mac_open_output(window: WebviewWindow, id: String, rate: f64) -> Result<u32, String> {
  if window.label() != "main" || !validate(&id, rate) { return Err("AudioDevice".into()); }
  let key = CString::new(id).map_err(|e| e.to_string())?;
  let (tx, rx) = mpsc::sync_channel::<Vec<u8>>(4);
  let (ready, opened) = tokio::sync::oneshot::channel();
  let serial = SERIAL.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
  std::thread::Builder::new().name("sonar-output".into()).spawn(move || {
    // Указатель не покидает поток. AudioQueueDispose завершает callback до удаления очереди.
    let queue = unsafe { sonar_open_output(key.as_ptr(), rate) };
    if queue.is_null() { return; }
    let _ = ready.send(());
    let mut playing = false;
    loop {
      let packet = if playing {
        match rx.recv_timeout(Duration::from_millis(350)) {
          Ok(packet) => packet,
          Err(mpsc::RecvTimeoutError::Timeout) => {
            unsafe { sonar_output_idle(queue) };
            playing = false;
            continue;
          }
          Err(_) => break,
        }
      } else if let Ok(packet) = rx.recv() { packet } else { break };
      // Длина и номер проверены на границе IPC. C копирует данные в свой буфер.
      if !unsafe { sonar_output_write(queue, packet.as_ptr().cast(), packet.len()) } {
        let _ = window.emit("mac:output-error", serial);
        break;
      }
      playing = true;
    }
    unsafe { sonar_close_output(queue) };
  }).map_err(|e| e.to_string())?;
  opened.await.map_err(|_| "AudioQueue".to_owned())?;
  *OUTPUT.lock().unwrap_or_else(|e| e.into_inner()) = Some(Session { serial, packets: tx });
  Ok(serial)
}

static SERIAL: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(1);

#[tauri::command]
pub fn mac_close_output(serial: u32) {
  let mut output = OUTPUT.lock().unwrap_or_else(|e| e.into_inner());
  if output.as_ref().is_some_and(|active| serial == active.serial) {
    *output = None;
  }
}

fn send(output: Option<&Session>, bytes: &[u8]) -> Result<(), &'static str> {
  if bytes.len() != PACKET + 4 { return Err("PCM length"); }
  let serial = u32::from_le_bytes(bytes[..4].try_into().unwrap());
  let active = output.filter(|o| o.serial == serial).ok_or("AudioDevice")?;
  match active.packets.try_send(bytes[4..].to_vec()) {
    Ok(()) | Err(TrySendError::Full(_)) => Ok(()),
    Err(TrySendError::Disconnected(_)) => Err("AudioQueue"),
  }
}

#[tauri::command]
pub fn mac_output_pcm(window: WebviewWindow, request: Request<'_>) -> Result<(), &'static str> {
  let InvokeBody::Raw(packet) = request.body() else { return Err("PCM"); };
  if window.label() != "main" { return Err("AudioDevice"); }
  let guard = OUTPUT.lock().unwrap_or_else(|e| e.into_inner());
  send(guard.as_ref(), packet)
}

#[cfg(test)]
mod tests {
  use super::*;

  #[tokio::test]
  async fn routes_are_local_and_bad_ids_or_rates_never_open_an_output() {
    for device in mac_outputs().await.unwrap() { assert!(validate(&device.id, 48000.0)); }
    assert!(!validate("default", 44100.0));
    assert!(!validate(&format!("mac:{}", "a".repeat(64)), f64::NAN));
    assert!(!validate("mac:bad", 44100.0));
  }

  #[test]
  fn only_exact_packets_for_the_current_route_reach_the_worker() {
    let (tx, rx) = mpsc::sync_channel(1);
    let session = Session { serial: 5, packets: tx };
    let mut packet = vec![0; PACKET + 4];
    assert!(send(Some(&session), &packet).is_err());
    packet[0] = 5;
    assert!(send(Some(&session), &packet[..PACKET]).is_err());
    assert!(send(None, &packet).is_err());
    packet[4] = 17;
    send(Some(&session), &packet).unwrap();
    assert_eq!(rx.recv().unwrap(), packet[4..]);
    drop(rx);
    assert!(send(Some(&session), &packet).is_err());
  }
}
