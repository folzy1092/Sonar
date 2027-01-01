//! Локальный аудио-сервер на `127.0.0.1:<порт>` (SPEC §9.2). Интерфейс видит
//! обычные адреса без CORS и протухших ссылок:
//! - `/file?ref=ym:1` — файл (mp3 Яндекса, mp3 SoundCloud) с поддержкой Range;
//! - `/hls?ref=sc:1` — плейлист HLS, где ссылки на куски заменены на `/seg?u=…`;
//! - `/seg?u=…` — кусок HLS (и ключ AES-128) с CDN SoundCloud (`*.sndcdn.com`, `*.soundcloud.cloud`).
//! - `/file?ref=yt:…` — YouTube Music: CDN `*.googlevideo.com` читается кусками (`gvideo.rs`).
//! - `/cover?u=…` — обложка с CDN SoundCloud/Яндекса/YouTube/Spotify (и старых треков VK) с кэшем на диске (`<кэш>/covers`) и CORS —
//!   из неё интерфейс берёт цвет темы (SPEC §4.4); размер и очистка — экран «Хранилище».
//!
//! Локальные файлы (`local:<sha1>`): `/file` отдаёт файл с диска с Range, но только из индекса
//! `Core::local` (копия таблицы `local_files`) и только с ключом сессии `&k=` (`local_key`);
//! `/cover` — их обложки `sonarcover://…` из кэша обложек. CORS у них — не `*`, а лишь окну Sonar:
//! чужая страница в браузере не прочитает музыку и обложки с диска, даже угадав порт и путь.
//! Кэш треков (`track_cache.rs`): трек на диске — `/file` отдаёт его с диска (Range — кусками);
//! файл, прочитанный с начала до конца, ложится в кэш на лету; HLS — фоновая загрузка и склейка.

use crate::providers::{Source, UA};
use crate::services::Core;
use axum::body::Body;
use axum::extract::{Query, State};
use axum::http::{header, HeaderMap, HeaderValue, Response, StatusCode};
use axum::routing::get;
use axum::Router;
use serde::Deserialize;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};
use crate::{gvideo, track_cache};

/// Папка кэша обложек (`%LOCALAPPDATA%/com.folzy.sonar/covers`), задаётся при запуске.
static COVER_DIR: OnceLock<PathBuf> = OnceLock::new();

pub fn set_cover_dir(dir: PathBuf) {
  let _ = std::fs::create_dir_all(&dir);
  let _ = COVER_DIR.set(dir);
  // при запуске — в фоне: папка может быть большой, окно ждать не должно
  std::thread::spawn(|| {
    if let Some(d) = cover_dir() {
      prune_cover_parts(d);
      prune_covers(d, COVER_CACHE_LIMIT);
    }
  });
}

/// Предел кэша обложек с CDN, байт (docs/AUDIT.md п. 2). Обложка — 50–200 КБ, это тысячи обложек.
pub const COVER_CACHE_LIMIT: u64 = 300 * 1024 * 1024;
/// Раз в сколько новых обложек проверять предел.
const COVER_PRUNE_EVERY: u32 = 200;
static COVER_WRITES: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

/// Обложка с CDN — имя `md5(адрес)`, 32 hex. Обложки локальных файлов (`local-….png`) не трогаем:
/// без сканирования папок их не вернуть.
pub(crate) fn is_remote_cover(name: &str) -> bool {
  name.len() == 32 && name.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Если процесс прервали во время публикации обложки, временный файл больше не нужен.
/// При старте трогаем только свои старые .part (не активные записи и не локальные обложки).
fn prune_cover_parts(dir: &std::path::Path) {
  let Ok(entries) = std::fs::read_dir(dir) else { return };
  for entry in entries.flatten() {
    let name = entry.file_name();
    let Some((key, suffix)) = name.to_str().and_then(|n| n.split_once(".part-")) else { continue };
    if is_remote_cover(key) && suffix.split_once('-').is_some_and(|(pid, seq)| {
      pid.parse::<u32>().is_ok() && seq.parse::<u64>().is_ok()
    }) && entry.metadata().and_then(|m| m.modified()).ok().and_then(|t| t.elapsed().ok())
      .is_some_and(|age| age.as_secs() > 86400) {
      let _ = std::fs::remove_file(entry.path());
    }
  }
}

/// Убрать давно не открывавшиеся обложки с CDN, пока кэш больше `limit`. Вернёт, сколько удалено.
pub fn prune_covers(dir: &std::path::Path, limit: u64) -> usize {
  let mut list: Vec<(PathBuf, u64, std::time::SystemTime)> = std::fs::read_dir(dir)
    .map(|rd| {
      rd.flatten()
        .filter(|e| e.file_name().to_str().is_some_and(is_remote_cover))
        .filter_map(|e| {
          let m = e.metadata().ok()?;
          Some((e.path(), m.len(), m.modified().unwrap_or(std::time::SystemTime::UNIX_EPOCH)))
        })
        .collect()
    })
    .unwrap_or_default();
  let mut total: u64 = list.iter().map(|e| e.1).sum();
  list.sort_by_key(|e| e.2);
  let mut removed = 0;
  for (p, len, _) in list {
    if total <= limit {
      break;
    }
    if std::fs::remove_file(&p).is_ok() {
      total = total.saturating_sub(len);
      removed += 1;
    }
  }
  removed
}

/// Обложку открыли — она «свежая»: вытеснение идёт от давно не открывавшихся, а не от старых.
fn touch(p: &std::path::Path) {
  if let Ok(f) = std::fs::File::options().write(true).open(p) {
    let _ = f.set_modified(std::time::SystemTime::now());
  }
}

pub fn cover_dir() -> Option<&'static PathBuf> {
  COVER_DIR.get()
}

/// Имя файла обложки по адресу: `md5(адрес)`.
pub fn cover_key(url: &str) -> String {
  format!("{:x}", md5::compute(url.as_bytes()))
}

