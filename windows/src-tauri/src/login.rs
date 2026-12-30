//! Подключение сервисов в один клик (SPEC §4.3а): Sonar открывает окно входа самого сервиса,
//! пользователь входит как обычно, а ключи Sonar забирает сам и окно закрывает.
//! - Яндекс: OAuth «токен в адресе» (`response_type=token`) с client_id приложения Яндекс Музыки —
//!   после входа страница уходит на адрес с `#access_token=y0_…`, его и перехватываем.
//! - SoundCloud: обычная страница входа; после входа сайт ставит cookie `oauth_token`, её читаем
//!   раз в секунду. client_id — публичный, с сайта (как в selfbot).
//! - YouTube Music: вход Google с возвратом на music.youtube.com; после входа у music.youtube.com
//!   появляется cookie `SAPISID` — весь набор cookie сайта уходит в keyring (подпись запросов —
//!   `providers/youtube/auth.rs`). Google может не пустить во встроенное окно — тогда cookie вставляют
//!   вручную в «Сервисах».
//! Окно закрыли, не войдя, — ошибка «Вход отменён». Ждём не больше 10 минут.
//!
//! Браузер по умолчанию (просьба владельца 2026-11-16): Яндекс — вход по коду (OAuth device flow того
//! же клиента Яндекс Музыки): Sonar показывает короткий код и открывает `ya.ru/device` в браузере,
//! который выбран в Windows, и сам забирает токен, когда код подтвердят. SoundCloud так не умеет (своего OAuth-приложения с адресом возврата у нас нет, а
//! cookie чужого браузера не прочитать) — у него остаётся окно входа SoundCloud внутри Sonar.
//! «Отмена» (`cancel`) обрывает ожидание любого входа через браузер.

use crate::providers::{soundcloud, yandex, youtube};
use crate::cred_sync::Session as CredentialSession;
use crate::services::{Core, ScSilent as Silent, ServiceStatus};
use anyhow::{anyhow, bail, Result};
use std::sync::Arc;
use std::time::Duration;
use tauri::webview::NewWindowResponse;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use tauri::{AppHandle, Emitter, Manager, Url, WebviewUrl, WebviewWindow, WebviewWindowBuilder, WindowEvent};
use tokio::sync::mpsc;

/// client_id приложения Яндекс Музыки для OAuth (так входят официальный клиент и yandex-music-api).
const YM_CLIENT_ID: &str = "23cabbbdc6cd418abb4b39c32c41195d";
/// Его публичный секрет (тот же, что в yandex-music-api) — нужен для обмена кода устройства на токен.
const YM_CLIENT_SECRET: &str = "53bc75238f0c4d08a118e51fe9203300";

/// Поколение входа через браузер: «Отмена» и новый вход его меняют — старое ожидание видит это и
/// заканчивается.
static LOGIN_GEN: AtomicU64 = AtomicU64::new(0);

/// Начать вход через браузер: вернёт номер, по которому ожидание поймёт, что его отменили.
pub fn begin() -> u64 {
  LOGIN_GEN.fetch_add(1, Ordering::SeqCst) + 1
}

pub fn cancelled(attempt: u64) -> bool {
  LOGIN_GEN.load(Ordering::SeqCst) != attempt
}

/// «Отмена» в настройках — ждать вход больше не нужно.
pub fn cancel() {
  LOGIN_GEN.fetch_add(1, Ordering::SeqCst);
}

/// Открыть адрес в системном браузере.
pub fn open_in_browser(url: &str) -> Result<()> {
  if !url.starts_with("https://") || !Url::parse(url).is_ok_and(|u| u.has_host()) {
    bail!("можно открыть только https-ссылку");
  }
  #[cfg(windows)]
  {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    std::process::Command::new("rundll32").args(["url.dll,FileProtocolHandler", url]).creation_flags(CREATE_NO_WINDOW).spawn()?;
  }
  #[cfg(target_os = "macos")]
  crate::macos::system::open(std::ffi::OsStr::new(url), false)?;
  #[cfg(not(any(windows, target_os = "macos")))]
  bail!("не удалось открыть браузер");
  Ok(())
}

/// Код для входа на `ya.ru/device` — интерфейс показывает его, пока ждём (событие `login:code`).
#[derive(serde::Serialize, Clone)]
pub struct DeviceCode {
  pub service: &'static str,
  pub code: String,
  pub url: String,
  pub expires_in: u64,
}

