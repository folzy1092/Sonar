//! «Скачать» (`docs/OFFLINE.md` §8.1–8.2): очередь скачивания на ПК. Трек ложится в `<кэш>/pinned`
//! (`track_cache`), не вытесняется и играет в офлайне; к нему — обложка (`stream::pin_cover`) и текст
//! (`lyrics_cache`, чистка его не трогает). Качает по `PARALLEL` штук; пауза, офлайн-режим и отмена обрывают
//! начатое, и оно встаёт в начало очереди. Очередь живёт до закрытия Sonar.
pub mod travel;
#[cfg(test)]
mod trial14;
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};

use crate::commands::Db;
use crate::providers::Track;
use crate::services::Core;
use crate::stream::FetchErr;
use crate::track_cache;

/// Событие для интерфейса: состояние очереди (`Snapshot`).
pub const EVENT: &str = "downloads-changed";
/// Сколько треков качается одновременно.
const PARALLEL: usize = 2;

type Res<T> = Result<T, String>;

/// Состояние трека в очереди. Скачанный из очереди уходит — его видно по `offline_tracks`.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
pub enum Job {
  Queued,
  Active,
  Failed { error: String },
  /// MPEG-TS или зашифрованный HLS — такой поток не сохранить.
  Unsupported,
}

/// Чем закончилась загрузка трека.
#[derive(Debug, PartialEq)]
enum Outcome {
  Done,
  /// Оборвали паузой, офлайном или отменой.
  Stopped,
  Unsupported,
  Failed(String),
}

/// Очередь без Tauri — чтобы гонять тестами.
#[derive(Default)]
struct Queue {
  order: VecDeque<String>,
  jobs: HashMap<String, (Track, Job)>,
  /// Отменённая передача удерживает ref до выхода своего worker.
  active: HashSet<String>,
  limited: bool,
  buffering: bool,
  /// При нехватке места не запрашиваем оставшиеся потоки этой пачки до повтора.
  space_blockers: HashSet<String>,
  next_ref: Option<String>,
  paused: bool,
  /// Скачано в текущей пачке (обнуляется, когда очередь опустела и пришла новая пачка).
  done: u64,
}

/// Что видит интерфейс.
#[derive(Clone, Debug, Serialize)]
pub struct Snapshot {
  paused: bool,
  waiting_space: bool,
  done: u64,
  /// Ещё в работе: в очереди и качается.
  left: u64,
  jobs: HashMap<String, Job>,
}

impl Queue {
  fn busy(&self) -> bool {
    self.jobs.values().any(|(_, j)| matches!(j, Job::Queued | Job::Active))
  }

  /// Поставить в очередь. Уже стоящее и качающееся — мимо; упавшее — заново. Возвращает, сколько добавлено.
  fn add(&mut self, tracks: Vec<Track>) -> usize {
    let fresh = !self.busy();
    if fresh {
      self.done = 0;
    }
    let mut n = 0;
    for t in tracks {
      if matches!(self.jobs.get(&t.ref_), Some((_, Job::Queued | Job::Active))) {
        continue;
      }
      self.space_blockers.remove(&t.ref_);
      self.order.push_back(t.ref_.clone());
      self.jobs.insert(t.ref_.clone(), (t, Job::Queued));
      n += 1;
    }
    // Старые ошибки видны для повтора, но не ставят новую пачку на паузу.
    if n > 0 && fresh { self.space_blockers.clear(); }
    n
  }

  /// Следующий трек в работу, если есть место и не пауза.
  fn take(&mut self, offline: bool) -> Option<Track> {
    let slots = if self.limited { 1 } else { PARALLEL };
    if self.paused || self.buffering || !self.space_blockers.is_empty() || offline || self.active.len() >= slots {
      return None;
    }
    // Только внутри уже подтверждённого набора. При отмене не добавляем трек обратно.
    if let Some(next) = self.next_ref.as_ref().filter(|r| matches!(self.jobs.get(*r), Some((_, Job::Queued)))) {
      if let Some(index) = self.order.iter().position(|r| r == next) {
        if let Some(r) = self.order.remove(index) { self.order.push_front(r); }
      }
    }
    while let Some(index) = self.order.iter().position(|r| !self.active.contains(r)) {
      let r = self.order.remove(index)?;
      if let Some((t, job @ Job::Queued)) = self.jobs.get_mut(&r) {
        *job = Job::Active;
        self.active.insert(r);
        return Some(t.clone());
      }
    }
    None
  }