/// Публикуем только целый файл: параллельный WebView, локальный сервер или Пункт управления Mac
/// не должны увидеть частично записанную обложку. Кэш восстанавливается с CDN, fsync не нужен.
fn write_cover_atomic(path: &std::path::Path, write: impl FnOnce(&mut std::fs::File) -> std::io::Result<()>) -> std::io::Result<()> {
  use std::sync::atomic::{AtomicU64, Ordering};
  static NEXT: AtomicU64 = AtomicU64::new(0);
  let (tmp, mut file) = loop {
    let tmp = path.with_extension(format!("part-{}-{}", std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
    match std::fs::OpenOptions::new().write(true).create_new(true).open(&tmp) {
      Ok(file) => break (tmp, file),
      Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
      Err(e) => return Err(e),
    }
  };
  let result = write(&mut file);
  drop(file);
  result.and_then(|_| std::fs::rename(&tmp, path)).inspect_err(|_| {
    let _ = std::fs::remove_file(&tmp);
  })
}

async fn store_cover(path: PathBuf, bytes: impl AsRef<[u8]> + Send + 'static) -> std::io::Result<()> {
  // Одна операция на фоне. Если HTTP-запрос отменён, работа либо завершится, либо уберёт temp.
  use std::io::Write;
  tokio::task::spawn_blocking(move || write_cover_atomic(&path, |file| file.write_all(bytes.as_ref())))
    .await.map_err(std::io::Error::other)?
}

/// Обложку скачанного трека — в `pinned/covers`: из общего кэша обложек, если там есть, иначе с CDN
/// (только разрешённые хосты, как у `/cover`). Не вышло — трек всё равно скачан, обложка не обязательна.
pub async fn pin_cover(core: &Core, url: &str) -> anyhow::Result<()> {
  let dir = track_cache::pinned_covers_dir().ok_or_else(|| anyhow::anyhow!("нет папки"))?;
  let to = dir.join(cover_key(url));
  if to.exists() || crate::local::cover_name_from_url(url).is_some() {
    return Ok(());
  }
  if let Some(dir) = cover_dir() {
    if let Ok(bytes) = tokio::fs::read(dir.join(cover_key(url))).await {
      store_cover(to, bytes).await?;
      return Ok(());
    }
  }
  anyhow::ensure!(cover_host_allowed(url), "чужой адрес");
  let r = core.http().get(url).header("User-Agent", UA).send().await?;
  anyhow::ensure!(r.status().is_success(), "HTTP {}", r.status().as_u16());
  store_cover(to, r.bytes().await?).await?;
  Ok(())
}

/// Убрать обложки скачанного, на которые больше не ссылается ни один скачанный трек (при запуске).
pub fn prune_pinned_covers(urls: &std::collections::HashSet<String>) {
  let Some(dir) = track_cache::pinned_covers_dir() else { return };
  let keep: std::collections::HashSet<String> = urls.iter().map(|u| cover_key(u)).collect();
  let Ok(rd) = std::fs::read_dir(&dir) else { return };
  for e in rd.flatten() {
    if !e.file_name().to_str().is_some_and(|n| keep.contains(n)) {
      let _ = std::fs::remove_file(e.path());
    }
  }
}

#[derive(Deserialize)]
struct CoverQuery {
  u: String,
}

#[derive(Deserialize)]
struct RefQuery {
  #[serde(default)]
  continuation: bool,
  #[serde(rename = "ref")]
  ref_: String,
  /// Ключ сессии — нужен только локальным файлам.
  #[serde(default)]
  k: Option<String>,
}

/// Ключ сессии для локальных файлов: случайный на каждый запуск, в адрес `/file` его кладёт
/// `stream_url`. Без новых зависимостей — `RandomState` берёт случайные ключи у системы.
pub fn local_key() -> &'static str {
  static KEY: OnceLock<String> = OnceLock::new();
  KEY.get_or_init(|| {
    use std::hash::{BuildHasher, Hasher};
    let nanos = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    (0..2u8)
      .map(|i| {
        let mut h = std::collections::hash_map::RandomState::new().build_hasher();
        h.write_u128(nanos);
        h.write_u32(std::process::id());
        h.write_u8(i);
        format!("{:016x}", h.finish())
      })
      .collect()
  })
}

/// Адрес трека на этом сервере (`file` или `hls`); локальному файлу — с ключом сессии.
pub fn track_url(port: u16, kind: &str, track_ref: &str) -> String {
  let base = format!("http://127.0.0.1:{port}/{kind}?ref={}", urlencoding::encode(track_ref));
  if crate::local::is_local_ref(track_ref) {
    format!("{base}&k={}", local_key())
  } else {
    base
  }
}

/// Opaque local capability, not a provider URL or persistent recording identity.
pub fn edition_url(port: u16, ticket: &str) -> String {
  format!("http://127.0.0.1:{port}/edition?ticket={ticket}")
}

/// Откуда может прийти окно Sonar: WebView2 (`http(s)://tauri.localhost`), macOS/Linux
/// (`tauri://localhost`), а в отладке — dev-сервер Vite.
fn app_origin(origin: &str) -> bool {
  matches!(origin, "http://tauri.localhost" | "https://tauri.localhost" | "tauri://localhost")
    || (cfg!(debug_assertions) && origin == "http://localhost:5173")
}

/// CORS для данных с диска: разрешаем только окну Sonar, а не `*`.
fn app_cors(mut r: Response<Body>, headers: &HeaderMap) -> Response<Body> {
  let h = r.headers_mut();
  h.insert(header::VARY, HeaderValue::from_static("Origin"));
  if let Some(o) = headers.get(header::ORIGIN).filter(|o| o.to_str().is_ok_and(app_origin)) {
    h.insert(header::ACCESS_CONTROL_ALLOW_ORIGIN, o.clone());
    h.insert(header::ACCESS_CONTROL_EXPOSE_HEADERS, HeaderValue::from_static("Content-Length, Content-Range"));
  }
  r
}

fn local_plain(status: StatusCode, text: &'static str, headers: &HeaderMap) -> Response<Body> {
  let mut r = Response::new(Body::from(text));
  *r.status_mut() = status;
  app_cors(r, headers)
}

#[derive(Deserialize)]
struct SegQuery {
  u: String,
}

/// Запускает сервер на свободном порту и возвращает порт.
pub async fn start(core: Arc<Core>) -> std::io::Result<u16> {
  let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
  let port = listener.local_addr()?.port();
  let app = Router::new()
    .route("/file", get(file))
    .route("/edition", get(edition_file).layer(axum::middleware::from_fn(edition_no_store)))
    .route("/hls", get(hls))
    .route("/seg", get(seg))
    .route("/cover", get(cover))
    .route("/blend", get(blend_file))
    .with_state(core);
  tokio::spawn(async move {
    if let Err(e) = axum::serve(listener, app).await {
      log::error!("аудио-сервер остановился: {e}");
    }
  });
  Ok(port)
}

fn plain(status: StatusCode, text: impl Into<String>) -> Response<Body> {
  let mut r = Response::new(Body::from(text.into()));
  *r.status_mut() = status;
  cors(r)
}

fn cors(mut r: Response<Body>) -> Response<Body> {
  r.headers_mut().insert(header::ACCESS_CONTROL_ALLOW_ORIGIN, HeaderValue::from_static("*"));
  r.headers_mut().insert(header::ACCESS_CONTROL_EXPOSE_HEADERS, HeaderValue::from_static("Content-Length, Content-Range"));
  r
}

// WebKit отвергает audio/x-flac до декодирования, даже при корректном ответе 206.
// Исправляем и выдачу старого кэша, не трогая сохранённые файлы.
fn playback_mime(mime: &str) -> &str {
  let kind = mime.split_once(';').map_or(mime, |(kind, _)| kind).trim();
  if kind.eq_ignore_ascii_case("audio/x-flac") { "audio/flac" } else { mime }
}

fn media_headers(status: u16, source: &reqwest::header::HeaderMap) -> axum::http::response::Builder {
  let mut res = Response::builder().status(status);
  for h in [header::CONTENT_TYPE, header::CONTENT_LENGTH, header::CONTENT_RANGE, header::ACCEPT_RANGES] {
    if let Some(v) = source.get(h.as_str()) {
      let bytes = if h == header::CONTENT_TYPE {
        v.to_str().map(|s| playback_mime(s).as_bytes()).unwrap_or_else(|_| v.as_bytes())
      } else { v.as_bytes() };
      res = res.header(h, bytes);
    }
  }
  res
}

/// Проксирует ответ CDN: статус, нужные заголовки и тело потоком.
async fn proxy(core: &Core, url: &str, range: Option<&HeaderValue>) -> Result<Response<Body>, reqwest::Error> {
  let mut req = core.http().get(url).header("User-Agent", UA);
  if let Some(r) = range {
    req = req.header(header::RANGE, r.as_bytes());
  }
  let up = req.send().await?;
  let res = media_headers(up.status().as_u16(), up.headers());
  Ok(cors(res.body(Body::from_stream(cut_offline(up.bytes_stream()))).unwrap_or_else(|_| Response::new(Body::empty()))))
}

/// Будим даже зависшее чтение. Для tee отмена обязана быть ошибкой, иначе неполный
/// поток без Content-Length будет ошибочно завершён как целая запись.
fn cut_offline<E: Into<Box<dyn std::error::Error + Send + Sync>>>(
  body: impl futures_util::Stream<Item = Result<axum::body::Bytes, E>> + Send + 'static,
) -> impl futures_util::Stream<Item = Result<axum::body::Bytes, std::io::Error>> + Send + 'static {
  use futures_util::StreamExt;
  let state = (crate::offline::NetworkLease::new(), Box::pin(body));
  futures_util::stream::unfold(Some(state), |state| async move {
    let (mut lease, mut body) = state?;
    match lease.run(body.next()).await {
      None => Some((Err(std::io::Error::other(crate::offline::MESSAGE)), None)),
      Some(chunk) => chunk.map(|c| (c.map_err(std::io::Error::other), Some((lease, body)))),
    }
  })
}

async fn online_response(op: impl std::future::Future<Output = Response<Body>>) -> Response<Body> {
  crate::offline::NetworkLease::new().run(op).await
    .unwrap_or_else(|| plain(StatusCode::SERVICE_UNAVAILABLE, crate::offline::MESSAGE))
}

const FILE_BLOCK: usize = 64 * 1024;

/// Локальный или скачанный трек. Читаем следующий блок по мере отправки, в том числе
/// при запросе без Range. Отмена или перемотка закрывает прежний поток вместе с файлом.
async fn serve_cached(path: &std::path::Path, mime: &str, range: Option<&HeaderValue>) -> Response<Body> {
  use tokio::io::{AsyncReadExt, AsyncSeekExt};
  let mut file = match tokio::fs::File::open(path).await {
    Ok(file) => file,
    Err(e) if e.kind() == std::io::ErrorKind::NotFound => return plain(StatusCode::NOT_FOUND, "Файл не найден"),
    Err(_) => return plain(StatusCode::INTERNAL_SERVER_ERROR, "кэш не читается"),
  };
  let total = match file.metadata().await {
    Ok(m) if m.is_file() => m.len(),
    _ => return plain(StatusCode::NOT_FOUND, "Файл не найден"),
  };
  let asked = range.and_then(|h| h.to_str().ok());
  let (start, end, partial) = match track_cache::parse_range(asked, total) {
    Some((a, b)) => (a, b, true),
    None if asked.is_some() => {
      let mut r = plain(StatusCode::RANGE_NOT_SATISFIABLE, "");
      if let Ok(v) = HeaderValue::from_str(&format!("bytes */{total}")) {
        r.headers_mut().insert(header::CONTENT_RANGE, v);
      }
      return r;
    }
    None => (0, total.saturating_sub(1), false),
  };
  if start > 0 && file.seek(std::io::SeekFrom::Start(start)).await.is_err() {
    return plain(StatusCode::INTERNAL_SERVER_ERROR, "кэш не читается");
  }
  let len = if partial { (end - start + 1).min(8 * 1024 * 1024) } else { total };
  let reader = tokio_util::io::ReaderStream::with_capacity(file.take(len), FILE_BLOCK);
  let mut r = Response::new(Body::from_stream(reader));
  let h = r.headers_mut();
  h.insert(header::CONTENT_TYPE, HeaderValue::from_str(playback_mime(mime)).unwrap_or(HeaderValue::from_static("audio/mpeg")));
  h.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
  h.insert(header::CONTENT_LENGTH, HeaderValue::from(len));
  if partial {
    if let Ok(v) = HeaderValue::from_str(&format!("bytes {start}-{}/{total}", start + len.saturating_sub(1))) {
      h.insert(header::CONTENT_RANGE, v);
    }
    *r.status_mut() = StatusCode::PARTIAL_CONTENT;
  }
  cors(r)
}

