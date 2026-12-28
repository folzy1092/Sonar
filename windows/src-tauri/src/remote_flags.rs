//! Дистанционное отключение функций (docs/RELIABILITY_7.md п. 6). Сервер отдаёт в `GET /config` поле `feature_flags` —
//! подписанный ключом решений (тот же набор, что у обновлений) документ `sonar-flags+jws`. Флаг только ВЫКЛЮЧАЕТ
//! функцию из списка `KNOWN` на срок `until`; настройка пользователя не меняется.
//!
//! Правило ревизий: принимаем документ, если подпись и формат верны и пара (revision, issued_at) не младше уже виденной;
//! младшую не принимаем никогда. «Виденная» — наибольшая из трёх: сохранённый токен, отдельная отметка рядом с ним
//! (`remote-flags.mark`, переживает порчу токена и перезапуск) и принятое в этом процессе: порча токена не открывает
//! путь к откату — флагов нет, а младшие документы отметка всё равно не пускает. Нет встроенных ключей — флаги не действуют никогда. Просрочка (`expires_at`) ревизию
//! не стирает, но функцию возвращает: срок и `until` проверяет интерфейс по часам (`remote-flags.svelte.ts`).
use std::collections::BTreeMap;
use std::fmt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::de::{self, MapAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;
use tauri::{AppHandle, Manager, State};

use crate::commands::Db;
use crate::services::Core;
use crate::signed_updates::{Error as SignedError, KeySet, Trust, verify_jws};

const FLAGS_TYPE: &str = "sonar-flags+jws";
const FILE: &str = "remote-flags.jws";
const MARK_FILE: &str = "remote-flags.mark";
// Одна подписанная политика v1 для обоих настольных клиентов, включая клипы.
const DESKTOP_POLICY: &str = "windows";
const PLATFORMS: [&str; 3] = ["android", "ios", "windows"];
/// Флаги, которые этот клиент умеет применять. Остальные имена валидны, но пропускаются.
const SHARED_FLAGS: [&str; 1] = ["blend"];
const KNOWN: [&str; 2] = [SHARED_FLAGS[0], "clips"];
const MAX_FLAGS: usize = 32;
const MAX_NAME_LEN: usize = 32;
const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;
const MAX_CONFIG_BYTES: usize = 256 * 1024;
const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const NETWORK: &str = "remote_flags:network";
const INVALID: &str = "remote_flags:invalid";

type Res<T> = Result<T, String>;
/// (revision, issued_at): порядок кортежей — ровно правило «новее или равна по ревизии и не старше по выпуску».
type Stamp = (u64, u64);

#[derive(Debug, PartialEq, Eq)]
enum Error {
  Signed(SignedError),
  Format,
  Stale,
}

impl From<SignedError> for Error {
  fn from(error: SignedError) -> Self {
    Self::Signed(error)
  }
}

impl fmt::Display for Error {
  fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
    out.write_str(match self {
      Self::Signed(_) => "Feature flags signature is invalid",
      Self::Format => "Feature flags document is invalid",
      Self::Stale => "Feature flags revision is older than the saved one",
    })
  }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FlagValue {
  platforms: Vec<String>,
  until: u64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Payload {
  revision: u64,
  issued_at: u64,
  expires_at: u64,
  #[serde(deserialize_with = "unique_flags")]
  flags: BTreeMap<String, FlagValue>,
}

/// Объект флагов без повторов имён (serde молча берёт последнее) и не длиннее `MAX_FLAGS`.
fn unique_flags<'de, D: Deserializer<'de>>(deserializer: D) -> Result<BTreeMap<String, FlagValue>, D::Error> {
  struct Unique;
  impl<'de> Visitor<'de> for Unique {
    type Value = BTreeMap<String, FlagValue>;
    fn expecting(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
      out.write_str("an object of feature flags")
    }
    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
      let mut flags = BTreeMap::new();
      while let Some((name, value)) = map.next_entry::<String, FlagValue>()? {
        if flags.len() >= MAX_FLAGS || flags.contains_key(&name) {
          return Err(de::Error::custom("too many or duplicate flags"));
        }
        flags.insert(name, value);
      }
      Ok(flags)
    }
  }
  deserializer.deserialize_map(Unique)
}

fn valid_name(name: &str) -> bool {
  let bytes = name.as_bytes();
  (1..=MAX_NAME_LEN).contains(&bytes.len())
    && bytes[0].is_ascii_lowercase()
    && bytes.iter().all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || *byte == b'_')
}

fn valid_platforms(platforms: &[String]) -> bool {
  !platforms.is_empty()
    && platforms.iter().all(|name| PLATFORMS.contains(&name.as_str()))
    && platforms.windows(2).all(|pair| pair[0] < pair[1])
}

