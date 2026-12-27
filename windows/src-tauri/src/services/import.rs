//! Импорт плейлиста по любой ссылке (docs/NEXT_PROMPT.md, этап 5): Spotify, YouTube / YouTube Music,
//! Яндекс, SoundCloud и Apple Music. Прочитать список треков → каждому найти пару в подключённых
//! сервисах (той же сверкой, что и резервный сервис: `Core::search_twin`, этап 4) → итог «нашлось
//! N из M». Трек сервиса, который сам играет в Sonar, остаётся как есть; Spotify (без потока) и
//! Apple Music (своего сервиса нет) ищутся в сервисах по порядку `audio.fallback_order`.
//!
//! Прогресс — шагами через `on_step` (команда шлёт их событием `import:progress`), отмена — по id
//! задачи (`cancel`): «Остановить» или новый импорт не тратят запросы на остальные треки.

use super::fallback::{can_back_up, candidates};
use super::{Core, PlaylistPage};
use crate::providers::apple;
use crate::providers::links::{parse, Link};
use crate::providers::matching::Wanted;
use crate::providers::registry::{parse_ref, RefKind, ServiceId};
use crate::providers::{AlbumPage, Track};
use anyhow::{anyhow, bail, Result};
use futures_util::stream::{self, StreamExt};
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::time::{Duration, Instant};
use tokio::sync::watch;
use std::sync::{LazyLock, Mutex};

/// Сколько треков ищется одновременно: быстрее, но без лишней нагрузки на поиск сервисов.
const PARALLEL: usize = 4;
/// Сервис источника — для значка на экране импорта (Apple Music нет в реестре).
const APPLE: &str = "am";

// Отмена синхронной командой может обогнать запуск асинхронной команды Tauri.
// Очередь таких сигналов ограничена отдельно, активные запуски из неё не вытесняются.
#[derive(Default)]
struct Jobs {
  active: HashMap<String, watch::Sender<bool>>,
  early: VecDeque<(String, Instant)>,
}

impl Jobs {
  fn expire(&mut self) {
    while self.early.front().is_some_and(|(_, at)| at.elapsed() >= Duration::from_secs(60)) {
      self.early.pop_front();
    }
  }
}

static JOBS: LazyLock<Mutex<Jobs>> = LazyLock::new(|| Mutex::new(Jobs::default()));

pub(crate) struct ImportRun {
  id: String,
  stopped: watch::Receiver<bool>,
}

impl ImportRun {
  pub(crate) fn begin(id: &str) -> Result<Self> {
    let mut jobs = JOBS.lock().unwrap();
    if id.is_empty() || id.len() > 128 || jobs.active.contains_key(id) { bail!("Некорректный номер импорта"); }
    jobs.expire();
    let early = jobs.early.iter().position(|(job, _)| job == id);
    if let Some(i) = early { jobs.early.remove(i); }
    let (tx, stopped) = watch::channel(early.is_some());
    jobs.active.insert(id.to_owned(), tx);
    Ok(Self { id: id.to_owned(), stopped })
  }

  pub(crate) fn cancelled(&self) -> bool { *self.stopped.borrow() }

  pub(crate) async fn wait(&self) {
    let mut rx = self.stopped.clone();
    let _ = rx.wait_for(|stopped| *stopped).await;
  }
}

impl Drop for ImportRun {
  fn drop(&mut self) { JOBS.lock().unwrap().active.remove(&self.id); }
}

/// Откуда переносим: шапка экрана импорта.
#[derive(serde::Deserialize, Debug, Clone, Serialize, PartialEq)]
pub struct ImportHead {
  /// Короткий id сервиса (`sp`, `yt`, …) или `am` для Apple Music.
  pub service: String,
  pub album: bool,
  pub title: String,
  pub owner: String,
  pub cover_url: Option<String>,
  /// Размер из заголовка, не меньше числа прочитанных строк. Ноль в заголовке может означать неизвестный размер.
  pub total: u32,
  /// ref плейлиста или альбома сервиса либо адрес страницы Apple Music — `source_ref` нового плейлиста.
  pub source: String,
}

/// Прочитанный источник: шапка и треки по порядку.
#[derive(Debug, Clone)]
pub struct ImportSource {
  pub head: ImportHead,
  pub tracks: Vec<Track>,
}

