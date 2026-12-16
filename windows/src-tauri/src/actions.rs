//! Последние действия живут отдельно от INFO и не содержат параметров страниц.
use std::collections::VecDeque;
use std::path::Path;
use std::sync::{Mutex, OnceLock, mpsc::{sync_channel, SyncSender}};
use std::time::Instant;

const SCREENS: &str = "home player search library playlist artist album profile import dupes mix social community friends user shared settings about account apps audio general history hotkeys integrations interface login look mini notifications overlay plans privacy remote services stats storage style subscription system taste update view";

fn valid(s: &str) -> bool {
  if matches!(s, "start" | "play" | "pause" | "next" | "source" | "foreground" | "background" | "online" | "offline" | "close player" | "close settings") {
    return true;
  }
  let Some((kind, arg)) = s.split_once(' ') else { return false };
  match kind {
    "open" | "screen" | "settings" => SCREENS.split_ascii_whitespace().any(|id| id == arg),
    "load" | "cancel" | "error" | "hls" | "file" => arg.parse::<u32>().is_ok_and(|n| n.to_string() == arg),
    _ => false,
  }
}

#[derive(Default)]
struct Ring {
  lines: VecDeque<String>,
  last: String,
  serial: u64,
}

impl Ring {
  fn add(&mut self, s: &str, ms: u128) -> bool {
    if !valid(s) || self.last == s { return false; }
    self.serial += 1;
    self.last = s.to_owned();
    if self.lines.len() == 50 { self.lines.pop_front(); }
    self.lines.push_back(format!("{} +{ms}ms {s}\n", self.serial));
    true
  }
  fn text(&self) -> String { self.lines.iter().cloned().collect() }
}

struct History {
  ring: Mutex<Ring>,
  start: Instant,
  wake: SyncSender<()>,
}
static HISTORY: OnceLock<History> = OnceLock::new();

pub fn start(dir: &Path) {
  let file = dir.join("actions.log");
  let tmp = dir.join("actions.tmp");
  let (tx, rx) = sync_channel(1);
  if HISTORY.set(History { ring: Mutex::default(), start: Instant::now(), wake: tx }).is_err() { return; }
  let _ = std::fs::remove_file(&file);
  let _ = std::thread::Builder::new().name("actions".into()).spawn(move || {
    while rx.recv().is_ok() {
      let text = snapshot();
      if text.is_empty() {
        let _ = std::fs::remove_file(&file);
      } else if std::fs::write(&tmp, text).is_ok() {
        let _ = std::fs::rename(&tmp, &file);
      }
    }
  });
  note("start");
}

pub fn note(s: &str) {
  if let Some(h) = HISTORY.get() {
    if h.ring.lock().unwrap_or_else(|e| e.into_inner()).add(s, h.start.elapsed().as_millis()) {
      let _ = h.wake.try_send(());
    }
  }
}

pub fn clear() {
  if let Some(h) = HISTORY.get() {
    *h.ring.lock().unwrap_or_else(|e| e.into_inner()) = Ring::default();
    let _ = h.wake.try_send(());
  }
}

pub fn snapshot() -> String {
  HISTORY.get().map(|h| h.ring.lock().unwrap_or_else(|e| e.into_inner()).text()).unwrap_or_default()
}

pub fn append(log: &mut Vec<u8>, text: &str) {
  if text.len() > 16 * 1024 { return; }
  let mut lines: Vec<_> = text.split_inclusive('\n').collect::<Vec<_>>().into_iter().filter(|line| {
    if line.len() > 160 { return false; }
    let Some((n, rest)) = line.split_once(" +") else { return false };
    let Some((ms, action)) = rest.split_once("ms ") else { return false };
    n.parse::<u64>().is_ok() && ms.parse::<u128>().is_ok() && action.strip_suffix('\n').is_some_and(valid)
  }).rev().take(50).collect();
  if !lines.is_empty() {
    lines.reverse();
    log.extend_from_slice(b"\nACTIONS\n");
    for line in lines { log.extend_from_slice(line.as_bytes()); }
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  #[test]
  fn actions_are_bounded_and_closed() {
    let mut r = Ring::default();
    for i in 1..=55 { assert!(r.add(&format!("load {i}"), 1)); }
    assert!(!r.add("load 55", 2));
    assert!(!r.add("open search?secret", 3));
    let mut log = vec![];
    append(&mut log, &(r.text() + "56 +3ms screen secret\n57 +3ms play"));
    let text = String::from_utf8(log).unwrap();
    assert!(text.starts_with("\nACTIONS\n6 +1ms load 6\n"));
    assert!(text.ends_with("55 +1ms load 55\n"));
    assert!(text.len() < 16384);
  }
}
