//! Плашка «сейчас играет» для OBS без сервера Sonar: Sonar сам отдаёт страницу на постоянном адресе
//! `http://127.0.0.1:53119/obs` (OBS стоит на том же компьютере — источник «Браузер»).
//! Страница (`obs.html`) раз в секунду берёт `/obs/now` и сама плавно двигает полосу между запросами.
//! Данные — те же, что для плашки Windows и Discord (`media_update`), строку караоке присылает интерфейс
//! (`obs_feed`: строки синхронного текста с учётом сдвига, цвет акцента обложки). Страница меняет строку сама
//! по `next_in_ms`, опрос — не чаще раза в секунду. Обложка — через локальный аудио-сервер Sonar (`cover`),
//! чтобы страница в OBS не ходила в сеть сама. Настройки: `obs.style` (`card` · `island` · `strip`),
//! `obs.lyrics`, `obs.hide_paused` (docs/SETTINGS.md «OBS», PACK_2 §6).

use crate::media::MediaInfo;
use axum::{
  body::Body,
  extract::{Query, State},
  http::{header, HeaderValue, Response},
  routing::get,
  Router,
};
use serde_json::json;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Instant;

/// Случайный токен плашки (32 знака) — без него `/obs` и `/obs/now` отвечают 403.
pub fn new_token() -> String {
  crate::store::new_id("obs").trim_start_matches("obs_").to_lowercase()
}

pub const PORT: u16 = 53119;
const PAGE: &str = include_str!("obs.html");
pub const STYLES: [&str; 3] = ["card", "island", "strip"];
/// Пределы присланного текста: OBS-странице хватает, а память не раздувается.
const MAX_LINES: usize = 2000;
const MAX_LINE_CHARS: usize = 300;
/// Пределы скорости плеера (0.5–2× в интерфейсе); мусор — 1.
const RATE_MIN: f64 = 0.25;
const RATE_MAX: f64 = 4.0;

fn sane_rate(r: f64) -> f64 {
  if r.is_finite() && r > 0.0 { r.clamp(RATE_MIN, RATE_MAX) } else { 1.0 }
}

/// Стиль плашки: сохранённый `obs.style`, иначе — из старого `obs.size` (`compact` → остров).
pub fn style_from(style: Option<&str>, size: Option<&str>) -> String {
  if let Some(s) = style.filter(|s| STYLES.contains(s)) {
    return s.to_owned();
  }
  if size == Some("compact") { "island" } else { "card" }.to_owned()
}

/// Строки текста для плашки: `(начало в мс по времени трека, текст)`, сдвиг уже учтён интерфейсом.
#[derive(Clone, Debug, Default, serde::Deserialize)]
pub struct ObsFeed {
  pub track_ref: String,
  #[serde(default)]
  pub lines: Vec<(u64, String)>,
  /// Акцент обложки `#rrggbb`; другое — без акцента (белый).
  #[serde(default)]
  pub accent: Option<String>,
}

impl ObsFeed {
  /// Отсортировать, обрезать и проверить цвет — страница вставляет его в CSS.
  fn clean(mut self) -> Self {
    self.lines.truncate(MAX_LINES);
    for (_, text) in self.lines.iter_mut() {
      if text.chars().count() > MAX_LINE_CHARS {
        *text = text.chars().take(MAX_LINE_CHARS).collect();
      }
    }
    self.lines.sort_by_key(|(start, _)| *start);
    self.accent = self.accent.filter(|a| valid_accent(a));
    self
  }
}

fn valid_accent(a: &str) -> bool {
  a.len() == 7 && a.starts_with('#') && a[1..].chars().all(|c| c.is_ascii_hexdigit())
}

/// Строка под позицией `pos` (последняя, что уже началась; до первой — пусто), следующая и через сколько она.
#[derive(Debug, PartialEq, Eq)]
pub struct LyricAt<'a> {
  pub line: &'a str,
  pub next_line: Option<&'a str>,
  pub next_in_ms: Option<u64>,
}

