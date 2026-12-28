//! Проверка подписанных метаданных и файла обновления настольного клиента. Сетевой код передаёт сюда
//! ровно тот ответ, который получил без перенаправлений от сервера Sonar.
use crate::desktop::{CURRENT, Desktop};
use std::collections::BTreeMap;
use std::fmt;
use std::path::Path;
use std::time::Duration;

use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use ring::signature::{ED25519, UnparsedPublicKey};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use semver::Version;
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use url::Url;

const ARTIFACT_TYPE: &str = "sonar-artifact+jws";
const DECISION_TYPE: &str = "sonar-decision+jws";
const DOWNLOAD_ROOT: &str = "https://try-sonar.ru/downloads/";
const MAX_FILE_BYTES: u64 = 200 * 1024 * 1024;
const MAX_TOKEN_BYTES: usize = 16 * 1024;
const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;
const MAX_TAURI_SIGNATURE_BYTES: usize = 64 * 1024;

/// Сообщения наружу не содержат URL, идентификаторов и полученных с сервера данных.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Error {
  Configuration,
  Signature,
  Metadata,
  Scope,
  Expired,
  Revision,
  Content,
  Storage,
  /// Свежее решение не подтвердило скачанный файл: решение снято или выпущено другое.
  Replaced,
}

impl fmt::Display for Error {
  fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
    out.write_str(match self {
      Self::Configuration => "Update signature configuration is invalid",
      Self::Signature => "Update signature verification failed",
      Self::Metadata => "Update signature metadata is invalid",
      Self::Scope => "Update signature scope does not match",
      Self::Expired => "Update signature has expired",
      Self::Revision => "Update signature revision is stale or conflicting",
      Self::Content => "Update file does not match its signed content",
      Self::Storage => "Update revision could not be saved",
      Self::Replaced => "Update decision was cancelled or replaced",
    })
  }
}

impl std::error::Error for Error {}

