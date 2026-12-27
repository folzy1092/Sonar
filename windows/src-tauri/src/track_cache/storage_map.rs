//! Один снимок файлов для кольца, прогноза и очистки. Объём считаем по физической записи,
//! не по числу имён. Внешняя жёсткая ссылка не позволяет обещать освобождение места.
use super::{file_name, key, notify, Change, BLEND, BUSY, COMMIT, DIR, PINNED, RECENT};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
struct Id(u64, u64);

#[cfg(unix)]
fn identity(_: &Path, metadata: &fs::Metadata) -> Option<(Id, u64)> {
  use std::os::unix::fs::MetadataExt;
  Some((Id(metadata.dev(), metadata.ino()), metadata.nlink()))
}

#[cfg(windows)]
fn identity(path: &Path, _: &fs::Metadata) -> Option<(Id, u64)> {
  use std::os::windows::io::AsRawHandle;
  use windows::Win32::Foundation::HANDLE;
  use windows::Win32::Storage::FileSystem::{GetFileInformationByHandle, BY_HANDLE_FILE_INFORMATION};
  let file = fs::File::open(path).ok()?;
  let mut info = BY_HANDLE_FILE_INFORMATION::default();
  // Дескриптор принадлежит file и живёт до конца вызова.
  unsafe { GetFileInformationByHandle(HANDLE(file.as_raw_handle()), &mut info).ok()? };
  let index = (u64::from(info.nFileIndexHigh) << 32) | u64::from(info.nFileIndexLow);
  Some((Id(info.dwVolumeSerialNumber.into(), index), info.nNumberOfLinks.into()))
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Debug)]
enum Kind { Cover, Cache, Blend, Recent, Pinned }

struct Group {
  kind: Kind,
  names: Vec<PathBuf>,
  size: u64,
  links: u64,
  protected: bool,
}

#[derive(Default, Debug)]
#[cfg_attr(test, derive(serde::Serialize))]
pub(crate) struct Usage {
  pub tracks: u64,
  pub tracks_bytes: u64,
  pub tracks_free: u64,
  pub covers: u64,
  pub covers_bytes: u64,
  pub covers_free: u64,
  pub downloaded: u64,
  pub downloaded_bytes: u64,
  pub recent_bytes: u64,
  pub blend_audio_bytes: u64,
}

#[derive(Default)]
struct Inventory(HashMap<Id, Group>);

impl Inventory {
  fn add(&mut self, dir: &Path, kind: Kind, keep: &HashSet<String>) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    for item in entries.flatten() {
      let path = item.path();
      let Some(stem) = path.file_stem().and_then(|s| s.to_str()) else { continue };
      if kind != Kind::Cover && path.extension().is_none_or(|s| s != "audio") { continue; }
      let Ok(m) = fs::symlink_metadata(&path) else { continue };
      if !m.is_file() { continue; }
      let Some((id, links)) = identity(&path, &m) else { continue };
      let group = self.0.entry(id).or_insert_with(|| Group {
        names: Vec::new(), kind, size: m.len(), links, protected: false,
      });
      group.protected |= group.kind != kind || group.size != m.len() || group.links != links || match kind {
        Kind::Cache => keep.contains(stem),
        Kind::Cover => !crate::stream::is_remote_cover(&file_name(&path)),
        _ => true,
      };
      group.kind = group.kind.max(kind);
      group.names.push(path);
    }
  }

  fn usage(&self) -> Usage {
    let mut result = Usage::default();
    for group in self.0.values() {
      let free = if group.available() { group.size } else { 0 };
      match group.kind {
        Kind::Pinned => {
          result.downloaded += 1;
          result.downloaded_bytes += group.size;
        }
        Kind::Recent => result.recent_bytes += group.size,
        Kind::Blend => result.blend_audio_bytes += group.size,
        Kind::Cache => {
          result.tracks += 1;
          result.tracks_bytes += group.size;
          result.tracks_free += free;
        }
        Kind::Cover => {
          result.covers += 1;
          result.covers_bytes += group.size;
          result.covers_free += free;
        }
      }
    }
    result
  }

  fn remove(&self, cache: bool, covers: bool) -> u64 {
    let mut freed = 0;
    for (&id, group) in &self.0 {
      if !group.available() || !(cache && group.kind == Kind::Cache || covers && group.kind == Kind::Cover) { continue; }
      let mut complete = true;
      for (index, path) in group.names.iter().enumerate() {
        // Новый файл под старым именем, подмена ссылки или изменение числа имён отменяют удаление.
        let unchanged = fs::symlink_metadata(path).is_ok_and(|m| {
          m.is_file() && m.len() == group.size && identity(path, &m) == Some((id, group.links - index as u64))
        });
        if !unchanged || fs::remove_file(path).is_err() {
          complete = false;
          break;
        }
        if group.kind == Kind::Cache {
          let _ = fs::remove_file(path.with_extension("mime"));
          notify(Change::Removed { file: file_name(path), pinned: false });
        }
      }
      if complete { freed += group.size; }
    }
    freed
  }
}

