//! Аккаунт Sonar на ПК (API.md §1, SERVER_PROMPT этап 2): вход, регистрация, Telegram, быстрая ссылка,
//! профиль, пароль, устройства.
//!
//! Сессия — только в keyring (`sonar_session`, её же берёт синк `sync.rs`), последний `User` — рядом
//! (`sonar_user`, чтобы экран не мигал до ответа `/me`). Токен во фронт не отдаётся. Адрес API —
//! настройка устройства `sync.server`, без неё — [`DEFAULT_API`] (не зашит намертво: можно сменить).

use std::sync::Mutex;
use std::time::Duration;

use serde::{Deserialize,Serialize};
use sha2::{Digest,Sha256};
use serde_json::{json, Value};
use tauri::State;

use crate::commands::Db;
use crate::services::Core;
use crate::settings_profile::PROFILE_REVIEWS;
use crate::settings_profile_v2_scope::Owner as ProfileOwner;
use crate::store::Store;

pub const DEFAULT_API: &str = "https://try-sonar.ru/api";
const SESSION: &str = "sonar_session";
const USER: &str = "sonar_user";
const PROFILE_OWNER: &str = "sonar_profile_owner";
const TIMEOUT: Duration = Duration::from_secs(15);

type Res<T> = Result<T, String>;

/// Ошибка сервера — `{"error": {"code", "message"}}`; во фронт уходит текст, `signed_out` — когда сессии больше нет, а
/// `banned:{"until":мс|null,"reason":"…"|null}` — когда аккаунт заблокирован (`403 account_banned`, API.md §1).
#[derive(Debug, PartialEq)]
pub struct ApiError {
  pub status: u16,
  pub code: String,
  pub message: String,
  /// Только у `account_banned`: до какого момента (мс), `None` — навсегда.
  pub until: Option<i64>,
  pub reason: Option<String>,
}

/// Префикс ошибки «аккаунт заблокирован» для фронта (`lib/account-ban.ts`).
pub const BANNED_PREFIX: &str = "banned:";

impl ApiError {
  fn is_banned(&self) -> bool {
    is_banned(self.status, &self.code)
  }

  fn to_front(&self) -> String {
    if is_unauthorized(self.status, &self.code) {
      return "signed_out".into();
    }
    if self.is_banned() {
      return format!("{BANNED_PREFIX}{}", json!({ "until": self.until, "reason": self.reason }));
    }
    self.message.clone()
  }
}

/// Сессия кончилась по воле сервера: отозвана или аккаунт заблокирован (текст из [`ApiError::to_front`]).
pub fn session_ended(err: &str) -> bool {
  err == "signed_out" || err.starts_with(BANNED_PREFIX)
}

/// Окну: сессии больше нет (`account-ended`, текст — как у ошибки). Зовёт фон, который не ходит через [`call`] сам.
///
/// `signed_out` шлём, только если локально сессии и правда нет ([`Local::Missing`]): её стёр сервер (настоящий 401), и
/// нового входа с тех пор не было. Сбой чтения keyring и опоздавшее событие после нового входа окно не выкидывают.
pub fn notify_ended(app: &tauri::AppHandle, err: &str) {
  use tauri::Emitter;
  if should_notify_ended(err, local_session) {
    log::warn!("аккаунт: окно выходит из Sonar ({})", if err == "signed_out" { "сессии нет" } else { "аккаунт заблокирован" });
    let _ = app.emit("account-ended", err.to_owned());
  }
}

/// Слать ли окну `account-ended`. Бан — всегда; `signed_out` — только когда локальной сессии нет (состояние читается
/// лениво: для бана и прочих ошибок keyring не трогаем).
fn should_notify_ended(err: &str, local: impl FnOnce() -> Local) -> bool {
  if !session_ended(err) {
    return false;
  }
  err != "signed_out" || matches!(local(), Local::Missing)
}

/// Итог проверки Яндекса с этого устройства: (дошёл ли запрос, пояснение). `status` — HTTP-код, `None` — ответа не было.
pub fn yandex_verdict(status: Option<u16>, timeout: bool) -> (bool, String) {
  match status {
    Some(code) if (200..300).contains(&code) => (true, String::new()),
    Some(code) => (false, format!("HTTP {code}")),
    None if timeout => (false, "не ответил за 5 с".into()),
    None => (false, "нет соединения".into()),
  }
}

/// Сообщить серверу, доступен ли Яндекс с этого устройства (API.md §9 `POST /status/report`). С серверов Velt Яндекс
/// отвечает 451, а музыку играет само устройство со своего IP, поэтому судим по устройствам. Молча: не вошли, офлайн,
/// нет сети — просто нет отчёта.
pub async fn report_yandex(core: &Core, db: &Mutex<Store>) {
  if crate::offline::is_on() || token().is_none() {
    return;
  }
  let started = std::time::Instant::now();
  let reply = core
    .http()
    .get("https://api.music.yandex.net/search")
    .query(&[("text", "sonar"), ("type", "track"), ("page", "0")])
    .timeout(Duration::from_secs(5))
    .send()
    .await;
  let ms = started.elapsed().as_millis() as i64;
  let (ok, note) = match &reply {
    Ok(r) => yandex_verdict(Some(r.status().as_u16()), false),
    Err(e) => yandex_verdict(None, e.is_timeout()),
  };
  let body = json!({ "service": "yandex", "ok": ok, "ms": ms, "note": note });
  let _ = call(core, db, reqwest::Method::POST, "status/report", Some(body), true).await;
}

/// Живая ли сессия: один `GET /me`. Сервер ответил «заблокирован» или «сессии нет» — сессия забыта локально, окну
/// ушло `account-ended`. Без сети и прочие ошибки — молча (фоновый обмен просто повторится).
pub async fn probe(app: &tauri::AppHandle) {
  use tauri::Manager;
  let (Some(core), Some(db)) = (app.try_state::<std::sync::Arc<Core>>(), app.try_state::<Db>()) else { return };
  if let Err(e) = call(&core, &db.0, reqwest::Method::GET, "me", None, true).await {
    notify_ended(app, &e);
  }
}

const SONAR_TRANSPORT: &str = "Не удалось связаться с сервером Sonar. Проверь подключение к интернету или попробуй другую сеть.";
const SONAR_ROUTE_RU: &str = "Проверочный сайт доступен, но с Sonar связи нет. Попробуй другую сеть или VPN. Если VPN уже включен, проверь, не направляет ли он домены .ru напрямую.";
const SONAR_ROUTE: &str = "Проверочный сайт доступен, но с Sonar связи нет. Попробуй другую сеть или проверь настройки VPN.";
const SONAR_TLS: &str = "Не удалось проверить сертификат сервера Sonar. Проверь дату и время на устройстве.";
pub(crate) const SONAR_SERVER_ERROR: &str = "Сервер Sonar ответил с ошибкой. Попробуй позже.";
const SONAR_REQUEST_FAILED: &str = "Не удалось выполнить запрос к Sonar. Попробуй еще раз.";

/// Разбор тела ошибки; не JSON (прокси хостера, 502) — общий текст по коду.
pub fn parse_error(status: u16, body: &str) -> ApiError {
  let v: Value = serde_json::from_str(body).unwrap_or(Value::Null);
  let e = &v["error"];
  let fallback = match status {
    429 => "Слишком много попыток — подожди немного",
    500..=599 => SONAR_SERVER_ERROR,
    _ => "Сервер Sonar ответил ошибкой",
  };
  ApiError {
    status,
    code: e["code"].as_str().unwrap_or("error").to_owned(),
    message: e["message"].as_str().unwrap_or(fallback).to_owned(),
    until: e["until"].as_i64(),
    reason: e["reason"].as_str().map(str::to_owned),
  }
}

/// Адрес API: `sync.server` (свой сервер для проверки) или основной.
pub fn base(db: &Mutex<Store>) -> String {
  let custom = db.lock().unwrap().setting("sync.server").ok().flatten();
  match custom.as_ref().and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
    Some(s) => s.trim_end_matches('/').to_owned(),
    None => DEFAULT_API.to_owned(),
  }
}

/// «Windows 10 (Folzy)» / «Windows 11 (Folzy)» — по номеру сборки, имя ПК в скобках (API.md §1).
#[cfg(any(not(target_os = "macos"), test))]
pub fn device_name(build: u32, computer: &str) -> String {
  let os = if build >= 22000 { "Windows 11" } else { "Windows 10" };
  let pc = computer.trim();
  if pc.is_empty() { os.to_owned() } else { format!("{os} ({pc})") }
}

/// `device` из API.md §1. id — постоянный id установки из исходной базы.
pub fn device(db: &Mutex<Store>) -> Value {
  #[cfg(target_os = "macos")]
  let (name, os) = ("Mac".to_owned(), format!("macOS {}", crate::macos::system::os_major()));
  #[cfg(not(target_os = "macos"))]
  let (name, os) = {
    #[cfg(windows)]
    let build = windows_version::OsVersion::current().build;
    #[cfg(not(windows))]
    let build = 0;
    let computer = std::env::var("COMPUTERNAME").unwrap_or_default();
    (device_name(build, &computer), format!("{} (сборка {build})", if build >= 22000 { "Windows 11" } else { "Windows 10" }))
  };
  let id = db.lock().unwrap().installation_id().unwrap_or_else(|_| "pc".into());
  let version = env!("CARGO_PKG_VERSION");
  let build = if cfg!(target_os = "macos") { crate::build_info::build_number() }
              else { version.rsplit('.').next().and_then(|p| p.parse::<u64>().ok()) };
  json!({
    "id": id,
    "name": name,
    "platform": crate::desktop::PLATFORM,
    "os": os,
    "app_version": version,
    "build": build,
  })
}

/// Что известно о локальной сессии: токен есть, записи нет (вышли или не входили) или Windows её не отдал.
#[derive(Clone, PartialEq)]
enum Local {
  Present(String),
  Missing,
  Unreadable,
}

// Debug вручную: токен не должен попасть ни в журнал, ни в текст паники теста.
impl std::fmt::Debug for Local {
  fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
    match self {
      Local::Present(_) => f.write_str("Present(..)"),
      Local::Missing => f.write_str("Missing"),
      Local::Unreadable => f.write_str("Unreadable"),
    }
  }
}

/// Где лежит сессия: keyring в приложении, заглушка в тестах.
trait SessionStore {
  /// `Err` — сбой keyring, `Ok(None)` — записи нет.
  fn load(&self) -> Result<Option<String>, String>;
  fn delete(&self) -> Result<(), String>;
}

struct KeyringSession;

impl SessionStore for KeyringSession {
  fn load(&self) -> Result<Option<String>, String> {
    crate::secrets::load_checked::<String>(SESSION)
  }
  fn delete(&self) -> Result<(), String> {
    crate::secrets::delete(SESSION).map_err(|e| e.to_string())
  }
}

/// Попыток прочитать keyring, прежде чем считать его недоступным, и пауза между ними.
const READ_ATTEMPTS: usize = 3;
const READ_PAUSE: Duration = Duration::from_millis(50);
/// Сколько после сбоя не дёргать keyring заново: каждый запрос с повторами был бы долгим и шумным.
const UNREADABLE_MEMO: Duration = Duration::from_secs(5);
/// Запись в журнал о сбое keyring — не чаще раза в это время (как `note_unreachable`).
const WARN_EVERY: Duration = Duration::from_secs(60);

/// Прочитать состояние (`Err` у `load` — сбой keyring): до [`READ_ATTEMPTS`] попыток с паузой. Вместе с состоянием
/// отдаёт последнюю ошибку — для журнала.
fn read_local(mut load: impl FnMut() -> Result<Option<String>, String>, pause: Duration) -> (Local, Option<String>) {
  let mut last = None;
  for attempt in 1..=READ_ATTEMPTS {
    match load() {
      Ok(Some(t)) if !t.is_empty() => return (Local::Present(t), None),
      Ok(_) => return (Local::Missing, None),
      Err(e) => last = Some(e),
    }
    if attempt < READ_ATTEMPTS {
      std::thread::sleep(pause);
    }
  }
  (Local::Unreadable, last)
}

/// Пора ли писать в журнал: не раньше чем через `every` после прошлой записи.
fn warn_due(last: &mut Option<std::time::Instant>, now: std::time::Instant, every: Duration) -> bool {
  if last.is_some_and(|t| now.duration_since(t) < every) {
    return false;
  }
  *last = Some(now);
  true
}

fn warn_unreadable(e: &str) {
  static LAST: Mutex<Option<std::time::Instant>> = Mutex::new(None);
  let mut last = LAST.lock().unwrap_or_else(|p| p.into_inner());
  if warn_due(&mut last, std::time::Instant::now(), WARN_EVERY) {
    log::warn!("аккаунт: keyring не отдал сессию за {READ_ATTEMPTS} попытки, из аккаунта не выхожу: {e}");
  }
}

