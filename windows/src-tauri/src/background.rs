//! Sonar в трее или свёрнут: не рисовать и не держать лишнюю память — музыка при этом играет.
//!
//! `window.hide()` и сворачивание прячут только окно Windows: WebView2 об этом не знает и продолжает считать кадры
//! (расчёт перекрытия окон у нас выключен флагами — иначе в фоне заикался бы звук). Поэтому говорим ему сами:
//! окно спрятано или свёрнуто — `IsVisible = false` (страница «скрыта»: кадров нет, звук и таймеры идут) и
//! `MemoryUsageTargetLevel = Low` (движок отдаёт системе всё, что может: кэши картинок, запасы кучи);
//! перед показом окна — сразу `Normal` и `IsVisible = true`.
//!
//! Окно видно, но не в фокусе (игра поверх) — WebView2 не трогаем: `Low` выгружает память рендерера, а в нём граф
//! Web Audio (эквалайзер, пространство) — под нагрузкой игры звук мог бы хрипеть. Там хватает паузы анимаций
//! в интерфейсе (`.idle`, `system.power_saving`).
//!
//! Выключается настройкой «Экономия ресурсов → Выключено» (`system.power_saving`).

use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use tauri::{Runtime, WebviewWindow, WindowEvent};

/// Настройка `system.power_saving` не «off».
static ENABLED: AtomicBool = AtomicBool::new(true);
/// Заставка нарисовала первый кадр (`first_paint`). До этого страницу не прячем: о кадре она сообщает через
/// `requestAnimationFrame`, а у скрытой страницы кадров нет — окно не открылось бы.
static PAINTED: AtomicBool = AtomicBool::new(false);
/// Что применили в прошлый раз (`Plan::code`); `NEVER` — ещё ничего. Одинаковое не шлём: при растягивании окна
/// событие размера идёт десятки раз в секунду.
static LAST: AtomicU8 = AtomicU8::new(NEVER);
const NEVER: u8 = u8::MAX;

/// Что сказать WebView2 при таком состоянии окна.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Plan {
  /// Страница рисуется.
  pub visible: bool,
  /// Движок держит память по минимуму.
  pub low_memory: bool,
}

impl Plan {
  const AWAKE: Plan = Plan { visible: true, low_memory: false };

  #[cfg(any(not(target_os = "macos"), test))]
  fn code(self) -> u8 {
    self.visible as u8 | (self.low_memory as u8) << 1
  }
}

/// `shown` — окно не спрятано в трей и не свёрнуто; `painted` — первый кадр уже был. Экономия выключена — как обычно.
pub fn plan(enabled: bool, shown: bool, painted: bool) -> Plan {
  if !enabled || shown {
    return Plan::AWAKE;
  }
  Plan { visible: !painted, low_memory: true }
}

/// `"off"` выключает, всё остальное (и отсутствие настройки) — включено.
pub fn enabled_from_setting(value: Option<&serde_json::Value>) -> bool {
  value.and_then(|v| v.as_str()) != Some("off")
}

/// Настройка поменялась (или сброшена): применить сразу.
pub fn set_enabled<R: Runtime>(on: bool, w: Option<&WebviewWindow<R>>) {
  ENABLED.store(on, Ordering::Relaxed);
  if let Some(w) = w {
    sync(w);
  }
}

/// Запуск: только запомнить настройку, окна ещё нет.
pub fn init(on: bool) {
  ENABLED.store(on, Ordering::Relaxed);
}

/// Первый кадр нарисован — с этого момента спрятанную страницу можно не рисовать.
pub fn painted<R: Runtime>(w: Option<&WebviewWindow<R>>) {
  PAINTED.store(true, Ordering::Relaxed);
  if let Some(w) = w {
    sync(w);
  }
}

/// Применить состояние окна сейчас: после `hide()`, сворачивания, смены настройки.
#[cfg(not(target_os = "macos"))]
pub fn sync<R: Runtime>(w: &WebviewWindow<R>) {
  let shown = w.is_visible().unwrap_or(true) && !w.is_minimized().unwrap_or(false);
  send(w, plan(ENABLED.load(Ordering::Relaxed), shown, PAINTED.load(Ordering::Relaxed)));
}

#[cfg(target_os = "macos")]
pub fn sync<R: Runtime>(w: &WebviewWindow<R>) {
  // WebKit оценивает перекрытие сам; политика зависит только от экономии и воспроизведения.
  // Не запрашиваем состояние NSWindow при каждом событии размера/фокуса.
  send(w, Plan::AWAKE);
}

/// Перед `show()`: сначала вернуть странице видимость и обычную память, потом показывать окно — иначе оно
/// открылось бы пустым на первый кадр.
pub fn wake<R: Runtime>(w: &WebviewWindow<R>) {
  send(w, Plan::AWAKE);
}

#[cfg(not(target_os = "macos"))]
fn send<R: Runtime>(w: &WebviewWindow<R>, plan: Plan) {
  if LAST.swap(plan.code(), Ordering::Relaxed) != plan.code() {
    apply(w, plan);
  }
}