fn in_range(value: u64) -> bool {
  (1..=MAX_SAFE_INTEGER).contains(&value)
}

/// Проверенный документ.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Document {
  revision: u64,
  issued_at: u64,
  expires_at: u64,
  flags: BTreeMap<String, (Vec<String>, u64)>,
}

impl Document {
  fn stamp(&self) -> Stamp {
    (self.revision, self.issued_at)
  }

  /// Функция выключена на этой платформе в момент `now_ms`; иначе работает как обычно. В работе то же правило
  /// считает окно по часам (`remote-flags.svelte.ts`); здесь оно — эталон для тестов и общих векторов.
  #[cfg_attr(not(test), allow(dead_code))]
  pub(crate) fn disabled_at(&self, now_ms: u64, platform: &str, name: &str) -> bool {
    now_ms < self.expires_at
      && self.flags.get(name).is_some_and(|(platforms, until)| {
        platforms.iter().any(|item| item == platform) && now_ms < *until
      })
  }
}

fn parse(token: &str, keys: &KeySet) -> Result<Document, Error> {
  let payload: Payload = verify_jws(token, FLAGS_TYPE, keys)?;
  if !in_range(payload.revision) || !in_range(payload.issued_at) || !in_range(payload.expires_at)
    || payload.expires_at <= payload.issued_at
  {
    return Err(Error::Format);
  }
  let mut flags = BTreeMap::new();
  for (name, value) in payload.flags {
    if !valid_name(&name) || !valid_platforms(&value.platforms) || !in_range(value.until) {
      return Err(Error::Format);
    }
    flags.insert(name, (value.platforms, value.until));
  }
  Ok(Document { revision: payload.revision, issued_at: payload.issued_at, expires_at: payload.expires_at, flags })
}

// ---- файл --------------------------------------------------------------------------------------------------------

/// Сохранённый документ; нет файла, порча, чужая подпись или формат — как будто его нет.
fn read_saved(dir: &Path, keys: &KeySet) -> Option<Document> {
  let token = std::fs::read_to_string(dir.join(FILE)).ok()?;
  parse(token.trim(), keys).ok()
}

/// Временный файл `<имя>.tmp` и переименование: оборванная запись не оставит полфайла.
fn write_atomic(dir: &Path, name: &str, content: &str) -> std::io::Result<()> {
  use std::io::Write;
  std::fs::create_dir_all(dir)?;
  let tmp = dir.join(format!("{name}.tmp"));
  let mut file = std::fs::File::create(&tmp)?;
  file.write_all(content.as_bytes())?;
  file.sync_all()?;
  drop(file);
  std::fs::rename(&tmp, dir.join(name)).inspect_err(|_| {
    let _ = std::fs::remove_file(&tmp);
  })
}

/// Отметка: наибольшая принятая пара. Нет файла или порча — как будто её нет.
fn read_mark(dir: &Path) -> Option<Stamp> {
  let text = std::fs::read_to_string(dir.join(MARK_FILE)).ok()?;
  let (revision, issued_at) = text.trim().split_once(' ')?;
  let stamp = (revision.parse().ok()?, issued_at.parse().ok()?);
  (in_range(stamp.0) && in_range(stamp.1)).then_some(stamp)
}

fn write_mark(dir: &Path, stamp: Stamp) {
  if let Err(error) = write_atomic(dir, MARK_FILE, &format!("{} {}", stamp.0, stamp.1)) {
    log::warn!("[remote_flags] отметка ревизии не сохранена: {error}");
  }
}

// ---- правило ревизий ---------------------------------------------------------------------------------------------

/// Самая младшая допустимая пара: максимум из отметки, сохранённого токена и виденного в этом процессе (`seen`
/// растёт). Если токен или процесс знают больше отметки — отметка подтягивается.
fn floor(dir: &Path, seen: &mut Option<Stamp>, saved: Option<&Document>) -> Option<Stamp> {
  let mark = read_mark(dir);
  *seen = (*seen).max(mark).max(saved.map(Document::stamp));
  if *seen > mark {
    if let Some(stamp) = *seen {
      write_mark(dir, stamp);
    }
  }
  *seen
}

/// Проверить токен, применить правило ревизий и сохранить принятый. Результат — документ, который теперь действует.
fn accept(dir: &Path, keys: &KeySet, seen: &mut Option<Stamp>, token: &str) -> Result<Document, Error> {
  let document = parse(token, keys)?;
  let saved = read_saved(dir, keys);
  if floor(dir, seen, saved.as_ref()) > Some(document.stamp()) {
    return Err(Error::Stale);
  }
  // отметка раньше токена: оборвётся запись между ними — младшую всё равно не пустим
  write_mark(dir, document.stamp());
  if let Err(error) = write_atomic(dir, FILE, token) {
    // действует и без файла: до перезапуска, а `seen` с отметкой не дадут принять младшую
    log::warn!("[remote_flags] документ не сохранён: {error}");
  }
  *seen = Some(document.stamp());
  Ok(document)
}

