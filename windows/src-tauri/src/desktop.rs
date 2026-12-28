//! Платформа запущенного приложения. Оформление окна на неё не влияет.
//! Для двух архитектур Mac используется один universal-пакет Tauri.
#[derive(Clone, Copy)]
pub struct Desktop {
  pub platform: &'static str,
  pub tag: &'static str,
  pub package: &'static str,
  pub target: &'static str,
}

pub const WINDOWS: Desktop = Desktop {
  platform: "windows",
  tag: "windows-v",
  package: "Sonar-setup.exe",
  target: "windows-x86_64",
};
pub const MACOS: Desktop = Desktop {
  platform: "macos",
  tag: "macos-v",
  package: "Sonar.app.tar.gz",
  target: if cfg!(target_arch = "aarch64") { "darwin-aarch64" } else { "darwin-x86_64" },
};
pub const CURRENT: Desktop = if cfg!(target_os = "macos") { MACOS } else { WINDOWS };
pub const PLATFORM: &str = CURRENT.platform;
