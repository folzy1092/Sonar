//! Проверка и установка обновления из Rust. Окно получает только отображаемые поля и прогресс,
//! без метаданных проверки, адреса файла, токена сессии и скачанного установщика.
use std::path::PathBuf;
use std::time::Duration;

use serde::Serialize;
use sha2::{Digest, Sha256};
use tauri::{AppHandle, Manager, State, ipc::Channel};
use tauri_plugin_updater::{Update, UpdaterExt};
use time::{OffsetDateTime, format_description::well_known::Rfc3339};
use tokio::sync::Mutex;

use crate::signed_updates::{Error as SignedError, SignedFeed, Trust, VerifiedUpdate};

const ORIGIN: &str = "https://try-sonar.ru";
const CHECK_TIMEOUT: Duration = Duration::from_secs(20);
const DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(15 * 60);
const MAX_FEED_BYTES: usize = 256 * 1024;
// Окно различает причины по коду `update:<код>:` в начале текста (`humanError` в updater.svelte.ts), а не по словам в нём:
// mismatch — не сошлись подпись или содержимое файла; expired / replaced — решение просрочено, снято или заменено;
// network — нет связи; scope / not_ready — изменилась область (аккаунт, канал) или проверенное решение уже не годится.
const NETWORK: &str = "update:network: Update network request failed";
const SIGNATURE: &str = "update:mismatch: Update signature verification failed";
const CONTEXT: &str = "update:scope: Update scope changed; check again";
const NOT_READY: &str = "update:not_ready: Update is no longer ready; check again";

type Res<T> = Result<T, String>;

#[derive(Default)]
pub(crate) struct Updates(Mutex<Option<Candidate>>);

struct Binding {
  channel: String,
  reviewed: bool, // distinct source, still signed as channel beta
  account_id: Option<String>,
  session_hash: Option<[u8; 32]>,
}

impl Binding {
  fn from_session(channel: String, account_id: Option<String>, token: Option<&str>, reviewed: bool) -> Res<Self> {
    if !matches!(channel.as_str(), "release" | "beta" | "dev")
      || account_id.is_some() && token.is_none()
      || reviewed && (channel != "beta" || account_id.is_none())
    {
      return Err(CONTEXT.into());
    }
    Ok(Self { channel, account_id, reviewed, session_hash: session_hash(token) })
  }

  fn validate_source(&self, app: &AppHandle, requested: bool) -> Res<()> {
    let db = app.state::<crate::commands::Db>();
    if self.session_hash.is_some() && crate::account::base(&db.0) != crate::account::DEFAULT_API {
      return Err(CONTEXT.into());
    }
    let pref = db.0.lock().map_err(|_| CONTEXT)?.setting("update.reviewed_account").map_err(|_| CONTEXT)?;
    let opted = pref.as_ref().and_then(serde_json::Value::as_str);
    if !matches_reviewed_binding(self.reviewed, requested, self.account_id.as_deref(), opted) {
      return Err(CONTEXT.into());
    }
    Ok(())
  }

  fn check(&self, channel: &str, account_id: Option<&str>) -> Res<()> {
    let token = crate::account::token();
    if self.channel != channel || self.account_id.as_deref() != account_id
      || self.session_hash != session_hash(token.as_deref())
    {
      return Err(CONTEXT.into());
    }
    Ok(())
  }
}

fn matches_reviewed_binding(bound: bool, requested: bool, account: Option<&str>, opted: Option<&str>) -> bool {
  let active = account.is_some_and(|id| !id.is_empty() && opted == Some(id));
  bound == requested && bound == active
}

fn feed_kind(channel: &str, reviewed: bool) -> &'static str {
  if reviewed { "reviewed" } else if channel == "dev" { "selected" } else { "signed" }
}

fn accepted_source_mode(channel: &str, reviewed: bool, pinned: bool) -> bool {
  if reviewed { channel == "beta" && !pinned } else { channel != "dev" || pinned }
}

