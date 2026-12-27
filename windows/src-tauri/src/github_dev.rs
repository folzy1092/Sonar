//! Канал «Только мне» (`dev`) на Windows: сборки CI берутся прямо из GitHub Releases открытого репозитория, без сервера
//! Sonar (контракт — docs/UPDATE_CHANNELS.md). Ни проверка, ни скачивание к try-sonar.ru не обращаются, токенов и cookies
//! нет: сервер лежит, а GitHub доступен — канал работает.
//!
//! Порядок: список релизов (анонимно, `User-Agent: Sonar-Updater`, 15 с на запрос, вся проверка не дольше 45 с) →
//! теги `windows-v<X.Y.Z>+<N>` без черновиков, с загруженными установщиком (`digest` обязателен) и `.sig` → самый
//! большой `N` выше установленного, коммит которого уже в `main` (compare API, не больше трёх проверок) → при вшитых
//! ключах CI обязательна подпись `sonar-artifact.jws` (те же JWS, что у подписанной ленты, без решения сервера) →
//! скачивание только по HTTPS с перенаправлениями на хосты GitHub из списка → размер и SHA-256 сверяются с `digest`,
//! подпись Tauri (`.sig`, ключ из tauri.conf.json) проверяет сам Tauri перед установкой. Откат не ставится.
//!
//! Окну уходят только отображаемые поля; ошибки — кодом `update:<код>:` в начале текста (`humanUpdateError` в
//! update-core.ts): offline, github_unavailable, rate_limited:<минуты>, no_builds, verification_failed, timeout.
use std::time::Duration;

use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tauri::{AppHandle, State, ipc::Channel};
use tauri_plugin_updater::{Update, UpdaterExt};
use tokio::sync::Mutex;
use url::Url;

use crate::signed_updates::Trust;
use crate::update_commands::{DownloadEvent, UpdateDetails};

const REPO_API: &str = "https://api.github.com/repos/folzy1092/Sonar";
const DOWNLOADS: &str = "https://github.com/folzy1092/Sonar/releases/download/";
const USER_AGENT: &str = "Sonar-Updater";
const GITHUB_JSON: &str = "application/vnd.github+json";
const REQUEST_TIMEOUT: Duration = Duration::from_secs(15);
const CHECK_TIMEOUT: Duration = Duration::from_secs(45);
const DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(15 * 60);
/// Сколько самых новых кандидатов проверяем на «уже в main».
const MAX_BRANCH_CHECKS: usize = 3;
const MAX_REDIRECTS: usize = 5;
/// Перенаправления файла релиза: сам GitHub и его файловые хранилища.
const REDIRECT_HOSTS: &[&str] = &["github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"];
const MAX_LIST_BYTES: usize = 4 * 1024 * 1024;
/// Ответ compare у коммита из `main` маленький (ни коммитов, ни файлов); огромный — значит, ветка разошлась.
const MAX_COMPARE_BYTES: usize = 1024 * 1024;
const MAX_FILE_BYTES: u64 = 200 * 1024 * 1024;
const MAX_SIGNATURE_BYTES: u64 = 64 * 1024;
const MAX_JWS_BYTES: u64 = 16 * 1024;
const JWS_NAME: &str = "sonar-artifact.jws";
const NOT_READY: &str = "update:not_ready: Update is no longer ready; check again";

type Res<T> = Result<T, String>;

/// Причины, которые окно различает (docs/UPDATE_CHANNELS.md «Ошибки, которые клиент различает»).
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum DevError {
  Offline,
  GithubUnavailable,
  RateLimited { minutes: u64 },
  NoBuilds,
  VerificationFailed,
  Timeout,
}

impl DevError {
  /// Текст для окна: код в начале, без URL, тегов и ответов GitHub.
  pub(crate) fn message(&self) -> String {
    match self {
      Self::Offline => "update:offline: No network connection".into(),
      Self::GithubUnavailable => "update:github_unavailable: GitHub is unavailable".into(),
      Self::RateLimited { minutes } => format!("update:rate_limited:{minutes}: GitHub rate limit reached"),
      Self::NoBuilds => "update:no_builds: No suitable builds on GitHub".into(),
      Self::VerificationFailed => "update:verification_failed: Update verification failed".into(),
      Self::Timeout => "update:timeout: GitHub did not respond in time".into(),
    }
  }
}

/// Файл релиза, как его описал GitHub. `sha256` — из поля `digest` (`sha256:<hex>`), строчными.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct File {
  pub name: String,
  pub size: u64,
  pub sha256: Option<String>,
}

/// Сборка-кандидат из релиза GitHub.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Build {
  pub tag: String,
  /// Полная версия Tauri `X.Y.Z+N` — её же подписывает `.sig`.
  pub version: String,
  pub build: u64,
  pub commit: String,
  pub notes: Option<String>,
  pub published_at: Option<String>,
  /// Установщик: `digest` у него обязателен.
  pub installer: File,
  pub signature: File,
  pub jws: Option<File>,
}

