//! Кэш треков на диске (Система → Хранилище → «Кеширование треков»): локальный аудио-сервер
//! (`stream.rs`) складывает прослушанные потоки в `<кэш>/tracks` и в следующий раз отдаёт их с диска —
//! без сети и протухших ссылок. Кэшируются **байты**, не ссылки: файл (mp3 / FLAC) — по мере
//! проигрывания, если он прочитан с начала до конца; HLS SoundCloud — отдельной загрузкой всех кусков,
//! склеенных в один файл (fMP4 с init-куском или mp3; MPEG-TS не склеиваем — `<audio>` его не играет).
//! Лимит — по размеру, вытесняются давно не игравшие (время изменения файла обновляется при чтении).
//!
//! Скачанное руками («Скачать», `downloads.rs`, `docs/OFFLINE.md` §8) лежит рядом, в `<кэш>/pinned`:
//! тот же формат файлов, но без лимита и вытеснения, «Очистить кэш» его не трогает. Скачан — играет
//! оттуда, копия в автокэше не нужна и не пишется.
//!
//! Временные файлы сведения (`<кэш>/blend-tmp`, `blend.rs`, `docs/BLEND.md` §4.1): трек для анализа, когда
//! автокэш выключен. Индекс и лимит их не видят; удаляются после анализа и при запуске.
//!
//! Короткая память последних треков (`<кэш>/recent`, `recent_cache.rs`, docs/COMMUNITY.md Э8): когда автокэш
//! выключен, проигранное пишется туда тем же `Writer` — мимо индекса офлайна и лимита, держится кольцо из пяти.

use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::SystemTime;

static DIR: OnceLock<PathBuf> = OnceLock::new();
/// Скачанное руками: `<кэш>/pinned` (обложки — `pinned/covers`).
static PINNED: OnceLock<PathBuf> = OnceLock::new();
/// Временные файлы для анализа сведения: `<кэш>/blend-tmp`.
static BLEND: OnceLock<PathBuf> = OnceLock::new();
/// Короткая память последних треков: `<кэш>/recent`.
static RECENT: OnceLock<PathBuf> = OnceLock::new();
static ENABLED: AtomicBool = AtomicBool::new(false);
/// Лимит кэша в байтах (по умолчанию 2 ГБ).
static LIMIT: AtomicU64 = AtomicU64::new(2 * 1024 * 1024 * 1024);
/// 0 — обычное LRU; ненулевой лимит — ограничить только новые записи, не вытеснять существующие.
static ADMISSION_LIMIT: AtomicU64 = AtomicU64::new(0);
/// Настройка и допуск готового файла не могут обогнать друг друга. Также сериализует параллельные финализации.
static COMMIT: Mutex<()> = Mutex::new(());
/// Треки, которые сейчас скачиваются (HLS) — не качать дважды.
static BUSY: Mutex<Option<HashSet<String>>> = Mutex::new(None);

/// Что поменялось на диске — для офлайн-индекса (`offline_index.rs`, `docs/OFFLINE.md` §7.1).
/// `pinned` — скачанное руками, иначе автокэш.
pub enum Change {
  /// Трек лёг целиком: ref, имя файла, тип, размер.
  Added { track_ref: String, file: String, mime: String, bytes: u64, pinned: bool },
  /// Файл вытеснен или удалён (имя файла).
  Removed { file: String, pinned: bool },
  /// Папка очищена.
  Cleared { pinned: bool },
}

static HOOK: OnceLock<Box<dyn Fn(Change) + Send + Sync>> = OnceLock::new();

/// Подписка на изменения кэша (одна, ставится при запуске).
pub fn on_change(f: impl Fn(Change) + Send + Sync + 'static) {
  let _ = HOOK.set(Box::new(f));
}

fn notify(c: Change) {
  if let Some(f) = HOOK.get() {
    f(c);
  }
}

fn dir_of(pinned: bool) -> Option<&'static PathBuf> {
  if pinned { PINNED.get() } else { DIR.get() }
}

/// Готовые файлы по имени: (размер, тип) — для сверки индекса при запуске.
pub fn disk_files(pinned: bool) -> std::io::Result<HashMap<String, (u64, String)>> {
  let dir = dir_of(pinned).ok_or(std::io::ErrorKind::NotFound)?;
  disk_files_in(dir)
}

pub(crate) fn disk_files_in(dir: &Path) -> std::io::Result<HashMap<String, (u64, String)>> {
  Ok(try_entries(dir)?
    .into_iter()
    .filter_map(|(p, len, _)| {
      let name = p.file_name()?.to_string_lossy().into_owned();
      let mime = fs::read_to_string(p.with_extension("mime")).unwrap_or_else(|_| "audio/mpeg".into());
      Some((name, (len, mime.trim().to_owned())))
    })
    .collect())
}

/// Создать папку и убрать недописанные файлы прошлого запуска.
fn prepare(dir: &Path) {
  let _ = fs::create_dir_all(dir);
  if let Ok(rd) = fs::read_dir(dir) {
    for e in rd.flatten() {
      if e.path().extension().is_some_and(|x| x == "part") {
        let _ = fs::remove_file(e.path());
      }
    }
  }
}

pub fn set_dir(dir: PathBuf) {
  prepare(&dir);
  let _ = DIR.set(dir);
}