fn session_hash(token: Option<&str>) -> Option<[u8; 32]> {
  token.map(|secret| Sha256::digest(secret.as_bytes()).into())
}

struct Candidate {
  binding: Binding,
  update: Update,
  policy: Option<VerifiedUpdate>,
  downloaded: Option<Vec<u8>>,
}

impl Candidate {
  fn check_context(&self, app: &AppHandle, channel: &str, account_id: Option<&str>) -> Res<()> {
    self.binding.validate_source(app, self.binding.reviewed)?;
    self.binding.check(channel, account_id)?;
    if let Some(policy) = &self.policy {
      policy.check_context(account_id, channel, &installed(app), now_ms()).map_err(message)?;
      policy.accept_revision(&revisions_path(app)?).map_err(message)?;
    }
    Ok(())
  }

  /// После загрузки. Срок решения (15 минут) мог кончиться, пока качался большой файл: тогда берём свежее подписанное
  /// решение тем же путём, что и первичная проверка, и продолжаем, только если оно про тот же файл. Нет свежего,
  /// оно про другой файл или нет связи — ошибка со своим кодом, не «подпись не сошлась».
  async fn confirm_after_download(&mut self, app: &AppHandle, channel: &str, account_id: Option<&str>) -> Res<()> {
    let expired = match &self.policy {
      Some(policy) => tolerate_expiry(policy.check_context(account_id, channel, &installed(app), now_ms()))?,
      None => false,
    };
    if !expired && self.binding.channel != "dev" && !self.binding.reviewed {
      return self.check_context(app, channel, account_id);
    }
    self.binding.validate_source(app, self.binding.reviewed)?;
    self.binding.check(channel, account_id)?;
    crate::offline::guard()?;
    let trust = Trust::embedded().map_err(message)?.ok_or(SIGNATURE)?;
    let token = crate::account::token();
    let checked = check_signed(app, &trust, &self.binding, "ru", token.as_deref()).await?;
    let (update, fresh) = checked.map_or((None, None), |(update, policy, _)| (Some(update), policy));
    let renewed = self.policy.as_ref().ok_or(NOT_READY)?.renew(fresh).map_err(message)?;
    let update = update.ok_or_else(|| message(SignedError::Replaced))?;
    self.binding.validate_source(app, self.binding.reviewed)?;
    self.binding.check(channel, account_id)?;
    renewed.check_context(account_id, channel, &installed(app), now_ms()).map_err(message)?;
    crate::offline::guard()?;
    self.update = update;
    self.policy = Some(renewed);
    Ok(())
  }
}

#[derive(Serialize)]
pub(crate) struct UpdateDetails {
  pub(crate) version: String,
  pub(crate) date: String,
  pub(crate) notes: Option<String>,
  pub(crate) has_range_notes: bool,
  pub(crate) mandatory: bool,
  pub(crate) pinned: bool,
}

#[derive(Serialize)]
#[serde(tag = "event", content = "data")]
pub(crate) enum DownloadEvent {
  #[serde(rename_all = "camelCase")]
  Started { content_length: Option<u64> },
  #[serde(rename_all = "camelCase")]
  Progress { chunk_length: usize },
  Finished,
}

#[tauri::command]
pub(crate) fn signed_update_enabled() -> Res<bool> {
  Trust::embedded().map(|trust| trust.is_some()).map_err(message)
}