#[derive(Deserialize)]
struct Release {
  tag_name: String,
  #[serde(default)]
  draft: bool,
  #[serde(default)]
  target_commitish: String,
  body: Option<String>,
  published_at: Option<String>,
  #[serde(default)]
  assets: Vec<Value>,
}

#[derive(Deserialize)]
struct Asset {
  name: String,
  size: u64,
  state: String,
  digest: Option<String>,
}

/// `windows-v1.1.1+429` → (`1.1.1+429`, 429). Без `+N`, пре-релизы, `windows-latest` и прочее — `None`.
pub(crate) fn parse_tag(tag: &str) -> Option<(String, u64)> {
  let rest = tag.strip_prefix("windows-v").filter(|rest| rest.len() <= 80)?;
  let version = semver::Version::parse(rest).ok()?;
  if !version.pre.is_empty() || version.to_string() != rest {
    return None;
  }
  let build = build_of(&version)?;
  Some((rest.to_owned(), build))
}

/// Номер сборки CI из версии `X.Y.Z+N`.
pub(crate) fn build_of(version: &semver::Version) -> Option<u64> {
  let build = version.build.as_str();
  if build.is_empty() || !build.bytes().all(|byte| byte.is_ascii_digit()) {
    return None;
  }
  build.parse().ok()
}

/// `sha256:<hex>` → hex строчными. Нет поля — `Ok(None)`, поле есть, но не такое — ошибка.
fn parse_digest(digest: Option<&str>) -> Result<Option<String>, ()> {
  let Some(digest) = digest else { return Ok(None) };
  let hex = digest.strip_prefix("sha256:").ok_or(())?.to_ascii_lowercase();
  if hex.len() == 64 && hex.bytes().all(|byte| byte.is_ascii_hexdigit()) { Ok(Some(hex)) } else { Err(()) }
}

fn uploaded_file(assets: &[Asset], name: &str, max_size: u64) -> Option<File> {
  let asset = assets.iter().find(|asset| asset.name == name)?;
  if asset.state != "uploaded" || !(1..=max_size).contains(&asset.size) {
    return None;
  }
  let sha256 = parse_digest(asset.digest.as_deref()).ok()?;
  Some(File { name: asset.name.clone(), size: asset.size, sha256 })
}

fn is_commit(value: &str) -> bool {
  value.len() == 40 && value.bytes().all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
}

/// Сборка из одного релиза: черновики, чужие теги, нет файлов в состоянии `uploaded`, нет `digest` у установщика,
/// цель релиза не коммит — пропуск.
fn build_from(release: &Value) -> Option<Build> {
  let release: Release = serde_json::from_value(release.clone()).ok()?;
  if release.draft || !is_commit(&release.target_commitish) {
    return None;
  }
  let (version, build) = parse_tag(&release.tag_name)?;
  let assets: Vec<Asset> = release.assets.into_iter().filter_map(|asset| serde_json::from_value(asset).ok()).collect();
  let installer_name = format!("Sonar_{version}_x64-setup.exe");
  let installer = uploaded_file(&assets, &installer_name, MAX_FILE_BYTES).filter(|file| file.sha256.is_some())?;
  let signature = uploaded_file(&assets, &format!("{installer_name}.sig"), MAX_SIGNATURE_BYTES)?;
  let jws = uploaded_file(&assets, JWS_NAME, MAX_JWS_BYTES);
  Some(Build {
    tag: release.tag_name, version, build, commit: release.target_commitish,
    notes: release.body.filter(|body| !body.trim().is_empty()), published_at: release.published_at,
    installer, signature, jws,
  })
}

/// Подходящие сборки Windows из ответа `GET /releases`, от новой к старой, без повторов номера.
pub(crate) fn select_builds(releases: &[Value]) -> Vec<Build> {
  let mut builds: Vec<Build> = releases.iter().filter_map(build_from).collect();
  builds.sort_by(|a, b| b.build.cmp(&a.build));
  builds.dedup_by_key(|build| build.build);
  builds
}

/// Новее установленной: только больший номер сборки, откат не предлагается.
pub(crate) fn newer(builds: Vec<Build>, installed: u64) -> Vec<Build> {
  builds.into_iter().filter(|build| build.build > installed).collect()
}

/// `compare/main...<коммит>`: коммит уже в `main`, только если ветка совпадает или отстаёт.
pub(crate) fn branch_on_main(status: &str) -> bool {
  matches!(status, "identical" | "behind")
}