/// Следить за окном: сворачивание и восстановление кнопками окна и панели задач идут мимо наших `show` / `hide`.
pub fn watch<R: Runtime>(w: &WebviewWindow<R>) {
  let win = w.clone();
  w.on_window_event(move |e| {
    if matches!(e, WindowEvent::Focused(_) | WindowEvent::Resized(_)) {
      sync(&win);
    }
  });
}

#[cfg(windows)]
fn apply<R: Runtime>(w: &WebviewWindow<R>, plan: Plan) {
  use webview2_com::Microsoft::Web::WebView2::Win32::{
    ICoreWebView2_19, COREWEBVIEW2_MEMORY_USAGE_TARGET_LEVEL_LOW, COREWEBVIEW2_MEMORY_USAGE_TARGET_LEVEL_NORMAL,
  };
  use windows::core::Interface;
  let res = w.with_webview(move |webview| unsafe {
    let controller = webview.controller();
    if let Err(e) = controller.SetIsVisible(plan.visible) {
      log::warn!("фон: видимость WebView не поменялась: {e}");
    }
    let level = if plan.low_memory { COREWEBVIEW2_MEMORY_USAGE_TARGET_LEVEL_LOW } else { COREWEBVIEW2_MEMORY_USAGE_TARGET_LEVEL_NORMAL };
    // ICoreWebView2_19 — WebView2 Runtime 114+; старее — просто без ужатия памяти
    if let Ok(core) = controller.CoreWebView2().and_then(|c| c.cast::<ICoreWebView2_19>()) {
      let _ = core.SetMemoryUsageTargetLevel(level);
    }
  });
  if let Err(e) = res {
    // не применилось — в следующий раз пробуем снова, а не считаем, что уже стоит
    LAST.store(NEVER, Ordering::Relaxed);
    log::warn!("фон: WebView недоступен: {e}");
  }
}

#[cfg(target_os = "macos")]
static PLAYING: AtomicBool = AtomicBool::new(false);

#[cfg(target_os = "macos")]
pub fn playback<R: Runtime>(w: &WebviewWindow<R>, playing: bool) {
  if PLAYING.swap(playing, Ordering::Relaxed) != playing {
    send(w, Plan::AWAKE);
  }
}

#[cfg(target_os = "macos")]
fn send<R: Runtime>(w: &WebviewWindow<R>, _: Plan) {
  unsafe extern "C" {
    fn sonar_schedule_media(webview: *mut std::ffi::c_void, throttle: bool);
  }
  let throttle = || ENABLED.load(Ordering::Relaxed) && !PLAYING.load(Ordering::Relaxed);
  let code = u8::from(throttle());
  if LAST.swap(code, Ordering::Relaxed) == code { return; }
  // Вызываем на основном потоке. Пока ожидали AppKit, трек мог смениться или встать на паузу.
  if let Err(error) = w.with_webview(move |web| unsafe { sonar_schedule_media(web.inner(), throttle()) }) {
    LAST.store(NEVER, Ordering::Relaxed);
    log::warn!("Расписание WebKit недоступно: {error}");
  }
}

#[cfg(not(any(windows, target_os = "macos")))]
fn apply<R: Runtime>(_w: &WebviewWindow<R>, _plan: Plan) {}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn hidden_window_stops_drawing_and_trims_memory() {
    assert_eq!(plan(true, false, true), Plan { visible: false, low_memory: true });
  }

  #[test]
  fn shown_window_is_never_touched() {
    assert_eq!(plan(true, true, true), Plan::AWAKE);
    assert_eq!(plan(true, true, false), Plan::AWAKE);
  }

  #[test]
  fn page_stays_visible_until_first_paint() {
    // автозапуск в трей: заставке нужны кадры, чтобы сообщить о первом; память ужимать уже можно
    assert_eq!(plan(true, false, false), Plan { visible: true, low_memory: true });
  }

  #[test]
  fn switched_off_never_touches_the_webview() {
    for shown in [true, false] {
      for painted in [true, false] {
        assert_eq!(plan(false, shown, painted), Plan::AWAKE);
      }
    }
  }

  #[test]
  fn setting_off_disables_everything_else_enables() {
    let v = |s: &str| serde_json::json!(s);
    assert!(!enabled_from_setting(Some(&v("off"))));
    assert!(enabled_from_setting(Some(&v("background"))));
    assert!(enabled_from_setting(Some(&v("minimized"))));
    assert!(enabled_from_setting(None));
  }

  #[test]
  fn plans_have_distinct_codes() {
    let all = [Plan::AWAKE, Plan { visible: false, low_memory: true }, Plan { visible: true, low_memory: true }];
    for (i, a) in all.iter().enumerate() {
      for b in &all[i + 1..] {
        assert_ne!(a.code(), b.code());
      }
      assert_ne!(a.code(), NEVER);
    }
  }
}