#[derive(Default)]
struct CacheState {
  token: Option<String>,
  /// Сессию стёрли (выход или настоящий 401), нового входа не было: keyring не перечитываем, это `Missing` — даже если
  /// удалить запись не вышло (иначе окно не узнало бы о настоящем 401, а при следующем чтении токен «воскрес» бы).
  revoked: bool,
  /// Растёт с каждым входом и выходом: чтение keyring, начатое до них, устарело и в кэш не попадает.
  generation: u64,
  /// До этого момента отвечаем `Unreadable`, не читая keyring.
  unreadable_until: Option<std::time::Instant>,
}

impl CacheState {
  fn known(&self) -> Option<Local> {
    match (&self.token, self.revoked) {
      (Some(t), _) => Some(Local::Present(t.clone())),
      (None, true) => Some(Local::Missing),
      (None, false) => None,
    }
  }
}

/// Токен сессии в памяти: Диспетчер учётных данных читался на каждый запрос, и один неудачный вызов (`None`) окно
/// принимало за «сессии нет» — Ctrl+R посреди музыки выкидывал на экран входа (жалоба владельца 2026-12-03).
/// Читаем keyring, пока не получим токен; дальше — только память, её меняют вход и выход. Замок держится только на
/// проверку и запись кэша: keyring читается и ждёт повторов вне замка.
struct SessionCache(Mutex<CacheState>);

static SESSION_CACHE: SessionCache = SessionCache(Mutex::new(CacheState { token: None, revoked: false, generation: 0, unreadable_until: None }));

impl SessionCache {
  fn state(&self) -> std::sync::MutexGuard<'_, CacheState> {
    self.0.lock().unwrap_or_else(|p| p.into_inner())
  }

  fn live_generation(&self, sent: &str) -> Option<u64> {
    let state = self.state();
    (!state.revoked && state.token.as_deref() == Some(sent)).then_some(state.generation)
  }

  /// Локальная сессия: из памяти, иначе из keyring. `Unreadable` в кэш не попадает — только запоминается на
  /// [`UNREADABLE_MEMO`], потом keyring перечитается.
  fn local(&self, store: &impl SessionStore, pause: Duration, now: std::time::Instant) -> Local {
    let generation = {
      let s = self.state();
      if let Some(known) = s.known() {
        return known;
      }
      if s.unreadable_until.is_some_and(|until| now < until) {
        return Local::Unreadable;
      }
      s.generation
    };
    let (local, error) = read_local(|| store.load(), pause);
    if let Some(e) = error {
      warn_unreadable(&e);
    }
    let mut s = self.state();
    if s.generation != generation {
      // пока читали, случился вход или выход — прочитанное устарело
      return s.known().unwrap_or(local);
    }
    match &local {
      Local::Present(t) => {
        s.token = Some(t.clone());
        s.unreadable_until = None;
      }
      Local::Unreadable => s.unreadable_until = Some(now + UNREADABLE_MEMO),
      Local::Missing => {}
    }
    local
  }

  /// Вошли: токен — в память.
  fn set(&self, token: &str) {
    let mut s = self.state();
    s.token = Some(token.to_owned());
    s.revoked = false;
    s.unreadable_until = None;
    s.generation += 1;
  }

  /// Выход. `sent` — токен, с которым ушёл запрос, получивший 401: выходим, только если сессия всё ещё та же (поздний
  /// 401 со старого токена после нового входа новую сессию не стирает). Замок держится, пока стирается keyring, —
  /// параллельный вход не потеряется. Ошибка удаления — в журнал, но сессия в памяти уже стёрта (`revoked`).
  fn forget_if(&self, store: &impl SessionStore, sent: Option<&str>) -> bool {
    let mut s = self.state();
    if let Some(sent) = sent {
      let current = match (&s.token, s.revoked) {
        (Some(t), _) => Some(t.clone()),
        (None, true) => None,
        (None, false) => store.load().ok().flatten().filter(|t| !t.is_empty()),
      };
      if current.as_deref() != Some(sent) {
        return false;
      }
    }
    if let Err(e) = store.delete() {
      log::warn!("аккаунт: не стёр сессию из keyring: {e}");
    }
    s.token = None;
    s.revoked = true;
    s.unreadable_until = None;
    s.generation += 1;
    true
  }
}

fn local_session() -> Local {
  SESSION_CACHE.local(&KeyringSession, READ_PAUSE, std::time::Instant::now())
}

/// Сверка уже открытого соединения не читает системное хранилище.
pub(crate) fn live_generation(sent: &str) -> Option<u64> {
  SESSION_CACHE.live_generation(sent)
}

pub(crate) fn token() -> Option<String> {
  match local_session() {
    Local::Present(t) => Some(t),
    Local::Missing | Local::Unreadable => None,
  }
}

/// Вход есть, но Windows сейчас не отдал его (`Unreadable`): для синка это не «не вошёл».
pub(crate) fn session_unreadable() -> bool {
  matches!(local_session(), Local::Unreadable)
}

/// Текст ошибки, если запрос с входом отправлять нельзя. `Missing` — `signed_out` (после настоящего 401 токен уже
/// стёрт); `Unreadable` — обычная ошибка, не выход: сессия цела, просто Windows её сейчас не отдал.
fn local_refusal(local: &Local) -> Option<&'static str> {
  match local {
    Local::Present(_) => None,
    Local::Missing => Some("signed_out"),
    Local::Unreadable => Some(UNREADABLE),
  }
}

#[cfg(target_os = "macos")]
pub(crate) const UNREADABLE: &str = "Связка ключей не вернула сохранённый вход Sonar — повтори через минуту";
#[cfg(not(target_os = "macos"))]
pub(crate) const UNREADABLE: &str = "Windows не отдал сохранённый вход Sonar — повтори через минуту";

/// Настоящий `401 unauthorized`: сессию отозвали. 401 HTML от прокси (код не `unauthorized`) и неверный пароль
/// (`bad_credentials`) — нет. Один предикат и для текста во фронт, и для стирания сессии.
pub(crate) fn is_unauthorized(status: u16, code: &str) -> bool {
  status == 401 && code == "unauthorized"
}

fn is_banned(status: u16, code: &str) -> bool {
  status == 403 && code == "account_banned"
}

/// Сервер закончил сессию: настоящий 401 или бан. 5xx, таймаут и прочее вход не стирают.
fn ends_session(status: u16, code: &str) -> bool {
  is_unauthorized(status, code) || is_banned(status, code)
}

/// Что делать с входом после ответа сервера на запрос с токеном `sent`.
#[derive(Debug, PartialEq)]
enum Verdict {
  /// Ответ не про сессию (или запрос без входа) — вход не трогаем.
  Keep,
  /// Сессия кончилась и стёрта локально.
  Erased,
  /// Поздний ответ на запрос со старым токеном, а уже вошли заново — новую сессию не трогаем.
  Superseded,
}

fn judge(cache: &SessionCache, store: &impl SessionStore, auth: bool, e: &ApiError, sent: Option<&str>) -> Verdict {
  if !auth || !ends_session(e.status, &e.code) {
    return Verdict::Keep;
  }
  if cache.forget_if(store, sent) { Verdict::Erased } else { Verdict::Superseded }
}

/// `signed_in` для окна: «не знаем» (`Unreadable`) считаем «вошли» — не выкидываем из-за сбоя keyring.
fn counts_as_signed_in(local: &Local) -> bool {
  !matches!(local, Local::Missing)
}

/// Доказательство локальной области настроек привязано к успешно вошедшей сессии, а не к
/// кэшу аватарки/имени. Формат существующего ключа SESSION не меняется.
#[derive(Serialize,Deserialize)]
struct ProfileOwnerBinding {
  namespace: String,
  id: String,
  fingerprint: [u8;32],
}

fn profile_owner_binding(namespace:&str, token:&str, user:&Value)->Option<ProfileOwnerBinding> {
  let id=user.get("id")?.as_str().filter(|s|!s.is_empty() && s.len()<=256 && !s.chars().any(char::is_control))?;
  Some(ProfileOwnerBinding { namespace:namespace.into(),id:id.into(),fingerprint:Sha256::digest(token.as_bytes()).into() })
}

fn resolve_profile_owner(namespace:&str, local:&Local, binding:Option<ProfileOwnerBinding>)->ProfileOwner {
  match local {
    Local::Missing => ProfileOwner::Guest,
    Local::Present(token) => match binding {
      Some(b) if b.namespace==namespace && <[u8;32]>::from(Sha256::digest(token.as_bytes()))==b.fingerprint && !b.id.is_empty() =>
        ProfileOwner::Account { namespace:b.namespace,id:b.id },
      _ => ProfileOwner::Unknown,
    }
    Local::Unreadable => ProfileOwner::Unknown,
  }
}

/// Старый кеш USER мог не обновиться из-за отказа записи при входе. Нельзя
/// показывать его под другой нативно привязанной областью или отдавать ее настройки.
fn matching_profile_user(owner:ProfileOwner,cached:Option<Value>)->(ProfileOwner,Option<Value>) {
  match &owner {
    ProfileOwner::Guest=>(owner,None),
    ProfileOwner::Account {id,..} if cached.as_ref().and_then(|v|v.get("id")).and_then(Value::as_str)==Some(id.as_str()) =>
      (owner,cached),
    _=>(ProfileOwner::Unknown,None),
  }
}

/// Проверка владельца совместного списка без сети. Область передает только удерживаемый нативный профиль.
pub(crate) fn owns_reviewed_list(scope: &str, username: &str) -> bool {
  let Ok([account, namespace, id]) = serde_json::from_str::<[String; 3]>(scope) else { return false };
  if account != "account" || username.is_empty() { return false; }
  let (_, cached) = matching_profile_user(ProfileOwner::Account { namespace, id }, crate::secrets::load(USER));
  cached.as_ref().and_then(|u| u["username"].as_str()) == Some(username)
}

/// Обычный writer меняет origin под PROFILE_REVIEWS. Даже A → B → A с тем же
/// сохраненным токеном делает ранее отправленный account response неактуальным.
pub(crate) fn profile_origin_changed() {
  let mut state=SESSION_CACHE.state();
  state.generation=state.generation.wrapping_add(1);
}

/// Non-secret generation used to revoke local playback capabilities on a profile switch.
pub(crate) fn playback_generation() -> u64 { SESSION_CACHE.state().generation }

struct ProfileAuthStamp { namespace:String,generation:u64 }
impl ProfileAuthStamp {
  fn matches(&self,namespace:&str,generation:u64)->bool {
    self.namespace==namespace && self.generation==generation
  }
  fn current(&self,db:&Mutex<Store>)->bool {
    self.matches(&base(db),SESSION_CACHE.state().generation)
  }
}

fn profile_auth_begin(db:&Mutex<Store>)->ProfileAuthStamp {
  PROFILE_REVIEWS.session_update(||(None,ProfileAuthStamp { namespace:base(db),generation:SESSION_CACHE.state().generation }))
}

fn remember_profile_owner(namespace:&str, token:&str, user:&Value)->ProfileOwner {
  let Some(binding)=profile_owner_binding(namespace,token,user) else { return ProfileOwner::Unknown };
  // Если Windows временно не принимает запись, нынешний ответ всё равно авторитетен для
  // процесса; на следующем запуске без совпадающей привязки будет Unknown, не чужой профиль.
  let _=crate::secrets::save(PROFILE_OWNER,&binding);
  ProfileOwner::Account { namespace:binding.namespace,id:binding.id }
}

fn library_tag(owner: &ProfileOwner) -> Option<String> {
  crate::sync::owner_tag(owner.store_key().ok().as_deref())
}

fn local_owner(namespace: &str, local: &Local) -> ProfileOwner {
  let binding = if matches!(local, Local::Present(_)) { crate::secrets::load(PROFILE_OWNER) } else { None };
  resolve_profile_owner(namespace, local, binding)
}

/// До выдачи настроек, кэша и очереди WebView. Имя пользователя из кэша не доказывает вход.
pub(crate) fn startup_library(store: Store) -> anyhow::Result<Store> {
  let db = Mutex::new(store);
  let owner = local_owner(&base(&db), &local_session());
  let mut store = db.into_inner().unwrap();
  store.select_library(library_tag(&owner).as_deref())?;
  Ok(store)
}

const LIBRARY_ERROR: &str = "Не удалось открыть медиатеку этого аккаунта";

fn signed_in(db:&Mutex<Store>, stamp:&ProfileAuthStamp, session:&str, user:&Value)->Res<()> {
  PROFILE_REVIEWS.session_update(||{
    if !stamp.current(db) { return (None,Err("Сессия сменилась — повтори".into())) }
    let Some(binding)=profile_owner_binding(&stamp.namespace,session,user) else { return (None,Err(LIBRARY_ERROR.into())) };
    let next=ProfileOwner::Account { namespace:binding.namespace, id:binding.id };
    let Some(tag)=library_tag(&next) else { return (None,Err(LIBRARY_ERROR.into())) };
    let installed=db.lock().unwrap().install_library(&tag, || {
      crate::secrets::save(SESSION,&session.to_owned()).map_err(|e| anyhow::anyhow!("{e}"))
    });
    if installed.is_err() { return (None,Err(LIBRARY_ERROR.into())) }
    if crate::secrets::load::<Value>(USER).as_ref().and_then(|v|v.get("id")) != user.get("id") {
      crate::actions::clear();
      crate::crashlog::dismiss();
    }
    SESSION_CACHE.set(session);
    crate::cred_sync::reset();
    let _=crate::secrets::save(USER,user);
    let owner=remember_profile_owner(&stamp.namespace,session,user);
    crate::live::wake();
    (Some(owner),Ok(()))
  })
}