/// Ответ GitHub не 200: лимит запросов (403/429 с `X-RateLimit-Remaining: 0` — через сколько минут, по
/// `X-RateLimit-Reset`; вторичный лимит — по `Retry-After`) или «GitHub недоступен».
pub(crate) fn status_error(
  status: u16, remaining: Option<&str>, reset: Option<&str>, retry_after: Option<&str>, now_secs: u64,
) -> DevError {
  let minutes = |seconds: u64| seconds.div_ceil(60).clamp(1, 24 * 60);
  if matches!(status, 403 | 429) {
    if remaining.map(str::trim) == Some("0") {
      let wait = reset.and_then(|reset| reset.trim().parse::<u64>().ok()).map_or(60, |reset| reset.saturating_sub(now_secs));
      return DevError::RateLimited { minutes: minutes(wait) };
    }
    if let Some(wait) = retry_after.and_then(|value| value.trim().parse::<u64>().ok()) {
      return DevError::RateLimited { minutes: minutes(wait) };
    }
    if status == 429 {
      return DevError::RateLimited { minutes: 1 };
    }
  }
  DevError::GithubUnavailable
}

/// Перенаправление скачивания: только HTTPS на 443, без учётных данных в адресе и только хосты GitHub из списка.
pub(crate) fn redirect_allowed(url: &Url) -> bool {
  url.scheme() == "https"
    && url.port_or_known_default() == Some(443)
    && url.username().is_empty()
    && url.password().is_none()
    && url.host_str().is_some_and(|host| REDIRECT_HOSTS.contains(&host))
}

fn redirect_policy() -> reqwest::redirect::Policy {
  reqwest::redirect::Policy::custom(|attempt| {
    if attempt.previous().len() > MAX_REDIRECTS || !redirect_allowed(attempt.url()) {
      attempt.stop()
    } else {
      attempt.follow()
    }
  })
}

/// Адрес файла релиза: `https://github.com/folzy1092/Sonar/releases/download/<тег>/<файл>`, `+` — как `%2B`.
pub(crate) fn asset_url(tag: &str, name: &str) -> Option<Url> {
  let safe = |value: &str| {
    !value.is_empty() && value != "." && value != ".."
      && value.bytes().all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-' | b'+'))
  };
  if !safe(tag) || !safe(name) {
    return None;
  }
  Url::parse(&format!("{DOWNLOADS}{}/{}", tag.replace('+', "%2B"), name.replace('+', "%2B"))).ok()
}

/// Размер и SHA-256 скачанного совпадают с тем, что GitHub сообщил о файле. Нет `digest` — не годится.
pub(crate) fn verify_file(file: &File, bytes: &[u8]) -> Result<(), DevError> {
  let expected = file.sha256.as_deref().ok_or(DevError::VerificationFailed)?;
  if bytes.len() as u64 != file.size || format!("{:x}", Sha256::digest(bytes)) != expected {
    return Err(DevError::VerificationFailed);
  }
  Ok(())
}

/// Подпись CI: ключи вшиты — `sonar-artifact.jws` обязателен (нет — отказ), не вшиты — не нужна.
pub(crate) fn ci_signature<'a>(trust: Option<&Trust>, build: &'a Build) -> Result<Option<&'a File>, DevError> {
  match trust {
    Some(trust) if trust.has_ci_keys() => build.jws.as_ref().map(Some).ok_or(DevError::VerificationFailed),
    _ => Ok(None),
  }
}

/// Проверка подписи CI сборки: `platform`, `id` = тег, `size` и `sha256` установщика.
pub(crate) fn verify_ci(trust: &Trust, token: &str, build: &Build) -> Result<(), DevError> {
  let sha256 = build.installer.sha256.as_deref().ok_or(DevError::VerificationFailed)?;
  trust.verify_ci_artifact(token, "windows", &build.tag, build.installer.size, sha256)
    .map_err(|_| DevError::VerificationFailed)
}

/// Установленная сборка: `+N` версии приложения, иначе `SONAR_BUILD`, у локальной сборки — 0.
fn installed_build(app: &AppHandle) -> u64 {
  build_of(&app.package_info().version).or_else(crate::build_info::build_number).unwrap_or(0)
}

fn now_secs() -> u64 {
  (crate::store::now_ms().max(0) / 1000) as u64
}

fn request_error(error: &reqwest::Error) -> DevError {
  if crate::offline::is_on() || error.is_connect() {
    DevError::Offline
  } else if error.is_timeout() {
    DevError::Timeout
  } else {
    DevError::GithubUnavailable
  }
}

fn response_error(response: &reqwest::Response, refused_redirect: DevError) -> DevError {
  let status = response.status().as_u16();
  if (300..400).contains(&status) {
    return refused_redirect;
  }
  let header = |name: &str| response.headers().get(name).and_then(|value| value.to_str().ok());
  status_error(status, header("x-ratelimit-remaining"), header("x-ratelimit-reset"), header("retry-after"), now_secs())
}