/// Трек из памяти (Spotify через librespot) с поддержкой Range.
#[cfg(feature = "spotify-playback")]
fn serve_bytes(bytes: std::sync::Arc<Vec<u8>>, mime: &'static str, range: Option<&HeaderValue>) -> Response<Body> {
  let total = bytes.len() as u64;
  let asked = range.and_then(|h| h.to_str().ok());
  let (start, end, partial) = match track_cache::parse_range(asked, total) {
    Some((a, b)) => (a, b.min(total.saturating_sub(1)), true),
    None if asked.is_some() => return plain(StatusCode::RANGE_NOT_SATISFIABLE, ""),
    None => (0, total.saturating_sub(1), false),
  };
  let data = bytes.get(start as usize..=end as usize).unwrap_or_default().to_vec();
  let len = data.len() as u64;
  let mut r = Response::new(Body::from(data));
  let h = r.headers_mut();
  h.insert(header::CONTENT_TYPE, HeaderValue::from_static(mime));
  h.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
  h.insert(header::CONTENT_LENGTH, HeaderValue::from(len));
  if partial {
    if let Ok(v) = HeaderValue::from_str(&format!("bytes {start}-{end}/{total}")) {
      h.insert(header::CONTENT_RANGE, v);
    }
    *r.status_mut() = StatusCode::PARTIAL_CONTENT;
  }
  cors(r)
}

/// Как `proxy`, но если ответ — весь файл с начала, тело по пути пишется в кэш треков (выключен — в короткую
/// память, `recent_cache.rs`).
async fn proxy_cached(core: &Core, url: &str, range: Option<&HeaderValue>, track_ref: &str) -> Result<Response<Body>, reqwest::Error> {
  let mut req = core.http().get(url).header("User-Agent", UA);
  if let Some(r) = range {
    req = req.header(header::RANGE, r.as_bytes());
  }
  let up = req.send().await?;
  let status = up.status().as_u16();
  let hv = |n: header::HeaderName| up.headers().get(n.as_str()).and_then(|v| v.to_str().ok()).map(str::to_owned);
  let len: Option<u64> = hv(header::CONTENT_LENGTH).and_then(|v| v.parse().ok());
  // весь файл: 200 или 206 «bytes 0-(N-1)/N»
  let whole = status == 200
    || (status == 206
      && hv(header::CONTENT_RANGE).is_some_and(|cr| {
        let cr = cr.trim_start_matches("bytes ");
        cr.split_once('/').is_some_and(|(span, total)| span.split_once('-').is_some_and(|(a, b)| a == "0" && b.parse::<u64>().ok().map(|b| b + 1) == total.parse().ok()))
      }));
  let mime = hv(header::CONTENT_TYPE).unwrap_or_else(|| "audio/mpeg".into());
  let writer = if whole { track_cache::Writer::playback(track_ref, playback_mime(&mime), len) } else { None };
  let res = media_headers(status, up.headers());
  let Some(w) = writer else {
    return Ok(cors(res.body(Body::from_stream(cut_offline(up.bytes_stream()))).unwrap_or_else(|_| Response::new(Body::empty()))));
  };
  Ok(cors(res.body(Body::from_stream(tee(cut_offline(up.bytes_stream()), w))).unwrap_or_else(|_| Response::new(Body::empty()))))
}

/// Тело ответа, которое по пути пишется в кэш треков; дошло до конца — файл готов, оборвалось —
/// недописанный файл удалит `Drop` у `Writer`. Если длина известна, готово по последнему байту: hyper, отдав
/// Content-Length, бросает тело и до `tail` не доходит.
fn tee<E: Send + 'static>(
  body: impl futures_util::Stream<Item = Result<axum::body::Bytes, E>> + Send + 'static,
  w: track_cache::Writer,
) -> impl futures_util::Stream<Item = Result<axum::body::Bytes, E>> + Send + 'static {
  use futures_util::StreamExt;
  let w = Arc::new(Mutex::new(Some(w)));
  let w1 = w.clone();
  let body = body.map(move |chunk| {
    match &chunk {
      Ok(b) => {
        let mut slot = w1.lock().unwrap();
        if let Some(w) = slot.as_mut() {
          w.write(b);
        }
        if let Some(whole) = slot.take_if(|w| w.is_whole()) {
          whole.finish();
        }
      }
      Err(_) => drop(w1.lock().unwrap().take()),
    }
    chunk
  });
  let tail = futures_util::stream::once(async move {
    let done = w.lock().unwrap().take();
    if let Some(done) = done {
      done.finish();
    }
    Ok::<_, E>(axum::body::Bytes::new())
  });
  body.chain(tail)
}

/// YouTube Music: диапазон с `*.googlevideo.com` кусками; весь файл с начала — ещё и в кэш.
pub(crate) async fn serve_gvideo(core: &Core, url: &str, range: Option<&HeaderValue>, track_ref: &str, preview: bool) -> Response<Body> {
  let asked = range.and_then(|h| h.to_str().ok());
  match gvideo::open(&core.http(), url, asked).await {
    Ok(o) => {
      let keep = o.whole() && keeps_copy(core, track_ref, preview);
      let writer = if keep { track_cache::Writer::playback(track_ref, &o.mime, Some(o.total)) } else { None };
      let head = o.response(Body::empty());
      let body = match writer {
        Some(w) => Body::from_stream(tee(cut_offline(o.body), w)),
        None => Body::from_stream(cut_offline(o.body)),
      };
      let (parts, _) = head.into_parts();
      cors(Response::from_parts(parts, body))
    }
    Err(f) => cors(gvideo::fail_response(&f)),
  }
}

/// Куда кладём скачанный целиком трек (`track_cache`).
#[derive(Clone, Copy)]
pub enum Target {
  /// Автокэш.
  Cache,
  /// Скачанное руками.
  Pinned,
  /// Временный файл сведения (`<кэш>/blend-tmp`).
  Blend,
  /// Короткая память последних треков (`<кэш>/recent`).
  Recent,
}

fn writer(track_ref: &str, to: Target, cap: Option<u64>, mime: &str, expect: Option<u64>) -> Result<track_cache::Writer, FetchErr> {
  let w = match to {
    Target::Cache => track_cache::Writer::new(track_ref, mime, expect),
    Target::Pinned => track_cache::Writer::pinned(track_ref, mime, expect).map_err(disk_error)?,
    Target::Blend => track_cache::Writer::blend(track_ref, mime, expect),
    Target::Recent => track_cache::Writer::recent(track_ref, mime, expect),
  }
  .ok_or_else(|| failed("файл не открылся"))?;
  match cap {
    Some(c) => w.capped(c).ok_or_else(|| failed("файл больше предела")),
    None => Ok(w),
  }
}

/// Записали больше предела — бросаем (`Drop` удалит недописанное).
fn check_cap(w: &track_cache::Writer) -> Result<(), FetchErr> {
  if w.over_cap() { Err(failed("файл больше предела")) } else { Ok(()) }
}

/// Почему трек не лёг на диск.
#[derive(Debug)]
pub enum FetchErr {
  /// Такой поток не сохранить (MPEG-TS, зашифрованный HLS).
  Unsupported,
  /// Оборвали (`stop`) — не ошибка, трек можно взять снова.
  Stopped,
  /// Сеть, сервис или диск.
  Failed(String),
}

impl std::fmt::Display for FetchErr {
  fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
    match self {
      FetchErr::Unsupported => f.write_str("такой поток не сохранить"),
      FetchErr::Stopped => f.write_str("остановлено"),
      FetchErr::Failed(e) => f.write_str(e),
    }
  }
}

fn failed(e: impl std::fmt::Display) -> FetchErr {
  FetchErr::Failed(e.to_string())
}

pub(crate) fn disk_error(error: std::io::Error) -> FetchErr {
  failed(if error.kind() == std::io::ErrorKind::StorageFull {
    "no_space"
  } else {
    "файл не записался"
  })
}

/// Тело ответа — в файл, кусками (FLAC бывает за 40 МБ). `stop` обрывает: недописанный файл удалит `Drop`.
pub(crate) async fn write_body<E: std::fmt::Display>(
  mut w: track_cache::Writer,
  mut body: impl futures_util::Stream<Item = Result<axum::body::Bytes, E>> + Unpin,
  stop: &(dyn Fn() -> bool + Send + Sync),
) -> Result<(), FetchErr> {
  use futures_util::StreamExt;
  while let Some(chunk) = body.next().await {
    if stop() {
      return Err(FetchErr::Stopped);
    }
    w.write_checked(&chunk.map_err(failed)?).map_err(disk_error)?;
    check_cap(&w)?;
  }
  // отменили на последнем куске — не класть файл в кэш и индекс
  if stop() {
    return Err(FetchErr::Stopped);
  }
  if w.finish_checked().map_err(disk_error)? { Ok(()) } else { Err(failed("файл не сошёлся по размеру")) }
}

/// HLS: скачать init-кусок и все куски по порядку и склеить в один файл.
async fn write_hls(
  core: &Core,
  track_ref: &str,
  (to, cap): (Target, Option<u64>),
  playlist: &str,
  base: &url::Url,
  stop: &(dyn Fn() -> bool + Send + Sync),
) -> Result<(), FetchErr> {
  let (init, segs, mime) = track_cache::hls_parts(playlist, base).ok_or(FetchErr::Unsupported)?;
  let mut w = writer(track_ref, to, cap, mime, None)?;
  for u in init.into_iter().chain(segs) {
    if stop() {
      return Err(FetchErr::Stopped);
    }
    let r = core.http().get(&u).header("User-Agent", UA).send().await.map_err(failed)?;
    if !r.status().is_success() {
      return Err(failed(format!("CDN ответил {}", r.status())));
    }
    w.write_checked(&r.bytes().await.map_err(failed)?).map_err(disk_error)?;
    check_cap(&w)?;
  }
  // отменили на последнем куске — не класть файл в кэш и индекс
  if stop() {
    return Err(FetchErr::Stopped);
  }
  if w.finish_checked().map_err(disk_error)? { Ok(()) } else { Err(failed("файл не записался")) }
}