/// Яндекс через браузер по умолчанию: код устройства → `ya.ru/device` → ждём подтверждения → токен.
/// Не удалось даже получить код (сеть, Яндекс отключил вход по коду) — `Ok(None)`, тогда вход
/// откроется прежним окном.
pub(crate) async fn yandex_device(app: &AppHandle, core: &Arc<Core>, device_id: &str, ticket:u64, session:&CredentialSession<'_>) -> Result<Option<ServiceStatus>> {
  let attempt = begin();
  core.check_yandex_login(ticket, session)?;
  let started = core
    .http()
    .post("https://oauth.yandex.ru/device/code")
    .form(&[("client_id", YM_CLIENT_ID), ("device_id", device_id), ("device_name", if cfg!(target_os = "macos") { "Sonar (macOS)" } else { "Sonar (Windows)" })])
    .send()
    .await;
  let Ok(r) = started else { return Ok(None) };
  let Ok(v) = r.json::<serde_json::Value>().await else { return Ok(None) };
  let (Some(device_code), Some(user_code)) = (v["device_code"].as_str(), v["user_code"].as_str()) else {
    log::warn!("Яндекс: вход по коду недоступен");
    return Ok(None);
  };
  let url = v["verification_url"].as_str().unwrap_or("https://ya.ru/device").to_owned();
  let expires = v["expires_in"].as_u64().unwrap_or(300);
  let mut interval = v["interval"].as_u64().unwrap_or(5).max(2);
  let _ = app.emit("login:code", DeviceCode { service: "yandex", code: user_code.to_owned(), url: url.clone(), expires_in: expires });
  if crate::offline::is_on() { bail!(crate::offline::MESSAGE); }
  // При ошибке открытия код и ссылка всё равно доступны в Sonar.
  if open_in_browser(&url).is_err() { log::warn!("Яндекс: системный браузер не открылся"); }
  let deadline = tokio::time::Instant::now() + Duration::from_secs(expires);
  let token = loop {
    tokio::time::sleep(Duration::from_secs(interval)).await;
    if crate::offline::is_on() { bail!(crate::offline::MESSAGE); }
    if cancelled(attempt) { bail!("Вход отменён"); }
    core.check_yandex_login(ticket, session)?;
    if tokio::time::Instant::now() > deadline {
      bail!("Код устарел — нажми «Войти через Яндекс» ещё раз");
    }
    let r = core
      .http()
      .post("https://oauth.yandex.ru/token")
      .form(&[("grant_type", "device_code"), ("code", device_code), ("client_id", YM_CLIENT_ID), ("client_secret", YM_CLIENT_SECRET)])
      .send()
      .await;
    let Ok(r) = r else { continue };
    let Ok(v) = r.json::<serde_json::Value>().await else { continue };
    if let Some(t) = v["access_token"].as_str().filter(|t| !t.is_empty()) {
      break t.to_owned();
    }
    match v["error"].as_str() {
      Some("authorization_pending") | None => {}
      Some("slow_down") => interval += 2,
      Some("expired_token") => bail!("Код устарел — нажми «Войти через Яндекс» ещё раз"),
      Some("access_denied") => bail!("Вход отменён"),
      Some(e) => bail!("Яндекс не пустил: {e}"),
    }
  };
  if cancelled(attempt) {
    bail!("Вход отменён");
  }
  core.connect_yandex_started(yandex::Creds { token }, ticket, session).await.map(Some)
}
const WAIT: Duration = Duration::from_secs(600);

/// `#access_token=…&…` → токен.
pub fn token_from_url(url: &Url) -> Option<String> {
  let frag = url.fragment()?;
  frag
    .split('&')
    .find_map(|kv| kv.strip_prefix("access_token="))
    .filter(|t| !t.is_empty())
    .map(|t| urlencoding::decode(t).map(|c| c.into_owned()).unwrap_or_else(|_| t.to_owned()))
}

/// Служебный адрес, на который страница окна входа сообщает о себе: `…/close` — закрыть (Esc),
/// `…/device-check` — SoundCloud показал «Проверку устройства».
const CHROME_HOST: &str = "sonar-login.invalid";

/// Окно входа — с системной рамкой (владелец 2026-11-30, PACK_3 §7): своя полоса тащила окно через
/// `start_dragging`, а на Windows это модальный цикл перемещения, который держал Win и Alt+Tab.
/// Скрипт только прячет полосы прокрутки и закрывает окно по Esc. Страница сервиса чужая, IPC Tauri
/// в ней нет — о себе она сообщает переходом на служебный адрес, `on_navigation` его отменяет.
const CHROME_JS: &str = r#"(() => {
  if (window.top !== window) return;
  const css = 'html,body{scrollbar-width:none!important}::-webkit-scrollbar{display:none!important}';
  const mount = () => {
    // свой лист стилей через CSSOM: строгий CSP страницы (без 'unsafe-inline') не режет его, в отличие от <style>
    try {
      const sheet = new CSSStyleSheet();
      sheet.replaceSync(css);
      document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
    } catch (_) {
      const st = document.createElement('style');
      st.textContent = css;
      document.documentElement.appendChild(st);
    }
  };
  addEventListener('keydown', (e) => { if (e.key === 'Escape') location.href = 'https://sonar-login.invalid/close'; }, true);
  if (document.readyState === 'loading') addEventListener('DOMContentLoaded', mount); else mount();
})();"#;