impl ImportSource {
  fn playlist(service: String, source: &str, page: PlaylistPage) -> Self {
    let PlaylistPage { playlist, tracks } = page;
    let head = ImportHead {
      service,
      source: source.to_owned(),
      album: false,
      title: playlist.title,
      owner: playlist.owner,
      cover_url: playlist.cover_url,
      total: playlist.track_count.max(tracks.len() as u32),
    };
    Self { head, tracks }
  }

  fn album(service: String, source: &str, page: AlbumPage) -> Self {
    let AlbumPage { album, tracks } = page;
    let head = ImportHead {
      service,
      source: source.to_owned(),
      album: true,
      title: album.title,
      owner: album.artist,
      cover_url: album.cover_url,
      total: album.track_count.max(tracks.len() as u32),
    };
    Self { head, tracks }
  }
}

/// Что вышло с треком.
#[derive(serde::Deserialize, Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum StepStatus {
  /// Трек сервиса, который сам играет в Sonar, — без поиска.
  Kept,
  /// Нашлась пара в другом сервисе.
  Found,
  /// Пары нет ни в одном подключённом сервисе.
  Missing,
}

/// Шаг сверки: трек `index` источника и что с ним.
#[derive(serde::Deserialize, Debug, Clone, Serialize, PartialEq)]
pub struct ImportStep {
  pub index: usize,
  pub status: StepStatus,
  /// Что попадёт в плейлист: сам трек (`kept`) или найденная пара (`found`).
  pub track: Option<Track>,
}

/// Остановить задачу: оставшиеся треки не ищутся.
pub fn cancel(job: &str) {
  if job.is_empty() || job.len() > 128 { return; }
  let mut jobs = JOBS.lock().unwrap();
  if let Some(tx) = jobs.active.get(job) {
    tx.send_replace(true);
    return;
  }
  jobs.expire();
  if jobs.early.iter().any(|(id, _)| id == job) { return; }
  if jobs.early.len() >= 128 { jobs.early.pop_front(); }
  jobs.early.push_back((job.to_owned(), Instant::now()));
}

/// Играет ли трек в Sonar сам (его сервис ищет и отдаёт поток) — тогда пару искать не нужно.
pub fn keeps_own(track_ref: &str) -> bool {
  parse_ref(track_ref).is_some_and(|(s, kind)| kind == RefKind::Track && s.id != ServiceId::Local && can_back_up(s.id))
}

/// Сервис трека-источника (Apple и неизвестные — None): в нём пару не ищем.
fn own_service(track_ref: &str) -> Option<ServiceId> {
  parse_ref(track_ref).filter(|(_, k)| *k == RefKind::Track).map(|(s, _)| s.id)
}

impl Core {
  /// Прочитать источник по ссылке (или по готовому ref плейлиста / альбома сервиса).
  pub async fn import_source(&self, raw: &str) -> Result<ImportSource> {
    let raw = raw.trim();
    let collection = parse_ref(raw).filter(|(_, k)| matches!(k, RefKind::Playlist | RefKind::Album)).map(|_| raw.to_owned());
    let pl_ref = match collection {
      Some(r) => r,
      None => match parse(raw).ok_or_else(|| anyhow!("Это не ссылка на плейлист или альбом"))? {
        Link::Apple(url) => return self.apple_source(&url).await,
        Link::Ref(r) => r,
        Link::SoundCloud(_) => match self.resolve_link(raw).await? {
          super::LinkItem::Playlist { playlist } => playlist.ref_,
          super::LinkItem::Album { album } => album.ref_,
          _ => bail!("Перенести можно только плейлист или альбом"),
        },
      },
    };
    self.collection_source(&pl_ref).await
  }

  pub(super) async fn apple_source(&self, url: &str) -> Result<ImportSource> {
    let p = apple::fetch(&self.http(), url).await?;
    let head = ImportHead {
      service: APPLE.into(),
      album: p.album,
      title: p.title,
      owner: p.owner,
      cover_url: p.cover_url,
      total: p.track_count.max(p.tracks.len() as u32),
      source: url.to_owned(),
    };
    Ok(ImportSource { head, tracks: p.tracks })
  }

