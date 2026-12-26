//! Only validated public share targets cross into the main webview. A single slot bridges frontend startup.
use std::sync::Mutex;
use tauri::{Emitter, Manager};

#[derive(Debug, PartialEq, Eq, serde::Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Target {
  Track { #[serde(rename = "ref")] reference: String },
  Playlist { code: String },
}

fn parse(raw: &str) -> Option<Target> {
  if let Some(code) = raw.strip_prefix("sonar://playlist/") {
    return (code.len() == 7 && code.bytes().all(|b| b.is_ascii_alphanumeric()))
      .then(|| Target::Playlist { code: code.to_owned() });
  }
  let track = raw.strip_prefix("sonar://track/")?;
  public_track(track)?;
  Some(Target::Track { reference: track.to_owned() })
}

/// Только те треки, которые можно открыть из публичной ссылки Sonar.
pub(crate) fn public_track(track: &str) -> Option<(&str, &str)> {
  let (service, id) = track.split_once(':')?;
  let valid = match service {
    "sc" | "ym" => !id.is_empty() && id.len() <= (if service == "sc" { 14 } else { 12 }) && id.bytes().all(|b| b.is_ascii_digit()),
    "yt" => id.len() == 11 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
    "sp" => id.len() == 22 && id.bytes().all(|b| b.is_ascii_alphanumeric()),
    _ => false,
  };
  valid.then_some((service, id))
}

#[derive(Default)]
pub struct Inbox(Mutex<Option<Target>>);
impl Inbox {
  pub fn new(args: impl Iterator<Item = String>) -> Self {
    Self(Mutex::new(args.filter_map(|arg| parse(&arg)).last()))
  }
  fn put(&self, args: impl Iterator<Item = String>) -> bool {
    let Some(next) = args.filter_map(|arg| parse(&arg)).last() else { return false };
    *self.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(next);
    true
  }
  fn take(&self) -> Option<Target> { self.0.lock().unwrap_or_else(|e| e.into_inner()).take() }
}

pub fn offer(app: &tauri::AppHandle, args: impl Iterator<Item = String>) {
  if app.state::<Inbox>().put(args) {
    let _ = app.emit_to("main", "shared-link:ready", ());
  }
}

#[tauri::command]
pub fn take_shared_link(window: tauri::WebviewWindow, state: tauri::State<'_, Inbox>) -> Option<Target> {
  if window.label() == "main" { state.take() } else { None }
}

#[cfg(test)]
mod tests {
  use super::*;

  fn track(reference: &str) -> Option<Target> { Some(Target::Track { reference: reference.to_owned() }) }
  fn playlist(code: &str) -> Option<Target> { Some(Target::Playlist { code: code.to_owned() }) }

  #[test]
  fn cold_and_warm_deliver_only_the_latest_valid_target_once() {
    let inbox = Inbox::new(["sonar://track/sc:42".into()].into_iter());
    assert_eq!(inbox.take(), track("sc:42"));
    assert!(inbox.take().is_none());
    assert!(inbox.put(["sonar://track/yt:abc123_X-yZ".into(), "sonar://track/ym:18".into()].into_iter()));
    assert!(!inbox.put(["sonar://auth/demo".into()].into_iter()));
    assert_eq!(inbox.take(), track("ym:18"));
    let cold = Inbox::new(["sonar://track/sc:42".into(), "sonar://playlist/AbC123z".into()].into_iter());
    assert_eq!(cold.take(), playlist("AbC123z"));
    assert!(cold.put(["sonar://playlist/AbC123z".into(), "sonar://playlist/aBc321Z".into()].into_iter()));
    assert!(!cold.put(["sonar://playlist/invalid!".into()].into_iter()));
    assert_eq!(cold.take(), playlist("aBc321Z"));
    assert!(cold.take().is_none());
    assert!(cold.put(["sonar://playlist/AbC123z".into(), "sonar://track/sc:7".into()].into_iter()));
    assert_eq!(cold.take(), track("sc:7"));
  }

  #[test]
  fn accepts_only_canonical_external_track_ids() {
    for s in ["https://example.test/t/", "sonar://track/local:3", "sonar://track/yt:short",
              "sonar://track/sc:12/3", "sonar://track/ym:+12", "sonar://track/ym:12?extra=1",
              "sonar://track/sc:123456789012345", "sonar://track/sp:short", "sonar://track/ym:４"] {
      assert_eq!(parse(s), None);
    }
    assert_eq!(parse("sonar://track/sp:0123456789ABCDEFGHIJKL"), track("sp:0123456789ABCDEFGHIJKL"));
  }

  #[test]
  fn playlist_code_is_a_single_exact_case_sensitive_base62_segment() {
    for s in ["sonar://playlist/abcdef", "sonar://playlist/abcdefgh", "sonar://playlist/abcdefg/",
              "sonar://playlist/abcdefg?x=1", "sonar://playlist/abcdefg#x", "sonar://playlist/abc%20fg",
              "sonar://playlist/abcdef_", "sonar://playlist/abcдefg", "sonar://playlist/abcdef\n",
              "sonar://playlist/../abcdefg", "sonar://user@playlist/abcdefg", "sonar://playlist:99/abcdefg"] {
      assert_eq!(parse(s), None, "{s}");
    }
    assert_eq!(parse("sonar://playlist/aBcDE90"), playlist("aBcDE90"));
  }

  #[test]
  fn ipc_payloads_distinguish_track_and_playlist() {
    assert_eq!(serde_json::to_value(track("sc:12").unwrap()).unwrap(), serde_json::json!({"kind":"track","ref":"sc:12"}));
    assert_eq!(serde_json::to_value(playlist("aBcDE90").unwrap()).unwrap(), serde_json::json!({"kind":"playlist","code":"aBcDE90"}));
  }
}