  /// Продолжать ли качать трек: его не отменили, не пауза.
  fn keeps(&self, track_ref: &str) -> bool {
    !self.paused && !self.buffering && matches!(self.jobs.get(track_ref), Some((_, Job::Active)))
  }

  fn finish(&mut self, track_ref: &str, outcome: Outcome) {
    if !self.active.remove(track_ref) { return; }
    // отменили, пока качалось, — строки уже нет (или трек поставили заново, тогда он ждёт своей очереди)
    let Some((_, job)) = self.jobs.get_mut(track_ref) else { return };
    if *job != Job::Active {
      return;
    }
    match outcome {
      Outcome::Done => {
        self.jobs.remove(track_ref);
        self.done += 1;
      }
      Outcome::Stopped => {
        *job = Job::Queued;
        self.order.push_front(track_ref.to_owned());
      }
      Outcome::Unsupported => *job = Job::Unsupported,
      Outcome::Failed(e) => {
        if e == "no_space" { self.space_blockers.insert(track_ref.to_owned()); }
        *job = Job::Failed { error: e };
      }
    }
  }

  /// Упавшие — снова в очередь (нескачиваемые — нет: повтор ничего не даст).
  fn retry(&mut self) {
    self.space_blockers.clear();
    for (r, (_, job)) in self.jobs.iter_mut() {
      if matches!(job, Job::Failed { .. }) {
        *job = Job::Queued;
        self.order.push_back(r.clone());
      }
    }
  }

  fn cancel(&mut self, refs: &[String]) {
    for r in refs {
      self.jobs.remove(r);
      self.space_blockers.remove(r);
    }
    let jobs = &self.jobs;
    self.order.retain(|r| jobs.contains_key(r));
  }

  fn snapshot(&self) -> Snapshot {
    Snapshot {
      paused: self.paused,
      waiting_space: !self.space_blockers.is_empty(),
      done: self.done,
      left: self.jobs.values().filter(|(_, j)| matches!(j, Job::Queued | Job::Active)).count() as u64,
      jobs: self.jobs.iter().map(|(r, (_, j))| (r.clone(), j.clone())).collect(),
    }
  }
}

static QUEUE: LazyLock<Mutex<Queue>> = LazyLock::new(|| Mutex::new(Queue::default()));

fn queue() -> MutexGuard<'static, Queue> {
  QUEUE.lock().unwrap_or_else(|e| e.into_inner())
}

fn emit(app: &AppHandle) {
  let snap = queue().snapshot();
  if let Err(e) = app.emit(EVENT, snap) {
    log::warn!("скачивание: событие не ушло — {e}");
  }
}

/// Занять свободные места очереди. Зовётся после любого изменения и при выходе из офлайна.
pub fn pump(app: &AppHandle) {
  let started: Vec<Track> = {
    let mut q = queue();
    let offline = crate::offline::is_on();
    std::iter::from_fn(|| q.take(offline)).collect()
  };
  for t in started {
    tauri::async_runtime::spawn(run(app.clone(), t));
  }
  emit(app);
}

async fn run(app: AppHandle, track: Track) {
  let core = app.state::<Arc<Core>>().inner().clone();
  let outcome = download(&app, &core, &track).await;
  if let Outcome::Failed(e) = &outcome {
    log::warn!("скачивание: {} — {e}", track.ref_);
  }
  queue().finish(&track.ref_, outcome);
  pump(&app);
}

