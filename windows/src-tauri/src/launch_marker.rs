//! Наблюдения запуска (docs/API.md §5ж, docs/RELIABILITY_7.md п. 5): маркер текущего запуска в `launch.json`
//! рядом с журналом, исход пишут panic-хук (`crash`) и `RunEvent::Exit` (`clean`). Прошлый маркер при следующем
//! запуске отдаёт интерфейсу `reliability_previous` — он решает, что отправить (и отправлять ли вообще: согласие
//! «Статистика запусков и сбоев»). Сам маркер — локальный файл, в сеть из Rust ничего не уходит.
//!
//! Исход пишется только если маркер принадлежит этому запуску (`begin` вызван) и исхода ещё нет: повторный
//! `clean` не затирает `crash`, паника до `begin` не пачкает маркер прошлого запуска.

use crate::desktop::PLATFORM;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::thread::ThreadId;

const FILE: &str = "launch.json";
const FILE_TMP: &str = "launch.json.tmp";
/// Категория Rust-паники по API.md §5ж.
const CATEGORY_PANIC: &str = "managed";
/// Допуск часов у `observation_started_at`: интерфейс шлёт «сейчас», но не из далёкого прошлого и не из будущего.
const START_PAST_MS: i64 = 24 * 3600 * 1000;
const START_FUTURE_MS: i64 = 5 * 60 * 1000;
/// Сервер принимает не больше 50 событий в пачке — отклонённых не может быть больше.
const MAX_REJECTED: usize = 50;
/// Длиннее — не `event_id` и не `#<индекс>`: в ответ интерфейсу не пускаем.
const MAX_REJECTED_LEN: usize = 64;
/// Глубина пути исходника в отпечатке — защитная: путь внутри крейта бывает короче.
const MAX_PATH_LEN: usize = 120;
#[cfg_attr(not(windows), allow(dead_code))]
const WIN11_BUILD: u32 = 22000;

