//! Перенос только локальных файлов. Источник даёт событие Проводника или индекс Sonar,
//! папку назначения — системный диалог. Между просмотром и подтверждением в UI уходит
//! номер операции и список имён, а не произвольные пути для последующей записи.
use super::{Index, is_audio, local_ref};
use crate::{providers::Track, services::Core, settings_profile::PROFILE_REVIEWS};
use serde::Serialize;
use std::{
  collections::{HashMap, HashSet, VecDeque},
  fs::{self, File, Metadata, OpenOptions},
  io::{Read, Write},
  path::{Path, PathBuf},
  sync::{Arc, Mutex},
  time::{Duration, Instant, SystemTime},
};
use tauri::{AppHandle, DragDropEvent, Emitter, Manager, WindowEvent};

const MAX_FILES: usize = 256;
const MAX_ENTRIES: usize = 8192;
const MAX_DEPTH: usize = 16;
const MAX_WAIT: Duration = Duration::from_secs(300);
const SCAN_TIME: Duration = Duration::from_secs(5);
type Res<T> = Result<T, ()>;

#[derive(Clone)]
pub(super) struct Source {
  path: PathBuf,
  len: u64,
  modified: SystemTime,
}

fn regular(path: &Path) -> Option<Metadata> {
  let meta = path.symlink_metadata().ok()?;
  if meta.is_symlink() { return None; }
  #[cfg(windows)]
  {
    use std::os::windows::fs::MetadataExt;
    // Стыки каталогов, облачные заглушки и ссылки в чужие каталоги не раскрываем.
    if meta.file_attributes() & (0x400 | 0x1000) != 0 { return None; }
  }
  Some(meta)
}

fn safe(path: &Path) -> bool {
  if !path.is_absolute() || path.to_str().is_none() { return false; }
  #[cfg(windows)]
  if !matches!(path.components().next(), Some(std::path::Component::Prefix(p))
    if matches!(p.kind(), std::path::Prefix::Disk(_) | std::path::Prefix::VerbatimDisk(_))) { return false; }
  path.ancestors().all(|p| regular(p).is_some())
}

impl Source {
  fn from(path: PathBuf, meta: &Metadata) -> Option<Self> {
    if !meta.is_file() || !is_audio(&path) || path.to_str().is_none() { return None; }
    // Читаем ограниченный заголовок. Полный разбор тегов и обложек папки здесь не нужен.
    let mut head = [0u8; 128];
    let n = File::open(&path).ok()?.read(&mut head).ok()?;
    let data = &head[..n];
    use lofty::file::FileType;
    if !matches!(FileType::from_buffer(data), Some(FileType::Mpeg | FileType::Flac | FileType::Mp4 |
        FileType::Vorbis | FileType::Opus | FileType::Wav | FileType::Aac)) &&
        !(data.len() >= 10 && data.starts_with(b"ID3") && path.extension()?.eq_ignore_ascii_case("mp3")) { return None; }
    Some(Self { path, len: meta.len(), modified: meta.modified().ok()? })
  }

  pub(super) fn unchanged(&self) -> Option<PathBuf> {
    let meta = regular(&self.path)?;
    (meta.is_file() && meta.len() == self.len && meta.modified().ok()? == self.modified && safe(&self.path))
      .then(|| self.path.clone())
  }

  fn track(&self) -> Track {
    let (artist, title) = super::tags::from_stem(&self.path);
    Track {
      ref_: local_ref(&self.path), title, artist, artists: vec![], album: None,
      duration_ms: 0, cover_url: None, url: None, explicit: false, available: true, plays: None, tags: None, release_year: None,
    }
  }
}

#[derive(Default)]
struct Batch {
  files: Vec<Source>,
  skipped: usize,
  truncated: bool,
}