/// Папка скачанного (`<кэш>/pinned`) и её обложек.
pub fn set_pinned_dir(dir: PathBuf) {
  prepare(&dir);
  let _ = fs::create_dir_all(dir.join("covers"));
  let _ = PINNED.set(dir);
}

/// Папка временных файлов сведения: при запуске пустая (прошлые — мусор).
pub fn set_blend_dir(dir: PathBuf) {
  let _ = fs::create_dir_all(&dir);
  remove_files(&dir);
  let _ = BLEND.set(dir);
}

/// Временный файл сведения: путь, тип, размер.
pub fn blend_lookup(track_ref: &str) -> Option<(PathBuf, String, u64)> {
  found(BLEND.get()?, track_ref)
}

/// Удалить временный файл сведения (анализ готов).
pub fn blend_drop(track_ref: &str) {
  let Some(dir) = BLEND.get() else { return };
  let (audio, mime) = paths(dir, track_ref);
  let _ = fs::remove_file(audio);
  let _ = fs::remove_file(mime);
}

/// Папка короткой памяти: при запуске пустая (прошлая сессия ушла).
pub fn set_recent_dir(dir: PathBuf) {
  let _ = fs::create_dir_all(&dir);
  remove_files(&dir);
  let _ = RECENT.set(dir);
}

pub fn recent_dir() -> Option<&'static PathBuf> {
  RECENT.get()
}

/// Пишется ли короткая память: только при выключенном автокэше (включён — трек и так ляжет туда).
pub fn recent_on() -> bool {
  RECENT.get().is_some() && !enabled()
}

/// Пишет ли локальный аудио-сервер проигранное на диск: в автокэш или в короткую память.
pub fn writes() -> bool {
  enabled() || recent_on()
}

pub fn pinned_dir() -> Option<&'static PathBuf> {
  PINNED.get()
}

/// Обложки скачанного: `/cover` ищет здесь, если в общем кэше обложек файла нет.
pub fn pinned_covers_dir() -> Option<PathBuf> {
  PINNED.get().map(|d| d.join("covers"))
}

pub fn enabled() -> bool {
  ENABLED.load(Ordering::Relaxed) && DIR.get().is_some()
}

/// Включить / выключить и задать лимит (МБ). В режиме `admission_mb` только ограничиваем новые записи.
pub fn configure(on: bool, limit_mb: u64, admission_mb: Option<u64>) {
  let _commit = COMMIT.lock().unwrap();
  let as_bytes = |mb: u64| mb.max(64).saturating_mul(1024 * 1024);
  let limit = as_bytes(limit_mb);
  let enabled_was = ENABLED.swap(on, Ordering::Relaxed);
  let limit_was = LIMIT.swap(limit, Ordering::Relaxed);
  ADMISSION_LIMIT.store(admission_mb.map_or(0, |mb| as_bytes(mb).min(limit)), Ordering::Relaxed);
  if on && admission_mb.is_none() && (!enabled_was || limit != limit_was) {
    evict();
  }
}

/// Имя файла по ref трека: только буквы, цифры и `_`.
pub fn key(track_ref: &str) -> String {
  track_ref.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '_' }).collect()
}

fn paths(dir: &Path, track_ref: &str) -> (PathBuf, PathBuf) {
  let k = key(track_ref);
  (dir.join(format!("{k}.audio")), dir.join(format!("{k}.mime")))
}

fn found(dir: &Path, track_ref: &str) -> Option<(PathBuf, String, u64)> {
  let (audio, mime) = paths(dir, track_ref);
  let meta = fs::metadata(&audio).ok()?;
  let len = meta.len();
  if !meta.is_file() || len == 0 {
    return None;
  }
  let mime = fs::read_to_string(mime).unwrap_or_else(|_| "audio/mpeg".into());
  Some((audio, mime.trim().to_owned(), len))
}

/// Тот же порядок, что в lookup, без обновления LRU. Короткая память не считается
/// скачанным файлом и может перекрыть доступ к резервной копии.
pub(crate) fn peek_file(track_ref: &str) -> Option<(PathBuf, &'static str)> {
  use crate::store::{OFFLINE_KIND_CACHE, OFFLINE_KIND_PINNED};
  [(PINNED.get(), OFFLINE_KIND_PINNED), (DIR.get(), OFFLINE_KIND_CACHE), (RECENT.get(), "recent")]
    .into_iter().find_map(|(dir, kind)| {
      let (path, _) = paths(dir?, track_ref);
      fs::metadata(&path).ok().filter(|m| m.is_file() && m.len() > 0).map(|_| (path, kind))
    })
}

/// Трек на диске (скачанное → автокэш → короткая память): путь, тип и размер. Чтение из автокэша освежает
/// «время последнего использования».
pub fn lookup(track_ref: &str) -> Option<(PathBuf, String, u64)> {
  if let Some(hit) = PINNED.get().and_then(|d| found(d, track_ref)) {
    return Some(hit);
  }
  if let Some(hit) = DIR.get().and_then(|d| found(d, track_ref)) {
    if let Ok(f) = File::options().write(true).open(&hit.0) {
      let _ = f.set_modified(SystemTime::now());
    }
    return Some(hit);
  }
  RECENT.get().and_then(|d| found(d, track_ref))
}

/// Файл скачанного (`<кэш>/pinned`) в папке `dir`: путь, тип и размер. Для переноса на телефон — только
/// скачанное, автокэш не отдаём.
pub fn pinned_in(dir: &Path, track_ref: &str) -> Option<(PathBuf, String, u64)> {
  found(dir, track_ref)
}

