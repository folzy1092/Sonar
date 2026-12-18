//! Only a validated public track reference crosses into the main webview. A single slot bridges frontend startup.
use std::sync::Mutex;
use tauri::{Emitter, Manager};

fn parse(raw: &str) -> Option<&str> {
  let track = raw.strip_prefix("sonar://track/")?;
  let (service, id) = track.split_once(':')?;
  let valid = match service {
    "sc" | "ym" => !id.is_empty() && id.len() <= (if service == "sc" { 14 } else { 12 }) && id.bytes().all(|b| b.is_ascii_digit()),
    "yt" => id.len() == 11 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
    "sp" => id.len() == 22 && id.bytes().all(|b| b.is_ascii_alphanumeric()),
    _ => false,
  };
  valid.then_some(track)
}

#[derive(Default)]
pub struct Inbox(Mutex<Option<String>>);
impl Inbox {
  pub fn new(args: impl Iterator<Item = String>) -> Self {
    Self(Mutex::new(args.filter_map(|arg| parse(&arg).map(str::to_owned)).last()))
  }
  fn put(&self, args: impl Iterator<Item = String>) -> bool {
    let Some(next) = args.filter_map(|arg| parse(&arg).map(str::to_owned)).last() else { return false };
    *self.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(next);
    true
  }
  fn take(&self) -> Option<String> { self.0.lock().unwrap_or_else(|e| e.into_inner()).take() }
}

pub fn offer(app: &tauri::AppHandle, args: impl Iterator<Item = String>) {
  if app.state::<Inbox>().put(args) {
    let _ = app.emit_to("main", "shared-track:ready", ());
  }
}

#[tauri::command]
pub fn take_shared_track(window: tauri::WebviewWindow, state: tauri::State<'_, Inbox>) -> Option<String> {
  if window.label() == "main" { state.take() } else { None }
}

#[cfg(test)]
mod tests {
  use super::*;
  #[test]
  fn cold_and_warm_deliver_only_the_latest_track_once() {
    let inbox = Inbox::new(["sonar://track/sc:42".into()].into_iter());
    assert_eq!(inbox.take().as_deref(), Some("sc:42"));
    assert!(inbox.take().is_none());
    assert!(inbox.put(["sonar://track/yt:abc123_X-yZ".into(), "sonar://track/ym:18".into()].into_iter()));
    assert!(!inbox.put(["sonar://auth/demo".into()].into_iter()));
    assert_eq!(inbox.take().as_deref(), Some("ym:18"));
  }
  #[test]
  fn accepts_only_canonical_external_track_ids() {
    for s in ["https://example.test/t/", "sonar://track/local:3", "sonar://track/yt:short",
              "sonar://track/sc:12/3", "sonar://track/ym:+12", "sonar://track/ym:12?extra=1",
              "sonar://track/sc:123456789012345", "sonar://track/sp:short", "sonar://track/ym:４"] {
      assert_eq!(parse(s), None);
    }
    assert_eq!(parse("sonar://track/sp:0123456789ABCDEFGHIJKL"), Some("sp:0123456789ABCDEFGHIJKL"));
  }
}