/// Только для скрытого окна тихого входа: «Проверка устройства» SoundCloud (антибот DataDome —
/// кадр с captcha-delivery.com) в скрытом окне не проходится, о ней надо честно написать в журнал.
const DEVICE_CHECK_JS: &str = r#"(() => {
  if (window.top !== window) return;
  const found = () => document.querySelector('[src*="captcha-delivery.com"]');
  const report = () => { location.href = 'https://sonar-login.invalid/device-check'; };
  const seen = new MutationObserver(() => {
    if (!found()) return;
    seen.disconnect();
    report();
  });
  // кадр уже в разметке с сервера — наблюдатель его не увидит, проверяем сразу
  const start = () => found() ? report() : seen.observe(document.documentElement, { childList: true, subtree: true });
  if (document.documentElement) start(); else addEventListener('DOMContentLoaded', start);
})();"#;

#[derive(Debug, PartialEq, Eq)]
enum ChromeAction {
  Close,
  DeviceCheck,
}

/// Служебный адрес страницы окна входа (или None — обычный переход).
fn chrome_action(url: &Url) -> Option<ChromeAction> {
  if url.host_str() != Some(CHROME_HOST) {
    return None;
  }
  Some(if url.path() == "/device-check" { ChromeAction::DeviceCheck } else { ChromeAction::Close })
}

/// Размер окна входа в логических пикселях.
const LOGIN_W: f64 = 480.0;
const LOGIN_H: f64 = 720.0;

/// WebView2 на мониторе с масштабом не 100 % берёт границы от первого размера и рисует страницу
/// в четверти окна до первого WM_SIZE (PACK_3 §2.2): после показа дёргаем размер ещё раз.
fn settle_size(w: &WebviewWindow) {
  if cfg!(target_os = "macos") { return; }
  let w = w.clone();
  tokio::spawn(async move {
    for (i, ms) in [60u64, 300].into_iter().enumerate() {
      tokio::time::sleep(Duration::from_millis(ms)).await;
      let _ = w.set_size(tauri::LogicalSize::new(LOGIN_W + 1.0, LOGIN_H));
      let _ = w.set_size(tauri::LogicalSize::new(LOGIN_W, LOGIN_H));
      if i == 0 {
        let _ = w.center();
      }
    }
  });
}

/// Сколько ждать, пока прежнее окно с тем же label закроется (закрытие асинхронное).
const LABEL_FREE_WAIT: Duration = Duration::from_secs(3);

/// Закрыть прежнее окно с этим label и дождаться, пока label освободится: иначе build падает
/// с «a webview with label … already exists» (PACK_3 §2.3).
async fn free_label(app: &AppHandle, label: &str) {
  let Some(old) = app.get_webview_window(label) else { return };
  let _ = old.destroy();
  let deadline = tokio::time::Instant::now() + LABEL_FREE_WAIT;
  while app.get_webview_window(label).is_some() && tokio::time::Instant::now() < deadline {
    tokio::time::sleep(Duration::from_millis(100)).await;
  }
}

/// Папка данных WebView2 окон входа (вход на сайтах сервисов живёт в ней, а не в главном окне).
#[cfg(not(target_os = "macos"))]
fn profile_dir(app: &AppHandle) -> Result<std::path::PathBuf> {
  Ok(app.path().app_local_data_dir()?.join("login-webview"))
}

fn site_cookies(window: &WebviewWindow, url: &Url) -> tauri::Result<Vec<tauri::webview::Cookie<'static>>> {
  #[cfg(target_os = "macos")]
  { crate::macos::login::cookies(window, url) }
  #[cfg(not(target_os = "macos"))]
  { window.cookies_for_url(url.clone()) }
}

const WIPE_LABEL: &str = "login-wipe";
/// Сколько ждать, пока WebView2 сотрёт cookie (удаление идёт в фоне — проверяем повторным чтением).
const WIPE_WAIT: Duration = Duration::from_secs(5);