/// Скачать трек целиком на диск: в автокэш (`pinned` = false) или в скачанное («Скачать», `downloads.rs`).
/// Общая часть «волны офлайн» и очереди загрузок; занятость (`track_cache::claim`) — на вызывающем.
pub async fn fetch_track(core: &Core, track_ref: &str, pinned: bool, stop: &(dyn Fn() -> bool + Send + Sync)) -> Result<(), FetchErr> {
  fetch_into(core, track_ref, if pinned { Target::Pinned } else { Target::Cache }, None, stop).await
}

/// Скачать трек целиком в `to`; `cap` — предел размера в байтах (сведение, `blend.rs`).
pub async fn fetch_into(
  core: &Core,
  track_ref: &str,
  to: Target,
  cap: Option<u64>,
  stop: &(dyn Fn() -> bool + Send + Sync),
) -> Result<(), FetchErr> {
  crate::offline::NetworkLease::new()
    .run(fetch_online(core, track_ref, to, cap, stop))
    .await.unwrap_or(Err(FetchErr::Stopped))
}

async fn fetch_online(
  core: &Core,
  track_ref: &str,
  to: Target,
  cap: Option<u64>,
  stop: &(dyn Fn() -> bool + Send + Sync),
) -> Result<(), FetchErr> {
  match core.resolve_for_download(track_ref).await.map_err(failed)? {
    Source::Hls { url, .. } => {
      let up = core.http().get(&url).header("User-Agent", UA).send().await.map_err(failed)?;
      if !up.status().is_success() {
        return Err(failed(format!("CDN ответил {}", up.status())));
      }
      let base = up.url().clone();
      let text = up.text().await.map_err(failed)?;
      write_hls(core, track_ref, (to, cap), &text, &base, stop).await
    }
    Source::File { url, .. } if gvideo::is_gvideo(&url) => {
      let o = gvideo::open(&core.http(), &url, None).await.map_err(|f| failed(format!("{f:?}")))?;
      let w = writer(track_ref, to, cap, &o.mime, Some(o.total))?;
      write_body(w, o.body, stop).await
    }
    Source::File { url, .. } => {
      let up = core.http().get(&url).header("User-Agent", UA).send().await.map_err(failed)?;
      if !up.status().is_success() {
        return Err(failed(format!("CDN ответил {}", up.status())));
      }
      let mime = up.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()).unwrap_or("audio/mpeg").to_owned();
      let w = writer(track_ref, to, cap, playback_mime(&mime), up.content_length())?;
      write_body(w, Box::pin(up.bytes_stream()), stop).await
    }
  }
}

/// HLS SoundCloud в кэш при проигрывании: склеить весь трек в фоне (плейлист уже скачан). Автокэш выключен —
/// в короткую память.
async fn cache_hls(core: Arc<Core>, track_ref: String, playlist: String, base: url::Url) {
  let to = if track_cache::enabled() { Target::Cache } else { Target::Recent };
  // короткая память: трек пролистали дальше кольца — докачивать незачем
  let recent = matches!(to, Target::Recent);
  let stop = || crate::offline::is_on() || (recent && !crate::recent_cache::wanted(&track_ref));
  let work = write_hls(&core, &track_ref, (to, None), &playlist, &base, &stop);
  if let Some(Err(e)) = crate::offline::NetworkLease::new().run(work).await {
    log::info!("кэш: HLS {track_ref} не склеился — {e}");
  }
  track_cache::release(&track_ref);
}

/// Поколение заказа «волна офлайн»: новый заказ отменяет недокачанный старый.
static PREFETCH_GEN: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// Отменить идущую подкачку (включили офлайн-режим): следующий трек заказ уже не возьмёт.
pub fn cancel_prefetch() {
  PREFETCH_GEN.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
}

/// «Волна офлайн» (Система → Хранилище): заранее скачать следующие треки волны в кэш треков, по
/// одному, чтобы не забивать сеть. Только при включённом кэше; уже лежащие на диске — мимо.
pub async fn prefetch(core: Arc<Core>, refs: Vec<String>) {
  use std::sync::atomic::Ordering;
  let ticket = PREFETCH_GEN.fetch_add(1, Ordering::SeqCst) + 1;
  // офлайн включили или пришёл новый заказ — обрываем посреди трека
  let stop = move || crate::offline::is_on() || PREFETCH_GEN.load(Ordering::SeqCst) != ticket;
  for r in refs {
    if stop() || !track_cache::enabled() {
      return;
    }
    // локальный файл и так на диске
    if crate::local::is_local_ref(&r) || !track_cache::claim(&r) {
      continue;
    }
    if let Err(e) = fetch_track(&core, &r, false, &stop).await {
      log::info!("волна офлайн: {r} — {e}");
    }
    track_cache::release(&r);
  }
}

/// Локальный файл: путь — только из индекса, ref из запроса путём не становится; без ключа
/// сессии — 403.
async fn local_file(core: &Core, q: &RefQuery, headers: &HeaderMap) -> Response<Body> {
  if q.k.as_deref() != Some(local_key()) {
    return local_plain(StatusCode::FORBIDDEN, "нет ключа", headers);
  }
  let Some(path) = core.local.get(&q.ref_) else { return local_plain(StatusCode::NOT_FOUND, "Файл не найден", headers) };
  let mut r = serve_cached(&path, crate::local::audio_mime(&path), headers.get(header::RANGE)).await;
  r.headers_mut().remove(header::ACCESS_CONTROL_ALLOW_ORIGIN);
  r.headers_mut().remove(header::ACCESS_CONTROL_EXPOSE_HEADERS);
  app_cors(r, headers)
}

/// Временный файл сведения (`blend.rs`): только с диска, в сеть не ходит.
async fn blend_file(Query(q): Query<RefQuery>, headers: HeaderMap) -> Response<Body> {
  match track_cache::blend_lookup(&q.ref_) {
    Some((path, mime, _)) => serve_cached(&path, &mime, headers.get(header::RANGE)).await,
    None => plain(StatusCode::NOT_FOUND, "Файл не найден"),
  }
}

// Include extractor failures and all successful/error media replies. A
// browser or intermediary must never reuse this process-local capability.
async fn edition_no_store(request: axum::extract::Request, next: axum::middleware::Next) -> Response<Body> {
  let mut response = next.run(request).await;
  response.headers_mut().insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
  response
}

#[derive(Deserialize)]
struct EditionQuery { ticket: String }

/// A confirmed alternate must not enter the normal cache/alias route. All
/// range requests resolve the same exact provider recording under current rights.
async fn edition_file(State(core): State<Arc<Core>>, Query(q): Query<EditionQuery>, headers: HeaderMap) -> Response<Body> {
  if headers.get(header::ORIGIN).is_some_and(|o| !o.to_str().is_ok_and(app_origin))
    || !core.edition_ticket_current(&q.ticket) {
    return local_plain(StatusCode::FORBIDDEN, "Редакция больше недоступна", &headers);
  }
  let mut response = online_response(async {
    for fresh in [false, true] {
      let url = match core.resolve_edition_ticket(&q.ticket, fresh).await {
        Ok(Source::File { url, .. }) => url,
        _ => return plain(StatusCode::BAD_GATEWAY, "Редакция больше недоступна"),
      };
      match proxy(&core, &url, headers.get(header::RANGE)).await {
        Ok(r) if !core.edition_ticket_current(&q.ticket) => {
          drop(r);
          return plain(StatusCode::FORBIDDEN, "Редакция больше недоступна");
        }
        Ok(r) if !fresh && retry_status(r.status()) => continue,
        Ok(r) if matches!(r.status(), StatusCode::OK | StatusCode::PARTIAL_CONTENT) => return edition_body(core.clone(), q.ticket.clone(), r),
        Ok(r) if r.status() == StatusCode::RANGE_NOT_SATISFIABLE => {
          let mut out = Response::builder().status(StatusCode::RANGE_NOT_SATISFIABLE);
          if let Some(range) = r.headers().get(header::CONTENT_RANGE) { out = out.header(header::CONTENT_RANGE, range); }
          return out.body(Body::empty()).unwrap_or_else(|_| Response::new(Body::empty()));
        }
        Ok(_) | Err(_) => return plain(StatusCode::BAD_GATEWAY, "Редакция больше недоступна"),
      }
    }
    plain(StatusCode::BAD_GATEWAY, "Редакция больше недоступна")
  }).await;
  response.headers_mut().remove(header::ACCESS_CONTROL_ALLOW_ORIGIN);
  response.headers_mut().remove(header::ACCESS_CONTROL_EXPOSE_HEADERS);
  app_cors(response, &headers)
}

/// Never deliver bytes from a revoked profile/preference, including when a
/// request was open before the provider or current profile changed.
fn edition_body(core: Arc<Core>, ticket: String, response: Response<Body>) -> Response<Body> {
  use futures_util::StreamExt;
  let (parts, body) = response.into_parts();
  let state = (core, ticket, body.into_data_stream());
  let checked = futures_util::stream::unfold(Some(state), |state| async move {
    let (core, ticket, mut body) = state?;
    if !core.edition_ticket_current(&ticket) {
      return Some((Err(std::io::Error::other("Редакция больше недоступна")), None));
    }
    let item = body.next().await?;
    if !core.edition_ticket_current(&ticket) {
      return Some((Err(std::io::Error::other("Редакция больше недоступна")), None));
    }
    match item {
      Ok(bytes) if bytes.is_empty() => Some((Ok(bytes), Some((core, ticket, body)))),
      Ok(bytes) if core.touch_edition_ticket(&ticket) => Some((Ok(bytes), Some((core, ticket, body)))),
      Ok(_) => Some((Err(std::io::Error::other("Редакция больше недоступна")), None)),
      Err(_) => Some((Err(std::io::Error::other("Редакция больше недоступна")), None)),
    }
  });
  Response::from_parts(parts, Body::from_stream(checked))
}