async fn save_audio(r: &str, fetch: impl std::future::Future<Output = Result<(), FetchErr>>) -> Outcome {
  if track_cache::is_pinned(r) { return Outcome::Done }
  let result = match track_cache::pin(r) {
    Ok(true) => Ok(()),
    Ok(false) => fetch.await,
    Err(e) => Err(crate::stream::disk_error(e)),
  };
  match result {
    Ok(()) => Outcome::Done,
    Err(FetchErr::Stopped) => Outcome::Stopped,
    Err(FetchErr::Unsupported) => Outcome::Unsupported,
    // Офлайн включили посреди куска — очередь продолжит сама.
    Err(FetchErr::Failed(_)) if crate::offline::is_on() => Outcome::Stopped,
    Err(FetchErr::Failed(e)) => Outcome::Failed(e),
  }
}

pub(crate) fn index_failure(error: anyhow::Error) -> String {
  if error.downcast_ref::<rusqlite::Error>().and_then(|e| e.sqlite_error_code()) == Some(rusqlite::ErrorCode::DiskFull) {
    "no_space".into()
  } else {
    err(error)
  }
}

// Порядок операций тот же, что при очистке. Сначала блокировка БД, затем проверка актуального файла.
fn confirm_audio(store: &crate::store::Store, r: &str) -> Res<()> {
  let (_, mime, bytes) = track_cache::pinned_dir().and_then(|dir| track_cache::pinned_in(dir, r))
    .ok_or("файл не записался")?;
  let file = format!("{}.audio", track_cache::key(r));
  store.confirm_pinned(r, &file, &mime, bytes).map_err(index_failure)
}

/// Пакет на трек: аудио (из автокэша, если там уже лежит), потом обложка и текст — они не обязательны.
async fn download(app: &AppHandle, core: &Core, track: &Track) -> Outcome {
  let r = track.ref_.as_str();
  let stop = || crate::offline::is_on() || !queue().keeps(r);
  let audio = save_audio(r, crate::stream::fetch_track(core, r, true, &stop)).await;
  if audio != Outcome::Done { return audio; }
  if !queue().keeps(r) {
    return Outcome::Stopped;
  }
  {
    let db = app.state::<Db>();
    let store = db.0.lock().unwrap();
    if let Err(reason) = confirm_audio(&store, r) {
      return Outcome::Failed(reason);
    }
  }
  // Событие фоновой записи уже могло уйти после ошибки. При повторе аудио не перезаписываем.
  if let Err(e) = app.emit(crate::offline_index::EVENT, ()) {
    log::warn!("скачивание: событие индекса не ушло — {e}");
  }
  if let Some(url) = &track.cover_url {
    if let Err(e) = crate::stream::pin_cover(core, url).await {
      log::info!("скачивание: обложка {r} — {e}");
    }
  }
  if let Err(e) = pin_lyrics(app, core, track).await {
    log::info!("скачивание: текст {r} — {e}");
  }
  // без сети обложка и текст могли не прийти — повтор после офлайна доберёт их, аудио уже на месте
  if crate::offline::is_on() {
    return Outcome::Stopped;
  }
  Outcome::Done
}

/// Текст в кэш, если его там нет. «Текста нет» тоже запоминается — в офлайне не будет вечного поиска.
async fn pin_lyrics(app: &AppHandle, core: &Core, track: &Track) -> anyhow::Result<()> {
  let db = app.state::<Db>();
  let job = {
    let store = db.0.lock().unwrap();
    if crate::offline::is_on() || store.lyrics_cached(&track.ref_)?.is_some() {
      return Ok(());
    }
    let Some(job) = crate::lyrics::cache::begin(&store, &track.ref_, false) else { return Ok(()) };
    job
  };
  let found = crate::lyrics::fetch_track(&core.http(), track, false).await?;
  if !crate::offline::is_on() {
    let (snapshot, changed) = crate::lyrics::cache::finish(&db.0.lock().unwrap(), &track.ref_, &job, found, true)?;
    if changed {
      crate::commands::emit_lyrics_snapshot(app, &track.ref_, &snapshot);
    }
  }
  Ok(())
}

fn err(e: impl std::fmt::Display) -> String {
  e.to_string()
}

