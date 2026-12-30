//! Короткая память последних треков (docs/COMMUNITY.md Э8): при выключенном «Кешировании треков» локальный
//! аудио-сервер (`stream.rs`) пишет трек в `<кэш>/recent` тем же `track_cache::Writer` (файл по мере проигрывания
//! или склейка HLS), чтобы «назад» не качал его заново. Без офлайн-индекса и LRU постоянного кэша: держится кольцо
//! из текущего, двух сыгранных до него и двух следующих (`plan.rs`), остальное удаляется сразу. Папка пустеет при
//! запуске (`track_cache::set_recent_dir`) и при выходе (`clear`).
//!
//! Кольцо сообщает плеер при каждой смене трека — команда `recent_keep` (очередь, позиция, сыгранные).

mod plan;

pub use plan::LIMIT_BYTES;

use std::fs;
use std::sync::Mutex;

use crate::track_cache;

/// Последнее, что сообщил плеер: очередь, позиция, сыгранные. None — ещё не сообщал (чистить не по чему).
struct Ring {
  queue: Vec<String>,
  pos: i64,
  history: Vec<String>,
}

static RING: Mutex<Option<Ring>> = Mutex::new(None);

/// Сколько сыгранных помнить: кольцу нужно 2 разных, повторы одного трека съедают места.
const HISTORY: usize = 32;

/// Лежащие файлы: (ключ трека, байт), по имени.
fn files() -> Vec<(String, u64)> {
  let Some(dir) = track_cache::recent_dir() else { return Vec::new() };
  let Ok(rd) = fs::read_dir(dir) else { return Vec::new() };
  let mut out: Vec<(String, u64)> = rd
    .flatten()
    .filter_map(|e| {
      let p = e.path();
      if p.extension().is_none_or(|x| x != "audio") {
        return None;
      }
      let stem = p.file_stem()?.to_string_lossy().into_owned();
      Some((stem, e.metadata().ok()?.len()))
    })
    .collect();
  out.sort();
  out
}

fn remove(key: &str) {
  let Some(dir) = track_cache::recent_dir() else { return };
  let _ = fs::remove_file(dir.join(format!("{key}.audio")));
  let _ = fs::remove_file(dir.join(format!("{key}.mime")));
}

/// Убрать всё, что вышло из кольца или не влезло в предел. Плеер ещё не сообщал кольцо — ничего.
/// `protect` — ключ только что записанного: очередь могли поправить без смены трека («Следующим»), и кольцо
/// устарело — такой файл доживёт до следующей смены трека.
fn prune(protect: Option<&str>) {
  let g = RING.lock().unwrap();
  let Some(ring) = g.as_ref() else { return };
  // имена файлов — ключи (`track_cache::key`), поэтому и кольцо — в ключах
  let keys = |v: &[String]| v.iter().map(|r| track_cache::key(r)).collect::<Vec<_>>();
  let p = plan::plan(&keys(&ring.queue), ring.pos, &keys(&ring.history), &files(), LIMIT_BYTES);
  drop(g);
  for k in p.drop.iter().filter(|k| Some(k.as_str()) != protect) {
    remove(k);
  }
}

/// Нужен ли ещё трек короткой памяти: он в кольце (или плеер кольцо ещё не сообщал). Склейка HLS бросает
/// пролистанные (`stream.rs` `cache_hls`).
pub fn wanted(track_ref: &str) -> bool {
  let g = RING.lock().unwrap();
  let Some(ring) = g.as_ref() else { return true };
  let key = track_cache::key(track_ref);
  let keys = |v: &[String]| v.iter().map(|r| track_cache::key(r)).collect::<Vec<_>>();
  plan::plan(&keys(&ring.queue), ring.pos, &keys(&ring.history), &[], LIMIT_BYTES).ring.contains(&key)
}

/// Плеер сменил трек: запомнить кольцо и почистить лишнее.
pub fn keep(queue: Vec<String>, pos: i64, history: Vec<String>) {
  let history = history.into_iter().rev().take(HISTORY).collect::<Vec<_>>().into_iter().rev().collect();
  *RING.lock().unwrap() = Some(Ring { queue, pos, history });
  prune(None);
}

/// Трек лёг в короткую память (`Writer::finish`): лишнее вокруг него — вон (сам он ждёт следующей смены трека).
pub fn after_write(track_ref: &str) {
  prune(Some(&track_cache::key(track_ref)));
}

