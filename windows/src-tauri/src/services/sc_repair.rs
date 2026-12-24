//! SoundCloud ответил 401/403 на своих ключах (docs/POLISH_PROMPT.md п. 8). Ключи при входе — это
//! публичный client_id с soundcloud.com и cookie `oauth_token`; SoundCloud время от времени меняет
//! публичный client_id, и старый начинает отвечать 401. Порядок починки:
//! 1. взять публичный client_id заново и повторить запрос — помогло, сохраняем новый id;
//! 2. не помогло — тихо обновить вход: скрытое окно soundcloud.com с той же папкой WebView, где
//!    живёт вход, отдаёт свежий `oauth_token` (`login::soundcloud_silent`);
//! 3. не помогло — взять вход с сервера Sonar (`GET /services/credentials`, IOS_COMPACT Э9): там вход другого
//!    устройства (iPhone входил сам), он может быть свежим;
//! 4. и это не помогло — запрос отклонён. Плашка «Войди в SoundCloud заново» (событие `soundcloud:relogin`) —
//!    только когда токен отклонён так на двух разных запросах подряд (PACK_3 §2.4): один отказ бывает
//!    случайным, а плашка зря пугает.
//! Каждый шаг — строка в журнале сбоев, без значений ключей. **Порядок менять в обоих местах** (iPhone —
//! `Core/Providers/SoundCloudRepair.swift`).

use crate::providers::soundcloud::Creds;
use anyhow::{anyhow, Result};
use std::future::Future;
use std::time::{Duration, Instant};

/// Что обновили — для строки журнала.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Fix {
  ClientId,
  Token,
  Server,
}

impl Fix {
  pub fn journal(self) -> &'static str {
    match self {
      Fix::ClientId => "SoundCloud: 401 — взял новый публичный client_id, запрос прошёл",
      Fix::Token => "SoundCloud: 401 — вход обновлён тихо (новый oauth_token), запрос прошёл",
      Fix::Server => "SoundCloud: 401 — взял вход с сервера, запрос прошёл",
    }
  }
}

pub const JOURNAL_RELOGIN: &str = "SoundCloud: 401 — ни новый client_id, ни тихий вход, ни вход с сервера не помогли, нужен вход заново";
/// Как прошёл тихий вход и шаг сервера — строками в журнал (как iPhone `SilentNote`).
pub const NOTE_NO_COOKIE: &str = "SoundCloud: тихий вход — cookie нет";
pub const NOTE_DEVICE_CHECK: &str = "SoundCloud: тихий вход — SoundCloud просит проверку устройства";
pub const NOTE_WINDOW_FAILED: &str = "SoundCloud: тихий вход — скрытое окно не открылось";
pub const NOTE_SAME_COOKIE: &str = "SoundCloud: тихий вход — cookie та же";
pub const NOTE_NEW_COOKIE_401: &str = "SoundCloud: тихий вход — новая cookie, но 401";
pub const NOTE_SERVER_NONE: &str = "SoundCloud: на сервере другого входа нет";
pub const NOTE_SERVER_401: &str = "SoundCloud: вход с сервера тоже отвечает 401";
/// Первый отказ токена: плашку ещё не показываем.
pub const NOTE_FIRST_STRIKE: &str = "SoundCloud: 401 — токен отклонён, плашку покажу, если откажет и следующий запрос";

/// Чем кончился тихий вход (`login::soundcloud_silent`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Silent {
  /// Новый `oauth_token`, не тот, что отклонили.
  Fresh(String),
  /// На сайте та же cookie, что отклонили.
  Same,
  /// Cookie входа нет вовсе (вход в окне потерян).
  NoCookie,
  /// SoundCloud показал «Проверку устройства» (антибот) — в скрытом окне её не пройти.
  DeviceCheck,
  /// Скрытое окно не открылось.
  WindowFailed,
}

impl Silent {
  fn note(&self) -> Option<&'static str> {
    match self {
      Silent::Fresh(_) => None,
      Silent::Same => Some(NOTE_SAME_COOKIE),
      Silent::NoCookie => Some(NOTE_NO_COOKIE),
      Silent::DeviceCheck => Some(NOTE_DEVICE_CHECK),
      Silent::WindowFailed => Some(NOTE_WINDOW_FAILED),
    }
  }
}

/// Сколько отказов токена подряд (на разных запросах) нужно для плашки.
pub const STRIKES_TO_PLAQUE: u8 = 2;

/// Отказы ближе этого к прошлому — та же пачка запросов (страница исполнителя шлёт четыре разом): вторым отказом
/// не считаются и починку заново не зовут.
pub const BURST: Duration = Duration::from_secs(30);

/// Отказы токена: сколько подряд и когда был последний.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct Strikes {
  pub count: u8,
  pub last: Option<Instant>,
}