/// «Скачать»: трек, плейлист, Любимые, альбом. Локальные и уже скачанные — мимо. Возвращает, сколько встало в очередь.
#[tauri::command]
pub fn download_tracks(app: AppHandle, db: State<'_, Db>, tracks: Vec<Track>) -> Res<usize> {
  let tracks = {
    let mut store = db.0.lock().unwrap();
    let indexed: HashSet<_> = store.offline_pinned_refs().map_err(index_failure)?.into_iter().collect();
    let pending: Vec<_> = tracks.into_iter().filter(|t| !crate::local::is_local_ref(&t.ref_) &&
      (!indexed.contains(&t.ref_) || !track_cache::is_pinned(&t.ref_))).collect();
    store.upsert_tracks(&pending).map_err(index_failure)?;
    pending
  };
  let n = queue().add(tracks);
  pump(&app);
  Ok(n)
}

#[tauri::command]
pub fn downloads_schedule(app: AppHandle, limited: bool, next_ref: Option<String>, buffering: bool) {
  let wake = {
    let mut q = queue();
    let wake = ((q.limited && !limited) || q.buffering) && !buffering && !q.order.is_empty();
    q.buffering = buffering;
    q.limited = limited;
    q.next_ref = next_ref;
    wake
  };
  if wake { pump(&app) }
}

#[tauri::command]
pub fn downloads_state() -> Snapshot {
  queue().snapshot()
}

/// Скачанные треки (ref).
#[tauri::command]
pub fn downloaded_refs(db: State<'_, Db>) -> Res<Vec<String>> {
  db.0.lock().unwrap().offline_pinned_refs().map_err(err)
}

#[tauri::command]
pub fn downloads_pause(app: AppHandle, paused: bool) {
  queue().paused = paused;
  pump(&app);
}

#[tauri::command]
pub fn downloads_retry(app: AppHandle) {
  queue().retry();
  pump(&app);
}

/// Убрать из очереди (качающиеся обрываются).
#[tauri::command]
pub fn downloads_cancel(app: AppHandle, refs: Vec<String>) {
  queue().cancel(&refs);
  pump(&app);
}

/// Удалить из скачанного (и из очереди).
#[tauri::command]
pub fn downloads_remove(app: AppHandle, refs: Vec<String>) {
  queue().cancel(&refs);
  for r in &refs {
    track_cache::unpin(r);
  }
  pump(&app);
}

/// «Удалить все»: очередь и всё скачанное с обложками. Тексты остаются обычным кэшем.
#[tauri::command]
pub fn downloads_clear(app: AppHandle) {
  {
    let mut q = queue();
    let all: Vec<String> = q.jobs.keys().cloned().collect();
    q.cancel(&all);
  }
  track_cache::clear_pinned();
  pump(&app);
}

/// «Показать в папке».
#[tauri::command]
pub fn downloads_reveal() -> Res<()> {
  let dir = track_cache::pinned_dir().ok_or("папки скачанного нет")?;
  #[cfg(windows)]
  std::process::Command::new("explorer").arg(dir).spawn().map_err(err)?;
  #[cfg(target_os = "macos")]
  {
    std::fs::create_dir_all(dir).map_err(err)?;
    crate::macos::system::open(dir.as_os_str(), false).map_err(err)?;
  }
  #[cfg(not(any(windows, target_os = "macos")))]
  return Err("Finder".into());
  Ok(())
}

/// Свободное место на диске со скачанным, байт. Не узнали — `None` (окно пачки покажет без него).
#[tauri::command]
pub fn disk_free() -> Option<u64> {
  free_bytes(track_cache::pinned_dir()?)
}

#[cfg(windows)]
fn free_bytes(dir: &std::path::Path) -> Option<u64> {
  use std::os::windows::ffi::OsStrExt;
  use windows::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
  use windows::core::PCWSTR;
  let wide: Vec<u16> = dir.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
  let mut free = 0u64;
  // SAFETY: строка с нулём на конце живёт до конца вызова, `free` — локальная переменная
  unsafe { GetDiskFreeSpaceExW(PCWSTR(wide.as_ptr()), Some(&raw mut free), None, None) }.ok()?;
  Some(free)
}