fn scan(paths: Vec<PathBuf>, active: impl Fn() -> bool) -> Res<Batch> {
  let start = Instant::now();
  let mut batch = Batch::default();
  let mut seen = HashSet::new();
  let mut todo: VecDeque<_> = paths.into_iter().map(|p| (p, 0)).collect();
  let mut budget = MAX_ENTRIES.saturating_sub(todo.len());
  while let Some((path, depth)) = todo.pop_front() {
    if !active() { return Err(()); }
    if batch.files.len() == MAX_FILES || start.elapsed() >= SCAN_TIME {
      batch.truncated = true;
      break;
    }
    if (depth == 0 && !safe(&path)) || !seen.insert(path.clone()) { batch.skipped += 1; continue; }
    let Some(meta) = regular(&path) else { batch.skipped += 1; continue };
    if meta.is_dir() {
      if depth >= MAX_DEPTH { batch.truncated = true; continue; }
      let Ok(dir) = fs::read_dir(path) else { batch.skipped += 1; continue };
      let mut children = Vec::new();
      for entry in dir {
        if budget == 0 || start.elapsed() >= SCAN_TIME { batch.truncated = true; break; }
        budget -= 1;
        if let Ok(file) = entry { children.push(file.path()); } else { batch.skipped += 1; }
      }
      children.sort();
      for child in children.into_iter().rev() { todo.push_front((child, depth + 1)); }
    } else if let Some(file) = Source::from(path, &meta) {
      batch.files.push(file);
    } else {
      batch.skipped += 1;
    }
  }
  Ok(batch)
}

// При копировании каждая выбранная строка очереди даёт одну копию даже при одинаковом ref.
// Если файл заменён папкой, её содержимое не входит в выбор.
fn scan_selection(index: &Index, refs: &[String], active: impl Fn() -> bool) -> Res<Batch> {
  let start = Instant::now();
  let mut batch = Batch::default();
  for r in refs {
    if !active() || start.elapsed() >= SCAN_TIME { return Err(()); }
    let file = index.get(r).filter(|p| safe(p)).and_then(|p| {
      let meta = regular(&p)?;
      Source::from(p, &meta)
    });
    if let Some(file) = file { batch.files.push(file); } else { batch.skipped += 1; }
  }
  Ok(batch)
}

fn name(path: &Path) -> String {
  path.file_name().unwrap_or(path.as_os_str()).to_string_lossy().into_owned()
}

// Резервируем разные имена и в пределах самой операции, и относительно уже существующих файлов.
fn targets(dir: &Path, batch: &Batch) -> Res<Vec<PathBuf>> {
  if !safe(dir) || !dir.is_dir() { return Err(()); }
  let mut used = HashSet::new();
  let mut out = Vec::new();
  let mut budget = MAX_ENTRIES;
  let mut suffix = HashMap::new();
  for file in &batch.files {
    let path = &file.path;
    let original = name(path);
    let stem = path.file_stem().and_then(|s| s.to_str()).ok_or(())?;
    let ext = path.extension().and_then(|s| s.to_str()).ok_or(())?;
    let count = suffix.entry(original.to_lowercase()).or_insert(0);
    loop {
      if budget == 0 { return Err(()); }
      budget -= 1;
      *count += 1;
      let next = if *count == 1 { original.clone() } else { format!("{stem} ({count}).{ext}") };
      if !used.insert(next.to_lowercase()) { continue; }
      let target = dir.join(next);
      match target.symlink_metadata() {
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => { out.push(target); break; }
        Ok(_) => continue,
        _ => return Err(()),
      }
    }
  }
  Ok(out)
}

fn copy(file: &Source, target: &Path, active: impl Fn() -> bool) -> Res<()> {
  if !active() || !safe(target.parent().ok_or(())?) { return Err(()); }
  let mut input = File::open(file.unchanged().ok_or(())?).map_err(|_| ())?;
  let mut output = OpenOptions::new().write(true).create_new(true).open(target).map_err(|_| ())?;
  let completed = (|| {
    let mut data = vec![0; 128 * 1024];
    let mut total = 0;
    while active() {
      let n = input.read(&mut data).map_err(|_| ())?;
      if n == 0 {
        output.flush().map_err(|_| ())?;
        return (total == file.len && file.unchanged().is_some()).then_some(()).ok_or(());
      }
      total += n as u64;
      if total > file.len { break; }
      output.write_all(&data[..n]).map_err(|_| ())?;
    }
    Err(())
  })();
  drop(output);
  if completed.is_err() { let _ = fs::remove_file(target); }
  completed
}

