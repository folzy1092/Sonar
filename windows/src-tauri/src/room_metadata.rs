//! Public guest catalog metadata for room presentation only. This command never
//! writes the playback cache, reads provider credentials or resolves a stream.
use crate::{
  providers::{Track, youtube::YouTube},
  services::Core,
};
use futures_util::{StreamExt, stream};
use serde::Serialize;
use std::{collections::HashSet, sync::Arc, time::Duration};
use tauri::State;

const MAX_REFS: usize = 12;
const PARALLEL: usize = 4;
const MAX_DURATION_MS: u64 = 24 * 60 * 60 * 1000;
static LOOKUPS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);

#[derive(Debug, Serialize)]
pub struct RoomTrackDisplay {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub title: String,
  pub artist: String,
  pub duration_ms: u64,
  pub cover_url: Option<String>,
}

fn yt_id(ref_: &str) -> Option<&str> {
  let id = ref_.strip_prefix("yt:")?;
  (id.len() == 11
    && id
      .bytes()
      .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_')))
  .then_some(id)
}

fn refs(values: Vec<String>) -> Result<Vec<String>, String> {
  if values.len() > MAX_REFS || values.iter().any(|r| yt_id(r).is_none()) {
    return Err("Некорректный список треков комнаты".into());
  }
  let mut seen = HashSet::new();
  Ok(
    values
      .into_iter()
      .filter(|r| seen.insert(r.clone()))
      .collect(),
  )
}

fn display_text(s: &str) -> Option<String> {
  if s.len() > 4096
    || s.chars().any(|c| {
      (c.is_control() && !c.is_whitespace())
        || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
    })
  {
    return None;
  }
  let text: String = s
    .split_whitespace()
    .collect::<Vec<_>>()
    .join(" ")
    .chars()
    .take(160)
    .collect();
  (!text.is_empty()).then_some(text)
}

fn public_cover(raw: &str) -> bool {
  if raw.len() > 400 {
    return false;
  }
  let Ok(url) = url::Url::parse(raw) else {
    return false;
  };
  if url.scheme() != "https"
    || !url.username().is_empty()
    || url.password().is_some()
    || url.port().is_some()
  {
    return false;
  }
  let Some(host) = url.host_str() else {
    return false;
  };
  matches!(
    host,
    "lh3.googleusercontent.com"
      | "lh4.googleusercontent.com"
      | "lh5.googleusercontent.com"
      | "lh6.googleusercontent.com"
      | "yt3.googleusercontent.com"
      | "yt3.ggpht.com"
      | "i.ytimg.com"
  ) || host
    .strip_prefix('i')
    .and_then(|h| h.strip_suffix(".ytimg.com"))
    .is_some_and(|n| n.len() == 1 && n.bytes().all(|b| b.is_ascii_digit()))
}

fn project(ref_: &str, track: Track) -> Option<RoomTrackDisplay> {
  let id = yt_id(ref_)?;
  if track.ref_ != ref_ {
    return None;
  }
  let title = display_text(&track.title)?;
  if title == ref_ || title == id {
    return None;
  }
  Some(RoomTrackDisplay {
    ref_: ref_.to_owned(),
    title,
    artist: display_text(&track.artist).unwrap_or_default(),
    duration_ms: if track.duration_ms <= MAX_DURATION_MS {
      track.duration_ms
    } else {
      0
    },
    cover_url: track.cover_url.filter(|raw| public_cover(raw)),
  })
}

#[tauri::command]
pub async fn room_track_display(
  core: State<'_, Arc<Core>>,
  track_refs: Vec<String>,
) -> Result<Vec<RoomTrackDisplay>, String> {
  crate::offline::guard()?;
  let refs = refs(track_refs)?;
  if refs.is_empty() {
    return Ok(vec![]);
  }
  let _permit = LOOKUPS
    .try_acquire()
    .map_err(|_| "Каталог комнаты занят".to_owned())?;
  let core = core.inner().as_ref();
  // The same guest catalog "next" path as public links (not the provider player endpoint).
  // Bound both the request count and the number of simultaneous lookups.
  let found: Vec<_> = stream::iter(refs)
    .map(|ref_| async move {
      let id = yt_id(&ref_)?;
      if crate::offline::is_on() {
        return None;
      }
      let yt = YouTube {
        http: core.http(),
        creds: None,
      };
      let track = tokio::time::timeout(Duration::from_secs(8), yt.shared_track(id))
        .await
        .ok()?
        .ok()?;
      project(&ref_, track)
    })
    .buffer_unordered(PARALLEL)
    .filter_map(|row| async move { row })
    .collect()
    .await;
  crate::offline::guard()?;
  Ok(found)
}

#[cfg(test)]
mod tests {
  use super::*;

  fn track() -> Track {
    serde_json::from_value(serde_json::json!({
      "ref":"yt:fixture_001","title":"Synthetic title","artist":"Synthetic artist",
      "artists":[],"album":null,"duration_ms":123000,"cover_url":"https://i.ytimg.com/vi/fixture/x.jpg",
      "url":"https://example.invalid/never-return","explicit":false,"available":false
    })).unwrap()
  }

  #[test]
  fn exact_yt_refs_only_and_bounded() {
    let good = "yt:fixture_001".to_owned();
    assert_eq!(
      refs(vec![good.clone(), good.clone()]).unwrap(),
      vec![good.clone()]
    );
    for bad in [
      "yt:short",
      "yt:fixture_001?x",
      "yt:fixture_001:extra",
      "ym:fixture_001",
      "https://example.invalid",
    ] {
      assert!(refs(vec![good.clone(), bad.into()]).is_err());
    }
    assert!(refs(vec![good; MAX_REFS + 1]).is_err());
  }

  #[test]
  fn metadata_is_independent_of_playback_and_does_not_export_stream_fields() {
    let projected = project("yt:fixture_001", track()).unwrap();
    let value = serde_json::to_value(projected).unwrap();
    assert_eq!(value["title"], "Synthetic title");
    assert_eq!(value["duration_ms"], 123000);
    assert_eq!(value.as_object().unwrap().len(), 5);
    assert!(value.get("available").is_none() && value.get("url").is_none());
    assert!(project("yt:fixture_002", track()).is_none());
    let mut t = track();
    t.title = t.ref_.clone();
    assert!(project("yt:fixture_001", t).is_none());
    let mut t = track();
    t.duration_ms = u64::MAX;
    t.cover_url = Some("https://i.ytimg.com.evil.invalid/a".into());
    let row = project("yt:fixture_001", t).unwrap();
    assert_eq!(row.duration_ms, 0);
    assert!(row.cover_url.is_none());
  }

  #[test]
  fn images_only_from_known_public_cdn_hosts() {
    for good in [
      "https://lh3.googleusercontent.com/a",
      "https://i9.ytimg.com/a",
      "https://yt3.ggpht.com/a",
    ] {
      assert!(public_cover(good));
    }
    for bad in [
      "http://i.ytimg.com/a",
      "https://user@i.ytimg.com/a",
      "https://i.ytimg.com:8080/a",
      "https://i.ytimg.com.evil.invalid/a",
      "https://storage.googleapis.com/a",
      "file:///tmp/x",
    ] {
      assert!(!public_cover(bad));
    }
    assert!(!public_cover(&format!(
      "https://i.ytimg.com/{}",
      "x".repeat(401)
    )));
  }
}
