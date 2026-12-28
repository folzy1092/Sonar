//! Обмен с сервером Sonar (API.md §6): отправить неотправленное (`POST /sync/push`), забрать чужое
//! (`GET /sync/pull?since=`), отдельно — прослушивания (`POST /plays`). Обмен идёт, когда есть
//! адрес и токен сессии (вошли в аккаунт; `sync_once` зовут, когда они есть);
//! логика целиком проверена тестами на сервере в памяти (`MemoryServer`): два устройства одного
//! аккаунта обмениваются лайками, плейлистами, настройками и журналом волны.

use crate::settings_profile::PROFILE_REVIEWS;
use crate::store::{Change, Op, PendingBlob, PlayUpload, Store};
use anyhow::{bail, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};

/// Операций в одной отправке.
const PUSH_BATCH: usize = 500;
/// Тело одного `POST /sync/push`: больше ~16 КБ на соединение российские сети рвут (SERVER_DIAG §6).
const PUSH_BODY_MAX: usize = 16 * 1024;
/// Служебная часть тела: `{"ops":[]}`.
const PUSH_BODY_BASE: usize = 10;
/// Добавка к служебной части, когда есть флаг: `,"allow_mass_delete":true`.
const PUSH_BODY_MASS_DELETE: usize = 25;
/// Служебная часть тела прослушиваний: `{"plays":[]}`.
const PLAYS_BODY_BASE: usize = br#"{"ack_version":2,"plays":[]}"#.len();
/// Кусок картинки профиля за один запрос `Range`.
const BLOB_PART: u64 = 12 * 1024;
/// Прослушиваний в одной отправке.
const PLAYS_BATCH: usize = 500;

/// Ответ `POST /sync/push`: какие операции приняты (серверный `rev` в ответе клиенту не нужен —
/// свои изменения вернутся в `pull` и применятся без отправки обратно).
#[derive(Debug, Clone, Deserialize)]
pub struct PushReply {
  pub applied: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PullReply {
  pub rev: i64,
  pub changes: Vec<Change>,
  /// Сервер отдал не всё (предел ~1 МБ за ответ) — просить ещё с `rev`.
  #[serde(default)]
  pub more: bool,
}

/// Сколько страниц `pull` забирать за один обмен: первая синхронизация большой медиатеки — несколько МБ.
const PULL_PAGES: usize = 200;
/// Порция pull: 32 КБ JSON — после gzip сервера ~5–8 КБ, влезает в ~16 КБ, после которых российские сети рвут
/// соединение с зарубежным хостингом (2026-12). Старый сервер параметр не знает и отдаёт по-прежнему до 1 МБ.
const PULL_BYTES: i64 = 32 * 1024;
/// Без потолка зависший запрос держал синк, пока его не закроет система.
const REQUEST_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);

/// Куда отправлять: HTTP к серверу или сервер в памяти (тесты).
#[allow(async_fn_in_trait)]
pub trait Transport {
  /// Короткая операция с базой и проверка сессии неделимы. Сеть всегда вне замка.
  fn with_current<R>(&self, f: impl FnOnce() -> Result<R>) -> Result<R> {
    f()
  }
  fn image_session(&self) -> Option<&str> { None }
  /// `allow_mass_delete` — пользователь явно снимает много лайков: сервер применит удаление, а не откатит его.
  async fn push(&self, ops: &[Op], allow_mass_delete: bool) -> Result<PushReply>;
  async fn pull(&self, since: i64) -> Result<PullReply>;
  async fn plays(&self, plays: &[PlayUpload]) -> Result<usize>;
  /// Крупное значение по заглушке `$blob` (`GET /sync/blob/<sha>`, `range` — включительно). `None` — 404
  /// (строку уже заменили). По умолчанию крупных значений нет.
  async fn blob_part(&self, _sha: &str, _range: Option<(u64, u64)>) -> Result<Option<Vec<u8>>> {
    Ok(None)
  }
  /// Отправлять ли прослушивания. Хаб ПК в локальной сети их не берёт: своя статистика ПК уже у него,
  /// а на сервер они уедут, когда он появится (`remote/sync_hub.rs`).
  fn sends_plays(&self) -> bool {
    true
  }
}

/// Итог одного обмена.
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
pub struct SyncReport {
  pub pushed: usize,
  pub pulled: usize,
  pub plays: usize,
  #[serde(skip_serializing_if = "Option::is_none")]
  pub remaining: Option<usize>,
  pub unconfirmed: usize,
  pub more: bool,
}

#[derive(Clone, Copy, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum QueueKind { Library, Plays, Images }

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncStatus {
  state: &'static str,
  last_success_ms: Option<i64>,
  library: usize,
  plays: usize,
  images: usize,
  session: String,
}

// В sync_state хранится только локальная отметка области из нативного профиля.
// В интерфейс попадает лишь номер поколения, без адреса сервера и id пользователя.
pub(crate) fn owner_tag(key: Option<&str>) -> Option<String> {
  key.filter(|s| !s.is_empty() && *s != "guest").map(|s| format!("{:x}", Sha256::digest(s.as_bytes())))
}

/// Обмен подключениями следует той же локальной области, что и очередь библиотеки.
pub(crate) fn matching_session(db: &Mutex<Store>) -> Option<String> {
  PROFILE_REVIEWS.with_runtime_owner(|key, stamp| {
    let matches = owner_tag(key).is_some_and(|tag| {
      db.lock().ok().is_some_and(|s| s.sync_owner_matches(&tag).unwrap_or(false))
    });
    Ok(matches.then(|| stamp.to_owned()))
  }).ok().flatten()
}

/// Подключения музыкальных сервисов в Core пока общие для установки.
/// Не переносим их через обмен другого аккаунта, даже если у него уже своя библиотека.
pub(crate) fn credential_session(db: &Mutex<Store>) -> Option<String> {
  PROFILE_REVIEWS.with_runtime_owner(|key, stamp| {
    let matches = owner_tag(key).is_some_and(|tag| {
      db.lock().ok().is_some_and(|s| s.primary_library_active() && s.sync_owner_matches(&tag).unwrap_or(false))
    });
    Ok(matches.then(|| stamp.to_owned()))
  }).ok().flatten()
}

#[cfg(test)]
fn remember_owner(store: &Mutex<Store>, key: &str) {
  store.lock().unwrap().select_library(owner_tag(Some(key)).as_deref()).unwrap();
}

fn current_status(db: &Store, key: Option<&str>, session: &str) -> Result<SyncStatus> {
  let mut status = SyncStatus {
    state: "unavailable", last_success_ms: None, library: 0, plays: 0, images: 0, session: session.to_owned(),
  };
  let Some(tag) = owner_tag(key) else { return Ok(status) };
  if !db.sync_owner_matches(&tag)? {
    status.state = "other_owner";
    return Ok(status)
  }
  status.state = "ready";
  status.last_success_ms = db.sync_last_success()?;
  (status.library, status.plays, status.images) = db.sync_queue_sizes()?;
  Ok(status)
}

pub fn status(db: &Mutex<Store>) -> Result<SyncStatus> {
  PROFILE_REVIEWS.with_runtime_owner(|key, stamp| Ok(current_status(&db.lock().unwrap(), key, stamp)))
    .map_err(|_| anyhow::anyhow!("недоступно состояние сессии"))?
}


/// Один полный обмен: отправить всё своё (пачками), отправить прослушивания, забрать чужое.
/// База блокируется только на чтение и запись, не на время сети.
pub async fn sync_once(db: &Mutex<Store>, t: &impl Transport) -> Result<SyncReport> {
  sync_category(db, t, None).await
}

async fn sync_category(db: &Mutex<Store>, t: &impl Transport, only: Option<QueueKind>) -> Result<SyncReport> {
  let mut report = SyncReport::default();
  if only == Some(QueueKind::Images) {
    let (applied, unconfirmed) = retry_blobs(db, t).await?;
    report.pulled = applied;
    report.unconfirmed = unconfirmed;
    return Ok(report)
  }
  if only != Some(QueueKind::Plays) { push_changes(db, t, &mut report).await?; }
  if only != Some(QueueKind::Library) { send_plays(db, t, &mut report).await?; }
  if only != Some(QueueKind::Plays) { pull_changes(db, t, &mut report).await?; }
  Ok(report)
}

async fn push_changes(db: &Mutex<Store>, t: &impl Transport, report: &mut SyncReport) -> Result<()> {
  loop {
    let plan = t.with_current(|| db.lock().unwrap().pending_ops(PUSH_BATCH))?;
    if plan.ops.is_empty() {
      t.with_current(|| db.lock().unwrap().mark_pushed(plan.upto))?;
      break;
    }
    let allow = t.with_current(|| db.lock().unwrap().mass_delete_allowed())?;
    let base = PUSH_BODY_BASE + if allow { PUSH_BODY_MASS_DELETE } else { 0 };
    let chunks = split_body(&plan.ops, PUSH_BODY_MAX, base);
    for (i, chunk) in chunks.iter().enumerate() {
      t.with_current(|| Ok(()))?;
      let reply = t.push(chunk, allow).await?;
      // сервер подтверждает каждую операцию; не все — не сдвигаем курсор, повторим в следующий раз
      if chunk.iter().any(|o| !reply.applied.contains(&o.op_id)) {
        bail!("сервер принял не все изменения ({} из {})", reply.applied.len(), chunk.len());
      }
      report.pushed += chunk.len();
      // курсор — по границе rev: если следующая пачка начинается с того же rev, он ещё не отправлен целиком
      let last = chunk.last().map_or(plan.upto, |o| o.rev);
      let upto = match chunks.get(i + 1).and_then(|n| n.first()) {
        None => plan.upto,
        Some(next) if next.rev == last => last - 1,
        Some(_) => last,
      };
      t.with_current(|| db.lock().unwrap().mark_pushed(upto))?;
    }
    if plan.ops.len() < PUSH_BATCH {
      break;
    }
  }
  Ok(())
}

async fn send_plays(db: &Mutex<Store>, t: &impl Transport, report: &mut SyncReport) -> Result<()> {
  while t.sends_plays() {
    let plays = t.with_current(|| db.lock().unwrap().plays_to_upload(PLAYS_BATCH))?;
    if plays.is_empty() {
      break;
    }
    // тело ≤ 16 КБ, курсор — по id последнего отправленного (плеи идут по возрастанию id)
    for chunk in split_body(&plays, PUSH_BODY_MAX, PLAYS_BODY_BASE) {
      t.with_current(|| Ok(()))?;
      let confirmed = t.plays(chunk).await?;
      if confirmed > chunk.len() { bail!("неверное число прослушиваний") }
      report.plays += confirmed;
      report.unconfirmed += chunk.len() - confirmed;
      if let Some(last) = chunk.last() {
        t.with_current(|| db.lock().unwrap().mark_plays_uploaded(last.id))?;
      }
    }
    if plays.len() < PLAYS_BATCH {
      break;
    }
  }
  Ok(())
}