fn accept_profile_user(db:&Mutex<Store>,stamp:&ProfileAuthStamp,user:Value)->Res<Value> {
  PROFILE_REVIEWS.observe(||{
    if !stamp.current(db) { return (None,Err("Сессия сменилась — повтори".into())) }
    let Local::Present(token)=local_session() else { return (None,Err("Сессия сменилась — повтори".into())) };
    let Some(binding)=profile_owner_binding(&stamp.namespace,&token,&user) else { return (None,Err(LIBRARY_ERROR.into())) };
    let next=ProfileOwner::Account { namespace:binding.namespace, id:binding.id };
    if db.lock().unwrap().select_or_isolate(library_tag(&next).as_deref()).is_err() {
      return (Some(ProfileOwner::Unknown),Err(LIBRARY_ERROR.into()))
    }
    let owner=remember_profile_owner(&stamp.namespace,&token,&user);
    let _=crate::secrets::save(USER,&user);
    (Some(owner),Ok(user))
  })
}

fn forget(db:&Mutex<Store>,stamp:&ProfileAuthStamp) {
  PROFILE_REVIEWS.session_update(||{
    if !stamp.current(db) || !SESSION_CACHE.forget_if(&KeyringSession,None) { return (None,()) }
    after_forget(db);
    (Some(ProfileOwner::Guest),())
  });
}

/// После локального выхода: последний `User`, обмен входами, живое соединение.
fn after_forget(db: &Mutex<Store>) {
  // снимки очереди — чужому следующему входу не отдаём; замок берётся на один DELETE и только при выходе
  if let Err(e) = db.lock().unwrap_or_else(|e| e.into_inner()).snapshot_clear(None) {
    log::warn!("аккаунт: снимки плеера при выходе не стёрлись: {e}");
  }
  if let Err(e) = db.lock().unwrap_or_else(|e| e.into_inner()).forget_wave_choices() {
    log::warn!("аккаунт: настройки Sonar Mix при выходе не стёрлись: {e}");
  }
  {
    let mut store=db.lock().unwrap_or_else(|e| e.into_inner());
    let _=store.clear_app_opens();
    if let Err(e)=store.select_or_isolate(None) {
      log::warn!("выход: гостевая медиатека недоступна: {e}");
    }
  }
  crate::actions::clear();
  crate::crashlog::dismiss();
  let _ = crate::secrets::delete(USER);
  let _ = crate::secrets::delete(PROFILE_OWNER);
  crate::cred_sync::reset();
  crate::live::wake(); // вышли — живое соединение рвём сразу
}

pub(crate) async fn call(core: &Core, db: &Mutex<Store>, method: reqwest::Method, path: &str, body: Option<Value>, auth: bool) -> Res<Value> {
  call_with(core, db, method, path, body, auth, TIMEOUT).await
}

/// То же, что [`call`], со своим таймаутом — для долгих ответов (перевод текста: Groq на 200 строк не успевает за 15 с).
pub(crate) async fn call_with(
  core: &Core,
  db: &Mutex<Store>,
  method: reqwest::Method,
  path: &str,
  body: Option<Value>,
  auth: bool,
  timeout: Duration,
) -> Res<Value> {
  request(core, db, method, path, body, auth, timeout).await.map_err(CallError::into_front)
}

/// Клиентам, у которых есть запасной источник, важно отличать сбой сети от локального запрета.
pub(crate) enum CallError {
  Api(ApiError),
  SignedOut,
  Transport,
  Other(String),
}

impl CallError {
  pub(crate) fn into_front(self) -> String {
    match self {
      CallError::Api(e) => e.to_front(),
      CallError::SignedOut => "signed_out".into(),
      CallError::Transport => SONAR_TRANSPORT.into(),
      CallError::Other(s) => s,
    }
  }
}

/// Сбой связи с сервером — в журнал: раздел пути без кодов и id (опрос входа `auth/link/<код>/poll` отдаёт по коду
/// сессию — код в журнал не пишем), ошибка без адреса, один и тот же раздел — не чаще раза в минуту (опрос раз в 2 с).
fn note_unreachable(path: &str, e: &anyhow::Error) {
  use std::collections::HashMap;
  use std::time::Instant;
  static SEEN: Mutex<Option<HashMap<String, Instant>>> = Mutex::new(None);
  let head = path.trim_start_matches('/').split(['/', '?']).next().unwrap_or("").to_string();
  let mut seen = SEEN.lock().unwrap_or_else(|p| p.into_inner());
  let map = seen.get_or_insert_with(HashMap::new);
  if map.get(&head).is_some_and(|t| t.elapsed() < Duration::from_secs(60)) {
    return;
  }
  map.insert(head.clone(), Instant::now());
  log::warn!("сервер Sonar, {head}/…: {}", crate::net::why(e.as_ref()));
}

fn send_failure(path: &str, e: reqwest::Error) -> CallError {
  if crate::offline::is_on() { return CallError::Other(crate::offline::MESSAGE.into()); }
  let transport = !e.is_builder() && (e.is_connect() || e.is_timeout() || e.is_request() || e.is_body());
  let e = anyhow::Error::new(e.without_url());
  note_unreachable(path, &e);
  if crate::tls::is_cert_error(&e) {
    return CallError::Other(SONAR_TLS.into());
  }
  if transport { CallError::Transport } else { CallError::Other(SONAR_REQUEST_FAILED.into()) }
}

pub(crate) fn sonar_request_error(path: &str, e: reqwest::Error) -> String {
  send_failure(path, e).into_front()
}

/// То же, что [`call_with`], но ошибку сервера отдаёт целиком — когда фронту нужен код, а не текст.
pub(crate) async fn request(
  core: &Core,
  db: &Mutex<Store>,
  method: reqwest::Method,
  path: &str,
  body: Option<Value>,
  auth: bool,
  timeout: Duration,
) -> Result<Value, CallError> {
  request_at(core,db,method,path,body,auth,timeout,None).await
}

// Код для открытого диалога отличается от сбоя связи. Текст локализует клиент.
fn message_access_error(method: &reqwest::Method, path: &str, error: CallError) -> String {
  if method == reqwest::Method::GET
    && matches!(path.split('?').next().unwrap_or_default().split('/').collect::<Vec<_>>().as_slice(),
                ["dm", "threads", id, "messages"] if !id.is_empty())
    && matches!(&error, CallError::Api(e) if matches!(e.status, 403 | 404)
                && matches!(e.code.as_str(), "not_allowed" | "not_found"))
  {
    return "dm:unavailable".into();
  }
  error.into_front()
}

async fn profile_request(
  core:&Core,db:&Mutex<Store>,method:reqwest::Method,path:&str,body:Option<Value>,auth:bool,stamp:&ProfileAuthStamp,
)->Res<Value> {
  request_at(core,db,method.clone(),path,body,auth,TIMEOUT,Some(stamp)).await
    .map_err(|error| message_access_error(&method, path, error))
}

/// Адрес и поколение авторизации относятся к тому же входу, с которым начат обмен.
/// Штатный request_at проверяет их повторно после чтения локального входа.
pub(crate) async fn credential_request(
  core: &Core, db: &Mutex<Store>, method: reqwest::Method, body: Option<Value>, expected: &str,
) -> Res<Value> {
  scoped_request(core,db,method,"services/credentials",body,expected).await
}

pub(crate) async fn scoped_request(
  core: &Core, db: &Mutex<Store>, method: reqwest::Method, path: &str, body: Option<Value>, expected: &str,
) -> Res<Value> {
  let stamp = PROFILE_REVIEWS.with_expected_owner(expected, |_| {
    Ok(ProfileAuthStamp { namespace: base(db), generation: SESSION_CACHE.state().generation })
  }).map_err(|_| "Сессия сменилась — повтори".to_owned())?;
  profile_request(core, db, method, path, body, true, &stamp).await
}

/// Preserve typed errors (catalog unavailable vs signed-out vs network) without exposing a Sonar session
/// or accepting a caller-supplied HTTP path/origin. Re-check ownership when reading the session.
pub(crate) async fn apple_catalog_import(core:&Core,db:&Mutex<Store>,url:&str,expected:&str) -> Result<Value,CallError> {
  let stamp=PROFILE_REVIEWS.with_expected_owner(expected,|_|Ok(ProfileAuthStamp {
    namespace:base(db), generation:SESSION_CACHE.state().generation,
  })).map_err(|_|CallError::Other("Сессия сменилась — повтори".into()))?;
  request_at(core,db,reqwest::Method::POST,"catalog/import",Some(json!({"url":url})),true,
    Duration::from_secs(40),Some(&stamp)).await
}

// До обновления сервера только поле device.platform требует старого значения.
// Запрашиваем возможности ДО отправки формы. Повторять вход с паролем нельзя.
#[cfg(any(target_os = "macos", test))]
fn legacy_devices(config: &Value) -> bool {
  let Some(obj) = config.as_object() else { return false };
  match obj.get("device_platforms") {
    None => true,
    Some(platforms) => platforms.as_array().is_some_and(|p| {
      p.iter().any(|v| v == "windows") && !p.iter().any(|v| v == "macos")
    }),
  }
}

#[cfg(target_os = "macos")]
static DEVICE_PROTOCOL: Mutex<Option<(String, std::time::Instant, bool)>> = Mutex::new(None);

#[cfg(target_os = "macos")]
async fn legacy_server(core: &Core, origin: &str) -> bool {
  if let Some((root, at, legacy)) = DEVICE_PROTOCOL.lock().unwrap().as_ref() {
    if root == origin && at.elapsed() < Duration::from_secs(600) { return *legacy; }
  }
  server_config(core, origin).await.as_ref().is_some_and(legacy_devices)
}

async fn request_at(
  core:&Core,db:&Mutex<Store>,method:reqwest::Method,path:&str,body:Option<Value>,auth:bool,timeout:Duration,
  stamp:Option<&ProfileAuthStamp>,
)->Result<Value,CallError> {
  crate::offline::guard().map_err(CallError::Other)?;
  if stamp.is_some_and(|s|!s.current(db)) {return Err(CallError::Other("Сессия сменилась — повтори".into()))}
  let origin=stamp.map(|s|s.namespace.clone()).unwrap_or_else(||base(db));
  #[cfg(target_os = "macos")]
  let body = {
    let mut body = body;
    if matches!(path, "auth/register" | "auth/login" | "auth/link" | "auth/telegram/start" | "me/device") {
      if let Some(dev) = body.as_mut().and_then(|b| b.get_mut("device")) {
        if dev["platform"] == "macos" && legacy_server(core, &origin).await {
          dev["platform"] = json!("windows");
        }
        crate::offline::guard().map_err(CallError::Other)?;
        if origin != base(db) || stamp.is_some_and(|s| !s.current(db)) {
          return Err(CallError::Other("Сессия сменилась — повтори".into()));
        }
      }
    }
    body
  };
  let url=format!("{}/{}",origin,path.trim_start_matches('/'));
  let mut req = core.sonar().request(method, &url).timeout(timeout);
  let mut sent = None;
  if auth {
    let tok = match local_session() {
      Local::Present(t) => t,
      other => {
        // о сбое keyring уже записано (раз в минуту) — здесь только «нет входа»
        if other == Local::Missing {
          log::warn!("аккаунт: локального входа нет — запрос не отправлен");
          return Err(CallError::SignedOut);
        }
        return Err(CallError::Other(local_refusal(&other).unwrap_or(UNREADABLE).into()));
      }
    };
    if stamp.is_some_and(|s|!s.current(db)) {return Err(CallError::Other("Сессия сменилась — повтори".into()))}
    req = req.bearer_auth(&tok);
    sent = Some(tok);
  }
  if let Some(b) = body {
    req = req.json(&b);
  }
  let r = req.send().await.map_err(|e| send_failure(path, e))?;
  let status = r.status().as_u16();
  let text = match r.text().await {
    Ok(text) => text,
    // При обрыве тела ошибки сохраняем сам статус (например, 403 или 429).
    Err(_) if !(200..300).contains(&status) => String::new(),
    Err(_) => return Err(CallError::Transport),
  };
  if !(200..300).contains(&status) {
    let e = parse_error(status, &text);
    // выходим по тому же условию, по которому окно узнаёт о выходе (`to_front`): 401 от прокси хостера HTML-ом —
    // не повод стирать вход
    let head = path.trim_start_matches('/').split(['/', '?']).next().unwrap_or("");
    // сессию отозвали или аккаунт заблокирован — локально тоже выходим (при бане токен сервер хранит, но не пускает)
    let verdict=if !auth || !ends_session(e.status,&e.code) { Verdict::Keep }
    else { PROFILE_REVIEWS.session_update(||{
      if stamp.is_some_and(|s|!s.current(db)) { return (None,Verdict::Superseded) }
      let verdict=judge(&SESSION_CACHE,&KeyringSession,auth,&e,sent.as_deref());
      if verdict==Verdict::Erased {
        after_forget(db);
        (Some(ProfileOwner::Guest),verdict)
      } else {(None,verdict)}
    }) };
    match verdict {
      Verdict::Keep => {}
      Verdict::Erased => {
        log::warn!("аккаунт: сервер ответил {} на {head}/… ({}) — выхожу из Sonar", e.status, e.code);
      }
      Verdict::Superseded => {
        // ответ на запрос со старым токеном, а уже вошли заново — новую сессию не трогаем и окну не говорим
        log::warn!("аккаунт: поздний {} на {head}/… со старой сессии — вход не трогаю", e.status);
        return Err(CallError::Other("Сессия сменилась — повтори".into()));
      }
    }
    return Err(CallError::Api(e));
  }
  if text.is_empty() {
    return Ok(Value::Null);
  }
  serde_json::from_str(&text).map_err(|_| CallError::Other("Сервер Sonar ответил не JSON".into()))
}

