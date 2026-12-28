//! Перенос скачанного с ПК на телефон по связи пульта (docs/API.md «Пульт», «Перенос скачанного»):
//! `file_list` — что скачано (трек, размер, тип), `file_get` — кусок файла с байта `offset`. Телефон берёт файлы
//! по одному и сам докачивает с размера своего `.part`. Отдаём только папку скачанного (`<кэш>/pinned`):
//! автокэш вытесняется в любой момент, а ref превращается в имя файла `track_cache::key` (без `/` и `..`).
//! Без Tauri и сети — проверяется тестами на временной папке.

use super::protocol::{self, FileRequest};
use crate::providers::Track;
use crate::store::Store;
use crate::track_cache;
use base64::Engine;
use serde::Serialize;
use serde_json::json;
use std::path::Path;
use std::sync::Mutex;

/// Сырых байт в одном `file_chunk`: в base64 это ~342 КБ — телефон принимает сообщение до 1 МБ.
pub const CHUNK: u64 = 256 * 1024;
/// Сколько байт треков в одном ответе `file_list`.
pub const LIST_BUDGET: usize = 512 * 1024;

#[derive(Debug, Serialize)]
struct Entry {
  #[serde(rename = "ref")]
  ref_: String,
  size: u64,
  mime: String,
  track: Track,
  /// Время изменения файла (мс от эпохи): с `size` — отпечаток версии, по нему телефон не склеит `.part`
  /// из двух разных версий файла.
  #[serde(skip_serializing_if = "Option::is_none")]
  stamp: Option<u64>,
}

/// Время изменения файла в мс; файловая система его не знает — `None` (телефон сверит только размер).
fn stamp(path: &Path) -> Option<u64> {
  let at = std::fs::metadata(path).ok()?.modified().ok()?;
  Some(at.duration_since(std::time::UNIX_EPOCH).ok()?.as_millis() as u64)
}

/// Ответ на запрос файлов. Ошибки — кодом: `not_found` (файла нет в скачанном), `bad_body` (offset за концом),
/// `files_failed` (база или диск).
pub fn answer(db: &Mutex<Store>, dir: &Path, req: FileRequest, re: Option<&str>) -> String {
  match req {
    FileRequest::List { from } => {
      let tracks = db.lock().unwrap().offline_pinned_tracks();
      match tracks {
        Ok(t) => list(dir, &t, from, re),
        Err(e) => {
          log::warn!("перенос скачанного: список: {e:#}");
          protocol::error("files_failed", re)
        }
      }
    }
    FileRequest::Get { ref_, offset } => chunk(dir, &ref_, offset, re),
  }
}

/// Скачанное с номера `from`. Файла на диске нет — трек пропускаем (индекс отстал от папки).
fn list(dir: &Path, tracks: &[Track], from: usize, re: Option<&str>) -> String {
  let mut files = Vec::new();
  let mut used = 0;
  let mut next = None;
  for (i, t) in tracks.iter().enumerate().skip(from) {
    let Some((path, mime, size)) = track_cache::pinned_in(dir, &t.ref_) else { continue };
    let entry = Entry { ref_: t.ref_.clone(), size, mime, track: t.clone(), stamp: stamp(&path) };
    let cost = serde_json::to_string(&entry).map(|s| s.len()).unwrap_or(0);
    if !files.is_empty() && used + cost > LIST_BUDGET {
      next = Some(i);
      break;
    }
    used += cost;
    files.push(entry);
  }
  protocol::message("file_list", json!({ "files": files, "next": next }), re)
}