static DIR: OnceLock<PathBuf> = OnceLock::new();
/// Главный поток процесса (`init` зовётся из `setup`, а он идёт в цикле событий — тот работает в `main`): только его паника роняет процесс —
/// `panic = "abort"` нет, паника в tokio-задаче или другом потоке закрывает только этот поток.
static MAIN_THREAD: OnceLock<ThreadId> = OnceLock::new();
/// Маркер принадлежит этому запуску (`begin` вызван): только тогда пишем исход.
static ARMED: AtomicBool = AtomicBool::new(false);
/// Маркер прошлого запуска, прочитанный при старте; отдаётся один раз.
static PREVIOUS: Mutex<Option<Marker>> = Mutex::new(None);
/// Чтение-запись файла маркера — по одной (паника в потоке и выход приложения могут совпасть).
static IO: Mutex<()> = Mutex::new(());

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Outcome {
  pub kind: String,
  pub occurred_at: i64,
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub category: Option<String>,
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub fingerprint: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Marker {
  pub observation_id: String,
  pub started_at: i64,
  /// `null`, пока исхода нет.
  #[serde(default)]
  pub outcome: Option<Outcome>,
}

// ---- файл --------------------------------------------------------------------------------------------------------

fn read(dir: &Path) -> Option<Marker> {
  let raw = std::fs::read_to_string(dir.join(FILE)).ok()?;
  let marker: Marker = serde_json::from_str(&raw).ok()?;
  valid_marker(&marker).then_some(marker)
}

/// Файл могли испортить или подменить — в интерфейс уходит только то, что похоже на наше.
fn valid_marker(m: &Marker) -> bool {
  is_uuid_v4(&m.observation_id)
    && m.started_at > 0
    && m.outcome.as_ref().is_none_or(|o| {
      matches!(o.kind.as_str(), "clean" | "crash")
        && o.occurred_at > 0
        && o.category.as_deref().is_none_or(|c| matches!(c, "native" | "managed" | "fatal" | "other"))
        && o.fingerprint.as_deref().is_none_or(is_sha256_hex)
    })
}

/// Запись через временный файл и переименование: оборванная запись не оставит полфайла.
fn write_atomic(dir: &Path, marker: &Marker) -> std::io::Result<()> {
  use std::io::Write;
  std::fs::create_dir_all(dir)?;
  let tmp = dir.join(FILE_TMP);
  let body = serde_json::to_vec(marker).map_err(std::io::Error::other)?;
  let mut f = std::fs::File::create(&tmp)?;
  f.write_all(&body)?;
  f.sync_all()?;
  drop(f);
  std::fs::rename(&tmp, dir.join(FILE)).inspect_err(|_| {
    let _ = std::fs::remove_file(&tmp);
  })
}

/// Дописать исход в маркер, если он есть и исхода ещё нет. `true` — записано.
fn record_outcome(dir: &Path, outcome: Outcome) -> bool {
  let _io = IO.lock().unwrap_or_else(|e| e.into_inner());
  let Some(mut marker) = read(dir) else { return false };
  if marker.outcome.is_some() {
    return false;
  }
  marker.outcome = Some(outcome);
  write_atomic(dir, &marker).is_ok()
}

// ---- отпечаток ---------------------------------------------------------------------------------------------------

pub fn is_uuid_v4(s: &str) -> bool {
  let b = s.as_bytes();
  if b.len() != 36 {
    return false;
  }
  b.iter().enumerate().all(|(i, c)| match i {
    8 | 13 | 18 | 23 => *c == b'-',
    14 => *c == b'4',
    19 => matches!(c, b'8' | b'9' | b'a' | b'b'),
    _ => c.is_ascii_digit() || (b'a'..=b'f').contains(c),
  })
}

fn is_sha256_hex(s: &str) -> bool {
  s.len() == 64 && s.bytes().all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

/// `sha256_hex("v1|<platform>|<category>|<type>|<frame1>|…")`; кадров нет — строка кончается на `|<type>|`.
pub fn fingerprint(category: &str, kind: &str, frames: &[String]) -> String {
  let mut text = format!("v1|{PLATFORM}|{category}|{kind}|");
  text.push_str(&frames.join("|"));
  format!("{:x}", Sha256::digest(text.as_bytes()))
}

/// Путь исходника паники для отпечатка: относительный путь внутри крейта (`src/player/queue.rs`), без номера строки.
/// Абсолютные пути (чужие крейты, `/rustc/…`), `..` и странные символы кадром не становятся: в них имена пользователей.
fn source_frame(file: &str) -> Option<String> {
  let path = file.replace('\\', "/");
  let ok = path.starts_with("src/")
    && path.len() <= MAX_PATH_LEN
    && !path.split('/').any(|p| p.is_empty() || p == "." || p == "..")
    && path.bytes().all(|c| c.is_ascii_alphanumeric() || b"_/.-".contains(&c));
  ok.then_some(path)
}

/// Исход `crash` для паники Rust: `managed`, тип `panic`, кадр — файл места паники (без строки и сообщения).
fn panic_outcome(file: Option<&str>, now: i64) -> Outcome {
  let frames: Vec<String> = file.and_then(source_frame).into_iter().collect();
  Outcome {
    kind: "crash".into(),
    occurred_at: now,
    category: Some(CATEGORY_PANIC.into()),
    fingerprint: Some(fingerprint(CATEGORY_PANIC, "panic", &frames)),
  }
}

// ---- жизненный цикл ----------------------------------------------------------------------------------------------

/// Запомнить папку и прочитать маркер прошлого запуска — до того, как новый запуск что-то запишет.
pub fn init(dir: &Path) {
  let _ = DIR.set(dir.to_path_buf());
  let _ = MAIN_THREAD.set(std::thread::current().id());
  let previous = read(dir);
  *PREVIOUS.lock().unwrap_or_else(|e| e.into_inner()) = previous;
}

/// Паника именно в главном потоке (процесс после неё падает). Главный поток неизвестен (`init` не звали) — нет.
fn is_main_thread(main: Option<&ThreadId>, current: ThreadId) -> bool {
  main == Some(&current)
}

/// Паника в главном потоке: исход `crash`. Паника в других потоках процесс не роняет — маркер не трогаем.
/// Вызывается из panic-хука — паниковать нельзя, ошибки глотаем.
pub fn record_panic(file: Option<&str>) {
  let _ = std::panic::catch_unwind(|| {
    if !ARMED.load(Ordering::SeqCst) || !is_main_thread(MAIN_THREAD.get(), std::thread::current().id()) {
      return;
    }
    if let Some(dir) = DIR.get() {
      record_outcome(dir, panic_outcome(file, crate::store::now_ms()));
    }
  });
}

/// Обычный выход приложения (`RunEvent::Exit`): исход `clean`, если сбоя не было.
pub fn record_clean() {
  if !ARMED.load(Ordering::SeqCst) {
    return;
  }
  if let Some(dir) = DIR.get() {
    record_outcome(dir, Outcome { kind: "clean".into(), occurred_at: crate::store::now_ms(), category: None, fingerprint: None });
  }
}

fn begin_check(observation_id: &str, started_at: i64, now: i64) -> Result<(), &'static str> {
  if !is_uuid_v4(observation_id) {
    return Err("bad_observation_id");
  }
  if started_at < now - START_PAST_MS || started_at > now + START_FUTURE_MS {
    return Err("bad_started_at");
  }
  Ok(())
}

/// Версия ОС для `os_major` (API.md §5ж): Windows 11 — сборка ОС от 22000, иначе 10; старше — основная версия как есть.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn os_major(major: u32, build: u32) -> u32 {
  if major < 10 { major } else { os_major_from_build(build) }
}