async fn pull_changes(db: &Mutex<Store>, t: &impl Transport, report: &mut SyncReport) -> Result<()> {
  let (since, sent) = t.with_current(|| {
    let store = db.lock().unwrap();
    Ok((store.pulled_rev()?, store.pushed_rev()?))
  })?;
  let reply = t.pull(since).await?;
  report.more = reply.more;
  t.with_current(|| {
    let mut store = db.lock().unwrap();
    // Другой обмен мог уже применить часть этой страницы. Ревизия растёт на сервере,
    // поэтому повторное применение старого начала затёрло бы более позднее значение.
    let current = store.pulled_rev()?;
    let mut changes = reply.changes;
    if current > since {
      changes.retain(|c| c.rev > current);
    }
    // крупные значения приходят заглушкой: запоминаем, не применяем, докачаем ниже
    let old = store.pending_blobs();
    let (rest, pending) = split_blobs(changes, old.clone());
    if pending != old {
      store.set_pending_blobs(&pending)?;
    }
    report.pulled = store.apply_changes(&rest)?;
    // заглушки тоже двигают курсор: apply_changes видел только `rest`
    if reply.rev > store.pulled_rev()? {
      store.set_pulled_rev(reply.rev)?;
    }
    if !reply.more && since == current { store.version_pull_complete(sent)?; }
    Ok(())
  })?;
  Ok(())
}

/// Режет список на пачки: тело запроса (`base` байт служебной обвязки + элементы) не больше `limit` байт,
/// один элемент больше лимита — одна пачка.
fn split_body<T: Serialize>(items: &[T], limit: usize, base: usize) -> Vec<&[T]> {
  let mut out = Vec::new();
  let (mut start, mut size) = (0, base);
  for (i, item) in items.iter().enumerate() {
    let len = serde_json::to_vec(item).map_or(0, |v| v.len()) + 1; // + запятая
    if i > start && size + len > limit {
      out.push(&items[start..i]);
      (start, size) = (i, base);
    }
    size += len;
  }
  if start < items.len() {
    out.push(&items[start..]);
  }
  out
}

/// Заглушка крупного значения: `{"$blob": "<sha>", "bytes": n}`.
fn blob_stub(c: &Change) -> Option<(String, u64)> {
  let v = c.value.as_ref()?.as_object()?;
  Some((v.get("$blob")?.as_str()?.to_owned(), v.get("bytes")?.as_u64()?))
}

/// Заглушки — в список ожидающих (вместо замены прежней записи той же строки), остальное — на применение.
/// Обычное значение или другая заглушка той же строки снимает старое ожидание.
fn split_blobs(changes: Vec<Change>, mut pending: Vec<PendingBlob>) -> (Vec<Change>, Vec<PendingBlob>) {
  let mut rest = Vec::new();
  for c in changes {
    pending.retain(|p| !(p.kind == c.kind && p.key == c.key));
    match blob_stub(&c) {
      Some((sha, bytes)) => pending.push(PendingBlob { kind: c.kind, key: c.key, sha, bytes, rev: c.rev }),
      None => rest.push(c),
    }
  }
  (rest, pending)
}

/// Состояние докачки принадлежит очереди одного Store, на диск не пишется.
#[derive(Default)]
struct BlobDownloads {
  /// Докачанные до обрыва байты по sha, в памяти между кругами.
  parts: Mutex<HashMap<String, Vec<u8>>>,
  /// Сколько раз sha не сошёлся: после `BLOB_BAD_MAX` ожидание снимается.
  bad_sums: Mutex<HashMap<String, u8>>,
}

/// Попыток на один кусок при ошибке сети.
const BLOB_TRIES: u32 = 3;
const BLOB_BAD_MAX: u8 = 3;
const RETRY_PAUSE: std::time::Duration = if cfg!(test) { std::time::Duration::ZERO } else { std::time::Duration::from_millis(500) };

/// Докачать `buf` до `b.bytes` кусками по `BLOB_PART` (каждый — до `BLOB_TRIES` попыток). `false` — 404.
async fn fill_blob(t: &impl Transport, b: &PendingBlob, buf: &mut Vec<u8>) -> Result<bool> {
  while (buf.len() as u64) < b.bytes {
    let from = buf.len() as u64;
    let to = (from + BLOB_PART - 1).min(b.bytes - 1);
    let range = (b.bytes > BLOB_PART).then_some((from, to));
    let mut tries = 0;
    let part = loop {
      t.with_current(|| Ok(()))?;
      match t.blob_part(&b.sha, range).await {
        Ok(p) => break p,
        Err(e) if tries + 1 < BLOB_TRIES => {
          tries += 1;
          log::debug!("синхронизация: кусок {from}-{to} не пришёл ({e:#}), повтор {tries}");
          tokio::time::sleep(RETRY_PAUSE * tries).await;
        }
        Err(e) => return Err(e),
      }
    };
    let Some(part) = part else { return Ok(false) };
    if part.is_empty() || part.len() as u64 > to - from + 1 {
      bail!("кусок {from}-{to} пришёл длиной {}", part.len());
    }
    buf.extend_from_slice(&part);
  }
  Ok(true)
}

/// Докачать одно значение. `None` — сервер ответил 404 или контрольная сумма трижды не сошлась (ожидание снимается).
async fn download_blob(t: &impl Transport, b: &PendingBlob, cache: &BlobDownloads) -> Result<Option<Value>> {
  let mut buf = cache.parts.lock().unwrap().remove(&b.sha).unwrap_or_default();
  if buf.len() as u64 > b.bytes {
    buf.clear();
  }
  let filled = fill_blob(t, b, &mut buf).await;
  t.with_current(|| Ok(()))?;
  match filled {
    Ok(true) => {}
    Ok(false) => return Ok(None),
    Err(e) => {
      cache.parts.lock().unwrap().insert(b.sha.clone(), buf); // продолжим с этого места
      return Err(e);
    }
  }
  let sha = format!("{:x}", Sha256::digest(&buf));
  if sha != b.sha {
    let n = {
      let mut bad = cache.bad_sums.lock().unwrap();
      let c = bad.entry(b.sha.clone()).or_default();
      *c += 1;
      *c
    };
    if n >= BLOB_BAD_MAX {
      cache.bad_sums.lock().unwrap().remove(&b.sha);
      log::warn!("синхронизация: картинка {} — контрольная сумма не сошлась {n} раза, ожидание снято", b.key);
      return Ok(None);
    }
    bail!("контрольная сумма не сошлась ({sha}), попытка {n}");
  }
  cache.bad_sums.lock().unwrap().remove(&b.sha);
  Ok(Some(serde_json::from_slice(&buf)?))
}

/// Докачка после обмена: ошибка — оставить до следующего раза, 404 — убрать. Вернёт, сколько применено.
async fn apply_blobs(db: &Mutex<Store>, t: &impl Transport, cache: &BlobDownloads) -> (usize, usize) {
  let mut applied = 0;
  let mut dropped = 0;
  let Ok(list) = t.with_current(|| Ok(db.lock().unwrap().pending_blobs())) else { return (0, 0) };
  // недокачанное для снятых записей не копим
  cache.parts.lock().unwrap().retain(|sha, _| list.iter().any(|b| &b.sha == sha));
  for b in list {
    if t.with_current(|| Ok(())).is_err() { break; }
    let done = match download_blob(t, &b, cache).await {
      Ok(v) => v,
      Err(e) => {
        log::warn!("синхронизация: картинка {} не докачана: {e:#}", b.key);
        continue;
      }
    };
    let saved = t.with_current(|| {
      let mut store = db.lock().unwrap();
      let mut cur = store.pending_blobs();
      if !cur.contains(&b) {
        return Ok(()); // пока качали, строку заменили
      }
      if let Some(value) = done {
        let change = Change { kind: b.kind.clone(), key: b.key.clone(), value: Some(value), rev: b.rev };
        match store.apply_changes(&[change]) {
          Ok(n) => applied += n,
          Err(e) => {
            log::warn!("синхронизация: картинка {} не применилась: {e:#}", b.key);
            return Ok(());
          }
        }
      } else {
        // Удалённая или непригодная картинка снята с ожидания, но не загружена.
        dropped += 1;
      }
      cur.retain(|p| p != &b);
      if let Err(e) = store.set_pending_blobs(&cur) {
        log::warn!("синхронизация: список докачки не сохранился: {e:#}");
      }
      Ok(())
    });
    if saved.is_err() { break; }
  }
  (applied, dropped)
}

#[cfg(test)]
async fn fetch_blobs(db: &Mutex<Store>, t: &impl Transport, cache: &BlobDownloads) -> usize {
  apply_blobs(db, t, cache).await.0
}

/// У автоматического и ручного повтора один буфер и один лимит ошибок на сеанс.
/// Во время загрузки занят только этот буфер, остальные очереди и вход не ждут.
async fn retry_blobs(db: &Mutex<Store>, t: &impl Transport) -> Result<(usize, usize)> {
  static DOWNLOADS: LazyLock<tokio::sync::Mutex<(String, BlobDownloads)>> = LazyLock::new(Default::default);
  let Some(session) = t.image_session() else {
    return Ok(apply_blobs(db, t, &BlobDownloads::default()).await)
  };
  let mut current = DOWNLOADS.lock().await;
  t.with_current(|| Ok(()))?;
  if current.0 != session {
    *current = (session.to_owned(), BlobDownloads::default());
  }
  let n = apply_blobs(db, t, &current.1).await;
  let result = t.with_current(|| Ok(n));
  if result.is_err() { *current = Default::default(); }
  result
}

/// Докачка картинок отдельной задачей после обмена: не держит ни pull, ни push. Одна за раз.
fn spawn_blobs(app: &tauri::AppHandle) {
  use std::sync::atomic::{AtomicBool, Ordering};
  use tauri::{Emitter, Manager};
  static RUNNING: AtomicBool = AtomicBool::new(false);
  let has = app.try_state::<crate::commands::Db>().is_some_and(|db| !db.0.lock().unwrap().pending_blobs().is_empty());
  if !has || RUNNING.swap(true, Ordering::SeqCst) {
    return;
  }
  let app = app.clone();
  tauri::async_runtime::spawn(async move {
    if let (Some(core), Some(db)) = (app.try_state::<std::sync::Arc<crate::services::Core>>(), app.try_state::<crate::commands::Db>()) {
      if !crate::offline::is_on()
        && let Ok(t) = Http::connected(core.sonar(), &db.0)
        && let Ok((n, _)) = retry_blobs(&db.0, &t).await
        && n > 0
      {
        let _ = app.emit("sync-applied", n);
      }
    }
    RUNNING.store(false, Ordering::SeqCst);
  });
}

/// Тело `POST /sync/push`; `allow_mass_delete` — только когда разрешено (иначе поля нет вообще).
fn push_body(ops: &[Op], allow_mass_delete: bool) -> Value {
  let mut body = serde_json::json!({ "ops": ops });
  if allow_mass_delete {
    body["allow_mass_delete"] = true.into();
  }
  body
}