/// Server-computed UI capability only. Never return credentials, and never query with a custom-origin session.
#[tauri::command]
pub(crate) async fn signed_update_reviewed_capability(app: AppHandle) -> Res<bool> {
  crate::offline::guard()?;
  let db = app.state::<crate::commands::Db>();
  if crate::account::base(&db.0) != crate::account::DEFAULT_API { return Ok(false); }
  let Some(token) = crate::account::token() else { return Ok(false) };
  let mut response = crate::net::update_client().get(format!("{ORIGIN}/api/updates/capabilities"))
    .timeout(CHECK_TIMEOUT).bearer_auth(&token).send().await.map_err(|e| crate::account::sonar_request_error("updates", e))?;
  if matches!(response.status().as_u16(), 401 | 403) { return Ok(false); }
  if response.status().is_server_error() { return Err(crate::account::SONAR_SERVER_ERROR.into()); }
  if !response.status().is_success() { return Err("Сервер Sonar ответил ошибкой".into()); }
  let mut data = Vec::new();
  while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK)? {
    if chunk.len() > 4096 - data.len() { return Err(NETWORK.into()); }
    data.extend_from_slice(&chunk);
  }
  crate::offline::guard()?;
  if crate::account::token().as_ref() != Some(&token) || crate::account::base(&db.0) != crate::account::DEFAULT_API {
    return Err(CONTEXT.into());
  }
  serde_json::from_slice::<serde_json::Value>(&data).ok().and_then(|v| v["reviewed_beta"].as_bool())
    .ok_or_else(|| NETWORK.to_owned())
}

#[tauri::command]
pub(crate) async fn signed_update_check(
  app: AppHandle, state: State<'_, Updates>, channel: String, lang: String, account_id: Option<String>, reviewed: Option<bool>,
) -> Res<Option<UpdateDetails>> {
  crate::offline::guard()?;
  let mut state = state.0.lock().await;
  crate::offline::guard()?;
  let previous = state.take();
  let trust = Trust::embedded().map_err(message)?;
  let token = crate::account::token();
  if trust.is_some() && account_id.is_some() != token.is_some() {
    return Err(CONTEXT.into());
  }
  let binding = Binding::from_session(channel, account_id, token.as_deref(), reviewed.unwrap_or(false))?;
  binding.validate_source(&app, binding.reviewed)?;
  if binding.channel == "dev" || binding.reviewed {
    if binding.account_id.is_none() || token.is_none() { return Err(CONTEXT.into()); }
    if trust.is_none() { return Err(SIGNATURE.into()); }
  }
  let lang = match lang.as_str() {
    "en" | "uk" | "es" | "de" | "pl" => lang.as_str(),
    _ => "ru",
  };
  let candidate = match &trust {
    Some(trust) => check_signed(&app, trust, &binding, lang, token.as_deref()).await?,
    None => check_legacy(&app, &binding, lang, token.as_deref()).await?,
  };
  let Some((update, policy, details)) = candidate else { return Ok(None) };
  binding.check(&binding.channel, binding.account_id.as_deref())?;
  binding.validate_source(&app, binding.reviewed)?;
  let downloaded = policy.as_ref().and_then(|policy| {
    let previous = previous?;
    previous.binding.validate_source(&app, binding.reviewed).ok()?;
    previous.binding.check(&binding.channel, binding.account_id.as_deref()).ok()?;
    let bytes = previous.downloaded?;
    policy.verify_bytes(&bytes).ok()?;
    update.verify(&bytes).ok()?;
    Some(bytes)
  });
  *state = Some(Candidate { binding, update, policy, downloaded });
  Ok(Some(details))
}