/// Адреса сайтов сервиса, cookie которых стираются при отключении (`key` — как в реестре сервисов).
fn login_site_urls(key: &str) -> &'static [&'static str] {
  match key {
    "soundcloud" => &["https://soundcloud.com/", "https://api-auth.soundcloud.com/"],
    "yandex" => &["https://yandex.ru/", "https://passport.yandex.ru/", "https://oauth.yandex.ru/", "https://ya.ru/"],
    "spotify" => &["https://accounts.spotify.com/", "https://open.spotify.com/", "https://www.spotify.com/"],
    "youtube" => &["https://music.youtube.com/", "https://www.youtube.com/", "https://accounts.google.com/", "https://www.google.com/"],
    _ => &[],
  }
}

/// Какие адреса стирать при отключении сервиса `key`: только сайты этого сервиса. Пусто — у сервиса
/// нет входа на сайте (например, `local`): не стираем ничего. Профиль окон входа общий, поэтому чужие
/// сайты (прежде всего SoundCloud, на входе которого держится тихое обновление токена) сюда не попадают.
fn wipe_targets(key: &str) -> Vec<Url> {
  login_site_urls(key).iter().filter_map(|u| Url::parse(u).ok()).collect()
}

/// «Выйти на сайте» сервиса: стереть cookie сайтов этого сервиса в профиле окон входа (`login-webview`),
/// чтобы следующее окно входа открылось на чистой странице. Остальные сайты профиля не трогаем.
/// Не стёрлось (или cookie не прочитались) — ошибка: вызывающий не должен считать вход стёртым.
pub async fn wipe_site_login(app: &AppHandle, key: &str) -> Result<()> {
  let urls = wipe_targets(key);
  if urls.is_empty() {
    return Ok(());
  }
  free_label(app, WIPE_LABEL).await;
  let builder = WebviewWindowBuilder::new(app, WIPE_LABEL, WebviewUrl::External(Url::parse("about:blank")?));
  #[cfg(target_os = "macos")]
  let builder = crate::macos::login::profile(app, builder, key);
  #[cfg(not(target_os = "macos"))]
  let builder = builder.data_directory(profile_dir(app)?);
  let w = builder
    .title("Sonar")
    .visible(false)
    .focused(false)
    .skip_taskbar(true)
    .build()?;
  let done = wipe_cookies(&w, &urls, key).await;
  let _ = w.destroy();
  done
}

/// Читает cookie адресов, удаляет каждую по имени, домену и пути и перечитывает, пока не станет пусто.
async fn wipe_cookies(w: &WebviewWindow, urls: &[Url], key: &str) -> Result<()> {
  let deadline = tokio::time::Instant::now() + WIPE_WAIT;
  loop {
    #[cfg(target_os = "macos")]
    let left = crate::macos::login::cookies_to_remove(w, urls)
      .map_err(|e| anyhow!("не удалось прочитать cookie сайта {key}: {e}"))?;
    #[cfg(not(target_os = "macos"))]
    let mut left = Vec::new();
    #[cfg(not(target_os = "macos"))]
    for u in urls {
      let found = w.cookies_for_url(u.clone()).map_err(|e| anyhow!("не удалось прочитать cookie сайта {key}: {e}"))?;
      left.extend(found);
    }
    if left.is_empty() {
      return Ok(());
    }
    if tokio::time::Instant::now() > deadline {
      bail!("cookie сайта {key} не стёрлись за {} с", WIPE_WAIT.as_secs());
    }
    for c in left {
      w.delete_cookie(c).map_err(|e| anyhow!("не удалось стереть cookie сайта {key}: {e}"))?;
    }
    tokio::time::sleep(Duration::from_millis(200)).await;
  }
}

/// Решение по переходу в окне входа: `Some(итог)` — вход закончен (значение или отмена), `None` — идём дальше.
type NavOutcome = Box<dyn Fn(&Url) -> Option<Option<String>> + Send + 'static>;