#[cfg_attr(not(windows), allow(dead_code))]
pub fn os_major_from_build(build: u32) -> u32 {
  if build >= WIN11_BUILD { 11 } else { 10 }
}

#[cfg(windows)]
fn current_os_major() -> u32 {
  let v = windows_version::OsVersion::current();
  os_major(v.major, v.build)
}

#[cfg(target_os = "macos")]
fn current_os_major() -> u32 {
  crate::macos::system::os_major()
}

#[cfg(not(any(windows, target_os = "macos")))]
fn current_os_major() -> u32 {
  0
}

#[derive(Debug, Serialize)]
pub struct Context {
  /// Номер CI-сборки строкой; `None` — локальная сборка, события не собираем.
  pub build_id: Option<String>,
  pub os_major: u32,
}

fn context() -> Context {
  Context { build_id: crate::build_info::build_number().map(|n| n.to_string()), os_major: current_os_major() }
}

/// `{ build_id: string | null, os_major: number }`
#[tauri::command]
pub fn reliability_context() -> Context {
  context()
}

/// Маркер прошлого запуска: `null` или `{ observation_id, started_at, outcome: null | { kind: "clean" | "crash",
/// occurred_at, category?, fingerprint? } }`. Один раз за запуск; после выдачи файл удаляется, если новый маркер
/// ещё не начат (иначе его же и отдали бы на следующем запуске).
#[tauri::command]
pub fn reliability_previous() -> Option<Marker> {
  let marker = PREVIOUS.lock().unwrap_or_else(|e| e.into_inner()).take()?;
  if !ARMED.load(Ordering::SeqCst) {
    if let Some(dir) = DIR.get() {
      let _io = IO.lock().unwrap_or_else(|e| e.into_inner());
      let _ = std::fs::remove_file(dir.join(FILE));
    }
  }
  Some(marker)
}

/// Начать наблюдение этого запуска: новый маркер без исхода. Ошибка — строка-код (`bad_observation_id`,
/// `bad_started_at`, `no_dir`, `write_failed`).
#[tauri::command]
pub fn reliability_begin(observation_id: String, started_at: i64) -> Result<(), String> {
  begin_check(&observation_id, started_at, crate::store::now_ms())?;
  let dir = DIR.get().ok_or("no_dir")?;
  let _io = IO.lock().unwrap_or_else(|e| e.into_inner());
  write_atomic(dir, &Marker { observation_id, started_at, outcome: None }).map_err(|e| {
    log::warn!("[reliability] маркер не записан: {e}");
    "write_failed".to_string()
  })?;
  ARMED.store(true, Ordering::SeqCst);
  Ok(())
}