struct Pending {
  id: u64,
  token: String,
  started: Instant,
  data: Work,
}

enum Work {
  Paths(Vec<PathBuf>, bool),
  Busy,
  Ready(Batch, Option<Vec<PathBuf>>),
}

#[derive(Default)]
struct Inbox {
  id: u64,
  pending: Option<Pending>,
}

impl Inbox {
  fn begin(&mut self, token: String, data: Work) -> u64 {
    self.id += 1;
    self.pending = Some(Pending { id: self.id, token, data, started: Instant::now() });
    self.id
  }

  fn active(&mut self, id: u64, token: &str) -> Res<&mut Pending> {
    self.pending.as_mut().filter(|p| p.id == id && p.token == token && p.started.elapsed() < MAX_WAIT).ok_or(())
  }
}

type QueueFiles = Mutex<Inbox>;

fn edit<R>(app: &AppHandle, run: impl FnOnce(&mut Inbox) -> Res<R>) -> Res<R> {
  run(&mut *app.state::<QueueFiles>().lock().map_err(|_| ())?)
}

fn current(token: &str) -> bool {
  PROFILE_REVIEWS.with_expected_owner(token, |_| Ok(())).is_ok()
}

pub fn clear(app: &AppHandle) {
  if let Some(core) = app.try_state::<Arc<Core>>() {
    if core.local.clear_queue() { let _ = app.emit(crate::offline_index::EVENT, ()); }
  }
  if let Some(inbox) = app.try_state::<QueueFiles>() {
    if let Ok(mut value) = inbox.lock() { value.pending = None; }
  }
}

pub fn setup(app: &AppHandle) {
  app.manage(QueueFiles::default());
  let Some(window) = app.get_webview_window("main") else { return };
  let handle = app.clone();
  window.on_window_event(move |e| {
    if let WindowEvent::DragDrop(DragDropEvent::Drop { paths, .. }) = e {
      let Ok(token) = PROFILE_REVIEWS.with_scoped_owner(|_, token| Ok(token.to_owned())) else { return };
      let work = Work::Paths(paths.iter().take(MAX_ENTRIES).cloned().collect(), paths.len() > MAX_ENTRIES);
      if let Ok(id) = edit(&handle, |queue| Ok(queue.begin(token, work))) {
        let _ = handle.emit_to("main", "queue-files-dropped", id);
      }
    }
  });
}

#[derive(Serialize)]
pub struct Preview {
  id: u64,
  names: Vec<String>,
  folder: Option<String>,
  skipped: usize,
  truncated: bool,
}

fn prepare(app: &AppHandle, id: u64, token: &str, batch: Batch, dir: Option<&Path>) -> Res<Preview> {
  let out = dir.map(|d| targets(d, &batch)).transpose()?;
  let names = batch.files.iter().enumerate().map(|(i, f)| match &out {
    Some(paths) => format!("{} → {}", name(&f.path), name(&paths[i])),
    None => format!("{} · {}", name(&f.path), f.path.parent().map(name).unwrap_or_default()),
  }).collect();
  let result = Preview { id, names, folder: dir.map(name), skipped: batch.skipped, truncated: batch.truncated };
  if !current(token) { return Err(()); }
  edit(app, |queue| {
    queue.active(id, token)?.data = Work::Ready(batch, out);
    Ok(result)
  })
}

#[tauri::command]
pub async fn queue_drop_preview(app: AppHandle, id: u64, scope_token: String) -> Res<Preview> {
  tauri::async_runtime::spawn_blocking(move || {
    if !current(&scope_token) { return Err(()); }
    let (paths, truncated) = edit(&app, |queue| {
      let job = queue.active(id, &scope_token)?;
      let Work::Paths(_, _) = job.data else { return Err(()) };
      let Work::Paths(paths, truncated) = std::mem::replace(&mut job.data, Work::Busy) else { unreachable!() };
      Ok((paths, truncated))
    })?;
    let mut batch = scan(paths, || edit(&app, |queue| queue.active(id, &scope_token).map(|_| ())).is_ok())?;
    batch.truncated |= truncated;
    prepare(&app, id, &scope_token, batch, None)
  }).await.map_err(|_| ())?
}