/// `device_check` — только у скрытого окна тихого входа: поднимается, если SoundCloud просит проверку устройства.
async fn window<'a>(
  app: &'a AppHandle,
  label: &str,
  title: &str,
  url: &str,
  tx: mpsc::UnboundedSender<Option<String>>,
  outcome: Option<NavOutcome>,
  device_check: Option<Arc<AtomicBool>>,
) -> Result<WebviewWindowBuilder<'a, tauri::Wry, AppHandle>> {
  free_label(app, label).await;
  if crate::offline::is_on() { bail!(crate::offline::MESSAGE); }
  let url = Url::parse(url)?;
  // Своя папка данных WebView2: у главного окна свои флаги браузера, а два окна с разными флагами
  // на одной папке WebView2 не создаёт (HRESULT 0x8007139F). Вход сохраняется в этой папке.
  let builder = WebviewWindowBuilder::new(app, label, WebviewUrl::External(url));
  #[cfg(target_os = "macos")]
  let builder = crate::macos::login::profile(app, builder, label.trim_start_matches("login-"));
  #[cfg(not(target_os = "macos"))]
  let builder = builder.data_directory(profile_dir(app)?);
  let mut b = builder
    .title(title)
    .inner_size(LOGIN_W, LOGIN_H)
    .min_inner_size(400.0, 560.0)
    .center()
    .focused(true)
    .decorations(true)
    .initialization_script(CHROME_JS);
  if device_check.is_some() {
    b = b.initialization_script(DEVICE_CHECK_JS);
  }
  let b = b
    .on_navigation(move |u| {
      match chrome_action(u) {
        Some(ChromeAction::Close) => {
          let _ = tx.send(None);
          return false;
        }
        Some(ChromeAction::DeviceCheck) => {
          if let Some(flag) = &device_check {
            flag.store(true, Ordering::Relaxed);
          }
          return false;
        }
        None => {}
      }
      if let Some(f) = &outcome {
        if let Some(result) = f(u) {
          let _ = tx.send(result);
          return false;
        }
      }
      true
    })
    // Вход через Apple / Google / Facebook открывается всплывающим окном (`window.open`) и
    // возвращает результат через `window.opener`. Без обработчика WebView2 такие окна режет —
    // SoundCloud пишет «Please enable popup windows». Разрешаем: окно открывается в том же
    // окружении WebView2, а после входа закрывается само.
    .on_new_window(|_url, _features| NewWindowResponse::Allow);
  // Фоновая проверка сессии не должна сама открывать окна на рабочем столе.
  #[cfg(target_os = "macos")]
  let b = if label == SC_SILENT_LABEL { b.on_new_window(|_, _| NewWindowResponse::Deny) } else { b };
  Ok(b)
}

/// Закрыли окно — сообщить ожидающему.
fn on_close(w: &WebviewWindow, tx: mpsc::UnboundedSender<Option<String>>) {
  w.on_window_event(move |e| {
    if matches!(e, WindowEvent::Destroyed) {
      let _ = tx.send(None);
    }
  });
}

async fn wait(rx: &mut mpsc::UnboundedReceiver<Option<String>>) -> Result<String> {
  let mut connection = crate::offline::NetworkLease::new();
  let Some(result) = connection.run(tokio::time::timeout(WAIT, rx.recv())).await else {
    bail!(crate::offline::MESSAGE);
  };
  match result {
    Ok(Some(Some(v))) => Ok(v),
    Ok(_) => bail!("Вход отменён — окно закрыто"),
    Err(_) => bail!("Вход не завершён за 10 минут"),
  }
}

// Во время перехода страницы WebKit может на один опрос потерять URL или cookie.
// Не оставляем открытое окно с уже прекратившимся опросом до десятиминутного таймаута.
async fn probe_login<E>(interval: Duration, mut probe: impl FnMut() -> std::result::Result<Option<String>, E>) -> Result<String> {
  let mut failures = 0;
  loop {
    tokio::time::sleep(interval).await;
    match probe() {
      Ok(Some(value)) => return Ok(value),
      Ok(None) => failures = 0,
      Err(_) => {
        failures += 1;
        if failures >= 5 { bail!("Не удалось проверить"); }
      }
    }
  }
}

pub(crate) async fn yandex(app: AppHandle, core: Arc<Core>, ticket:u64, session:&CredentialSession<'_>) -> Result<ServiceStatus> {
  core.check_yandex_login(ticket, session)?;
  let (tx, mut rx) = mpsc::unbounded_channel::<Option<String>>();
  let url = format!("https://oauth.yandex.ru/authorize?response_type=token&client_id={YM_CLIENT_ID}");
  // токен в адресе — вход закончен, дальше на music.yandex.ru не идём
  let outcome: NavOutcome = Box::new(|u| token_from_url(u).map(Some));
  let w = window(&app, "login-yandex", "Вход в Яндекс Музыку", &url, tx.clone(), Some(outcome), None).await?.build()?;
  settle_size(&w);
  on_close(&w, tx.clone());
  // на случай, если адрес с токеном пришёл без события навигации — проверяем текущий адрес
  let token = tokio::select! {
    result = wait(&mut rx) => result,
    result = probe_login(Duration::from_millis(700), || w.url().map(|u| token_from_url(&u))) => result,
  };
  let _ = w.close();
  let token = token?;
  core.connect_yandex_started(yandex::Creds { token }, ticket, session).await
}

