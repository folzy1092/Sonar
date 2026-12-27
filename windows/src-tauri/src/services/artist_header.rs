//! Public-profile avatar recovery. Only confirmed canonical provider IDs enter here.
//! For SoundCloud we already have a metadata-only user endpoint; no track/discography calls.
use super::Core;
use crate::providers::{soundcloud, Artist};
use crate::providers::registry::ServiceId;
use anyhow::{anyhow, Result};

/// Mirrors server/sonar/onboarding_artists.py::ARTIST_ID.
pub(crate) fn canonical_artist_ref(reference: &str) -> Option<(ServiceId, &str)> {
  let (prefix, id) = reference.split_once(':')?;
  let numeric = !id.starts_with('0') && (1..=21).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_digit());
  match prefix {
    "sca" if numeric => Some((ServiceId::Sc, id)),
    "yma" if numeric => Some((ServiceId::Ym, id)),
    "spa" if id.len() == 22 && id.bytes().all(|b| b.is_ascii_alphanumeric()) => Some((ServiceId::Sp, id)),
    "yta" if (1..=128).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') => Some((ServiceId::Yt, id)),
    _ => None,
  }
}

pub(crate) fn usable_header(header: Artist, reference: &str) -> Option<Artist> {
  let photo = reqwest::Url::parse(header.avatar_url.as_deref()?).ok()?;
  if header.ref_ == reference && !header.name.trim().is_empty() && photo.scheme() == "https"
    && photo.host_str().is_some() && photo.username().is_empty() && photo.password().is_none() {
    Some(header)
  } else { None }
}

pub(crate) const TEMPORARY: &str = "artist_header_temporary";

/// Retry only known temporary failures; not rate limits, auth, invalid IDs or absent photos.
fn temporary(error: &anyhow::Error) -> bool {
  let text = error.to_string();
  error.downcast_ref::<reqwest::Error>().is_some_and(|e| e.is_timeout() || e.is_connect())
    || (500..600).any(|status| text.ends_with(&format!("(HTTP {status})")))
}

impl Core {
  pub(crate) async fn profile_artist_header(&self, reference: &str) -> Result<Option<Artist>> {
    let Some((ServiceId::Sc, id)) = canonical_artist_ref(reference) else { return Ok(None) };
    crate::offline::guard().map_err(|e| anyhow!(e))?;
    let http = &self.http();
    let mut lease = crate::offline::NetworkLease::new();
    let operation = self.with_sc_public(|creds| async move { soundcloud::SoundCloud { http, creds: &creds }.user(id).await });
    let result = lease.run(tokio::time::timeout(std::time::Duration::from_secs(8), operation)).await;
    match result {
      None => Err(anyhow!(crate::offline::MESSAGE)),
      Some(Err(_)) => Err(anyhow!(TEMPORARY)),
      Some(Ok(Err(e))) if temporary(&e) => Err(anyhow!(TEMPORARY)),
      Some(Ok(Err(_))) => Ok(None),
      Some(Ok(Ok(raw))) => Ok(soundcloud::artist_from_json(&raw).and_then(|a| usable_header(a, reference))),
    }
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::json;

  #[test]
  fn rejects_other_objects_malformed_ids_and_unsupported_services() {
    for invalid in ["sc:42", "sca:0", "sca:042", "sca: 42", "sca:42/3", "sca:42?x=3", "sca:42:8", "vka:42",
                    "spa:short", "yta:UC/12"] {
      assert!(canonical_artist_ref(invalid).is_none(), "{invalid}");
    }
    assert_eq!(canonical_artist_ref("sca:42"), Some((ServiceId::Sc, "42")));
    assert_eq!(canonical_artist_ref("yma:42"), Some((ServiceId::Ym, "42")));
    assert_eq!(canonical_artist_ref("spa:7dGJo4pcD2V6oG8kP0tJRR"), Some((ServiceId::Sp, "7dGJo4pcD2V6oG8kP0tJRR")));
    assert_eq!(canonical_artist_ref("yta:UC_Name-1"), Some((ServiceId::Yt, "UC_Name-1")));
  }

  #[test]
  fn response_must_match_exact_id_and_have_https_photo() {
    let raw = |id, url| json!({"id": id, "username": "Synthetic", "avatar_url": url});
    let good = soundcloud::artist_from_json(&raw(42, "https://fixture.invalid/photo")).unwrap();
    assert!(usable_header(good.clone(), "sca:42").is_some());
    assert!(usable_header(good, "sca:43").is_none());
    let unsafe_url = soundcloud::artist_from_json(&raw(42, "https://name:secret@fixture.invalid/photo")).unwrap();
    assert!(usable_header(unsafe_url, "sca:42").is_none());
    let http = soundcloud::artist_from_json(&raw(42, "http://fixture.invalid/photo")).unwrap();
    assert!(usable_header(http, "sca:42").is_none());
  }

  #[test]
  fn only_temporary_http_status_is_retryable() {
    let status = |code| crate::providers::http_error("SoundCloud", reqwest::StatusCode::from_u16(code).unwrap());
    assert!(temporary(&status(503)));
    for code in [401, 403, 404, 429, 451] { assert!(!temporary(&status(code))); }
  }
}
