//! Журнал ошибок и отчёт после сбоя (решение владельца 2026-11-16).
//!
//! Каждый запуск пишет свой `session.log` в папку логов приложения: предупреждения и ошибки Rust
//! (`log::warn!` / `log::error!`), ошибки интерфейса (`log_frontend`) и падения (panic-хук).
//! При следующем запуске прошлый журнал смотрится: было падение или ошибки — он становится
//! отчётом `report.log`, и интерфейс показывает плашку с кнопкой «Отправить лог». Отправка — через
//! сервер Sonar (`POST /reports`, пересылает бот; токен бота живёт только на сервере — AUDIT № 1).
//! Сервер не ответил — лог в «Загрузки», показываем его в Проводнике: прислать вручную.

use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};

/// Журнал сессии не растёт больше этого — старое не нужно, нужна причина.
const MAX_LOG: u64 = 1_048_576;
/// Ошибок интерфейса за сессию пишем не больше — одна ошибка в цикле не должна забить диск.
const MAX_FRONT_ERRORS: usize = 60;
/// Строк журнала сведения (уровень info) за сессию — грубый предохранитель от цикла; главный лимит INFO — по байтам
/// (`allowed`: не больше половины `MAX_LOG`), он и оставляет место ошибкам.
const MAX_FRONT_INFO: usize = 4000;

static DIR: OnceLock<PathBuf> = OnceLock::new();
static FILE: Mutex<Option<std::fs::File>> = Mutex::new(None);
static FRONT_ERRORS: AtomicUsize = AtomicUsize::new(0);
static FRONT_INFO: AtomicUsize = AtomicUsize::new(0);

fn path(name: &str) -> Option<PathBuf> {
  DIR.get().map(|d| d.join(name))
}

fn stamp() -> String {
  let ms = crate::store::now_ms();
  let s = ms / 1000;
  format!("{:02}:{:02}:{:02}.{:03}", (s / 3600) % 24, (s / 60) % 60, s % 60, ms % 1000)
}

/// Значения секретов в строке журнала — звёздочками: журнал уезжает владельцу файлом, а ошибки сети часто
/// несут адрес запроса целиком (`…?client_id=…`, `oauth_token=…`). Короткое значение (`token=None`) не трогаем.
pub fn mask(msg: &str) -> String {
  const KEYS: [&str; 8] = ["client_id=", "token=", "secret=", "password=", "api_key=", "bearer ", "oauth ", "y0_"];
  const MIN_SECRET: usize = 8;
  // ASCII-регистр не меняет длину в байтах — индексы у `lower` и `msg` общие
  let lower = msg.to_ascii_lowercase();
  let mut out = String::with_capacity(msg.len());
  let mut i = 0;
  while i < msg.len() {
    if let Some(key) = KEYS.iter().find(|k| lower[i..].starts_with(**k)) {
      let from = i + key.len();
      let len = msg[from..].find(|c: char| c.is_whitespace() || "&\"')]},;<>".contains(c)).unwrap_or(msg.len() - from);
      let value = &msg[from..from + len];
      // секрет — латиница с цифрами; после «OAuth » и «Bearer » бывает и обычное слово («OAuth authorization failed»)
      let wordy = key.ends_with(' ') && !value.bytes().any(|b| b.is_ascii_digit());
      if len >= MIN_SECRET && value.is_ascii() && !wordy {
        out.push_str(&msg[i..from]);
        out.push_str("***");
        i = from + len;
        continue;
      }
    }
    let Some(ch) = msg[i..].chars().next() else { break };
    out.push(ch);
    i += ch.len_utf8();
  }
  out
}

/// Влезает ли строка этого уровня в журнал, в котором уже `written` байт: INFO (журнал сведения) — только пока
/// записано не больше половины `MAX_LOG`, остальное (ERROR / WARN / PANIC) — до полного лимита, так что ошибки в файл
/// влезают всегда.
fn allowed(level: &str, written: u64) -> bool {
  let limit = if level == "INFO" { MAX_LOG / 2 } else { MAX_LOG };
  written <= limit
}