pub fn lyric_at(lines: &[(u64, String)], pos: u64) -> LyricAt<'_> {
  let started = lines.partition_point(|(start, _)| *start <= pos);
  let line = if started == 0 { "" } else { lines[started - 1].1.as_str() };
  let next = lines.get(started);
  LyricAt { line, next_line: next.map(|(_, t)| t.as_str()), next_in_ms: next.map(|(start, _)| start - pos) }
}

/// Обложка для страницы: внешний адрес — через локальный аудио-сервер Sonar (`/cover` кэширует и уважает офлайн).
fn local_cover(url: &str, audio_port: u16) -> String {
  if audio_port == 0 || !(url.starts_with("http://") || url.starts_with("https://")) {
    return url.to_owned();
  }
  format!("http://127.0.0.1:{audio_port}/cover?u={}", urlencoding::encode(url))
}

pub struct Obs {
  info: RwLock<Option<(MediaInfo, Instant)>>,
  pub style: RwLock<String>,
  pub hide_paused: AtomicBool,
  pub lyrics: AtomicBool,
  feed: RwLock<ObsFeed>,
  /// Порт локального аудио-сервера (`stream.rs`) — через него идут обложки.
  audio_port: u16,
  /// Порт занят другой программой — плашка недоступна (показываем в настройках).
  pub failed: AtomicBool,
  /// Токен в адресе: страницу и данные видит только тот, у кого ссылка (`obs.token`).
  pub token: RwLock<String>,
}

impl Obs {
  pub fn new(style: String, hide_paused: bool, lyrics: bool, token: String, audio_port: u16) -> Arc<Self> {
    Arc::new(Self {
      token: RwLock::new(token),
      info: RwLock::new(None),
      style: RwLock::new(style),
      hide_paused: AtomicBool::new(hide_paused),
      lyrics: AtomicBool::new(lyrics),
      feed: RwLock::new(ObsFeed::default()),
      audio_port,
      failed: AtomicBool::new(false),
    })
  }

  pub fn set_feed(&self, feed: ObsFeed) {
    *self.feed.write().unwrap() = feed.clean();
  }

  /// Адрес для источника «Браузер» в OBS — с токеном. Токена нет (удалён) — пусто: плашка выключена.
  pub fn url(&self) -> String {
    let t = self.token.read().unwrap();
    if t.is_empty() {
      return String::new();
    }
    format!("http://127.0.0.1:{PORT}/obs?token={t}")
  }

  fn allowed(&self, q: &TokenQuery) -> bool {
    let t = self.token.read().unwrap();
    !t.is_empty() && q.token.as_deref() == Some(t.as_str())
  }

  pub fn update(&self, info: &MediaInfo) {
    *self.info.write().unwrap() = Some((info.clone(), Instant::now()));
  }

  /// Сверка с часами плеера: звук пошёл, встал на буферизации, перемотан или сменил скорость
  /// (`obs_clock`, события `<audio>`). Без неё позиция от `update` уходила бы от звука.
  pub fn clock(&self, position_ms: u64, playing: bool, rate: f64) {
    let mut guard = self.info.write().unwrap();
    if let Some((i, at)) = guard.as_mut() {
      i.position_ms = Some(position_ms);
      i.playing = playing;
      i.rate = rate;
      *at = Instant::now();
    }
  }

  fn now(&self) -> serde_json::Value {
    let style = self.style.read().unwrap().clone();
    let hide = self.hide_paused.load(Ordering::Relaxed);
    let feed = self.feed.read().unwrap();
    let accent = feed.accent.clone();
    let guard = self.info.read().unwrap();
    let Some((i, at)) = guard.as_ref().filter(|(i, _)| i.active) else {
      return json!({ "active": false, "style": style, "hide_paused": hide, "accent": accent });
    };
    // позицию досчитываем от момента последнего обновления, со скоростью плеера
    let rate = sane_rate(i.rate);
    let mut pos = i.position_ms.unwrap_or(0);
    if i.playing {
      pos += (at.elapsed().as_millis() as f64 * rate) as u64;
    }
    if let Some(d) = i.duration_ms.filter(|d| *d > 0) {
      pos = pos.min(d);
    }
    // текст — только своего трека: после переключения старые строки не показываем
    let same_track = !feed.track_ref.is_empty() && i.track_ref.as_deref() == Some(feed.track_ref.as_str());
    let lyric = (self.lyrics.load(Ordering::Relaxed) && same_track && !feed.lines.is_empty()).then(|| lyric_at(&feed.lines, pos));
    json!({
      "active": true,
      "playing": i.playing,
      "title": i.title,
      "artist": i.artist,
      "cover_url": i.cover_url,
      "cover": i.cover_url.as_deref().map(|u| local_cover(u, self.audio_port)),
      "duration_ms": i.duration_ms,
      "position_ms": pos,
      "style": style,
      "hide_paused": hide,
      "accent": accent,
      "lyrics": lyric.is_some(),
      "line": lyric.as_ref().map(|l| l.line),
      "next_line": lyric.as_ref().and_then(|l| l.next_line),
      // до следующей строки — в реальных мс: страница ставит таймер
      "next_in_ms": lyric.as_ref().and_then(|l| l.next_in_ms).map(|n| (n as f64 / rate).round() as u64),
    })
  }
}

