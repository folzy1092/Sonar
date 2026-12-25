//! One WebView zoom percent, independent of maximize/fullscreen state.
//! The old fullscreen parameter remains accepted for older profile readers.
use std::sync::atomic::{AtomicU32, Ordering};
use tauri::{Manager, WebviewWindow};

static WINDOW: AtomicU32 = AtomicU32::new(100);

fn clamp(percent: f64) -> u32 {
  if !percent.is_finite() || percent <= 0.0 { return 100; }
  percent.clamp(50.0, 200.0).round() as u32
}

pub fn apply(w: &WebviewWindow) {
  let _ = w.set_zoom(WINDOW.load(Ordering::Relaxed) as f64 / 100.0);
}

pub fn set(w: &WebviewWindow, kind: &str, percent: f64) {
  // Do not let an old profile's fullscreen scale overwrite the single scale.
  if kind != "window" { return; }
  WINDOW.store(clamp(percent), Ordering::Relaxed);
  apply(w);
}

pub fn setup(app: &tauri::App, window_pct: Option<f64>, _full_pct: Option<f64>) {
  WINDOW.store(window_pct.map(clamp).unwrap_or(100), Ordering::Relaxed);
  if let Some(w) = app.get_webview_window("main") { apply(&w); }
}

#[cfg(test)]
mod tests {
  use super::*;
  #[test]
  fn valid_and_legacy_zoom() {
    assert_eq!(clamp(0.0),100);
    assert_eq!(clamp(f64::NAN),100);
    assert_eq!(clamp(30.0),50);
    assert_eq!(clamp(110.4),110);
    assert_eq!(clamp(300.0),200);
  }
}
