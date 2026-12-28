//! Горячие клавиши по всей системе (Приложение → Клавиши, решение владельца 2026-11-17).
//! Работают, даже когда Sonar свёрнут или спрятан в трей. Сочетания приходят из интерфейса
//! (`hotkeys.map` в настройках, вид `Ctrl+Alt+Space` — коды клавиш как у `KeyboardEvent.code`); какие
//! из них ставить, решает интерфейс по области `hotkeys.scope` («Везде» или «Поверх окон», пока
//! открыто мини-окно). Действия «только внутри окна» (поиск, текст, очередь, настройки) сюда не приходят.
//! «Показать / скрыть окно» делает сам Rust, остальное — событие `hotkey` в интерфейс
//! (плеер слушает его так же, как медиа-клавиши).

use std::collections::HashMap;
use std::sync::Mutex;
use tauri::plugin::TauriPlugin;
use tauri::{AppHandle, Emitter, Manager, Runtime};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut, ShortcutState};

/// У каждого окна свой WebView2, в том числе у созданных после старта мини-плеера и входа.
/// Отключаем команды браузера (Ctrl+J, печать, перезагрузка), оставляя клавиши странице и редакторам.
pub fn browser_keys<R: Runtime>() -> TauriPlugin<R> {
  tauri::plugin::Builder::new("sonar-browser-keys")
    .on_webview_ready(|_view: tauri::Webview<R>| {
      #[cfg(windows)]
      {
        use webview2_com::Microsoft::Web::WebView2::Win32::ICoreWebView2Settings3;
        use windows::core::Interface;

        if let Err(e) = _view.with_webview(|webview| unsafe {
          let result = webview.controller().CoreWebView2()
            .and_then(|core| core.Settings())
            .and_then(|settings| settings.cast::<ICoreWebView2Settings3>())
            .and_then(|settings| settings.SetAreBrowserAcceleratorKeysEnabled(false));
          if let Err(e) = result {
            log::warn!("Не удалось отключить сочетания клавиш WebView2: {e}");
          }
        }) {
          log::warn!("Нет доступа к настройкам WebView2: {e}");
        }
      }
    })
    .build()
}

/// Действия, которые можно повесить на клавиши.
/// Тот же порядок, что `HOTKEY_ACTIONS` в `src/lib/hotkeys-core.ts` без `local` (сверяет тест vitest).
pub const ACTIONS: &[&str] = &[
  "toggle",
  "next",
  "prev",
  "seek_back",
  "seek_fwd",
  "volume_up",
  "volume_down",
  "mute",
  "shuffle",
  "repeat",
  "like",
  "wave",
  "overlay",
  "mini",
  "window",
];

/// Зарегистрированные сейчас: id сочетания → действие.
static BOUND: Mutex<Vec<(u32, String)>> = Mutex::new(Vec::new());

pub fn plugin<R: Runtime>() -> TauriPlugin<R> {
  tauri_plugin_global_shortcut::Builder::new()
    .with_handler(|app, shortcut, event| {
      if event.state() != ShortcutState::Pressed {
        return;
      }
      let id = shortcut.id();
      let action = BOUND.lock().unwrap().iter().find(|(k, _)| *k == id).map(|(_, a)| a.clone());
      match action.as_deref() {
        Some("window") => toggle_window(app),
        Some(a) => {
          let _ = app.emit("hotkey", a);
        }
        None => {}
      }
    })
    .build()
}

fn toggle_window<R: Runtime>(app: &AppHandle<R>) {
  let Some(w) = app.get_webview_window("main") else { return };
  let shown = w.is_visible().unwrap_or(false) && !w.is_minimized().unwrap_or(false);
  if shown && w.is_focused().unwrap_or(false) {
    let _ = w.hide();
    crate::background::sync(&w);
  } else {
    crate::background::wake(&w);
    let _ = w.unminimize();
    let _ = w.show();
    let _ = w.set_focus();
  }
}