/// Действующий документ из файла (и подъём `seen`).
fn current(dir: &Path, keys: &KeySet, seen: &mut Option<Stamp>) -> Option<Document> {
  let saved = read_saved(dir, keys);
  floor(dir, seen, saved.as_ref());
  saved
}

// ---- состояние для окна -----------------------------------------------------------------------------------------

/// Что нужно окну: ревизия, срок документа и `until` известных имён, выключенных на этой платформе. Время решает окно.
#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub(crate) struct RemoteState {
  revision: u64,
  expires_at: u64,
  off: BTreeMap<String, u64>,
}

fn state_of(document: Option<&Document>) -> RemoteState {
  let Some(document) = document else { return RemoteState::default() };
  let off = document.flags.iter()
    .filter(|(name, (platforms, _))| KNOWN.contains(&name.as_str()) && platforms.iter().any(|item| item == DESKTOP_POLICY))
    .map(|(name, (_, until))| (name.clone(), *until))
    .collect();
  RemoteState { revision: document.revision, expires_at: document.expires_at, off }
}

/// Одно чтение-запись за раз; `seen` — виденное за процесс.
static GUARD: Mutex<Option<Stamp>> = Mutex::new(None);

fn keys() -> Option<KeySet> {
  match Trust::embedded() {
    Ok(Some(trust)) => Some(trust.decision_keys().clone()),
    Ok(None) => None,
    Err(error) => {
      log::warn!("[remote_flags] ключи не разобраны: {error}");
      None
    }
  }
}

fn data_dir(app: &AppHandle) -> Res<PathBuf> {
  app.path().app_data_dir().map_err(|_| "remote_flags:no_dir".to_owned())
}

fn saved_state(dir: &Path) -> RemoteState {
  let Some(keys) = keys() else { return RemoteState::default() };
  let mut seen = GUARD.lock().unwrap_or_else(|e| e.into_inner());
  state_of(current(dir, &keys, &mut seen).as_ref())
}

/// Native clip search must honor the same signed cache before calling Sonar or a guest catalog.
pub(crate) fn guard_clips(app: &AppHandle) -> Res<()> {
  let state = saved_state(&data_dir(app)?);
  let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as u64;
  if disabled_in_state(&state, "clips", now) { Err("clip_search_disabled".to_owned()) } else { Ok(()) }
}

fn disabled_in_state(state: &RemoteState, name: &str, now: u64) -> bool {
  now < state.expires_at && state.off.get(name).is_some_and(|until| now < *until)
}

/// Что сохранено (без сети): подпись и формат перепроверяются при каждом чтении.
#[tauri::command]
pub(crate) fn remote_flags_state(app: AppHandle) -> Res<RemoteState> {
  Ok(saved_state(&data_dir(&app)?))
}

/// `GET /config` → `feature_flags` → проверка → правило ревизий → файл. Ошибка сети или формата состояние не меняет.
#[tauri::command]
pub(crate) async fn remote_flags_refresh(
  app: AppHandle, core: State<'_, Arc<Core>>, db: State<'_, Db>,
) -> Res<RemoteState> {
  crate::offline::guard()?;
  let dir = data_dir(&app)?;
  let Some(keys) = keys() else { return Ok(RemoteState::default()) };
  let root = crate::account::base(&db.0);
  let config = fetch_config(&core, &root).await?;
  crate::offline::guard()?;
  // сервер не прислал поле (журнал пуст или нет ключа): документа нет — прежнее состояние
  let Some(token) = config.get("feature_flags").and_then(Value::as_str) else { return Ok(saved_state(&dir)) };
  let mut seen = GUARD.lock().unwrap_or_else(|e| e.into_inner());
  match accept(&dir, &keys, &mut seen, token) {
    Ok(document) => Ok(state_of(Some(&document))),
    Err(Error::Stale) => Ok(state_of(current(&dir, &keys, &mut seen).as_ref())),
    Err(error) => {
      log::warn!("[remote_flags] документ отклонён: {error}");
      Err(INVALID.to_owned())
    }
  }
}