#[cfg(target_os = "macos")]
use crate::macos::system::free_bytes;

#[cfg(not(any(windows, target_os = "macos")))]
fn free_bytes(_dir: &std::path::Path) -> Option<u64> {
  None
}

#[cfg(test)]
mod tests {
  use super::*;

  pub(super) fn tr(r: &str) -> Track {
    Track {
      ref_: r.into(),
      title: r.into(),
      artist: "a".into(),
      artists: vec![],
      album: None,
      duration_ms: 1000,
      cover_url: None,
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    }
  }

  fn take_all(q: &mut Queue) -> Vec<String> {
    std::iter::from_fn(|| q.take(false)).map(|t| t.ref_).collect()
  }

  #[test]
  fn buffering_returns_slots_without_releasing_manual_pause() {
    let mut q = Queue::default();
    q.add(vec![tr("a"), tr("b"), tr("c")]);
    assert_eq!(take_all(&mut q), ["a", "b"]);
    q.buffering = true;
    for name in ["a", "b"] {
      assert!(!q.keeps(name));
      q.finish(name, Outcome::Stopped);
    }
    assert!(q.take(false).is_none());
    q.paused = true;
    q.buffering = false;
    q.limited = true;
    q.next_ref = Some("c".into());
    assert!(q.take(false).is_none());
    q.paused = false;
    assert_eq!(take_all(&mut q), ["c"]);
    q.finish("c", Outcome::Done);
    q.limited = false;
    assert_eq!(take_all(&mut q), ["b", "a"]);
  }

  #[test]
  fn limited_downloads_only_prioritize_pending_tracks() {
    let mut q = Queue { limited: true, next_ref: Some("c".into()), ..Queue::default() };
    q.add(vec![tr("a"),tr("b"),tr("c"),tr("d")]);
    assert_eq!(take_all(&mut q), ["c"]);
    q.next_ref = Some("e".into());
    q.finish("c", Outcome::Done);
    assert_eq!(take_all(&mut q), ["a"]);
    q.limited = false;
    q.next_ref = Some("d".into());
    q.cancel(&["d".into()]);
    assert_eq!(take_all(&mut q), ["b"]);
    assert!(!q.jobs.contains_key("e"));
    assert_eq!(q.active.len(), 2);
    q.limited = true;
    q.add(vec![tr("f")]);
    q.finish("a", Outcome::Done);
    assert!(q.take(false).is_none());
    q.finish("b", Outcome::Done);
    assert_eq!(take_all(&mut q), ["f"]);
  }

  #[test]
  fn runs_two_at_a_time_in_order() {
    let mut q = Queue::default();
    assert_eq!(q.add(vec![tr("a"), tr("b"), tr("c"), tr("a")]), 3);
    assert_eq!(take_all(&mut q), ["a", "b"]);
    q.finish("a", Outcome::Done);
    assert_eq!(take_all(&mut q), ["c"]);
    assert_eq!(q.snapshot().done, 1);
    assert_eq!(q.snapshot().left, 2);
  }

  #[test]
  fn pause_and_offline_hold_the_queue() {
    let mut q = Queue::default();
    q.add(vec![tr("a")]);
    assert!(q.take(true).is_none());
    q.paused = true;
    assert!(q.take(false).is_none());
    q.paused = false;
    assert_eq!(take_all(&mut q), ["a"]);
  }

  #[test]
  fn stopped_track_goes_back_to_the_front() {
    let mut q = Queue::default();
    q.add(vec![tr("a"), tr("b"), tr("c")]);
    take_all(&mut q);
    q.paused = true;
    assert!(!q.keeps("a"));
    q.finish("a", Outcome::Stopped);
    q.paused = false;
    assert_eq!(take_all(&mut q), ["a"]);
  }

  #[test]
  fn failed_is_retried_unsupported_is_not() {
    let mut q = Queue::default();
    q.add(vec![tr("a"), tr("b")]);
    take_all(&mut q);
    q.finish("a", Outcome::Failed("сеть".into()));
    q.finish("b", Outcome::Unsupported);
    assert_eq!(q.snapshot().left, 0);
    q.retry();
    assert_eq!(take_all(&mut q), ["a"]);
    assert_eq!(q.snapshot().jobs.get("b"), Some(&Job::Unsupported));
  }