async fn check_signed(
  app: &AppHandle, trust: &Trust, binding: &Binding, lang: &str, token: Option<&str>,
) -> Res<Option<(Update, Option<VerifiedUpdate>, UpdateDetails)>> {
  let installed = installed(app);
  let client = crate::net::update_client();
  binding.validate_source(app, binding.reviewed)?;
  let kind = feed_kind(&binding.channel, binding.reviewed);
  let request = client.get(format!("{ORIGIN}/api/updates/{kind}/{}/{}.json", crate::desktop::PLATFORM, binding.channel))
    .query(&[("installed", installed.as_str()), ("lang", lang)])
    .timeout(CHECK_TIMEOUT);
  let request = if let Some(token) = token { request.bearer_auth(token) } else { request };
  let mut response = request.send().await.map_err(|e| crate::account::sonar_request_error("updates", e))?;
  binding.validate_source(app, binding.reviewed)?;
  binding.check(&binding.channel, binding.account_id.as_deref())?;
  crate::offline::guard()?;
  if binding.reviewed && response.status() == reqwest::StatusCode::FORBIDDEN { return Err("update:reviewed_denied: Subscription no longer active".into()); }
  if response.status() == reqwest::StatusCode::NO_CONTENT {
    return Ok(None);
  }
  if response.status() != reqwest::StatusCode::OK {
    return Err(if response.status().is_server_error() { crate::account::SONAR_SERVER_ERROR }
      else if response.status() == reqwest::StatusCode::NOT_FOUND { "Update feed not found" } else { "Сервер Sonar ответил ошибкой" }.into());
  }

  let mut bytes = Vec::new();
  while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK)? {
    crate::offline::guard()?;
    if chunk.len() > MAX_FEED_BYTES - bytes.len() {
      return Err(SIGNATURE.into());
    }
    bytes.extend_from_slice(&chunk);
  }
  let feed: SignedFeed = serde_json::from_slice(&bytes).map_err(|_| SIGNATURE)?;
  let policy = trust.verify(
    &feed, binding.account_id.as_deref(), &binding.channel, &installed, now_ms(),
  ).map_err(message)?;
  binding.check(&binding.channel, binding.account_id.as_deref())?;
  if !accepted_source_mode(&binding.channel, binding.reviewed, policy.pinned) { return Err(CONTEXT.into()); }
  policy.accept_revision(&revisions_path(app)?).map_err(message)?;
  if rejected_prerelease(&policy.version.to_string(), &binding.channel, policy.pinned) {
    return Ok(None);
  }

  let date = timestamp(policy.published_at)?;
  let pinned = policy.pinned;
  let published = (policy.published_at / 1000) as i64;
  let updater = app.updater_builder()
    .version_comparator(move |current, release| {
      crate::build_info::should_update(&current, &release.version, Some(published), pinned)
    })
    .build().map_err(|_| SIGNATURE)?;
  let Some(update) = updater.restore_update(policy.tauri_manifest(&feed)).map_err(|_| SIGNATURE)? else {
    return Ok(None);
  };
  let details = UpdateDetails {
    version: update.version.clone(), date, notes: feed.notes, has_range_notes: feed.notes_scope.as_deref() == Some("installed_range"), mandatory: policy.mandatory, pinned,
  };
  Ok(Some((update, Some(policy), details)))
}

async fn check_legacy(
  app: &AppHandle, binding: &Binding, lang: &str, token: Option<&str>,
) -> Res<Option<(Update, Option<VerifiedUpdate>, UpdateDetails)>> {
  // Переходная сборка читает старую ленту Tauri только при отсутствии обоих встроенных наборов ключей.
  let mut builder = app.updater_builder()
    .header("X-Sonar-Channel", binding.channel.as_str()).map_err(|_| NETWORK)?
    .header("X-Sonar-Installed", installed(app)).map_err(|_| NETWORK)?
    .header("X-Sonar-Lang", lang).map_err(|_| NETWORK)?
    .timeout(CHECK_TIMEOUT)
    .configure_client(|client| client.redirect(reqwest::redirect::Policy::custom(|redirect| {
      // Первый адрес GitHub — тег нашего репозитория. GitHub переводит его на собственное
      // файловое хранилище, остальные перенаправления для ленты и файла не нужны.
      if redirect.previous().len() == 1
        && redirect.previous().first().is_some_and(legacy_github_asset)
        && is_https_origin(redirect.url())
        && matches!(redirect.url().host_str(), Some("release-assets.githubusercontent.com" | "objects.githubusercontent.com"))
      {
        redirect.follow()
      } else {
        redirect.stop()
      }
    })));
  if let Some(token) = token {
    builder = builder.header("Authorization", format!("Bearer {token}")).map_err(|_| NETWORK)?;
  }
  let updater = builder.build().map_err(|_| NETWORK)?;
  let candidate = tokio::select! {
    result = updater.check() => result.map_err(|error| {
      if matches!(error, tauri_plugin_updater::Error::ReleaseNotFound) { "Update feed not found" } else { NETWORK }
    })?,
    error = until_offline() => return Err(error),
  };
  let Some(mut update) = candidate else {
    return Ok(None);
  };
  let pinned = update.raw_json.get("pinned").and_then(serde_json::Value::as_bool) == Some(true);
  if rejected_prerelease(&update.version, &binding.channel, pinned) {
    return Ok(None);
  }
  if !legacy_url_allowed(&update.download_url, &binding.channel, &update.version, crate::desktop::CURRENT) {
    return Err(SIGNATURE.into());
  }
  // Для прежней dev-ленты GitHub получает загрузку без учётных данных Sonar.
  if update.download_url.host_str() != Some("try-sonar.ru") {
    update.headers.clear();
  }
  let date = update.date.map(|date| date.format(&Rfc3339)).transpose().map_err(|_| SIGNATURE)?;
  let details = UpdateDetails {
    version: update.version.clone(), date: date.unwrap_or_default(), notes: update.body.clone(),
    has_range_notes: update.raw_json.get("notes_scope").and_then(serde_json::Value::as_str) == Some("installed_range"),
    mandatory: !pinned && below_legacy_minimum(&app.package_info().version, &update.raw_json), pinned,
  };
  update.timeout = Some(DOWNLOAD_TIMEOUT);
  Ok(Some((update, None, details)))
}

