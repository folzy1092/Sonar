//! Installed capability gate. Per-build opt-in is compiled into managed binaries, not a setting.
use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Manager};

use crate::commands::Db;

const ORIGIN: &str = "https://try-sonar.ru";
const MAX_LEASE_MS: u64 = 5 * 60_000;
const MAX_OFFLINE_MS: u64 = 60 * 60_000;

#[derive(Serialize, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Access {
  kind: &'static str,
  reason: Option<&'static str>,
  valid_for_ms: Option<u64>,
  valid_until_ms: Option<u64>,
  offline_until_ms: Option<u64>,
}

impl Access {
  fn state(kind: &'static str) -> Self {
    Self { kind, reason: None, valid_for_ms: None, valid_until_ms: None, offline_until_ms: None }
  }

  fn denied(reason: &'static str) -> Self {
    Self { reason: Some(reason), ..Self::state("denied") }
  }
}

#[derive(Deserialize)]
struct Decision {
  platform: String,
  build: u64,
  tag: String,
  allowed: bool,
  reason: String,
  channel: Option<String>,
  valid_until_ms: Option<u64>,
  offline_until_ms: Option<u64>,
  fallback_channel: String,
}

fn interpret(d: Decision, build: u64, tag: &str, authenticated: bool, now: u64) -> Access {
  if d.platform != crate::desktop::PLATFORM || d.build != build || d.tag != tag || d.fallback_channel != "release" {
    return Access::state("unavailable");
  }
  if (d.reason != "entitled" || !d.allowed) && d.offline_until_ms.is_some() {
    return Access::state("unavailable");
  }
  match (d.allowed, d.reason.as_str(), d.channel.as_deref(), d.valid_until_ms) {
    (true, "public", Some("release"), None) => Access::state("public"),
    (true, "entitled", Some("dev" | "beta" | "release"), Some(until)) if authenticated && until > now => {
      let online = until.min(now.saturating_add(MAX_LEASE_MS));
      let offline = d.offline_until_ms.unwrap_or(online).min(now.saturating_add(MAX_OFFLINE_MS));
      if offline < online { return Access::state("unavailable"); }
      Access { valid_for_ms: Some(online - now), valid_until_ms: Some(online), offline_until_ms: Some(offline), ..Access::state("restricted") }
    }
    (false, "sign_in_required", None, None) => Access::denied("sign_in_required"),
    (false, "access_denied", None, None) => Access::denied("access_denied"),
    (false, "unpublished" | "unavailable", None, None) => Access::denied("unpublished"),
    _ => Access::state("unavailable"),
  }
}

fn network_unavailable(error: &reqwest::Error) -> bool {
  use std::io::ErrorKind;
  if error.is_timeout() { return true; }
  let mut cause = std::error::Error::source(error);
  while let Some(error) = cause {
    if error.downcast_ref::<std::io::Error>().is_some_and(|e| matches!(e.kind(),
      ErrorKind::NetworkDown | ErrorKind::NetworkUnreachable | ErrorKind::HostUnreachable
        | ErrorKind::ConnectionRefused | ErrorKind::ConnectionReset | ErrorKind::NotConnected
        | ErrorKind::TimedOut
    )) { return true; }
    cause = error.source();
  }
  false
}

fn public_cached(path: &Path, tag: &str) -> bool {
  std::fs::metadata(path).is_ok_and(|m| m.is_file() && m.len() == tag.len() as u64)
    && std::fs::read_to_string(path).is_ok_and(|cached| cached == tag)
}

fn local_access(path: Option<&Path>, tag: &str, offline: bool) -> Option<Access> {
  if path.is_some_and(|p| public_cached(p, tag)) { return Some(Access::state("public")); }
  offline.then(|| Access::state("offline"))
}

fn remember_public(path: Option<&Path>, tag: &str, accepted: &Access) {
  if accepted.kind != "public" { return; }
  if let Some(path) = path {
    if let Some(dir) = path.parent() { let _ = std::fs::create_dir_all(dir); }
    let _ = std::fs::write(path, tag);
  }
}

fn official_session(app: &AppHandle) -> Option<String> {
  // Read Tauri state synchronously: no borrow of the IPC request or DB guard crosses an await.
  let db = app.try_state::<Db>()?;
  (crate::account::base(&db.0) == crate::account::DEFAULT_API).then(crate::account::token).flatten()
}