#[derive(Serialize)]
pub struct AccountStatus {
  server: String,
  signed_in: bool,
  user: Option<Value>,
}

/// Что показать сразу при запуске: вошли ли и последний известный `User` (без сети).
#[tauri::command]
pub fn account_status(db: State<'_, Db>) -> AccountStatus {
  PROFILE_REVIEWS.observe(||{
    // Невозможность подтвердить владельца не отменяет вход: окно продолжит штатную
    // проверку /me, но счетчики и внешний вид не будут прочитаны из чужой области.
    let local=local_session();
    let signed=counts_as_signed_in(&local);
    let server=base(&db.0);
    let owner=local_owner(&server,&local);
    if db.0.lock().unwrap().select_or_isolate(library_tag(&owner).as_deref()).is_err() {
      return (Some(ProfileOwner::Unknown),AccountStatus {server,signed_in:signed,user:None})
    }
    let cached=if signed {crate::secrets::load(USER)}else{None};
    let (owner,user)=matching_profile_user(owner,cached);
    (Some(owner),AccountStatus {server,signed_in:signed,user})
  })
}

fn health_document(body: &[u8]) -> bool {
  serde_json::from_slice::<Value>(body).ok().is_some_and(|v| v["ok"].as_bool() == Some(true))
}

/// GET /health has a tiny {"ok":true} contract. A captive portal's 200 HTML isn't a Sonar response.
async fn check_health(client: &reqwest::Client, root: &str, timeout: Duration) -> Res<()> {
  let mut reply = client.get(format!("{root}/health")).timeout(timeout).send().await
    .map_err(|e| send_failure("health", e).into_front())?;
  if !reply.status().is_success() {
    // Здесь не было попытки входа: HTTP 401 от прокси на /health не завершает сессию.
    return Err(parse_error(reply.status().as_u16(), "").message);
  }
  let mut body = Vec::new();
  // HTTP headers already arrived: a truncated or undecodable body is not evidence that the route failed.
  while let Some(chunk) = reply.chunk().await.map_err(|_| {
    (if crate::offline::is_on() { crate::offline::MESSAGE } else { SONAR_REQUEST_FAILED }).to_owned()
  })? {
    if chunk.len() > 4096 - body.len() { return Err(SONAR_REQUEST_FAILED.into()); }
    body.extend_from_slice(&chunk);
  }
  if health_document(&body) { Ok(()) } else { Err(SONAR_REQUEST_FAILED.into()) }
}

// Only fixed HTTPS GET, no account, token, device ID, referrer, cookies or redirects.
// Throttle concurrent retries across account, service diagnostics and update UI; never poll.
const NEUTRAL_URL: &str = "https://www.google.com/generate_204";
const CHECK_CACHE_TTL: Duration = Duration::from_secs(8);
type LastProbe = (String, std::time::Instant, Res<bool>);
static PROBE_CACHE: tokio::sync::Mutex<Option<LastProbe>> = tokio::sync::Mutex::const_new(None);

fn route_result(root: &str, neutral: bool, sonar: Res<()>) -> Res<bool> {
  match sonar {
    Ok(()) => Ok(true), // A failed control does not mean offline or an inactive VPN.
    Err(e) if neutral && e == SONAR_TRANSPORT => {
      let ru = reqwest::Url::parse(root).ok().is_some_and(|url| url.host_str().is_some_and(|h| h.ends_with(".ru")));
      Err(if ru { SONAR_ROUTE_RU } else { SONAR_ROUTE }.into())
    }
    Err(e) => Err(e), // explicit HTTP, TLS and intentional offline beat network advice.
  }
}

async fn inspect_route(root: &str, neutral_url: &str, client: &reqwest::Client) -> Res<bool> {
  crate::offline::guard()?;
  let neutral = client.get(neutral_url).timeout(Duration::from_secs(6)).send().await
    .is_ok_and(|r| r.status() == reqwest::StatusCode::NO_CONTENT);
  crate::offline::guard()?;
  let health = check_health(client, root, Duration::from_secs(8)).await;
  crate::offline::guard()?;
  route_result(root, neutral, health)
}

// Unlike authenticated sync calls, the diagnostic may only contact a plain HTTP(S) API base.
fn anonymous_api_base(root: &str) -> bool {
  let Some((_, rest)) = root.split_once("://") else { return false; };
  let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
  if authority.is_empty() || authority.contains('@') || root.contains('\\') || root.bytes().any(|b| b.is_ascii_whitespace() || b.is_ascii_control()) {
    return false;
  }
  reqwest::Url::parse(root).is_ok_and(|url| matches!(url.scheme(), "http" | "https") && url.has_host()
    && url.username().is_empty() && url.password().is_none() && url.query().is_none() && url.fragment().is_none())
}

async fn coalesced_health(
  cache: &tokio::sync::Mutex<Option<LastProbe>>, root: &str, neutral: &str, client: &reqwest::Client,
) -> Res<bool> {
  crate::offline::guard()?;
  // Reject before any request (including the independent control) or cache lookup.
  if !anonymous_api_base(root) { return Err(SONAR_REQUEST_FAILED.into()); }
  let mut last = cache.lock().await;
  crate::offline::guard()?;
  if let Some((origin, when, result)) = &*last {
    if origin == root && when.elapsed() < CHECK_CACHE_TTL { return result.clone(); }
  }
  let result = inspect_route(root, neutral, client).await;
  crate::offline::guard()?;
  *last = Some((root.to_owned(), std::time::Instant::now(), result.clone()));
  result
}

#[tauri::command]
pub async fn sonar_connection_check(db: State<'_, Db>, for_update: bool) -> Res<bool> {
  // Updates contact the official origin even if a different sync server is configured.
  let root = if for_update { DEFAULT_API.to_owned() } else { base(&db.0) };
  crate::offline::guard()?;
  static CLIENT: std::sync::OnceLock<reqwest::Client> = std::sync::OnceLock::new();
  coalesced_health(&PROBE_CACHE, &root, NEUTRAL_URL, CLIENT.get_or_init(crate::net::update_client)).await
}

/// Сервер отвечает? Ворота входа на ПК — только когда да (иначе пускаем как раньше). Ответил —
/// заодно берём `GET /config` (API.md §7): ID приложения Discord приходит оттуда.
#[tauri::command]
pub async fn account_ping(
  core: State<'_, std::sync::Arc<Core>>,
  db: State<'_, Db>,
  discord: State<'_, std::sync::Arc<crate::discord::Discord>>,
) -> Res<bool> {
  if crate::offline::is_on() {
    return Ok(false);
  }
  let root = base(&db.0);
  check_health(core.sonar(), &root, Duration::from_secs(5)).await?;
  // конфиг — фоном и раз за запуск: ворота входа ждут только `/health`, «Повторить» конфиг не перечитывает
  if !CONFIG_ASKED.swap(true, std::sync::atomic::Ordering::Relaxed) {
    let (core, discord) = (core.inner().clone(), discord.inner().clone());
    tauri::async_runtime::spawn(async move {
      match server_config(&core, &root).await {
        Some(config) => {
          if let Some(id) = discord_app_id(&config) {
            discord.set_app_id(id);
          }
        }
        // не вышло — спросим при следующей проверке
        None => CONFIG_ASKED.store(false, std::sync::atomic::Ordering::Relaxed),
      }
    });
  }
  Ok(true)
}

/// `GET /config` за этот запуск уже спрошен (или спрашивается).
static CONFIG_ASKED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// `GET /config`; не ответил или не JSON — `None`, вшитые значения остаются.
async fn server_config(core: &Core, root: &str) -> Option<Value> {
  let r = core.sonar().get(format!("{root}/config")).timeout(Duration::from_secs(5)).send().await.ok()?;
  if !r.status().is_success() {
    return None;
  }
  let config: Value = r.json().await.ok()?;
  #[cfg(target_os = "macos")]
  if config.is_object() {
    *DEVICE_PROTOCOL.lock().unwrap() = Some((root.into(), std::time::Instant::now(), legacy_devices(&config)));
  }
  Some(config)
}

/// ID приложения Discord из конфига: только цифры (снежинка Discord), иначе не трогаем вшитый.
fn discord_app_id(config: &Value) -> Option<String> {
  let id = config["discord_app_id"].as_str()?.trim();
  (!id.is_empty() && id.len() <= 24 && id.bytes().all(|b| b.is_ascii_digit())).then(|| id.to_owned())
}

async fn auth_with_password(core: &Core, db: &Mutex<Store>, path: &str, login: &str, password: &str) -> Res<Value> {
  let stamp=profile_auth_begin(db);
  let out=profile_request(core,db,reqwest::Method::POST,path,Some(json!({"login":login,"password":password,"device":device(db)})),false,&stamp).await?;
  let session=out["session"].as_str().ok_or("Сервер не прислал сессию")?;
  signed_in(db,&stamp,session,&out["user"])?;
  Ok(out["user"].clone())
}

#[tauri::command]
pub async fn account_login(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, login: String, password: String) -> Res<Value> {
  auth_with_password(&core, &db.0, "auth/login", &login, &password).await
}

#[tauri::command]
pub async fn account_register(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, login: String, password: String) -> Res<Value> {
  auth_with_password(&core, &db.0, "auth/register", &login, &password).await
}