async fn send(client: &reqwest::Client, url: Url, accept: &str, timeout: Duration) -> Result<reqwest::Response, DevError> {
  crate::offline::guard().map_err(|_| DevError::Offline)?;
  client.get(url)
    .header(reqwest::header::USER_AGENT, USER_AGENT)
    .header(reqwest::header::ACCEPT, accept)
    .header(reqwest::header::ACCEPT_ENCODING, "identity")
    .timeout(timeout)
    .send().await.map_err(|error| request_error(&error))
}

/// Тело ответа не длиннее `limit`; длиннее — `None`.
async fn read_limited(mut response: reqwest::Response, limit: usize) -> Result<Option<Vec<u8>>, DevError> {
  let mut bytes = Vec::new();
  while let Some(chunk) = response.chunk().await.map_err(|error| request_error(&error))? {
    crate::offline::guard().map_err(|_| DevError::Offline)?;
    if chunk.len() > limit - bytes.len() {
      return Ok(None);
    }
    bytes.extend_from_slice(&chunk);
  }
  Ok(Some(bytes))
}

async fn api_json(client: &reqwest::Client, path: &str, limit: usize) -> Result<(u16, Option<Vec<u8>>), DevError> {
  let url = Url::parse(&format!("{REPO_API}/{path}")).map_err(|_| DevError::GithubUnavailable)?;
  let response = send(client, url, GITHUB_JSON, REQUEST_TIMEOUT).await?;
  let status = response.status().as_u16();
  if status != 200 {
    if matches!(status, 404 | 422) {
      return Ok((status, None));
    }
    return Err(response_error(&response, DevError::GithubUnavailable));
  }
  Ok((status, read_limited(response, limit).await?))
}

/// Коммит сборки уже в `main`. Неизвестный коммит (404/422) или разошедшаяся ветка — нет.
async fn on_main(client: &reqwest::Client, commit: &str) -> Result<bool, DevError> {
  #[derive(Deserialize)]
  struct Compare {
    status: String,
  }
  if !is_commit(commit) {
    return Ok(false);
  }
  let (_, body) = api_json(client, &format!("compare/main...{commit}?per_page=1"), MAX_COMPARE_BYTES).await?;
  let Some(body) = body else { return Ok(false) };
  let compare: Compare = serde_json::from_slice(&body).map_err(|_| DevError::GithubUnavailable)?;
  Ok(branch_on_main(&compare.status))
}

/// Маленький файл релиза (`.sig`, JWS) целиком: размер как у GitHub, `digest` — если GitHub его дал.
async fn small_file(client: &reqwest::Client, build: &Build, file: &File) -> Result<String, DevError> {
  let url = asset_url(&build.tag, &file.name).ok_or(DevError::VerificationFailed)?;
  let response = send(client, url, "application/octet-stream", REQUEST_TIMEOUT).await?;
  if response.status() != reqwest::StatusCode::OK {
    return Err(response_error(&response, DevError::VerificationFailed));
  }
  let bytes = read_limited(response, file.size as usize).await?.ok_or(DevError::VerificationFailed)?;
  if bytes.len() as u64 != file.size || file.sha256.as_ref().is_some_and(|sha| format!("{:x}", Sha256::digest(&bytes)) != *sha) {
    return Err(DevError::VerificationFailed);
  }
  String::from_utf8(bytes).map(|text| text.trim().to_owned()).map_err(|_| DevError::VerificationFailed)
}

struct Found {
  build: Build,
  signature: String,
}

async fn find(client: &reqwest::Client, trust: Option<&Trust>, installed: u64) -> Result<Option<Found>, DevError> {
  let (_, body) = api_json(client, "releases?per_page=30", MAX_LIST_BYTES).await?;
  let releases: Vec<Value> = serde_json::from_slice(&body.ok_or(DevError::GithubUnavailable)?)
    .map_err(|_| DevError::GithubUnavailable)?;
  let builds = select_builds(&releases);
  if builds.is_empty() {
    return Err(DevError::NoBuilds);
  }
  let mut chosen = None;
  for build in newer(builds, installed).into_iter().take(MAX_BRANCH_CHECKS) {
    if on_main(client, &build.commit).await? {
      chosen = Some(build);
      break;
    }
  }
  let Some(build) = chosen else { return Ok(None) };
  let signature = small_file(client, &build, &build.signature).await?;
  if let Some(jws) = ci_signature(trust, &build)? {
    let token = small_file(client, &build, jws).await?;
    if let Some(trust) = trust {
      verify_ci(trust, &token, &build)?;
    }
  }
  Ok(Some(Found { build, signature }))
}

/// `Update` Tauri для найденной сборки: подпись `.sig` и подписанная в ней версия проверяются ключом из tauri.conf.json
/// (`restore_update` требует, чтобы подпись называла ту же версию).
fn tauri_update(app: &AppHandle, found: &Found, installed: u64) -> Result<Update, DevError> {
  let url = asset_url(&found.build.tag, &found.build.installer.name).ok_or(DevError::VerificationFailed)?;
  let manifest = json!({
    "version": found.build.version,
    "url": url.as_str(),
    "signature": found.signature,
    "notes": found.build.notes,
  });
  let updater = app.updater_builder()
    .version_comparator(move |_, release| build_of(&release.version).is_some_and(|build| build > installed))
    .build().map_err(|_| DevError::VerificationFailed)?;
  updater.restore_update(manifest).map_err(|_| DevError::VerificationFailed)?.ok_or(DevError::VerificationFailed)
}