/// Дописать строку в журнал сессии (UTC-время, уровень, текст). Секреты в тексте закрываются (`mask`).
pub fn write(level: &str, msg: &str) {
  let mut g = FILE.lock().unwrap_or_else(|e| e.into_inner());
  let Some(f) = g.as_mut() else { return };
  if !allowed(level, f.metadata().map(|m| m.len()).unwrap_or(0)) {
    return;
  }
  let _ = writeln!(f, "{} {level:<5} {}", stamp(), mask(msg).replace('\n', "\n      "));
}

/// `log` → журнал сессии: предупреждения и ошибки (информационное не нужно).
struct FileLogger;

impl log::Log for FileLogger {
  fn enabled(&self, m: &log::Metadata) -> bool {
    // платформенная проверка сертификатов пишет ошибку без хоста, даже когда встроенные корни потом сертификат
    // приняли, — пока её зовёт `tls.rs`, строку глушим, своё (с хостом и итогом) он пишет сам
    m.level() <= log::Level::Warn && !crate::tls::muted(m.target())
  }
  fn log(&self, r: &log::Record) {
    if self.enabled(r.metadata()) {
      let msg = format!("[{}] {}", r.target(), r.args());
      let level = if r.level() == log::Level::Error && !is_network_blip(&msg) { "ERROR" } else { "WARN" };
      write(level, &msg);
    }
  }
  fn flush(&self) {}
}

/// Что показать в плашке при запуске.
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Pending {
  /// Прошлый запуск упал (panic), а не просто ловил ошибки.
  pub crashed: bool,
  pub errors: usize,
  /// Последняя ошибка — одной строкой, для подписи в плашке.
  pub last: String,
}

/// Безвредные «ошибки» браузера: не сбой, а предупреждение движка (ResizeObserver не успел
/// разослать все уведомления за кадр). В журнал не пишем, в отчётах прошлых версий не считаем.
const BENIGN_UI: [&str; 2] = ["ResizeObserver loop completed with undelivered notifications", "ResizeObserver loop limit exceeded"];

/// Сбой сети у проверки обновлений (сервер не ответил, нет связи) — не ошибка приложения: в журнал как WARN, чтобы
/// следующий запуск не предлагал отправить лог из-за каждой неудачной проверки.
fn is_network_blip(msg: &str) -> bool {
  msg.starts_with("[tauri_plugin_updater") && msg.contains("error sending request")
}

fn is_benign(msg: &str) -> bool {
  BENIGN_UI.iter().any(|b| msg.contains(b))
}

/// Уровень строки журнала — после метки времени (`HH:MM:SS.mmm LEVEL …`), а не где-то в тексте: в названии трека
/// из строки уровня INFO может оказаться слово «ERROR», это не ошибка.
fn has_level(line: &str, level: &str) -> bool {
  line.get(13..).is_some_and(|rest| rest.strip_prefix(level).is_some_and(|r| r.starts_with(' ')))
}

/// Разобрать прошлый журнал: сколько ошибок, было ли падение, последняя ошибка.
pub fn summarize(log: &str) -> Pending {
  let crashed = log.lines().any(|l| has_level(l, "PANIC"));
  let errors: Vec<&str> = log.lines().filter(|l| (has_level(l, "ERROR") || has_level(l, "PANIC")) && !is_benign(l)).collect();
  let last = errors.last().map(|l| l.get(13..).unwrap_or(l).trim().chars().take(140).collect()).unwrap_or_default();
  Pending { crashed, errors: errors.len(), last }
}