/// The renderer cannot pick an identity or origin. No token, private grant, or borrowed custom sync URL is stored.
#[tauri::command]
pub(crate) async fn installed_build_access(app: AppHandle) -> Access {
  if option_env!("SONAR_ENFORCE_BUILD_ACCESS") != Some("1") {
    return Access::state("disabled");
  }
  let version = &app.package_info().version;
  let Some(build) = crate::build_info::build_number().filter(|n| (1..=999_999_999).contains(n)) else {
    return Access::denied("unpublished");
  };
  if version.build.as_str() != build.to_string() { return Access::denied("unpublished"); }
  let tag = format!("{}{version}", crate::desktop::CURRENT.tag);
  let path = app.path().app_data_dir().ok().map(|dir| dir.join("public-installed-build-v1").join(&tag));
  // Public promotion is durable on the server. Cache only the exact current public build, never a private lease.
  if let Some(local) = local_access(path.as_deref(), &tag, crate::offline::guard().is_err()) { return local; }

  // Never send a token belonging to a configured custom account server to the official origin.
  let session = official_session(&app);
  let request = crate::net::update_client().get(format!("{ORIGIN}/api/updates/access/{}/{build}", crate::desktop::PLATFORM))
    .query(&[("tag", &tag)]).timeout(Duration::from_secs(8));
  let request = if let Some(token) = session.as_deref() { request.bearer_auth(token) } else { request };
  let mut response = match request.send().await {
    Ok(response) => response,
    Err(error) if session.is_some() && session == official_session(&app) && network_unavailable(&error) =>
      return Access::state("offline"),
    Err(_) => return Access::state("unavailable"),
  };
  if response.status() != reqwest::StatusCode::OK { return Access::state("unavailable"); }
  let mut body = Vec::new();
  loop {
    let next = match response.chunk().await {
      Ok(chunk) => chunk,
      Err(error) if session.is_some() && session == official_session(&app) && network_unavailable(&error) =>
        return Access::state("offline"),
      Err(_) => return Access::state("unavailable"),
    };
    let Some(chunk) = next else {
      if crate::offline::guard().is_err() || session != official_session(&app) { return Access::state("unavailable"); }
      let Ok(d) = serde_json::from_slice::<Decision>(&body) else { break; };
      let Ok(clock) = SystemTime::now().duration_since(UNIX_EPOCH) else { return Access::state("unavailable"); };
      let now = clock.as_millis() as u64;
      let accepted = interpret(d, build, &tag, session.is_some(), now);
      remember_public(path.as_deref(), &tag, &accepted);
      return accepted;
    };
    if body.len() + chunk.len() > 4096 { break; }
    body.extend_from_slice(&chunk);
  }
  Access::state("unavailable")
}

#[cfg(test)]
mod tests {
  use super::*;

  const TAG: &str = if cfg!(target_os = "macos") { "macos-v1.2.0+42" } else { "windows-v1.2.0+42" };

  fn pending() -> Decision {
    Decision { platform: crate::desktop::PLATFORM.into(), build: 42, tag: TAG.into(),
      allowed: true, reason: "entitled".into(), channel: Some("beta".into()), valid_until_ms: Some(1700),
      offline_until_ms: None, fallback_channel: "release".into() }
  }

  #[test]
  fn restart_offline_remembers_only_exact_public_build_and_rechecks_private_on_return() {
    const CHILD: &str = "SONAR_TEST_ACCESS_RESTART";
    let tag = TAG;
    if let Some(root) = std::env::var_os(CHILD) {
      let dir = std::path::PathBuf::from(root);
      let public = dir.join("release").join(tag);
      let private = dir.join("beta").join(tag);
      assert_eq!(local_access(Some(&public), tag, true).unwrap().kind, "public");
      assert_eq!(local_access(Some(&public), "windows-v1.2.0+43", true).unwrap().kind, "offline");
      assert!(!private.exists());
      assert_eq!(local_access(Some(&private), tag, true).unwrap().kind, "offline");
      assert!(local_access(Some(&private), tag, false).is_none());
      assert_eq!(interpret(pending(), 42, tag, true, 1500).kind, "restricted");
      std::process::exit(72);
    }
    let dir = crate::local::fixtures::temp_dir("access-restart");
    let public = Decision { reason: "public".into(), channel: Some("release".into()), valid_until_ms: None, ..pending() };
    remember_public(Some(&dir.join("release").join(tag)), tag, &interpret(public, 42, tag, false, 1500));
    remember_public(Some(&dir.join("beta").join(tag)), tag, &interpret(pending(), 42, tag, true, 1500));
    let name = std::thread::current().name().unwrap().to_owned();
    let status = std::process::Command::new(std::env::current_exe().unwrap())
      .args(["--exact", &name]).env(CHILD, &dir).status().unwrap();
    std::fs::remove_dir_all(dir).unwrap();
    assert_eq!(status.code(), Some(72));
  }

  #[test]
  fn offline_window_is_bounded_and_cannot_override_contradictory_response() {
    let now = 1500;
    let tag = TAG;
    let lease = Decision { offline_until_ms: Some(now + MAX_OFFLINE_MS * 2), ..pending() };
    assert_eq!(interpret(lease, 42, tag, true, now).offline_until_ms, Some(now + MAX_OFFLINE_MS));
    let old = interpret(pending(), 42, tag, true, now);
    assert_eq!(old.offline_until_ms, old.valid_until_ms);
    let inconsistent = Decision { offline_until_ms: Some(1699), ..pending() };
    assert_eq!(interpret(inconsistent, 42, tag, true, now).kind, "unavailable");
  }

  #[test]
  fn only_exact_public_or_current_authenticated_lease_is_allowed() {
    let other = if cfg!(target_os = "macos") { "windows" } else { "macos" };
    let foreign = Decision { platform: other.into(), ..pending() };
    assert_eq!(interpret(foreign, 42, TAG, true, 1500).kind, "unavailable");
    assert_eq!(interpret(pending(), 42, TAG, true, 1500).valid_for_ms, Some(200));
    assert_eq!(interpret(pending(), 42, TAG, true, 1700).kind, "unavailable");
    assert_eq!(interpret(pending(), 42, TAG, false, 1500).kind, "unavailable");
    assert_eq!(interpret(pending(), 42, "windows-v9.2.0+42", true, 1500).kind, "unavailable");
    let public = Decision { reason: "public".into(), channel: Some("release".into()), valid_until_ms: None, ..pending() };
    assert_eq!(interpret(public, 42, TAG, false, 1500).kind, "public");
  }
}