#[derive(Deserialize)]
pub(crate) struct SignedFeed {
  pub artifact: String,
  pub decision: String,
  pub signature: String,
  pub notes: Option<String>,
  pub notes_scope: Option<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Header {
  alg: String,
  kid: String,
  typ: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Artifact {
  platform: String,
  id: String,
  published_at: u64,
  size: u64,
  sha256: String,
}

#[derive(Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Mode {
  Normal,
  Pinned,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Decision {
  platform: String,
  artifact_id: String,
  sha256: String,
  channel: String,
  audience: String,
  mode: Mode,
  mandatory: bool,
  revision: u64,
  expires_at: u64,
  url: String,
}

pub(crate) type KeySet = BTreeMap<String, [u8; 32]>;

pub(crate) struct Trust {
  ci_keys: KeySet,
  decision_keys: KeySet,
}

pub(crate) fn key_set(keys: &str) -> Result<KeySet, Error> {
  keys.split(',')
    .map(|key| {
      let raw: [u8; 32] = URL_SAFE_NO_PAD.decode(key.trim()).map_err(|_| Error::Configuration)?
        .try_into().map_err(|_| Error::Configuration)?;
      Ok((URL_SAFE_NO_PAD.encode(Sha256::digest(raw)), raw))
    })
    .collect()
}

impl Trust {
  pub(crate) fn embedded() -> Result<Option<Self>, Error> {
    let ci = option_env!("SONAR_UPDATE_CI_PUBLIC_KEYS").unwrap_or_default();
    let decision = option_env!("SONAR_UPDATE_DECISION_PUBLIC_KEYS").unwrap_or_default();
    if ci.trim().is_empty() && decision.trim().is_empty() {
      return Ok(None);
    }
    Self::new(ci, decision).map(Some)
  }

  /// Ключи решений: ими же подписаны и дистанционные флаги функций (`remote_flags.rs`).
  pub(crate) fn decision_keys(&self) -> &KeySet {
    &self.decision_keys
  }

  /// Вшиты ли ключи CI: тогда канал «Только мне» требует `sonar-artifact.jws` у сборки с GitHub (`github_dev.rs`).
  pub(crate) fn has_ci_keys(&self) -> bool {
    !self.ci_keys.is_empty()
  }

  /// Подпись CI сборки с GitHub (канал «Только мне», docs/UPDATE_CHANNELS.md): та же проверка JWS, что у подписанной
  /// ленты, и совпадение `platform`, `id` (тег), `size` и `sha256` с файлом релиза. Решение сервера здесь не нужно.
  pub(crate) fn verify_ci_artifact(&self, token: &str, platform: &str, id: &str, size: u64, sha256: &str) -> Result<(), Error> {
    let artifact: Artifact = verify_jws(token.trim(), ARTIFACT_TYPE, &self.ci_keys)?;
    if artifact.platform != platform
      || artifact.id != id
      || artifact.size != size
      || artifact.sha256 != sha256
      || !is_lower_hex_digest(&artifact.sha256)
      || !(1..=MAX_FILE_BYTES).contains(&artifact.size)
      || !(1..=MAX_SAFE_INTEGER).contains(&artifact.published_at)
    {
      return Err(Error::Metadata);
    }
    Ok(())
  }

  pub(crate) fn new(ci: &str, decision: &str) -> Result<Self, Error> {
    let ci_keys = key_set(ci)?;
    let decision_keys = key_set(decision)?;
    if ci_keys.keys().any(|kid| decision_keys.contains_key(kid)) {
      return Err(Error::Configuration);
    }
    Ok(Self { ci_keys, decision_keys })
  }

  pub(crate) fn verify(
    &self, feed: &SignedFeed, account_id: Option<&str>, channel: &str, installed: &str, now_ms: u64,
  ) -> Result<VerifiedUpdate, Error> {
    let audience = expected_audience(CURRENT, account_id, channel, installed);
    self.verify_for(CURRENT, feed, &audience, channel, now_ms, DOWNLOAD_ROOT)
  }

  fn verify_for(
    &self, desktop: Desktop, feed: &SignedFeed, audience: &str, channel: &str, now_ms: u64, root: &str,
  ) -> Result<VerifiedUpdate, Error> {
    let artifact: Artifact = verify_jws(&feed.artifact, ARTIFACT_TYPE, &self.ci_keys)?;
    let decision: Decision = verify_jws(&feed.decision, DECISION_TYPE, &self.decision_keys)?;
    if artifact.platform != desktop.platform
      || decision.platform != desktop.platform
      || artifact.id != decision.artifact_id
      || artifact.sha256 != decision.sha256
      || !is_lower_hex_digest(&artifact.sha256)
      || !(1..=MAX_FILE_BYTES).contains(&artifact.size)
      || !(1..=MAX_SAFE_INTEGER).contains(&artifact.published_at)
      || !(1..=MAX_SAFE_INTEGER).contains(&decision.revision)
      || !(1..=MAX_SAFE_INTEGER).contains(&decision.expires_at)
      || feed.signature.is_empty()
      || feed.signature.len() > MAX_TAURI_SIGNATURE_BYTES
    {
      return Err(Error::Metadata);
    }
    let version = artifact.id.strip_prefix(desktop.tag)
      .filter(|value| value.len() <= 80)
      .and_then(|value| Version::parse(value).ok()).ok_or(Error::Metadata)?;
    let url = download_url(desktop, &decision.url, &artifact.id, &decision.channel, root)?;
    let pinned = decision.mode == Mode::Pinned;

    // Временные параметры ссылки и срок могут обновиться при той же ревизии.
    // Целевые байты, дата выпуска и правила установки должны остаться прежними.
    let canonical_target = json!([
      artifact.id, artifact.sha256, artifact.published_at, artifact.size,
      url.path().replace("%2B", "+"), pinned, decision.mandatory,
    ]);
    let target = format!("{:x}", Sha256::digest(canonical_target.to_string().as_bytes()));
    let verified = VerifiedUpdate {
      version, url, pinned,
      mandatory: decision.mandatory,
      published_at: artifact.published_at,
      size: artifact.size,
      sha256: artifact.sha256,
      channel: decision.channel,
      audience: decision.audience,
      revision: decision.revision,
      expires_at: decision.expires_at,
      target,
    };
    verified.check_scope(audience, channel, now_ms)?;
    Ok(verified)
  }
}

pub(crate) fn verify_jws<T: DeserializeOwned>(token: &str, expected_type: &str, keys: &KeySet) -> Result<T, Error> {
  if token.len() > MAX_TOKEN_BYTES {
    return Err(Error::Signature);
  }
  let (message, encoded_signature) = token.rsplit_once('.').ok_or(Error::Signature)?;
  let (encoded_header, encoded_payload) = message.split_once('.').ok_or(Error::Signature)?;
  let header_bytes = URL_SAFE_NO_PAD.decode(encoded_header).map_err(|_| Error::Signature)?;
  let header: Header = serde_json::from_slice(&header_bytes).map_err(|_| Error::Signature)?;
  if header.alg != "EdDSA" || header.typ != expected_type {
    return Err(Error::Signature);
  }
  let raw_key = keys.get(&header.kid).ok_or(Error::Signature)?;
  let signature = URL_SAFE_NO_PAD.decode(encoded_signature).map_err(|_| Error::Signature)?;
  UnparsedPublicKey::new(&ED25519, raw_key)
    .verify(message.as_bytes(), &signature).map_err(|_| Error::Signature)?;
  let payload = URL_SAFE_NO_PAD.decode(encoded_payload).map_err(|_| Error::Metadata)?;
  serde_json::from_slice(&payload).map_err(|_| Error::Metadata)
}

fn is_lower_hex_digest(value: &str) -> bool {
  value.len() == 64 && value.bytes().all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
}

fn channel_rank(channel: &str) -> Option<u8> {
  match channel {
    "release" => Some(0),
    "beta" => Some(1),
    "dev" => Some(2),
    _ => None,
  }
}

fn download_url(desktop: Desktop, value: &str, artifact_id: &str, decision_channel: &str, root: &str) -> Result<Url, Error> {
  let path = value.strip_prefix(root).ok_or(Error::Metadata)?
    .split('?').next().ok_or(Error::Metadata)?;
  let (file_channel, name) = path.split_once('/').ok_or(Error::Metadata)?;
  let (tag, file) = name.split_once('/').ok_or(Error::Metadata)?;
  let rank = channel_rank(file_channel).ok_or(Error::Metadata)?;
  let max_rank = channel_rank(decision_channel).ok_or(Error::Metadata)?;
  if rank > max_rank
    || file != desktop.package
    || tag.replace("%2B", "+") != artifact_id
    || value.bytes().any(|byte| byte.is_ascii_control() || byte == b' ')
  {
    return Err(Error::Metadata);
  }
  let url = Url::parse(value).map_err(|_| Error::Metadata)?;
  if url.fragment().is_some() || url.query_pairs().any(|(key, _)| !matches!(key.as_ref(), "u" | "e" | "s")) {
    return Err(Error::Metadata);
  }
  Ok(url)
}

fn expected_audience(desktop: Desktop, account_id: Option<&str>, channel: &str, installed: &str) -> String {
  let mut digest = Sha256::new();
  digest.update(b"sonar-update-v1\0");
  if let Some(id) = account_id {
    digest.update(b"account:");
    digest.update(id.as_bytes());
  } else {
    digest.update(b"guest");
  }
  digest.update(b"\0");
  digest.update(desktop.platform.as_bytes());
  digest.update(b"\0");
  digest.update(channel.as_bytes());
  digest.update(b"\0");
  digest.update(installed.as_bytes());
  format!("{:x}", digest.finalize())
}

pub(crate) struct VerifiedUpdate {
  pub version: Version,
  pub published_at: u64,
  pub size: u64,
  pub url: Url,
  pub pinned: bool,
  pub mandatory: bool,
  sha256: String,
  channel: String,
  audience: String,
  revision: u64,
  expires_at: u64,
  target: String,
}

impl VerifiedUpdate {
  pub(crate) fn check_context(
    &self, account_id: Option<&str>, channel: &str, installed: &str, now_ms: u64,
  ) -> Result<(), Error> {
    self.check_scope(&expected_audience(CURRENT, account_id, channel, installed), channel, now_ms)
  }

  fn check_scope(&self, audience: &str, channel: &str, now_ms: u64) -> Result<(), Error> {
    if self.channel != channel || self.audience != audience {
      return Err(Error::Scope);
    }
    if self.expires_at <= now_ms {
      return Err(Error::Expired);
    }
    Ok(())
  }

  /// Решение просрочилось, пока качался файл: годится свежее решение о том же артефакте (id, SHA-256 и размер).
  /// Нет свежего решения или оно про другой файл — `Replaced`, а не ошибка подписи.
  pub(crate) fn renew(&self, fresh: Option<Self>) -> Result<Self, Error> {
    fresh
      .filter(|fresh| fresh.version.to_string() == self.version.to_string()
        && fresh.sha256 == self.sha256 && fresh.size == self.size)
      .ok_or(Error::Replaced)
  }

  pub(crate) fn verify_bytes(&self, bytes: &[u8]) -> Result<(), Error> {
    if bytes.len() as u64 != self.size || format!("{:x}", Sha256::digest(bytes)) != self.sha256 {
      return Err(Error::Content);
    }
    Ok(())
  }

  /// Отдельный локальный журнал ревизий. Его не синхронизируют и не сбрасывают вместе с настройками.
  /// URL, параметры ссылки, подпись, идентификатор аккаунта и заметки в журнал не записываются.
  pub(crate) fn accept_revision(&self, path: &Path) -> Result<(), Error> {
    let revision = i64::try_from(self.revision).map_err(|_| Error::Storage)?;
    let mut db = Connection::open(path).map_err(|_| Error::Storage)?;
    db.busy_timeout(Duration::from_secs(3)).map_err(|_| Error::Storage)?;
    let transaction = db.transaction_with_behavior(TransactionBehavior::Immediate)
      .map_err(|_| Error::Storage)?;
    transaction.execute_batch(
      "CREATE TABLE IF NOT EXISTS update_revision (
        audience TEXT PRIMARY KEY NOT NULL,
        revision INTEGER NOT NULL,
        target TEXT NOT NULL
      )",
    ).map_err(|_| Error::Storage)?;
    let last: Option<(i64, String)> = transaction.query_row(
      "SELECT revision, target FROM update_revision WHERE audience = ?1",
      [&self.audience], |row| Ok((row.get(0)?, row.get(1)?)),
    ).optional().map_err(|_| Error::Storage)?;
    if let Some((previous, target)) = last {
      if revision < previous || (revision == previous && self.target != target) {
        return Err(Error::Revision);
      }
    }
    transaction.execute(
      "INSERT INTO update_revision (audience, revision, target) VALUES (?1, ?2, ?3)
       ON CONFLICT(audience) DO UPDATE SET revision = excluded.revision, target = excluded.target
       WHERE excluded.revision > update_revision.revision",
      params![self.audience, revision, self.target],
    ).map_err(|_| Error::Storage)?;
    transaction.commit().map_err(|_| Error::Storage)
  }

  /// Нормализованные метаданные для `Updater::restore_update`. Tauri самостоятельно сверяет
  /// подпись Minisign и версию перед установкой.
  pub(crate) fn tauri_manifest(&self, feed: &SignedFeed) -> Value {
    json!({
      "version": self.version.to_string(),
      "url": self.url.as_str(),
      "signature": feed.signature,
      "notes": feed.notes,
    })
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::desktop::{MACOS, WINDOWS};

  #[derive(Deserialize)]
  struct Vectors {
    origin: String,
    now_ms: u64,
    keys: Keys,
    cases: Vec<Case>,
    assets: BTreeMap<String, String>,
  }

  #[derive(Deserialize)]
  struct Keys {
    artifact: BTreeMap<String, String>,
    decision: BTreeMap<String, String>,
  }

  #[derive(Deserialize)]
  struct Case {
    name: String,
    expected_platform: String,
    expected_channel: String,
    expected_audience: String,
    manifest: Manifest,
    valid: bool,
  }

  #[derive(Deserialize)]
  struct Manifest {
    artifact: String,
    decision: String,
  }

  fn windows_vectors() -> (Trust, Vectors) {
    let vectors: Vectors = serde_json::from_str(include_str!("../../../updates/signing-vectors.json")).unwrap();
    let encoded = |keys: &BTreeMap<_, String>| keys.values().cloned().collect::<Vec<_>>().join(",");
    let trust = Trust::new(&encoded(&vectors.keys.artifact), &encoded(&vectors.keys.decision)).unwrap();
    (trust, vectors)
  }

  fn feed(case: &Case) -> SignedFeed {
    SignedFeed {
      artifact: case.manifest.artifact.clone(),
      decision: case.manifest.decision.clone(),
      signature: "verified-by-tauri".into(),
      notes: None, notes_scope: None,
    }
  }

  #[test]
  fn verifies_shared_windows_vectors_and_exact_artifact_bytes() {
    let (trust, vectors) = windows_vectors();
    let root = format!("{}/downloads/", vectors.origin);
    for case in vectors.cases.iter().filter(|case| case.expected_platform == "windows") {
      let verified = trust.verify_for(
        WINDOWS, &feed(case), &case.expected_audience, &case.expected_channel, vectors.now_ms, &root,
      );
      assert_eq!(verified.is_ok(), case.valid, "{}", case.name);
      if let Ok(verified) = verified {
        let mut bytes = URL_SAFE_NO_PAD.decode(&vectors.assets["windows"]).unwrap();
        verified.verify_bytes(&bytes).unwrap();
        bytes[0] ^= 1;
        assert_eq!(verified.verify_bytes(&bytes), Err(Error::Content));
        assert_eq!(verified.tauri_manifest(&feed(case))["version"], "1.2.3");
      }
    }
  }

  #[test]
  fn signed_macos_package_is_bound_to_the_right_platform_and_file() {
    // Проверочные данные получены из серверного update_signing на одноразовых тестовых ключах.
    let sample: Value = serde_json::from_str(include_str!("../../../updates/macos-signing-vector.json")).unwrap();
    let trust = Trust::new(sample["ci"].as_str().unwrap(), sample["server"].as_str().unwrap()).unwrap();
    let mut feed: SignedFeed = serde_json::from_value(sample["feed"].clone()).unwrap();
    let scope = expected_audience(MACOS, None, "release", "1.2.0+41");
    let verify = |platform, f: &SignedFeed| trust.verify_for(platform, f, &scope, "release", 3000, DOWNLOAD_ROOT);
    let policy = verify(MACOS, &feed).unwrap();
    assert_eq!(policy.version.to_string(), "1.2.0+42");
    assert_eq!(policy.url.path(), "/downloads/release/macos-v1.2.0+42/Sonar.app.tar.gz");
    assert!(verify(WINDOWS, &feed).is_err());
    assert!(policy.verify_bytes(b"Mac universal fixture").is_ok());
    assert!(policy.verify_bytes(b"Mac universal changed").is_err());
    assert!(trust.verify_for(MACOS, &feed, &scope, "release", 5000, DOWNLOAD_ROOT).is_err());
    feed.signature.clear();
    assert!(verify(MACOS, &feed).is_err());
    let (windows_trust, vectors) = windows_vectors();
    let case = &vectors.cases[0];
    assert!(windows_trust.verify_for(MACOS, &self::feed(case), &case.expected_audience, &case.expected_channel,
                                     vectors.now_ms, &format!("{}/downloads/", vectors.origin)).is_err());
  }

  fn verified_windows_case() -> VerifiedUpdate {
    let (trust, vectors) = windows_vectors();
    let case = &vectors.cases[0];
    let root = format!("{}/downloads/", vectors.origin);
    trust.verify_for(WINDOWS, &feed(case), &case.expected_audience, &case.expected_channel, vectors.now_ms, &root).unwrap()
  }

  #[test]
  fn expired_decision_is_renewed_by_a_fresh_one_for_the_same_file() {
    let mut old = verified_windows_case();
    let (_, vectors) = windows_vectors();
    old.expires_at = vectors.now_ms - 1;
    assert_eq!(old.check_scope(&old.audience, &old.channel, vectors.now_ms), Err(Error::Expired));
    let mut fresh = verified_windows_case();
    fresh.revision += 1;
    fresh.expires_at += 900_000;
    let renewed = old.renew(Some(fresh)).unwrap();
    assert_eq!(renewed.revision, old.revision + 1);
    assert_eq!(renewed.verify_bytes(b"x"), Err(Error::Content));
  }

  #[test]
  fn install_after_expiry_keeps_the_downloaded_bytes_only_for_the_same_file() {
    let (_, vectors) = windows_vectors();
    let bytes = URL_SAFE_NO_PAD.decode(&vectors.assets["windows"]).unwrap();
    let mut old = verified_windows_case();
    old.expires_at = vectors.now_ms - 1;
    old.verify_bytes(&bytes).unwrap();
    let renewed = old.renew(Some(verified_windows_case())).unwrap();
    renewed.verify_bytes(&bytes).unwrap();
    renewed.check_scope(&renewed.audience, &renewed.channel, vectors.now_ms).unwrap();
    let mut other = verified_windows_case();
    other.sha256 = "f".repeat(64);
    assert_eq!(old.renew(Some(other)).err(), Some(Error::Replaced));
  }

  #[test]
  fn renewal_for_another_file_or_without_a_decision_is_replaced_not_a_signature_error() {
    let old = verified_windows_case();
    assert_eq!(old.renew(None).err(), Some(Error::Replaced));
    for change in [
      |fresh: &mut VerifiedUpdate| fresh.sha256 = "0".repeat(64),
      |fresh: &mut VerifiedUpdate| fresh.size += 1,
      |fresh: &mut VerifiedUpdate| fresh.version = Version::parse("9.9.9").unwrap(),
    ] {
      let mut fresh = verified_windows_case();
      change(&mut fresh);
      assert_eq!(old.renew(Some(fresh)).err(), Some(Error::Replaced));
    }
  }

  #[test]
  fn revision_survives_reopen_and_allows_only_same_decision_or_new_revision() {
    let (trust, vectors) = windows_vectors();
    let case = &vectors.cases[0];
    let root = format!("{}/downloads/", vectors.origin);
    let mut verified = trust.verify_for(
      WINDOWS, &feed(case), &case.expected_audience, &case.expected_channel, vectors.now_ms, &root,
    ).unwrap();
    let mut random = [0; 16];
    ring::rand::SecureRandom::fill(&ring::rand::SystemRandom::new(), &mut random).unwrap();
    let path = std::env::temp_dir().join(format!("sonar-revisions-{}.db", URL_SAFE_NO_PAD.encode(random)));
    verified.accept_revision(&path).unwrap();
    verified.accept_revision(&path).unwrap();
    verified.target = "different-signed-target".into();
    assert_eq!(verified.accept_revision(&path), Err(Error::Revision));
    verified.revision += 1;
    verified.accept_revision(&path).unwrap();
    verified.revision -= 1;
    assert_eq!(verified.accept_revision(&path), Err(Error::Revision));
    verified.audience = expected_audience(WINDOWS, Some("another-account"), "beta", "1.0.0");
    verified.accept_revision(&path).unwrap();
    std::fs::remove_file(path).unwrap();
  }

  #[test]
  fn download_checks_origin_exact_path_and_channel() {
    let id = "windows-v1.2.3+4";
    let path = "https://try-sonar.ru/downloads/release/windows-v1.2.3%2B4/Sonar-setup.exe";
    assert!(download_url(WINDOWS, path, id, "beta", DOWNLOAD_ROOT).is_ok());
    for bad in [
      path.replace("https:", "http:"),
      path.replace("try-sonar.ru", "try-sonar.ru.example.test"),
      path.replace("/release/", "/dev/"),
      path.replace("/release/", "/release/../release/"),
      path.replace("%2B4", "%2B5"),
      format!("{path}#skip"),
      format!("{path}?unexpected=1"),
    ] {
      assert_eq!(download_url(WINDOWS, &bad, id, "beta", DOWNLOAD_ROOT), Err(Error::Metadata), "{bad}");
    }
  }

  #[test]
  fn account_and_channel_are_part_of_audience() {
    let scope = expected_audience(WINDOWS, Some("a"), "beta", "1.2.3+4");
    assert_eq!(scope, "09ec3b0bdb0df917857e6205a39b5e3b4ea1d63e498c84500a3cc6c495615057");
    assert_ne!(scope, expected_audience(MACOS, Some("a"), "beta", "1.2.3+4"));
    assert_ne!(scope, expected_audience(WINDOWS, None, "beta", "1.2.3+4"));
    assert_ne!(scope, expected_audience(WINDOWS, Some("b"), "beta", "1.2.3+4"));
    assert_ne!(scope, expected_audience(WINDOWS, Some("a"), "release", "1.2.3+4"));
    assert_ne!(scope, expected_audience(WINDOWS, Some("a"), "beta", "1.2.3+3"));
  }
}