/// Разобрать сочетание из интерфейса. Без модификатора не берём: голая буква перехватила бы
/// набор текста во всех программах.
pub fn parse(accel: &str) -> Option<Shortcut> {
  let parts: Vec<&str> = accel.split('+').map(str::trim).filter(|p| !p.is_empty()).collect();
  let mods = ["ctrl", "control", "alt", "shift", "super", "win", "meta"];
  let has_mod = parts.iter().any(|p| mods.contains(&p.to_ascii_lowercase().as_str()));
  let key_ok = parts.last().is_some_and(|k| !mods.contains(&k.to_ascii_lowercase().as_str()));
  if !has_mod || !key_ok {
    return None;
  }
  let norm: Vec<String> = parts
    .iter()
    .map(|p| match p.to_ascii_lowercase().as_str() {
      #[cfg(target_os = "macos")]
      "ctrl" | "control" => "Super".to_owned(),
      #[cfg(target_os = "macos")]
      "win" | "meta" => "Control".to_owned(),
      #[cfg(not(target_os = "macos"))]
      "win" | "meta" => "Super".to_owned(),
      _ => (*p).to_owned(),
    })
    .collect();
  norm.join("+").parse().ok()
}

#[cfg(target_os = "macos")]
fn available(sc: &Shortcut) -> bool {
  use std::ffi::{CString, c_char};
  use tauri_plugin_global_shortcut::Modifiers;
  unsafe extern "C" {
    fn sonar_shortcut_available(code: *const c_char, command: bool, control: bool, option: bool, shift: bool) -> bool;
  }
  let Ok(code) = CString::new(sc.key.to_string()) else { return false };
  unsafe {
    sonar_shortcut_available(
      code.as_ptr(), sc.mods.contains(Modifiers::SUPER), sc.mods.contains(Modifiers::CONTROL),
      sc.mods.contains(Modifiers::ALT), sc.mods.contains(Modifiers::SHIFT),
    )
  }
}

/// Перерегистрировать все сочетания. Вернёт действия, чьё сочетание не встало (неверное или
/// уже занято другой программой), — интерфейс подсветит их.
#[tauri::command]
pub fn set_hotkeys(app: AppHandle, keys: HashMap<String, String>) -> Vec<String> {
  let gs = app.global_shortcut();
  let _ = gs.unregister_all();
  // Регистрация может ожидать главный поток. Не держим его блокировку обработчика.
  BOUND.lock().unwrap().clear();
  let mut bound = Vec::new();
  let mut failed = Vec::new();
  for action in ACTIONS {
    let Some(accel) = keys.get(*action).filter(|s| !s.is_empty()) else { continue };
    let Some(sc) = parse(accel) else {
      failed.push((*action).to_owned());
      continue;
    };
    // одно сочетание на два действия — второе не ставим
    if bound.iter().any(|(id, _)| *id == sc.id()) {
      failed.push((*action).to_owned());
      continue;
    }
    #[cfg(target_os = "macos")]
    if !available(&sc) {
      failed.push((*action).to_owned());
      continue;
    }
    match gs.register(sc) {
      Ok(()) => bound.push((sc.id(), (*action).to_owned())),
      Err(e) => {
        log::info!("горячая клавиша {accel} ({action}) не встала: {e}");
        failed.push((*action).to_owned());
      }
    }
  }
  *BOUND.lock().unwrap() = bound;
  failed
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  #[cfg(target_os = "macos")]
  fn maps_logical_shortcuts_to_the_same_keys_as_the_webview() {
    assert_eq!(parse("Ctrl+Alt+KeyL"), "Super+Alt+KeyL".parse().ok());
    assert_eq!(parse("Win+KeyL"), "Control+KeyL".parse().ok());
    assert_ne!(parse("Win+KeyL"), parse("Ctrl+KeyL"));
  }

  #[test]
  fn parses_codes_and_needs_modifier() {
    assert!(parse("Ctrl+Alt+Space").is_some());
    assert!(parse("Ctrl+Alt+ArrowRight").is_some());
    assert!(parse("Ctrl+Shift+KeyL").is_some());
    assert!(parse("Alt+Equal").is_some());
    assert!(parse("Win+Digit1").is_some());
    assert!(parse("KeyL").is_none(), "без модификатора нельзя");
    assert!(parse("Ctrl+Alt").is_none(), "нужна клавиша, не только модификаторы");
    assert!(parse("").is_none());
    assert_eq!(parse("Ctrl+Alt+KeyL").map(|s| s.id()), parse("Control+Alt+KeyL").map(|s| s.id()));
  }

  #[test]
  fn new_defaults_parse() {
    for accel in ["Ctrl+Alt+KeyM", "Ctrl+Alt+KeyO", "Ctrl+Alt+KeyT", "Ctrl+Alt+KeyS"] {
      assert!(parse(accel).is_some(), "{accel}");
    }
    assert!(parse("Slash").is_none(), "голую клавишу по всей системе не ставим");
    assert_eq!(ACTIONS.len(), 15);
  }
}