// Файлы на диске уникальны, даже если у одной записи несколько позиций в очереди.
#[cfg(any(windows, test))]
fn drag_paths(index: &Index, refs: &[String], active: impl Fn() -> bool) -> Res<Vec<PathBuf>> {
  if refs.is_empty() || refs.len() > MAX_FILES || !refs.iter().all(|r| super::is_local_ref(r)) { return Err(()); }
  let mut seen = HashSet::new();
  let unique = refs.iter().filter(|r| seen.insert(*r)).cloned().collect::<Vec<_>>();
  let batch = scan_selection(index, &unique, active)?;
  if batch.skipped != 0 || batch.files.len() != unique.len() { return Err(()); }
  batch.files.iter().map(|f| f.unchanged().ok_or(())).collect()
}

#[tauri::command]
pub async fn queue_drag_out(app: AppHandle, refs: Vec<String>, scope_token: String) -> Res<bool> {
  #[cfg(not(windows))]
  { let _ = (app, refs, scope_token); Err(()) }
  #[cfg(windows)]
  {
    use std::os::windows::ffi::OsStrExt;
    unsafe extern "C" {
      fn sonar_queue_drag(window: *mut std::ffi::c_void, names: *const *const u16, count: u32) -> i32;
    }
    if !current(&scope_token) { return Err(()); }
    let handle = app.clone();
    let owner = scope_token.clone();
    let paths = tauri::async_runtime::spawn_blocking(move || {
      let core = handle.state::<Arc<Core>>();
      drag_paths(&core.local, &refs, || current(&owner))
    }).await.map_err(|_| ())??;
    let (tx, rx) = tokio::sync::oneshot::channel();
    let handle = app.clone();
    app.run_on_main_thread(move || {
      let result = (|| {
        if !current(&scope_token) { return Err(()); }
        let hwnd = handle.get_webview_window("main").ok_or(())?.hwnd().map_err(|_| ())?;
        let names: Vec<Vec<u16>> = paths.iter().map(|p| p.as_os_str().encode_wide().chain([0]).collect()).collect();
        let pointers: Vec<_> = names.iter().map(|s| s.as_ptr()).collect();
        // Обе коллекции живут до возврата Shell. Отмена и отпускание кнопки не являются ошибкой.
        match unsafe { sonar_queue_drag(hwnd.0.cast(), pointers.as_ptr(), pointers.len() as u32) } {
          0 => Ok(false), 1 => Ok(true), _ => Err(()),
        }
      })();
      let _ = tx.send(result);
    }).map_err(|_| ())?;
    rx.await.map_err(|_| ())?
  }
}

#[tauri::command]
pub async fn queue_copy_preview(app: AppHandle, refs: Vec<String>, title: String, scope_token: String) -> Res<Option<Preview>> {
  if !current(&scope_token) || refs.is_empty() || refs.len() > MAX_FILES { return Err(()); }
  let id = edit(&app, |queue| Ok(queue.begin(scope_token.clone(), Work::Busy)))?;
  let Some(dir) = super::commands::local_pick_folder(app.clone(), title).await.map_err(|_| ())? else { return Ok(None) };
  tauri::async_runtime::spawn_blocking(move || {
    if !current(&scope_token) { return Err(()); }
    let core = app.state::<Arc<Core>>();
    let batch = scan_selection(&core.local, &refs, || edit(&app, |queue| queue.active(id, &scope_token).map(|_| ())).is_ok())?;
    prepare(&app, id, &scope_token, batch, Some(Path::new(&dir))).map(Some)
  }).await.map_err(|_| ())?
}

#[tauri::command]
pub fn queue_files_cancel(app: AppHandle, id: u64) {
  let _ = edit(&app, |queue| {
    if queue.pending.as_ref().is_some_and(|job| job.id == id) { queue.pending = None; }
    Ok(())
  });
}

#[derive(Serialize)]
pub struct ResultInfo { tracks: Vec<Track>, copied: usize }