/// Кусок до `CHUNK` байт. `done` — это последний кусок файла.
fn chunk(dir: &Path, track_ref: &str, offset: u64, re: Option<&str>) -> String {
  let Some((path, mime, size)) = track_cache::pinned_in(dir, track_ref) else {
    return protocol::error("not_found", re);
  };
  if offset > size {
    return protocol::error("bad_body", re);
  }
  let data = if offset == size {
    Vec::new()
  } else {
    match track_cache::read_range(&path, offset, (offset + CHUNK).min(size) - 1) {
      Ok(d) => d,
      Err(e) => {
        log::warn!("перенос скачанного: {track_ref}: {e}");
        return protocol::error("files_failed", re);
      }
    }
  };
  let done = offset + data.len() as u64 >= size;
  let mut body = json!({
    "ref": track_ref,
    "offset": offset,
    "size": size,
    "mime": mime,
    "data": base64::engine::general_purpose::STANDARD.encode(&data),
    "done": done,
  });
  if let Some(at) = stamp(&path) {
    body["stamp"] = json!(at);
  }
  protocol::message("file_chunk", body, re)
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::Value;
  use std::fs;

  fn track(r: &str) -> Track {
    Track {
      ref_: r.into(),
      title: format!("Трек {r}"),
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

  // В одном прогоне проверки списка создаются 8000 маленьких файлов.
  // Удаляем только свою папку, в том числе при падении проверки.
  struct TestDir(std::path::PathBuf);

  impl std::ops::Deref for TestDir {
    type Target = Path;
    fn deref(&self) -> &Path { &self.0 }
  }

  impl Drop for TestDir {
    fn drop(&mut self) {
      if let Err(error) = fs::remove_dir_all(&self.0) {
        if !std::thread::panicking() { panic!("Временная папка пульта: {error}"); }
      }
    }
  }

  fn temp_dir(name: &str) -> TestDir {
    let dir = std::env::temp_dir().join(crate::store::new_id(&format!("sonar-files-{name}")));
    fs::create_dir(&dir).unwrap();
    TestDir(dir)
  }

  fn put(dir: &Path, r: &str, bytes: &[u8]) {
    let k = track_cache::key(r);
    fs::write(dir.join(format!("{k}.audio")), bytes).unwrap();
    fs::write(dir.join(format!("{k}.mime")), "audio/mp4").unwrap();
  }

  fn parse(reply: &str) -> Value {
    let v: Value = serde_json::from_str(reply).unwrap();
    assert_eq!(v["re"], "m1");
    v
  }

  #[test]
  fn list_skips_missing_files_and_starts_from_index() {
    let dir = temp_dir("list");
    put(&dir, "sc:1", b"abc");
    put(&dir, "ym:2", b"defg");
    let tracks = vec![track("sc:1"), track("sc:9"), track("ym:2")];
    let v = parse(&list(&dir, &tracks, 0, Some("m1")));
    assert_eq!(v["type"], "file_list");
    let files = v["body"]["files"].as_array().unwrap();
    assert_eq!(files.len(), 2, "файла sc:9 нет — пропуск");
    assert_eq!(files[0]["ref"], "sc:1");
    assert_eq!(files[0]["size"], 3);
    assert_eq!(files[0]["mime"], "audio/mp4");
    assert_eq!(files[1]["track"]["title"], "Трек ym:2");
    assert!(v["body"]["next"].is_null());

    let v = parse(&list(&dir, &tracks, 2, Some("m1")));
    assert_eq!(v["body"]["files"].as_array().unwrap().len(), 1, "с номера");
    let stamped = files[0]["stamp"].as_u64().expect("отпечаток версии в списке");
    let piece = parse(&chunk(&dir, "sc:1", 0, Some("m1")));
    assert_eq!(piece["body"]["stamp"].as_u64(), Some(stamped), "в куске — тот же");
  }

  #[test]
  fn list_is_cut_by_budget() {
    let dir = temp_dir("budget");
    let tracks: Vec<Track> = (0..4000).map(|i| track(&format!("sc:{i}"))).collect();
    for t in &tracks {
      put(&dir, &t.ref_, b"x");
    }
    let v = parse(&list(&dir, &tracks, 0, Some("m1")));
    let got = v["body"]["files"].as_array().unwrap().len();
    let next = v["body"]["next"].as_u64().expect("не влезло — есть next") as usize;
    assert_eq!(next, got);
    assert!(v.to_string().len() < LIST_BUDGET + 4096);
  }

  #[test]
  fn chunks_resume_from_offset() {
    let dir = temp_dir("chunk");
    let data: Vec<u8> = (0..(CHUNK as usize + 100)).map(|i| (i % 251) as u8).collect();
    put(&dir, "sc:1", &data);
    let decode = |v: &Value| base64::engine::general_purpose::STANDARD.decode(v["body"]["data"].as_str().unwrap()).unwrap();

    let first = parse(&chunk(&dir, "sc:1", 0, Some("m1")));
    assert_eq!(first["type"], "file_chunk");
    assert_eq!(first["body"]["size"], data.len());
    assert_eq!(first["body"]["done"], false);
    let mut got = decode(&first);
    assert_eq!(got.len() as u64, CHUNK);

    let second = parse(&chunk(&dir, "sc:1", got.len() as u64, Some("m1")));
    assert_eq!(second["body"]["offset"], CHUNK);
    assert_eq!(second["body"]["done"], true);
    got.extend(decode(&second));
    assert_eq!(got, data);

    let end = parse(&chunk(&dir, "sc:1", data.len() as u64, Some("m1")));
    assert_eq!(end["body"]["done"], true, "докачивать нечего");
    assert!(decode(&end).is_empty());
  }

  #[test]
  fn chunk_errors() {
    let dir = temp_dir("errors");
    put(&dir, "sc:1", b"abc");
    let code = |reply: String| parse(&reply)["body"]["code"].as_str().unwrap().to_owned();
    assert_eq!(code(chunk(&dir, "sc:2", 0, Some("m1"))), "not_found");
    assert_eq!(code(chunk(&dir, "sc:1", 4, Some("m1"))), "bad_body");
  }

  #[test]
  fn answer_lists_pinned_from_store() {
    let dir = temp_dir("answer");
    put(&dir, "sc:1", b"abc");
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:1")]).unwrap();
    s.offline_put("sc:1", "sc_1.audio", "audio/mp4", 3, crate::store::OFFLINE_KIND_PINNED).unwrap();
    let db = Mutex::new(s);
    let v = parse(&answer(&db, &dir, FileRequest::List { from: 0 }, Some("m1")));
    assert_eq!(v["body"]["files"][0]["ref"], "sc:1");
    assert_eq!(v["body"]["files"][0]["track"]["title"], "Трек sc:1");
  }
}