#[tauri::command]
pub async fn account_logout(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<()> {
  // Выйти локально нужно в любом случае — даже без сети; сервер забудет сессию, если дозвонимся.
  let stamp=profile_auth_begin(&db.0);
  let _=profile_request(&core,&db.0,reqwest::Method::POST,"auth/logout",None,true,&stamp).await;
  forget(&db.0,&stamp);
  Ok(())
}

/// Коррекция наушников AutoEq (docs/PACK_2.md §2, API.md «Наушники»): поиск модели. Без входа — модель наушников не
/// личное; в офлайне — ошибка сторожа, как у любого запроса.
#[tauri::command]
pub async fn eq_headphones(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, query: String) -> Res<Value> {
  let q: String = query.chars().take(80).collect();
  call(&core, &db.0, reqwest::Method::GET, &format!("eq/headphones?q={}", urlencoding::encode(q.trim())), None, false).await
}

/// Коррекция выбранной модели: предусиление и фильтры (`{preamp_db, filters}`). id — 12 шестнадцатеричных знаков.
#[tauri::command]
pub async fn eq_headphone(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String) -> Res<Value> {
  if !valid_eq_id(&id) {
    return Err("Неверный id модели наушников".into());
  }
  call(&core, &db.0, reqwest::Method::GET, &format!("eq/headphones/{id}"), None, false).await
}

/// id модели в указателе AutoEq сервера — первые 12 знаков sha1 пути.
pub fn valid_eq_id(id: &str) -> bool {
  id.len() == 12 && id.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}

/// Первые сегменты путей сервера, куда фронт ходит одним мостом `account_api` (друзья, совместные плейлисты, ЛС).
/// `reactions`, `suggestions`, `inbox` — входящие от друзей (PACK_2 §12–§13).
/// Остальное — своими командами: вход, сессии, ключ API, входы в сервисы не должны быть доступны из любого места фронта.
pub const SOCIAL_ROOTS: [&str; 16] = [
  "friends", "users", "blocks", "public", "playlists", "dm", "charts", "player", "reactions", "suggestions", "inbox", "community",
  "groups", "share", "me", "catalog",
];

/// Путь допустим для моста. Проверка посегментно, а не подстрокой: `url` нормализует `%2e%2e` и `\` как `..` и `/`,
/// поэтому в пути (до `?`) — только `[A-Za-z0-9_.-]`, без пустых сегментов, `.` и `..`; первый сегмент — из
/// `SOCIAL_ROOTS`, а `public` — только `public/users/…`. Запрос после `?` в путь не превращается — его не трогаем,
/// кроме `\` и `#`.
pub fn social_path_ok(path: &str) -> bool {
  let p = path.strip_prefix('/').unwrap_or(path);
  let (route, query) = match p.split_once('?') {
    Some((r, q)) => (r, q),
    None => (p, ""),
  };
  if query.contains('\\') || query.contains('#') || query.contains(char::is_whitespace) {
    return false;
  }
  let segs: Vec<&str> = route.split('/').collect();
  let seg_ok = |s: &&str| !s.is_empty() && *s != "." && *s != ".." && s.chars().all(|c| c.is_ascii_alphanumeric() || "_.-".contains(c));
  if !segs.iter().all(seg_ok) || !SOCIAL_ROOTS.contains(&segs[0]) {
    return false;
  }
  // Разрешены просмотр и явная передача. PUT player/state клиент публикует отдельно.
  match segs[0] {
    "catalog" => p == "catalog/capabilities" || (segs.len() == 2 && matches!(segs[1], "itunes" | "deezer" | "import") && query.is_empty()),
    "public" => segs.get(1) == Some(&"users"),
    "player" => segs == ["player", "elsewhere"] || segs == ["player", "handoff"],
    // `me` — только Sonar Deep (`me/subscription`, места, баланс): пароль и устройства — свои команды
    "me" => segs.get(1) == Some(&"subscription"),
    // `share` — только «сохранил к себе» `/p/<код>` (`share/p/<код>/saved`); создать ссылку и прочитать снимок —
    // свои команды (`account_share_*`)
    "share" => segs.len() == 4 && segs[1] == "p" && segs[3] == "saved",
    _ => true,
  }
}

fn catalog_method_ok(route: &str, method: &reqwest::Method, has_body: bool) -> bool {
  if route == "catalog/capabilities" {
    method == reqwest::Method::GET && !has_body
  } else {
    matches!(route, "catalog/itunes" | "catalog/deezer" | "catalog/import") && method == reqwest::Method::POST && has_body
  }
}

/// Общий мост к API для социальной части (API.md «Друзья», «Личные сообщения», «Комнаты»…): метод, путь, тело.
#[tauri::command]
pub async fn account_api(
  core: State<'_, std::sync::Arc<Core>>,
  db: State<'_, Db>,
  method: String,
  path: String,
  body: Option<Value>,
  scope_token: Option<String>,
) -> Res<Value> {
  if !social_path_ok(&path) {
    return Err("bad_path".into());
  }
  let m = match method.to_ascii_uppercase().as_str() {
    "GET" => reqwest::Method::GET,
    "POST" => reqwest::Method::POST,
    "PUT" => reqwest::Method::PUT,
    "PATCH" => reqwest::Method::PATCH,
    "DELETE" => reqwest::Method::DELETE,
    _ => return Err("bad_method".into()),
  };
  // Catalog text can only be sent under the same verified profile that initiated it.
  let route = path.strip_prefix('/').unwrap_or(&path);
  if route.starts_with("catalog/") {
    let Some(expected) = scope_token.as_deref() else { return Err("Сессия сменилась — повтори".into()); };
    if !catalog_method_ok(route, &m, body.is_some()) { return Err("bad_method".into()); }
    let stamp = PROFILE_REVIEWS.with_expected_owner(expected, |_| {
      Ok(ProfileAuthStamp { namespace: base(&db.0), generation: SESSION_CACHE.state().generation })
    }).map_err(|_| "Сессия сменилась — повтори".to_owned())?;
    let result = profile_request(&core, &db.0, m, &path, body, true, &stamp).await?;
    if !stamp.current(&db.0) || PROFILE_REVIEWS.with_expected_owner(expected, |_| Ok(())).is_err() {
      return Err("Сессия сменилась — повтори".into());
    }
    return Ok(result);
  }
  let stamp = profile_auth_begin(&db.0);
  let result = profile_request(&core, &db.0, m, &path, body, true, &stamp).await?;
  if !stamp.current(&db.0) { return Err("Сессия сменилась — повтори".into()); }
  Ok(result)
}

/// Короткая ссылка «Поделиться» (docs/PACK_1.md §2, API.md «Ссылки»): код у сервера; ошибка — фронт делает длинную.
#[tauri::command]
pub async fn account_share(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, body: Value, scope_token: Option<String>) -> Res<Value> {
  if let Some(expected) = scope_token {
    return scoped_request(&core, &db.0, reqwest::Method::POST, "share", Some(body), &expected).await;
  }
  call(&core, &db.0, reqwest::Method::POST, "share", Some(body), true).await
}

/// Только отправитель может узнать код своей действующей ссылки и отозвать её.
#[tauri::command]
pub async fn account_list_link(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>,
  source: Option<String>, code: Option<String>, scope_token: String,
) -> Res<Value> {
  match (source, code) {
    (Some(source), None) if source.starts_with("pl:") && source.len() <= 83 =>
      scoped_request(&core, &db.0, reqwest::Method::POST, "share/p/lookup", Some(json!({"source":source})), &scope_token).await,
    (None, Some(code)) if code.len() == 7 && code.bytes().all(|b| b.is_ascii_alphanumeric()) =>
      scoped_request(&core, &db.0, reqwest::Method::DELETE, &format!("share/p/{code}"), None, &scope_token).await,
    _ => Err("bad_code".into()),
  }
}

/// Снимок плейлиста или альбома по коду ссылки `/p/<код>` (docs/PACK_2.md §7): открыть можно и без входа.
#[tauri::command]
pub async fn account_share_get(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, code: String, head: Option<bool>) -> Res<Value> {
  if code.len() != 7 || !code.bytes().all(|b| b.is_ascii_alphanumeric()) {
    return Err("bad_code".into());
  }
  // HEAD перепроверяет открытую карточку без повторного учёта просмотра.
  let check = head.unwrap_or(false);
  let method = if check { reqwest::Method::HEAD } else { reqwest::Method::GET };
  match request(&core, &db.0, method, &format!("share/p/{code}"), None, false, TIMEOUT).await {
    Err(CallError::Api(e)) if matches!(e.status, 403 | 404 | 410) => Err("not_found".into()),
    Err(CallError::Api(e)) if check && e.status == 405 => Err("unsupported".into()),
    other => other.map_err(CallError::into_front),
  }
}

/// Сводка не по контракту (`400`, `413`, `422 invalid_summary`): повторять бессмысленно — день стирается без отправки.
fn telemetry_rejected(status: u16) -> bool {
  matches!(status, 400 | 413 | 422)
}

/// Суточная обезличенная сводка Sonar Mix и сведения (RELEASE_1.0 §Д, `POST /telemetry/daily`, API.md). Через `account_api`
/// нельзя: фронту нужно отличить «выбросить» (`dropped`) от «повторить позже» (сеть, 5xx, 429 — ошибка как обычно).
/// Ответ: `sent` — сервер принял (204), `dropped` — сводку не по контракту больше не слать.
#[tauri::command]
pub async fn account_telemetry(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, body: Value) -> Res<&'static str> {
  match request(&core, &db.0, reqwest::Method::POST, "telemetry/daily", Some(body), true, TIMEOUT).await {
    Ok(_) => Ok("sent"),
    Err(CallError::Api(e)) if telemetry_rejected(e.status) => Ok("dropped"),
    Err(e) => Err(e.into_front()),
  }
}

/// Добровольная статистика запусков (API.md §5ж): только при отдельном локальном согласии и через общий клиент. Тело
/// `{v: 2, events}` уходит как есть. Ответ: `{"status":"sent","rejected":[…]}` — сервер ответил `200`, в `rejected`
/// события, которые он не принял (их повторять нечего); `{"status":"rejected"}` — вся пачка не по контракту
/// (`400`, `413`, `422`), её выбросить; ошибка — `429`, `5xx`, сеть, `409`: события оставить и повторить позже.
#[tauri::command]
pub async fn account_launch_telemetry(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, body: Value) -> Res<Value> {
  let consent = db.0.lock().unwrap_or_else(|e| e.into_inner())
    .setting("system.reliability_consent").ok().flatten().and_then(|v| v.as_bool()).unwrap_or(false);
  if !consent {
    return Err("consent_required".into());
  }
  match request(&core, &db.0, reqwest::Method::POST, "telemetry/launches", Some(body), true, TIMEOUT).await {
    Ok(server) => Ok(crate::launch_marker::sent_response(&server)),
    Err(CallError::Api(e)) if matches!(e.status, 400 | 413 | 422) => Ok(json!({"status": "rejected"})),
    Err(e) => Err(e.into_front()),
  }
}

/// Путь истории обновлений текущей платформы (`GET /updates/{platform}/history`, API.md §8): значения проверены — в запрос уходит
/// только версия, канал и двухбуквенный язык. `None` — что-то не так.
pub fn update_history_path(since: &str, channel: &str, lang: &str) -> Option<String> {
  let since_ok = since.is_empty() || (since.len() <= 32 && since.bytes().all(|b| b.is_ascii_alphanumeric() || b"+.-".contains(&b)));
  let lang_ok = lang.len() == 2 && lang.bytes().all(|b| b.is_ascii_lowercase());
  if !since_ok || !lang_ok || !matches!(channel, "release" | "beta" | "stable") {
    return None;
  }
  Some(format!("updates/{}/history?since={since}&channel={channel}&lang={lang}&steps=1", crate::desktop::PLATFORM))
}

/// История изменений для «Что нового» с нашего сервера (без входа — релиз; с входом бета отдаётся своим логинам).
/// Фронт при ошибке идёт к GitHub как к запасному.
#[tauri::command]
pub async fn update_history(
  core: State<'_, std::sync::Arc<Core>>,
  db: State<'_, Db>,
  since: String,
  channel: String,
  lang: String,
) -> Res<Value> {
  let Some(path) = update_history_path(&since, &channel, &lang) else {
    return Err("bad_path".into());
  };
  call(&core, &db.0, reqwest::Method::GET, &path, None, token().is_some()).await
}

#[tauri::command]
pub async fn account_me(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  let stamp=profile_auth_begin(&db.0);
  let user=profile_request(&core,&db.0,reqwest::Method::GET,"me",None,true,&stamp).await?;
  accept_profile_user(&db.0,&stamp,user)
}

#[tauri::command]
pub async fn account_update(
  core: State<'_, std::sync::Arc<Core>>,
  db: State<'_, Db>,
  username: Option<String>,
  display_name: Option<String>,
) -> Res<Value> {
  let mut body = serde_json::Map::new();
  if let Some(u) = username {
    body.insert("username".into(), u.into());
  }
  if let Some(n) = display_name {
    body.insert("display_name".into(), n.into());
  }
  let stamp=profile_auth_begin(&db.0);
  let user=profile_request(&core,&db.0,reqwest::Method::PATCH,"me",Some(Value::Object(body)),true,&stamp).await?;
  accept_profile_user(&db.0,&stamp,user)
}

#[tauri::command]
pub async fn account_password(
  core: State<'_, std::sync::Arc<Core>>,
  db: State<'_, Db>,
  old_password: Option<String>,
  new_password: String,
) -> Res<()> {
  call(&core, &db.0, reqwest::Method::PUT, "me/password", Some(json!({"old_password": old_password, "new_password": new_password})), true)
    .await
    .map(|_| ())
}

#[tauri::command]
pub async fn account_devices(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::GET, "me/devices", None, true).await
}

/// При запуске: имя, ОС и версия этого ПК (`PUT /me/device`).
#[tauri::command]
pub async fn account_report_device(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  let dev = device(&db.0);
  call(&core, &db.0, reqwest::Method::PUT, "me/device", Some(json!({"device": dev})), true).await
}

#[tauri::command]
pub async fn account_rename_device(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String, name: String) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::PATCH, &format!("me/devices/{}", urlencoding::encode(&id)), Some(json!({"name": name})), true).await
}

#[tauri::command]
pub async fn account_revoke_device(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String) -> Res<()> {
  call(&core, &db.0, reqwest::Method::DELETE, &format!("me/devices/{}", urlencoding::encode(&id)), None, true).await.map(|_| ())
}

/// Ключ API для selfbot и своих скриптов (API.md §7, один на аккаунт, общий с ботом): `{key, created_at}`, ключа нет — `key: null`.
#[tauri::command]
pub async fn account_api_key(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::GET, "me/integration", None, true).await
}

/// Выпустить ключ заново — прежний перестаёт работать сразу.
#[tauri::command]
pub async fn account_api_key_new(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::POST, "integrations/api-key", None, true).await
}

#[tauri::command]
pub async fn account_api_key_delete(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<()> {
  call(&core, &db.0, reqwest::Method::DELETE, "integrations/api-key", None, true).await.map(|_| ())
}

/// Вебхуки (API.md §7 «Вебхуки»): `{items, max, events}`.
#[tauri::command]
pub async fn account_webhooks(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::GET, "webhooks", None, true).await
}

/// Новый вебхук — ответ с `secret`, который сервер больше никогда не покажет.
#[tauri::command]
pub async fn account_webhook_add(
  core: State<'_, std::sync::Arc<Core>>,
  db: State<'_, Db>,
  url: String,
  events: Vec<String>,
) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::POST, "webhooks", Some(json!({"url": url, "events": events})), true).await
}