/// Запустить журнал: прошлую сессию с ошибками — в отчёт, новую — с чистого листа, panic-хук и логгер.
/// `with_logger = false` — в отладке логгер уже ставит tauri-plugin-log.
pub fn init(dir: &Path, with_logger: bool) {
  let _ = std::fs::create_dir_all(dir);
  let _ = DIR.set(dir.to_path_buf());
  let session = dir.join("session.log");
  if let Ok(prev) = std::fs::read_to_string(&session) {
    if summarize(&prev).errors > 0 {
      let mut body = prev.into_bytes();
      if let Ok(actions) = std::fs::read_to_string(dir.join("actions.log")) {
        crate::actions::append(&mut body, &actions);
      }
      let _ = std::fs::write(dir.join("report.log"), body);
    }
  }
  crate::actions::start(dir);
  if let Ok(f) = std::fs::File::create(&session) {
    *FILE.lock().unwrap_or_else(|e| e.into_inner()) = Some(f);
  }
  write("INFO", &format!("Sonar {} · {}", env!("CARGO_PKG_VERSION"), os_line()));

  let default = std::panic::take_hook();
  std::panic::set_hook(Box::new(move |info| {
    let place = info.location().map(|l| format!(" ({}:{})", l.file(), l.line())).unwrap_or_default();
    let msg = info
      .payload()
      .downcast_ref::<&str>()
      .map(|s| s.to_string())
      .or_else(|| info.payload().downcast_ref::<String>().cloned())
      .unwrap_or_else(|| "неизвестная ошибка".into());
    write("PANIC", &format!("{msg}{place}\n{}", std::backtrace::Backtrace::force_capture()));
    // исход наблюдения запуска (API.md §5ж): в маркер — только файл места паники, без строки и сообщения
    crate::launch_marker::record_panic(info.location().map(|l| l.file()));
    default(info);
  }));
  if with_logger && log::set_boxed_logger(Box::new(FileLogger)).is_ok() {
    log::set_max_level(log::LevelFilter::Warn);
  }
}

fn os_line() -> String {
  format!("{} {}", std::env::consts::OS, std::env::consts::ARCH)
}

/// Ошибка из интерфейса (необработанное исключение, отказ промиса).
pub fn frontend(level: &str, msg: &str) {
  if level == "action" { return crate::actions::note(msg); }
  if is_benign(msg) {
    return;
  }
  let level = match level {
    "error" => "ERROR",
    "info" => "INFO",
    _ => "WARN",
  };
  if level == "ERROR" && FRONT_ERRORS.fetch_add(1, Ordering::Relaxed) >= MAX_FRONT_ERRORS {
    return;
  }
  // информационное (журнал сведения) — не ошибка: не считается в плашке отчёта, по байтам ограничено в `write`
  if level == "INFO" && FRONT_INFO.fetch_add(1, Ordering::Relaxed) >= MAX_FRONT_INFO {
    return;
  }
  write(level, &format!("[ui] {msg}"));
}

/// Отчёт прошлой сессии, если он есть.
pub fn pending() -> Option<Pending> {
  let raw = std::fs::read_to_string(path("report.log")?).ok()?;
  let p = summarize(&raw);
  (p.errors > 0).then_some(p)
}

/// Закрыть плашку без отправки.
pub fn dismiss() {
  if let Some(p) = path("report.log") {
    let _ = std::fs::remove_file(p);
  }
}

/// Куда ушёл отчёт.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "snake_case", tag = "kind")]
pub enum Sent {
  /// Ушёл владельцу через сервер Sonar (бот сервера пересылает в Telegram).
  Telegram,
  /// Сервер Sonar не ответил — лог сохранён, путь показан в Проводнике.
  Saved { path: String },
}

/// Куда слать на сервере Sonar: адрес API и сессия, если вошли (в подписи тогда будет логин).
pub struct Server {
  pub base: String,
  pub token: Option<String>,
}

/// Больше сервер не примет (`api/reports.py` `LOG_MAX` — 512 КБ): шлём конец журнала, сбой — там.
const SERVER_LOG_MAX: usize = 480 * 1024;
const SERVER_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(15);

/// Конец журнала не длиннее `max` байт, с начала строки.
pub fn log_tail(body: &[u8], max: usize) -> String {
  let text = String::from_utf8_lossy(body);
  if text.len() <= max {
    return text.into_owned();
  }
  let mut from = text.len() - max;
  while !text.is_char_boundary(from) {
    from += 1;
  }
  let cut = &text[from..];
  // обрывок первой строки отбрасываем; если дальше пусто (одна длинная строка) — оставляем как есть
  match cut.find('\n') {
    Some(i) if i + 1 < cut.len() => cut[i + 1..].to_owned(),
    _ => cut.to_owned(),
  }
}

/// Тело `POST /reports` (API.md §5г). Платформа, версия и id устройства — для подписи в лог-группе и кода журнала
/// (менять в обоих местах: iPhone — `ReportServer.swift`).
pub fn server_body(caption: &str, name: &str, body: &[u8], device: &str) -> serde_json::Value {
  serde_json::json!({
    "caption": caption,
    "name": name,
    "log": log_tail(body, SERVER_LOG_MAX),
    "platform": crate::desktop::PLATFORM,
    "version": env!("CARGO_PKG_VERSION"),
    "device_id": device,
  })
}