  /// Плейлист или альбом сервиса по ref.
  async fn collection_source(&self, r: &str) -> Result<ImportSource> {
    let (svc, kind) = parse_ref(r).ok_or_else(|| anyhow!("плохая ссылка"))?;
    let service = svc.id.as_str().to_owned();
    match kind {
      RefKind::Playlist => Ok(ImportSource::playlist(service, r, self.service_playlist(r).await?)),
      RefKind::Album => Ok(ImportSource::album(service, r, self.album_page(r).await?)),
      _ => bail!("Перенести можно только плейлист или альбом"),
    }
  }

  /// Где искать пары: порядок `audio.fallback_order`, только сервисы, которые могут искать сейчас.
  pub async fn import_order(&self) -> Vec<ServiceId> {
    let mut out = Vec::new();
    for svc in self.fallback.order() {
      if self.can_search(svc).await {
        out.push(svc);
      }
    }
    out
  }

  /// Пара одного трека: свой сервис играет — он сам; иначе первый найденный в `order`.
  pub async fn import_match(&self, t: &Track, order: &[ServiceId]) -> ImportStep {
    if keeps_own(&t.ref_) {
      return ImportStep { index: 0, status: StepStatus::Kept, track: Some(t.clone()) };
    }
    let wanted = Wanted::for_import(t);
    let from = own_service(&t.ref_);
    let services = match from {
      Some(from) => candidates(order, from, &[]),
      None => order.to_vec(),
    };
    for svc in services {
      match self.search_twin(&wanted, svc).await {
        Ok(Some(found)) => return ImportStep { index: 0, status: StepStatus::Found, track: Some(found) },
        Ok(None) => {}
        // сеть или ключи одного сервиса — пробуем следующий
        Err(e) => log::warn!("[import] поиск в {}: {e}", svc.as_str()),
      }
    }
    ImportStep { index: 0, status: StepStatus::Missing, track: None }
  }

