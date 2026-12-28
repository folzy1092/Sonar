//! Медиа-клавиши и системная плашка Windows (SMTC) через `souvlaki`.
//! WebView2 свои медиа-клавиши не ловит (флаги в tauri.conf.json) — их ведёт Rust:
//! нажатие → событие `media-control` в интерфейс; интерфейс → `media_update` с названием и статусом.

use serde::Deserialize;
#[cfg(target_os = "macos")]
pub use crate::macos::media::{Attached, attach, update};
#[cfg(not(target_os = "macos"))]
use souvlaki::{MediaControlEvent, MediaControls, MediaPlayback, MediaPosition, PlatformConfig};
#[cfg(any(not(target_os = "macos"), test))]
use souvlaki::MediaMetadata;
use std::sync::Mutex;
#[cfg(any(not(target_os = "macos"), test))]
use std::time::Duration;
#[cfg(not(target_os = "macos"))]
use tauri::{AppHandle, Emitter, WebviewWindow};

pub struct Media(pub Mutex<Option<Attached>>);

#[cfg(not(target_os = "macos"))]
pub struct Attached {
  controls: MediaControls,
  #[cfg(windows)]
  display: Option<windows::Media::SystemMediaTransportControlsDisplayUpdater>,
}

#[cfg(windows)]
fn window_display(hwnd: *mut std::ffi::c_void) -> windows::core::Result<windows::Media::SystemMediaTransportControlsDisplayUpdater> {
  use windows::Media::SystemMediaTransportControls;
  use windows::Win32::{Foundation::HWND, System::WinRT::ISystemMediaTransportControlsInterop};
  let interop = windows::core::factory::<SystemMediaTransportControls, ISystemMediaTransportControlsInterop>()?;
  // То же окно и тот же системный плеер, к которому подключён souvlaki.
  let controls: SystemMediaTransportControls = unsafe { interop.GetForWindow(HWND(hwnd)) }?;
  controls.DisplayUpdater()
}

#[cfg(not(target_os = "macos"))]
impl Attached {
  fn clear_card(&self) {
    #[cfg(windows)]
    if let Some(display) = &self.display {
      // Для отсутствующей обложки souvlaki пропускает SetThumbnail и оставляет
      // старую. Следующий вызов set_metadata опубликует уже очищенную карточку.
      let _ = display.ClearAll();
      let _ = display.SetType(windows::Media::MediaPlaybackType::Music);
    }
  }
}

// SMTC-объекты Windows «agile» — ими можно пользоваться из любого потока.
#[cfg(not(target_os = "macos"))]
unsafe impl Send for Media {}
#[cfg(not(target_os = "macos"))]
unsafe impl Sync for Media {}

#[cfg(not(target_os = "macos"))]
pub fn attach(app: &AppHandle, window: &WebviewWindow) -> Option<Attached> {
  // окно нужно только SMTC Windows; на других системах (тесты в Linux) — без него
  #[cfg(windows)]
  let hwnd = Some(window.hwnd().ok()?.0 as *mut _);
  #[cfg(not(windows))]
  let hwnd = {
    let _ = window;
    None
  };
  let config = PlatformConfig { display_name: "Sonar", dbus_name: "sonar", hwnd };
  let mut controls = MediaControls::new(config).ok()?;
  let app = app.clone();
  controls
    .attach(move |e| {
      let payload = match e {
        MediaControlEvent::Play => "play".to_owned(),
        MediaControlEvent::Pause => "pause".to_owned(),
        MediaControlEvent::Toggle => "toggle".to_owned(),
        MediaControlEvent::Next => "next".to_owned(),
        MediaControlEvent::Previous => "previous".to_owned(),
        MediaControlEvent::Stop => "stop".to_owned(),
        MediaControlEvent::SetPosition(MediaPosition(d)) => format!("seek:{}", d.as_millis()),
        _ => return,
      };
      let _ = app.emit("media-control", payload);
    })
    .ok()?;
  Some(Attached {
    controls,
    #[cfg(windows)]
    display: hwnd.and_then(|h| window_display(h).ok()),
  })
}