/// Окно входа сервиса: ждём, пока на `cookie_url` появится cookie `name` (её значение и вернём).
async fn wait_cookie(app: &AppHandle, label: &str, title: &str, url: &str, cookie_url: &str, name: &'static str) -> Result<String> {
  let (tx, mut rx) = mpsc::unbounded_channel::<Option<String>>();
  let cookie_url = Url::parse(cookie_url)?;
  let builder = window(app, label, title, url, tx.clone(), None, None).await?;
  #[cfg(target_os = "macos")]
  let popups = crate::macos::login::SoundCloudPopups::new();
  #[cfg(target_os = "macos")]
  let builder = if label == "login-soundcloud" { popups.attach(app, builder) } else { builder };
  let w = builder.build()?;
  settle_size(&w);
  on_close(&w, tx.clone());
  let value = tokio::select! {
    result = wait(&mut rx) => result,
    result = probe_login(Duration::from_secs(1), || {
      site_cookies(&w, &cookie_url).map(|cookies| cookies.into_iter()
        .find(|c| c.name() == name && !c.value().is_empty()).map(|c| c.value().to_owned()))
    }) => result,
  };
  #[cfg(target_os = "macos")]
  drop(popups);
  let _ = w.close();
  value
}

pub async fn soundcloud(app: AppHandle, core: Arc<Core>) -> Result<ServiceStatus> {
  let token = wait_cookie(&app, "login-soundcloud", "Вход в SoundCloud", "https://soundcloud.com/signin", "https://soundcloud.com/", "oauth_token").await?;
  let client_id = soundcloud::public_client_id(&core.http())
    .await
    .map_err(|e| anyhow!("Вошёл, но не нашёл client_id SoundCloud: {e}"))?;
  core.connect_soundcloud(soundcloud::Creds { client_id, oauth_token: Some(token) }).await
}

/// Сколько скрытое окно ждёт обновлённую cookie входа SoundCloud.
const SC_SILENT_WAIT: Duration = Duration::from_secs(20);
const SC_SILENT_LABEL: &str = "login-soundcloud-silent";
const SC_SITE: &str = "https://soundcloud.com/";
/// Сколько отдавать готовый исход тихого входа следующим запросам с тем же отклонённым токеном.
const SC_SILENT_REUSE: Duration = Duration::from_secs(30);

type SilentMemo = Option<(tokio::time::Instant, Option<String>, Silent)>;

/// Одна попытка тихого входа на всё приложение: пока идёт, остальные ждут и получают её исход.
fn silent_gate() -> &'static tokio::sync::Mutex<SilentMemo> {
  static GATE: std::sync::OnceLock<tokio::sync::Mutex<SilentMemo>> = std::sync::OnceLock::new();
  GATE.get_or_init(|| tokio::sync::Mutex::new(None))
}

/// Тихий вход SoundCloud (services/sc_repair.rs): скрытое окно soundcloud.com с той же папкой
/// WebView, где живёт вход, — сайт сам обновляет `oauth_token`. Ждём значение, отличное от
/// прежнего; исход — честно, что увидели (`Silent`).
pub async fn soundcloud_silent(app: AppHandle, old: Option<String>) -> Silent {
  let mut memo = silent_gate().lock().await;
  if let Some((at, prev_old, out)) = memo.as_ref() {
    if *prev_old == old && at.elapsed() < SC_SILENT_REUSE {
      return out.clone();
    }
  }
  let out = silent_attempt(&app, old.as_deref()).await;
  *memo = Some((tokio::time::Instant::now(), old, out.clone()));
  out
}

async fn silent_attempt(app: &AppHandle, old: Option<&str>) -> Silent {
  let (tx, _rx) = mpsc::unbounded_channel::<Option<String>>();
  let check = Arc::new(AtomicBool::new(false));
  let built = match window(app, SC_SILENT_LABEL, "SoundCloud", SC_SITE, tx, None, Some(check.clone())).await {
    Ok(b) => b.visible(false).focused(false).skip_taskbar(true).build().map_err(anyhow::Error::from),
    Err(e) => Err(e),
  };
  let w = match built {
    Ok(w) => w,
    Err(e) => {
      log::warn!("SoundCloud: скрытое окно входа не открылось: {e}");
      return Silent::WindowFailed;
    }
  };
  let Ok(site) = Url::parse(SC_SITE) else {
    let _ = w.destroy();
    return Silent::WindowFailed;
  };
  let deadline = tokio::time::Instant::now() + SC_SILENT_WAIT;
  let mut seen_same = false;
  let mut fresh = None;
  // «Проверку устройства» не бросаем сразу: иногда она проходит сама за пару секунд
  while !crate::offline::is_on() && tokio::time::Instant::now() < deadline {
    tokio::time::sleep(Duration::from_secs(1)).await;
    let Ok(cookies) = site_cookies(&w, &site) else { break };
    match cookies.iter().find(|c| c.name() == "oauth_token" && !c.value().is_empty()) {
      Some(c) if Some(c.value()) != old => {
        fresh = Some(c.value().to_owned());
        break;
      }
      Some(_) => seen_same = true,
      None => {}
    }
  }
  let _ = w.destroy();
  silent_outcome(fresh, check.load(Ordering::Relaxed), seen_same)
}