impl Group {
  fn available(&self) -> bool {
    !self.protected && self.links == self.names.len() as u64
  }
}

fn snapshot(refs: &[String]) -> Inventory {
  let mut keep: HashSet<_> = refs.iter().map(|s| key(s)).collect();
  if let Some(busy) = BUSY.lock().unwrap().as_ref() { keep.extend(busy.iter().map(|s| key(s))); }
  let mut files = Inventory::default();
  for (dir, kind) in [(PINNED.get(), Kind::Pinned), (RECENT.get(), Kind::Recent),
                      (BLEND.get(), Kind::Blend), (DIR.get(), Kind::Cache), (crate::stream::cover_dir(), Kind::Cover)] {
    if let Some(dir) = dir { files.add(dir, kind, &keep); }
  }
  files
}

pub(crate) fn usage(refs: &[String]) -> Usage { snapshot(refs).usage() }

pub(crate) fn clear(refs: &[String], cache: bool, covers: bool) -> u64 {
  let _commit = COMMIT.lock().unwrap();
  snapshot(refs).remove(cache, covers)
}

#[cfg(test)]
mod tests {
  use super::*;

  struct Temp(PathBuf);
  impl Temp {
    fn new() -> Self {
      let name = format!("sonar-storage-{}-{:?}", std::process::id(), std::thread::current().id());
      let dir = std::env::temp_dir().join(name);
      fs::create_dir(&dir).unwrap();
      Self(dir)
    }
    fn path(&self) -> &Path { &self.0 }
  }
  impl Drop for Temp {
    fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
  }

  #[test]
  fn links_pins_live_pair_analysis_and_partial_files_survive_cleanup() {
    let temp = Temp::new();
    let folder = |name: &str| {
      let path = temp.path().join(name);
      fs::create_dir(&path).unwrap();
      path
    };
    let cache = folder("cache");
    let pinned = folder("pinned");
    let recent = folder("recent");
    let blend = folder("blend");
    let covers = folder("covers");
    for name in ["now", "next", "working", "external", "pin", "free", "old", "prepared"] {
      fs::write(cache.join(format!("{name}.audio")), b"12345").unwrap();
    }
    fs::write(cache.join("work.part"), b"partial").unwrap();
    fs::write(cache.join("free.mime"), b"audio/mpeg").unwrap();
    fs::hard_link(cache.join("free.audio"), cache.join("second.audio")).unwrap();
    fs::hard_link(cache.join("working.audio"), cache.join("alias.audio")).unwrap();
    fs::hard_link(cache.join("pin.audio"), pinned.join("x.audio")).unwrap();
    fs::hard_link(cache.join("old.audio"), recent.join("x.audio")).unwrap();
    fs::hard_link(cache.join("prepared.audio"), blend.join("x.audio")).unwrap();
    fs::hard_link(cache.join("external.audio"), temp.path().join("other")).unwrap();
    fs::write(covers.join("a".repeat(32)), b"12").unwrap();
    fs::write(covers.join("local-cover"), b"123").unwrap();
    let mut map = Inventory::default();
    let keep = HashSet::from(["now".to_string(), "next".to_string(), "working".to_string()]);
    for (dir, kind) in [(&cache, Kind::Cache), (&pinned, Kind::Pinned), (&recent, Kind::Recent),
                        (&blend, Kind::Blend), (&covers, Kind::Cover)] {
      map.add(dir, kind, &keep);
    }
    let u = map.usage();
    assert_eq!((u.tracks, u.tracks_bytes, u.downloaded_bytes, u.recent_bytes, u.blend_audio_bytes), (5,25,5,5,5));
    assert_eq!((u.tracks_free, u.covers_bytes, u.covers_free), (5,5,2));
    assert_eq!(map.remove(true, true), 7);
    for name in ["now", "next", "working", "alias", "external", "pin", "old", "prepared"] {
      assert!(cache.join(format!("{name}.audio")).exists());
    }
    for name in ["free.audio","free.mime","second.audio"] { assert!(!cache.join(name).exists()); }
    assert!(cache.join("work.part").exists() && covers.join("local-cover").exists());
  }

  #[test]
  fn adding_an_external_link_after_preview_cancels_delete() {
    let temp = Temp::new();
    let path = temp.path().join("a.audio");
    fs::write(&path, b"1234").unwrap();
    let mut map = Inventory::default();
    map.add(temp.path(), Kind::Cache, &HashSet::new());
    assert_eq!(map.usage().tracks_free, 4);
    fs::hard_link(&path, temp.path().join("kept")).unwrap();
    assert_eq!(map.remove(true, false), 0);
    assert!(path.exists());
  }
}