/// Сервер первой версии сообщает только число новых вставок. Невозможно отличить дубль
/// от отклонения, поэтому оставшееся показываем как неподтверждённое и сохраняем историю.
#[derive(Deserialize)]
struct PlaysReply {
  accepted: usize,
  #[serde(default, deserialize_with = "present_ack")]
  ack: Option<PlaysAck>,
}

fn present_ack<'de, D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Option<PlaysAck>, D::Error> {
  PlaysAck::deserialize(d).map(Some)
}

#[derive(Deserialize)]
struct PlaysAck {
  version: u8,
  inserted: Vec<usize>,
  duplicates: Vec<usize>,
  rejected: Vec<usize>,
}

impl PlaysReply {
  fn confirmed(self, count: usize) -> Result<usize> {
    if self.accepted > count { bail!("неверный размер подтверждения") }
    let Some(ack) = self.ack else { return Ok(self.accepted) };
    if ack.version != 2 || ack.inserted.len() != self.accepted { bail!("неверное подтверждение") }
    let mut seen = vec![false; count];
    for rows in [&ack.inserted, &ack.duplicates, &ack.rejected] {
      if rows.windows(2).any(|p| p[0] >= p[1]) { bail!("неверный порядок подтверждений") }
      for &i in rows {
        if i >= count || seen[i] { bail!("неверная позиция подтверждения") }
        seen[i] = true;
      }
    }
    if seen.contains(&false) { bail!("не все позиции подтверждены") }
    Ok(self.accepted + ack.duplicates.len())
  }
}

fn plays_body(plays: &[PlayUpload]) -> Value {
  serde_json::json!({ "plays": plays, "ack_version": 2 })
}

/// Сервер Sonar по HTTP: `base` — адрес API (`https://sonar-api.folzy.ru`), `token` — сессия.
pub struct Http<'a> {
  pub http: &'a reqwest::Client,
  pub base: String,
  pub token: String,
  session: String,
}

impl<'a> Http<'a> {
  fn connected(http: &'a reqwest::Client, db: &Mutex<Store>) -> Result<Self> {
    // Адрес, учётные данные и поколение читаются под одним замком входа и выхода.
    PROFILE_REVIEWS.with_runtime_owner(|key, stamp| Ok((|| {
      let (base, token) = match access(db) {
        Access::Ready { base, token } => (base, token),
        other => bail!("{}", other.refusal().unwrap_or_default()),
      };
      let tag = owner_tag(key).ok_or_else(|| anyhow::anyhow!("ожидание подтверждения аккаунта"))?;
      db.lock().unwrap().bind_sync_owner(&tag)?;
      Ok(Self { http, base, token, session: stamp.to_owned() })
    })())).map_err(|_| anyhow::anyhow!("недоступно состояние сессии"))?
  }
}

impl Transport for Http<'_> {
  fn image_session(&self) -> Option<&str> { Some(&self.session) }

  fn with_current<R>(&self, f: impl FnOnce() -> Result<R>) -> Result<R> {
    PROFILE_REVIEWS.with_runtime_owner(|_, current| {
      Ok(if self.session == current { f() } else { Err(anyhow::anyhow!("сессия сменилась")) })
    }).map_err(|_| anyhow::anyhow!("недоступно состояние сессии"))?
  }

  async fn push(&self, ops: &[Op], allow_mass_delete: bool) -> Result<PushReply> {
    let body = push_body(ops, allow_mass_delete);
    let r = self
      .http
      .post(format!("{}/sync/push", self.base))
      .timeout(REQUEST_TIMEOUT)
      .bearer_auth(&self.token)
      .json(&body)
      .send()
      .await?
      .error_for_status()?;
    Ok(r.json().await?)
  }

  /// Все страницы подряд (`more`), одним ответом для `sync_once`.
  async fn pull(&self, since: i64) -> Result<PullReply> {
    let mut out = PullReply { rev: since, changes: Vec::new(), more: false };
    for _ in 0..PULL_PAGES {
      self.with_current(|| Ok(()))?;
      let got: Result<PullReply> = async {
        Ok(
          self
            .http
            .get(format!("{}/sync/pull", self.base))
            .query(&[("since", out.rev.to_string()), ("max_bytes", PULL_BYTES.to_string()), ("blobs", "1".into())])
            .timeout(REQUEST_TIMEOUT)
            .bearer_auth(&self.token)
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?,
        )
      }
      .await;
      let page = match got {
        Ok(p) => p,
        // уже полученное не выбрасываем: страницы мелкие, на плохой сети обмен рвётся посередине — курсор сдвинется
        // на полученное, остальное — в следующий обмен (иначе первая синхронизация из России не закончится никогда)
        Err(e) if !out.changes.is_empty() => {
          log::warn!("синхронизация: страница pull не пришла, беру полученное: {e:#}");
          out.more = true;
          return Ok(out);
        }
        Err(e) => return Err(e),
      };
      out.changes.extend(page.changes);
      out.rev = out.rev.max(page.rev);
      if !page.more {
        return Ok(out);
      }
    }
    out.more = true; // остальное — в следующий обмен, курсор уже сдвинут на полученное
    Ok(out)
  }

  async fn blob_part(&self, sha: &str, range: Option<(u64, u64)>) -> Result<Option<Vec<u8>>> {
    let mut rq = self.http.get(format!("{}/sync/blob/{sha}", self.base)).timeout(REQUEST_TIMEOUT).bearer_auth(&self.token);
    if let Some((a, b)) = range {
      rq = rq.header("Range", format!("bytes={a}-{b}"));
    }
    let r = rq.send().await?;
    if r.status() == reqwest::StatusCode::NOT_FOUND {
      return Ok(None);
    }
    Ok(Some(r.error_for_status()?.bytes().await?.to_vec()))
  }

  async fn plays(&self, plays: &[PlayUpload]) -> Result<usize> {
    let r = self
      .http
      .post(format!("{}/plays", self.base))
      .timeout(REQUEST_TIMEOUT)
      .bearer_auth(&self.token)
      .json(&plays_body(plays))
      .send()
      .await?
      .error_for_status()?;
    r.json::<PlaysReply>().await?.confirmed(plays.len())
  }
}

/// Что синк знает о входе: можно обмениваться, не вошли или вход есть, но keyring его сейчас не отдал.
#[derive(Debug, PartialEq)]
pub(crate) enum Access {
  Ready { base: String, token: String },
  SignedOut,
  Unreadable,
}

impl Access {
  /// Ошибка для `sync_now`: «не вошёл» и «Windows не отдал вход» — разные тексты.
  fn refusal(&self) -> Option<&'static str> {
    match self {
      Access::Ready { .. } => None,
      Access::SignedOut => Some("Войди в аккаунт Sonar — тогда синхронизация включится"),
      Access::Unreadable => Some(crate::account::UNREADABLE),
    }
  }
}

/// Токена нет — это «не вошёл» только если keyring не жаловался (`unreadable` спрашивается лениво).
fn pick_access(token: Option<String>, unreadable: impl FnOnce() -> bool, base: impl FnOnce() -> String) -> Access {
  match token {
    Some(token) => Access::Ready { base: base(), token },
    None if unreadable() => Access::Unreadable,
    None => Access::SignedOut,
  }
}

pub(crate) fn access(db: &Mutex<Store>) -> Access {
  pick_access(crate::account::token(), crate::account::session_unreadable, || crate::account::base(db))
}

/// Адрес API (`account::base`: `sync.server` или `https://try-sonar.ru/api`) и сессия (`account::token`, память поверх
/// keyring). Не вошли в аккаунт — обмена с сервером нет (Wi‑Fi с телефоном работает как раньше).
/// Сбой keyring (`Access::Unreadable`) здесь тоже `None`: кто должен его отличать — берёт [`access`].
pub(crate) fn configured(db: &Mutex<Store>) -> Option<(String, String)> {
  match access(db) {
    Access::Ready { base, token } => Some((base, token)),
    _ => None,
  }
}

/// Обмен сейчас (команда `sync_now`): не вошли в аккаунт или Windows не отдал вход — понятная ошибка.
pub async fn sync_now(http: &reqwest::Client, db: &Mutex<Store>) -> Result<SyncReport> {
  sync_requested(http, db, None, None).await
}

fn check_request(only: Option<QueueKind>, expected: Option<&str>, actual: &str) -> Result<()> {
  if (only.is_some() && expected.is_none()) || expected.is_some_and(|s| s != actual) {
    bail!("сессия сменилась")
  }
  Ok(())
}

pub async fn sync_requested(http: &reqwest::Client, db: &Mutex<Store>, only: Option<QueueKind>, expected: Option<&str>) -> Result<SyncReport> {
  let t = Http::connected(http, db)?;
  check_request(only, expected, &t.session)?;
  // Общий обмен, ручной повтор, вход и выход разделяют курсоры. Запоздалый push с другим
  // op_id не должен прийти на сервер позже уже принятой правки той же песни.
  static TURN: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
  let _turn = if only == Some(QueueKind::Images) { None } else { Some(TURN.lock().await) };
  t.with_current(|| Ok(()))?;
  // Прослушивания и изображения не меняют ревизии медиатеки.
  if only.is_none() || only == Some(QueueKind::Library) {
    t.with_current(|| db.lock().unwrap().sync_target("server"))?;
  }
  let mut report = sync_category(db, &t, only).await?;
  t.with_current(|| {
    let db = db.lock().unwrap();
    if only.is_none() && !report.more && report.unconfirmed == 0 { db.sync_success(crate::store::now_ms())?; }
    if only.is_some() || expected.is_some() {
      let (library, plays, images) = db.sync_queue_sizes()?;
      report.remaining = Some(match only {
        Some(QueueKind::Images) => images,
        Some(QueueKind::Plays) => plays,
        Some(QueueKind::Library) => library,
        None => images + plays + library,
      });
    }
    Ok(report)
  })
}

/// Не чаще раза в `every`: пропуски фонового обмена из-за сбоя keyring пишем в журнал по разу в минуту, не каждые 5 с.
struct WarnGate {
  every: std::time::Duration,
  last: Option<std::time::Instant>,
}

impl WarnGate {
  fn due(&mut self, now: std::time::Instant) -> bool {
    if self.last.is_some_and(|t| now.saturating_duration_since(t) < self.every) {
      return false;
    }
    self.last = Some(now);
    true
  }
}