async fn file(State(core): State<Arc<Core>>, Query(q): Query<RefQuery>, headers: HeaderMap) -> Response<Body> {
  if crate::local::is_local_ref(&q.ref_) {
    return local_file(&core, &q, &headers).await;
  }
  let range = headers.get(header::RANGE);
  // трек уже на диске — без сети
  if !q.continuation && let Some((path, mime, _)) = track_cache::lookup(&q.ref_) {
    return serve_cached(&path, &mime, range).await;
  }
  online_response(file_online(core, q, range)).await
}

/// Класть ли проигранное на диск под ref трека. Отрывок — нет: он сыграл бы потом как целый трек. Замену после
/// сбоя — тоже: «Вернуть» должен дойти до своего потока.
fn keeps_copy(core: &Core, track_ref: &str, preview: bool) -> bool {
  track_cache::writes() && !preview && !core.fallback.routed_after_failure(track_ref)
}

async fn file_online(core: Arc<Core>, q: RefQuery, range: Option<&HeaderValue>) -> Response<Body> {
  let from_start = range.is_none_or(|r| r.as_bytes() == b"bytes=0-");
  for fresh in [false, true] {
    let (url, preview) = match core.resolve_marked(&q.ref_, fresh).await {
      Ok((Source::File { url, .. }, preview)) => (url, preview),
      Ok((Source::Hls { .. }, _)) => return plain(StatusCode::BAD_REQUEST, "этот трек — HLS, нужен /hls"),
      // повтор — только YouTube Music (новая visitorData); у остальных ошибка не временная
      Err(e) if !fresh && crate::services::retries_resolve(&q.ref_) => {
        log::warn!("поток {}: {e}; пробую ещё раз", q.ref_);
        continue;
      }
      Err(e) => {
        if fresh {
          log::error!("поток {}: {e}", q.ref_);
        } else {
          log::warn!("поток {}: {e}", q.ref_);
        }
        return plain(StatusCode::BAD_GATEWAY, e.to_string());
      }
    };
    #[cfg(feature = "spotify-playback")]
    if let Some(id) = url.strip_prefix(crate::spotify_play::SCHEME) {
      return match core.spotify_ogg(id).await {
        Ok((bytes, _)) => serve_bytes(bytes, "audio/ogg", range),
        Err(e) => plain(StatusCode::BAD_GATEWAY, e.to_string()),
      };
    }
    let res = if gvideo::is_gvideo(&url) {
      Ok(serve_gvideo(&core, &url, range, &q.ref_, preview).await)
    } else if from_start && keeps_copy(&core, &q.ref_, preview) {
      proxy_cached(&core, &url, range, &q.ref_).await
    } else {
      proxy(&core, &url, range).await
    };
    match res {
      // 403/410 — ссылка протухла, 5xx — сбой CDN: один раз берём новую
      Ok(r) if !fresh && retry_status(r.status()) => {
        log::warn!("поток {}: CDN ответил {}, беру ссылку заново", q.ref_, r.status().as_u16());
        continue;
      }
      Ok(r) => {
        log_cdn_status(&q.ref_, r.status());
        return r;
      }
      // без адреса: в ссылке подпись CDN
      Err(e) => {
        let e = e.without_url();
        log::error!("поток {}: {e}", q.ref_);
        return plain(StatusCode::BAD_GATEWAY, e.to_string());
      }
    }
  }
  plain(StatusCode::BAD_GATEWAY, "поток недоступен")
}

/// Обложки YouTube Music — только их хосты, а не весь `*.googleusercontent.com` (там и Диск, и Сайты).
fn yt_cover_host(h: &str) -> bool {
  matches!(h, "lh3.googleusercontent.com" | "lh4.googleusercontent.com" | "lh5.googleusercontent.com" | "lh6.googleusercontent.com")
    || matches!(h, "yt3.googleusercontent.com" | "yt3.ggpht.com" | "i.ytimg.com")
    || (h.starts_with('i') && h.ends_with(".ytimg.com") && h[1..h.len() - ".ytimg.com".len()].chars().all(|c| c.is_ascii_digit()))
}

/// Ответ CDN в журнал: 416 — обычный конец диапазона (перемотка, проба за концом файла), не ошибка.
fn log_cdn_status(track_ref: &str, s: StatusCode) {
  match s.as_u16() {
    416 => log::debug!("поток {track_ref}: CDN ответил 416"),
    400..=599 => log::error!("поток {track_ref}: CDN ответил {}", s.as_u16()),
    _ => {}
  }
}

/// Ответ CDN, после которого ссылку стоит взять заново (один раз).
fn retry_status(s: StatusCode) -> bool {
  matches!(s.as_u16(), 403 | 404 | 410) || s.is_server_error()
}

async fn hls(State(core): State<Arc<Core>>, Query(q): Query<RefQuery>) -> Response<Body> {
  online_response(hls_online(core, q)).await
}

async fn hls_online(core: Arc<Core>, q: RefQuery) -> Response<Body> {
  for fresh in [false, true] {
    let (url, preview) = match core.resolve_marked(&q.ref_, fresh).await {
      Ok((Source::Hls { url, .. }, preview)) => (url, preview),
      Ok((Source::File { .. }, _)) => return plain(StatusCode::BAD_REQUEST, "этот трек — файл, нужен /file"),
      Err(e) => return plain(StatusCode::BAD_GATEWAY, e.to_string()),
    };
    let up = match core.http().get(&url).header("User-Agent", UA).send().await {
      Ok(r) => r,
      Err(e) => return plain(StatusCode::BAD_GATEWAY, e.to_string()),
    };
    if !up.status().is_success() {
      if !fresh {
        continue;
      }
      return plain(StatusCode::BAD_GATEWAY, format!("CDN ответил {}", up.status()));
    }
    let base = up.url().clone();
    let text = up.text().await.unwrap_or_default();
    // кэш треков (или короткая память): в фоне скачать и склеить весь трек, в следующий раз он сыграет файлом с диска
    if keeps_copy(&core, &q.ref_, preview) && track_cache::claim(&q.ref_) {
      tokio::spawn(cache_hls(core.clone(), q.ref_.clone(), text.clone(), base.clone()));
    }
    let mut r = Response::new(Body::from(rewrite_m3u8(&text, &base)));
    r.headers_mut().insert(header::CONTENT_TYPE, HeaderValue::from_static("application/vnd.apple.mpegurl"));
    r.headers_mut().insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    return cors(r);
  }
  plain(StatusCode::BAD_GATEWAY, "поток недоступен")
}

fn host_of(u: &str) -> Option<String> {
  url::Url::parse(u).ok().and_then(|u| u.host_str().map(str::to_owned))
}

/// Хосты, с которых `/seg` берёт куски HLS: только CDN SoundCloud — не открытый прокси.
pub fn seg_host_allowed(u: &str) -> bool {
  host_of(u).is_some_and(|h| h.ends_with(".sndcdn.com") || h.ends_with(".soundcloud.cloud"))
}

async fn seg(State(core): State<Arc<Core>>, Query(q): Query<SegQuery>, headers: HeaderMap) -> Response<Body> {
  if !seg_host_allowed(&q.u) {
    return plain(StatusCode::FORBIDDEN, "чужой адрес");
  }
  online_response(async {
    match proxy(&core, &q.u, headers.get(header::RANGE)).await {
      Ok(r) => r,
      Err(e) => plain(StatusCode::BAD_GATEWAY, e.to_string()),
    }
  }).await
}

/// Хосты картинок, которые можно отдавать через `/cover` (не открытый прокси).
pub fn cover_host_allowed(u: &str) -> bool {
  url::Url::parse(u)
    .ok()
    .filter(|u| u.scheme() == "https")
    .and_then(|u| {
      u.host_str().map(|h| {
        h.ends_with(".sndcdn.com")
          || h == "avatars.yandex.net"
          || h.ends_with(".yandex.net")
          || h.ends_with(".genius.com")
          || yt_cover_host(h)
          // обложки треков VK, что остались в медиатеке (сам VK убран 2026-11-25)
          || h.ends_with(".userapi.com")
          || h.ends_with(".vkuserphoto.ru")
          // обложки и аватары Spotify
          || h == "i.scdn.co"
          || h == "mosaic.scdn.co"
          || h.ends_with(".spotifycdn.com")
      })
    })
    .unwrap_or(false)
}

/// Обложка локального файла (`sonarcover://…/local-<sha1>.<ext>`) — из кэша обложек.
fn local_cover(name: &str, headers: &HeaderMap) -> Response<Body> {
  match cover_dir().and_then(|d| crate::local::read_cover(d, name)) {
    Some((bytes, mime)) => {
      let mut r = Response::new(Body::from(bytes));
      r.headers_mut().insert(header::CONTENT_TYPE, HeaderValue::from_static(mime));
      app_cors(r, headers)
    }
    None => local_plain(StatusCode::NOT_FOUND, "нет обложки", headers),
  }
}

