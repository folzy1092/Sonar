//! Системные вызовы macOS. Внешние адреса уже проверены вызывающей стороной.
use std::ffi::{CStr, CString, OsStr, c_char, c_void};
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use anyhow::{Context, Result, ensure};

unsafe extern "C" {
  fn sonar_os_major() -> u32;
  fn sonar_login_state() -> i32;
  fn sonar_set_login(on: bool) -> bool;
  fn sonar_login_launch() -> bool;
  fn sonar_free_bytes(path: *const c_char, bytes: *mut u64) -> bool;
  fn sonar_screens() -> *mut c_char;
  fn sonar_setup_window(window: *mut c_void);
  fn sonar_set_icon(png: *const u8, size: usize);
  fn free(ptr: *mut c_void);
}

pub fn os_major() -> u32 { unsafe { sonar_os_major() } }

pub fn login_state() -> Result<crate::autostart::Registry> {
  use crate::autostart::Registry;
  match unsafe { sonar_login_state() } {
    0 => Ok(Registry::Missing),
    state @ (1 | 2) => Ok(Registry::Registered { command: String::new(), approved: state == 1 }),
    _ => anyhow::bail!("SMAppService"),
  }
}

pub fn set_login(on: bool) -> Result<()> {
  ensure!(unsafe { sonar_set_login(on) }, "SMAppService");
  Ok(())
}

pub fn login_launch() -> bool { unsafe { sonar_login_launch() } }

pub fn setup_window(window: &tauri::WebviewWindow) {
  // Вызывается прямо в setup, на основном потоке. Указатель за пределы вызова не передаётся.
  if let Ok(ptr) = window.ns_window() { unsafe { sonar_setup_window(ptr) } }
}

pub fn screens() -> Option<Vec<crate::monitors::MonitorInfo>> {
  // Снимок обновляется на основном потоке AppKit. Чтение не требует ожидания UI.
  unsafe {
    let ptr = sonar_screens();
    if ptr.is_null() { return None; }
    let result = serde_json::from_slice::<Vec<crate::monitors::MonitorInfo>>(CStr::from_ptr(ptr).to_bytes());
    free(ptr.cast());
    result.ok().filter(|list| !list.is_empty())
  }
}

pub fn icon(png: &[u8]) {
  // AppKit получает собственную копию до возврата из функции.
  unsafe { sonar_set_icon(png.as_ptr(), png.len()) }
}

pub fn free_bytes(dir: &Path) -> Option<u64> {
  // После чистой установки каталог со скачанным ещё не создан. Используем его том.
  let parent = dir.ancestors().find(|p| p.is_dir())?;
  let path = CString::new(parent.as_os_str().as_bytes()).ok()?;
  let mut value = 0;
  unsafe { sonar_free_bytes(path.as_ptr(), &mut value) }.then_some(value)
}

pub fn open(target: &OsStr, select: bool) -> Result<()> {
  let mut command = std::process::Command::new("/usr/bin/open");
  if select { command.arg("-R"); }
  let status = command.arg("--").arg(target).status()?;
  ensure!(status.success(), "Finder ({status})");
  Ok(())
}

fn bundle(executable: &Path) -> Option<&Path> {
  let bin = executable.parent()?;
  let contents = bin.parent()?;
  let app = contents.parent()?;
  (bin.file_name()? == "MacOS" && contents.file_name()? == "Contents" && app.extension()? == "app").then_some(app)
}

pub fn app_bundle() -> Result<PathBuf> {
  Ok(bundle(&std::env::current_exe()?).context("Sonar.app")?.to_owned())
}

fn shortcut(app: &Path, apps: &Path) -> Result<bool> {
  if app.parent() == Some(apps) || app.parent() == Some(Path::new("/Applications")) { return Ok(false); }
  std::fs::create_dir_all(apps)?;
  let link = apps.join("Sonar.app");
  if let Ok(existing) = std::fs::canonicalize(&link) {
    ensure!(existing == std::fs::canonicalize(app)?, "Sonar.app");
    return Ok(false);
  }
  // Не заменять вручную установленное приложение, чужой ярлык или битую ссылку.
  std::os::unix::fs::symlink(app, link)?;
  Ok(true)
}

pub fn add_shortcut() -> Result<bool> {
  let home = std::env::var_os("HOME").context("HOME")?;
  shortcut(&app_bundle()?, &PathBuf::from(home).join("Applications"))
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn application_link_is_idempotent_and_does_not_replace_an_existing_installation() {
    let dir = crate::local::fixtures::temp_dir("mac-link");
    let app = dir.join("Sonar test.app");
    let apps = dir.join("Applications");
    std::fs::create_dir_all(&app).unwrap();
    assert_eq!(bundle(&app.join("Contents/MacOS/sonar")), Some(app.as_path()));
    assert!(bundle(&dir.join("target-check/debug/sonar")).is_none());
    assert!(shortcut(&app, &apps).unwrap());
    assert!(!shortcut(&app, &apps).unwrap());
    assert!(shortcut(&dir, &apps).is_err());
    assert_eq!(std::fs::read_link(apps.join("Sonar.app")).unwrap(), app);
    assert!(free_bytes(&dir.join("not-yet-created")).unwrap() > 0);
    std::fs::remove_dir_all(dir).unwrap();
  }
}