/// Код журнала (`SN-7K4QX`) из ответа сервера; нет или пустой — `None`.
pub fn parse_code(reply: &serde_json::Value) -> Option<String> {
  reply.get("code").and_then(|c| c.as_str()).map(str::trim).filter(|c| !c.is_empty()).map(str::to_owned)
}

/// Через сервер Sonar: он доступен там же, где работает приложение, а `api.telegram.org` у многих закрыт.
/// Возвращает код журнала, если сервер его прислал.
async fn send_server(http: &reqwest::Client, server: &Server, caption: &str, name: &str, body: &[u8], device: &str) -> Result<Option<String>> {
  let mut req = http.post(format!("{}/reports", server.base)).timeout(SERVER_TIMEOUT).json(&server_body(caption, name, body, device));
  if let Some(token) = &server.token {
    req = req.bearer_auth(token);
  }
  let r = req.send().await.map_err(reqwest::Error::without_url)?;
  anyhow::ensure!(r.status().is_success(), "HTTP {}", r.status().as_u16());
  // тело без кода (старый сервер, не JSON) отправку не ломает
  let reply = r.json::<serde_json::Value>().await.unwrap_or(serde_json::Value::Null);
  Ok(parse_code(&reply))
}

/// Что было в интерфейсе в момент отправки — помогает повторить ошибку.
#[derive(Debug, Clone, Default, Deserialize)]
pub struct Context {
  /// Стиль интерфейса (`appearance.style`).
  pub style: Option<String>,
  /// Сколько треков в очереди.
  pub queue: Option<usize>,
}

/// Длина строки стиля в подписи — защита от мусора из интерфейса.
const STYLE_MAX: usize = 32;

/// Подпись к отчёту: что случилось, версия, система, устройство, стиль и очередь.
fn caption(p: &Pending, device: &str, ctx: &Context) -> String {
  let style: String = ctx.style.as_deref().unwrap_or("?").chars().take(STYLE_MAX).collect();
  let queue = ctx.queue.map_or_else(|| "?".to_owned(), |n| n.to_string());
  format!(
    "{} Sonar {} · {}\nустройство {device}\nстиль {style} · очередь {queue}\nошибок: {}\n{}",
    if p.crashed { "💥 Падение" } else { "⚠️ Ошибки" },
    env!("CARGO_PKG_VERSION"),
    os_line(),
    p.errors,
    p.last
  )
}

/// Отправить отчёт: через сервер Sonar → не вышло — в «Загрузки».
pub async fn send(http: &reqwest::Client, server: Option<&Server>, device: &str, ctx: &Context) -> Result<Sent> {
  let report = path("report.log").ok_or_else(|| anyhow!("журнал не запущен"))?;
  let body = std::fs::read(&report).map_err(|_| anyhow!("Отчёт уже отправлен или удалён"))?;
  let p = summarize(&String::from_utf8_lossy(&body));
  let caption = caption(&p, device, ctx);
  let name = format!("sonar-{}-{}.log", env!("CARGO_PKG_VERSION"), crate::store::now_ms());
  if let Some(server) = server {
    match send_server(http, server, &caption, &name, &body, device).await {
      Ok(_) => {
        dismiss();
        return Ok(Sent::Telegram);
      }
      Err(e) => write("WARN", &format!("отчёт: сервер Sonar не принял, сохраняю файл — {e:#}")),
    }
  }
  save_report(&caption, &name, &body)
}

