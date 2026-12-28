//! Платформа работающего приложения. Оформление окна на неё не влияет.
pub const PLATFORM: &str = if cfg!(target_os = "macos") { "macos" } else { "windows" };