impl Strikes {
  /// Этот 401 — из той же пачки, что прошлый отказ.
  pub fn in_burst(&self, now: Instant) -> bool {
    self.last.is_some_and(|t| now.saturating_duration_since(t) < BURST)
  }

  /// Ещё один отказ. Сброс — `Strikes::default()` (любой прошедший запрос).
  pub fn refused(self, now: Instant) -> Self {
    Strikes { count: self.count.saturating_add(1), last: Some(now) }
  }

  /// Пора ли показать плашку «Войди заново».
  pub fn plaque_due(&self) -> bool {
    self.count >= STRIKES_TO_PLAQUE
  }
}

/// Текст ошибки, когда починить не вышло.
pub fn relogin_error() -> anyhow::Error {
  anyhow!("SoundCloud: вход устарел — войди в SoundCloud заново")
}

/// Первый отказ (или та же пачка): плашки нет — и текст не зовёт перезаходить.
pub fn retry_error() -> anyhow::Error {
  anyhow!("SoundCloud не ответил — попробуй ещё раз")
}

pub struct Repaired<T> {
  pub result: Result<T>,
  /// Новые ключи, которые сработали, — сохранить.
  pub save: Option<(Creds, Fix)>,
  /// Починить не вышло — токен отклонён (плашка — по `plaque_due`).
  pub relogin: bool,
  /// Строки журнала по шагам.
  pub notes: Vec<&'static str>,
}

/// Ключи сработали, если ответ — не 401/403 (404 и прочее — уже не про ключи).
fn passed<T>(r: &Result<T>) -> bool {
  r.is_ok()
}

/// Починка после 401/403 на ключах `old`. `call` — сам запрос; `fresh_id` — публичный client_id
/// с сайта; `relogin` — тихий вход (`Silent`); `server` — вход SoundCloud с сервера Sonar.
pub async fn repair<T, F, Fut, I, IFut, R, RFut, S, SFut>(
  old: &Creds,
  err: anyhow::Error,
  call: &F,
  fresh_id: I,
  relogin: R,
  server: S,
) -> Repaired<T>
where
  F: Fn(Creds) -> Fut,
  Fut: Future<Output = Result<T>>,
  I: FnOnce() -> IFut,
  IFut: Future<Output = Result<String>>,
  R: FnOnce() -> RFut,
  RFut: Future<Output = Silent>,
  S: FnOnce() -> SFut,
  SFut: Future<Output = Result<Option<Creds>>>,
{
  let mut notes = Vec::new();
  let id = match fresh_id().await {
    Ok(id) => id,
    Err(e) => return Repaired { result: Err(e), save: None, relogin: false, notes },
  };
  if id != old.client_id {
    let creds = Creds { client_id: id.clone(), oauth_token: old.oauth_token.clone() };
    let r = call(creds.clone()).await;
    if passed(&r) {
      return Repaired { result: r, save: Some((creds, Fix::ClientId)), relogin: false, notes };
    }
    if matches!(&r, Err(e) if !super::is_auth_error(e)) { return Repaired { result: r, save: None, relogin: false, notes }; }
  }
  let Some(old_token) = old.oauth_token.clone() else {
    // без токена входить нечем — ошибка как есть
    return Repaired { result: Err(err), save: None, relogin: false, notes };
  };
  let mut tried = vec![old_token.clone()];
  let silent = match relogin().await {
    Silent::Fresh(t) if t.is_empty() => Silent::NoCookie,
    Silent::Fresh(t) if t == old_token => Silent::Same,
    other => other,
  };
  if let Silent::Fresh(token) = silent {
    tried.push(token.clone());
    let creds = Creds { client_id: id.clone(), oauth_token: Some(token) };
    let r = call(creds.clone()).await;
    if passed(&r) {
      return Repaired { result: r, save: Some((creds, Fix::Token)), relogin: false, notes };
    }
    if matches!(&r, Err(e) if !super::is_auth_error(e)) { return Repaired { result: r, save: None, relogin: false, notes }; }
    notes.push(NOTE_NEW_COOKIE_401);
  } else if let Some(note) = silent.note() {
    notes.push(note);
  }
  let remote = match server().await {
    Ok(remote) => remote,
    Err(e) => return Repaired { result: Err(e), save: None, relogin: false, notes },
  };
  let remote = remote.and_then(|c| c.oauth_token.clone().filter(|t| !t.is_empty() && !tried.contains(t)).map(|t| (c.client_id, t)));
  match remote {
    Some((remote_id, token)) => {
      // client_id — свежий, если он у нас есть; иначе тот, что пришёл с сервера
      let client_id = if id != old.client_id || remote_id.is_empty() { id } else { remote_id };
      let creds = Creds { client_id, oauth_token: Some(token) };
      let r = call(creds.clone()).await;
      if passed(&r) {
        return Repaired { result: r, save: Some((creds, Fix::Server)), relogin: false, notes };
      }
      if matches!(&r, Err(e) if !super::is_auth_error(e)) { return Repaired { result: r, save: None, relogin: false, notes }; }
      notes.push(NOTE_SERVER_401);
    }
    None => notes.push(NOTE_SERVER_NONE),
  }
  Repaired { result: Err(relogin_error()), save: None, relogin: true, notes }
}