#[derive(Default)]
pub(crate) struct DevUpdates(Mutex<Option<Candidate>>);

struct Candidate {
  build: Build,
  update: Update,
  downloaded: Option<Vec<u8>>,
}

#[tauri::command]
pub(crate) async fn dev_update_check(app: AppHandle, state: State<'_, DevUpdates>) -> Res<Option<UpdateDetails>> {
  crate::offline::guard().map_err(|_| DevError::Offline.message())?;
  let mut state = state.0.lock().await;
  let previous = state.take();
  let trust = Trust::embedded().map_err(|_| DevError::VerificationFailed.message())?;
  let installed = installed_build(&app);
  let client = crate::net::github_client(redirect_policy);
  let found = tokio::time::timeout(CHECK_TIMEOUT, find(&client, trust.as_ref(), installed)).await
    .unwrap_or(Err(DevError::Timeout))
    .map_err(|error| error.message())?;
  let Some(found) = found else { return Ok(None) };
  let update = tauri_update(&app, &found, installed).map_err(|error| error.message())?;
  // та же сборка уже скачана прошлой проверкой — второй раз не качаем
  let downloaded = previous
    .filter(|previous| previous.build.tag == found.build.tag && previous.build.installer == found.build.installer)
    .and_then(|previous| previous.downloaded)
    .filter(|bytes| verify_file(&found.build.installer, bytes).is_ok() && update.verify(bytes).is_ok());
  let details = UpdateDetails {
    version: update.version.clone(),
    date: found.build.published_at.clone().unwrap_or_default(),
    notes: found.build.notes.clone(), has_range_notes: false,
    mandatory: false,
    pinned: false,
  };
  *state = Some(Candidate { build: found.build, update, downloaded });
  Ok(Some(details))
}

#[tauri::command]
pub(crate) async fn dev_update_download(state: State<'_, DevUpdates>, on_progress: Channel<DownloadEvent>) -> Res<()> {
  crate::offline::guard().map_err(|_| DevError::Offline.message())?;
  let mut state = state.0.lock().await;
  let current = state.as_mut().ok_or(NOT_READY)?;
  if let Some(bytes) = &current.downloaded {
    let _ = on_progress.send(DownloadEvent::Started { content_length: Some(bytes.len() as u64) });
    let _ = on_progress.send(DownloadEvent::Progress { chunk_length: bytes.len() });
    let _ = on_progress.send(DownloadEvent::Finished);
    return Ok(());
  }
  let client = crate::net::github_client(redirect_policy);
  let bytes = download(&client, &current.build, &on_progress).await.map_err(|error| error.message())?;
  current.update.verify(&bytes).map_err(|_| DevError::VerificationFailed.message())?;
  current.downloaded = Some(bytes);
  let _ = on_progress.send(DownloadEvent::Finished);
  Ok(())
}

async fn download(client: &reqwest::Client, build: &Build, tx: &Channel<DownloadEvent>) -> Result<Vec<u8>, DevError> {
  let file = &build.installer;
  let url = asset_url(&build.tag, &file.name).ok_or(DevError::VerificationFailed)?;
  let mut response = send(client, url, "application/octet-stream", DOWNLOAD_TIMEOUT).await?;
  if response.status() != reqwest::StatusCode::OK {
    return Err(response_error(&response, DevError::VerificationFailed));
  }
  if response.content_length().is_some_and(|size| size != file.size) {
    return Err(DevError::VerificationFailed);
  }
  let _ = tx.send(DownloadEvent::Started { content_length: Some(file.size) });
  let mut bytes = Vec::new();
  while let Some(chunk) = response.chunk().await.map_err(|error| request_error(&error))? {
    crate::offline::guard().map_err(|_| DevError::Offline)?;
    if chunk.len() as u64 > file.size - bytes.len() as u64 {
      return Err(DevError::VerificationFailed);
    }
    bytes.extend_from_slice(&chunk);
    let _ = tx.send(DownloadEvent::Progress { chunk_length: chunk.len() });
  }
  verify_file(file, &bytes)?;
  Ok(bytes)
}

#[tauri::command]
pub(crate) async fn dev_update_install(app: AppHandle, state: State<'_, DevUpdates>) -> Res<()> {
  let mut state = state.0.lock().await;
  let current = state.as_mut().ok_or(NOT_READY)?;
  let bytes = current.downloaded.take().ok_or(NOT_READY)?;
  if current.build.build <= installed_build(&app) {
    return Err(DevError::VerificationFailed.message());
  }
  verify_file(&current.build.installer, &bytes).map_err(|error| error.message())?;
  // `install` ещё раз проверяет подпись Tauri и подписанную версию
  current.update.install(bytes).map_err(|_| DevError::VerificationFailed.message())
}