#[tauri::command]
pub async fn queue_files_accept(app: AppHandle, id: u64, scope_token: String) -> Res<ResultInfo> {
  tauri::async_runtime::spawn_blocking(move || {
    if !current(&scope_token) { return Err(()); }
    let (batch, out) = edit(&app, |queue| {
      let job = queue.active(id, &scope_token)?;
      let Work::Ready(batch, out) = std::mem::replace(&mut job.data, Work::Busy) else { return Err(()) };
      queue.pending = None;
      Ok((batch, out))
    })?;
    if let Some(out) = out {
      let mut copied = 0;
      for (file, target) in batch.files.iter().zip(out) {
        if copy(file, &target, || current(&scope_token)).is_ok() { copied += 1; }
      }
      Ok(ResultInfo { tracks: vec![], copied })
    } else {
      if !batch.files.iter().all(|f| f.unchanged().is_some()) { return Err(()); }
      let tracks = batch.files.iter().map(Source::track).collect();
      PROFILE_REVIEWS.with_expected_owner(&scope_token, |_| {
        app.state::<Arc<Core>>().local.add_queue(batch.files);
        Ok(())
      }).map_err(|_| ())?;
      Ok(ResultInfo { tracks, copied: 0 })
    }
  }).await.map_err(|_| ())?
}

impl Index {
  fn add_queue(&self, files: Vec<Source>) {
    let mut queue = self.queue.write().unwrap_or_else(|e| e.into_inner());
    queue.extend(files.into_iter().map(|file| (local_ref(&file.path), file)));
  }

  fn clear_queue(&self) -> bool {
    let mut queue = self.queue.write().unwrap_or_else(|e| e.into_inner());
    let changed = !queue.is_empty();
    queue.clear();
    changed
  }