/// Отзыв согласия: маркер удаляется и новый запуск ничего не пишет. Файла нет — не ошибка.
fn clear_marker(dir: &Path) -> std::io::Result<()> {
  let _io = IO.lock().unwrap_or_else(|e| e.into_inner());
  ARMED.store(false, Ordering::SeqCst);
  for name in [FILE, FILE_TMP] {
    match std::fs::remove_file(dir.join(name)) {
      Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e),
      _ => {}
    }
  }
  Ok(())
}

/// Стереть маркер запуска и снять `ARMED` (согласие отозвано). `Err` — строка-код (`no_dir`, `remove_failed`).
#[tauri::command]
pub fn reliability_clear() -> Result<(), String> {
  *PREVIOUS.lock().unwrap_or_else(|e| e.into_inner()) = None;
  let dir = DIR.get().ok_or("no_dir")?;
  clear_marker(dir).map_err(|e| {
    log::warn!("[reliability] маркер не удалён: {e}");
    "remove_failed".to_string()
  })
}

// ---- ответ сервера -----------------------------------------------------------------------------------------------

/// `200 {"accepted": n, "rejected": [...]}` → `{"status":"sent","rejected":[…]}`: в `rejected` остаются только строки
/// не длиннее 64 символов, не больше 50 штук — чужому ответу место в интерфейсе не даём.
pub fn sent_response(server: &serde_json::Value) -> serde_json::Value {
  let rejected: Vec<&str> = server
    .get("rejected")
    .and_then(|v| v.as_array())
    .map(|a| a.iter().filter_map(|v| v.as_str()).filter(|s| s.chars().count() <= MAX_REJECTED_LEN).take(MAX_REJECTED).collect())
    .unwrap_or_default();
  serde_json::json!({ "status": "sent", "rejected": rejected })
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::json;
  use std::sync::atomic::AtomicUsize;

  /// Тесты, что трогают общие `ARMED` / `DIR` / `MAIN_THREAD`, идут по одному.
  static GLOBALS: Mutex<()> = Mutex::new(());

  const ID: &str = "3f1c2d4e-5a6b-4c7d-8e9f-0a1b2c3d4e5f";

  fn temp_dir(tag: &str) -> PathBuf {
    static N: AtomicUsize = AtomicUsize::new(0);
    let dir = std::env::temp_dir().join(format!("sonar-launch-{tag}-{}-{}", std::process::id(), N.fetch_add(1, Ordering::Relaxed)));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
  }

  fn started(dir: &Path) {
    write_atomic(dir, &Marker { observation_id: ID.into(), started_at: 1_700_000_000_000, outcome: None }).unwrap();
  }

  fn clean(at: i64) -> Outcome {
    Outcome { kind: "clean".into(), occurred_at: at, category: None, fingerprint: None }
  }

  #[test]
  fn marker_roundtrip_and_no_tmp_left() {
    let dir = temp_dir("rt");
    assert_eq!(read(&dir), None);
    started(&dir);
    let m = read(&dir).unwrap();
    assert_eq!((m.observation_id.as_str(), m.started_at, m.outcome), (ID, 1_700_000_000_000, None));
    assert!(!dir.join(FILE_TMP).exists());
    let raw: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(dir.join(FILE)).unwrap()).unwrap();
    assert_eq!(raw["observation_id"], ID);
    assert!(raw["outcome"].is_null());
  }

  #[test]
  fn rewrite_replaces_previous_marker() {
    let dir = temp_dir("rewrite");
    started(&dir);
    assert!(record_outcome(&dir, clean(1_700_000_001_000)));
    let next = "aaaaaaaa-bbbb-4ccc-9ddd-eeeeeeeeeeee";
    write_atomic(&dir, &Marker { observation_id: next.into(), started_at: 5, outcome: None }).unwrap();
    let m = read(&dir).unwrap();
    assert_eq!((m.observation_id.as_str(), m.outcome), (next, None));
  }

  #[test]
  fn outcome_is_written_once_and_clean_does_not_overwrite_crash() {
    let dir = temp_dir("once");
    started(&dir);
    assert!(record_outcome(&dir, panic_outcome(Some("src/player/queue.rs"), 10)));
    assert!(!record_outcome(&dir, clean(20)));
    let o = read(&dir).unwrap().outcome.unwrap();
    assert_eq!((o.kind.as_str(), o.occurred_at, o.category.as_deref()), ("crash", 10, Some("managed")));
    assert!(o.fingerprint.is_some());
  }

  #[test]
  fn crash_after_clean_is_ignored_too() {
    let dir = temp_dir("cleanfirst");
    started(&dir);
    assert!(record_outcome(&dir, clean(10)));
    assert!(!record_outcome(&dir, panic_outcome(None, 20)));
    assert_eq!(read(&dir).unwrap().outcome, Some(clean(10)));
  }

  #[test]
  fn outcome_without_marker_writes_nothing() {
    let dir = temp_dir("nomarker");
    assert!(!record_outcome(&dir, clean(1)));
    assert!(!dir.join(FILE).exists());
  }

  #[test]
  fn broken_or_foreign_file_is_ignored() {
    let dir = temp_dir("broken");
    std::fs::write(dir.join(FILE), "{ не json").unwrap();
    assert_eq!(read(&dir), None);
    std::fs::write(dir.join(FILE), json!({"observation_id": "x", "started_at": 1}).to_string()).unwrap();
    assert_eq!(read(&dir), None);
    let bad_outcome = json!({"observation_id": ID, "started_at": 1, "outcome": {"kind": "crash", "occurred_at": 2, "fingerprint": "C:\\Users\\me"}});
    std::fs::write(dir.join(FILE), bad_outcome.to_string()).unwrap();
    assert_eq!(read(&dir), None);
  }

  #[test]
  fn fingerprint_is_sha256_hex_of_contract_string() {
    let f = fingerprint("managed", "panic", &["src/player/queue.rs".to_string()]);
    assert!(is_sha256_hex(&f));
    let expected = format!("{:x}", Sha256::digest(format!("v1|{PLATFORM}|managed|panic|src/player/queue.rs")));
    assert_eq!(f, expected);
    // кадров нет — строка заканчивается на `|<type>|`
    assert_eq!(fingerprint("managed", "panic", &[]), format!("{:x}", Sha256::digest(format!("v1|{PLATFORM}|managed|panic|"))));
  }

  #[test]
  fn panic_fingerprint_ignores_line_message_and_path_style() {
    let a = panic_outcome(Some("src/player/queue.rs"), 1).fingerprint;
    let b = panic_outcome(Some("src\\player\\queue.rs"), 999).fingerprint;
    assert_eq!(a, b);
    assert_ne!(a, panic_outcome(Some("src/player/other.rs"), 1).fingerprint);
  }

  #[test]
  fn absolute_and_foreign_paths_are_not_frames() {
    let none = panic_outcome(None, 1).fingerprint;
    for file in [
      "C:\\Users\\Ivan\\.cargo\\registry\\src\\index\\tokio-1\\src\\lib.rs",
      "/rustc/abc/library/core/src/option.rs",
      "src/../secret.rs",
      "/home/u/src/a.rs",
      "src/имя.rs",
      "",
    ] {
      assert_eq!(panic_outcome(Some(file), 1).fingerprint, none, "{file}");
    }
    assert_eq!(source_frame("src/player/queue.rs").as_deref(), Some("src/player/queue.rs"));
  }

  #[test]
  fn panic_outcome_shape() {
    let o = panic_outcome(Some("src/lib.rs"), 42);
    assert_eq!((o.kind.as_str(), o.occurred_at, o.category.as_deref()), ("crash", 42, Some("managed")));
    assert!(is_sha256_hex(o.fingerprint.as_deref().unwrap()));
  }

  #[test]
  fn uuid_v4_check_matches_server() {
    assert!(is_uuid_v4(ID));
    for bad in [
      "",
      "3F1C2D4E-5A6B-4C7D-8E9F-0A1B2C3D4E5F",
      "3f1c2d4e-5a6b-1c7d-8e9f-0a1b2c3d4e5f",
      "3f1c2d4e-5a6b-4c7d-0e9f-0a1b2c3d4e5f",
      "3f1c2d4e5a6b4c7d8e9f0a1b2c3d4e5f",
      "3f1c2d4e-5a6b-4c7d-8e9f-0a1b2c3d4e5g",
    ] {
      assert!(!is_uuid_v4(bad), "{bad}");
    }
  }

  #[test]
  fn begin_validates_id_and_time() {
    let now = 1_800_000_000_000;
    assert_eq!(begin_check(ID, now, now), Ok(()));
    assert_eq!(begin_check("nope", now, now), Err("bad_observation_id"));
    assert_eq!(begin_check(ID, now - START_PAST_MS - 1, now), Err("bad_started_at"));
    assert_eq!(begin_check(ID, now + START_FUTURE_MS + 1, now), Err("bad_started_at"));
    assert_eq!(begin_check(ID, 0, now), Err("bad_started_at"));
  }

  #[test]
  fn os_major_by_build_number() {
    assert_eq!(os_major_from_build(19045), 10);
    assert_eq!(os_major_from_build(21999), 10);
    assert_eq!(os_major_from_build(22000), 11);
    assert_eq!(os_major_from_build(26100), 11);
    assert_eq!(os_major(10, 22631), 11);
    assert_eq!(os_major(10, 19045), 10);
    assert_eq!(os_major(6, 9600), 6);
  }

  #[test]
  fn sent_response_filters_rejected() {
    let long = "x".repeat(65);
    let ok64 = "y".repeat(64);
    let server = json!({"accepted": 1, "rejected": [ID, "#3", long, 5, null, ok64]});
    assert_eq!(sent_response(&server), json!({"status": "sent", "rejected": [ID, "#3", ok64]}));
    assert_eq!(sent_response(&json!({"accepted": 2})), json!({"status": "sent", "rejected": []}));
    assert_eq!(sent_response(&json!({"rejected": "oops"})), json!({"status": "sent", "rejected": []}));
    assert_eq!(sent_response(&json!(null)), json!({"status": "sent", "rejected": []}));
    let many: Vec<String> = (0..80).map(|i| format!("#{i}")).collect();
    assert_eq!(sent_response(&json!({"rejected": many}))["rejected"].as_array().unwrap().len(), MAX_REJECTED);
  }

  #[test]
  fn clear_removes_marker_and_missing_file_is_not_an_error() {
    let _g = GLOBALS.lock().unwrap_or_else(|e| e.into_inner());
    let dir = temp_dir("clear");
    assert!(clear_marker(&dir).is_ok());
    started(&dir);
    std::fs::write(dir.join(FILE_TMP), "x").unwrap();
    ARMED.store(true, Ordering::SeqCst);
    assert!(clear_marker(&dir).is_ok());
    assert!(!dir.join(FILE).exists() && !dir.join(FILE_TMP).exists());
    assert!(!ARMED.load(Ordering::SeqCst));
    assert!(clear_marker(&dir).is_ok());
  }

  #[test]
  fn only_main_thread_counts_for_panic() {
    let main = std::thread::current().id();
    assert!(is_main_thread(Some(&main), main));
    let other = std::thread::spawn(|| std::thread::current().id()).join().unwrap();
    assert!(!is_main_thread(Some(&main), other));
    assert!(!is_main_thread(None, main));
  }

  #[test]
  fn panic_outside_main_thread_writes_no_crash() {
    let _g = GLOBALS.lock().unwrap_or_else(|e| e.into_inner());
    let dir = temp_dir("thread");
    started(&dir);
    let _ = DIR.set(dir.clone());
    let _ = MAIN_THREAD.set(std::thread::current().id());
    ARMED.store(true, Ordering::SeqCst);
    // другой поток — как паника в tokio-задаче
    std::thread::spawn(|| record_panic(Some("src/lib.rs"))).join().unwrap();
    ARMED.store(false, Ordering::SeqCst);
    assert_eq!(read(&dir).unwrap().outcome, None);
  }

  #[test]
  fn context_has_no_build_id_for_local_build() {
    let c = context();
    assert_eq!(c.build_id.is_some(), crate::build_info::build_number().is_some());
  }
}