/// Фоновый обмен: через 10 с после запуска, дальше раз в 2 минуты, когда вошли в аккаунт (`lib.rs`).
/// Своя правка (лайк, плейлист, настройка) уходит быстрее: раз в `NUDGE_TICK` смотрим, есть ли неотправленное,
/// и обмениваемся, если с прошлой попытки прошло `NUDGE_GAP` (после ошибки — `FULL_EVERY`). Раньше лайк ждал
/// до 2 минут, а закрыл ноутбук или вышел из Sonar — до следующего запуска.
/// Пришло чужое — окну `sync-applied`: Медиатека и настройки перечитываются.
pub async fn background(app: tauri::AppHandle) {
  use std::time::{Duration, Instant};
  use tauri::Manager;
  const NUDGE_TICK: Duration = Duration::from_secs(5);
  const NUDGE_GAP: Duration = Duration::from_secs(15);
  const FULL_EVERY: Duration = Duration::from_secs(120);
  tokio::time::sleep(Duration::from_secs(10)).await;
  // первый круг — сразу полный обмен
  let mut last_full: Option<Instant> = None;
  let mut last_try: Option<Instant> = None;
  let mut failed = false;
  let mut tick: u32 = 0;
  let mut unreadable_warn = WarnGate { every: Duration::from_secs(60), last: None };
  loop {
    let due_full = last_full.map_or(true, |t| t.elapsed() >= FULL_EVERY);
    let (Some(core), Some(db)) = (app.try_state::<std::sync::Arc<crate::services::Core>>(), app.try_state::<crate::commands::Db>()) else {
      tokio::time::sleep(NUDGE_TICK).await;
      continue;
    };
    if due_full {
      last_full = Some(Instant::now());
      // «открыл плеер» копится и без сети и входа — уйдёт после удачного обмена (app_open.rs)
      let _ = db.0.lock().unwrap().note_app_open(crate::store::now_ms());
    } else {
      // своя правка: офлайн — не трогаем ни базу, ни keyring; пауза между попытками — и без входа тоже
      let gap = if failed { FULL_EVERY } else { NUDGE_GAP };
      let nudge = !crate::offline::is_on()
        && last_try.map_or(true, |t| t.elapsed() >= gap)
        && db.0.lock().unwrap().has_unpushed().unwrap_or(false);
      if !nudge {
        tokio::time::sleep(NUDGE_TICK).await;
        continue;
      }
    }
    last_try = Some(Instant::now());
    if crate::offline::is_on() {
      tokio::time::sleep(NUDGE_TICK).await;
      continue;
    }
    match access(&db.0) {
      Access::Ready { .. } => {}
      Access::SignedOut => {
        tokio::time::sleep(NUDGE_TICK).await;
        continue;
      }
      Access::Unreadable => {
        // вход есть, но Windows его не отдал: молча пропускать нельзя — правки копятся, а синк «стоит»
        if unreadable_warn.due(Instant::now()) {
          log::warn!("синхронизация пропущена: не удалось получить сохранённый вход (повторим)");
        }
        tokio::time::sleep(NUDGE_TICK).await;
        continue;
      }
    }
    if due_full {
      // Доступность Яндекса с этого устройства — серверу (статус судит по устройствам, с сервера Яндекс отвечает 451):
      // сразу после запуска и дальше раз в ~6 минут, отчёт живёт на сервере 20.
      tick = tick.wrapping_add(1);
      if tick % 3 == 1 {
        crate::account::report_yandex(&core, &db.0).await;
      }
    }
    failed = !exchange(&app, &core, &db.0).await;
    // входы в сервисы — на полном круге, как раньше: и после неудачного обмена, если сессия жива
    if due_full && matching_session(&db.0).is_some() && configured(&db.0).is_some() {
      match crate::cred_sync::run(&core, &db.0).await {
        Ok(true) => {
          use tauri::Emitter;
          let _ = app.emit("services-changed", ());
        }
        Ok(false) => {}
        Err(e) => {
          log::warn!("входы в сервисы: {e}");
          crate::account::notify_ended(&app, &e.to_string());
        }
      }
    }
    tokio::time::sleep(NUDGE_TICK).await;
  }
}

/// Один обмен с сервером. `false` — не вышло (журнал, проверка «заблокирован / сессии нет»).
async fn exchange(app: &tauri::AppHandle, core: &crate::services::Core, db: &Mutex<Store>) -> bool {
  use tauri::Emitter;
  // Пауза до подтверждения владельца не означает отказ сети. Не запускаем probe.
  if matching_session(db).is_none() { return false; }
  match sync_now(core.sonar(), db).await {
    Ok(r) => {
      if r.pulled > 0 {
        let _ = app.emit("sync-applied", r.pulled);
      }
      crate::app_open::flush(core, db).await;
      spawn_blobs(app);
      true
    }
    Err(e) => {
      log::warn!("синхронизация: {e:#}");
      // Обмен упал: если сервер говорит «заблокирован» или «сессии нет» — выйти и сказать окну (`account-ended`).
      crate::account::probe(app).await;
      false
    }
  }
}

/// Выход из Sonar (трей «Выход», крестик без трея): неотправленное — на сервер, не дольше `EXIT_WAIT`, потом выход.
/// Без входа, в офлайне и когда отправлять нечего — выход сразу. Выход случается при любом исходе: обмен идёт отдельной
/// задачей (паника в ней или занятая база не держат выход дольше `EXIT_WAIT`), повторный вызов ничего не делает.
pub fn flush_and_exit(app: &tauri::AppHandle) {
  use std::sync::atomic::{AtomicBool, Ordering};
  use tauri::Manager;
  static EXITING: AtomicBool = AtomicBool::new(false);
  const EXIT_WAIT: std::time::Duration = std::time::Duration::from_secs(4);
  if EXITING.swap(true, Ordering::SeqCst) {
    return;
  }
  if let Some(w) = app.get_webview_window("main") {
    let _ = w.hide();
  }
  let app = app.clone();
  tauri::async_runtime::spawn(async move {
    let job = app.clone();
    let send = tauri::async_runtime::spawn(async move {
      let (Some(core), Some(db)) = (job.try_state::<std::sync::Arc<crate::services::Core>>(), job.try_state::<crate::commands::Db>()) else {
        return;
      };
      let pending = db.0.lock().ok().and_then(|s| s.has_unpushed().ok()).unwrap_or(false);
      if pending && !crate::offline::is_on() && configured(&db.0).is_some() {
        if let Err(e) = sync_now(core.sonar(), &db.0).await {
          log::warn!("синхронизация при выходе: {e:#}");
        }
      }
    });
    if tokio::time::timeout(EXIT_WAIT, send).await.is_err() {
      log::warn!("синхронизация при выходе не успела за {} с", EXIT_WAIT.as_secs());
    }
    // короткая память последних треков живёт до выхода (docs/COMMUNITY.md Э8)
    crate::recent_cache::clear();
    #[cfg(target_os = "macos")]
    if crate::macos::menu::finish_quit() { return; }
    app.exit(0);
  });
}

/// Сервер в памяти с той же логикой, что в API.md §6: глобальный `rev`, повтор `op_id` не
/// применяется дважды, настройки — «побеждает позднее» по `client_ts`. Для тестов клиента и как
/// образец для серверной части.
#[cfg(test)]
#[derive(Default)]
pub struct MemoryServer {
  inner: Mutex<MemoryState>,
}

#[cfg(test)]
#[derive(Default)]
struct MemoryState {
  rev: i64,
  /// (тип, ключ) → (значение, rev, client_ts)
  rows: std::collections::HashMap<(String, String), (Option<serde_json::Value>, i64, i64)>,
  seen_ops: std::collections::HashSet<String>,
  plays: usize,
}

#[cfg(test)]
impl Transport for MemoryServer {
  async fn push(&self, ops: &[Op], _: bool) -> Result<PushReply> {
    let mut s = self.inner.lock().unwrap();
    let mut applied = Vec::new();
    for o in ops {
      if s.seen_ops.insert(o.op_id.clone()) {
        let k = (o.kind.clone(), o.key.clone());
        let older = s.rows.get(&k).is_some_and(|(_, _, ts)| o.kind == "setting" && *ts > o.client_ts);
        if o.move_only && o.kind == "playlist_item" && s.rows.get(&k).is_some_and(|r| r.0.is_none()) {
          s.rev += 1;
          let rev = s.rev;
          s.rows.get_mut(&k).unwrap().1 = rev;
        } else if !older {
          s.rev += 1;
          let rev = s.rev;
          s.rows.insert(k, (o.value.clone(), rev, o.client_ts));
        }
      }
      applied.push(o.op_id.clone());
    }
    Ok(PushReply { applied })
  }

  async fn pull(&self, since: i64) -> Result<PullReply> {
    let s = self.inner.lock().unwrap();
    let mut changes: Vec<Change> = s
      .rows
      .iter()
      .filter(|(_, (_, rev, _))| *rev > since)
      .map(|((kind, key), (value, rev, _))| Change { kind: kind.clone(), key: key.clone(), value: value.clone(), rev: *rev })
      .collect();
    changes.sort_by_key(|c| c.rev);
    Ok(PullReply { rev: s.rev, changes, more: false })
  }