/// Итог скрытого окна: новый токен важнее всего, потом — проверка устройства, потом — та же cookie.
fn silent_outcome(fresh: Option<String>, device_check: bool, seen_same: bool) -> Silent {
  match fresh {
    Some(t) => Silent::Fresh(t),
    None if device_check => Silent::DeviceCheck,
    None if seen_same => Silent::Same,
    None => Silent::NoCookie,
  }
}

/// Страница входа Google, после неё — music.youtube.com.
const YT_LOGIN_URL: &str = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F";

/// Cookie music.youtube.com одной строкой — только когда вход уже есть (`SAPISID` на месте).
fn yt_cookie_header<'a>(pairs: impl IntoIterator<Item = (&'a str, &'a str)>) -> Option<String> {
  let joined = pairs.into_iter().filter(|(k, v)| !k.is_empty() && !v.is_empty()).map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("; ");
  youtube::auth::sapisid(&joined).map(|_| joined.clone())
}

/// Сколько раз подряд можно не прочитать cookie (окно как раз уходит на другую страницу),
/// прежде чем сдаться с понятной ошибкой.
const YT_COOKIE_READ_ATTEMPTS: u32 = 5;
const YT_COOKIE_READ_FAILED: &str = "Не удалось прочитать cookie YouTube Music — вставь cookie вручную в «Сервисах»";

pub async fn youtube(app: AppHandle, core: Arc<Core>) -> Result<ServiceStatus> {
  let (tx, mut rx) = mpsc::unbounded_channel::<Option<String>>();
  let w = window(&app, "login-youtube", "Вход в YouTube Music", YT_LOGIN_URL, tx.clone(), None, None).await?.build()?;
  settle_size(&w);
  on_close(&w, tx.clone());
  let poll_w = w.clone();
  let read_failed = Arc::new(std::sync::atomic::AtomicBool::new(false));
  let poll_failed = read_failed.clone();
  let poll = tokio::spawn(async move {
    let site = Url::parse(youtube::auth::ORIGIN).expect("url");
    let mut errors = 0;
    loop {
      tokio::time::sleep(Duration::from_secs(1)).await;
      // ждём, пока окно вернётся на music.youtube.com: cookie там уже полные
      let on_site = poll_w.url().is_ok_and(|u| u.host_str() == site.host_str());
      if !on_site {
        continue;
      }
      match site_cookies(&poll_w, &site) {
        Ok(cookies) => {
          errors = 0;
          if let Some(c) = yt_cookie_header(cookies.iter().map(|c| (c.name(), c.value()))) {
            let _ = tx.send(Some(c));
            break;
          }
        }
        // в тексте ошибки WebView2 cookie нет, только причина
        Err(e) => {
          errors += 1;
          log::warn!("вход YouTube Music: cookie не прочитались ({errors}/{YT_COOKIE_READ_ATTEMPTS}): {e}");
          if errors >= YT_COOKIE_READ_ATTEMPTS {
            poll_failed.store(true, std::sync::atomic::Ordering::Relaxed);
            let _ = tx.send(None);
            break;
          }
        }
      }
    }
  });
  let cookie = wait(&mut rx).await;
  poll.abort();
  let _ = w.close();
  if read_failed.load(std::sync::atomic::Ordering::Relaxed) {
    bail!(YT_COOKIE_READ_FAILED);
  }
  core.connect_youtube(&cookie?).await
}

/// Spotify: вход на accounts.spotify.com, ключ — cookie `sp_dc` веб-плеера open.spotify.com.
pub async fn spotify(app: AppHandle, core: Arc<Core>) -> Result<ServiceStatus> {
  let sp_dc = wait_cookie(&app, "login-spotify", "Вход в Spotify", SPOTIFY_LOGIN, "https://open.spotify.com/", "sp_dc").await?;
  core.connect_spotify(&sp_dc).await
}