async fn cover(State(core): State<Arc<Core>>, Query(q): Query<CoverQuery>, headers: HeaderMap) -> Response<Body> {
  if let Some(name) = crate::local::cover_name_from_url(&q.u) {
    return local_cover(name, &headers);
  }
  if !cover_host_allowed(&q.u) {
    return plain(StatusCode::FORBIDDEN, "чужой адрес");
  }
  let path = cover_dir().map(|d| d.join(cover_key(&q.u)));
  let image = |bytes: Vec<u8>| {
    let mut r = Response::new(Body::from(bytes));
    r.headers_mut().insert(header::CONTENT_TYPE, HeaderValue::from_static("image/jpeg"));
    r.headers_mut().insert(header::CACHE_CONTROL, HeaderValue::from_static("max-age=604800"));
    cors(r)
  };
  if let Some(p) = &path {
    if let Ok(bytes) = tokio::fs::read(p).await {
      let p = p.clone();
      tokio::task::spawn_blocking(move || touch(&p));
      return image(bytes);
    }
  }
  // обложка скачанного трека: лежит отдельно, общий предел обложек её не вытесняет
  if let Some(p) = track_cache::pinned_covers_dir().map(|d| d.join(cover_key(&q.u))) {
    if let Ok(bytes) = tokio::fs::read(p).await {
      return image(bytes);
    }
  }
  let res = match core.http().get(&q.u).header("User-Agent", UA).send().await {
    Ok(r) if r.status().is_success() => r,
    Ok(r) => return plain(StatusCode::BAD_GATEWAY, format!("HTTP {}", r.status().as_u16())),
    Err(e) => return plain(StatusCode::BAD_GATEWAY, e.to_string()),
  };
  match res.bytes().await {
    Ok(b) => {
      if let Some(p) = &path {
        if store_cover(p.clone(), b.clone()).await.is_ok()
          && COVER_WRITES.fetch_add(1, std::sync::atomic::Ordering::Relaxed) % COVER_PRUNE_EVERY == COVER_PRUNE_EVERY - 1
        {
          if let Some(d) = cover_dir() {
            tokio::task::spawn_blocking(move || prune_covers(d, COVER_CACHE_LIMIT));
          }
        }
      }
      image(b.to_vec())
    }
    Err(e) => plain(StatusCode::BAD_GATEWAY, e.to_string()),
  }
}

fn seg_url(raw: &str, base: &url::Url) -> String {
  let abs = base.join(raw).map(|u| u.to_string()).unwrap_or_else(|_| raw.to_owned());
  format!("/seg?u={}", urlencoding::encode(&abs))
}

