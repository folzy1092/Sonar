//! Главное окно. Настройки раскладки и зум пользователя от DPI монитора не зависят.
//! На диске — логические размеры и отступ от начала рабочей области, в Tauri — физические пиксели.
use crate::monitors::{self, MonitorInfo};
use serde::{Deserialize, Serialize};
use std::{path::Path, sync::mpsc::{self, RecvTimeoutError}, time::Duration};
use tauri::{Manager, PhysicalPosition, PhysicalSize, WebviewWindow, WindowEvent};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
struct Saved {
  monitor: String,
  x: f64,
  y: f64,
  width: f64,
  height: f64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
struct Rect { x: i32, y: i32, width: u32, height: u32 }

fn extent(logical: f64, scale: f64, max: u32) -> u32 {
  ((logical * scale).round() as u32).clamp(1, max.max(1))
}

fn minimum(m: &MonitorInfo) -> (u32, u32) {
  // На небольшом экране системный минимум 960×640 DIP может вынести нижнюю панель за экран.
  (extent(960., m.scale, m.work_w), extent(640., m.scale, m.work_h))
}

fn fit(m: &MonitorInfo, saved: Option<&Saved>) -> Rect {
  let saved = saved.filter(|s| s.width.is_finite() && s.height.is_finite() && s.width > 0. && s.height > 0.);
  let (min_w, min_h) = minimum(m);
  let width = extent(saved.map_or(1280., |s| s.width), m.scale, m.work_w).max(min_w);
  let height = extent(saved.map_or(800., |s| s.height), m.scale, m.work_h).max(min_h);
  let offset = |value: Option<f64>, space: u32| {
    let desired = value.filter(|v| v.is_finite()).map_or(space / 2, |v| (v * m.scale).round() as u32);
    desired.min(space).min(i32::MAX as u32) as i32
  };
  let same = saved.filter(|s| s.monitor == m.id);
  Rect {
    x: m.work_x.saturating_add(offset(same.map(|s| s.x), m.work_w.saturating_sub(width))),
    y: m.work_y.saturating_add(offset(same.map(|s| s.y), m.work_h.saturating_sub(height))),
    width, height,
  }
}

fn save_rect(m: &MonitorInfo, rect: Rect) -> Saved {
  Saved {
    monitor: m.id.clone(),
    x: (rect.x as f64 - m.work_x as f64) / m.scale,
    y: (rect.y as f64 - m.work_y as f64) / m.scale,
    width: rect.width as f64 / m.scale,
    height: rect.height as f64 / m.scale,
  }
}

fn overlap(r: Rect, m: &MonitorInfo) -> u64 {
  let axis = |a: i32, w: u32, b: i32, h: u32| {
    ((a as i64 + w as i64).min(b as i64 + h as i64) - a.max(b) as i64).max(0) as u64
  };
  axis(r.x, r.width, m.work_x, m.work_w) * axis(r.y, r.height, m.work_y, m.work_h)
}

fn locate(list: &[MonitorInfo], rect: Rect) -> Option<&MonitorInfo> {
  list.iter().max_by_key(|m| overlap(rect, m)).filter(|m| overlap(rect, m) > 0)
    .or_else(|| monitors::pick(list, monitors::PRIMARY))
}

fn reflow(m: &MonitorInfo, previous: &MonitorInfo, saved: &Saved, rect: Rect) -> Saved {
  let mut next = save_rect(m, rect);
  if m != previous {
    next.width = saved.width;
    next.height = saved.height;
    if m.id == previous.id || overlap(rect, m) == 0 {
      next.x = saved.x;
      next.y = saved.y;
    }
  }
  next
}

fn read(win: &WebviewWindow) -> Option<Rect> {
  let p = win.outer_position().ok()?;
  let size = win.outer_size().ok()?;
  (size.width > 0 && size.height > 0).then_some(Rect { x: p.x, y: p.y, width: size.width, height: size.height })
}

fn place(win: &WebviewWindow, m: &MonitorInfo, current: Rect, target: Rect) {
  let (width, height) = minimum(m);
  let _ = win.set_min_size(Some(PhysicalSize::new(width, height)));
  let pos = PhysicalPosition::new(target.x, target.y);
  let moved = (current.x, current.y) != (target.x, target.y);
  if moved { let _ = win.set_position(pos); }
  if moved || (current.width, current.height) != (target.width, target.height) {
    // Как и у оверлея, при переходе между DPI сначала переносим, потом задаём размер и уточняем позицию.
    let _ = win.set_size(PhysicalSize::new(target.width, target.height));
    let _ = win.set_position(pos);
  }
}

fn store(path: &Path, saved: &Saved) {
  let tmp = path.with_extension("tmp");
  if let Ok(bytes) = serde_json::to_vec(saved) {
    if std::fs::write(&tmp, bytes).is_ok() { let _ = std::fs::rename(tmp, path); }
  }
}

// У отдельных драйверов отключение монитора не сопровождается Moved. Без событий
// проверяем только рабочую область, не перечитывая DisplayConfig и не трогая скрытые окна.
fn same_area(win: &WebviewWindow, m: &MonitorInfo) -> bool {
  let Some(current) = win.current_monitor().ok().flatten() else { return false };
  let area = current.work_area();
  current.scale_factor() == m.scale &&
    (area.position.x, area.position.y, area.size.width, area.size.height) == (m.work_x, m.work_y, m.work_w, m.work_h)
}

pub fn setup(app: &tauri::App, dir: &Path) {
  #[cfg(target_os = "macos")]
  if let Some(window) = app.get_webview_window("main") {
    // NSWindow сохраняет рамку в точках и следит за доступной областью без опроса.
    crate::macos::system::setup_window(&window);
    return;
  }
  if !cfg!(windows) { return; }
  let Some(win) = app.get_webview_window("main") else { return };
  let path = dir.join("window-position.json");
  let prior: Option<Saved> = std::fs::read(&path).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok());
  let list = monitors::list(app.handle());
  let Some(first) = monitors::pick(&list, prior.as_ref().map_or(monitors::PRIMARY, |s| s.monitor.as_str())) else { return };
  let Some(rect) = read(&win) else { return };
  let mut target = fit(first, prior.as_ref());
  place(&win, first, rect, target);
  let mut previous = first.clone();
  let mut saved = prior.unwrap_or_else(|| save_rect(first, target));