#[derive(Deserialize, Clone, Debug)]
pub struct MediaInfo {
  pub title: Option<String>,
  pub artist: Option<String>,
  pub album: Option<String>,
  pub cover_url: Option<String>,
  pub duration_ms: Option<u64>,
  pub playing: bool,
  pub position_ms: Option<u64>,
  /// false — ничего не играет (плашка скрывается).
  pub active: bool,
  /// ref трека (`sc:…` / `ym:…`) — для кнопки «Слушать в Sonar» в Discord.
  #[serde(default)]
  pub track_ref: Option<String>,
  /// Фото главного артиста — мини-значок в углу обложки в Discord.
  #[serde(default)]
  pub artist_avatar: Option<String>,
  /// Скорость воспроизведения (Slowed / Sped up): плашка OBS досчитывает позицию с ней. Нет — 1.
  #[serde(default = "one")]
  pub rate: f64,
}

fn one() -> f64 {
  1.0
}

/// Обложка для SMTC: система не откроет адрес `sonarcover` из WebView — локальному файлу отдаём
/// путь к обложке в кэше (`file://…`, souvlaki читает его с диска); нет файла — без обложки.
#[cfg(any(not(target_os = "macos"), test))]
fn smtc_cover(url: &str, cover_dir: Option<&std::path::Path>) -> Option<String> {
  let Some(name) = crate::local::cover_name_from_url(url) else { return Some(url.to_owned()) };
  let path = cover_dir?.join(name);
  path.is_file().then(|| format!("file://{}", path.display()))
}

#[cfg(any(not(target_os = "macos"), test))]
fn card<'a>(info: &'a MediaInfo, cover: Option<&'a str>) -> MediaMetadata<'a> {
  let text = |value: Option<&'a str>| Some(if info.active { value.unwrap_or_default() } else { "" });
  MediaMetadata {
    title: text(info.title.as_deref()),
    artist: text(info.artist.as_deref()),
    album: text(info.album.as_deref()),
    cover_url: if info.active { cover } else { None },
    duration: if info.active { info.duration_ms.map(Duration::from_millis) } else { None },
  }
}

#[cfg(not(target_os = "macos"))]
pub fn update(media: &Media, info: &MediaInfo) {
  let mut guard = media.0.lock().unwrap();
  let Some(c) = guard.as_mut() else { return };
  if !info.active {
    c.clear_card();
    let _ = c.controls.set_metadata(card(info, None));
    let _ = c.controls.set_playback(MediaPlayback::Stopped);
    return;
  }
  let cover = info.cover_url.as_deref().and_then(|u| smtc_cover(u, crate::stream::cover_dir().map(|d| d.as_path())));
  if cover.is_none() { c.clear_card(); }
  if c.controls.set_metadata(card(info, cover.as_deref())).is_err() && cover.is_some() {
    // Файл мог исчезнуть между проверкой и чтением Windows.
    c.clear_card();
    let _ = c.controls.set_metadata(card(info, None));
  }
  let progress = info.position_ms.map(|p| MediaPosition(Duration::from_millis(p)));
  let _ = c.controls.set_playback(if info.playing { MediaPlayback::Playing { progress } } else { MediaPlayback::Paused { progress } });
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn room_exit_replaces_missing_album_and_owner_change_clears_the_entire_card() {
    let mut info: MediaInfo = serde_json::from_value(serde_json::json!({
      "active":true,"playing":false,"title":"A","artist":"B","duration_ms":125_000
    })).unwrap();
    let personal = card(&info, None);
    assert_eq!((personal.title, personal.artist, personal.album, personal.cover_url), (Some("A"), Some("B"), Some(""), None));
    info.active = false;
    let clear = card(&info, Some("old"));
    assert_eq!((clear.title, clear.artist, clear.album, clear.cover_url, clear.duration), (Some(""), Some(""), Some(""), None, None));
  }

  #[test]
  fn local_cover_goes_to_smtc_as_file_path() {
    let dir = crate::local::fixtures::temp_dir("smtc-cover");
    let name = format!("local-{}.png", "a".repeat(40));
    let url = crate::local::cover_url(&name);
    // обложки нет на диске — без обложки, а не битый адрес
    assert_eq!(smtc_cover(&url, Some(&dir)), None);
    std::fs::write(dir.join(&name), crate::local::fixtures::PNG).unwrap();
    assert_eq!(smtc_cover(&url, Some(&dir)), Some(format!("file://{}", dir.join(&name).display())));
    assert_eq!(smtc_cover(&url, None), None);
    // обложки сервисов — как были
    let web = "https://i1.sndcdn.com/artworks-1-t500x500.jpg";
    assert_eq!(smtc_cover(web, Some(&dir)).as_deref(), Some(web));
    let _ = std::fs::remove_dir_all(dir);
  }
}