fn legacy_url_allowed(url: &url::Url, channel: &str, version: &str, desktop: crate::desktop::Desktop) -> bool {
  if desktop.platform == "macos" {
    if !is_https_origin(url) || url.host_str() != Some("try-sonar.ru") || semver::Version::parse(version).is_err() {
      return false;
    }
    let path = url.path().replace("%2B", "+");
    return ["release", "beta"].iter().any(|source| {
      (*source == "release" || channel == "beta") &&
        path == format!("/downloads/{source}/{}{version}/{}", desktop.tag, desktop.package)
    });
  }
  (is_https_origin(url) && url.host_str() == Some("try-sonar.ru") && url.path().starts_with("/downloads/"))
    || (channel == "dev" && legacy_github_asset(url))
}

fn legacy_github_asset(url: &url::Url) -> bool {
  is_https_origin(url) && url.host_str() == Some("github.com")
    && url.path().starts_with("/folzy1092/Sonar/releases/download/")
}

fn is_https_origin(url: &url::Url) -> bool {
  url.scheme() == "https" && url.port_or_known_default() == Some(443)
    && url.username().is_empty() && url.password().is_none() && url.fragment().is_none()
}

fn below_legacy_minimum(current: &semver::Version, feed: &serde_json::Value) -> bool {
  let Some(minimum) = feed.get("minimum_version").and_then(serde_json::Value::as_str)
    .and_then(|value| semver::Version::parse(value).ok()) else { return false };
  minimum.pre.is_empty() && minimum.build.is_empty()
    && (current.major, current.minor, current.patch) < (minimum.major, minimum.minor, minimum.patch)
}

fn rejected_prerelease(version: &str, channel: &str, pinned: bool) -> bool {
  let version = version.to_ascii_lowercase();
  channel == "release" && !pinned
    && ["-alpha", "-beta", "-rc", "-pre", "-dev"].iter().any(|marker| version.contains(marker))
}