  #[test]
  fn no_space_holds_only_pending_work_and_preserves_manual_pause() {
    let mut q = Queue::default();
    q.add(vec![tr("a"), tr("b"), tr("c"), tr("d")]);
    assert_eq!(take_all(&mut q), ["a", "b"]);
    q.finish("a", Outcome::Failed("no_space".into()));
    assert!(q.keeps("b") && q.take(false).is_none());
    q.finish("b", Outcome::Done);
    assert_eq!((q.snapshot().done, q.snapshot().left), (1, 2));
    assert!(q.take(false).is_none());
    q.paused = true;
    q.retry();
    assert!(q.take(false).is_none());
    q.paused = false;
    assert_eq!(take_all(&mut q), ["c", "d"]);
    q.finish("c", Outcome::Failed("no_space".into()));
    q.finish("d", Outcome::Done);
    q.cancel(&["c".into()]);
    assert_eq!(take_all(&mut q), ["a"]);
    q.finish("a", Outcome::Failed("no_space".into()));
    q.add(vec![tr("new")]);
    assert_eq!(take_all(&mut q), ["new"]);
  }

  #[test]
  fn earlier_no_space_never_blocks_the_next_batch_after_a_single_retry_or_cancel() {
    for retry in [false, true] {
      let mut q = Queue::default();
      q.add(vec![tr("old")]);
      assert_eq!(take_all(&mut q), ["old"]);
      q.finish("old", Outcome::Failed("no_space".into()));
      assert!(q.snapshot().waiting_space);
      q.add(vec![tr("b"), tr("c"), tr("d")]);
      assert!(!q.snapshot().waiting_space);
      assert_eq!(take_all(&mut q), ["b", "c"]);
      q.finish("b", Outcome::Failed("no_space".into()));
      q.finish("c", Outcome::Done);
      assert!(q.snapshot().waiting_space && q.take(false).is_none());
      if retry { q.add(vec![tr("b")]); } else { q.cancel(&["b".into()]); }
      assert!(!q.snapshot().waiting_space);
      assert!(matches!(q.snapshot().jobs["old"], Job::Failed { .. }));
      assert_eq!(q.take(false).unwrap().ref_, "d");
    }
  }

  #[test]
  fn cancelled_worker_cannot_finish_a_later_order_for_the_same_file() {
    let mut q = Queue::default();
    q.add(vec![tr("a")]);
    assert_eq!(take_all(&mut q), ["a"]);
    q.cancel(&["a".into()]);
    q.add(vec![tr("a"), tr("b")]);
    assert!(!q.keeps("a"));
    assert_eq!(take_all(&mut q), ["b"]);
    q.finish("a", Outcome::Failed("no_space".into()));
    assert!(!q.snapshot().waiting_space);
    assert_eq!(take_all(&mut q), ["a"]);
    assert!(q.keeps("a"));
    q.finish("b", Outcome::Done);
    q.finish("a", Outcome::Done);
    assert_eq!(q.snapshot().done, 2);
  }

  #[test]
  fn cancel_stops_active_and_drops_queued() {
    let mut q = Queue::default();
    q.add(vec![tr("a"), tr("b"), tr("c")]);
    take_all(&mut q);
    q.cancel(&["a".into(), "c".into()]);
    assert!(!q.keeps("a"));
    q.finish("a", Outcome::Done);
    assert_eq!(q.snapshot().done, 0);
    assert!(take_all(&mut q).is_empty());
    assert_eq!(q.snapshot().left, 1);
  }

  #[test]
  fn new_batch_after_idle_resets_progress() {
    let mut q = Queue::default();
    q.add(vec![tr("a")]);
    take_all(&mut q);
    q.finish("a", Outcome::Done);
    q.add(vec![tr("b")]);
    assert_eq!(q.snapshot().done, 0);
  }
}