  async fn plays(&self, plays: &[PlayUpload]) -> Result<usize> {
    self.inner.lock().unwrap().plays += plays.len();
    Ok(plays.len())
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::store::{now_ms, Play, ServedEvent};

  fn block<F: std::future::Future>(f: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(f)
  }

  #[test]
  fn unreadable_keyring_is_not_signed_out() {
    let ready = pick_access(Some("t".into()), || panic!("токен есть — keyring не спрашиваем"), || "b".into());
    assert_eq!(ready, Access::Ready { base: "b".into(), token: "t".into() });
    assert_eq!(pick_access(None, || true, || unreachable!()), Access::Unreadable);
    assert_eq!(pick_access(None, || false, || unreachable!()), Access::SignedOut);

    let signed_out = Access::SignedOut.refusal().unwrap();
    let unreadable = Access::Unreadable.refusal().unwrap();
    assert!(signed_out.starts_with("Войди в аккаунт"));
    assert_eq!(unreadable, crate::account::UNREADABLE);
    assert_ne!(unreadable, signed_out);
    assert!(Access::Ready { base: String::new(), token: String::new() }.refusal().is_none());
  }

  #[test]
  fn unreadable_warning_is_throttled_to_once_a_minute() {
    use std::time::{Duration, Instant};
    let t0 = Instant::now();
    let mut gate = WarnGate { every: Duration::from_secs(60), last: None };
    assert!(gate.due(t0));
    assert!(!gate.due(t0 + Duration::from_secs(5)));
    assert!(!gate.due(t0 + Duration::from_secs(59)));
    assert!(gate.due(t0 + Duration::from_secs(60)));
    assert!(!gate.due(t0 + Duration::from_secs(61)));
  }

  #[test]
  fn two_devices_share_likes_playlists_settings_and_wave() {
    let server = MemoryServer::default();
    let a = Mutex::new(Store::memory().unwrap());
    let b = Mutex::new(Store::memory().unwrap());
    {
      let mut s = a.lock().unwrap();
      let card = |r: &str| crate::providers::Track {
        ref_: r.into(),
        title: format!("трек {r}"),
        artist: "A".into(),
        artists: vec![],
        album: None,
        duration_ms: 200_000,
        cover_url: None,
        url: None,
        explicit: false,
        available: true,
        plays: None,
        tags: None,
        release_year: None,
      };
      s.upsert_tracks(&[card("sc:1"), card("ym:5")]).unwrap();
      s.set_like("sc:1", true).unwrap();
      s.set_like("sc:2", true).unwrap();
      s.set_like("sc:2", false).unwrap();
      let pl = s.create_playlist("ночь", &["sc:1".into(), "ym:5".into()], None).unwrap();
      s.update_playlist(&pl, Some("ночной вайб"), None).unwrap();
      s.set_setting("appearance.cover_theme", &serde_json::json!(true)).unwrap();
      s.set_setting("player.volume", &serde_json::json!(0.3)).unwrap();
      s.set_dislike("sc:9", "Bad", true).unwrap();
      s.log_wave_served("sess", "own", &[ServedEvent {
        ref_: "sc:7".into(),
        artist: "x".into(),
        source: "similar".into(),
        seed_ref: None,
        features_json: Some("{}".into()),
      }])
      .unwrap();
      s.finish_wave_event("sess", "sc:7", 1.0, 200_000).unwrap();
      s.add_play(&Play { ref_: "sc:1".into(), artist: "A".into(), context: None, played_at: now_ms(), listened_ms: 90_000 }).unwrap();
    }
    let ra = block(sync_once(&a, &server)).unwrap();
    assert!(ra.pushed >= 6, "{ra:?}");
    assert_eq!(ra.plays, 1);
    // своё вернулось с сервера — применено, но обратно уже не поедет
    let again = block(sync_once(&a, &server)).unwrap();
    assert_eq!(again.pushed, 0, "повторная отправка пустая: {again:?}");

    let rb = block(sync_once(&b, &server)).unwrap();
    assert!(rb.pulled >= 6, "{rb:?}");
    let s = b.lock().unwrap();
    let liked: Vec<String> = s.likes("track").unwrap().into_iter().map(|x| x.0).collect();
    assert_eq!(liked, vec!["sc:1".to_owned()], "снятый лайк не приехал как лайк");
    let pls = s.playlists().unwrap();
    assert_eq!(pls.len(), 1);
    assert_eq!(pls[0].name, "ночной вайб");
    let pl = s.playlist(&pls[0].id).unwrap().unwrap();
    assert_eq!(pl.tracks.map(|t| t.len()), Some(2), "треки плейлиста приехали");
    assert_eq!(s.setting("appearance.cover_theme").unwrap(), Some(serde_json::json!(true)));
    assert_eq!(s.setting("player.volume").unwrap(), None, "громкость — настройка устройства");
    assert_eq!(s.disliked_refs().unwrap(), vec!["sc:9".to_owned()]);
    let st = s.wave_stats(30).unwrap();
    assert_eq!(st.by_mode[0].played, 1, "исход волны приехал");
    drop(s);
    assert_eq!(block(sync_once(&b, &server)).unwrap().pushed, 0, "чужое не отправляется обратно");
  }

  #[test]
  fn track_sound_follows_the_user_and_later_edit_replaces_it() {
    use crate::store::TrackSound;
    let server = MemoryServer::default();
    let a = Mutex::new(Store::memory().unwrap());
    let b = Mutex::new(Store::memory().unwrap());
    let slowed = TrackSound { rate: 0.8, pitch: 0.0, linked: true, reverb: 0.4, eq: Some(vec![2.0; 12]), space: 0.0 };
    a.lock().unwrap().set_track_sound("sc:1", Some(slowed.clone())).unwrap();
    block(sync_once(&a, &server)).unwrap();
    // новое устройство: взялось с сервера, дальше живёт в своей базе
    block(sync_once(&b, &server)).unwrap();
    assert_eq!(b.lock().unwrap().track_sound("sc:1").unwrap(), Some(slowed.clone()));
    assert_eq!(b.lock().unwrap().track_sound("sc:2").unwrap(), None);
    // на B трек перенастроили — A получает только эту строку (rev выше), без сверки хэшей
    let faster = TrackSound { rate: 1.25, ..slowed };
    b.lock().unwrap().set_track_sound("sc:1", Some(faster.clone())).unwrap();
    block(sync_once(&b, &server)).unwrap();
    let r = block(sync_once(&a, &server)).unwrap();
    assert_eq!(r.pulled, 1, "{r:?}");
    assert_eq!(a.lock().unwrap().track_sound("sc:1").unwrap(), Some(faster));
    // «забыть» тоже едет
    a.lock().unwrap().set_track_sound("sc:1", None).unwrap();
    block(sync_once(&a, &server)).unwrap();
    block(sync_once(&b, &server)).unwrap();
    assert_eq!(b.lock().unwrap().track_sound("sc:1").unwrap(), None);
    // старый клиент прислал только «Запомнить скорость» — это скорость с сохранением тона
    let old = Op {
      op_id: "old:1".into(),
      move_only: false,
      kind: "track_pref".into(),
      key: "ym:5".into(),
      value: Some(serde_json::json!({ "speed": 1.1, "lyrics_offset_ms": null })),
      client_ts: now_ms(),
      rev: 0,
    };
    block(server.push(&[old], false)).unwrap();
    block(sync_once(&a, &server)).unwrap();
    let s = a.lock().unwrap().track_sound("ym:5").unwrap().unwrap();
    assert_eq!((s.rate, s.linked, s.reverb, s.eq), (1.1, false, 0.0, None));
  }

  #[test]
  fn own_pending_change_beats_incoming_and_later_setting_wins() {
    let server = MemoryServer::default();
    let a = Mutex::new(Store::memory().unwrap());
    let b = Mutex::new(Store::memory().unwrap());
    a.lock().unwrap().set_setting("wave.mode", &serde_json::json!("sad")).unwrap();
    block(sync_once(&a, &server)).unwrap();
    // B успел поменять то же самое позже, ещё не отправив
    std::thread::sleep(std::time::Duration::from_millis(5));
    b.lock().unwrap().set_setting("wave.mode", &serde_json::json!("fun")).unwrap();
    block(sync_once(&b, &server)).unwrap();
    assert_eq!(b.lock().unwrap().setting("wave.mode").unwrap(), Some(serde_json::json!("fun")));
    block(sync_once(&a, &server)).unwrap();
    assert_eq!(a.lock().unwrap().setting("wave.mode").unwrap(), Some(serde_json::json!("fun")), "позднее победило");
  }

  /// Сервер в памяти, который запоминает, с каким флагом пришёл каждый push.
  #[derive(Default)]
  struct Flags {
    seen: Mutex<Vec<bool>>,
    pulled: Mutex<Vec<Change>>,
  }

  impl Transport for Flags {
    async fn push(&self, ops: &[Op], allow_mass_delete: bool) -> Result<PushReply> {
      self.seen.lock().unwrap().push(allow_mass_delete);
      Ok(PushReply { applied: ops.iter().map(|o| o.op_id.clone()).collect() })
    }
    async fn pull(&self, _: i64) -> Result<PullReply> {
      let changes = std::mem::take(&mut *self.pulled.lock().unwrap());
      Ok(PullReply { rev: changes.iter().map(|c| c.rev).max().unwrap_or(0), changes, more: false })
    }
    async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
      Ok(0)
    }
  }

  fn store_with_likes(refs: &[&str]) -> Mutex<Store> {
    let s = Store::memory().unwrap();
    for r in refs {
      s.set_like(r, true).unwrap();
    }
    // лайки уже на сервере: дальше уйдёт только то, что сделаем после
    let upto = s.pending_ops(1_000).unwrap().upto;
    s.mark_pushed(upto).unwrap();
    Mutex::new(s)
  }

  // Меняем владельца, пока ответ находится в пути. Никаких реальных учётных данных.
  struct Switching(std::cell::Cell<bool>);
  impl Transport for Switching {
    fn with_current<R>(&self, f: impl FnOnce() -> Result<R>) -> Result<R> {
      if self.0.get() { bail!("сессия сменилась") }
      f()
    }
    async fn push(&self, ops: &[Op], _: bool) -> Result<PushReply> {
      self.0.set(true);
      Ok(PushReply { applied: ops.iter().map(|op| op.op_id.clone()).collect() })
    }
    async fn plays(&self, plays: &[PlayUpload]) -> Result<usize> {
      self.0.set(true);
      Ok(plays.len())
    }
    async fn pull(&self, _: i64) -> Result<PullReply> {
      self.0.set(true);
      Ok(PullReply {
        rev: 7, more: false,
        changes: vec![Change { kind: "setting".into(), key: "wave.mode".into(), value: Some(serde_json::json!("fun")), rev: 7 }],
      })
    }
    async fn blob_part(&self, _: &str, _: Option<(u64,u64)>) -> Result<Option<Vec<u8>>> {
      self.0.set(true);
      Ok(None)
    }
  }