  // Один обработчик на всё окно. Серия событий при перетаскивании не создаёт поток на каждую точку.
  let (tx, rx) = mpsc::sync_channel(1);
  win.on_window_event(move |event| {
    if matches!(event, WindowEvent::Moved(_) | WindowEvent::Resized(_) | WindowEvent::ScaleFactorChanged { .. } | WindowEvent::Focused(true)) {
      let _ = tx.try_send(());
    }
  });
  std::thread::spawn(move || {
    loop {
      match rx.recv_timeout(Duration::from_secs(4)) {
        Err(RecvTimeoutError::Disconnected) => return,
        Err(RecvTimeoutError::Timeout) => {
          if !win.is_visible().unwrap_or(false) || same_area(&win, &previous) { continue; }
        }
        Ok(()) => while rx.recv_timeout(Duration::from_millis(280)).is_ok() {},
      }
      if win.is_minimized().unwrap_or(true) || win.is_maximized().unwrap_or(true) || win.is_fullscreen().unwrap_or(true) { continue; }
      let Some(rect) = read(&win) else { continue };
      let list = monitors::list(win.app_handle());
      let Some(m) = locate(&list, rect) else { continue };
      // Не принимаем события собственной коррекции за изменение размера пользователем.
      if rect == target && m == &previous { continue; }
      let next = reflow(m, &previous, &saved, rect);
      target = fit(m, Some(&next));
      place(&win, m, rect, target);
      previous = m.clone();
      saved = save_rect(m, target);
      // Если на новом экране стало тесно, сохраним исходные размеры для обратного перехода.
      saved.width = next.width;
      saved.height = next.height;
      store(&path, &saved);
    }
  });
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::monitors::RawMonitor;

  fn desktop(scale: f64) -> Vec<MonitorInfo> {
    monitors::build(&[
      RawMonitor { name: Some("primary".into()), work_w: 1920, work_h: 1040, scale, ..Default::default() },
      RawMonitor { name: Some("left".into()), work_x: -3840, work_y: -140, work_w: 3840, work_h: 2060, scale, ..Default::default() },
    ], Some(0), &[])
  }

  #[test]
  fn dpi_roundtrip_preserves_position_relative_to_work_area() {
    let initial = desktop(1.);
    let saved = save_rect(&initial[1], Rect { x: -3600, y: 20, width: 1200, height: 740 });
    for scale in [1., 1.25, 1.5, 2.] {
      let m = &desktop(scale)[1];
      let r = fit(m, Some(&saved));
      assert_eq!(save_rect(m, r), saved);
      assert_eq!(r.x, -3840 + (240. * scale) as i32);
      assert_eq!(r.y, -140 + (160. * scale) as i32);
    }
  }

  #[test]
  fn missing_monitor_and_large_dpi_keep_every_edge_visible() {
    for scale in [1., 1.25, 1.5, 2.] {
      let mut list = desktop(scale);
      let old = Rect { x: -2600, y: -120, width: 2100, height: 1500 };
      let saved = save_rect(&list.pop().unwrap(), old);
      let m = locate(&list, old).unwrap();
      assert!(m.primary);
      let r = fit(m, Some(&saved));
      assert_eq!(overlap(r, m), r.width as u64 * r.height as u64);
      if scale == 2. { assert_eq!(minimum(m), (1920,1040)); }
    }
  }

  #[test]
  fn crossing_monitors_uses_the_drag_position_but_keeps_the_logical_size() {
    let first = &desktop(1.)[0];
    let second = &desktop(1.5)[1];
    let old = save_rect(first, Rect { x: 80, y: 90, width: 1280, height: 800 });
    let drag = Rect { x: -2200, y: 160, width: 1280, height: 800 };
    let moved = reflow(second, first, &old, drag);
    assert_eq!(fit(second, Some(&moved)), Rect { width: 1920, height: 1200, ..drag });
    let manual = reflow(second, second, &moved, Rect { width: 2100, height: 1350, ..drag });
    assert_eq!((manual.width, manual.height), (1400., 900.));
  }

  #[test]
  fn invalid_bounds_recenter_and_overflow_is_clamped() {
    let list = desktop(1.);
    let bad = Saved { monitor: "primary".into(), x: f64::MAX, y: -100., width: -1., height: f64::NAN };
    assert_eq!(fit(&list[0], Some(&bad)), fit(&list[0], None));
    let huge = Saved { width: f64::MAX, height: 800., ..bad };
    assert_eq!(fit(&list[0], Some(&huge)), Rect { x: 0, y: 0, width: 1920, height: 800 });
    assert_eq!(locate(&list, Rect { x: -880, y: 0, width: 1280, height: 800 }).unwrap().id, "left");
  }
}