/// Проверка не обновляет LRU. Имя из индекса само по себе не доказывает, что файл доступен.
fn readable_audio(dir: &Path, track_ref: &str) -> bool {
  let (path, _) = paths(dir, track_ref);
  fs::symlink_metadata(&path).is_ok_and(|m| m.is_file() && m.len() > 0)
    && File::open(path).and_then(|mut f| f.read_exact(&mut [0])).is_ok()
}

fn storage_kind(dirs: [Option<&PathBuf>; 4], track_ref: &str) -> &'static str {
  dirs.into_iter().zip(["downloaded", "temporary", "temporary", "prepared"])
    .find_map(|(dir, kind)| readable_audio(dir?, track_ref).then_some(kind))
    .unwrap_or("online")
}

#[tauri::command]
pub async fn track_audio_storage(track_ref: String) -> &'static str {
  storage_kind([PINNED.get(), DIR.get(), RECENT.get(), BLEND.get()], &track_ref)
}

/// Трек скачан руками.
pub fn is_pinned(track_ref: &str) -> bool {
  PINNED.get().is_some_and(|d| readable_audio(d, track_ref))
}

/// Перенести копию из автокэша в скачанное (без сети). false — на диске трека нет.
/// Лежит в короткой памяти (`<кэш>/recent`) — тоже переносом.
pub fn pin(track_ref: &str) -> std::io::Result<bool> {
  for from in [DIR.get(), RECENT.get()].into_iter().flatten() {
    if move_to_pinned(from, track_ref)? { return Ok(true); }
  }
  Ok(false)
}

// Под COMMIT. Плеер находит файл по .audio. Если место кончилось на записи типа,
// оставляем исходный файл нетронутым и не выдаём WAV/MP4 за MP3.
fn publish_pinned(source: &Path, audio: &Path, mime_path: &Path, mime: &str) -> std::io::Result<()> {
  let mut sidecar = File::create(mime_path)?;
  let result = sidecar.write_all(mime.as_bytes()).and_then(|_| sidecar.sync_all());
  drop(sidecar);
  result.and_then(|_| fs::rename(source, audio)).inspect_err(|_| {
    let _ = fs::remove_file(mime_path);
  })
}

fn move_to_pinned(from: &Path, track_ref: &str) -> std::io::Result<bool> {
  let Some(pinned) = PINNED.get() else { return Ok(false) };
  let (from_audio, from_mime) = paths(from, track_ref);
  let (to_audio, to_mime) = paths(pinned, track_ref);
  let _commit = COMMIT.lock().unwrap();
  if found(pinned, track_ref).is_some() { return Ok(true); }
  let Ok(meta) = fs::metadata(&from_audio) else { return Ok(false) };
  let bytes = meta.len();
  if !meta.is_file() || bytes == 0 {
    return Ok(false);
  }
  let mime = fs::read_to_string(&from_mime).map(|m| m.trim().to_owned()).unwrap_or_else(|_| "audio/mpeg".into());
  publish_pinned(&from_audio, &to_audio, &to_mime, &mime)?;
  let _ = fs::remove_file(&from_mime);
  drop(_commit);
  let file = file_name(&to_audio);
  notify(Change::Added { track_ref: track_ref.to_owned(), file, mime, bytes, pinned: true });
  Ok(true)
}

/// Убрать из скачанного (файл удаляется).
pub fn unpin(track_ref: &str) {
  let Some(dir) = PINNED.get() else { return };
  let (audio, mime) = paths(dir, track_ref);
  if fs::remove_file(&audio).is_ok() {
    notify(Change::Removed { file: file_name(&audio), pinned: true });
  }
  let _ = fs::remove_file(mime);
}

/// Убрать копию трека из автокэша («Играть из» сменили — там звук прежнего сервиса). Скачанное руками
/// не трогаем: его пользователь удаляет сам.
pub fn forget(track_ref: &str) {
  let Some(dir) = DIR.get() else { return };
  let (audio, mime) = paths(dir, track_ref);
  if fs::remove_file(&audio).is_ok() {
    notify(Change::Removed { file: file_name(&audio), pinned: false });
  }
  let _ = fs::remove_file(mime);
}

fn file_name(p: &Path) -> String {
  p.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default()
}

/// Кусок файла `[start, end]` (включительно, не больше 8 МБ за раз) — для ответа на Range.
pub fn read_range(path: &Path, start: u64, end: u64) -> std::io::Result<Vec<u8>> {
  let mut f = File::open(path)?;
  let len = end.saturating_sub(start) + 1;
  let len = len.min(8 * 1024 * 1024);
  f.seek(SeekFrom::Start(start))?;
  let mut buf = vec![0; len as usize];
  let n = f.read(&mut buf)?;
  buf.truncate(n);
  Ok(buf)
}

/// Разбор заголовка Range: `bytes=a-b` / `bytes=a-` → (a, b) в пределах файла.
pub fn parse_range(h: Option<&str>, total: u64) -> Option<(u64, u64)> {
  let spec = h?.trim().strip_prefix("bytes=")?;
  let (a, b) = spec.split_once('-')?;
  let last = total.checked_sub(1)?;
  if a.is_empty() {
    // последние N байт
    let n: u64 = b.parse().ok()?;
    return (n > 0).then_some((total.saturating_sub(n), last));
  }
  let start: u64 = a.parse().ok()?;
  let end = if b.is_empty() { last } else { b.parse::<u64>().ok()?.min(last) };
  (start <= end).then_some((start, end))
}