#[tauri::command]
pub(crate) async fn signed_update_download(
  app: AppHandle, state: State<'_, Updates>, channel: String, account_id: Option<String>,
  on_progress: Channel<DownloadEvent>, reviewed: Option<bool>,
) -> Res<()> {
  crate::offline::guard()?;
  let mut state = state.0.lock().await;
  crate::offline::guard()?;
  let current = state.as_mut().ok_or(NOT_READY)?;
  current.binding.validate_source(&app, reviewed.unwrap_or(false))?;
  if channel == "dev" || current.binding.reviewed {
    current.confirm_after_download(&app, &channel, account_id.as_deref()).await?;
  } else {
    current.check_context(&app, &channel, account_id.as_deref())?;
  }
  if let Some(bytes) = &current.downloaded {
    let _ = on_progress.send(DownloadEvent::Started { content_length: Some(bytes.len() as u64) });
    let _ = on_progress.send(DownloadEvent::Progress { chunk_length: bytes.len() });
    let _ = on_progress.send(DownloadEvent::Finished);
    return Ok(());
  }

  let bytes = if let Some(policy) = &current.policy {
    download_signed(policy, &on_progress).await?
  } else {
    download_legacy(&current.update, &on_progress).await?
  };
  current.confirm_after_download(&app, &channel, account_id.as_deref()).await?;
  if let Some(policy) = &current.policy {
    policy.verify_bytes(&bytes).map_err(message)?;
  }
  current.update.verify(&bytes).map_err(|_| SIGNATURE)?;
  current.downloaded = Some(bytes);
  let _ = on_progress.send(DownloadEvent::Finished);
  Ok(())
}

async fn download_signed(policy: &VerifiedUpdate, tx: &Channel<DownloadEvent>) -> Res<Vec<u8>> {
  let mut response = crate::net::update_client().get(policy.url.clone())
    .header(reqwest::header::ACCEPT_ENCODING, "identity")
    .timeout(DOWNLOAD_TIMEOUT).send().await.map_err(|_| NETWORK)?;
  if response.status() != reqwest::StatusCode::OK {
    return Err(NETWORK.into());
  }
  if response.content_length().is_some_and(|size| size != policy.size) {
    return Err(SIGNATURE.into());
  }
  let _ = tx.send(DownloadEvent::Started { content_length: Some(policy.size) });
  let mut bytes = Vec::new();
  while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK)? {
    crate::offline::guard()?;
    if chunk.len() as u64 > policy.size - bytes.len() as u64 {
      return Err(SIGNATURE.into());
    }
    bytes.extend_from_slice(&chunk);
    let _ = tx.send(DownloadEvent::Progress { chunk_length: chunk.len() });
  }
  policy.verify_bytes(&bytes).map_err(|_| SIGNATURE)?;
  Ok(bytes)
}

async fn download_legacy(update: &Update, tx: &Channel<DownloadEvent>) -> Res<Vec<u8>> {
  let mut first = true;
  let download = update.download(|chunk_length, content_length| {
    if first {
      first = false;
      let _ = tx.send(DownloadEvent::Started { content_length });
    }
    let _ = tx.send(DownloadEvent::Progress { chunk_length });
  }, || ());
  tokio::select! {
    result = download => result.map_err(|error| {
      if matches!(error, tauri_plugin_updater::Error::Reqwest(_) | tauri_plugin_updater::Error::Network(_)) {
        NETWORK.into()
      } else {
        SIGNATURE.into()
      }
    }),
    error = until_offline() => Err(error),
  }
}

async fn until_offline() -> String {
  loop {
    tokio::time::sleep(Duration::from_millis(200)).await;
    if let Err(message) = crate::offline::guard() {
      return message;
    }
  }
}