#[cfg(test)]
mod tests {
  use super::*;
  use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
  use std::collections::BTreeMap;

  const COMMIT: &str = "e5bbf310c7c1a2b3c4d5e6f708192a3b4c5d6e7f";
  const DIGEST: &str = "sha256:7a872e85cb884f0e0f2c1c6b0a5f3d3b6a9a2f0e1d4c7b8a9e6f5d4c3b2a1f0e";

  fn asset(name: &str, size: u64, state: &str, digest: Option<&str>) -> Value {
    json!({ "name": name, "size": size, "state": state, "digest": digest, "content_type": "application/octet-stream" })
  }

  /// Релиз как в ответе `GET /repos/folzy1092/Sonar/releases` (лишние поля GitHub не мешают разбору).
  fn release(tag: &str, assets: Vec<Value>) -> Value {
    json!({
      "tag_name": tag, "draft": false, "prerelease": false, "target_commitish": COMMIT,
      "body": "Исправлено:\n- текст песни", "published_at": "2026-12-18T05:26:03Z", "assets": assets,
      "html_url": "https://github.com/folzy1092/Sonar/releases/tag/x",
    })
  }

  fn windows(version: &str) -> Value {
    let exe = format!("Sonar_{version}_x64-setup.exe");
    release(&format!("windows-v{version}"), vec![
      asset("Sonar-setup.exe", 15_443_099, "uploaded", Some(DIGEST)),
      asset(&exe, 15_443_099, "uploaded", Some(DIGEST)),
      asset(&format!("{exe}.sig"), 444, "uploaded", Some(DIGEST)),
    ])
  }

  fn fixture() -> Vec<Value> {
    let mut draft = windows("1.1.1+433");
    draft["draft"] = json!(true);
    let mut no_sig = windows("1.1.1+432");
    no_sig["assets"].as_array_mut().unwrap().remove(2);
    let mut sig_not_uploaded = windows("1.1.1+431");
    sig_not_uploaded["assets"][2]["state"] = json!("starter");
    let mut no_digest = windows("1.1.1+430");
    no_digest["assets"][1]["digest"] = Value::Null;
    let mut branch_name = windows("1.1.1+428");
    branch_name["target_commitish"] = json!("main");
    let mut broken = windows("1.1.1+427");
    broken["assets"][1]["size"] = json!("big");
    vec![
      draft, no_sig, sig_not_uploaded, no_digest, windows("1.1.1+429"), branch_name, broken,
      release("ios-build-1533", vec![asset("Sonar.ipa", 12_582_989, "uploaded", Some(DIGEST))]),
      release("windows-latest", vec![asset("Sonar-setup.exe", 1, "uploaded", Some(DIGEST))]),
      release("windows-v1.0.418", vec![]),
      windows("1.1.0+425"),
      json!({"tag_name": 5}),
    ]
  }

  #[test]
  fn selects_newest_complete_windows_builds_and_skips_drafts_and_missing_files() {
    let builds = select_builds(&fixture());
    assert_eq!(builds.iter().map(|build| build.build).collect::<Vec<_>>(), vec![429, 425]);
    let newest = &builds[0];
    assert_eq!(newest.tag, "windows-v1.1.1+429");
    assert_eq!(newest.version, "1.1.1+429");
    assert_eq!(newest.installer.name, "Sonar_1.1.1+429_x64-setup.exe");
    assert_eq!(newest.installer.size, 15_443_099);
    assert_eq!(newest.installer.sha256.as_deref(), Some(&DIGEST[7..]));
    assert_eq!(newest.signature.name, "Sonar_1.1.1+429_x64-setup.exe.sig");
    assert_eq!(newest.jws, None);
    assert_eq!(newest.notes.as_deref(), Some("Исправлено:\n- текст песни"));
  }

  #[test]
  fn only_builds_above_the_installed_one_are_offered() {
    let builds = select_builds(&fixture());
    assert_eq!(newer(builds.clone(), 424).iter().map(|build| build.build).collect::<Vec<_>>(), vec![429, 425]);
    assert_eq!(newer(builds.clone(), 425).iter().map(|build| build.build).collect::<Vec<_>>(), vec![429]);
    assert!(newer(builds.clone(), 429).is_empty());
    assert!(newer(builds, 500).is_empty());
    assert!(select_builds(&[]).is_empty());
  }

