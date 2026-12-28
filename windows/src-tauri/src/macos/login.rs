//! У WKWebView data_directory не выбирает хранилище. Для новых установок каждому
//! сервису даём собственный постоянный WKWebsiteDataStore. При обновлении на месте
//! продолжаем использовать прежнее хранилище, не копируя данные входа.
use anyhow::{Context, Result};
use std::path::Path;
use tauri::{AppHandle, Manager, Url, WebviewWindow, WebviewWindowBuilder, Wry, webview::Cookie};

mod popups;
pub use popups::SoundCloudPopups;

#[derive(Default)]
pub struct Profiles(Option<[u8; 16]>);

impl Profiles {
  pub fn open(dir: &Path) -> Result<Self> {
    let path = dir.join("login-webview.id");
    if path.try_exists()? {
      let bytes: [u8; 16] = std::fs::read(path)?.try_into().ok().context("WKWebsiteDataStore")?;
      return Ok(Self(Some(bytes)));
    }
    if dir.join("sonar.db").try_exists()? { return Ok(Self(None)); }
    let mut bytes = [0; 16];
    getrandom::fill(&mut bytes).map_err(|_| anyhow::anyhow!("WKWebsiteDataStore"))?;
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let tmp = path.with_extension("id.tmp");
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(tmp, path)?;
    Ok(Self(Some(bytes)))
  }

  fn id(&self, key: &str) -> Option<[u8; 16]> {
    let mut id = self.0?;
    id[15] ^= match key {
      "soundcloud" | "soundcloud-silent" => 1,
      "yandex" => 2,
      "spotify" => 3,
      "youtube" => 4,
      _ => return None,
    };
    Some(id)
  }
}

pub fn profile<'a>(app: &AppHandle, builder: WebviewWindowBuilder<'a, Wry, AppHandle>, service: &str)
  -> WebviewWindowBuilder<'a, Wry, AppHandle> {
  match app.state::<Profiles>().id(service) {
    Some(id) => builder.data_store_identifier(id),
    None => builder,
  }
}

// Wry 0.57 на Mac сравнивает cookie.domain() == url.domain() и теряет cookie
// родительского домена на music.youtube.com и open.spotify.com. Допускаем только
// известный домен сайта или его явно выбранный родитель, без произвольных суффиксов.
fn site_match(url: &Url, domain: Option<&str>) -> bool {
  let (Some(host), Some(domain)) = (url.domain(), domain) else { return false };
  if url.scheme() != "https" { return false; }
  let parent = match host {
    "music.youtube.com" | "www.youtube.com" => "youtube.com",
    "accounts.google.com" | "www.google.com" => "google.com",
    "accounts.spotify.com" | "open.spotify.com" | "www.spotify.com" => "spotify.com",
    "passport.yandex.ru" | "oauth.yandex.ru" | "yandex.ru" => "yandex.ru",
    "ya.ru" => "ya.ru",
    "soundcloud.com" | "api-auth.soundcloud.com" => "soundcloud.com",
    _ => return false,
  };
  let domain = domain.strip_prefix('.').unwrap_or(domain);
  domain.eq_ignore_ascii_case(host) || domain.eq_ignore_ascii_case(parent)
}

pub fn cookies(window: &WebviewWindow, url: &Url) -> tauri::Result<Vec<Cookie<'static>>> {
  Ok(window.cookies()?.into_iter().filter(|c| {
    site_match(url, c.domain()) && c.path().is_none_or(|p| p.is_empty() || p == "/")
  }).collect())
}

pub fn cookies_to_remove(window: &WebviewWindow, urls: &[Url]) -> tauri::Result<Vec<Cookie<'static>>> {
  Ok(window.cookies()?.into_iter().filter(|c| urls.iter().any(|u| site_match(u, c.domain()))).collect())
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn legacy_profiles_keep_the_default_store_and_new_profiles_survive_a_restart() {
    let dir = crate::local::fixtures::temp_dir("profiles");
    std::fs::write(dir.join("sonar.db"), []).unwrap();
    assert_eq!(Profiles::open(&dir).unwrap().id("soundcloud"), None);
    assert!(!dir.join("login-webview.id").exists());
    let new = dir.join("new");
    std::fs::create_dir(&new).unwrap();
    let profiles = Profiles::open(&new).unwrap();
    std::fs::write(new.join("sonar.db"), []).unwrap();
    let reopened = Profiles::open(&new).unwrap();
    let mut ids = std::collections::HashSet::new();
    for key in ["soundcloud", "spotify", "youtube", "yandex"] {
      let id = profiles.id(key).unwrap();
      assert_eq!(Some(id), reopened.id(key));
      assert!(ids.insert(id));
    }
    assert_eq!(profiles.id("soundcloud"), reopened.id("soundcloud-silent"));
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn only_site_and_its_own_parent_are_eligible() {
    for (host, parent) in [("soundcloud.com", "soundcloud.com"), ("music.youtube.com", "youtube.com"),
        ("open.spotify.com", "spotify.com"), ("passport.yandex.ru", "yandex.ru")] {
      let url = Url::parse(&format!("https://{host}/")).unwrap();
      for yes in [host, parent, &format!(".{parent}")] { assert!(site_match(&url, Some(yes)), "{host} {yes}"); }
      for no in [".com", "ru", "", "google.com", &format!("x{parent}"), &format!("x.{parent}"), &format!("{host}.test")] {
        assert!(!site_match(&url, Some(no)), "{host} {no}");
      }
    }
    assert!(!site_match(&Url::parse("http://music.youtube.com/").unwrap(), Some("youtube.com")));
  }
}
