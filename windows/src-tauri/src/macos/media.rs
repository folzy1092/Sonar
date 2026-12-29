//! Медиаклавиши и Пункт управления через публичные команды MediaPlayer.
use crate::{local, media::{Media, MediaInfo}, offline, services::Core, stream, track_cache};
use std::{future::Future, path::PathBuf, sync::{Arc, OnceLock}, time::Duration};
use tauri::{AppHandle, Emitter, Manager, WebviewWindow, async_runtime::{self, JoinHandle}};

unsafe extern "C" {
  fn sonar_media_attach(callback: extern "C" fn(i32, u64));
  fn sonar_media_update(data: *const u8, len: usize, generation: u64);
  fn sonar_media_artwork(data: *const u8, len: usize, generation: u64);
}

static APP: OnceLock<AppHandle> = OnceLock::new();

#[derive(Default)]
pub struct Attached {
  art: Option<String>,
  generation: u64,
  loading: Option<JoinHandle<()>>,
}

fn action(id: i32, ms: u64) -> Option<String> {
  match id {
    0..=5 => Some(["toggle", "play", "pause", "previous", "next", "stop"][id as usize].into()),
    6 => Some(format!("seek:{ms}")),
    _ => None,
  }
}

pub fn attach(app: &AppHandle, _: &WebviewWindow) -> Option<Attached> {
  extern "C" fn receive(id: i32, ms: u64) {
    if let (Some(app), Some(value)) = (APP.get(), action(id, ms)) {
      let _ = app.emit_to("main", "media-control", value);
    }
  }
  if APP.set(app.clone()).is_ok() { unsafe { sonar_media_attach(receive) } }
  Some(Attached::default())
}

fn metadata(info: &MediaInfo) -> serde_json::Value {
  let duration = info.duration_ms.unwrap_or_default();
  let position = info.position_ms.unwrap_or_default();
  serde_json::json!({
    "title": info.title.as_deref().unwrap_or_default(),
    "artist": info.artist.as_deref().unwrap_or_default(),
    "album": info.album.as_deref().unwrap_or_default(),
    "active": info.active, "playing": info.active && info.playing,
    "duration": duration as f64 / 1000.,
    "position": (if duration > 0 { position.min(duration) } else { position }) as f64 / 1000.,
    "rate": if info.rate.is_finite() && info.rate > 0. { info.rate } else { 1. }
  })
}

const MAX_IMAGE: usize = 8 * 1024 * 1024;

async fn read_cached_art(dirs: &[PathBuf], file: &str) -> Option<Vec<u8>> {
  for dir in dirs {
    let path = dir.join(file);
    if tokio::fs::metadata(&path).await.is_ok_and(|m| m.len() <= MAX_IMAGE as u64) {
      if let Ok(bytes) = tokio::fs::read(path).await { return Some(bytes); }
    }
  }
  None
}

async fn cached_art(dirs: &[PathBuf], file: &str, retry: impl Future<Output = bool>) -> Option<Vec<u8>> {
  let first = read_cached_art(dirs, file).await;
  if first.is_some() || !retry.await { return first; }
  read_cached_art(dirs, file).await
}