  #[test]
  fn tags_need_a_windows_version_with_a_build_number() {
    assert_eq!(parse_tag("windows-v1.1.1+429"), Some(("1.1.1+429".into(), 429)));
    for bad in [
      "windows-v1.0.418", "windows-latest", "windows-v1.1.1-beta+3", "ios-build-1533", "android-build-7",
      "windows-v1.1.1+abc", "windows-v1.1.1+4.2", "windows-v01.1.1+4", "Windows-v1.1.1+4", "windows-v1.1.1+",
    ] {
      assert_eq!(parse_tag(bad), None, "{bad}");
    }
    assert_eq!(build_of(&semver::Version::parse("1.1.1+429").unwrap()), Some(429));
    assert_eq!(build_of(&semver::Version::parse("1.1.1").unwrap()), None);
  }

  #[test]
  fn only_identical_or_behind_main_counts_as_merged() {
    assert!(branch_on_main("identical"));
    assert!(branch_on_main("behind"));
    for other in ["ahead", "diverged", "", "Behind"] {
      assert!(!branch_on_main(other), "{other}");
    }
  }

  #[test]
  fn file_must_match_github_size_and_digest() {
    let bytes = b"sonar installer";
    let sha = format!("{:x}", Sha256::digest(bytes));
    let file = File { name: "Sonar_1.1.1+429_x64-setup.exe".into(), size: bytes.len() as u64, sha256: Some(sha.clone()) };
    assert_eq!(verify_file(&file, bytes), Ok(()));
    assert_eq!(verify_file(&file, b"sonar installeR"), Err(DevError::VerificationFailed));
    assert_eq!(verify_file(&file, b"sonar installer!"), Err(DevError::VerificationFailed));
    let no_digest = File { sha256: None, ..file };
    assert_eq!(verify_file(&no_digest, bytes), Err(DevError::VerificationFailed));
    assert_eq!(parse_digest(Some(&format!("sha256:{}", sha.to_uppercase()))), Ok(Some(sha)));
    assert_eq!(parse_digest(Some("md5:abc")), Err(()));
    assert_eq!(parse_digest(Some("sha256:xyz")), Err(()));
    assert_eq!(parse_digest(None), Ok(None));
  }

  #[test]
  fn rate_limit_reports_minutes_until_reset() {
    let now = 1_000_000;
    let reset = (now + 600).to_string();
    assert_eq!(status_error(403, Some("0"), Some(&reset), None, now), DevError::RateLimited { minutes: 10 });
    assert_eq!(status_error(429, Some("0"), Some(&(now + 61).to_string()), None, now), DevError::RateLimited { minutes: 2 });
    // сброс уже прошёл или не пришёл — хотя бы минута
    assert_eq!(status_error(403, Some("0"), Some(&(now - 5).to_string()), None, now), DevError::RateLimited { minutes: 1 });
    assert_eq!(status_error(403, Some("0"), None, None, now), DevError::RateLimited { minutes: 1 });
    assert_eq!(status_error(403, Some("12"), None, Some("120"), now), DevError::RateLimited { minutes: 2 });
    assert_eq!(status_error(429, None, None, None, now), DevError::RateLimited { minutes: 1 });
    assert_eq!(status_error(403, Some("12"), Some(&reset), None, now), DevError::GithubUnavailable);
    for status in [500, 502, 503, 401, 404] {
      assert_eq!(status_error(status, Some("0"), Some(&reset), None, now), DevError::GithubUnavailable, "{status}");
    }
  }

  #[test]
  fn redirects_only_to_github_hosts_over_https() {
    let parse = |value: &str| Url::parse(value).unwrap();
    for ok in [
      "https://github.com/folzy1092/Sonar/releases/download/windows-v1.1.1%2B429/Sonar_1.1.1%2B429_x64-setup.exe",
      "https://objects.githubusercontent.com/github-production-release-asset-2e65be/1?X-Amz-Signature=x",
      "https://release-assets.githubusercontent.com/github-production-release-asset/1?sp=r&sig=x",
    ] {
      assert!(redirect_allowed(&parse(ok)), "{ok}");
    }
    for bad in [
      "http://objects.githubusercontent.com/file",
      "https://objects.githubusercontent.com:8443/file",
      "https://user:pass@release-assets.githubusercontent.com/file",
      "https://objects.githubusercontent.com.example.test/file",
      "https://evil.example.test/objects.githubusercontent.com",
      "https://try-sonar.ru/downloads/dev/x/Sonar-setup.exe",
      "https://api.github.com/repos/folzy1092/Sonar",
      "https://raw.githubusercontent.com/folzy1092/Sonar/main/x",
    ] {
      assert!(!redirect_allowed(&parse(bad)), "{bad}");
    }
  }