/// Запись трека в кэш: пишется во временный `.part`, готовый — переименовывается. Брошенный на
/// середине (перемотали, закрыли) — удаляется.
pub struct Writer {
  track_ref: String,
  pinned: bool,
  /// Временный файл сведения или короткой памяти: мимо индекса и лимита.
  temp: bool,
  /// Короткая память: после записи — сверка с кольцом (`recent_cache::after_write`).
  recent: bool,
  /// Предел размера: больше — файл бросается.
  cap: Option<u64>,
  part: PathBuf,
  audio: PathBuf,
  mime_path: PathBuf,
  mime: String,
  file: Option<File>,
  written: u64,
  #[cfg(test)]
  pub(crate) test_capacity: Option<u64>,
  expect: Option<u64>,
  done: bool,
}

impl Writer {
  /// В автокэш. `expect` — ожидаемый размер (Content-Length), если известен. Трек уже скачан — None.
  pub fn new(track_ref: &str, mime: &str, expect: Option<u64>) -> Option<Self> {
    if !enabled() || is_pinned(track_ref) {
      return None;
    }
    let dir = DIR.get()?;
    let limit = ADMISSION_LIMIT.load(Ordering::Relaxed);
    if limit == 0 { return Self::open(dir, false, track_ref, mime, expect); }
    let remaining = cache_room_in(dir, limit);
    if remaining == 0 { return None; }
    Self::open(dir, false, track_ref, mime, expect)?.capped(remaining)
  }

  /// В скачанное (без лимита, автокэш может быть выключен).
  pub fn pinned(track_ref: &str, mime: &str, expect: Option<u64>) -> std::io::Result<Option<Self>> {
    let Some(dir) = PINNED.get() else { return Ok(None) };
    Self::open_checked(dir, true, track_ref, mime, expect)
  }

  /// В короткую память (`<кэш>/recent`): только при выключенном автокэше, не больше её предела.
  pub fn recent(track_ref: &str, mime: &str, expect: Option<u64>) -> Option<Self> {
    if !recent_on() || is_pinned(track_ref) {
      return None;
    }
    let mut w = Self::open(RECENT.get()?, false, track_ref, mime, expect)?;
    w.temp = true;
    w.recent = true;
    w.capped(crate::recent_cache::LIMIT_BYTES)
  }

  /// То, что сейчас играет: в автокэш, а если он выключен — в короткую память.
  pub fn playback(track_ref: &str, mime: &str, expect: Option<u64>) -> Option<Self> {
    if enabled() { Self::new(track_ref, mime, expect) } else { Self::recent(track_ref, mime, expect) }
  }

  /// Во временные файлы сведения (`<кэш>/blend-tmp`).
  pub fn blend(track_ref: &str, mime: &str, expect: Option<u64>) -> Option<Self> {
    let mut w = Self::open(BLEND.get()?, false, track_ref, mime, expect)?;
    w.temp = true;
    Some(w)
  }

  /// Не больше `bytes`: файл крупнее бросается (Content-Length больше — сразу).
  pub fn capped(mut self, bytes: u64) -> Option<Self> {
    let bytes = self.cap.map_or(bytes, |larger| larger.min(bytes));
    if self.expect.is_some_and(|n| n > bytes) {
      return None;
    }
    self.cap = Some(bytes);
    Some(self)
  }

  /// Записано ровно столько, сколько обещал Content-Length. Длина неизвестна — false.
  pub fn is_whole(&self) -> bool {
    self.expect == Some(self.written)
  }

  /// Записано больше предела — дальше качать незачем.
  pub fn over_cap(&self) -> bool {
    self.cap.is_some_and(|c| self.written > c)
  }

  fn open(dir: &Path, pinned: bool, track_ref: &str, mime: &str, expect: Option<u64>) -> Option<Self> {
    Self::open_checked(dir, pinned, track_ref, mime, expect).ok().flatten()
  }

  fn open_checked(dir: &Path, pinned: bool, track_ref: &str, mime: &str, expect: Option<u64>) -> std::io::Result<Option<Self>> {
    let (audio, mime_path) = paths(dir, track_ref);
    if audio.exists() {
      return Ok(None);
    }
    // разные части на процесс и на запись: скачивание и проигрывание могут писать одно и то же
    static SEQ: AtomicU64 = AtomicU64::new(0);
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let part = dir.join(format!("{}.{}-{n}.part", key(track_ref), std::process::id()));
    let file = File::create(&part)?;
    let track_ref = track_ref.to_owned();
    Ok(Some(Self {
      track_ref, pinned, temp: false, recent: false, cap: None, part, audio, mime_path,
      mime: mime.to_owned(), file: Some(file), written: 0, expect, done: false,
      #[cfg(test)] test_capacity: None,
    }))
  }

  pub fn write(&mut self, chunk: &[u8]) {
    // Ошибка автокэша не должна прерывать звучащий поток.
    let _ = self.write_checked(chunk);
  }