/// «Отправить журнал» в «О приложении»: конец журнала этого запуска, без «ожидающего сбоя» (`report.log` не трогаем).
/// Возвращает код `SN-…`, по которому владелец найдёт журнал. Сервер не ответил или кода нет — ошибка.
pub async fn send_now(http: &reqwest::Client, server: &Server, device: &str) -> Result<String> {
  let session = path("session.log").ok_or_else(|| anyhow!("журнал не запущен"))?;
  let mut body = std::fs::read(&session).map_err(|e| anyhow!("журнал не прочитался: {e}"))?;
  crate::actions::append(&mut body, &crate::actions::snapshot());
  let caption = format!("📤 Журнал из «О приложении» Sonar {} · {}\nустройство {device}", env!("CARGO_PKG_VERSION"), os_line());
  let name = format!("sonar-{}-{}.log", env!("CARGO_PKG_VERSION"), crate::store::now_ms());
  match send_server(http, server, &caption, &name, &body, device).await {
    Ok(Some(code)) => {
      crate::actions::clear();
      Ok(code)
    }
    Ok(None) => {
      write("WARN", "журнал: сервер Sonar не прислал код");
      Err(anyhow!("сервер не прислал код"))
    }
    Err(e) => {
      write("WARN", &format!("журнал: сервер Sonar не принял — {e:#}"));
      Err(e)
    }
  }
}

