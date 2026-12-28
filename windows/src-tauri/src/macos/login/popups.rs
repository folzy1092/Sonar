use std::sync::{Arc, Mutex, atomic::{AtomicU64, Ordering}};
use tauri::{AppHandle, Url, WebviewUrl, WebviewWindow, WebviewWindowBuilder, Wry, webview::NewWindowResponse};

// При Allow WebKit создаёт отдельное NSWindow, которое может остаться белым
// после входа. У каждой попытки свой набор окон, без обхода остальных окон Sonar.
pub struct SoundCloudPopups(Arc<Mutex<Option<Vec<WebviewWindow>>>>);

impl SoundCloudPopups {
  pub fn new() -> Self {
    Self(Arc::new(Mutex::new(Some(Vec::new()))))
  }

  pub fn attach<'a>(&self, app: &AppHandle, builder: WebviewWindowBuilder<'a, Wry, AppHandle>)
    -> WebviewWindowBuilder<'a, Wry, AppHandle> {
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let app = app.clone();
    let children = self.0.clone();
    builder.on_new_window(move |_, features| {
      if children.lock().unwrap().is_none() { return NewWindowResponse::Deny; }
      let label = format!("login-soundcloud-popup-{}", NEXT.fetch_add(1, Ordering::Relaxed));
      // WebKit сам откроет исходный адрес с window.opener и хранилищем родителя.
      let blank = WebviewUrl::External(Url::parse("about:blank").unwrap());
      let Ok(window) = WebviewWindowBuilder::new(&app, label, blank)
        .title("SoundCloud").window_features(features).build()
      else {
        log::warn!("SoundCloud: не удалось открыть дополнительное окно входа");
        return NewWindowResponse::Deny;
      };
      // Вход мог завершиться, пока создавалось новое окно. Не держим блокировку
      // во время вызовов AppKit.
      if let Some(open) = children.lock().unwrap().as_mut() {
        open.push(window.clone());
        return NewWindowResponse::Create { window };
      }
      let _ = window.destroy();
      NewWindowResponse::Deny
    })
  }
}

impl Drop for SoundCloudPopups {
  fn drop(&mut self) {
    let windows = self.0.lock().unwrap().take().unwrap_or_default();
    for window in windows { let _ = window.destroy(); }
  }
}