  #[test]
  fn asset_url_points_at_the_repository_release() {
    let url = asset_url("windows-v1.1.1+429", "Sonar_1.1.1+429_x64-setup.exe").unwrap();
    assert_eq!(
      url.as_str(),
      "https://github.com/folzy1092/Sonar/releases/download/windows-v1.1.1%2B429/Sonar_1.1.1%2B429_x64-setup.exe",
    );
    assert!(redirect_allowed(&url));
    assert!(!url.as_str().contains("try-sonar.ru"));
    for (tag, name) in [("..", "a.exe"), ("windows-v1", "../x"), ("windows-v1", "a/b"), ("w?x", "a"), ("windows-v1", "")] {
      assert_eq!(asset_url(tag, name), None, "{tag} {name}");
    }
  }

  #[test]
  fn errors_carry_codes_for_the_window() {
    assert_eq!(DevError::RateLimited { minutes: 7 }.message(), "update:rate_limited:7: GitHub rate limit reached");
    for (error, code) in [
      (DevError::Offline, "update:offline:"),
      (DevError::GithubUnavailable, "update:github_unavailable:"),
      (DevError::NoBuilds, "update:no_builds:"),
      (DevError::VerificationFailed, "update:verification_failed:"),
      (DevError::Timeout, "update:timeout:"),
    ] {
      assert!(error.message().starts_with(code), "{error:?}");
    }
    assert!(NOT_READY.starts_with("update:not_ready:"));
  }

  #[derive(Deserialize)]
  struct Vectors {
    keys: BTreeMap<String, BTreeMap<String, String>>,
    cases: Vec<VectorCase>,
    assets: BTreeMap<String, String>,
  }

  #[derive(Deserialize)]
  struct VectorCase {
    name: String,
    manifest: BTreeMap<String, Value>,
  }

  /// Ключи и подписанный CI артефакт `windows-v1.2.3` из общих тестовых векторов (updates/signing-vectors.json).
  fn vectors() -> (Trust, String, Vec<u8>) {
    let vectors: Vectors = serde_json::from_str(include_str!("../../../updates/signing-vectors.json")).unwrap();
    let joined = |role: &str| vectors.keys[role].values().cloned().collect::<Vec<_>>().join(",");
    let trust = Trust::new(&joined("artifact"), &joined("decision")).unwrap();
    let case = vectors.cases.iter().find(|case| case.name == "windows-valid").unwrap();
    let token = case.manifest["artifact"].as_str().unwrap().to_owned();
    (trust, token, URL_SAFE_NO_PAD.decode(&vectors.assets["windows"]).unwrap())
  }

  fn signed_build(bytes: &[u8], jws: bool) -> Build {
    let file = |name: &str, size: u64| File { name: name.into(), size, sha256: None };
    Build {
      tag: "windows-v1.2.3".into(), version: "1.2.3".into(), build: 3, commit: COMMIT.into(), notes: None,
      published_at: None,
      installer: File { sha256: Some(format!("{:x}", Sha256::digest(bytes))), ..file("Sonar_1.2.3_x64-setup.exe", bytes.len() as u64) },
      signature: file("Sonar_1.2.3_x64-setup.exe.sig", 100),
      jws: jws.then(|| file(JWS_NAME, 400)),
    }
  }

  #[test]
  fn ci_signature_is_required_only_when_ci_keys_are_embedded() {
    let (trust, _, bytes) = vectors();
    assert!(trust.has_ci_keys());
    let without = signed_build(&bytes, false);
    let with = signed_build(&bytes, true);
    assert_eq!(ci_signature(Some(&trust), &without), Err(DevError::VerificationFailed));
    assert_eq!(ci_signature(Some(&trust), &with).unwrap().map(|file| file.name.as_str()), Some(JWS_NAME));
    assert_eq!(ci_signature(None, &without), Ok(None));
    assert_eq!(ci_signature(None, &with), Ok(None));
  }

  #[test]
  fn ci_signature_must_name_the_tag_size_and_hash_of_the_installer() {
    let (trust, token, bytes) = vectors();
    let build = signed_build(&bytes, true);
    assert_eq!(verify_ci(&trust, &token, &build), Ok(()));
    let mut other_tag = build.clone();
    other_tag.tag = "windows-v1.2.4".into();
    let mut other_size = build.clone();
    other_size.installer.size += 1;
    let mut other_hash = build.clone();
    other_hash.installer.sha256 = Some("0".repeat(64));
    let mut no_hash = build.clone();
    no_hash.installer.sha256 = None;
    for bad in [other_tag, other_size, other_hash, no_hash] {
      assert_eq!(verify_ci(&trust, &token, &bad), Err(DevError::VerificationFailed));
    }
    // подпись не сходится: один символ подписи изменён
    let at = token.len() - 10;
    let flipped = if &token[at..=at] == "A" { "B" } else { "A" };
    let forged = format!("{}{flipped}{}", &token[..at], &token[at + 1..]);
    assert_eq!(verify_ci(&trust, &forged, &build), Err(DevError::VerificationFailed));
    let sha = build.installer.sha256.as_deref().unwrap();
    assert!(trust.verify_ci_artifact(&token, "ios", &build.tag, build.installer.size, sha).is_err());
  }
}