#[tauri::command]
pub async fn account_webhook_delete(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String) -> Res<()> {
  call(&core, &db.0, reqwest::Method::DELETE, &format!("webhooks/{}", urlencoding::encode(&id)), None, true).await.map(|_| ())
}

/// «Проверить»: разовая отправка события `test` → `{ok, status, error, webhook}`.
#[tauri::command]
pub async fn account_webhook_test(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::POST, &format!("webhooks/{}/test", urlencoding::encode(&id)), None, true).await
}

/// Синк сразу после входа (не ждать фоновые 2 минуты): своё — на сервер, чужое — сюда; пришло — `sync-applied`.
#[tauri::command]
pub async fn account_sync(app: tauri::AppHandle, core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<usize> {
  use tauri::Emitter;
  crate::offline::guard()?;
  let r = crate::sync::sync_now(core.sonar(), &db.0).await.map_err(|e| e.to_string())?;
  if r.pulled > 0 {
    let _ = app.emit("sync-applied", r.pulled);
  }
  // входы в сервисы — отдельно: их сбой не должен выдавать «синк не прошёл», когда Любимые уже приехали
  match crate::cred_sync::run(&core, &db.0).await {
    Ok(true) => {
      let _ = app.emit("services-changed", ());
    }
    Ok(false) => {}
    Err(e) => log::warn!("входы в сервисы: {e}"),
  }
  Ok(r.pulled)
}

// ——— Telegram и быстрая ссылка ———

/// `login` — войти через бота (без входа); `link` — привязать Telegram к своему аккаунту.
#[tauri::command]
pub async fn account_tg_start(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, purpose: String) -> Res<Value> {
  let login = purpose == "login";
  let body = if login { json!({"purpose": "login", "device": device(&db.0)}) } else { json!({"purpose": "link"}) };
  call(&core, &db.0, reqwest::Method::POST, "auth/telegram/start", Some(body), !login).await
}

/// Отвязать Telegram (сервер разрешит, только если есть пароль).
#[tauri::command]
pub async fn account_tg_unlink(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<()> {
  call(&core, &db.0, reqwest::Method::DELETE, "auth/telegram", None, true).await.map(|_| ())
}

/// Ответ опроса: сессию (если пришла) кладём в keyring, во фронт — только статус и `User`.
fn take_session(db:&Mutex<Store>,stamp:&ProfileAuthStamp,out:Value)->Res<Value> {
  if let Some(session)=out["session"].as_str() {
    signed_in(db,stamp,session,&out["user"])?;
  } else if !stamp.current(db) {
    return Err("Сессия сменилась — повтори".into())
  }
  Ok(json!({"status":out["status"],"user":out["user"]}))
}

#[tauri::command]
pub async fn account_tg_poll(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String) -> Res<Value> {
  let stamp=profile_auth_begin(&db.0);
  let out=profile_request(&core,&db.0,reqwest::Method::GET,&format!("auth/telegram/poll/{}",urlencoding::encode(&id)),None,token().is_some(),&stamp).await?;
  take_session(&db.0,&stamp,out)
}

/// Войти с помощью другого устройства: ссылка + код (QR — на стороне фронта не нужен, ссылка и бот).
#[tauri::command]
pub async fn account_link_create(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::POST, "auth/link", Some(json!({"device": device(&db.0)})), false).await
}

#[tauri::command]
pub async fn account_link_poll(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, code: String) -> Res<Value> {
  let stamp=profile_auth_begin(&db.0);
  let out=profile_request(&core,&db.0,reqwest::Method::GET,&format!("auth/link/{}/poll",urlencoding::encode(&code)),None,false,&stamp).await?;
  take_session(&db.0,&stamp,out)
}

/// Код из ссылки `https://try-sonar.ru/auth/<код>`, `sonar://auth/<код>` или сам код.
pub fn link_code(raw: &str) -> Option<String> {
  let s = raw.trim().trim_end_matches('/');
  let code = s.rsplit('/').next().unwrap_or(s).trim();
  let ok = (16..=128).contains(&code.len()) && code.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
  ok.then(|| code.to_owned())
}

#[tauri::command]
pub async fn account_link_info(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, link: String) -> Res<Value> {
  let code = link_code(&link).ok_or("Это не ссылка входа Sonar")?;
  let mut info = call(&core, &db.0, reqwest::Method::GET, &format!("auth/link/{code}"), None, true).await?;
  info["code"] = code.into();
  Ok(info)
}

#[tauri::command]
pub async fn account_link_decide(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, code: String, approve: bool) -> Res<()> {
  let code = link_code(&code).ok_or("Это не ссылка входа Sonar")?;
  let action = if approve { "approve" } else { "reject" };
  call(&core, &db.0, reqwest::Method::POST, &format!("auth/link/{code}/{action}"), None, true).await.map(|_| ())
}

#[cfg(test)]
mod tests {
  use super::*;

  // Два адреса подряд проверяют и разделение кеша по серверу.
  #[cfg(target_os = "macos")]
  #[tokio::test]
  async fn mac_device_contract_sends_one_request_to_old_and_new_servers() {
    use axum::{Router, routing::{get, post}};
    use std::sync::{Arc, atomic::{AtomicUsize, Ordering}};
    let core = Core::new_empty_for_tests();
    let db = Mutex::new(Store::memory().unwrap());
    let dev = device(&db);
    assert_eq!(dev["platform"], "macos");
    assert!(dev["os"].as_str().unwrap().starts_with("macOS "));
    for (config, expected) in [
      (r#"{"room_blend_version":1}"#, "windows"),
      (r#"{"device_platforms":["windows","macos"]}"#, "macos"),
    ] {
      let count = Arc::new(AtomicUsize::new(0));
      let sent = count.clone();
      let api = Router::new()
        .route("/config", get(move || async move { config }))
        .route("/auth/link", post(move |body: String| async move {
          sent.fetch_add(1, Ordering::SeqCst);
          body
        }));
      let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
      let root = format!("http://{}", listener.local_addr().unwrap());
      db.lock().unwrap().set_setting("sync.server", &json!(root)).unwrap();
      let server = tokio::spawn(async move { axum::serve(listener, api).await.unwrap() });
      let result = call(&core, &db, reqwest::Method::POST, "auth/link", Some(json!({"device": dev})), false).await.unwrap();
      server.abort();
      assert_eq!(result["device"]["platform"], expected);
      assert_eq!(result["device"]["id"], dev["id"]);
      assert_eq!(result["device"]["os"], dev["os"]);
      assert_eq!(count.load(Ordering::SeqCst), 1);
    }
  }

  #[test]
  fn device_contract_negotiates_old_and_new_servers() {
    assert!(legacy_devices(&json!({"room_blend_version":1})));
    assert!(legacy_devices(&json!({"device_platforms":["windows","ios","android"]})));
    assert!(!legacy_devices(&json!({"device_platforms":["windows","macos"]})));
    assert!(!legacy_devices(&json!({"device_platforms":true})));
    assert!(!legacy_devices(&Value::Null));
  }

  #[test]
  fn eq_ids_are_short_lower_hex() {
    assert!(valid_eq_id("0123456789ab"));
    assert!(!valid_eq_id("0123456789AB"), "сервер отдаёт строчные — заглавные не наши");
    assert!(!valid_eq_id("../etc/passw"));
    assert!(!valid_eq_id("0123456789a"));
  }

  #[test]
  fn update_history_path_takes_only_known_values() {
    let platform = if cfg!(target_os = "macos") { "macos" } else { "windows" };
    assert_eq!(update_history_path("0.3.12", "release", "ru"), Some(format!("updates/{platform}/history?since=0.3.12&channel=release&lang=ru&steps=1")));
    assert_eq!(update_history_path("", "beta", "en"), Some(format!("updates/{platform}/history?since=&channel=beta&lang=en&steps=1")));
    assert!(update_history_path("0.3.12-beta.1", "stable", "uk").is_some());
    assert_eq!(update_history_path("0.3.12&x=1", "release", "ru"), None);
    assert_eq!(update_history_path("0.3.12", "release/../me", "ru"), None);
    assert_eq!(update_history_path("0.3.12", "release", "ru&a=b"), None);
    assert_eq!(update_history_path("0.3.12", "release", ""), None);
  }

  #[test]
  fn discord_id_from_config_only_digits() {
    assert_eq!(discord_app_id(&json!({"discord_app_id": " 1571615944449466510 "})).as_deref(), Some("1571615944449466510"));
    assert_eq!(discord_app_id(&json!({"discord_app_id": ""})), None);
    assert_eq!(discord_app_id(&json!({"discord_app_id": "12ab"})), None);
    assert_eq!(discord_app_id(&json!({})), None);
  }

  #[test]
  fn names_windows_by_build() {
    assert_eq!(device_name(19045, "Folzy"), "Windows 10 (Folzy)");
    assert_eq!(device_name(22631, " DESKTOP-1 "), "Windows 11 (DESKTOP-1)");
    assert_eq!(device_name(19045, ""), "Windows 10");
  }

  #[test]
  fn route_hint_requires_a_204_control_and_sonar_transport_failure() {
    for neutral in [true, false] {
      assert_eq!(route_result(DEFAULT_API, neutral, Ok(())), Ok(true));
      for k in [SONAR_SERVER_ERROR, SONAR_TLS, SONAR_REQUEST_FAILED, crate::offline::MESSAGE, "Сервер Sonar ответил ошибкой"] {
        assert_eq!(route_result(DEFAULT_API, neutral, Err(k.into())), Err(k.into()));
      }
    }
    assert_eq!(route_result(DEFAULT_API, false, Err(SONAR_TRANSPORT.into())), Err(SONAR_TRANSPORT.into()));
    assert_eq!(route_result(DEFAULT_API, true, Err(SONAR_TRANSPORT.into())), Err(SONAR_ROUTE_RU.into()));
    assert_eq!(route_result("https://sonar.invalid/api", true, Err(SONAR_TRANSPORT.into())), Err(SONAR_ROUTE.into()));
  }

  #[tokio::test]
  async fn anonymous_probe_refuses_unsafe_target_without_contacting_either_endpoint() {
    let _guard = crate::offline::tests::FLAG.lock().unwrap();
    let client = reqwest::Client::builder().no_proxy().build().unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let neutral = format!("http://{addr}/control");
    let cache = tokio::sync::Mutex::new(None);
    assert!(anonymous_api_base(DEFAULT_API));
    assert!(anonymous_api_base(&format!("http://{addr}/api")));
    for target in [
      format!("http://alice:example@{addr}/api"), format!("http://@{addr}/api"),
      format!("http://{addr}/api?token=example"), format!("http://{addr}/api#private"),
      format!("file://{addr}/api"), "https:///nohost".into(), "/relative".into(),
    ] {
      let result = tokio::time::timeout(Duration::from_secs(1), coalesced_health(&cache, &target, &neutral, &client)).await;
      assert_eq!(result.unwrap(), Err(SONAR_REQUEST_FAILED.into()));
    }
    assert!(cache.lock().await.is_none());
    assert!(tokio::time::timeout(Duration::from_millis(50), listener.accept()).await.is_err());
  }

  #[tokio::test]
  async fn route_matrix_with_local_dns_failures_and_no_external_requests() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    struct NoDns;
    impl reqwest::dns::Resolve for NoDns {
      fn resolve(&self, _: reqwest::dns::Name) -> reqwest::dns::Resolving {
        Box::pin(async { Err(std::io::Error::new(std::io::ErrorKind::NotFound, "fixture dns").into()) })
      }
    }
    let _guard = crate::offline::tests::FLAG.lock().unwrap();
    let client = reqwest::Client::builder().no_proxy().dns_resolver(std::sync::Arc::new(NoDns)).build().unwrap();
    for (sonar, control) in [(true, true), (true, false), (false, true), (false, false)] {
      let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
      let addr = listener.local_addr().unwrap().to_string();
      let health = format!("http://{}/api", if sonar { addr.as_str() } else { "server.invalid" });
      let neutral = format!("http://{}/control", if control { addr.as_str() } else { "control.invalid" });
      let srv = tokio::spawn(async move {
        for (enabled, path, status, body) in [
          (control, "/control", "204 No Content", ""),
          (sonar, "/api/health", "200 OK", r#"{"ok":true}"#),
        ] {
          if !enabled { continue }
          let (mut socket, _) = listener.accept().await.unwrap();
          let mut req = [0; 4096];
          let n = socket.read(&mut req).await.unwrap();
          assert!(String::from_utf8_lossy(&req[..n]).starts_with(&format!("GET {path} HTTP/1.1")));
          socket.write_all(format!("HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",body.len()).as_bytes()).await.unwrap();
        }
      });
      let result = inspect_route(&health, &neutral, &client).await;
      assert_eq!(result, if sonar { Ok(true) } else if control { Err(SONAR_ROUTE.into()) } else { Err(SONAR_TRANSPORT.into()) });
      tokio::time::timeout(Duration::from_secs(3), srv).await.unwrap().unwrap();
    }
  }

  #[tokio::test]
  async fn neutral_then_health_is_anonymous_and_concurrent_checks_share_one_pair() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let _guard = crate::offline::tests::FLAG.lock().unwrap();
    let client = reqwest::Client::builder().no_proxy().redirect(reqwest::redirect::Policy::none()).build().unwrap();
    for response in ["204 No Content", "200 OK", "302 Found"] {
      let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
      let addr = listener.local_addr().unwrap();
      let srv = tokio::spawn(async move {
        for path in ["/control", "/api/health"] {
          let (mut sock, _) = listener.accept().await.unwrap();
          let mut req = [0; 4096];
          let n = sock.read(&mut req).await.unwrap();
          let text = String::from_utf8_lossy(&req[..n]).to_ascii_lowercase();
          assert!(text.starts_with(&format!("get {path} http/1.1")));
          assert!(!["authorization:", "cookie:", "referer:", "x-sonar-"].iter().any(|key| text.contains(*key)));
          if path == "/control" {
            sock.write_all(format!("HTTP/1.1 {response}\r\nLocation: /must-not-follow\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").as_bytes()).await.unwrap();
          }
          // Close the Sonar socket without HTTP headers: a genuine transport failure.
        }
      });
      let base = format!("http://{addr}/api");
      let neutral = format!("http://{addr}/control");
      let cache = tokio::sync::Mutex::new(None);
      let (a,b) = tokio::join!(coalesced_health(&cache, &base, &neutral, &client), coalesced_health(&cache, &base, &neutral, &client));
      assert_eq!(a,b);
      assert_eq!(a, Err(if response.starts_with("204") { SONAR_ROUTE } else { SONAR_TRANSPORT }.into()));
      srv.await.unwrap();
    }
  }

  #[tokio::test]
  async fn health_checks_the_actual_reply_without_treating_http_as_a_transport_failure() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let client = reqwest::Client::builder().no_proxy().build().unwrap();
    for (status, body, expected) in [
      ("200 OK", r#"{"ok":true}"#, Ok(())),
      ("200 OK", "<html>Login</html>", Err(SONAR_REQUEST_FAILED.to_owned())),
      ("401 Unauthorized", "", Err("Сервер Sonar ответил ошибкой".to_owned())),
      ("503 Service Unavailable", "", Err(SONAR_SERVER_ERROR.to_owned())),
    ] {
      let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
      let addr = listener.local_addr().unwrap();
      let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut req = [0; 1024];
        let _ = socket.read(&mut req).await.unwrap();
        let reply = format!("HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
        socket.write_all(reply.as_bytes()).await.unwrap();
      });
      assert_eq!(check_health(&client, &format!("http://{addr}"), Duration::from_secs(5)).await, expected);
      server.await.unwrap();
    }
  }

  #[tokio::test]
  async fn incomplete_health_after_200_does_not_suggest_a_vpn() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let _guard = crate::offline::tests::FLAG.lock().unwrap();
    let client = reqwest::Client::builder().no_proxy().build().unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let server = tokio::spawn(async move {
      let (mut socket, _) = listener.accept().await.unwrap();
      let mut req = [0; 1024];
      let _ = socket.read(&mut req).await.unwrap();
      socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 42\r\nConnection: close\r\n\r\n{").await.unwrap();
    });
    let outcome = check_health(&client, &base, Duration::from_secs(2)).await;
    assert_eq!(route_result(&base, true, outcome), Err(SONAR_REQUEST_FAILED.into()));
    server.await.unwrap();
  }

  #[test]
  fn health_requires_sonar_json_not_a_captive_page() {
    assert!(health_document(br#"{"ok":true}"#));
    for body in [b"<html>Login</html>".as_slice(), b"{}", br#"{"ok":false}"#, br#"{"ok":"true"}"#, b""] {
      assert!(!health_document(body));
    }
  }

  #[test]
  fn message_access_codes_are_specific_to_reading_a_known_thread() {
    let read = "dm/threads/t1/messages?before=7";
    let denied = || CallError::Api(parse_error(403, r#"{"error":{"code":"not_allowed","message":"closed"}}"#));
    assert_eq!(message_access_error(&reqwest::Method::GET, read, denied()), "dm:unavailable");
    assert_eq!(message_access_error(&reqwest::Method::POST, read, denied()), "closed");
    assert_eq!(message_access_error(&reqwest::Method::GET, "users/a", denied()), "closed");
    assert_ne!(message_access_error(&reqwest::Method::GET, read, CallError::Transport), "dm:unavailable");
  }

  #[test]
  fn parses_server_errors() {
    let e = parse_error(409, r#"{"error":{"code":"login_taken","message":"Логин уже занят"}}"#);
    assert_eq!(e, ApiError { status: 409, code: "login_taken".into(), message: "Логин уже занят".into(), until: None, reason: None });
    assert_eq!(parse_error(502, "<html>").message, SONAR_SERVER_ERROR);
    assert_eq!(parse_error(401, r#"{"error":{"code":"unauthorized","message":"x"}}"#).to_front(), "signed_out");
    // Неверный пароль — тоже 401, но это не «вышли»: показываем текст сервера.
    assert_eq!(parse_error(401, r#"{"error":{"code":"bad_credentials","message":"Неверный логин или пароль"}}"#).to_front(),
               "Неверный логин или пароль");
  }

  #[test]
  fn banned_account_goes_to_front_with_term_and_reason() {
    let body = r#"{"error":{"code":"account_banned","message":"Учётная запись заблокирована навсегда","until":null,"reason":"спам"}}"#;
    let e = parse_error(403, body);
    assert!(e.is_banned() && e.until.is_none() && e.reason.as_deref() == Some("спам"));
    let front = e.to_front();
    assert_eq!(front, r#"banned:{"reason":"спам","until":null}"#);
    assert!(session_ended(&front) && session_ended("signed_out") && !session_ended("Неверный пароль"));
    let timed = parse_error(403, r#"{"error":{"code":"account_banned","message":"x","until":1795000000000,"reason":null}}"#);
    assert_eq!(timed.to_front(), r#"banned:{"reason":null,"until":1795000000000}"#);
    // Обычный 403 (закрытая регистрация) — не бан: просто текст.
    assert!(!parse_error(403, r#"{"error":{"code":"registration_closed","message":"Закрыта"}}"#).is_banned());
  }

  #[test]
  fn unreadable_keyring_is_not_signed_out() {
    let msg = local_refusal(&Local::Unreadable).unwrap();
    assert_ne!(msg, "signed_out");
    assert!(!session_ended(msg), "сбой keyring не должен выглядеть как конец сессии");
    assert_eq!(local_refusal(&Local::Missing), Some("signed_out"));
    assert!(session_ended(local_refusal(&Local::Missing).unwrap()));
    assert_eq!(local_refusal(&Local::Present("t".into())), None);
  }

  #[test]
  fn status_keeps_user_in_when_keyring_unreadable() {
    assert!(counts_as_signed_in(&Local::Present("t".into())));
    assert!(counts_as_signed_in(&Local::Unreadable));
    assert!(!counts_as_signed_in(&Local::Missing));
  }

  #[test]
  fn only_real_401_and_ban_end_the_session() {
    let ended = |status, body: &str| {
      let e = parse_error(status, body);
      ends_session(e.status, &e.code)
    };
    assert!(ended(401, r#"{"error":{"code":"unauthorized","message":"x"}}"#));
    assert!(ended(403, r#"{"error":{"code":"account_banned","message":"x","until":null,"reason":null}}"#));
    assert!(!ended(401, "<html>Unauthorized</html>"), "401 от прокси хостера — не выход");
    assert!(!ended(401, r#"{"error":{"code":"bad_credentials","message":"x"}}"#));
    assert!(!ended(403, r#"{"error":{"code":"registration_closed","message":"x"}}"#));
    assert!(!ended(502, "<html>"));
    assert!(!ended(500, r#"{"error":{"code":"internal","message":"x"}}"#));
    assert!(!ended(429, ""));
  }

  #[test]
  fn account_ended_only_when_session_really_gone() {
    let present = || Local::Present("t".into());
    assert!(should_notify_ended("signed_out", || Local::Missing));
    assert!(!should_notify_ended("signed_out", || Local::Unreadable));
    assert!(!should_notify_ended("signed_out", present), "опоздавшее событие после нового входа");
    let banned = r#"banned:{"reason":null,"until":null}"#;
    assert!(should_notify_ended(banned, present));
    assert!(should_notify_ended(banned, || Local::Unreadable));
    assert!(!should_notify_ended("Нет связи с сервером Sonar", || Local::Missing));
    assert!(!should_notify_ended(UNREADABLE, || Local::Missing));
  }

  #[test]
  fn local_read_retries_then_gives_up() {
    use std::cell::Cell;
    let calls = Cell::new(0);
    let none = Duration::ZERO;
    // сбой дважды, на третьей попытке токен
    let (l, err) = read_local(|| { calls.set(calls.get() + 1); if calls.get() < 3 { Err("busy".into()) } else { Ok(Some("tok".into())) } }, none);
    assert_eq!((l, err), (Local::Present("tok".into()), None));
    assert_eq!(calls.get(), 3);
    // сбой всегда — Unreadable после READ_ATTEMPTS попыток, с последней ошибкой для журнала
    calls.set(0);
    let (l, err) = read_local(|| { calls.set(calls.get() + 1); Err("busy".into()) }, none);
    assert_eq!((l, err.as_deref()), (Local::Unreadable, Some("busy")));
    assert_eq!(calls.get(), READ_ATTEMPTS);
    // записи нет или пустой токен — Missing сразу, без повторов
    calls.set(0);
    assert_eq!(read_local(|| { calls.set(calls.get() + 1); Ok(None) }, none).0, Local::Missing);
    assert_eq!(read_local(|| Ok(Some(String::new())), none).0, Local::Missing);
    assert_eq!(calls.get(), 1);
  }

  #[test]
  fn warning_is_rate_limited() {
    use std::time::Instant;
    let t0 = Instant::now();
    let mut last = None;
    assert!(warn_due(&mut last, t0, WARN_EVERY));
    assert!(!warn_due(&mut last, t0 + Duration::from_secs(30), WARN_EVERY));
    assert!(warn_due(&mut last, t0 + Duration::from_secs(61), WARN_EVERY));
  }

  #[test]
  fn debug_of_local_hides_token() {
    assert_eq!(format!("{:?}", Local::Present("секрет".into())), "Present(..)");
    assert_eq!(format!("{:?}", Local::Unreadable), "Unreadable");
  }

  #[test]
  fn one_predicate_for_front_text_and_erasing() {
    let body = r#"{"error":{"code":"unauthorized","message":"x"}}"#;
    let e = parse_error(401, body);
    assert!(is_unauthorized(e.status, &e.code) && e.to_front() == "signed_out" && ends_session(e.status, &e.code));
    let html = parse_error(401, "<html>");
    assert!(!is_unauthorized(html.status, &html.code) && html.to_front() != "signed_out");
  }

  /// Заглушка keyring для сессии: токен, сбой чтения/удаления, счётчик чтений.
  #[derive(Default)]
  struct FakeStore {
    token: std::cell::RefCell<Option<String>>,
    read_fails: std::cell::Cell<bool>,
    delete_fails: std::cell::Cell<bool>,
    reads: std::cell::Cell<usize>,
  }

  impl FakeStore {
    fn with(token: &str) -> Self {
      let s = Self::default();
      *s.token.borrow_mut() = Some(token.into());
      s
    }
    /// Вход, как в `signed_in`: keyring, потом память.
    fn sign_in(&self, cache: &SessionCache, token: &str) {
      *self.token.borrow_mut() = Some(token.into());
      cache.set(token);
    }
  }

  impl SessionStore for FakeStore {
    fn load(&self) -> Result<Option<String>, String> {
      self.reads.set(self.reads.get() + 1);
      if self.read_fails.get() {
        return Err("Windows не отдал".into());
      }
      Ok(self.token.borrow().clone())
    }
    fn delete(&self) -> Result<(), String> {
      if self.delete_fails.get() {
        return Err("нет доступа".into());
      }
      *self.token.borrow_mut() = None;
      Ok(())
    }
  }

  fn cache() -> SessionCache {
    SessionCache(Mutex::new(CacheState::default()))
  }

  #[test]
  fn live_generation_follows_direct_switch_and_same_account_sign_in() {
    let c = cache();
    assert_eq!(c.live_generation("a"), None);
    c.set("a");
    let initial = c.live_generation("a").unwrap();
    c.set("b");
    assert_eq!(c.live_generation("a"), None);
    assert!(c.live_generation("b").is_some());
    c.set("a");
    assert_ne!(c.live_generation("a").unwrap(), initial);
    assert!(c.forget_if(&FakeStore::with("a"), Some("a")));
    assert_eq!(c.live_generation("a"), None);
  }

  fn after(cache: &SessionCache, store: &FakeStore, status: u16, body: &str, sent: &str) -> Verdict {
    judge(cache, store, true, &parse_error(status, body), Some(sent))
  }

  const UNAUTH: &str = r#"{"error":{"code":"unauthorized","message":"x"}}"#;

  #[test]
  fn proxy_and_server_errors_keep_the_stored_session() {
    let (c, st) = (cache(), FakeStore::with("tok"));
    assert_eq!(c.local(&st, Duration::ZERO, std::time::Instant::now()), Local::Present("tok".into()));
    for (status, body) in [(502, "<html>"), (401, "<html>Unauthorized</html>"), (500, r#"{"error":{"code":"internal","message":"x"}}"#), (429, "")] {
      assert_eq!(after(&c, &st, status, body, "tok"), Verdict::Keep, "{status}");
      assert_eq!(st.token.borrow().as_deref(), Some("tok"), "{status}: запись в keyring цела");
      assert_eq!(c.local(&st, Duration::ZERO, std::time::Instant::now()), Local::Present("tok".into()));
    }
    // запрос без входа ничего не стирает, даже с 401
    assert_eq!(judge(&c, &st, false, &parse_error(401, UNAUTH), None), Verdict::Keep);
    assert!(st.token.borrow().is_some());
  }

  #[test]
  fn real_401_erases_and_window_is_told() {
    let (c, st) = (cache(), FakeStore::with("tok"));
    let now = std::time::Instant::now();
    c.local(&st, Duration::ZERO, now);
    assert_eq!(after(&c, &st, 401, UNAUTH, "tok"), Verdict::Erased);
    assert_eq!(*st.token.borrow(), None);
    assert_eq!(c.local(&st, Duration::ZERO, now), Local::Missing);
    assert!(should_notify_ended("signed_out", || c.local(&st, Duration::ZERO, now)));
  }

  #[test]
  fn ban_erases_like_401() {
    let (c, st) = (cache(), FakeStore::with("tok"));
    let ban = r#"{"error":{"code":"account_banned","message":"x","until":null,"reason":null}}"#;
    assert_eq!(after(&c, &st, 403, ban, "tok"), Verdict::Erased);
    assert_eq!(*st.token.borrow(), None);
  }

  #[test]
  fn failed_delete_still_ends_session_for_the_window() {
    let (c, st) = (cache(), FakeStore::with("tok"));
    let now = std::time::Instant::now();
    c.local(&st, Duration::ZERO, now);
    st.delete_fails.set(true);
    assert_eq!(after(&c, &st, 401, UNAUTH, "tok"), Verdict::Erased);
    // запись в keyring осталась, но сессию мы уже забыли: Missing, окно узнает о настоящем 401
    assert!(st.token.borrow().is_some());
    assert_eq!(c.local(&st, Duration::ZERO, now), Local::Missing);
    assert!(should_notify_ended("signed_out", || c.local(&st, Duration::ZERO, now)));
    // новый вход снимает «забыли»
    st.sign_in(&c, "new");
    assert_eq!(c.local(&st, Duration::ZERO, now), Local::Present("new".into()));
  }

  #[test]
  fn late_401_from_old_token_leaves_new_session_alone() {
    let (c, st) = (cache(), FakeStore::with("old"));
    let now = std::time::Instant::now();
    c.local(&st, Duration::ZERO, now);
    st.sign_in(&c, "new");
    assert_eq!(after(&c, &st, 401, UNAUTH, "old"), Verdict::Superseded);
    assert_eq!(st.token.borrow().as_deref(), Some("new"));
    assert_eq!(c.local(&st, Duration::ZERO, now), Local::Present("new".into()));
    assert!(!should_notify_ended("signed_out", || c.local(&st, Duration::ZERO, now)), "опоздавшее событие нового входа не выкидывает");
    // поздний 401 после «забыли» и нового входа — то же
    assert_eq!(after(&c, &st, 401, UNAUTH, "new"), Verdict::Erased);
    st.sign_in(&c, "newer");
    assert_eq!(after(&c, &st, 401, UNAUTH, "new"), Verdict::Superseded);
    assert_eq!(st.token.borrow().as_deref(), Some("newer"));
  }

  #[test]
  fn unreadable_is_remembered_briefly_and_never_cached() {
    let (c, st) = (cache(), FakeStore::with("tok"));
    st.read_fails.set(true);
    let t0 = std::time::Instant::now();
    assert_eq!(c.local(&st, Duration::ZERO, t0), Local::Unreadable);
    assert_eq!(st.reads.get(), READ_ATTEMPTS);
    // пока помним сбой, keyring не трогаем
    st.read_fails.set(false);
    assert_eq!(c.local(&st, Duration::ZERO, t0 + Duration::from_secs(1)), Local::Unreadable);
    assert_eq!(st.reads.get(), READ_ATTEMPTS);
    // память о сбое прошла — перечитали и получили токен: в кэш не попало ничего ошибочного
    assert_eq!(c.local(&st, Duration::ZERO, t0 + UNREADABLE_MEMO + Duration::from_secs(1)), Local::Present("tok".into()));
    // сбой не делает сессию «стёртой» ни для запросов, ни для события окну
    let (c2, st2) = (cache(), FakeStore::with("tok"));
    st2.read_fails.set(true);
    let l = c2.local(&st2, Duration::ZERO, t0);
    assert!(!should_notify_ended("signed_out", || l.clone()));
    assert_eq!(local_refusal(&l), Some(UNREADABLE));
  }

  /// Выход случается посреди чтения keyring: читающий успел получить старый токен.
  struct RacingStore<'a> {
    cache: &'a SessionCache,
    inner: FakeStore,
  }

  impl SessionStore for RacingStore<'_> {
    fn load(&self) -> Result<Option<String>, String> {
      let read = self.inner.load();
      self.cache.forget_if(&self.inner, None);
      read
    }
    fn delete(&self) -> Result<(), String> {
      self.inner.delete()
    }
  }

  #[test]
  fn read_started_before_sign_out_does_not_resurrect_token() {
    // keyring читается вне замка: выход посреди чтения перекрывает прочитанное, старый токен в кэш не возвращается
    let c = cache();
    let st = RacingStore { cache: &c, inner: FakeStore::with("old") };
    assert_eq!(c.local(&st, Duration::ZERO, std::time::Instant::now()), Local::Missing);
    assert_eq!(c.state().token, None);
    assert_eq!(c.local(&st, Duration::ZERO, std::time::Instant::now()), Local::Missing);
  }

  #[test]
  fn telemetry_drops_only_bad_summaries() {
    assert!(telemetry_rejected(422) && telemetry_rejected(400) && telemetry_rejected(413));
    // сеть, 5xx и 429 — повтор позже; 401 — не слать совсем (`signed_out` из `to_front`)
    assert!(!telemetry_rejected(429) && !telemetry_rejected(500) && !telemetry_rejected(502) && !telemetry_rejected(401));
  }

  #[test]
  fn social_bridge_only_whitelisted_paths() {
    assert!(catalog_method_ok("catalog/capabilities", &reqwest::Method::GET, false));
    assert!(!catalog_method_ok("catalog/capabilities", &reqwest::Method::POST, false));
    assert!(!catalog_method_ok("catalog/capabilities", &reqwest::Method::GET, true));
    assert!(catalog_method_ok("catalog/itunes", &reqwest::Method::POST, true));
    assert!(!catalog_method_ok("catalog/itunes", &reqwest::Method::GET, false));
    assert!(!catalog_method_ok("catalog/other", &reqwest::Method::POST, true));
    assert!(social_path_ok("catalog/capabilities"));
    assert!(social_path_ok("/catalog/capabilities"));
    assert!(!social_path_ok("catalog/capabilities/other"));
    assert!(!social_path_ok("catalog/capabilities?x=1"));
    assert!(!social_path_ok("catalog/capabilities?"));
    assert!(!social_path_ok("//catalog/capabilities"));
    assert!(social_path_ok("friends/requests"));
    assert!(social_path_ok("/users/mira/relation"));
    assert!(social_path_ok("dm/threads/t1/messages?before=5"));
    assert!(social_path_ok("users/search?q=%40mi"));
    assert!(social_path_ok("public/users/dasha.k"));
    assert!(social_path_ok("users/a..b/relation"));
    assert!(social_path_ok("player/elsewhere"));
    assert!(social_path_ok("player/handoff"));
    assert!(social_path_ok("me/subscription/seats/ann"));
    assert!(!social_path_ok("me/password"));
    assert!(!social_path_ok("me"));
    assert!(social_path_ok("community/listeners?period=week&scope=friends&limit=10"));
    assert!(social_path_ok("groups/public/messages"));
    assert!(social_path_ok("share/p/ab12CD/saved"));
    assert!(social_path_ok("charts"));
    assert!(social_path_ok("inbox?since=1795000000000"));
    assert!(social_path_ok("suggestions/i_abc-DEF_12/answer"));
    assert!(social_path_ok("reactions"));
    for bad in [
      "me",
      "auth/login",
      "integrations/api-key",
      "friends/../me",
      "users//x",
      "https://evil/friends",
      "friends/%2e%2e/services/credentials",
      "friends/.%2E/me",
      "friends\\%2e%2e\\integrations/api-key",
      "users/x/%2e%2e/%2e%2e/auth/sessions",
      "friends/./me",
      "public/me",
      "player/state",
      "player/elsewhere/x",
      "share",
      "share/p/ab12",
      "share/t",
      "friendsX",
      "",
    ] {
      assert!(!social_path_ok(bad), "{bad}");
    }
  }

  #[test]
  fn yandex_verdict_names_the_reason() {
    assert_eq!(yandex_verdict(Some(200), false), (true, String::new()));
    assert_eq!(yandex_verdict(Some(451), false), (false, "HTTP 451".into()));
    assert_eq!(yandex_verdict(Some(503), false), (false, "HTTP 503".into()));
    assert_eq!(yandex_verdict(None, true), (false, "не ответил за 5 с".into()));
    assert_eq!(yandex_verdict(None, false), (false, "нет соединения".into()));
  }

  #[test]
  fn link_code_from_any_form() {
    let code = "AbC_def-0123456789xyz";
    assert_eq!(link_code(&format!("https://try-sonar.ru/auth/{code}")).as_deref(), Some(code));
    assert_eq!(link_code(&format!("sonar://auth/{code}/")).as_deref(), Some(code));
    assert_eq!(link_code(&format!("  {code} ")).as_deref(), Some(code));
    assert_eq!(link_code("https://evil/auth/../x"), None);
    assert_eq!(link_code("short"), None);
  }
}

#[cfg(test)]
mod profile_owner_tests {
  use super::*;
  const SERVER:&str="https://example.invalid/api";

  #[test]
  fn legacy_offline_never_guesses_an_owner_from_cached_user() {
    assert_eq!(resolve_profile_owner(SERVER,&Local::Present("legacy".into()),None),ProfileOwner::Unknown);
    assert_eq!(resolve_profile_owner(SERVER,&Local::Unreadable,None),ProfileOwner::Unknown);
    assert_eq!(resolve_profile_owner(SERVER,&Local::Missing,None),ProfileOwner::Guest);
  }

  #[test]
  fn bound_server_response_proves_owner_only_for_same_session_and_namespace() {
    let make=||profile_owner_binding(SERVER,"test-session-a",&json!({"id":"account-a"}));
    assert_eq!(resolve_profile_owner(SERVER,&Local::Present("test-session-a".into()),make()),
      ProfileOwner::Account{namespace:SERVER.into(),id:"account-a".into()});
    assert_eq!(resolve_profile_owner(SERVER,&Local::Present("test-session-b".into()),make()),ProfileOwner::Unknown);
    assert_eq!(resolve_profile_owner("https://else.invalid/api",&Local::Present("test-session-a".into()),make()),ProfileOwner::Unknown);
    assert!(profile_owner_binding(SERVER,"test-session-a",&json!({"id":""})).is_none());
  }

  #[test]
  fn after_user_cache_write_failure_restart_never_pairs_old_user_with_new_owner() {
    let persisted_after_failed_user_write=json!({"id":"account-a","display_name":"A"});
    let native_binding=profile_owner_binding(SERVER,"test-session-b",&json!({"id":"account-b"}));
    let local=Local::Present("test-session-b".into());
    let owner=resolve_profile_owner(SERVER,&local,native_binding);
    let (confirmed,rendered)=matching_profile_user(owner.clone(),Some(persisted_after_failed_user_write));
    assert_eq!(confirmed,ProfileOwner::Unknown);
    assert!(rendered.is_none());
    assert!(counts_as_signed_in(&local));
    let fresh=json!({"id":"account-b","display_name":"B"});
    assert_eq!(matching_profile_user(owner.clone(),Some(fresh.clone())),(owner,Some(fresh)));
  }

  #[test]
  fn late_network_reply_after_origin_or_generation_change_is_stale() {
    let stamp=ProfileAuthStamp{namespace:SERVER.into(),generation:7};
    assert!(stamp.matches(SERVER,7));
    assert!(!stamp.matches(SERVER,9)); // A -> B -> A, same URL and possible same account ID
    assert!(!stamp.matches("https://else.invalid/api",7));
  }
}