async fn read_art(url: &str) -> Option<Vec<u8>> {
  let source = local::cover_name_from_url(url);
  if source.is_none() && !stream::cover_host_allowed(url) { return None; }
  let file = source.map(str::to_owned).unwrap_or_else(|| stream::cover_key(url));
  let dirs: Vec<_> = [stream::cover_dir().cloned(), track_cache::pinned_covers_dir()].into_iter().flatten().collect();
  // Готовая обложка нужна сразу. Только при промахе даём окну 180 мс заполнить кэш
  // перед собственным сетевым запросом; локальные файлы и офлайн не ждут сеть.
  if let Some(bytes) = cached_art(&dirs, &file, async {
    if source.is_some() || offline::is_on() { return false; }
    tokio::time::sleep(Duration::from_millis(180)).await;
    true
  }).await { return Some(bytes); }
  if source.is_some() || offline::is_on() { return None; }
  let core = APP.get()?.try_state::<Arc<Core>>()?;
  let mut res = core.http().get(url).timeout(Duration::from_secs(6))
    .header("User-Agent", crate::providers::UA).send().await.ok()?;
  if !res.status().is_success() || res.content_length().is_some_and(|n| n > MAX_IMAGE as u64) { return None; }
  let mut bytes = Vec::new();
  while let Some(chunk) = res.chunk().await.ok()? {
    if offline::is_on() || bytes.len() + chunk.len() > MAX_IMAGE { return None; }
    bytes.extend_from_slice(&chunk);
  }
  Some(bytes)
}

pub fn update(media: &Media, info: &MediaInfo) {
  if let Some(window) = APP.get().and_then(|app| app.get_webview_window("main")) {
    crate::background::playback(&window, info.active && info.playing);
  }
  let mut lock = media.0.lock().unwrap();
  let Some(state) = lock.as_mut() else { return };
  let art = info.cover_url.as_ref().filter(|_| info.active);
  let changed = state.art.as_ref() != art;
  if changed {
    if let Some(job) = state.loading.take() { job.abort(); }
    state.art = art.cloned();
    state.generation = state.generation.wrapping_add(1);
  }
  let generation = state.generation;
  if let Ok(json) = serde_json::to_vec(&metadata(info)) {
    unsafe { sonar_media_update(json.as_ptr(), json.len(), generation) }
  }
  if let Some(url) = art.filter(|_| changed).cloned() {
    state.loading = Some(async_runtime::spawn(async move {
      let Some(image) = read_art(&url).await else { return };
      let _ = async_runtime::spawn_blocking(move || {
        unsafe { sonar_media_artwork(image.as_ptr(), image.len(), generation) }
      }).await;
    }));
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn control_center_uses_seconds_and_keeps_current_rate_on_pause() {
    let mut info: MediaInfo = serde_json::from_value(serde_json::json!({
      "active":true,"playing":false,"rate":1.25,"duration_ms":125000,"position_ms":3240
    })).unwrap();
    let card = metadata(&info);
    assert_eq!(card["rate"], 1.25);
    assert_eq!(card["position"], 3.24);
    assert_eq!(card["duration"], 125.);
    assert_eq!(card["album"], "");
    info.active = false;
    info.playing = true;
    info.rate = f64::NAN;
    assert_eq!(metadata(&info)["playing"], false);
    assert_eq!(metadata(&info)["rate"], 1.);
    assert_eq!(action(6, 3240).as_deref(), Some("seek:3240"));
    assert_eq!(action(3, 0).as_deref(), Some("previous"));
    assert!(action(7, 0).is_none());
  }

  #[tokio::test]
  async fn warm_artwork_does_not_wait_and_cold_artwork_checks_cache_again() {
    let dir = crate::local::fixtures::temp_dir("mac-art-cache");
    let dirs = [dir.clone()];
    std::fs::write(dir.join("cached"), b"warm").unwrap();
    let warm = cached_art(&dirs, "cached", async { panic!("a cache hit must not wait") }).await;
    assert_eq!(warm.as_deref(), Some(&b"warm"[..]));
    let cold = cached_art(&dirs, "new", async {
      std::fs::write(dir.join("new"), b"ready").unwrap();
      true
    }).await;
    assert_eq!(cold.as_deref(), Some(&b"ready"[..]));
    assert!(cached_art(&dirs, "missing", async { false }).await.is_none());
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[tokio::test]
  async fn artwork_never_accepts_arbitrary_files_or_unknown_servers() {
    for invalid in ["file:///tmp/cover.png", "https://example.org/cover.jpg", "sonarcover://localhost/../x"] {
      assert!(read_art(invalid).await.is_none());
    }
  }
}