/// Лог — в «Загрузки» (или в папку журнала): его останется переслать вручную.
fn save_report(caption: &str, name: &str, body: &[u8]) -> Result<Sent> {
  let dir = std::env::var_os(if cfg!(target_os = "macos") { "HOME" } else { "USERPROFILE" }).map(|h| PathBuf::from(h).join("Downloads")).filter(|d| d.is_dir());
  let dir = dir.or_else(|| DIR.get().cloned()).ok_or_else(|| anyhow!("некуда сохранить"))?;
  let out = dir.join(name);
  std::fs::write(&out, [caption.as_bytes(), b"\n\n", body].concat())?;
  dismiss();
  Ok(Sent::Saved { path: out.to_string_lossy().into_owned() })
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn secrets_in_log_lines_are_masked() {
    let url = "error sending request for url (https://api-v2.soundcloud.com/tracks?ids=1&client_id=AbCdEf0123456789xyz&limit=5)";
    assert_eq!(mask(url), "error sending request for url (https://api-v2.soundcloud.com/tracks?ids=1&client_id=***&limit=5)");
    assert_eq!(mask("oauth_token=2-290000-11111-zzzzzzzz ок"), "oauth_token=*** ок");
    assert_eq!(mask("Authorization: OAuth y0_AgAAAAAbcdefgh123"), "Authorization: OAuth ***");
    assert_eq!(mask("токен y0_AgAAAAAbcdefgh123, дальше"), "токен y0_***, дальше");
    assert_eq!(mask("Bearer abcdefgh12345678"), "Bearer ***");
    // обычный текст и короткие значения не трогаем
    for plain in ["OAuth вход не удался", "OAuth authorization failed", "token=None", "сеть: таймаут", "PANIC боль (src/x.rs:1)", ""] {
      assert_eq!(mask(plain), plain);
    }
  }

  #[test]
  fn server_body_has_caption_name_log_platform_version_and_device() {
    let b = server_body("Sonar 0.3 · сбой", "sonar.log", "PANIC боль".as_bytes(), "dev-1");
    assert_eq!(
      b,
      serde_json::json!({
        "caption": "Sonar 0.3 · сбой",
        "name": "sonar.log",
        "log": "PANIC боль",
        "platform": crate::desktop::PLATFORM,
        "version": env!("CARGO_PKG_VERSION"),
        "device_id": "dev-1",
      })
    );
  }

  #[test]
  fn updater_network_failure_is_not_an_error() {
    assert!(is_network_blip("[tauri_plugin_updater::updater] failed to check for updates: error sending request for url (https://try-sonar.ru/api/updates/windows/release.json)"));
    assert!(!is_network_blip("[tauri_plugin_updater::updater] signature verification failed"));
    assert!(!is_network_blip("[sonar_lib::sync] error sending request for url"));
  }

  #[test]
  fn log_code_is_read_from_the_server_reply() {
    let ok = serde_json::json!({"code": "SN-7K4QX", "expires_at": 1_800_000_000_000_i64});
    assert_eq!(parse_code(&ok).as_deref(), Some("SN-7K4QX"));
    assert_eq!(parse_code(&serde_json::json!({"code": " SN-7K4QX "})).as_deref(), Some("SN-7K4QX"));
    for bad in [serde_json::json!({}), serde_json::json!({"code": ""}), serde_json::json!({"code": 5}), serde_json::Value::Null] {
      assert_eq!(parse_code(&bad), None, "{bad}");
    }
  }

  #[test]
  fn long_log_is_cut_to_its_tail_from_a_line_start() {
    let text = (0..1000).map(|i| format!("строка {i}")).collect::<Vec<_>>().join("\n");
    let tail = log_tail(text.as_bytes(), 200);
    assert!(tail.len() <= 200 && tail.ends_with("строка 999"), "конец журнала на месте");
    assert!(tail.starts_with("строка "), "обрезано по началу строки: {tail:?}");
    assert_eq!(log_tail(b"short", 200), "short");
    assert_eq!(log_tail(format!("{}\n", "a".repeat(300)).as_bytes(), 100).len(), 100, "одна длинная строка — не пусто");
    // обрезка не рвёт букву посреди байтов
    assert!(log_tail("я".repeat(300).as_bytes(), 101).chars().all(|c| c == 'я'));
  }

  #[test]
  fn caption_has_version_style_and_queue() {
    let p = Pending { crashed: true, errors: 2, last: "PANIC x".into() };
    let ctx = Context { style: Some("classic".into()), queue: Some(412) };
    let c = caption(&p, "dev1", &ctx);
    assert!(c.contains(env!("CARGO_PKG_VERSION")));
    assert!(c.contains("стиль classic · очередь 412"));
    assert!(c.contains("устройство dev1"));
    let blank = caption(&p, "dev1", &Context { style: Some("x".repeat(500)), queue: None });
    assert!(blank.contains(&format!("стиль {} · очередь ?", "x".repeat(STYLE_MAX))));
  }

  #[test]
  fn summary_counts_errors_and_panics() {
    let log = "12:00:00.000 INFO  Sonar 0.1.1\n12:00:01.000 WARN  [ui] медленно\n12:00:02.000 ERROR [ui] TypeError: x is undefined\n12:00:03.000 PANIC called `unwrap()` on None (src/a.rs:1)\n      stack";
    let p = summarize(log);
    assert!(p.crashed);
    assert_eq!(p.errors, 2);
    assert!(p.last.starts_with("PANIC called"), "{}", p.last);
    let calm = summarize("12:00:00.000 INFO  Sonar\n12:00:01.000 WARN  [x] y");
    assert_eq!(calm, Pending { crashed: false, errors: 0, last: String::new() });
  }

  #[test]
  fn resize_observer_noise_is_not_an_error() {
    let log = "12:00:00.000 INFO  Sonar\n12:00:01.000 ERROR [ui] ResizeObserver loop completed with undelivered notifications. @ :0\n12:00:02.000 ERROR [ui] ResizeObserver loop limit exceeded";
    assert_eq!(summarize(log).errors, 0);
    assert!(is_benign("ResizeObserver loop completed with undelivered notifications."));
    assert!(!is_benign("TypeError: x is undefined"));
  }

  #[test]
  fn info_stops_at_half_of_the_log_but_errors_keep_fitting() {
    assert!(allowed("INFO", 0));
    assert!(allowed("INFO", MAX_LOG / 2));
    assert!(!allowed("INFO", MAX_LOG / 2 + 1));
    assert!(!allowed("INFO", MAX_LOG));
    for level in ["ERROR", "WARN", "PANIC"] {
      assert!(allowed(level, MAX_LOG / 2 + 1), "{level} после половины журнала");
      assert!(allowed(level, MAX_LOG));
      assert!(!allowed(level, MAX_LOG + 1), "{level} за полным лимитом");
    }
  }

  #[test]
  fn blend_info_lines_are_not_errors() {
    // уровень INFO из журнала сведения: ни слово ERROR / PANIC в названии трека, ни сам журнал плашку не вызывают
    let log = "12:00:00.000 INFO  Sonar\n12:00:01.000 INFO  [ui] BLEND TRANSITION_FAILED id=t1-ab12 +900 op=0 active=A→A decks=1 | A: \"Song ERROR Remix\" — PANIC state=playing | B: state=none | reason=отмена\n12:00:02.000 INFO  [ui] BLEND TRANSITION_STARTED id=t2-cd34 +0 op=0";
    assert_eq!(summarize(log), Pending { crashed: false, errors: 0, last: String::new() });
    let real = format!("{log}\n12:00:03.000 ERROR [ui] TypeError: x");
    assert_eq!(summarize(&real).errors, 1);
  }
}
