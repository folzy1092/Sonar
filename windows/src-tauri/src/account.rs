//! Аккаунт Sonar на ПК (API.md §1, SERVER_PROMPT этап 2): вход, регистрация, Telegram, быстрая ссылка,
//! профиль, пароль, устройства.
//!
//! Сессия — только в keyring (`sonar_session`, её же берёт синк `sync.rs`), последний `User` — рядом
//! (`sonar_user`, чтобы экран не мигал до ответа `/me`). Токен во фронт не отдаётся. Адрес API —
//! настройка устройства `sync.server`, без неё — [`DEFAULT_API`] (не зашит намертво: можно сменить).

use std::sync::Mutex;
use std::time::Duration;

use serde::Serialize;
use serde_json::{json, Value};
use tauri::State;

use crate::commands::Db;
use crate::services::Core;
use crate::store::Store;

pub const DEFAULT_API: &str = "https://try-sonar.ru/api";
const SESSION: &str = "sonar_session";
const USER: &str = "sonar_user";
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
    self.status == 403 && self.code == "account_banned"
  }

  fn to_front(&self) -> String {
    if self.status == 401 && self.code == "unauthorized" {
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
pub fn notify_ended(app: &tauri::AppHandle, err: &str) {
  use tauri::Emitter;
  if session_ended(err) {
    log::warn!("аккаунт: окно выходит из Sonar ({})", if err == "signed_out" { "сессии нет" } else { "аккаунт заблокирован" });
    let _ = app.emit("account-ended", err.to_owned());
  }
}

/// Значение заголовка `Authorization` для запроса **беты** (сервер отдаёт бету только своим логинам, 2026-11-26). Окно
/// получает его лишь на время проверки обновления; остальным запросам к серверу окно сессию не показывает.
#[tauri::command]
pub fn account_session_header() -> Option<String> {
  token().map(|t| format!("Bearer {t}"))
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

/// Разбор тела ошибки; не JSON (прокси хостера, 502) — общий текст по коду.
pub fn parse_error(status: u16, body: &str) -> ApiError {
  let v: Value = serde_json::from_str(body).unwrap_or(Value::Null);
  let e = &v["error"];
  let fallback = match status {
    429 => "Слишком много попыток — подожди немного",
    500..=599 => "Сервер Sonar не отвечает — попробуй позже",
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
pub fn device_name(build: u32, computer: &str) -> String {
  let os = if build >= 22000 { "Windows 11" } else { "Windows 10" };
  let pc = computer.trim();
  if pc.is_empty() { os.to_owned() } else { format!("{os} ({pc})") }
}

/// `device` из API.md §1. id — постоянный id установки (`sync_state.device_id`, он же в `op_id` синка).
pub fn device(db: &Mutex<Store>) -> Value {
  #[cfg(windows)]
  let build = windows_version::OsVersion::current().build;
  #[cfg(not(windows))]
  let build = 0; // клиент только под Windows; так крейт собирается для тестов на других системах
  let computer = std::env::var("COMPUTERNAME").unwrap_or_default();
  let id = db.lock().unwrap().device_id().unwrap_or_else(|_| "pc".into());
  let version = env!("CARGO_PKG_VERSION");
  json!({
    "id": id,
    "name": device_name(build, &computer),
    "platform": "windows",
    "os": format!("{} (сборка {build})", if build >= 22000 { "Windows 11" } else { "Windows 10" }),
    "app_version": version,
    "build": version.rsplit('.').next().and_then(|p| p.parse::<u32>().ok()),
  })
}

/// Токен сессии в памяти: Диспетчер учётных данных читался на каждый запрос, и один неудачный вызов (`None`) окно
/// принимало за «сессии нет» — Ctrl+R посреди музыки выкидывал на экран входа (жалоба владельца 2026-12-03).
/// Читаем keyring, пока не получим токен; дальше — только память, её меняют вход и выход.
static TOKEN: Mutex<Option<String>> = Mutex::new(None);

pub(crate) fn token() -> Option<String> {
  let mut cached = TOKEN.lock().unwrap_or_else(|p| p.into_inner());
  if cached.is_none() {
    *cached = crate::secrets::load::<String>(SESSION).filter(|t| !t.is_empty());
  }
  cached.clone()
}

fn signed_in(session: &str, user: &Value) -> Res<()> {
  crate::secrets::save(SESSION, &session.to_owned()).map_err(|e| e.to_string())?;
  *TOKEN.lock().unwrap_or_else(|p| p.into_inner()) = Some(session.to_owned());
  crate::cred_sync::reset(); // другой аккаунт — прошлый обмен входами ни о чём не говорит
  let _ = crate::secrets::save(USER, user);
  crate::live::wake(); // живые события — сразу с новой сессией
  Ok(())
}

fn forget() {
  forget_if(None);
}

/// Выход. `sent` — токен, с которым ушёл запрос, получивший 401: выходим, только если сессия всё ещё та же (поздний
/// 401 со старого токена после нового входа новую сессию не стирает). Замок кэша держится, пока стирается keyring, —
/// параллельный `token()` не перечитает старый токен обратно в память.
fn forget_if(sent: Option<&str>) -> bool {
  {
    let mut cached = TOKEN.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(sent) = sent {
      let current = cached.clone().or_else(|| crate::secrets::load::<String>(SESSION).filter(|t| !t.is_empty()));
      if current.as_deref() != Some(sent) {
        return false;
      }
    }
    let _ = crate::secrets::delete(SESSION);
    *cached = None;
  }
  let _ = crate::secrets::delete(USER);
  crate::cred_sync::reset();
  crate::live::wake(); // вышли — живое соединение рвём сразу
  true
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

/// Ошибка запроса: ответ сервера с кодом — или сеть, офлайн, кривой ответ (уже текстом для фронта).
pub(crate) enum CallError {
  Api(ApiError),
  Other(String),
}

impl CallError {
  pub(crate) fn into_front(self) -> String {
    match self {
      CallError::Api(e) => e.to_front(),
      CallError::Other(s) => s,
    }
  }
}

/// Сбой связи с сервером — в журнал: раздел пути без кодов и id (опрос входа `auth/link/<код>/poll` отдаёт по коду
/// сессию — код в журнал не пишем), ошибка без адреса, один и тот же раздел — не чаще раза в минуту (опрос раз в 2 с).
fn note_unreachable(path: &str, e: reqwest::Error) {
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
  log::warn!("сервер Sonar, {head}/…: {}", crate::net::why(&e.without_url()));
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
  crate::offline::guard().map_err(CallError::Other)?;
  let url = format!("{}/{}", base(db), path.trim_start_matches('/'));
  let mut req = core.sonar().request(method, &url).timeout(timeout);
  let mut sent = None;
  if auth {
    let Some(tok) = token() else {
      log::warn!("аккаунт: локального входа нет — запрос не отправлен");
      return Err(CallError::Other("signed_out".into()));
    };
    req = req.bearer_auth(&tok);
    sent = Some(tok);
  }
  if let Some(b) = body {
    req = req.json(&b);
  }
  let r = req.send().await.map_err(|e| {
    note_unreachable(path, e);
    CallError::Other("Нет связи с сервером Sonar".into())
  })?;
  let status = r.status().as_u16();
  let text = r.text().await.unwrap_or_default();
  if !(200..300).contains(&status) {
    let e = parse_error(status, &text);
    // выходим по тому же условию, по которому окно узнаёт о выходе (`to_front`): 401 от прокси хостера HTML-ом —
    // не повод стирать вход
    if auth && ((e.status == 401 && e.code == "unauthorized") || e.is_banned()) {
      let head = path.trim_start_matches('/').split(['/', '?']).next().unwrap_or("");
      // сессию отозвали или аккаунт заблокирован — локально тоже выходим (при бане токен сервер хранит, но не пускает)
      if forget_if(sent.as_deref()) {
        log::warn!("аккаунт: сервер ответил {} на {head}/… ({}) — выхожу из Sonar", e.status, e.code);
      } else {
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
  let signed = token().is_some();
  AccountStatus { server: base(&db.0), signed_in: signed, user: if signed { crate::secrets::load(USER) } else { None } }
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
  let alive = matches!(core.sonar().get(format!("{root}/health")).timeout(Duration::from_secs(5)).send().await, Ok(r) if r.status().is_success());
  // конфиг — фоном и раз за запуск: ворота входа ждут только `/health`, «Повторить» конфиг не перечитывает
  if alive && !CONFIG_ASKED.swap(true, std::sync::atomic::Ordering::Relaxed) {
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
  Ok(alive)
}

/// `GET /config` за этот запуск уже спрошен (или спрашивается).
static CONFIG_ASKED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// `GET /config`; не ответил или не JSON — `None`, вшитые значения остаются.
async fn server_config(core: &Core, root: &str) -> Option<Value> {
  let r = core.sonar().get(format!("{root}/config")).timeout(Duration::from_secs(5)).send().await.ok()?;
  if !r.status().is_success() {
    return None;
  }
  r.json().await.ok()
}

/// ID приложения Discord из конфига: только цифры (снежинка Discord), иначе не трогаем вшитый.
fn discord_app_id(config: &Value) -> Option<String> {
  let id = config["discord_app_id"].as_str()?.trim();
  (!id.is_empty() && id.len() <= 24 && id.bytes().all(|b| b.is_ascii_digit())).then(|| id.to_owned())
}

async fn auth_with_password(core: &Core, db: &Mutex<Store>, path: &str, login: &str, password: &str) -> Res<Value> {
  let out = call(core, db, reqwest::Method::POST, path, Some(json!({"login": login, "password": password, "device": device(db)})), false).await?;
  let session = out["session"].as_str().ok_or("Сервер не прислал сессию")?;
  signed_in(session, &out["user"])?;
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
  let _ = call(&core, &db.0, reqwest::Method::POST, "auth/logout", None, true).await;
  forget();
  let _ = db.0.lock().unwrap().clear_app_opens(); // открытия этого аккаунта не уйдут от имени следующего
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
pub const SOCIAL_ROOTS: [&str; 15] = [
  "friends", "users", "blocks", "public", "playlists", "dm", "charts", "player", "reactions", "suggestions", "inbox", "community",
  "groups", "share", "me",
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
  // `player` — только чтение «где играло» (`player/elsewhere`): `PUT player/state` фронту через мост не нужен
  match segs[0] {
    "public" => segs.get(1) == Some(&"users"),
    "player" => segs == ["player", "elsewhere"],
    // `me` — только Sonar Deep (`me/subscription`, места, баланс): пароль и устройства — свои команды
    "me" => segs.get(1) == Some(&"subscription"),
    // `share` — только «сохранил к себе» `/p/<код>` (`share/p/<код>/saved`); создать ссылку и прочитать снимок —
    // свои команды (`account_share_*`)
    "share" => segs.len() == 4 && segs[1] == "p" && segs[3] == "saved",
    _ => true,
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
  call(&core, &db.0, m, &path, body, true).await
}

/// Короткая ссылка «Поделиться» (docs/PACK_1.md §2, API.md «Ссылки»): код у сервера; ошибка — фронт делает длинную.
#[tauri::command]
pub async fn account_share(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, body: Value) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::POST, "share", Some(body), true).await
}

/// Снимок плейлиста или альбома по коду ссылки `/p/<код>` (docs/PACK_2.md §7): открыть можно и без входа.
#[tauri::command]
pub async fn account_share_get(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, code: String) -> Res<Value> {
  if code.len() != 7 || !code.bytes().all(|b| b.is_ascii_alphanumeric()) {
    return Err("bad_code".into());
  }
  // «нет такой ссылки» фронт узнаёт по коду, а не по тексту ошибки
  match request(&core, &db.0, reqwest::Method::GET, &format!("share/p/{code}"), None, false, TIMEOUT).await {
    Err(CallError::Api(e)) if e.status == 404 => Err("not_found".into()),
    other => other.map_err(CallError::into_front),
  }
}

/// Путь истории обновлений Windows (`GET /updates/windows/history`, API.md §8): значения проверены — в запрос уходит
/// только версия, канал и двухбуквенный язык. `None` — что-то не так.
pub fn update_history_path(since: &str, channel: &str, lang: &str) -> Option<String> {
  let since_ok = since.is_empty() || (since.len() <= 32 && since.bytes().all(|b| b.is_ascii_alphanumeric() || b"+.-".contains(&b)));
  let lang_ok = lang.len() == 2 && lang.bytes().all(|b| b.is_ascii_lowercase());
  if !since_ok || !lang_ok || !matches!(channel, "release" | "beta" | "stable") {
    return None;
  }
  Some(format!("updates/windows/history?since={since}&channel={channel}&lang={lang}"))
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
  let user = call(&core, &db.0, reqwest::Method::GET, "me", None, true).await?;
  let _ = crate::secrets::save(USER, &user);
  Ok(user)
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
  let user = call(&core, &db.0, reqwest::Method::PATCH, "me", Some(Value::Object(body)), true).await?;
  let _ = crate::secrets::save(USER, &user);
  Ok(user)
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
fn take_session(out: Value) -> Res<Value> {
  if let Some(session) = out["session"].as_str() {
    signed_in(session, &out["user"])?;
  }
  Ok(json!({"status": out["status"], "user": out["user"]}))
}

#[tauri::command]
pub async fn account_tg_poll(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, id: String) -> Res<Value> {
  let out = call(&core, &db.0, reqwest::Method::GET, &format!("auth/telegram/poll/{}", urlencoding::encode(&id)), None, token().is_some()).await?;
  take_session(out)
}

/// Войти с помощью другого устройства: ссылка + код (QR — на стороне фронта не нужен, ссылка и бот).
#[tauri::command]
pub async fn account_link_create(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  call(&core, &db.0, reqwest::Method::POST, "auth/link", Some(json!({"device": device(&db.0)})), false).await
}

#[tauri::command]
pub async fn account_link_poll(core: State<'_, std::sync::Arc<Core>>, db: State<'_, Db>, code: String) -> Res<Value> {
  let out = call(&core, &db.0, reqwest::Method::GET, &format!("auth/link/{}/poll", urlencoding::encode(&code)), None, false).await?;
  take_session(out)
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

  #[test]
  fn eq_ids_are_short_lower_hex() {
    assert!(valid_eq_id("0123456789ab"));
    assert!(!valid_eq_id("0123456789AB"), "сервер отдаёт строчные — заглавные не наши");
    assert!(!valid_eq_id("../etc/passw"));
    assert!(!valid_eq_id("0123456789a"));
  }

  #[test]
  fn update_history_path_takes_only_known_values() {
    assert_eq!(update_history_path("0.3.12", "release", "ru").as_deref(), Some("updates/windows/history?since=0.3.12&channel=release&lang=ru"));
    assert_eq!(update_history_path("", "beta", "en").as_deref(), Some("updates/windows/history?since=&channel=beta&lang=en"));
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
  fn parses_server_errors() {
    let e = parse_error(409, r#"{"error":{"code":"login_taken","message":"Логин уже занят"}}"#);
    assert_eq!(e, ApiError { status: 409, code: "login_taken".into(), message: "Логин уже занят".into(), until: None, reason: None });
    assert_eq!(parse_error(502, "<html>").message, "Сервер Sonar не отвечает — попробуй позже");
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
  fn social_bridge_only_whitelisted_paths() {
    assert!(social_path_ok("friends/requests"));
    assert!(social_path_ok("/users/mira/relation"));
    assert!(social_path_ok("dm/threads/t1/messages?before=5"));
    assert!(social_path_ok("users/search?q=%40mi"));
    assert!(social_path_ok("public/users/dasha.k"));
    assert!(social_path_ok("users/a..b/relation"));
    assert!(social_path_ok("player/elsewhere"));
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