async fn fetch_config(core: &Core, root: &str) -> Res<Value> {
  let mut response = core.sonar().get(format!("{root}/config")).timeout(REQUEST_TIMEOUT).send().await
    .map_err(|_| NETWORK.to_owned())?;
  if !response.status().is_success() {
    return Err(NETWORK.to_owned());
  }
  let mut body = Vec::new();
  while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK.to_owned())? {
    if body.len() + chunk.len() > MAX_CONFIG_BYTES {
      return Err(NETWORK.to_owned());
    }
    body.extend_from_slice(&chunk);
  }
  serde_json::from_slice(&body).map_err(|_| NETWORK.to_owned())
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::signed_updates::key_set;
  use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
  use ring::signature::{Ed25519KeyPair, KeyPair};
  use serde_json::json;
  use sha2::{Digest, Sha256};
  use std::sync::atomic::{AtomicU32, Ordering};

  const NOW: u64 = 1_800_000_000_000;
  const HOUR: u64 = 3_600_000;

  fn pair(seed: u8) -> (Ed25519KeyPair, KeySet, String) {
    let pair = Ed25519KeyPair::from_seed_unchecked(&[seed; 32]).unwrap();
    let public = URL_SAFE_NO_PAD.encode(pair.public_key().as_ref());
    let kid = URL_SAFE_NO_PAD.encode(Sha256::digest(pair.public_key().as_ref()));
    (pair, key_set(&public).unwrap(), kid)
  }

  fn sign_with(pair: &Ed25519KeyPair, header: &Value, payload: &Value) -> String {
    let message = format!(
      "{}.{}", URL_SAFE_NO_PAD.encode(header.to_string()), URL_SAFE_NO_PAD.encode(payload.to_string()),
    );
    format!("{message}.{}", URL_SAFE_NO_PAD.encode(pair.sign(message.as_bytes()).as_ref()))
  }

  fn doc(revision: u64, issued_at: u64, flags: Value) -> Value {
    json!({"revision": revision, "issued_at": issued_at, "expires_at": issued_at + 72 * HOUR, "flags": flags})
  }

  fn blend_off() -> Value {
    json!({"blend": {"platforms": ["windows"], "until": NOW + 24 * HOUR}})
  }

  fn temp_dir(tag: &str) -> PathBuf {
    static N: AtomicU32 = AtomicU32::new(0);
    let dir = std::env::temp_dir().join(format!("sonar-flags-{tag}-{}-{}", std::process::id(), N.fetch_add(1, Ordering::Relaxed)));
    let _ = std::fs::remove_dir_all(&dir);
    dir
  }

  struct Fixture {
    pair: Ed25519KeyPair,
    keys: KeySet,
    kid: String,
  }

  impl Fixture {
    fn new() -> Self {
      let (pair, keys, kid) = pair(7);
      Self { pair, keys, kid }
    }
    fn header(&self) -> Value {
      json!({"alg": "EdDSA", "kid": self.kid, "typ": FLAGS_TYPE})
    }
    fn token(&self, payload: &Value) -> String {
      sign_with(&self.pair, &self.header(), payload)
    }
    fn parse(&self, payload: &Value) -> Result<Document, Error> {
      parse(&self.token(payload), &self.keys)
    }
  }

  #[test]
  fn valid_document_disables_only_listed_windows_flag_within_both_deadlines() {
    let fixture = Fixture::new();
    let flags = json!({
      "blend": {"platforms": ["ios", "windows"], "until": NOW + HOUR},
      "other": {"platforms": ["ios"], "until": NOW + HOUR},
    });
    let document = fixture.parse(&doc(5, NOW, flags)).unwrap();
    assert!(document.disabled_at(NOW, "windows", "blend"));
    assert!(document.disabled_at(NOW + HOUR - 1, "windows", "blend"));
    assert!(!document.disabled_at(NOW + HOUR, "windows", "blend"), "until наступил — функция работает");
    assert!(!document.disabled_at(NOW, "android", "blend"));
    assert!(!document.disabled_at(NOW, "windows", "other"), "флага для Windows нет");
    assert!(!document.disabled_at(NOW, "windows", "missing"));
  }

  #[test]
  fn expired_document_disables_nothing_but_keeps_its_revision() {
    let fixture = Fixture::new();
    let payload = json!({
      "revision": 9, "issued_at": NOW, "expires_at": NOW + HOUR,
      "flags": {"blend": {"platforms": ["windows"], "until": NOW + 100 * HOUR}},
    });
    let document = fixture.parse(&payload).unwrap();
    assert!(document.disabled_at(NOW + HOUR - 1, "windows", "blend"));
    assert!(!document.disabled_at(NOW + HOUR, "windows", "blend"));
    assert_eq!(document.stamp(), (9, NOW));
  }

  #[test]
  fn clips_reaches_the_window_and_native_gate_only_for_signed_windows_scope() {
    let fixture = Fixture::new();
    let payload = |platform| doc(5, NOW, json!({"clips": {"platforms": [platform], "until": NOW + HOUR}}));
    let state = state_of(Some(&fixture.parse(&payload("windows")).unwrap()));
    assert_eq!(state.off["clips"], NOW + HOUR);
    assert!(disabled_in_state(&state, "clips", NOW));
    assert!(!disabled_in_state(&state, "clips", NOW + HOUR));
    assert!(!disabled_in_state(&state, "blend", NOW));
    let other = state_of(Some(&fixture.parse(&payload("ios")).unwrap()));
    assert!(!disabled_in_state(&other, "clips", NOW));
    let short = RemoteState { expires_at: NOW + 1, ..state };
    assert!(!disabled_in_state(&short, "clips", NOW + 1));
  }

  #[test]
  fn unknown_flag_names_are_valid_but_not_exposed_to_the_window() {
    let fixture = Fixture::new();
    let flags = json!({
      "blend": {"platforms": ["windows"], "until": NOW + HOUR},
      "future_feature": {"platforms": ["windows"], "until": NOW + HOUR},
    });
    let document = fixture.parse(&doc(1, NOW, flags)).unwrap();
    assert_eq!(document.flags.len(), 2);
    let state = state_of(Some(&document));
    assert_eq!(state.off.keys().collect::<Vec<_>>(), vec!["blend"]);
    assert_eq!(state.off["blend"], NOW + HOUR);
  }

  #[test]
  fn header_must_be_exactly_alg_kid_typ_with_our_type_and_known_key() {
    let fixture = Fixture::new();
    let payload = doc(1, NOW, json!({}));
    let sign = |header: Value| sign_with(&fixture.pair, &header, &payload);
    let good = fixture.header();
    assert!(parse(&sign(good.clone()), &fixture.keys).is_ok());
    for header in [
      json!({"alg": "EdDSA", "kid": fixture.kid, "typ": "sonar-decision+jws"}),
      json!({"alg": "none", "kid": fixture.kid, "typ": FLAGS_TYPE}),
      json!({"alg": "EdDSA", "kid": "unknown", "typ": FLAGS_TYPE}),
      json!({"alg": "EdDSA", "kid": fixture.kid, "typ": FLAGS_TYPE, "extra": 1}),
      json!({"alg": "EdDSA", "kid": fixture.kid}),
    ] {
      assert!(matches!(parse(&sign(header.clone()), &fixture.keys), Err(Error::Signed(_))), "{header}");
    }
  }

  #[test]
  fn tampered_payload_or_signature_or_foreign_key_is_rejected() {
    let fixture = Fixture::new();
    let token = fixture.token(&doc(1, NOW, json!({})));
    let (head, signature) = token.rsplit_once('.').unwrap();
    let (header, _) = head.split_once('.').unwrap();
    let other = format!("{header}.{}.{signature}", URL_SAFE_NO_PAD.encode(doc(2, NOW, json!({})).to_string()));
    assert!(matches!(parse(&other, &fixture.keys), Err(Error::Signed(_))));
    assert!(matches!(parse(&format!("{head}.AAAA"), &fixture.keys), Err(Error::Signed(_))));
    assert!(matches!(parse("", &fixture.keys), Err(Error::Signed(_))));
    assert!(matches!(parse("a.b", &fixture.keys), Err(Error::Signed(_))));
    let (_, foreign, _) = pair(9);
    assert!(matches!(parse(&token, &foreign), Err(Error::Signed(_))), "чужой набор ключей");
    assert!(matches!(parse(&"x".repeat(20_000), &fixture.keys), Err(Error::Signed(_))));
  }

  #[test]
  fn payload_format_violations_are_rejected_even_when_signed() {
    let fixture = Fixture::new();
    let ok = json!({"platforms": ["windows"], "until": NOW + HOUR});
    let many: serde_json::Map<String, Value> = (0..33).map(|n| (format!("f{n}"), ok.clone())).collect();
    let max_ok: serde_json::Map<String, Value> = (0..32).map(|n| (format!("f{n}"), ok.clone())).collect();
    assert!(fixture.parse(&doc(1, NOW, Value::Object(max_ok))).is_ok());
    let cases = vec![
      ("лишнее поле верхнего уровня", json!({"revision": 1, "issued_at": NOW, "expires_at": NOW + 1, "flags": {}, "x": 1})),
      ("нет flags", json!({"revision": 1, "issued_at": NOW, "expires_at": NOW + 1})),
      ("expires_at = issued_at", json!({"revision": 1, "issued_at": NOW, "expires_at": NOW, "flags": {}})),
      ("expires_at < issued_at", json!({"revision": 1, "issued_at": NOW, "expires_at": NOW - 1, "flags": {}})),
      ("revision 0", json!({"revision": 0, "issued_at": NOW, "expires_at": NOW + 1, "flags": {}})),
      ("revision > 2^53-1", json!({"revision": 1u64 << 53, "issued_at": NOW, "expires_at": NOW + 1, "flags": {}})),
      ("revision дробное", json!({"revision": 1.5, "issued_at": NOW, "expires_at": NOW + 1, "flags": {}})),
      ("revision строкой", json!({"revision": "1", "issued_at": NOW, "expires_at": NOW + 1, "flags": {}})),
      ("33 флага", doc(1, NOW, Value::Object(many))),
      ("имя с заглавной", doc(1, NOW, json!({"Blend": ok}))),
      ("имя с цифры", doc(1, NOW, json!({"1blend": ok}))),
      ("имя с дефисом", doc(1, NOW, json!({"blend-x": ok}))),
      ("пустое имя", doc(1, NOW, json!({"": ok}))),
      ("имя 33 символа", doc(1, NOW, json!({"a".repeat(33): ok}))),
      ("platforms пустой", doc(1, NOW, json!({"blend": {"platforms": [], "until": NOW}}))),
      ("platforms не по порядку", doc(1, NOW, json!({"blend": {"platforms": ["windows", "ios"], "until": NOW}}))),
      ("platforms с повтором", doc(1, NOW, json!({"blend": {"platforms": ["ios", "ios"], "until": NOW}}))),
      ("неизвестная платформа", doc(1, NOW, json!({"blend": {"platforms": ["linux"], "until": NOW}}))),
      ("лишнее поле значения", doc(1, NOW, json!({"blend": {"platforms": ["ios"], "until": NOW, "x": 1}}))),
      ("until 0", doc(1, NOW, json!({"blend": {"platforms": ["ios"], "until": 0}}))),
      ("until дробное", doc(1, NOW, json!({"blend": {"platforms": ["ios"], "until": 1.5}}))),
      ("until отрицательное", doc(1, NOW, json!({"blend": {"platforms": ["ios"], "until": -5}}))),
      ("flags списком", doc(1, NOW, json!([]))),
    ];
    for (name, payload) in cases {
      assert!(fixture.parse(&payload).is_err(), "{name}");
    }
  }

  #[test]
  fn duplicate_flag_names_in_signed_json_are_rejected() {
    let fixture = Fixture::new();
    let raw = format!(
      r#"{{"revision":1,"issued_at":{NOW},"expires_at":{},"flags":{{"blend":{{"platforms":["ios"],"until":{NOW}}},"blend":{{"platforms":["windows"],"until":{NOW}}}}}}}"#,
      NOW + 1,
    );
    let message = format!("{}.{}", URL_SAFE_NO_PAD.encode(fixture.header().to_string()), URL_SAFE_NO_PAD.encode(raw));
    let token = format!("{message}.{}", URL_SAFE_NO_PAD.encode(fixture.pair.sign(message.as_bytes()).as_ref()));
    assert!(matches!(parse(&token, &fixture.keys), Err(Error::Signed(SignedError::Metadata))));
  }

  fn accepted_revision(dir: &Path, fixture: &Fixture, seen: &mut Option<Stamp>) -> Option<u64> {
    current(dir, &fixture.keys, seen).map(|document| document.revision)
  }

  #[test]
  fn revision_rule_accepts_newer_and_equal_not_older() {
    let fixture = Fixture::new();
    let dir = temp_dir("order");
    let mut seen = None;
    let mut give = |revision: u64, issued_at: u64| {
      accept(&dir, &fixture.keys, &mut seen, &fixture.token(&doc(revision, issued_at, blend_off())))
    };
    assert!(give(10, NOW).is_ok());
    assert_eq!(give(9, NOW + HOUR), Err(Error::Stale), "младшая ревизия — никогда, даже с поздним issued_at");
    assert_eq!(give(10, NOW - 1), Err(Error::Stale), "та же ревизия, но выпущена раньше");
    assert!(give(10, NOW).is_ok(), "та же ревизия и тот же issued_at");
    assert!(give(10, NOW + 1).is_ok(), "та же ревизия, выпущена позже");
    assert!(give(11, NOW - HOUR).is_ok(), "ревизия выше — issued_at не важен");
    assert_eq!(give(10, NOW + HOUR), Err(Error::Stale));
    assert_eq!(accepted_revision(&dir, &fixture, &mut None), Some(11));
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn rejected_documents_leave_the_saved_one_untouched() {
    let fixture = Fixture::new();
    let dir = temp_dir("untouched");
    let mut seen = None;
    let first = fixture.token(&doc(5, NOW, blend_off()));
    accept(&dir, &fixture.keys, &mut seen, &first).unwrap();
    let before = std::fs::read_to_string(dir.join(FILE)).unwrap();
    let stale = fixture.token(&doc(4, NOW, json!({})));
    let bad = fixture.token(&doc(6, NOW, json!({"BAD": {"platforms": ["ios"], "until": NOW}})));
    assert_eq!(accept(&dir, &fixture.keys, &mut seen, &stale), Err(Error::Stale));
    assert_eq!(accept(&dir, &fixture.keys, &mut seen, &bad), Err(Error::Format));
    assert_eq!(std::fs::read_to_string(dir.join(FILE)).unwrap(), before);
    assert!(!dir.join("remote-flags.jws.tmp").exists());
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn accepted_document_survives_restart_and_is_rechecked_on_read() {
    let fixture = Fixture::new();
    let dir = temp_dir("restart");
    accept(&dir, &fixture.keys, &mut None, &fixture.token(&doc(3, NOW, blend_off()))).unwrap();
    let state = state_of(current(&dir, &fixture.keys, &mut None).as_ref());
    assert_eq!((state.revision, state.off.get("blend").copied()), (3, Some(NOW + 24 * HOUR)));
    let (_, foreign, _) = pair(9);
    assert_eq!(state_of(current(&dir, &foreign, &mut None).as_ref()), RemoteState::default(), "ключ сменился — файл не годится");
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn corrupt_token_means_no_flags_but_the_mark_still_blocks_older_after_restart() {
    let fixture = Fixture::new();
    let dir = temp_dir("corrupt");
    let mut seen = None;
    accept(&dir, &fixture.keys, &mut seen, &fixture.token(&doc(5, NOW, blend_off()))).unwrap();
    std::fs::write(dir.join(FILE), b"\x00not a token\xff").unwrap();
    // «перезапуск»: те же файлы, процесс ничего не видел
    assert_eq!(accepted_revision(&dir, &fixture, &mut None), None, "порча токена = флагов нет");
    assert_eq!(state_of(None), RemoteState::default());
    let older = fixture.token(&doc(4, NOW + HOUR, json!({})));
    assert_eq!(accept(&dir, &fixture.keys, &mut None, &older), Err(Error::Stale), "rev 4 после принятого rev 5");
    assert_eq!(accept(&dir, &fixture.keys, &mut seen, &older), Err(Error::Stale), "и в том же процессе");
    let same_issued = fixture.token(&doc(5, NOW, blend_off()));
    assert!(accept(&dir, &fixture.keys, &mut None, &same_issued).is_ok(), "rev 5 с тем же issued_at");
    std::fs::write(dir.join(FILE), "garbage").unwrap();
    assert_eq!(accept(&dir, &fixture.keys, &mut None, &fixture.token(&doc(5, NOW - 1, json!({})))), Err(Error::Stale));
    assert!(accept(&dir, &fixture.keys, &mut None, &fixture.token(&doc(5, NOW + 1, json!({})))).is_ok(), "rev 5, issued_at новее");
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn corrupt_or_missing_mark_falls_back_to_the_valid_token() {
    let fixture = Fixture::new();
    let dir = temp_dir("mark");
    accept(&dir, &fixture.keys, &mut None, &fixture.token(&doc(6, NOW, blend_off()))).unwrap();
    assert_eq!(read_mark(&dir), Some((6, NOW)));
    for damage in [None, Some("junk"), Some("6"), Some("0 0")] {
      match damage {
        None => std::fs::remove_file(dir.join(MARK_FILE)).unwrap(),
        Some(text) => std::fs::write(dir.join(MARK_FILE), text).unwrap(),
      }
      assert_eq!(accept(&dir, &fixture.keys, &mut None, &fixture.token(&doc(5, NOW, json!({})))), Err(Error::Stale), "{damage:?}");
      assert_eq!(read_mark(&dir), Some((6, NOW)), "отметку восстановили из токена: {damage:?}");
    }
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn floor_rises_from_a_valid_saved_file_read_in_this_process() {
    let fixture = Fixture::new();
    let dir = temp_dir("floor");
    accept(&dir, &fixture.keys, &mut None, &fixture.token(&doc(8, NOW, json!({})))).unwrap();
    let mut seen = None;
    assert_eq!(accepted_revision(&dir, &fixture, &mut seen), Some(8));
    std::fs::write(dir.join(FILE), "garbage").unwrap();
    assert_eq!(accept(&dir, &fixture.keys, &mut seen, &fixture.token(&doc(7, NOW, json!({})))), Err(Error::Stale));
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn state_for_the_window_lists_only_known_windows_flags() {
    assert_eq!(state_of(None), RemoteState::default());
    let fixture = Fixture::new();
    let flags = json!({
      "blend": {"platforms": ["android", "ios"], "until": NOW + HOUR},
      "zzz": {"platforms": ["windows"], "until": NOW + HOUR},
    });
    let state = state_of(Some(&fixture.parse(&doc(2, NOW, flags)).unwrap()));
    assert_eq!(state, RemoteState { revision: 2, expires_at: NOW + 72 * HOUR, off: BTreeMap::new() });
  }

  #[test]
  fn atomic_write_leaves_no_temp_file_and_replaces_the_old_one() {
    let dir = temp_dir("atomic");
    write_atomic(&dir, FILE, "one").unwrap();
    write_atomic(&dir, FILE, "two").unwrap();
    assert_eq!(std::fs::read_to_string(dir.join(FILE)).unwrap(), "two");
    assert!(!dir.join("remote-flags.jws.tmp").exists());
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn without_embedded_keys_flags_never_apply() {
    // сборка без SONAR_UPDATE_*_PUBLIC_KEYS: ключей нет, `keys()` пуст, любое состояние — пустое
    if option_env!("SONAR_UPDATE_DECISION_PUBLIC_KEYS").is_some_and(|value| !value.trim().is_empty())
      || option_env!("SONAR_UPDATE_CI_PUBLIC_KEYS").is_some_and(|value| !value.trim().is_empty())
    {
      return;
    }
    assert!(keys().is_none());
    assert_eq!(saved_state(&temp_dir("nokeys")), RemoteState::default());
  }

  #[test]
  fn empty_key_set_verifies_nothing() {
    let fixture = Fixture::new();
    let token = fixture.token(&doc(1, NOW, blend_off()));
    assert!(matches!(parse(&token, &KeySet::new()), Err(Error::Signed(_))));
  }

  // ---- общие векторы с сервером, iPhone и Android (updates/flags-vectors.json) ----

  #[derive(Deserialize)]
  struct Vectors {
    now_ms: u64,
    known_flags: Vec<String>,
    keys: BTreeMap<String, String>,
    cases: Vec<Case>,
    sequences: Vec<Sequence>,
  }

  #[derive(Deserialize)]
  struct Case {
    name: String,
    token: String,
    valid: bool,
    revision: Option<u64>,
    disabled_at_now: BTreeMap<String, Vec<String>>,
  }

  #[derive(Deserialize)]
  struct Sequence {
    name: String,
    tokens: Vec<String>,
    accepted_revision_after: u64,
  }

  fn vectors() -> (Vectors, KeySet) {
    let vectors: Vectors = serde_json::from_str(include_str!("../../../updates/flags-vectors.json")).unwrap();
    let keys = key_set(&vectors.keys.values().cloned().collect::<Vec<_>>().join(",")).unwrap();
    (vectors, keys)
  }

  #[test]
  fn shared_vectors_match_validity_revision_and_disabled_state() {
    let (vectors, keys) = vectors();
    assert_eq!(vectors.known_flags, SHARED_FLAGS);
    for case in &vectors.cases {
      let document = parse(&case.token, &keys);
      assert_eq!(document.is_ok(), case.valid, "{}", case.name);
      let Ok(document) = document else { continue };
      assert_eq!(Some(document.revision), case.revision, "{}", case.name);
      let off: Vec<&str> = KNOWN.iter().copied()
        .filter(|name| document.disabled_at(vectors.now_ms, DESKTOP_POLICY, name)).collect();
      assert_eq!(off, case.disabled_at_now[DESKTOP_POLICY].iter().map(String::as_str).collect::<Vec<_>>(), "{}", case.name);
      let state = state_of(Some(&document));
      let window_off: Vec<&str> = state.off.iter()
        .filter(|(_, until)| vectors.now_ms < **until && vectors.now_ms < state.expires_at)
        .map(|(name, _)| name.as_str()).collect();
      assert_eq!(window_off, off, "{}: состояние для окна", case.name);
    }
  }

  #[test]
  fn shared_sequences_end_with_the_expected_accepted_revision() {
    let (vectors, keys) = vectors();
    for sequence in &vectors.sequences {
      let dir = temp_dir("vectors");
      let mut seen = None;
      for token in &sequence.tokens {
        let _ = accept(&dir, &keys, &mut seen, token);
      }
      let revision = current(&dir, &keys, &mut seen).map(|document| document.revision);
      assert_eq!(revision, Some(sequence.accepted_revision_after), "{}", sequence.name);
      let _ = std::fs::remove_dir_all(&dir);
    }
  }
}