  pub fn write_checked(&mut self, chunk: &[u8]) -> std::io::Result<()> {
    let Some(file) = self.file.as_mut() else { return Err(std::io::ErrorKind::WriteZero.into()) };
    let n = chunk.len() as u64;
    #[cfg(test)]
    if self.test_capacity.is_some_and(|limit| self.written + n > limit) {
      self.file = None;
      return Err(std::io::ErrorKind::StorageFull.into());
    }
    let result = file.write_all(chunk);
    self.written += n;
    if result.is_err() || self.over_cap() {
      self.file = None;
    }
    result
  }

  /// Всё записано: проверить размер, переименовать, вытеснить лишнее. true — файл на месте.
  pub fn finish(self) -> bool {
    self.finish_checked().unwrap_or(false)
  }

  pub fn finish_checked(mut self) -> std::io::Result<bool> {
    let Some(f) = self.file.take() else { return Ok(false) };
    if self.pinned { f.sync_all()?; }
    let metadata = f.metadata()?;
    if !metadata.is_file() || metadata.len() != self.written { return Ok(false); }
    drop(f);
    if self.written == 0 || self.expect.is_some_and(|n| n != self.written) {
      return Ok(false);
    }
    // пока писался в автокэш, трек скачали — копия не нужна
    if !self.pinned && is_pinned(&self.track_ref) {
      return Ok(false);
    }
    let auto = !self.pinned && !self.temp;
    let _commit = COMMIT.lock().unwrap();
    // Другой писатель успел первым. Сохраняем его пару аудио и типа файла.
    if self.audio.exists() || (!self.pinned && is_pinned(&self.track_ref)) { return Ok(false); }
    let admission = if auto { ADMISSION_LIMIT.load(Ordering::Relaxed) } else { 0 };
    if !self.commit_admitted(admission)? {
      return Ok(false);
    }
    if !self.pinned { let _ = fs::write(&self.mime_path, &self.mime); }
    self.done = true;
    drop(_commit);
    if self.recent {
      crate::recent_cache::after_write(&self.track_ref);
    }
    if self.temp {
      return Ok(true);
    }
    let (track_ref, mime) = (std::mem::take(&mut self.track_ref), std::mem::take(&mut self.mime));
    let pinned = self.pinned;
    notify(Change::Added { track_ref: track_ref.clone(), file: file_name(&self.audio), mime, bytes: self.written, pinned });
    if pinned {
      drop_cached(&track_ref);
    } else if admission == 0 {
      evict();
    }
    Ok(true)
  }

  fn commit_admitted(&self, admission: u64) -> std::io::Result<bool> {
    if admission != 0 && self.audio.parent().is_none_or(|dir| self.written > cache_room_in(dir, admission)) {
      return Ok(false);
    }
    if self.pinned {
      publish_pinned(&self.part, &self.audio, &self.mime_path, &self.mime)?;
    } else {
      fs::rename(&self.part, &self.audio)?;
    }
    Ok(true)
  }
}

impl Drop for Writer {
  fn drop(&mut self) {
    if !self.done {
      self.file = None;
      let _ = fs::remove_file(&self.part);
    }
  }
}

/// Взять трек «в работу» (HLS качается один раз); false — уже качается или уже в кэше.
pub fn claim(track_ref: &str) -> bool {
  if lookup(track_ref).is_some() {
    return false;
  }
  let mut g = BUSY.lock().unwrap();
  g.get_or_insert_with(HashSet::new).insert(track_ref.to_owned())
}

/// Копия в автокэше рядом со скачанным — лишняя.
fn drop_cached(track_ref: &str) {
  let Some(dir) = DIR.get() else { return };
  let (audio, mime) = paths(dir, track_ref);
  if fs::remove_file(&audio).is_ok() {
    notify(Change::Removed { file: file_name(&audio), pinned: false });
  }
  let _ = fs::remove_file(mime);
}

pub fn release(track_ref: &str) {
  if let Some(s) = BUSY.lock().unwrap().as_mut() {
    s.remove(track_ref);
  }
}

/// Файлы кэша: (путь, размер, время изменения).
fn entries(dir: &Path) -> Vec<(PathBuf, u64, SystemTime)> {
  try_entries(dir).unwrap_or_default()
}

// Неполный снимок каталога не даёт права удалять записи индекса.
fn try_entries(dir: &Path) -> std::io::Result<Vec<(PathBuf, u64, SystemTime)>> {
  let mut out = Vec::new();
  for entry in fs::read_dir(dir)? {
    let entry = entry?;
    let p = entry.path();
    if p.extension().is_some_and(|x| x == "audio") {
      let m = entry.metadata()?;
      if !m.is_file() || m.len() == 0 { continue; }
      out.push((p, m.len(), m.modified().unwrap_or(SystemTime::UNIX_EPOCH)));
    }
  }
  Ok(out)
}

fn cache_room_in(dir: &Path, limit: u64) -> u64 {
  entries(dir).into_iter().fold(limit, |room, (_, bytes, _)| room.saturating_sub(bytes))
}

/// Вытеснить давно не игравшие, пока кэш больше лимита.
pub fn evict() {
  let Some(dir) = DIR.get() else { return };
  evict_in(dir, LIMIT.load(Ordering::Relaxed));
}

pub fn evict_in(dir: &Path, limit: u64) {
  let mut list = entries(dir);
  let mut total: u64 = list.iter().map(|e| e.1).sum();
  list.sort_by_key(|e| e.2);
  for (p, len, _) in list {
    if total <= limit {
      break;
    }
    let _ = fs::remove_file(&p);
    let _ = fs::remove_file(p.with_extension("mime"));
    notify(Change::Removed { file: file_name(&p), pinned: false });
    total = total.saturating_sub(len);
  }
}