#[tauri::command]
pub(crate) async fn signed_update_install(
  app: AppHandle, state: State<'_, Updates>, channel: String, account_id: Option<String>, reviewed: Option<bool>,
) -> Res<()> {
  let mut state = state.0.lock().await;
  let current = state.as_mut().ok_or(NOT_READY)?;
  current.binding.validate_source(&app, reviewed.unwrap_or(false))?;
  let bytes = current.downloaded.take().ok_or(NOT_READY)?;
  current.binding.check(&channel, account_id.as_deref())?;
  if let Some(policy) = &current.policy {
    // Срок решения (15 минут) мог кончиться между загрузкой и нажатием «Установить»: это не ошибка, свежее решение
    // запрашиваем ниже в любом случае. Остальные несоответствия области по-прежнему останавливают установку.
    let expired = tolerate_expiry(policy.check_context(account_id.as_deref(), &channel, &installed(&app), now_ms()))?;
    if !expired {
      policy.accept_revision(&revisions_path(&app)?).map_err(message)?;
    }
    policy.verify_bytes(&bytes).map_err(message)?;
    // Перед запуском проверяем отзыв или смену назначения. Уже скачанный файл используем
    // только если свежий ответ по-прежнему предлагает тот же артефакт (id, SHA-256, размер).
    crate::offline::guard()?;
    let trust = Trust::embedded().map_err(message)?.ok_or(SIGNATURE)?;
    let token = crate::account::token();
    let checked = check_signed(&app, &trust, &current.binding, "ru", token.as_deref()).await?;
    let (update, fresh) = checked.map_or((None, None), |(update, policy, _)| (Some(update), policy));
    let fresh = policy.renew(fresh).map_err(message)?;
    let update = update.ok_or_else(|| message(SignedError::Replaced))?;
    fresh.verify_bytes(&bytes).map_err(message)?;
    current.binding.validate_source(&app, reviewed.unwrap_or(false))?;
    current.binding.check(&channel, account_id.as_deref())?;
    fresh.check_context(account_id.as_deref(), &channel, &installed(&app), now_ms()).map_err(message)?;
    crate::offline::guard()?;
    return update.install(bytes).map_err(|_| SIGNATURE.into());
  }
  current.update.install(bytes).map_err(|_| SIGNATURE.into())
}

/// Просроченное решение — не ошибка там, где всё равно берём свежее (после загрузки и перед установкой):
/// `true` — срок вышел, нужно свежее решение; любое другое несоответствие (область, ревизия) — ошибка с кодом.
fn tolerate_expiry(check: Result<(), SignedError>) -> Res<bool> {
  match check {
    Ok(()) => Ok(false),
    Err(SignedError::Expired) => Ok(true),
    Err(error) => Err(message(error)),
  }
}

fn installed(app: &AppHandle) -> String {
  app.package_info().version.to_string()
}

fn revisions_path(app: &AppHandle) -> Res<PathBuf> {
  app.path().app_data_dir().map(|dir| dir.join("update-revisions.db"))
    .map_err(|_| "Update revisions directory is unavailable".into())
}

fn timestamp(ms: u64) -> Res<String> {
  OffsetDateTime::from_unix_timestamp_nanos(i128::from(ms) * 1_000_000)
    .map_err(|_| SIGNATURE)?.format(&Rfc3339).map_err(|_| SIGNATURE.into())
}

fn now_ms() -> u64 {
  crate::store::now_ms().max(0) as u64
}