  /// Сверить все треки (по `PARALLEL` сразу), каждый шаг — в `on_step` по мере готовности.
  /// Отменённая задача (`cancel`) больше не ищет; вернутся только готовые шаги, по порядку треков.
  pub(crate) async fn import_match_all(&self, run: &ImportRun, tracks: Vec<(usize, Track)>, on_step: impl Fn(&ImportStep)) -> Vec<ImportStep> {
    let order = tokio::select! {
      biased;
      _ = run.wait() => return vec![],
      order = self.import_order() => order,
    };
    let order = &order;
    let mut steps = Vec::with_capacity(tracks.len());
    let mut pending = stream::iter(tracks)
      .map(|(index, t)| async move { ImportStep { index, ..self.import_match(&t, order).await } })
      .buffer_unordered(PARALLEL);
    loop {
      let next = tokio::select! {
        biased;
        _ = run.wait() => break,
        next = pending.next() => next,
      };
      let Some(step) = next else { break; };
      if run.cancelled() { break; }
      on_step(&step);
      steps.push(step);
    }
    steps.sort_by_key(|s| s.index);
    steps
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use std::sync::atomic::{AtomicUsize, Ordering};

  fn track(r: &str, artist: &str, title: &str) -> Track {
    Track {
      ref_: r.into(),
      title: title.into(),
      artist: artist.into(),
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
    }
  }

  #[test]
  fn partial_playlist_keeps_reported_total_and_source_order() {
    let tracks = vec![track("sc:1", "A", "One"), track("sc:2", "B", "Two"), track("sc:1", "A", "One")];
    for (reported, expected) in [(5, 5), (0, 3), (1, 3), (3, 3)] {
      let playlist = crate::providers::soundcloud::playlist_from_json(&serde_json::json!({
        "id": 42, "title": "Список", "track_count": reported, "user": { "username": "Автор" }
      })).unwrap();
      let page = PlaylistPage { playlist, tracks: tracks.clone() };
      let source = ImportSource::playlist("sc".into(), "scpl:42", page);
      assert_eq!(source.head.total, expected);
      assert_eq!(source.head.source, "scpl:42");
      assert_eq!(source.tracks, tracks);
    }
  }

  #[test]
  fn empty_album_page_keeps_reported_total() {
    let album = crate::providers::soundcloud::album_from_json(&serde_json::json!({
      "id": 42, "title": "Альбом", "track_count": 7, "user": { "username": "Автор" }
    })).unwrap();
    let source = ImportSource::album("sc".into(), "scalb:42", AlbumPage { album, tracks: vec![] });
    assert_eq!(source.head.total, 7);
    assert!(source.head.album);
    assert!(source.tracks.is_empty());
  }

  #[test]
  fn playable_services_keep_their_tracks() {
    assert!(keeps_own("sc:1"));
    assert!(keeps_own("ym:2"));
    assert!(keeps_own("yt:dQw4w9WgXcQ"));
    assert!(!keeps_own("vk:1_2"), "VK убран — треку ищется пара");
    // Spotify без потока и Apple Music без сервиса — ищутся
    assert!(!keeps_own("sp:4uLU6hMCjMI75M1A2tKUQC"));
    assert!(!keeps_own("am:6822497774"));
    assert!(!keeps_own("local:abc"));
    assert!(!keeps_own("scpl:1"));
  }

  #[tokio::test]
  async fn matches_in_source_order_and_reports_every_step() {
    let core = Core::new_empty();
    // искать негде: всё, что не играет само, — «не нашлось», без сети
    core.fallback.set_order(vec![]);
    let tracks = vec![track("sc:1", "A", "One"), track("sp:4uLU6hMCjMI75M1A2tKUQC", "B", "Two"), track("am:3", "C", "Three")];
    let seen = AtomicUsize::new(0);
    let steps = core.import_match_all(&ImportRun::begin("t1").unwrap(), tracks.into_iter().enumerate().collect(), |_| {
      seen.fetch_add(1, Ordering::Relaxed);
    })
    .await;
    assert_eq!(seen.load(Ordering::Relaxed), 3);
    let got: Vec<(usize, StepStatus)> = steps.iter().map(|s| (s.index, s.status)).collect();
    assert_eq!(got, vec![(0, StepStatus::Kept), (1, StepStatus::Missing), (2, StepStatus::Missing)]);
    assert_eq!(steps[0].track.as_ref().map(|t| t.ref_.as_str()), Some("sc:1"));
  }

  #[tokio::test]
  async fn cancelled_job_stops_matching() {
    let core = Core::new_empty();
    core.fallback.set_order(vec![]);
    cancel("t2");
    let steps = core.import_match_all(&ImportRun::begin("t2").unwrap(), vec![(0, track("sc:1", "A", "One"))], |_| {}).await;
    assert!(steps.is_empty());
    // задача забыта — тот же id можно запустить снова
    assert!(!ImportRun::begin("t2").unwrap().cancelled());
  }

  #[tokio::test]
  async fn stopping_one_full_batch_preserves_the_other_and_resumes_only_the_remainder() {
    let core = Core::new_empty();
    core.fallback.set_order(vec![]);
    let a = ImportRun::begin("full-a").unwrap();
    let b = ImportRun::begin("full-b").unwrap();
    assert!(ImportRun::begin("full-a").is_err());
    let rows: Vec<_> = (0..PARALLEL * 4).map(|i| (i, track("sc:1", "A", "One"))).collect();
    let (first, second) = tokio::join!(
      core.import_match_all(&a, rows.clone(), |_| cancel("full-a")),
      core.import_match_all(&b, rows.clone(), |_| {}),
    );
    assert_eq!(first.len(), 1);
    assert_eq!(second.len(), rows.len());
    assert!(!b.cancelled());
    let retry = ImportRun::begin("remainder").unwrap();
    let left = rows.into_iter().filter(|(i, _)| *i != first[0].index).collect();
    let rest = core.import_match_all(&retry, left, |_| {}).await;
    let mut combined = first;
    combined.extend(rest);
    combined.sort_by_key(|step| step.index);
    assert_eq!(combined, second);
    drop(a);
    assert!(!JOBS.lock().unwrap().active.contains_key("full-a"));
  }

  #[tokio::test]
  async fn rejects_links_that_are_not_collections() {
    let core = Core::new_empty();
    let e = core.import_source("просто текст").await.unwrap_err().to_string();
    assert!(e.contains("не ссылка"));
    let e = core.import_source("https://music.yandex.ru/artist/42").await.unwrap_err().to_string();
    assert!(e.contains("только плейлист или альбом"));
  }

  #[tokio::test]
  async fn apple_head_counts_whole_playlist() {
    let p = apple::parse_page(include_str!("../providers/fixtures/apple-playlist.html")).unwrap();
    assert!(p.track_count as usize > p.tracks.len());
    // Apple-трек ищется во всех сервисах порядка: своего сервиса у него нет
    assert_eq!(own_service(&p.tracks[0].ref_), None);
  }
}