  #[test]
  fn delayed_page_cannot_undo_a_more_recent_pull_or_revive_an_old_banner() {
    struct Race<'a>(&'a Mutex<Store>);
    impl Transport for Race<'_> {
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> { unreachable!() }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> { unreachable!() }
      async fn pull(&self, since: i64) -> Result<PullReply> {
        assert_eq!(since, 0);
        let change = |rev, value| Change {
          kind: "setting".into(), key: "wave.mode".into(), value: Some(serde_json::json!(value)), rev,
        };
        // Ручной обмен уже применил новую версию, пока фоновый ждал ответа.
        let latest = Flags::default();
        latest.pulled.lock().unwrap().push(change(11, "fun"));
        Box::pin(sync_once(self.0, &latest)).await?;
        Ok(PullReply { rev: 10, more: false, changes: vec![change(9, "sad"), stub("profile.banner", "cc", 3000, 10)] })
      }
    }
    let db = store_with_likes(&[]);
    let result = block(sync_once(&db, &Race(&db))).unwrap();
    let store = db.lock().unwrap();
    assert_eq!(store.pulled_rev().unwrap(), 11);
    assert_eq!(store.setting("wave.mode").unwrap(), Some(serde_json::json!("fun")));
    assert!(store.pending_blobs().is_empty());
    assert_eq!(result.pulled, 0);
  }

  #[test]
  fn switching_during_a_blob_never_keeps_a_partial_buffer_for_another_login() {
    struct Partial(std::cell::Cell<bool>);
    impl Transport for Partial {
      fn with_current<R>(&self, f: impl FnOnce() -> Result<R>) -> Result<R> {
        if self.0.get() { bail!("сессия сменилась") }
        f()
      }
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> { unreachable!() }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> { unreachable!() }
      async fn pull(&self, _: i64) -> Result<PullReply> { unreachable!() }
      async fn blob_part(&self, _: &str, _: Option<(u64, u64)>) -> Result<Option<Vec<u8>>> {
        self.0.set(true);
        Ok(Some(vec![1; BLOB_PART as usize]))
      }
    }
    let db = store_with_likes(&[]);
    let t = Flags::default();
    t.pulled.lock().unwrap().push(stub("profile.banner", "cc", BLOB_PART as usize * 2, 2));
    block(sync_once(&db, &t)).unwrap();
    let parts = BlobDownloads::default();
    block(fetch_blobs(&db, &Partial(false.into()), &parts));
    assert!(parts.parts.lock().unwrap().is_empty());
    assert_eq!(db.lock().unwrap().pending_blobs().len(), 1);
  }

  fn waiting_queues() -> Mutex<Store> {
    let db = store_with_likes(&[]);
    let t = Flags::default();
    t.pulled.lock().unwrap().push(stub("profile.banner", "cc", 3000, 2));
    block(sync_once(&db, &t)).unwrap();
    {
      let store = db.lock().unwrap();
      store.set_like("sc:1", true).unwrap();
      store.set_setting("player.volume", &serde_json::json!(0.7)).unwrap();
      store.set_setting("wave.mode", &serde_json::json!("fun")).unwrap();
      store.add_play(&Play { ref_: "sc:1".into(), artist: "A".into(), context: None, played_at: now_ms(), listened_ms: 90_000 }).unwrap();
    }
    db
  }

  #[test]
  fn plays_acks_separate_retries_from_rejections_and_validate_every_position() {
    let read = |v: Value| serde_json::from_value::<PlaysReply>(v).unwrap().confirmed(3);
    let ack = |a: &[usize], b: &[usize], c: &[usize]| serde_json::json!({
      "accepted": a.len(), "ack": {"version":2, "inserted":a, "duplicates":b, "rejected":c},
    });
    assert_eq!(read(ack(&[0], &[1], &[2])).unwrap(), 2);
    assert_eq!(read(ack(&[], &[0, 1, 2], &[])).unwrap(), 3);
    assert_eq!(read(serde_json::json!({"accepted":1})).unwrap(), 1);
    for bad in [
      ack(&[0], &[0], &[2]), ack(&[0], &[1], &[3]), ack(&[0], &[1], &[]), ack(&[1, 0], &[2], &[]),
      serde_json::json!({"accepted":4}),
    ] { assert!(read(bad).is_err()); }
    assert!(serde_json::from_value::<PlaysReply>(serde_json::json!({"accepted":1,"ack":null})).is_err());
    let mut mismatch = ack(&[0], &[1], &[2]);
    mismatch["accepted"] = 2.into();
    assert!(read(mismatch).is_err());
    assert_eq!(serde_json::to_vec(&plays_body(&[])).unwrap().len(), PLAYS_BODY_BASE);
  }

  #[test]
  fn queue_status_never_serializes_row_data_or_owner() {
    let db = waiting_queues();
    remember_owner(&db, "owner-A");
    let store = db.lock().unwrap();
    store.sync_success(456).unwrap();
    let status = current_status(&store, Some("owner-A"), "v2-7").unwrap();
    assert_eq!(serde_json::to_value(status).unwrap(), serde_json::json!({
      "state":"ready","lastSuccessMs":456,"library":2,"plays":1,"images":1,"session":"v2-7",
    }));
    for (key, expected) in [(None, "unavailable"), (Some("guest"), "unavailable"), (Some("owner-B"), "other_owner")] {
      let hidden = current_status(&store, key, "v2-8").unwrap();
      assert_eq!(hidden.state, expected);
      assert_eq!((hidden.library, hidden.plays, hidden.images, hidden.last_success_ms), (0, 0, 0, None));
    }
  }

  #[test]
  fn queue_retries_are_local_to_the_selected_category() {
    for (kind, remaining) in [
      (QueueKind::Library, (0, 1, 1)), (QueueKind::Plays, (2, 0, 1)), (QueueKind::Images, (2, 1, 0)),
    ] {
      let db = waiting_queues();
      let remote = MemoryServer::default();
      let report = block(sync_category(&db, &remote, Some(kind))).unwrap();
      let s = db.lock().unwrap();
      assert_eq!(s.sync_queue_sizes().unwrap(), remaining);
      assert_eq!(s.sync_last_success().unwrap(), None);
      assert_eq!(report.pushed, if kind == QueueKind::Library { 2 } else { 0 });
      assert_eq!(report.plays, usize::from(kind == QueueKind::Plays));
      assert_eq!(report.unconfirmed, usize::from(kind == QueueKind::Images));
      assert_eq!(remote.inner.lock().unwrap().plays, report.plays);
    }
  }

  #[test]
  fn postponed_queue_retry_requires_the_exact_session_even_if_owner_came_back() {
    for kind in [QueueKind::Library, QueueKind::Plays, QueueKind::Images] {
      assert!(check_request(Some(kind), None, "v2-3").is_err());
      assert!(check_request(Some(kind), Some("v2-1"), "v2-3").is_err());
      assert!(check_request(Some(kind), Some("v2-3"), "v2-3").is_ok());
    }
    assert!(check_request(None, Some("v2-1"), "v2-3").is_err());
    assert!(check_request(None, None, "v2-3").is_ok());
  }

  #[test]
  fn persisted_server_queue_keeps_owner_and_revisions_across_reopen() {
    let nonce = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
    let dir = std::env::temp_dir().join(format!("sonar-owner-{}-{nonce}", std::process::id()));
    std::fs::create_dir(&dir).unwrap();
    let path = dir.join("test.sqlite");
    {
      let mut s = Store::open(&path).unwrap();
      s.sync_target("server").unwrap();
      s.set_like("sc:1", true).unwrap();
      s.set_pulled_rev(150).unwrap();
      s.add_play(&Play { ref_: "sc:1".into(), artist: "A".into(), context: None, played_at: now_ms(), listened_ms: 90_000 }).unwrap();
      let db = Mutex::new(s);
      remember_owner(&db, "owner-A");
    }
    {
      let db = Mutex::new(Store::open(&path).unwrap());
      let s = db.lock().unwrap();
      assert!(s.bind_sync_owner(&owner_tag(Some("owner-B")).unwrap()).is_err());
      assert_eq!(s.pulled_rev().unwrap(), 150);
      assert_eq!(current_status(&s, Some("owner-B"), "b").unwrap().state, "other_owner");
      s.bind_sync_owner(&owner_tag(Some("owner-A")).unwrap()).unwrap();
      assert_eq!(s.sync_queue_sizes().unwrap(), (1, 1, 0));
    }
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn owner_switch_does_not_mix_list_fields_or_pending_changes() {
    use serde_json::json;
    let dir = std::env::temp_dir().join(crate::store::new_id("sonar-owners"));
    std::fs::create_dir(&dir).unwrap();
    let path = dir.join("sonar.db");
    let db = Mutex::new(Store::open(&path).unwrap());
    remember_owner(&db, "owner-A");
    let id = {
      let mut a = db.lock().unwrap();
      a.set_setting("sync.server", &json!("https://tests.invalid/api")).unwrap();
      a.set_setting("player.queue_extra", &json!({"name": "private-A"})).unwrap();
      a.set_like("sc:1", true).unwrap();
      a.set_pulled_rev(150).unwrap();
      a.create_playlist("Alpha", &["sc:1".into(), "sc:1".into()], None).unwrap()
    };
    remember_owner(&db, "owner-B");
    {
      let mut b = db.lock().unwrap();
      assert!(b.playlist(&id).unwrap().is_none());
      assert!(b.setting("player.queue_extra").unwrap().is_none());
      assert_eq!(b.setting("sync.server").unwrap(), Some(json!("https://tests.invalid/api")));
      assert!(b.likes("track").unwrap().is_empty());
      assert_eq!(b.pulled_rev().unwrap(), 0);
      b.update_playlist(&id, Some("Late from B"), None).ok();
      b.create_playlist("Bravo", &["sc:2".into()], None).unwrap();
      b.set_like("sc:1", false).unwrap();
      b.add_play(&Play { ref_: "sc:2".into(), artist: "B".into(), context: None, played_at: now_ms(), listened_ms: 90_000 }).unwrap();
    }
    remember_owner(&db, "owner-A");
    {
      let mut a = db.lock().unwrap();
      a.add_to_playlist(&id, &["sc:3".into()], false).unwrap();
      assert_eq!(a.playlists().unwrap().len(), 1);
      assert_eq!(a.playlist(&id).unwrap().unwrap().name, "Alpha");
      assert_eq!(a.likes("track").unwrap()[0].0, "sc:1");
      assert_eq!(a.pulled_rev().unwrap(), 150);
      assert_eq!(a.sync_queue_sizes().unwrap().1, 0);
      assert_eq!(a.setting("player.queue_extra").unwrap(), Some(json!({"name": "private-A"})));
    }
    drop(db);
    let db = Mutex::new(Store::open(&path).unwrap());
    remember_owner(&db, "owner-B");
    {
      let b = db.lock().unwrap();
      assert_eq!(b.sync_queue_sizes().unwrap().1, 1);
      assert_eq!(b.playlists().unwrap()[0].name, "Bravo");
      assert!(b.setting("player.queue_extra").unwrap().is_none());
    }
    drop(db);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn switched_push_keeps_unsent_revision() {
    let db = store_with_likes(&[]);
    db.lock().unwrap().set_like("sc:1", true).unwrap();
    let result = block(sync_once(&db, &Switching(false.into())));
    assert!(db.lock().unwrap().has_unpushed().unwrap());
    assert!(result.is_err());
    assert_eq!(block(sync_once(&db, &MemoryServer::default())).unwrap().pushed, 1);
  }

  #[test]
  fn switched_pull_leaves_value_and_cursor_untouched() {
    let db = store_with_likes(&[]);
    let result = block(sync_once(&db, &Switching(false.into())));
    let s = db.lock().unwrap();
    assert_eq!(s.pulled_rev().unwrap(), 0);
    assert_eq!(s.setting("wave.mode").unwrap(), None);
    assert!(result.is_err());
  }

  #[test]
  fn switched_plays_does_not_acknowledge_history() {
    let db = store_with_likes(&[]);
    db.lock().unwrap().add_play(&Play { ref_: "sc:1".into(), artist: "A".into(), context: None, played_at: now_ms(), listened_ms: 90_000 }).unwrap();
    let result = block(sync_once(&db, &Switching(false.into())));
    assert_eq!(db.lock().unwrap().plays_to_upload(2).unwrap().len(), 1);
    assert!(result.is_err());
  }

  #[test]
  fn switched_blob_does_not_drop_pending_download() {
    let db = store_with_likes(&[]);
    let t = Flags::default();
    t.pulled.lock().unwrap().push(stub("profile.banner", "cc", 3000, 2));
    block(sync_once(&db, &t)).unwrap();
    assert_eq!(db.lock().unwrap().pending_blobs().len(), 1);
    block(fetch_blobs(&db, &Switching(false.into()), &BlobDownloads::default()));
    assert_eq!(db.lock().unwrap().pending_blobs().len(), 1);
  }

  #[test]
  fn push_body_carries_flag_only_when_allowed() {
    assert!(push_body(&[], false).get("allow_mass_delete").is_none());
    assert_eq!(push_body(&[], true)["allow_mass_delete"], serde_json::json!(true));
    assert_eq!(serde_json::to_vec(&push_body(&[], false)).unwrap().len(), PUSH_BODY_BASE);
    assert_eq!(serde_json::to_vec(&push_body(&[], true)).unwrap().len(), PUSH_BODY_BASE + PUSH_BODY_MASS_DELETE);
  }

  #[test]
  fn clear_favorites_pushes_with_mass_delete_flag() {
    let a = store_with_likes(&["sc:1", "sc:2"]);
    assert_eq!(a.lock().unwrap().clear_track_likes().unwrap(), 2);
    let t = Flags::default();
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(*t.seen.lock().unwrap(), vec![true]);
  }

  #[test]
  fn favorites_dupes_removal_pushes_with_mass_delete_flag() {
    let a = store_with_likes(&["sc:1", "sc:2"]);
    let removed = a.lock().unwrap().remove_dupes("favorites", &["sc:1".into()]).unwrap();
    assert_eq!(removed.items.len(), 1);
    let t = Flags::default();
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(*t.seen.lock().unwrap(), vec![true]);
  }

  #[test]
  fn explicit_unlike_batch_command_enables_flag() {
    let a = store_with_likes(&["sc:1", "sc:2"]);
    a.lock().unwrap().allow_mass_delete().unwrap();
    a.lock().unwrap().set_like("sc:1", false).unwrap();
    a.lock().unwrap().set_like("sc:2", false).unwrap();
    let t = Flags::default();
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(*t.seen.lock().unwrap(), vec![true]);
  }

  #[test]
  fn ordinary_unlike_pushes_without_flag() {
    let a = store_with_likes(&["sc:1", "sc:2"]);
    a.lock().unwrap().set_like("sc:1", false).unwrap();
    let t = Flags::default();
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(*t.seen.lock().unwrap(), vec![false]);
  }

  #[test]
  fn expired_window_pushes_without_flag() {
    let a = store_with_likes(&["sc:1"]);
    a.lock().unwrap().allow_mass_delete_at(now_ms() - crate::store::MASS_DELETE_WINDOW_MS - 1_000).unwrap();
    a.lock().unwrap().set_like("sc:1", false).unwrap();
    let t = Flags::default();
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(*t.seen.lock().unwrap(), vec![false]);
  }

  #[test]
  fn server_rollback_of_mass_delete_returns_like_on_pull() {
    let a = store_with_likes(&["sc:1"]);
    a.lock().unwrap().set_like("sc:1", false).unwrap();
    assert!(a.lock().unwrap().likes("track").unwrap().is_empty());
    // сервер подтвердил удаление (applied), но не применил его и в pull отдал живую строку с большим rev
    let t = Flags::default();
    t.pulled.lock().unwrap().push(Change {
      kind: "like".into(),
      key: "sc:1".into(),
      value: Some(serde_json::json!({ "kind": "track", "added_at": 1_000 })),
      rev: 9,
    });
    let r = block(sync_once(&a, &t)).unwrap();
    assert_eq!((r.pushed, r.pulled), (1, 1));
    assert_eq!(*t.seen.lock().unwrap(), vec![false]);
    let s = a.lock().unwrap();
    assert_eq!(s.likes("track").unwrap(), vec![("sc:1".to_string(), 1_000)], "лайк вернулся: likes.deleted = 0");
    assert_eq!(s.pending_ops(10).unwrap().ops.len(), 0, "вернувшееся не уходит обратно на сервер");
  }

  #[test]
  fn failed_push_keeps_changes_pending() {
    struct Down;
    impl Transport for Down {
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> {
        bail!("нет сети")
      }
      async fn pull(&self, _: i64) -> Result<PullReply> {
        bail!("нет сети")
      }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
        bail!("нет сети")
      }
    }
    let a = Mutex::new(Store::memory().unwrap());
    a.lock().unwrap().set_like("sc:1", true).unwrap();
    assert!(block(sync_once(&a, &Down)).is_err());
    assert_eq!(a.lock().unwrap().pending_ops(10).unwrap().ops.len(), 1, "не отправилось — осталось в очереди");
    let server = MemoryServer::default();
    assert_eq!(block(sync_once(&a, &server)).unwrap().pushed, 1);
  }

  /// Сервер на 127.0.0.1: на каждый запрос зовёт `handler(голова запроса)`; `Some(тело, статус)` — ответ
  /// с `Connection: close`, `None` — оборвать соединение без ответа.
  async fn serve(handler: impl Fn(&str) -> Option<(u16, String)> + Send + Sync + 'static) -> String {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let handler = std::sync::Arc::new(handler);
    tokio::spawn(async move {
      while let Ok((mut sock, _)) = listener.accept().await {
        let handler = handler.clone();
        tokio::spawn(async move {
          let mut head = Vec::new();
          let mut buf = [0u8; 2048];
          while !head.windows(4).any(|w| w == b"\r\n\r\n") {
            match sock.read(&mut buf).await {
              Ok(n) if n > 0 => head.extend_from_slice(&buf[..n]),
              _ => return,
            }
          }
          let head = String::from_utf8_lossy(&head).into_owned();
          let Some((status, body)) = handler(&head) else { return };
          let reply = format!(
            "HTTP/1.1 {status} X\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
            body.len()
          );
          let _ = sock.write_all(reply.as_bytes()).await;
        });
      }
    });
    url
  }

  fn http<'a>(client: &'a reqwest::Client, base: String) -> Http<'a> {
    let session = PROFILE_REVIEWS.with_runtime_owner(|_, stamp| Ok(stamp.to_owned())).unwrap();
    Http { http: client, base, token: "t".into(), session }
  }

  fn stub(key: &str, sha: &str, bytes: usize, rev: i64) -> Change {
    Change { kind: "setting".into(), key: key.into(), value: Some(serde_json::json!({ "$blob": sha, "bytes": bytes })), rev }
  }

  #[test]
  fn pull_failure_on_second_page_returns_first_with_more() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    let hits = std::sync::Arc::new(AtomicUsize::new(0));
    let seen = hits.clone();
    let queries = std::sync::Arc::new(Mutex::new(Vec::<String>::new()));
    let q = queries.clone();
    block(async move {
      let base = serve(move |head| {
        q.lock().unwrap().push(head.lines().next().unwrap_or("").to_owned());
        if seen.fetch_add(1, Ordering::SeqCst) == 0 {
          let body = r#"{"rev":5,"changes":[{"type":"setting","key":"a.b","value":1,"rev":5}],"more":true}"#;
          Some((200, body.to_owned()))
        } else {
          None
        }
      })
      .await;
      let client = reqwest::Client::new();
      let got = http(&client, base).pull(0).await.unwrap();
      assert_eq!((got.rev, got.changes.len(), got.more), (5, 1, true));
    });
    let lines = queries.lock().unwrap();
    assert!(lines[0].contains("blobs=1"), "{lines:?}");
    assert!(lines[1].contains("since=5"), "вторая страница просит с rev первой: {lines:?}");
  }

  #[test]
  fn blob_stub_is_queued_not_applied_and_replaced_by_newer_value() {
    let (rest, pending) = split_blobs(vec![stub("profile.avatar", "aa", 20_000, 3)], vec![]);
    assert!(rest.is_empty());
    assert_eq!(pending, vec![PendingBlob { kind: "setting".into(), key: "profile.avatar".into(), sha: "aa".into(), bytes: 20_000, rev: 3 }]);
    // другой sha той же строки заменяет ожидание
    let (_, pending) = split_blobs(vec![stub("profile.avatar", "bb", 21_000, 4)], pending);
    assert_eq!(pending.len(), 1);
    assert_eq!(pending[0].sha, "bb");
    // обычное значение снимает ожидание и применяется
    let plain = Change { kind: "setting".into(), key: "profile.avatar".into(), value: Some(serde_json::json!("x")), rev: 5 };
    let (rest, pending) = split_blobs(vec![plain], pending);
    assert_eq!((rest.len(), pending.len()), (1, 0));
  }

  #[test]
  fn blob_stub_in_pull_waits_in_state_and_failed_download_keeps_it() {
    struct Stubbed;
    impl Transport for Stubbed {
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> {
        Ok(PushReply { applied: vec![] })
      }
      async fn pull(&self, _: i64) -> Result<PullReply> {
        Ok(PullReply { rev: 3, changes: vec![stub("profile.avatar", "aa", 20_000, 3)], more: false })
      }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
        Ok(0)
      }
      async fn blob_part(&self, _: &str, _: Option<(u64, u64)>) -> Result<Option<Vec<u8>>> {
        bail!("обрыв")
      }
    }
    let a = Mutex::new(Store::memory().unwrap());
    let r = block(sync_once(&a, &Stubbed)).unwrap();
    assert_eq!(r.pulled, 0);
    assert_eq!(block(fetch_blobs(&a, &Stubbed, &BlobDownloads::default())), 0);
    let s = a.lock().unwrap();
    assert_eq!(s.setting("profile.avatar").unwrap(), None, "заглушка не применяется как есть");
    assert_eq!(s.pending_blobs().len(), 1, "ожидание пережило ошибку");
    assert_eq!(s.pulled_rev().unwrap(), 3, "курсор пошёл дальше");
  }

  #[test]
  fn http_blob_is_fetched_with_range_header() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    let value = serde_json::Value::String("A".repeat(20_000));
    let raw = serde_json::to_vec(&value).unwrap();
    let sha = format!("{:x}", Sha256::digest(&raw));
    assert!(raw.len() as u64 > BLOB_PART && raw.len() as u64 <= 2 * BLOB_PART);
    let ranges = std::sync::Arc::new(AtomicUsize::new(0));
    let (n, sha2, raw2) = (ranges.clone(), sha.clone(), raw.clone());
    let total = raw.len();
    let a = Mutex::new(Store::memory().unwrap());
    block(async {
      let base = serve(move |head| {
        let first = head.lines().next().unwrap_or("");
        if first.contains("/sync/pull") {
          let body = serde_json::json!({ "rev": 7, "changes": [{ "type": "setting", "key": "profile.avatar", "value": { "$blob": sha2, "bytes": total }, "rev": 7 }], "more": false });
          return Some((200, body.to_string()));
        }
        let range = head.lines().find_map(|l| l.to_ascii_lowercase().strip_prefix("range: bytes=").map(str::to_owned))?;
        let (from, to) = range.split_once('-')?;
        let (from, to): (usize, usize) = (from.trim().parse().ok()?, to.trim().parse().ok()?);
        n.fetch_add(1, Ordering::SeqCst);
        // ASCII: срез по байтам безопасно отдавать строкой
        Some((206, String::from_utf8_lossy(&raw2[from..=to.min(raw2.len() - 1)]).into_owned()))
      })
      .await;
      let client = reqwest::Client::new();
      let t = http(&client, base);
      sync_once(&a, &t).await.unwrap();
      assert_eq!(fetch_blobs(&a, &t, &BlobDownloads::default()).await, 1);
    });
    assert_eq!(ranges.load(Ordering::SeqCst), 2, "два куска Range");
    let s = a.lock().unwrap();
    assert_eq!(s.setting("profile.avatar").unwrap(), Some(value));
    assert!(s.pending_blobs().is_empty());
  }

  #[test]
  fn blob_two_ranges_assemble_and_apply() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    struct Parts(Vec<u8>, String, AtomicUsize);
    impl Transport for Parts {
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> {
        Ok(PushReply { applied: vec![] })
      }
      async fn pull(&self, _: i64) -> Result<PullReply> {
        Ok(PullReply { rev: 7, changes: vec![stub("profile.avatar", &self.1, self.0.len(), 7)], more: false })
      }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
        Ok(0)
      }
      async fn blob_part(&self, _: &str, range: Option<(u64, u64)>) -> Result<Option<Vec<u8>>> {
        self.2.fetch_add(1, Ordering::SeqCst);
        let (a, b) = range.expect("крупное значение — только с Range");
        Ok(Some(self.0[a as usize..=b as usize].to_vec()))
      }
    }
    let value = serde_json::Value::String("data:image/png;base64,".to_owned() + &"A".repeat(20_000));
    let raw = serde_json::to_vec(&value).unwrap();
    let sha = format!("{:x}", Sha256::digest(&raw));
    let t = Parts(raw, sha, AtomicUsize::new(0));
    let a = Mutex::new(Store::memory().unwrap());
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(block(fetch_blobs(&a, &t, &BlobDownloads::default())), 1);
    assert_eq!(t.2.load(Ordering::SeqCst), 2, "20 КБ = два куска по 12 КБ");
    let s = a.lock().unwrap();
    assert_eq!(s.setting("profile.avatar").unwrap(), Some(value));
    assert!(s.pending_blobs().is_empty());
  }

  #[test]
  fn blob_404_drops_the_wait() {
    struct Gone;
    impl Transport for Gone {
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> {
        Ok(PushReply { applied: vec![] })
      }
      async fn pull(&self, _: i64) -> Result<PullReply> {
        Ok(PullReply { rev: 2, changes: vec![stub("profile.banner", "cc", 15_000, 2)], more: false })
      }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
        Ok(0)
      }
    }
    let a = Mutex::new(Store::memory().unwrap());
    block(sync_once(&a, &Gone)).unwrap();
    block(fetch_blobs(&a, &Gone, &BlobDownloads::default()));
    assert!(a.lock().unwrap().pending_blobs().is_empty());
  }

  #[test]
  fn push_is_split_into_bodies_up_to_16_kb() {
    let op = |i: usize, size: usize| Op {
      op_id: format!("d:{i}"),
      move_only: false,
      kind: "setting".into(),
      key: format!("k{i}"),
      value: Some(serde_json::json!("x".repeat(size))),
      client_ts: 1,
      rev: i as i64,
    };
    let ops: Vec<Op> = (0..40).map(|i| op(i, 1000)).collect();
    let chunks = split_body(&ops, PUSH_BODY_MAX, PUSH_BODY_BASE);
    assert!(chunks.len() > 1);
    assert_eq!(chunks.iter().map(|c| c.len()).sum::<usize>(), 40, "ничего не потеряно");
    for c in &chunks {
      let body = serde_json::to_vec(&serde_json::json!({ "ops": c })).unwrap();
      assert!(body.len() <= PUSH_BODY_MAX, "{}", body.len());
    }
    // одна операция больше лимита уходит одна; пустое — без пачек
    let big = vec![op(1, 1000), op(2, 30_000), op(3, 1000)];
    assert_eq!(split_body(&big, PUSH_BODY_MAX, PUSH_BODY_BASE).iter().map(|c| c.len()).collect::<Vec<_>>(), vec![1, 1, 1]);
    assert!(split_body::<Op>(&[], PUSH_BODY_MAX, PUSH_BODY_BASE).is_empty());
  }

  #[test]
  fn big_push_goes_in_small_bodies_and_cursor_follows() {
    struct Sizes(Mutex<Vec<usize>>);
    impl Transport for Sizes {
      async fn push(&self, ops: &[Op], _: bool) -> Result<PushReply> {
        self.0.lock().unwrap().push(serde_json::to_vec(&serde_json::json!({ "ops": ops }))?.len());
        Ok(PushReply { applied: ops.iter().map(|o| o.op_id.clone()).collect() })
      }
      async fn pull(&self, _: i64) -> Result<PullReply> {
        Ok(PullReply { rev: 0, changes: vec![], more: false })
      }
      async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
        Ok(0)
      }
    }
    let a = Mutex::new(Store::memory().unwrap());
    {
      let s = a.lock().unwrap();
      for i in 0..300 {
        s.set_like(&format!("sc:{i}"), true).unwrap();
      }
    }
    let t = Sizes(Mutex::new(vec![]));
    let r = block(sync_once(&a, &t)).unwrap();
    assert_eq!(r.pushed, 300);
    let sizes = t.0.lock().unwrap();
    assert!(sizes.len() > 1 && sizes.iter().all(|s| *s <= PUSH_BODY_MAX), "{sizes:?}");
    assert!(!a.lock().unwrap().has_unpushed().unwrap(), "курсор дошёл до конца");
  }

  /// Транспорт, отдающий крупное значение кусками; первые `fails` запросов со второго куска рвутся.
  struct Flaky {
    raw: Vec<u8>,
    sha: String,
    fails: std::sync::atomic::AtomicUsize,
    calls: Mutex<Vec<Option<(u64, u64)>>>,
    corrupt: bool,
  }
  impl Transport for Flaky {
    async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> {
      Ok(PushReply { applied: vec![] })
    }
    async fn pull(&self, _: i64) -> Result<PullReply> {
      Ok(PullReply { rev: 9, changes: vec![stub("profile.banner", &self.sha, self.raw.len(), 9)], more: false })
    }
    async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
      Ok(0)
    }
    async fn blob_part(&self, _: &str, range: Option<(u64, u64)>) -> Result<Option<Vec<u8>>> {
      use std::sync::atomic::Ordering;
      self.calls.lock().unwrap().push(range);
      let (a, b) = range.unwrap_or((0, self.raw.len() as u64 - 1));
      if a > 0 && self.fails.load(Ordering::SeqCst) > 0 {
        self.fails.fetch_sub(1, Ordering::SeqCst);
        bail!("обрыв");
      }
      let mut part = self.raw[a as usize..=b as usize].to_vec();
      if self.corrupt {
        part.fill(b'B');
      }
      Ok(Some(part))
    }
  }

  fn flaky(len: usize, fails: usize, corrupt: bool) -> (Flaky, serde_json::Value) {
    let value = serde_json::Value::String("A".repeat(len));
    let raw = serde_json::to_vec(&value).unwrap();
    let sha = format!("{:x}", Sha256::digest(&raw));
    let f = Flaky { raw, sha, fails: fails.into(), calls: Mutex::new(vec![]), corrupt };
    (f, value)
  }

  #[test]
  fn blob_chunk_is_retried_then_succeeds() {
    let (t, value) = flaky(20_000, 2, false);
    let a = Mutex::new(Store::memory().unwrap());
    block(sync_once(&a, &t)).unwrap();
    assert_eq!(block(fetch_blobs(&a, &t, &BlobDownloads::default())), 1);
    assert_eq!(t.calls.lock().unwrap().len(), 4, "первый кусок + второй с двумя повторами");
    assert_eq!(a.lock().unwrap().setting("profile.banner").unwrap(), Some(value));
  }

  #[test]
  fn blob_download_resumes_from_the_break() {
    let (t, value) = flaky(20_001, 3, false);
    let a = Mutex::new(Store::memory().unwrap());
    block(sync_once(&a, &t)).unwrap();
    let downloads = BlobDownloads::default();
    assert_eq!(block(fetch_blobs(&a, &t, &downloads)), 0, "три обрыва подряд — ждём следующего круга");
    assert_eq!(a.lock().unwrap().pending_blobs().len(), 1);
    // В другом Store пустая очередь скачивания. Она не должна убрать частичный буфер из первой.
    let other = Mutex::new(Store::memory().unwrap());
    assert_eq!(block(fetch_blobs(&other, &t, &BlobDownloads::default())), 0);
    assert_eq!(block(fetch_blobs(&a, &t, &downloads)), 1);
    let calls = t.calls.lock().unwrap();
    assert_eq!(calls.iter().filter(|c| c.map(|r| r.0) == Some(0)).count(), 1, "первый кусок не качается заново: {calls:?}");
    drop(calls);
    assert_eq!(a.lock().unwrap().setting("profile.banner").unwrap(), Some(value));
  }

  #[test]
  fn blob_with_wrong_sum_is_dropped_after_three_tries() {
    let (t, _) = flaky(100, 0, true);
    let a = Mutex::new(Store::memory().unwrap());
    block(sync_once(&a, &t)).unwrap();
    let downloads = BlobDownloads::default();
    for _ in 0..2 {
      block(fetch_blobs(&a, &t, &downloads));
      assert_eq!(a.lock().unwrap().pending_blobs().len(), 1);
    }
    block(fetch_blobs(&a, &t, &downloads));
    assert!(a.lock().unwrap().pending_blobs().is_empty(), "после трёх неудач ожидание снято");
    assert_eq!(a.lock().unwrap().setting("profile.banner").unwrap(), None);
  }

  #[test]
  fn plays_go_in_bodies_up_to_16_kb() {
    use crate::store::Play;
    struct Sizes(Mutex<Vec<usize>>);
    impl Transport for Sizes {
      async fn push(&self, _: &[Op], _: bool) -> Result<PushReply> {
        Ok(PushReply { applied: vec![] })
      }
      async fn pull(&self, _: i64) -> Result<PullReply> {
        Ok(PullReply { rev: 0, changes: vec![], more: false })
      }
      async fn plays(&self, plays: &[PlayUpload]) -> Result<usize> {
        self.0.lock().unwrap().push(serde_json::to_vec(&plays_body(plays))?.len());
        Ok(plays.len())
      }
    }
    let a = Mutex::new(Store::memory().unwrap());
    for i in 0..400 {
      let p = Play { ref_: format!("sc:{i}"), artist: "A".into(), context: Some("ctx".into()), played_at: now_ms() + i, listened_ms: 90_000 };
      a.lock().unwrap().add_play(&p).unwrap();
    }
    let t = Sizes(Mutex::new(vec![]));
    let r = block(sync_once(&a, &t)).unwrap();
    assert_eq!(r.plays, 400);
    let sizes = t.0.lock().unwrap();
    assert!(sizes.len() > 1 && sizes.iter().all(|s| *s <= PUSH_BODY_MAX), "{sizes:?}");
    drop(sizes);
    assert_eq!(block(sync_once(&a, &t)).unwrap().plays, 0, "курсор дошёл до конца");
  }

  #[test]
  fn op_ids_are_stable_for_retries() {
    let s = Store::memory().unwrap();
    s.set_like("sc:1", true).unwrap();
    let a = s.pending_ops(10).unwrap();
    let b = s.pending_ops(10).unwrap();
    assert_eq!(a.ops, b.ops);
    assert!(a.ops[0].op_id.starts_with("d_"));
  }
}