pub(crate) mod storage_map;

/// Удалить всё скачанное (с обложками).
pub fn clear_pinned() {
  let Some(dir) = PINNED.get() else { return };
  remove_files(dir);
  remove_files(&dir.join("covers"));
  notify(Change::Cleared { pinned: true });
}

fn remove_files(dir: &Path) {
  if let Ok(rd) = fs::read_dir(dir) {
    for e in rd.flatten().filter(|e| e.path().is_file()) {
      let _ = fs::remove_file(e.path());
    }
  }
}

/// Список кусков HLS для склейки: (init-кусок или None, куски, тип). MPEG-TS — None (не склеиваем).
pub fn hls_parts(playlist: &str, base: &url::Url) -> Option<(Option<String>, Vec<String>, &'static str)> {
  let mut init = None;
  let mut segs = Vec::new();
  for line in playlist.lines().map(str::trim) {
    // зашифрованные куски (AES-128) склейкой не сохранить — такой трек не кэшируем
    if line.starts_with("#EXT-X-KEY:") && !line.contains("METHOD=NONE") {
      return None;
    }
    if let Some(rest) = line.strip_prefix("#EXT-X-MAP:") {
      let uri = rest.split("URI=\"").nth(1)?.split('"').next()?;
      init = Some(base.join(uri).ok()?.to_string());
    } else if !line.is_empty() && !line.starts_with('#') {
      segs.push(base.join(line).ok()?.to_string());
    }
  }
  if segs.is_empty() {
    return None;
  }
  let first = segs[0].split('?').next().unwrap_or("").to_ascii_lowercase();
  let mime = if init.is_some() || first.ends_with(".m4s") || first.ends_with(".mp4") {
    "audio/mp4"
  } else if first.ends_with(".mp3") {
    "audio/mpeg"
  } else {
    return None;
  };
  Some((init, segs, mime))
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn storage_requires_readable_complete_files_and_respects_playback_order() {
    let root = crate::local::fixtures::temp_dir("track-storage");
    let dirs = ["saved", "cache", "recent", "blend"].map(|d| root.join(d));
    let status = || storage_kind(dirs.each_ref().map(Some), "sc:77");
    for dir in &dirs { fs::create_dir_all(dir).unwrap(); }
    let [saved, cache, recent, blend] = dirs.each_ref().map(|d| paths(d, "sc:77").0);
    fs::write(saved.with_extension("audio.part"), b"bytes").unwrap();
    fs::write(&saved, b"").unwrap();
    fs::create_dir(&cache).unwrap();
    assert_eq!(status(), "online");
    fs::write(&blend, b"b").unwrap();
    assert_eq!(status(), "prepared");
    fs::write(&recent, b"r").unwrap();
    assert_eq!(status(), "temporary");
    fs::remove_file(&recent).unwrap();
    fs::remove_dir(&cache).unwrap();
    fs::write(&cache, b"c").unwrap();
    assert_eq!(status(), "temporary");
    fs::write(&saved, b"s").unwrap();
    assert_eq!(status(), "downloaded");
    fs::remove_file(&saved).unwrap();
    #[cfg(unix)] {
      std::os::unix::fs::symlink(&cache, &saved).unwrap();
      assert_eq!(status(), "temporary");
    }
    fs::remove_dir_all(root).unwrap();
  }

  #[test]
  fn pinned_edition_cache_is_never_deferred_even_if_temporary_copy_exists() {
    let root = crate::local::fixtures::temp_dir("edition-storage");
    let saved = root.join("saved");
    let temporary = root.join("temporary");
    fs::create_dir_all(&saved).unwrap();
    fs::create_dir_all(&temporary).unwrap();
    let track: crate::providers::Track = serde_json::from_value(serde_json::json!({
      "ref":"ym:77", "title":"Song (Clean)", "artist":"Artist", "artists":[],
      "album":null, "duration_ms":180000, "cover_url":null, "url":null,
      "explicit":false, "available":true
    })).unwrap();
    let prefer = || crate::providers::yandex::defer_cached_edition(&track, false, false, false,
      readable_audio(&saved, &track.ref_));
    fs::write(paths(&temporary, &track.ref_).0, b"synthetic").unwrap();
    assert!(readable_audio(&temporary, &track.ref_));
    assert!(prefer());
    fs::write(paths(&saved, &track.ref_).0, b"synthetic").unwrap();
    assert!(!prefer());
    fs::remove_dir_all(root).unwrap();
  }

  #[test]
  fn missing_volume_is_not_an_empty_volume() {
    let dir = std::env::temp_dir().join(format!("sonar-volume-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    assert!(disk_files_in(&dir).unwrap().is_empty());
    fs::remove_dir(&dir).unwrap();
    assert!(disk_files_in(&dir).is_err());
  }

  #[test]
  fn ranges() {
    assert_eq!(parse_range(Some("bytes=0-"), 100), Some((0, 99)));
    assert_eq!(parse_range(Some("bytes=10-19"), 100), Some((10, 19)));
    assert_eq!(parse_range(Some("bytes=90-500"), 100), Some((90, 99)));
    assert_eq!(parse_range(Some("bytes=-10"), 100), Some((90, 99)));
    assert_eq!(parse_range(Some("bytes=-0"), 100), None);
    assert_eq!(parse_range(Some("bytes=200-"), 100), None);
    assert_eq!(parse_range(None, 100), None);
  }

  #[test]
  fn hls_parts_fmp4_mp3_ts() {
    let base = url::Url::parse("https://cf-hls.sndcdn.com/playlist/abc/").unwrap();
    let mp4 = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:10,\nseg1.m4s\n#EXTINF:10,\nseg2.m4s\n";
    let (init, segs, mime) = hls_parts(mp4, &base).unwrap();
    assert_eq!(init.as_deref(), Some("https://cf-hls.sndcdn.com/playlist/abc/init.mp4"));
    assert_eq!(segs.len(), 2);
    assert_eq!(mime, "audio/mp4");
    let mp3 = "#EXTM3U\n#EXTINF:10,\nhttps://x.sndcdn.com/a.mp3?x=1\n";
    assert_eq!(hls_parts(mp3, &base).unwrap().2, "audio/mpeg");
    assert!(hls_parts("#EXTM3U\n#EXTINF:10,\nseg.ts\n", &base).is_none());
  }

  #[test]
  fn hls_parts_skips_encrypted() {
    let base = url::Url::parse("https://cf-hls-media.sndcdn.com/x/").unwrap();
    let aes = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.pub\"\n#EXTINF:5,\nseg1.mp3\n";
    assert!(hls_parts(aes, &base).is_none());
    let plain = "#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:5,\nseg1.mp3\n";
    assert_eq!(hls_parts(plain, &base).unwrap().2, "audio/mpeg");
  }

  #[test]
  fn restart_on_each_side_of_audio_rename() {
    const CHILD: &str = "SONAR_TEST_RENAME_CHILD";
    if let Some(dir) = std::env::var_os(CHILD) {
      let dir = PathBuf::from(dir);
      let mut w = Writer::open(&dir, true, "sc:42", "audio/mpeg", Some(4)).unwrap();
      w.write(b"data");
      w.file.take().unwrap().sync_all().unwrap();
      if std::env::var_os("SONAR_TEST_AFTER_RENAME").is_some() {
        assert!(w.commit_admitted(0).unwrap());
      }
      // Не вызывать Drop. Никаких событий индекса до повторного запуска.
      std::process::exit(72)
    }
    for after in [false, true] {
      let dir = crate::local::fixtures::temp_dir("rename-boundary");
      let old = paths(&dir, "sc:previous").0;
      fs::write(&old, b"previous").unwrap();
      let mut child = std::process::Command::new(std::env::current_exe().unwrap());
      child.args(["--exact", std::thread::current().name().unwrap()]).env(CHILD, &dir);
      child.env_remove("SONAR_TEST_AFTER_RENAME");
      if after { child.env("SONAR_TEST_AFTER_RENAME", "1"); }
      assert_eq!(child.status().unwrap().code(), Some(72));
      prepare(&dir);
      assert_eq!(fs::read(&old).unwrap(), b"previous");
      let next = found(&dir, "sc:42");
      assert_eq!(next.is_some(), after);
      if let Some((path, _, len)) = next {
        assert_eq!(len, 4);
        assert_eq!(fs::read(path).unwrap(), b"data");
      }
      assert_eq!(disk_files_in(&dir).unwrap().len(), 1 + usize::from(after));
      assert!(!fs::read_dir(&dir).unwrap().flatten().any(|e| e.path().extension().is_some_and(|x| x == "part")));
      fs::remove_dir_all(dir).unwrap();
    }
  }

  // Для отдельного маленького тестового тома. Верхняя граница записи — 32 МБ.
  #[test]
  #[ignore = "требует отдельного тома с менее чем 32 МБ свободного места"]
  fn full_test_volume_never_publishes_a_partial_track() {
    let dir = PathBuf::from(std::env::var_os("SONAR_LIMITED_TEST_VOLUME").unwrap())
      .join(format!("sonar-write-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let old = paths(&dir, "sc:previous").0;
    fs::write(&old, b"previous").unwrap();
    let mut w = Writer::open(&dir, true, "sc:42", "audio/mpeg", None).unwrap();
    w.temp = true;
    let block = vec![0x55; 262144];
    let mut full = false;
    for _ in 0..128 {
      w.write(&block);
      if w.file.is_none() {
        full = std::io::Error::last_os_error().kind() == std::io::ErrorKind::StorageFull;
        break;
      }
    }
    let done = w.finish();
    assert!(full && !done);
    assert_eq!(fs::read(old).unwrap(), b"previous");
    assert!(found(&dir, "sc:42").is_none());
    assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
    fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn incomplete_parts_and_rename_errors_never_replace_audio() {
    let dir = std::env::temp_dir().join(format!("sonar-pinned-{}-{}", std::process::id(),
      SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()));
    fs::create_dir(&dir).unwrap();
    let make = |r| {
      let mut w = Writer::open(&dir, true, r, "audio/mpeg", Some(4)).unwrap();
      w.temp = true; // не отправлять события глобальному индексу
      w.write(b"data");
      w
    };
    let cancelled = make("sc:abort");
    let part = cancelled.part.clone();
    drop(cancelled);
    assert!(!part.exists() && found(&dir, "sc:abort").is_none());

    let mut failed = make("sc:disk");
    let part = failed.part.clone();
    // Отклонённая запись при уже созданной части, без заполнения реального диска.
    failed.file = Some(File::open(&part).unwrap());
    failed.expect = None;
    failed.write(b"more");
    assert!(!failed.finish() && !part.exists());

    let typed = make("sc:typed");
    let part = typed.part.clone();
    let mime_path = typed.mime_path.clone();
    fs::create_dir(&mime_path).unwrap();
    assert!(typed.finish_checked().is_err());
    assert!(!part.exists() && found(&dir, "sc:typed").is_none());
    fs::remove_dir(&mime_path).unwrap();

    let blocked = make("sc:blocked");
    let part = blocked.part.clone();
    fs::create_dir(&blocked.audio).unwrap();
    assert!(!blocked.finish() && !part.exists());
    assert!(found(&dir, "sc:blocked").is_none());

    let truncated = make("sc:short");
    truncated.file.as_ref().unwrap().set_len(2).unwrap();
    assert!(!truncated.finish() && found(&dir,"sc:short").is_none());

    let interrupted = make("sc:lost");
    let orphan = interrupted.part.clone();
    drop(interrupted);
    fs::write(&orphan, b"partial").unwrap();
    prepare(&dir);
    assert!(!orphan.exists() && found(&dir, "sc:lost").is_none());
    let racing = make("sc:old");
    let old = racing.audio.clone();
    fs::write(&old,b"previous").unwrap();
    assert!(!racing.finish());
    assert_eq!(fs::read(&old).unwrap(),b"previous");
    assert_eq!(entries(&dir).len(), 1);
    fs::remove_dir_all(&dir).unwrap();
  }

  #[test]
  fn writer_finish_and_evict() {
    let dir = std::env::temp_dir().join(format!("sonar-tc-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    // ручная запись без глобальных настроек: проверяем вытеснение по времени
    for (i, name) in ["a", "b", "c"].iter().enumerate() {
      let p = dir.join(format!("{name}.audio"));
      fs::write(&p, vec![0u8; 100]).unwrap();
      let t = SystemTime::UNIX_EPOCH + std::time::Duration::from_secs(1_000 + i as u64);
      File::options().write(true).open(&p).unwrap().set_modified(t).unwrap();
    }
    evict_in(&dir, 200);
    assert!(!dir.join("a.audio").exists(), "самый старый вытеснен");
    assert!(dir.join("b.audio").exists() && dir.join("c.audio").exists());
    let _ = fs::remove_dir_all(&dir);
    assert_eq!(key("sc:12/3"), "sc_12_3");
  }

  #[test]
  fn temporary_admission_limits_new_cache_without_touching_old_files() {
    let dir = std::env::temp_dir().join(format!("sonar-cache-admission-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let old = dir.join("old.audio");
    fs::write(&old, b"old!").unwrap();
    let new = dir.join("sc_1.audio");
    let mut w = Writer::open(&dir, false, "sc:1", "audio/mpeg", Some(3)).unwrap();
    w.write(b"new");
    drop(w.file.take());
    // Start with 4 bytes, already above the temporary quota of 2. Reject a newly finished stream.
    assert!(!w.commit_admitted(2).unwrap());
    assert!(!new.exists());
    assert_eq!(fs::read(&old).unwrap(), b"old!");
    // Exact remaining space is valid; a second concurrent completion sees the first file.
    assert!(w.commit_admitted(7).unwrap());
    assert_eq!(cache_room_in(&dir, 7), 0);
    let mut another = Writer::open(&dir, false, "sc:2", "audio/mpeg", Some(1)).unwrap();
    another.write(b"x");
    drop(another.file.take());
    assert!(!another.commit_admitted(7).unwrap());
    // Removing the temporary restriction permits the next write, still without deleting data.
    assert!(another.commit_admitted(0).unwrap());
    assert_eq!(fs::read(old).unwrap(), b"old!");
    assert_eq!(fs::read(new).unwrap(), b"new");
    fs::remove_dir_all(&dir).unwrap();
  }

  /// Папка сведения — один раз на процесс (OnceLock), поэтому все проверки — в одном тесте.
  #[test]
  fn blend_temp_files() {
    let dir = std::env::temp_dir().join(format!("sonar-blend-test-{}", std::process::id()));
    let _ = fs::create_dir_all(&dir);
    fs::write(dir.join("old.audio"), b"x").unwrap();
    set_blend_dir(dir.clone());
    assert!(!dir.join("old.audio").exists(), "остатки прошлого запуска удалены");

    let mut w = Writer::blend("sc:1", "audio/mpeg", None).unwrap();
    w.write(b"abc");
    assert!(w.finish());
    let (path, mime, len) = blend_lookup("sc:1").unwrap();
    assert_eq!((mime.as_str(), len), ("audio/mpeg", 3));
    assert!(path.starts_with(&dir));
    blend_drop("sc:1");
    assert!(blend_lookup("sc:1").is_none());

    assert!(Writer::blend("sc:2", "audio/mpeg", Some(100)).unwrap().capped(10).is_none(), "заявлен больше предела");
    let mut w = Writer::blend("sc:2", "audio/mpeg", None).unwrap().capped(4).unwrap();
    w.write(b"abc");
    assert!(!w.over_cap());
    w.write(b"de");
    assert!(w.over_cap());
    assert!(!w.finish());
    assert!(blend_lookup("sc:2").is_none());
    assert_eq!(fs::read_dir(&dir).unwrap().count(), 0, "недописанный .part удалён");
    let _ = fs::remove_dir_all(&dir);
  }
}