/// Текст ошибки с кодом причины для окна (см. комментарий у `NETWORK`).
fn message(error: SignedError) -> String {
  let code = match error {
    SignedError::Expired => "expired",
    SignedError::Replaced | SignedError::Revision => "replaced",
    SignedError::Scope => "scope",
    SignedError::Signature | SignedError::Metadata | SignedError::Content | SignedError::Configuration => "mismatch",
    SignedError::Storage => return error.to_string(),
  };
  format!("update:{code}: {error}")
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn reviewed_source_is_not_the_tester_feed_and_requires_matching_device_opt_in() {
    assert!(!accepted_source_mode("beta", true, true));
    assert!(accepted_source_mode("beta", true, false));
    assert!(accepted_source_mode("beta", false, true)); // existing tester/admin pin
    assert!(!accepted_source_mode("dev", false, false));
    assert_eq!(feed_kind("beta", true), "reviewed");
    assert_eq!(feed_kind("beta", false), "signed");
    assert_eq!(feed_kind("dev", false), "selected");
    assert!(matches_reviewed_binding(true, true, Some("A"), Some("A")));
    assert!(!matches_reviewed_binding(true, true, Some("B"), Some("A")));
    assert!(!matches_reviewed_binding(true, false, Some("A"), Some("A")));
    assert!(!matches_reviewed_binding(false, false, Some("A"), Some("A")));
    assert!(!matches_reviewed_binding(true, true, None, None));
    assert!(Binding::from_session("release".into(), Some("A".into()), Some("test"), true).is_err());
    assert!(Binding::from_session("beta".into(), None, None, true).is_err());
  }

  #[test]
  fn expired_decision_goes_to_a_fresh_one_on_install_other_scope_errors_stop() {
    assert_eq!(tolerate_expiry(Ok(())), Ok(false));
    assert_eq!(tolerate_expiry(Err(SignedError::Expired)), Ok(true));
    assert!(tolerate_expiry(Err(SignedError::Scope)).unwrap_err().starts_with("update:scope:"));
    assert!(tolerate_expiry(Err(SignedError::Revision)).unwrap_err().starts_with("update:replaced:"));
  }

  #[test]
  fn error_codes_separate_expiry_replacement_and_mismatch() {
    assert!(message(SignedError::Expired).starts_with("update:expired:"));
    assert!(message(SignedError::Replaced).starts_with("update:replaced:"));
    assert!(message(SignedError::Revision).starts_with("update:replaced:"));
    assert!(message(SignedError::Content).starts_with("update:mismatch:"));
    assert!(message(SignedError::Signature).starts_with("update:mismatch:"));
    assert!(SIGNATURE.starts_with("update:mismatch:"));
    assert!(NETWORK.starts_with("update:network:"));
    // «нет свежего решения» — это замена, а не ошибка подписи
    assert!(!message(SignedError::Replaced).starts_with("update:mismatch:"));
  }

  #[test]
  fn legacy_minimum_ignores_build_and_only_accepts_plain_minimum() {
    let current = semver::Version::parse("1.2.3+4").unwrap();
    assert!(below_legacy_minimum(&current, &serde_json::json!({"minimum_version": "1.3.0"})));
    assert!(!below_legacy_minimum(&current, &serde_json::json!({"minimum_version": "1.2.3"})));
    assert!(!below_legacy_minimum(&current, &serde_json::json!({"minimum_version": "1.3.0-beta.1"})));
  }

  #[test]
  fn release_checks_keep_manual_assignment_and_reject_prerelease() {
    assert!(rejected_prerelease("1.2.3-Beta.1+4", "release", false));
    assert!(!rejected_prerelease("1.2.3-beta.1+4", "release", true));
    assert!(!rejected_prerelease("1.2.3-beta.1+4", "beta", false));
    assert!(!rejected_prerelease("1.2.3+4", "release", false));
  }

  #[test]
  fn mac_legacy_feed_accepts_only_the_same_universal_package_and_version() {
    let valid = |path: &str| legacy_url_allowed(&url::Url::parse(&format!("https://try-sonar.ru/downloads/{path}")).unwrap(),
                                                "release", "1.2.3+4", crate::desktop::MACOS);
    assert!(valid("release/macos-v1.2.3%2B4/Sonar.app.tar.gz"));
    assert!(!valid("release/windows-v1.2.3+4/Sonar-setup.exe"));
    assert!(!valid("release/macos-v1.2.3+5/Sonar.app.tar.gz"));
    assert!(!valid("beta/macos-v1.2.3+4/Sonar.app.tar.gz"));
    assert!(!valid("release/macos-v1.2.3+4/Sonar.dmg"));
  }

  #[test]
  fn dev_is_the_only_channel_with_legacy_github_downloads() {
    let parse = |value| url::Url::parse(value).unwrap();
    let github = parse("https://github.com/folzy1092/Sonar/releases/download/windows-v1.2.3/Sonar-setup.exe");
    let permitted = parse("https://try-sonar.ru/downloads/release/windows-v1.2.3/Sonar-setup.exe");
    let wrong = parse("https://github.com/another/repo/releases/download/windows-v1.2.3/Sonar-setup.exe");
    assert!(legacy_url_allowed(&permitted, "release", "1.2.3", crate::desktop::WINDOWS));
    assert!(legacy_url_allowed(&github, "dev", "1.2.3", crate::desktop::WINDOWS));
    assert!(!legacy_url_allowed(&github, "beta", "1.2.3", crate::desktop::WINDOWS));
    assert!(!legacy_url_allowed(&wrong, "dev", "1.2.3", crate::desktop::WINDOWS));
  }
}