/// После входа Spotify сам ведёт в веб-плеер — там и появляется `sp_dc`.
const SPOTIFY_LOGIN: &str = "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F";

#[cfg(test)]
mod tests {
  #[tokio::test]
  async fn auth_probe_recovers_after_navigation_and_reports_a_permanent_error() {
    let mut attempts = 0;
    let value = probe_login(Duration::ZERO, || {
      attempts += 1;
      match attempts {
        1..=4 | 6..=9 => Err(()),
        5 => Ok(None),
        _ => Ok(Some("fixture".to_owned())),
      }
    }).await.unwrap();
    assert_eq!(value, "fixture");
    assert!(probe_login(Duration::ZERO, || Err(())).await.is_err());
  }

  #[test]
  fn chrome_addresses() {
    use super::ChromeAction;
    let u = |s: &str| super::Url::parse(s).unwrap();
    assert_eq!(super::chrome_action(&u("https://sonar-login.invalid/close")), Some(ChromeAction::Close));
    assert_eq!(super::chrome_action(&u("https://sonar-login.invalid/device-check")), Some(ChromeAction::DeviceCheck));
    // перетаскивания больше нет: старый адрес просто закрывает, но никогда не тащит окно
    assert_eq!(super::chrome_action(&u("https://sonar-login.invalid/drag")), Some(ChromeAction::Close));
    assert_eq!(super::chrome_action(&u("https://accounts.spotify.com/device-check")), None);
  }

  #[test]
  fn no_drag_left_in_page_scripts() {
    assert!(!super::CHROME_JS.contains("drag"));
    assert!(!super::CHROME_JS.contains("captcha"));
    assert!(super::DEVICE_CHECK_JS.contains("captcha-delivery.com"));
  }

  #[test]
  fn silent_outcome_is_honest() {
    use super::{silent_outcome, Silent};
    assert_eq!(silent_outcome(Some("t".into()), true, true), Silent::Fresh("t".into()));
    assert_eq!(silent_outcome(None, true, true), Silent::DeviceCheck);
    assert_eq!(silent_outcome(None, false, true), Silent::Same);
    assert_eq!(silent_outcome(None, false, false), Silent::NoCookie);
  }

  use super::*;

  #[test]
  fn every_login_service_has_site_urls() {
    for key in ["soundcloud", "yandex", "spotify", "youtube"] {
      let urls = login_site_urls(key);
      assert!(!urls.is_empty(), "{key}");
      assert!(urls.iter().all(|u| Url::parse(u).is_ok() && u.starts_with("https://")), "{key}");
    }
    assert!(login_site_urls("local").is_empty());
    assert!(login_site_urls("sc").is_empty(), "ждём ключ из реестра, а не короткий id");
  }

  #[test]
  fn wipe_touches_only_the_service_sites() {
    let hosts = |key: &str| wipe_targets(key).iter().filter_map(|u| u.host_str().map(str::to_owned)).collect::<Vec<_>>();
    assert!(wipe_targets("local").is_empty());
    assert!(wipe_targets("unknown").is_empty());
    for key in ["spotify", "yandex", "youtube"] {
      assert!(!wipe_targets(key).is_empty(), "{key}");
      assert!(hosts(key).iter().all(|h| !h.contains("soundcloud")), "{key} не должен стирать SoundCloud");
    }
    assert!(hosts("spotify").iter().all(|h| h.ends_with("spotify.com")));
    assert!(hosts("soundcloud").iter().all(|h| h.ends_with("soundcloud.com")));
    assert_eq!(wipe_targets("soundcloud").len(), 2);
  }

  #[test]
  fn yt_cookie_needs_sapisid() {
    assert_eq!(yt_cookie_header([("SID", "1"), ("SAPISID", "a"), ("", "x"), ("HSID", "")]).as_deref(), Some("SID=1; SAPISID=a"));
    assert_eq!(yt_cookie_header([("__Secure-3PAPISID", "b")]).as_deref(), Some("__Secure-3PAPISID=b"));
    assert_eq!(yt_cookie_header([("SID", "1"), ("VISITOR_INFO1_LIVE", "v")]), None);
  }

  #[test]
  fn token_in_fragment() {
    let u = Url::parse("https://music.yandex.ru/#access_token=y0_AbC%2Bd&token_type=bearer&expires_in=31536000").unwrap();
    assert_eq!(token_from_url(&u).as_deref(), Some("y0_AbC+d"));
    assert_eq!(token_from_url(&Url::parse("https://music.yandex.ru/").unwrap()), None);
    assert_eq!(token_from_url(&Url::parse("https://x.ru/#access_token=").unwrap()), None);
  }
}