/// Сколько байт сейчас лежит (Хранилище → «Временно: N МБ»).
#[cfg(test)]
pub fn usage_bytes() -> u64 {
  files().iter().map(|f| f.1).sum()
}

/// Выход из Sonar: папка пустеет (недописанные `.part` — тоже).
pub fn clear() {
  let Some(dir) = track_cache::recent_dir() else { return };
  if let Ok(rd) = fs::read_dir(dir) {
    for e in rd.flatten().filter(|e| e.path().is_file()) {
      let _ = fs::remove_file(e.path());
    }
  }
}

/// Плеер сменил трек: окно очереди вокруг текущего (`player/recent-window.ts`), позиция текущего в нём, сыгранные
/// (последний — свежий). Асинхронная — удаление файлов не на главном потоке.
#[tauri::command(async)]
pub fn recent_keep(queue: Vec<String>, pos: i64, history: Vec<String>) {
  keep(queue, pos, history);
}

#[cfg(test)]
mod tests {
  use super::*;

  /// Папка короткой памяти — одна на процесс (OnceLock), поэтому всё — в одном тесте.
  #[test]
  fn writes_reads_and_prunes_by_ring() {
    let dir = std::env::temp_dir().join(format!("sonar-recent-test-{}", std::process::id()));
    let _ = fs::create_dir_all(&dir);
    fs::write(dir.join("old.audio"), b"x").unwrap();
    track_cache::set_recent_dir(dir.clone());
    assert!(!dir.join("old.audio").exists(), "прошлая сессия убрана при запуске");
    assert!(track_cache::recent_on(), "автокэш выключен — пишется короткая память");

    for r in ["sc:1", "sc:2"] {
      let mut w = track_cache::Writer::playback(r, "audio/mpeg", None).unwrap();
      w.write(b"abc");
      assert!(w.finish());
    }
    // кольца ещё нет — ничего не удаляется
    let (path, mime, len) = track_cache::lookup("sc:1").unwrap();
    assert_eq!((mime.as_str(), len), ("audio/mpeg", 3));
    assert!(path.starts_with(&dir));
    assert_eq!(usage_bytes(), 6);

    // новая очередь без sc:1 — его файл уходит, текущий остаётся
    keep(vec!["sc:2".into(), "sc:3".into()], 0, vec!["sc:1".into(), "sc:2".into()]);
    assert!(track_cache::lookup("sc:1").is_none());
    assert!(track_cache::lookup("sc:2").is_some());
    assert!(wanted("sc:3") && !wanted("sc:1"), "склейка пролистанного бросается");

    // только что записанный не из кольца доживает до следующей смены трека
    let mut w = track_cache::Writer::recent("sc:9", "audio/mpeg", None).unwrap();
    w.write(b"z");
    assert!(w.finish());
    assert!(track_cache::lookup("sc:9").is_some());
    keep(vec!["sc:2".into(), "sc:3".into()], 1, vec!["sc:2".into(), "sc:3".into()]);
    assert!(track_cache::lookup("sc:9").is_none());
    assert!(track_cache::lookup("sc:2").is_some(), "сыгранный до текущего держится");

    // «Скачать» трек из короткой памяти — перенос, без сети
    let pinned = std::env::temp_dir().join(format!("sonar-recent-pinned-{}", std::process::id()));
    track_cache::set_pinned_dir(pinned.clone());
    assert!(track_cache::pin("sc:2").unwrap());
    assert!(track_cache::is_pinned("sc:2"));
    assert!(track_cache::lookup("sc:2").is_some_and(|h| h.0.starts_with(&pinned)), "теперь в скачанном");
    // Только этот тест задаёт PINNED. Проверяем передачу готового файла до реального /file.
    let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
    rt.block_on(offline_alias_range());
    {
      let _lock = crate::offline::tests::FLAG.lock().unwrap_or_else(|p| p.into_inner());
      crate::offline::set_on(false);
      rt.block_on(played_preview_is_not_kept());
    }
    let _ = fs::remove_dir_all(&pinned);

    clear();
    assert_eq!(usage_bytes(), 0);
    let _ = fs::remove_dir_all(&dir);
  }