  pub(crate) fn queue_refs(&self) -> Vec<String> {
    self.queue.read().unwrap_or_else(|e| e.into_inner()).keys().cloned().collect()
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::local::fixtures::{temp_dir, write_wav};

  struct Temp(PathBuf);
  impl Temp {
    fn new() -> Self { Self(temp_dir("queue-drop").canonicalize().unwrap()) }
  }
  impl Drop for Temp {
    fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
  }

  #[test]
  fn folders_keep_distinct_names_skip_non_audio_and_do_not_follow_links() {
    let root = Temp::new();
    let a = root.0.join("a");
    let b = root.0.join("b");
    fs::create_dir_all(&a).unwrap();
    fs::create_dir_all(&b).unwrap();
    write_wav(&a.join("demo.wav"), 30);
    write_wav(&b.join("demo.wav"), 30);
    fs::write(root.0.join("text.txt"), b"x").unwrap();
    fs::write(root.0.join("fake.mp3"), b"not audio").unwrap();
    #[cfg(unix)]
    std::os::unix::fs::symlink(&root.0, b.join("cycle")).unwrap();
    let result = scan(vec![root.0.clone(), a.join("demo.wav")], || true).unwrap();
    assert_eq!(result.files.len(), 2);
    assert!(!result.truncated);
    assert_eq!(result.skipped, 3 + usize::from(cfg!(unix)));
    let ids: HashSet<_> = result.files.iter().map(|f| f.track().ref_).collect();
    assert_eq!(ids.len(), 2);
    assert!(ids.iter().all(|r| r.starts_with("local:")));
  }

  #[test]
  fn drag_requires_a_complete_current_selection_and_collapses_repeated_paths() {
    let root = Temp::new();
    let file = root.0.join("Тест.wav");
    write_wav(&file, 30);
    let index = Index::default();
    let r = local_ref(&file);
    index.add_queue(scan(vec![file.clone()], || true).unwrap().files);
    assert_eq!(drag_paths(&index, &[r.clone(), r.clone()], || true).unwrap(), vec![file.clone()]);
    assert!(drag_paths(&index, &[r.clone(), "sc:1".into()], || true).is_err());
    assert!(drag_paths(&index, &[r.clone(), "local:missing".into()], || true).is_err());
    assert!(drag_paths(&index, &[r.clone()], || false).is_err());
    assert!(drag_paths(&index, &vec![r.clone(); MAX_FILES + 1], || true).is_err());
    write_wav(&file, 60);
    assert!(drag_paths(&index, &[r], || true).is_err());
  }

  #[test]
  fn preview_is_not_a_grant_and_the_grant_expires_with_the_session() {
    let root = Temp::new();
    let file = root.0.join("Song.wav");
    write_wav(&file, 30);
    let index = Index::default();
    let batch = scan(vec![file.clone()], || true).unwrap();
    let r = local_ref(&file);
    assert_eq!(index.get(&r), None);
    index.add_queue(batch.files);
    index.replace(&[]);
    assert_eq!(index.get(&r), Some(file.clone()));
    write_wav(&file, 60);
    assert_eq!(index.get(&r), None);
    index.add_queue(scan(vec![file.clone()], || true).unwrap().files);
    assert_eq!(index.get(&r), Some(file));
    index.clear_queue();
    assert_eq!(index.get(&r), None);
  }

  #[test]
  fn copy_collision_between_preview_and_confirm_never_overwrites() {
    let root = Temp::new();
    let a = root.0.join("a");
    let b = root.0.join("b");
    fs::create_dir_all(&a).unwrap();
    fs::create_dir_all(&b).unwrap();
    for p in [&a, &b] { write_wav(&p.join("demo.wav"), 30); }
    let batch = scan(vec![a, b], || true).unwrap();
    fs::write(root.0.join("demo.wav"), b"original").unwrap();
    let to = targets(&root.0, &batch).unwrap();
    assert_eq!(name(&to[0]), "demo (2).wav");
    assert_eq!(name(&to[1]), "demo (3).wav");
    fs::write(&to[0], b"new").unwrap();
    assert!(copy(&batch.files[0], &to[0], || true).is_err());
    assert_eq!(fs::read(&to[0]).unwrap(), b"new");
    assert_eq!(fs::read(root.0.join("demo.wav")).unwrap(), b"original");
    assert!(copy(&batch.files[1], &to[1], || false).is_err());
    assert!(!to[1].exists());
    copy(&batch.files[1], &to[1], || true).unwrap();
    assert_eq!(fs::read(&to[1]).unwrap(), fs::read(&batch.files[1].path).unwrap());
  }

  #[test]
  fn copy_preserves_selected_entries_and_never_walks_replaced_sources() {
    let root = Temp::new();
    let song = root.0.join("song.wav");
    write_wav(&song, 30);
    let index = Index::default();
    let r = local_ref(&song);
    index.map.write().unwrap().insert(r.clone(), song.clone());
    let refs = vec![r.clone(), "sc:1".into(), r.clone()];
    let batch = scan_selection(&index, &refs, || true).unwrap();
    assert_eq!(batch.files.len(), 2);
    assert_eq!(batch.skipped, 1);
    let to = targets(&root.0, &batch).unwrap();
    assert_eq!(name(&to[0]), "song (2).wav");
    assert_eq!(name(&to[1]), "song (3).wav");
    fs::remove_file(&song).unwrap();
    fs::create_dir_all(&song).unwrap();
    write_wav(&song.join("other.wav"), 30);
    assert_eq!(scan_selection(&index, &refs, || true).unwrap().skipped, 3);
  }

  #[test]
  fn bounded_work_and_new_offer_invalidate_the_previous_one() {
    let root = Temp::new();
    for i in 0..=MAX_FILES { write_wav(&root.0.join(format!("{i}.wav")), 10); }
    assert!(scan(vec![root.0.clone()], || false).is_err());
    let batch = scan(vec![root.0.clone()], || true).unwrap();
    assert!(batch.truncated);
    assert_eq!(batch.files.len(), MAX_FILES);
    let mut inbox = Inbox::default();
    let a = inbox.begin("a".into(), Work::Ready(batch, None));
    assert!(inbox.active(a, "b").is_err());
    let b = inbox.begin("b".into(), Work::Busy);
    assert!(inbox.active(a, "a").is_err());
    inbox.active(b, "b").unwrap().started -= MAX_WAIT;
    assert!(inbox.active(b, "b").is_err());
  }
}