/// Ссылки на куски (строки без `#`) и `URI="…"` в тегах → `/seg?u=…` на этом же сервере.
pub fn rewrite_m3u8(text: &str, base: &url::Url) -> String {
  let mut out = String::with_capacity(text.len() * 2);
  for line in text.lines() {
    let t = line.trim();
    if t.is_empty() {
      out.push('\n');
      continue;
    }
    if !t.starts_with('#') {
      out.push_str(&seg_url(t, base));
    } else if let Some(start) = t.find("URI=\"") {
      let from = start + 5;
      match t[from..].find('"') {
        Some(len) => {
          out.push_str(&t[..from]);
          out.push_str(&seg_url(&t[from..from + len], base));
          out.push_str(&t[from + len..]);
        }
        None => out.push_str(t),
      }
    } else {
      out.push_str(t);
    }
    out.push('\n');
  }
  out
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn cover_file_is_published_whole_and_failed_stage_keeps_previous_cache() {
    use std::io::Write;
    let dir = crate::local::fixtures::temp_dir("atomic-cover");
    let path = dir.join(cover_key("https://example.invalid/synthetic"));
    write_cover_atomic(&path, |file| {
      file.write_all(b"first")?;
      assert!(!path.exists());
      file.write_all(b" complete")
    }).unwrap();
    assert_eq!(std::fs::read(&path).unwrap(), b"first complete");
    write_cover_atomic(&path, |file| {
      file.write_all(b"second")?;
      assert_eq!(std::fs::read(&path).unwrap(), b"first complete");
      file.write_all(b" complete")
    }).unwrap();
    assert_eq!(std::fs::read(&path).unwrap(), b"second complete");
    assert!(write_cover_atomic(&path, |file| {
      file.write_all(b"partial")?;
      Err(std::io::Error::other("synthetic write failure"))
    }).is_err());
    assert_eq!(std::fs::read(&path).unwrap(), b"second complete");
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 1);
    // Ошибка переименования также не оставляет .part и не заменяет чужой каталог.
    let directory = dir.join("destination");
    std::fs::create_dir(&directory).unwrap();
    assert!(write_cover_atomic(&directory, |file| file.write_all(b"complete")).is_err());
    assert!(directory.is_dir());
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 2);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn cover_part_cleanup_only_removes_abandoned_remote_stages() {
    let dir = crate::local::fixtures::temp_dir("abandoned-cover");
    let key = cover_key("synthetic");
    let abandoned = dir.join(format!("{key}.part-1-2"));
    let active = dir.join(format!("{key}.part-1-3"));
    let unrelated = dir.join("local-cover.part-1-2");
    let final_cover = dir.join(key);
    for path in [&active, &abandoned, &unrelated, &final_cover] {
      std::fs::write(path, b"fixture").unwrap();
    }
    for path in [&abandoned, &unrelated, &final_cover] {
      std::fs::File::options().write(true).open(path).unwrap().set_modified(std::time::UNIX_EPOCH).unwrap();
    }
    prune_cover_parts(&dir);
    assert!(!abandoned.exists());
    for path in [&active, &unrelated, &final_cover] { assert!(path.exists()); }
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn flac_cdn_headers_keep_ranges_and_other_formats() {
    for (incoming, out) in [
      ("audio/x-flac", "audio/flac"),
      ("Audio/X-FLAC; codecs=flac", "audio/flac"),
      ("audio/flac", "audio/flac"),
      ("audio/mp4; codecs=\"mp4a.40.2\"", "audio/mp4; codecs=\"mp4a.40.2\""),
      ("audio/x-flac-other", "audio/x-flac-other"),
    ] {
      let mut headers = reqwest::header::HeaderMap::new();
      headers.insert("content-type", incoming.parse().unwrap());
      headers.insert("content-length", "2".parse().unwrap());
      headers.insert("content-range", "bytes 0-1/21987".parse().unwrap());
      headers.insert("accept-ranges", "bytes".parse().unwrap());
      let res = media_headers(206, &headers).body(()).unwrap();
      assert_eq!(res.status(), 206);
      assert_eq!(res.headers()[header::CONTENT_TYPE], out);
      assert_eq!(res.headers()[header::CONTENT_LENGTH], "2");
      assert_eq!(res.headers()[header::CONTENT_RANGE], "bytes 0-1/21987");
      assert_eq!(res.headers()[header::ACCEPT_RANGES], "bytes");
    }
  }

  #[tokio::test]
  async fn old_flac_cache_serves_the_original_bytes_with_a_webkit_mime() {
    let dir = crate::local::fixtures::temp_dir("flac-mime");
    let path = dir.join("test.audio");
    std::fs::write(&path, b"fLaC").unwrap();
    let part = serve_cached(&path, "audio/x-flac", Some(&HeaderValue::from_static("bytes=0-1"))).await;
    assert_eq!(part.status(), 206);
    assert_eq!(part.headers()[header::CONTENT_TYPE], "audio/flac");
    assert_eq!(part.headers()[header::CONTENT_RANGE], "bytes 0-1/4");
    assert_eq!(&axum::body::to_bytes(part.into_body(), 2).await.unwrap()[..], b"fL");
    assert_eq!(std::fs::read(&path).unwrap(), b"fLaC");
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[tokio::test]
  async fn authorized_edition_range_seek_and_revocation_never_cache() {
    use crate::offline::{set_on, tests::FLAG};
    use futures_util::StreamExt;
    let _lock = FLAG.lock().unwrap_or_else(|p| p.into_inner());
    set_on(false);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let upstream = listener.local_addr().unwrap();
    let requests = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let observed = requests.clone();
    let router = Router::new().route("/synthetic", get(move |headers: HeaderMap| {
      let observed = observed.clone();
      async move {
        observed.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        let (body, range) = match headers.get(header::RANGE).and_then(|h| h.to_str().ok()) {
          Some("bytes=0-2") => ("abc", "bytes 0-2/6"),
          Some("bytes=3-5") => ("def", "bytes 3-5/6"),
          Some("bytes=99-") => return Response::builder().status(500).body(Body::from("fixture error")).unwrap(),
          Some("bytes=0-0") => return Response::builder().status(200).body(Body::empty()).unwrap(),
          _ => return Response::builder().status(416).header(header::CONTENT_RANGE, "bytes */6").body(Body::from("fixture error")).unwrap(),
        };
        Response::builder().status(206)
          .header(header::CONTENT_TYPE, "audio/wav")
          .header(header::CONTENT_LENGTH, "3")
          .header(header::CONTENT_RANGE, range)
          .header(header::ACCEPT_RANGES, "bytes")
          .header(header::CACHE_CONTROL, "public, max-age=3600")
          .body(Body::from(body)).unwrap()
      }
    }));
    let upstream_task = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let core = Arc::new(Core::new_empty_for_tests());
    core.stub_own("ym:2", Source::File { url: format!("http://{upstream}/synthetic"), quality: "test".into() }, false);
    let ticket = core.issue_edition_route("ym:1", "ym:2", core.ym_generation(),
      crate::account::playback_generation(), core.edition_route_revision()).unwrap();
    let port = start(core.clone()).await.unwrap();
    let client = reqwest::Client::builder().no_proxy().build().unwrap();
    let url = edition_url(port, &ticket);
    for (range, expected_range, bytes) in [("bytes=0-2", "bytes 0-2/6", b"abc"), ("bytes=3-5", "bytes 3-5/6", b"def")] {
      let r = client.get(&url).header("Range", range).send().await.unwrap();
      assert_eq!(r.status(), 206);
      assert_eq!(r.headers()["cache-control"], "no-store");
      assert_eq!(r.headers()["content-range"], expected_range);
      assert_eq!(r.headers()["content-length"], "3");
      assert_eq!(r.headers()["accept-ranges"], "bytes");
      assert_eq!(r.bytes().await.unwrap().as_ref(), bytes);
    }
    let expiry = core.edition_ticket_expiry(&ticket).unwrap();
    let invalid = client.get(&url).header("Range", "bytes=6-").send().await.unwrap();
    assert_eq!(invalid.status(), 416);
    assert_eq!(invalid.headers()["cache-control"], "no-store");
    assert_eq!(invalid.headers()["content-range"], "bytes */6");
    assert!(invalid.bytes().await.unwrap().is_empty());
    let upstream_error = client.get(&url).header("Range", "bytes=99-").send().await.unwrap();
    assert_eq!(upstream_error.status(), 502);
    assert_eq!(upstream_error.headers()["cache-control"], "no-store");
    let empty = client.get(&url).header("Range", "bytes=0-0").send().await.unwrap();
    assert_eq!(empty.status(), 200);
    assert!(empty.bytes().await.unwrap().is_empty());
    assert_eq!(core.edition_ticket_expiry(&ticket), Some(expiry));

    // The response body itself must refuse any bytes after its capability
    // becomes invalid, even if the request has already received headers.
    let data = futures_util::stream::iter([Ok::<_, std::io::Error>(axum::body::Bytes::from_static(b"first")),
      Ok(axum::body::Bytes::from_static(b"second"))]);
    let response = edition_body(core.clone(), ticket.clone(), Response::new(Body::from_stream(data)));
    let mut body = response.into_body().into_data_stream();
    assert_eq!(body.next().await.unwrap().unwrap().as_ref(), b"first");
    core.invalidate_edition_preference();
    assert!(body.next().await.unwrap().is_err());
    let r = client.get(&url).header("Range", "bytes=0-2").send().await.unwrap();
    assert_eq!(r.status(), 403);
    assert_eq!(r.headers()["cache-control"], "no-store");
    let r = client.get(format!("http://127.0.0.1:{port}/edition")).send().await.unwrap();
    assert!(!r.status().is_success());
    assert_eq!(r.headers()["cache-control"], "no-store");
    assert_eq!(requests.load(std::sync::atomic::Ordering::SeqCst), 6);
    upstream_task.abort();
  }

  #[tokio::test]
  async fn offline_interrupts_stalled_headers_and_body_even_after_reconnect() {
    use crate::offline::{set_on, tests::FLAG};
    use futures_util::{stream, StreamExt};
    let _lock = FLAG.lock().unwrap_or_else(|p| p.into_inner());
    set_on(false);
    let pending = stream::pending::<Result<axum::body::Bytes, std::io::Error>>();
    let mut body = Box::pin(cut_offline(pending));
    let mut headers = Box::pin(online_response(std::future::pending()));
    assert!(futures_util::poll!(headers.as_mut()).is_pending());
    assert!(futures_util::poll!(body.next()).is_pending());
    set_on(true);
    let mut during = crate::offline::NetworkLease::new();
    set_on(false);
    let deadline = std::time::Duration::from_millis(500);
    assert_eq!(tokio::time::timeout(deadline, headers).await.unwrap().status(), StatusCode::SERVICE_UNAVAILABLE);
    let err = tokio::time::timeout(deadline, body.next()).await.unwrap().unwrap().unwrap_err();
    assert_eq!(err.to_string(), crate::offline::MESSAGE);
    assert!(body.next().await.is_none());
    assert!(during.run(async { panic!("отложенное обращение из офлайна") }).await.is_none());
    assert_eq!(crate::offline::NetworkLease::new().run(async { 42 }).await, Some(42));
  }

  /// Сквозная проверка сервера: `SC_CLIENT_ID=… cargo test live_server -- --ignored --nocapture`.
  #[tokio::test]
  #[ignore]
  async fn live_server_hls() {
    let creds = crate::providers::soundcloud::Creds { client_id: std::env::var("SC_CLIENT_ID").unwrap(), oauth_token: None };
    let core = Arc::new(Core::with_soundcloud(creds));
    let port = start(core.clone()).await.unwrap();
    let track = &core.search("lil peep", "sc", 3).await.unwrap()[0];
    let http = reqwest::Client::new();
    let base = format!("http://127.0.0.1:{port}");
    let m3u8 = http.get(format!("{base}/hls?ref={}", track.ref_)).send().await.unwrap();
    assert_eq!(m3u8.headers()["access-control-allow-origin"], "*");
    let text = m3u8.text().await.unwrap();
    let seg = text.lines().find(|l| l.starts_with("/seg")).expect("в плейлисте нет кусков");
    let r = http.get(format!("{base}{seg}")).send().await.unwrap();
    assert!(r.status().is_success(), "кусок: {}", r.status());
    let bytes = r.bytes().await.unwrap();
    println!("{} — {}: кусок {} байт", track.artist, track.title, bytes.len());
    assert!(bytes.len() > 10_000);
  }

  fn indexed_core(path: &std::path::Path) -> (Arc<Core>, String) {
    let core = Core::new_empty_for_tests();
    let r = crate::local::local_ref(path);
    core.local.replace(&[crate::store::LocalFile {
      ref_: r.clone(),
      path: path.to_string_lossy().into_owned(),
      mtime: 0,
      size: 0,
      title: "T".into(),
      artist: String::new(),
      album: None,
      duration_ms: 0,
      cover_path: None, fingerprint: None,
    }]);
    (Arc::new(core), r)
  }

  #[tokio::test]
  async fn large_file_streams_incrementally_and_seek_reopens_only_requested_bytes() {
    use futures_util::StreamExt;
    use std::io::{Seek, Write};
    let dir = crate::local::fixtures::temp_dir("stream-blocks");
    let path = dir.join("test.wav");
    let total = 64 * 1024 * 1024;
    let mut file = std::fs::File::create(&path).unwrap();
    file.seek(std::io::SeekFrom::Start(total - 4)).unwrap();
    file.write_all(b"tail").unwrap();
    drop(file);

    let response = serve_cached(&path, "audio/wav", None).await;
    assert_eq!(response.status(), 200);
    assert_eq!(response.headers()[header::CONTENT_LENGTH], total.to_string());
    let mut stream = response.into_body().into_data_stream();
    for _ in 0..2 {
      let data = stream.next().await.unwrap().unwrap();
      assert!((1..=FILE_BLOCK).contains(&data.len()));
    }
    drop(stream);
    let part = serve_cached(&path, "audio/wav", Some(&HeaderValue::from_static("bytes=1-"))).await;
    assert_eq!(part.headers()[header::CONTENT_RANGE], format!("bytes 1-8388608/{total}"));
    drop(part);
    let tail = serve_cached(&path, "audio/wav", Some(&HeaderValue::from_static("bytes=-4"))).await;
    assert_eq!(tail.status(), 206);
    assert_eq!(axum::body::to_bytes(tail.into_body(), 4).await.unwrap().as_ref(), b"tail");
    let invalid = serve_cached(&path, "audio/wav", Some(&HeaderValue::from_static("bytes=-0"))).await;
    assert_eq!(invalid.status(), 416);
    std::fs::write(&path, []).unwrap();
    let empty = serve_cached(&path, "audio/wav", None).await;
    assert_eq!(empty.headers()[header::CONTENT_LENGTH], "0");
    assert!(axum::body::to_bytes(empty.into_body(), 1).await.unwrap().is_empty());
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[tokio::test]
  async fn local_file_served_with_range_only_from_index() {
    use crate::local::fixtures::{temp_dir, wav_bytes, write_wav};
    let dir = temp_dir("stream");
    let path = dir.join("song.wav");
    write_wav(&path, 500);
    let bytes = wav_bytes(500);
    let (core, r) = indexed_core(&path);
    let port = start(core).await.unwrap();
    let http = reqwest::Client::new();
    let base = format!("http://127.0.0.1:{port}");

    let url = track_url(port, "file", &r);
    assert!(url.ends_with(&format!("&k={}", local_key())));
    let res = http.get(&url).header("Range", "bytes=10-19").header("Origin", "http://tauri.localhost").send().await.unwrap();
    assert_eq!(res.status(), 206);
    assert_eq!(res.headers()["access-control-allow-origin"], "http://tauri.localhost");
    assert_eq!(res.headers()["content-type"], "audio/wav");
    assert_eq!(res.headers()["content-range"], format!("bytes 10-19/{}", bytes.len()).as_str());
    assert_eq!(res.bytes().await.unwrap().as_ref(), &bytes[10..20]);

    // чужая страница: CORS ей не открыт, а без ключа файла нет вовсе
    let res = http.get(&url).header("Origin", "https://evil.example").send().await.unwrap();
    assert_eq!(res.status(), 200);
    assert!(res.headers().get("access-control-allow-origin").is_none());
    assert_eq!(res.bytes().await.unwrap().len(), bytes.len());
    assert_eq!(http.get(format!("{base}/file?ref={r}")).send().await.unwrap().status(), 403);
    assert_eq!(http.get(format!("{base}/file?ref={r}&k=0")).send().await.unwrap().status(), 403);

    // не из индекса — 404, путь в ref не читается
    let key = local_key();
    let fake = format!("local:{}", "0".repeat(40));
    assert_eq!(http.get(format!("{base}/file?ref={fake}&k={key}")).send().await.unwrap().status(), 404);
    let sneaky = format!("{base}/file?ref=local:{}&k={key}", urlencoding_path(&path));
    assert_eq!(http.get(sneaky).send().await.unwrap().status(), 404);

    // файл удалили — 404
    std::fs::remove_file(&path).unwrap();
    assert_eq!(http.get(&url).send().await.unwrap().status(), 404);
    let _ = std::fs::remove_dir_all(dir);
  }

  fn urlencoding_path(p: &std::path::Path) -> String {
    url::form_urlencoded::byte_serialize(p.to_string_lossy().as_bytes()).collect()
  }

  #[tokio::test]
  async fn foreign_cover_urls_still_refused() {
    let core = Arc::new(Core::new_empty_for_tests());
    let port = start(core).await.unwrap();
    let http = reqwest::Client::new();
    let base = format!("http://127.0.0.1:{port}");
    let ask = |u: String| {
      let http = http.clone();
      let base = base.clone();
      async move {
        let q: String = url::form_urlencoded::byte_serialize(u.as_bytes()).collect();
        http.get(format!("{base}/cover?u={q}")).send().await.unwrap().status().as_u16()
      }
    };
    assert_eq!(ask(crate::local::cover_url("../sonar.db")).await, 403);
    assert_eq!(ask("file:///etc/passwd".into()).await, 403);
    // имя правильное, но такой обложки нет — 404, не чтение чего попало
    assert_eq!(ask(crate::local::cover_url(&format!("local-{}.jpg", "e".repeat(40)))).await, 404);
  }

  #[test]
  fn retries_expired_links_and_cdn_failures_only() {
    for s in [403, 404, 410, 500, 502, 503] {
      assert!(retry_status(StatusCode::from_u16(s).unwrap()), "{s}");
    }
    for s in [200, 206, 400, 416] {
      assert!(!retry_status(StatusCode::from_u16(s).unwrap()), "{s}");
    }
  }

  /// YouTube Music через аудио-сервер: Range за пределами первого мегабайта и весь файл кусками.
  #[tokio::test]
  #[ignore = "живой YouTube Music (гостем)"]
  async fn live_server_youtube() {
    let core = Arc::new(Core::new_empty_for_tests());
    let port = start(core.clone()).await.unwrap();
    let track = &core.search("Caort Star$Hopping", "yt", 3).await.unwrap()[0];
    let http = reqwest::Client::new();
    let url = format!("http://127.0.0.1:{port}/file?ref={}", track.ref_);
    let r = http.get(&url).header(header::RANGE, "bytes=1048576-2097151").send().await.unwrap();
    let status = r.status().as_u16();
    if status != 206 {
      panic!("диапазон: {status} {}", r.text().await.unwrap_or_default());
    }
    println!("{} — {}: {}", track.artist, track.title, r.headers()[header::CONTENT_RANGE].to_str().unwrap());
    assert_eq!(r.bytes().await.unwrap().len(), 1_048_576);
    let t = std::time::Instant::now();
    let whole = http.get(&url).send().await.unwrap().bytes().await.unwrap();
    println!("весь файл: {} байт за {:?}", whole.len(), t.elapsed());
    assert!(whole.len() > 2_000_000);
  }

  #[test]
  fn prune_covers_keeps_local_and_fresh() {
    use std::time::{Duration, SystemTime};
    let dir = crate::local::fixtures::temp_dir("cover-prune");
    let put = |name: &str, len: usize, age_s: u64| {
      let p = dir.join(name);
      std::fs::write(&p, vec![0u8; len]).unwrap();
      let f = std::fs::File::options().write(true).open(&p).unwrap();
      f.set_modified(SystemTime::now() - Duration::from_secs(age_s)).unwrap();
    };
    let old = "a".repeat(32);
    let mid = "b".repeat(32);
    let new = "c".repeat(32);
    let local = format!("local-{}.png", "d".repeat(40));
    put(&old, 100, 300);
    put(&mid, 100, 200);
    put(&new, 100, 100);
    put(&local, 1000, 400);
    // предел 150 байт: уходят две самые старые обложки CDN, локальная (хоть и старше и больше) остаётся
    assert_eq!(prune_covers(&dir, 150), 2);
    assert!(!dir.join(&old).exists() && !dir.join(&mid).exists());
    assert!(dir.join(&new).exists() && dir.join(&local).exists());
    // уже в пределе — ничего не трогаем
    assert_eq!(prune_covers(&dir, 150), 0);
  }

  #[test]
  fn cover_hosts() {
    assert!(cover_host_allowed("https://i1.sndcdn.com/artworks-1-t500x500.jpg"));
    assert!(cover_host_allowed("https://avatars.yandex.net/get-music-content/1/400x400"));
    assert!(!cover_host_allowed("http://i1.sndcdn.com/a.jpg"));
    assert!(!cover_host_allowed("https://evil.com/?x=.sndcdn.com"));
    assert!(cover_host_allowed("https://lh3.googleusercontent.com/abc=w544-h544"));
    assert!(cover_host_allowed("https://yt3.ggpht.com/abc=s544"));
    assert!(cover_host_allowed("https://i.ytimg.com/vi/x/hqdefault.jpg"));
    assert!(cover_host_allowed("https://yt3.googleusercontent.com/abc=s544"));
    assert!(cover_host_allowed("https://i9.ytimg.com/vi/x/sddefault.jpg"));
    assert!(!cover_host_allowed("https://googleusercontent.com.evil.com/a.jpg"));
    assert!(!cover_host_allowed("https://storage.googleusercontent.com/bucket/a.jpg"));
    assert!(!cover_host_allowed("https://doc-0s-docs.googleusercontent.com/a.jpg"));
    assert!(!cover_host_allowed("https://evil.ggpht.com/a.jpg"));
    assert!(!cover_host_allowed("https://ievil.ytimg.com/a.jpg"));
    assert!(cover_host_allowed("https://sun9-1.userapi.com/impg/a.jpg?size=600x600"));
    assert!(cover_host_allowed("https://sun1-2.vkuserphoto.ru/a.jpg"));
    assert!(!cover_host_allowed("https://userapi.com.evil.com/a.jpg"));
  }

  #[test]
  fn seg_hosts_are_soundcloud_only() {
    assert!(seg_host_allowed("https://cf-hls-media.sndcdn.com/media/1.m4s"));
    assert!(!seg_host_allowed("https://cs1-2v4.vkuseraudio.net/s/v1/ac/x/seg-1-a1.ts"), "VK убран");
    assert!(!seg_host_allowed("https://evil.com/?x=.sndcdn.com"));
    assert!(!seg_host_allowed("not a url"));
  }

  /// Зашифрованный HLS: куски и ключ AES-128 идут через `/seg`, hls.js расшифровывает сам.
  #[test]
  fn rewrites_aes_key() {
    let base = url::Url::parse("https://cf-hls-media.sndcdn.com/s/v1/ac/abc/index.m3u8?siren=1").unwrap();
    let src = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"https://cf-hls-media.sndcdn.com/s/v1/ac/abc/key.pub?siren=1\"\n#EXTINF:5,\nseg-1-a1.ts?siren=1\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:5,\nseg-2-a1.ts\n";
    let out = rewrite_m3u8(src, &base);
    let lines: Vec<_> = out.lines().collect();
    assert_eq!(lines[1], "#EXT-X-KEY:METHOD=AES-128,URI=\"/seg?u=https%3A%2F%2Fcf-hls-media.sndcdn.com%2Fs%2Fv1%2Fac%2Fabc%2Fkey.pub%3Fsiren%3D1\"");
    assert_eq!(lines[3], "/seg?u=https%3A%2F%2Fcf-hls-media.sndcdn.com%2Fs%2Fv1%2Fac%2Fabc%2Fseg-1-a1.ts%3Fsiren%3D1");
    assert_eq!(lines[4], "#EXT-X-KEY:METHOD=NONE");
    assert!(lines.iter().filter(|l| !l.starts_with('#')).all(|l| seg_host_allowed(&urlencoding::decode(l.trim_start_matches("/seg?u=")).unwrap())));

  }

  #[test]
  fn spotify_cover_hosts() {
    assert!(cover_host_allowed("https://i.scdn.co/image/ab67616d0000b273"));
    assert!(cover_host_allowed("https://mosaic.scdn.co/640/ab67616d"));
    assert!(cover_host_allowed("https://image-cdn-ak.spotifycdn.com/image/ab67"));
    assert!(!cover_host_allowed("https://i.scdn.co.evil.com/x"));
  }

  #[test]
  fn rewrites_segments_and_map() {
    let base = url::Url::parse("https://cf-hls-media.sndcdn.com/playlist/abc/aac_160k.m3u8?Policy=x").unwrap();
    let src = "#EXTM3U\n#EXT-X-MAP:URI=\"https://cf-hls-media.sndcdn.com/init/abc.mp4?x=1\"\n#EXTINF:9.98,\n\
      https://cf-hls-media.sndcdn.com/media/0/9/abc.m4s?Policy=y\n#EXTINF:5,\nrel/1.m4s\n#EXT-X-ENDLIST\n";
    let out = rewrite_m3u8(src, &base);
    let lines: Vec<&str> = out.lines().collect();
    assert_eq!(lines[0], "#EXTM3U");
    assert_eq!(
      lines[1],
      "#EXT-X-MAP:URI=\"/seg?u=https%3A%2F%2Fcf-hls-media.sndcdn.com%2Finit%2Fabc.mp4%3Fx%3D1\""
    );
    assert_eq!(lines[3], "/seg?u=https%3A%2F%2Fcf-hls-media.sndcdn.com%2Fmedia%2F0%2F9%2Fabc.m4s%3FPolicy%3Dy");
    assert_eq!(lines[5], "/seg?u=https%3A%2F%2Fcf-hls-media.sndcdn.com%2Fplaylist%2Fabc%2Frel%2F1.m4s");
    assert_eq!(lines[6], "#EXT-X-ENDLIST");
  }
}