fn with_type(body: impl Into<Body>, ty: &'static str) -> Response<Body> {
  let mut r = Response::new(body.into());
  r.headers_mut().insert(header::CONTENT_TYPE, HeaderValue::from_static(ty));
  r.headers_mut().insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
  r.headers_mut().insert(header::ACCESS_CONTROL_ALLOW_ORIGIN, HeaderValue::from_static("*"));
  r
}

#[derive(serde::Deserialize)]
struct TokenQuery {
  token: Option<String>,
}

fn forbidden() -> Response<Body> {
  let mut r = with_type("Нужна ссылка с токеном из Sonar → Настройки → Интеграции", "text/plain; charset=utf-8");
  *r.status_mut() = axum::http::StatusCode::FORBIDDEN;
  r
}

async fn page(State(obs): State<Arc<Obs>>, Query(q): Query<TokenQuery>) -> Response<Body> {
  if !obs.allowed(&q) {
    return forbidden();
  }
  with_type(PAGE, "text/html; charset=utf-8")
}

async fn now(State(obs): State<Arc<Obs>>, Query(q): Query<TokenQuery>) -> Response<Body> {
  if !obs.allowed(&q) {
    return forbidden();
  }
  with_type(obs.now().to_string(), "application/json")
}

/// Сервер плашки на постоянном порту (только 127.0.0.1 — снаружи недоступен).
pub async fn start(obs: Arc<Obs>) {
  let listener = match tokio::net::TcpListener::bind(("127.0.0.1", PORT)).await {
    Ok(l) => l,
    Err(e) => {
      log::warn!("плашка OBS: порт {PORT} занят — {e}");
      obs.failed.store(true, Ordering::Relaxed);
      return;
    }
  };
  let app = Router::new().route("/obs", get(page)).route("/obs/now", get(now)).with_state(obs);
  if let Err(e) = axum::serve(listener, app).await {
    log::error!("сервер плашки OBS остановился: {e}");
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  fn lines() -> Vec<(u64, String)> {
    vec![(1000, "раз".into()), (3000, "".into()), (5000, "три".into())]
  }

  fn info(track_ref: &str, pos: u64, playing: bool) -> MediaInfo {
    MediaInfo {
      title: Some("Трек".into()),
      artist: Some("Артист".into()),
      album: None,
      cover_url: Some("https://i1.sndcdn.com/a.jpg".into()),
      duration_ms: Some(10_000),
      playing,
      position_ms: Some(pos),
      active: true,
      track_ref: Some(track_ref.into()),
      artist_avatar: None,
      rate: 1.0,
    }
  }

  #[test]
  fn lyric_at_before_first_line_waits_for_it() {
    let l = lines();
    assert_eq!(lyric_at(&l, 0), LyricAt { line: "", next_line: Some("раз"), next_in_ms: Some(1000) });
  }

  #[test]
  fn lyric_at_picks_last_started_line() {
    let l = lines();
    assert_eq!(lyric_at(&l, 1000), LyricAt { line: "раз", next_line: Some(""), next_in_ms: Some(2000) });
    assert_eq!(lyric_at(&l, 4200), LyricAt { line: "", next_line: Some("три"), next_in_ms: Some(800) });
    assert_eq!(lyric_at(&l, 9000), LyricAt { line: "три", next_line: None, next_in_ms: None });
    assert_eq!(lyric_at(&[], 9000), LyricAt { line: "", next_line: None, next_in_ms: None });
  }

  #[test]
  fn style_falls_back_to_old_size() {
    assert_eq!(style_from(Some("strip"), Some("compact")), "strip");
    assert_eq!(style_from(Some("weird"), Some("compact")), "island");
    assert_eq!(style_from(None, Some("standard")), "card");
    assert_eq!(style_from(None, None), "card");
  }

  #[test]
  fn feed_is_sorted_trimmed_and_accent_checked() {
    let feed = ObsFeed {
      track_ref: "sc:1".into(),
      lines: vec![(5, "б".into()), (1, "а".repeat(400))],
      accent: Some("red;background:url(x)".into()),
    }
    .clean();
    assert_eq!(feed.lines[0].0, 1);
    assert_eq!(feed.lines[0].1.chars().count(), MAX_LINE_CHARS);
    assert_eq!(feed.accent, None);
    assert!(valid_accent("#a1B2c3"));
    assert!(!valid_accent("#a1b2c"));
  }

  #[test]
  fn now_has_lyric_fields_for_same_track_only() {
    let obs = Obs::new("island".into(), true, true, "t".into(), 4321);
    obs.update(&info("sc:1", 1500, false));
    obs.set_feed(ObsFeed { track_ref: "sc:1".into(), lines: lines(), accent: Some("#ff8800".into()) });
    let v = obs.now();
    assert_eq!(v["active"], true);
    assert_eq!(v["style"], "island");
    assert_eq!(v["accent"], "#ff8800");
    assert_eq!(v["lyrics"], true);
    assert_eq!(v["line"], "раз");
    assert_eq!(v["next_line"], "");
    assert_eq!(v["next_in_ms"], 1500);
    assert_eq!(v["cover"], "http://127.0.0.1:4321/cover?u=https%3A%2F%2Fi1.sndcdn.com%2Fa.jpg");

    obs.update(&info("sc:2", 1500, false));
    let v = obs.now();
    assert_eq!(v["lyrics"], false);
    assert!(v["line"].is_null());
    assert!(v["next_in_ms"].is_null());
  }

  #[test]
  fn now_without_lyrics_switch_has_no_line() {
    let obs = Obs::new("card".into(), true, false, "t".into(), 0);
    obs.update(&info("sc:1", 1500, false));
    obs.set_feed(ObsFeed { track_ref: "sc:1".into(), lines: lines(), accent: None });
    let v = obs.now();
    assert_eq!(v["lyrics"], false);
    assert_eq!(v["cover"], "https://i1.sndcdn.com/a.jpg");
  }

  #[test]
  fn clock_moves_position_and_rate_stretches_next_line() {
    let obs = Obs::new("card".into(), true, true, "t".into(), 0);
    obs.update(&info("sc:1", 0, true));
    obs.set_feed(ObsFeed { track_ref: "sc:1".into(), lines: lines(), accent: None });
    // буферизация на 4 с, Slowed 0.5×: до «три» по треку 1 с — в реальном времени 2 с
    obs.clock(4000, false, 0.5);
    let v = obs.now();
    assert_eq!(v["playing"], false);
    assert_eq!(v["position_ms"], 4000);
    assert_eq!(v["next_line"], "три");
    assert_eq!(v["next_in_ms"], 2000);
  }

  #[test]
  fn sane_rate_rejects_garbage() {
    assert_eq!(sane_rate(f64::NAN), 1.0);
    assert_eq!(sane_rate(0.0), 1.0);
    assert_eq!(sane_rate(-2.0), 1.0);
    assert_eq!(sane_rate(10.0), RATE_MAX);
    assert_eq!(sane_rate(0.8), 0.8);
  }

  #[test]
  fn now_inactive_keeps_style() {
    let obs = Obs::new("strip".into(), false, true, "t".into(), 0);
    let v = obs.now();
    assert_eq!(v["active"], false);
    assert_eq!(v["style"], "strip");
  }
}