#[cfg(test)]
mod tests {
  use super::*;
  use std::sync::Mutex;

  fn creds(id: &str, token: Option<&str>) -> Creds {
    Creds { client_id: id.into(), oauth_token: token.map(Into::into) }
  }

  fn unauthorized() -> anyhow::Error {
    anyhow!("SoundCloud: HTTP 401")
  }

  /// Запрос проходит только с этими id и токеном; все попытки записываются.
  fn server<'a>(ok_id: &'static str, ok_token: &'static str, seen: &'a Mutex<Vec<String>>) -> impl Fn(Creds) -> std::future::Ready<Result<u32>> + 'a {
    move |c: Creds| {
      let token = c.oauth_token.clone().unwrap_or_default();
      seen.lock().unwrap().push(format!("{}/{token}", c.client_id));
      std::future::ready(if c.client_id == ok_id && token == ok_token { Ok(7) } else { Err(unauthorized()) })
    }
  }

  #[tokio::test]
  async fn server_unreachable_does_not_mark_account_stale() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "y", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call,
      || async { Ok("old".into()) }, || async { Silent::WindowFailed },
      || async { Err(anyhow!("server unavailable")) }).await;
    assert!(!r.relogin && r.save.is_none());
    assert!(r.result.unwrap_err().to_string().contains("server unavailable"));
  }

  #[tokio::test]
  async fn transient_account_check_is_not_success_or_rejection() {
    for code in [429, 500, 503] {
      let call = |_: Creds| std::future::ready(Err::<u32,_>(anyhow!("HTTP {code}")));
      let r = repair(&creds("old", Some("tok")), unauthorized(), &call,
        || async { Ok("new".into()) }, || async { panic!("no silent repair after inconclusive check") },
        || async { Ok(None) }).await;
      assert!(!r.relogin && r.save.is_none());
    }
  }

  #[tokio::test]
  async fn new_client_id_is_enough() {
    let seen = Mutex::new(vec![]);
    let call = server("new", "tok", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("new".to_string()) }, || async {
      panic!("тихий вход не нужен")
    }, || async { Ok(None) })
    .await;
    assert_eq!(r.result.unwrap(), 7);
    assert_eq!(r.save.map(|(c, f)| (c.client_id, f)), Some(("new".into(), Fix::ClientId)));
    assert!(!r.relogin);
    assert_eq!(*seen.lock().unwrap(), ["new/tok"]);
  }

  #[tokio::test]
  async fn falls_back_to_silent_relogin_with_new_id() {
    let seen = Mutex::new(vec![]);
    let call = server("new", "fresh", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("new".to_string()) }, || async { Silent::Fresh("fresh".to_string()) }, || async { Ok(None) })
    .await;
    assert_eq!(r.result.unwrap(), 7);
    let (c, fix) = r.save.unwrap();
    assert_eq!((c.client_id.as_str(), c.oauth_token.as_deref(), fix), ("new", Some("fresh"), Fix::Token));
    assert_eq!(*seen.lock().unwrap(), ["new/tok", "new/fresh"]);
  }

  #[tokio::test]
  async fn same_id_on_site_goes_straight_to_relogin() {
    let seen = Mutex::new(vec![]);
    let call = server("old", "fresh", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::Fresh("fresh".to_string()) }, || async { Ok(None) })
    .await;
    assert!(r.result.is_ok());
    assert_eq!(*seen.lock().unwrap(), ["old/fresh"]);
  }

  #[tokio::test]
  async fn nothing_helps_asks_to_log_in_again() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "y", &seen);
    // тихий вход вернул тот же токен — повторять нечего
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("new".to_string()) }, || async { Silent::Fresh("tok".to_string()) }, || async { Ok(None) })
    .await;
    assert!(r.relogin && r.save.is_none());
    assert!(r.result.unwrap_err().to_string().contains("войди в SoundCloud заново"));
    assert_eq!(*seen.lock().unwrap(), ["new/tok"]);
  }

  #[tokio::test]
  async fn site_unreachable_and_no_token_keeps_original_error() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "y", &seen);
    let r = repair(&creds("own", None), unauthorized(), &call, || async { Err(anyhow!("нет сети")) }, || async {
      panic!("без токена входить нечем")
    }, || async { Ok(None) })
    .await;
    assert!(!r.relogin && r.save.is_none());
    assert!(r.result.unwrap_err().to_string().contains("нет сети"));
    assert!(seen.lock().unwrap().is_empty());
  }

  #[tokio::test]
  async fn other_error_with_new_id_does_not_save_or_relogin() {
    // 404 на проверке аккаунта не подтверждает работоспособность ключа
    let call = |c: Creds| std::future::ready(if c.client_id == "new" { Err::<u32, _>(anyhow!("SoundCloud: HTTP 404")) } else { Err(unauthorized()) });
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("new".to_string()) }, || async { Silent::NoCookie }, || async { Ok(None) }).await;
    assert!(r.result.unwrap_err().to_string().contains("404"));
    assert!(r.save.is_none() && !r.relogin);
  }

  #[test]
  fn journal_lines_carry_no_values() {
    for line in [Fix::ClientId.journal(), Fix::Token.journal(), JOURNAL_RELOGIN] {
      assert!(line.starts_with("SoundCloud: 401"));
    }
  }

  #[tokio::test]
  async fn server_login_goes_before_plaque() {
    let seen = Mutex::new(vec![]);
    let call = server("old", "pc", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::Fresh("tok".to_string()) }, || async { Ok(Some(creds("old", Some("pc")))) })
    .await;
    assert_eq!(r.result.unwrap(), 7);
    assert_eq!(r.save.map(|(c, f)| (c.oauth_token, f)), Some((Some("pc".into()), Fix::Server)));
    assert!(!r.relogin);
    assert_eq!(r.notes, [NOTE_SAME_COOKIE]);
  }

  #[tokio::test]
  async fn plaque_only_after_server_too() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "never", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::Fresh("fresh".to_string()) }, || async { Ok(Some(creds("old", Some("pc")))) })
    .await;
    assert!(r.relogin);
    assert_eq!(*seen.lock().unwrap(), ["old/fresh", "old/pc"]);
    assert_eq!(r.notes, [NOTE_NEW_COOKIE_401, NOTE_SERVER_401]);
  }

  #[tokio::test]
  async fn same_token_from_server_is_not_retried() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "never", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::NoCookie }, || async {
      Ok(Some(creds("old", Some("tok"))))
    })
    .await;
    assert!(r.relogin);
    assert!(seen.lock().unwrap().is_empty());
    assert_eq!(r.notes, [NOTE_NO_COOKIE, NOTE_SERVER_NONE]);
  }

  #[tokio::test]
  async fn device_check_is_logged_honestly() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "never", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::DeviceCheck }, || async { Ok(None) }).await;
    assert!(r.relogin);
    assert_eq!(r.notes, [NOTE_DEVICE_CHECK, NOTE_SERVER_NONE]);
  }

  #[tokio::test]
  async fn window_failure_is_not_called_missing_cookie() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "never", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::WindowFailed }, || async { Ok(None) }).await;
    assert_eq!(r.notes, [NOTE_WINDOW_FAILED, NOTE_SERVER_NONE]);
  }

  #[tokio::test]
  async fn same_cookie_reported_as_same() {
    let seen = Mutex::new(vec![]);
    let call = server("x", "never", &seen);
    let r = repair(&creds("old", Some("tok")), unauthorized(), &call, || async { Ok("old".to_string()) }, || async { Silent::Same }, || async { Ok(None) }).await;
    assert_eq!(r.notes, [NOTE_SAME_COOKIE, NOTE_SERVER_NONE]);
    assert!(seen.lock().unwrap().is_empty());
  }

  #[test]
  fn plaque_only_on_second_refusal_in_a_row() {
    let t0 = Instant::now();
    let first = Strikes::default().refused(t0);
    assert!(!first.plaque_due());
    // остальные запросы той же страницы — та же пачка, вторым отказом не считаются
    assert!(first.in_burst(t0 + Duration::from_secs(1)));
    assert!(first.in_burst(t0 + Duration::from_secs(29)));
    // следующий запрос позже — уже второй отказ
    let later = t0 + BURST;
    assert!(!first.in_burst(later));
    let second = first.refused(later);
    assert!(second.plaque_due());
    // между отказами прошёл запрос — счёт с нуля
    let reset = Strikes::default();
    assert!(!reset.in_burst(later));
    assert!(!reset.refused(later).plaque_due());
    assert_eq!(Strikes { count: u8::MAX, last: None }.refused(later).count, u8::MAX);
  }

  #[test]
  fn silent_notes_carry_no_values() {
    for s in [Silent::Same, Silent::NoCookie, Silent::DeviceCheck, Silent::WindowFailed] {
      assert!(s.note().unwrap().starts_with("SoundCloud: тихий вход"));
    }
    assert_eq!(Silent::Fresh("secret".into()).note(), None);
  }
}