  async fn offline_alias_range() {
    use crate::commands::{Db, cached_stream};
    use crate::store::{Store, TrackAlias, now_ms};
    use crate::services::fallback::AliasWrite;
    let mut store = Store::memory().unwrap();
    store.apply_track_alias_writes(&[AliasWrite::Put(TrackAlias {
      source_ref: "ym:105".into(), service: "sc".into(), alias_ref: Some("sc:2".into()), found_at: now_ms(),
    })]).unwrap();
    store.offline_put("sc:2", "sc_2.audio", "audio/mpeg", 3, crate::store::OFFLINE_KIND_PINNED).unwrap();
    assert!(store.offline_refs().unwrap().contains(&"ym:105".to_string()));
    let db = Db(std::sync::Mutex::new(store));
    let core = std::sync::Arc::new(crate::services::Core::new_empty_for_tests());
    let port = crate::stream::start(core).await.unwrap();
    let url = |r: &str, offline| cached_stream(&db, port, r, offline)
      .map(|stream| serde_json::to_value(stream).unwrap()["url"].as_str().unwrap().to_owned());
    assert!(url("ym:105", false).is_none());
    let alias = url("ym:105", true).unwrap();
    assert_eq!(alias, url("sc:2", true).unwrap());
    let response = reqwest::Client::new().get(alias).header("Range", "bytes=1-2").send().await.unwrap();
    assert_eq!(response.status(), 206);
    assert_eq!(response.bytes().await.unwrap().as_ref(), b"bc");
  }

  /// Целый трек ложится в память по мере проигрывания. Отрывок Яндекса не запрашиваем вообще;
  /// разрешённый отрывок другого сервиса не сохраняем как целый трек.
  async fn played_preview_is_not_kept() {
    use crate::providers::Source;
    use std::sync::{Arc, atomic::{AtomicUsize, Ordering}};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let cdn = format!("http://{}/a.mp3", listener.local_addr().unwrap());
    let requests = Arc::new(AtomicUsize::new(0));
    let observed = requests.clone();
    let app = axum::Router::new().route("/a.mp3", axum::routing::get(move |h: axum::http::HeaderMap| {
      let observed = observed.clone();
      async move {
        observed.fetch_add(1, Ordering::SeqCst);
        let status = if h.contains_key("range") { axum::http::StatusCode::PARTIAL_CONTENT } else { axum::http::StatusCode::OK };
        (status, "abcdef")
      }
    }));
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let core = std::sync::Arc::new(crate::services::Core::new_empty_for_tests());
    for (r, preview) in [("ym:201", false), ("ym:202", true)] {
      core.stub_own(r, Source::File { url: cdn.clone(), quality: String::new() }, preview);
    }
    keep(vec!["ym:201".into(), "ym:202".into()], 0, vec![]);
    let port = crate::stream::start(core).await.unwrap();
    let client = reqwest::Client::new();
    let res = client.get(crate::stream::track_url(port, "file", "ym:201")).send().await.unwrap();
    assert_eq!(res.status(), axum::http::StatusCode::OK);
    assert_eq!(res.bytes().await.unwrap().as_ref(), b"abcdef", "целый трек играет");
    assert!(track_cache::lookup("ym:201").is_some(), "целый трек остался");
    assert_eq!(requests.load(Ordering::SeqCst), 1);

    let res = client.get(crate::stream::track_url(port, "file", "ym:202")).send().await.unwrap();
    assert_eq!(res.status(), axum::http::StatusCode::BAD_GATEWAY);
    assert_eq!(res.text().await.unwrap(), "Яндекс Музыка: полный трек недоступен");
    assert_eq!(requests.load(Ordering::SeqCst), 1, "отрывок Яндекса не дошёл до CDN");
    assert!(track_cache::lookup("ym:202").is_none(), "отрывок не остался");

    // поток YouTube Music читается кусками и пишется отдельно — правило то же
    let core = crate::services::Core::new_empty_for_tests();
    keep(vec!["yt:201".into(), "yt:202".into()], 0, vec![]);
    for (r, preview) in [("yt:201", false), ("yt:202", true)] {
      let res = crate::stream::serve_gvideo(&core, &format!("{cdn}?clen=6"), None, r, preview).await;
      let body = axum::body::to_bytes(res.into_body(), 64).await.unwrap();
      assert_eq!(body.as_ref(), b"abcdef", "{r} играет");
    }
    assert!(track_cache::lookup("yt:201").is_some(), "целый трек с YouTube Music остался");
    assert!(track_cache::lookup("yt:202").is_none(), "отрывок с YouTube Music не остался");
  }

}
