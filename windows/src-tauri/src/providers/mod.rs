//! Работа с музыкальными сервисами: модели (как в docs/API.md) и разбор ответов.
//! Потом эта же раскладка переезжает в server/sonar/providers (SPEC §9.3).

pub mod apple;
pub mod links;
pub mod matching;
pub mod registry;
pub mod soundcloud;
pub mod spotify;
pub mod spotify_gql;
pub mod unplayable;
pub mod yandex;
pub mod youtube;

use serde::{Deserialize, Serialize};

/// По кругу могут идти сами страницы, а повтор песни внутри списка допустим.
/// Сравниваем только указатели продолжения в пределах одного запроса списка.
#[derive(Default)]
struct PageCursors(std::collections::HashSet<String>);

impl PageCursors {
  fn follow(&mut self, cursor: &str) -> bool {
    !cursor.trim().is_empty() && self.0.insert(cursor.to_owned())
  }
}

/// Трек — тот же JSON, что `Track` в docs/API.md §3.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Track {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub title: String,
  pub artist: String,
  pub artists: Vec<ArtistRef>,
  pub album: Option<AlbumRef>,
  pub duration_ms: u64,
  pub cover_url: Option<String>,
  pub url: Option<String>,
  pub explicit: bool,
  pub available: bool,
  /// Сколько раз трек слушали на сервисе (SoundCloud `playback_count`; Яндекс не отдаёт).
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub plays: Option<u64>,
  /// Жанр и теги (SoundCloud — жанр и теги, Яндекс — жанр альбома), для режимов волны.
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub tags: Option<String>,
  /// Только явный год из метаданных трека или релиза. Старые карточки не содержат этого поля.
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub release_year: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ArtistRef {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub name: String,
  pub avatar_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct AlbumRef {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub title: String,
}

/// Альбом (`scalb:` — альбом SoundCloud, `ymalb:` — Яндекса). `tracks` — только на странице альбома.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Album {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub title: String,
  pub artist: String,
  pub artists: Vec<ArtistRef>,
  pub cover_url: Option<String>,
  pub year: Option<u32>,
  /// Дата выхода `YYYY-MM-DD`, если сервис её знает (шапка альбома: «20 июня 2025»).
  #[serde(default)]
  pub released: Option<String>,
  pub track_count: u32,
  pub url: Option<String>,
  /// Тип релиза: `album` / `single` / `ep` / `compilation`, `None` — сервис не знает; на iPhone и Android поле пока не разбирается — при добавлении менять в обоих местах.
  #[serde(default)]
  pub kind: Option<String>,
}

/// Исполнитель (`sca:` — пользователь SoundCloud, `yma:` — артист Яндекса).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Artist {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub name: String,
  pub avatar_url: Option<String>,
  pub followers: Option<u64>,
  pub url: Option<String>,
  /// Слушатели за месяц (Яндекс — `stats.lastMonthListeners` в `brief-info`); у остальных — нет (IOS_COMPACT §4).
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub listeners: Option<u64>,
}

/// Плейлист сервиса (`scpl:<id>`, `ympl:<uid>:<kind>`) — «фантомный», виден, пока не перенесён.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ServicePlaylist {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub title: String,
  pub owner: String,
  pub cover_url: Option<String>,
  pub track_count: u32,
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum SearchKind {
  Tracks,
  Artists,
  Albums,
  Playlists,
}

/// Ответ поиска — как `GET /search` в docs/API.md §3.
#[derive(Debug, Clone, Serialize, Default)]
pub struct SearchResults {
  pub tracks: Vec<Track>,
  pub artists: Vec<Artist>,
  pub albums: Vec<Album>,
  pub playlists: Vec<ServicePlaylist>,
}

/// Страница исполнителя: шапка, популярные треки, альбомы.
/// Трек на странице исполнителя: сам трек и то, по чему сортируют «Треки» (решение владельца
/// 2026-11-16): лайки и дата выхода. В JSON — один объект (поля трека + `likes`, `released`).
#[derive(Debug, Clone, Serialize)]
pub struct ArtistTrack {
  #[serde(flatten)]
  pub track: Track,
  /// Лайки на сервисе (SoundCloud `likes_count`; у Яндекса нет).
  pub likes: Option<u64>,
  /// Дата выхода `YYYY-MM-DD` (SoundCloud — дата релиза или загрузки, Яндекс — альбома).
  pub released: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ArtistPage {
  pub artist: Artist,
  pub top: Vec<Track>,
  pub albums: Vec<Album>,
}

/// Страница альбома или плейлиста сервиса: шапка и треки.
#[derive(Debug, Clone, Serialize)]
pub struct AlbumPage {
  pub album: Album,
  pub tracks: Vec<Track>,
}

/// Откуда играть: прямой файл (с Range) или плейлист HLS (его склеивает hls.js).
/// `quality` — что реально играет, для плашки в плеере: «AAC 160», «MP3 320», «FLAC».
#[derive(Debug, Clone, PartialEq)]
pub enum Source {
  File { url: String, quality: String },
  Hls { url: String, quality: String },
}

/// Подключённый аккаунт сервиса — для экрана «Сервисы».
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct Account {
  pub name: Option<String>,
  pub avatar_url: Option<String>,
  /// id аккаунта в сервисе (uid Яндекса, id пользователя SoundCloud) — для его плейлистов и лайков.
  #[serde(default)]
  pub uid: Option<String>,
  /// Подписка сервиса (Яндекс Плюс). None — сервис не говорит; старый JSON из keyring без поля — тоже None.
  #[serde(default)]
  pub premium: Option<bool>,
  /// Страница профиля на сайте сервиса — только если сервис сам отдал адрес или имя для него.
  /// Старый JSON из keyring без поля — None (services.rs дочитывает один раз за запуск).
  #[serde(default)]
  pub profile_url: Option<String>,
}

#[cfg(target_os = "macos")]
pub const UA: &str =
  "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15";
#[cfg(not(target_os = "macos"))]
pub const UA: &str =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36";

/// Ошибка сервиса в виде, пригодном для показа пользователю.
pub fn http_error(service: &str, status: reqwest::StatusCode) -> anyhow::Error {
  let why = match status.as_u16() {
    401 | 403 => "токен не подошёл или устарел",
    // SoundCloud часто удаляет треки по жалобе правообладателя — говорим прямо, что это не поломка Sonar
    404 if service == "SoundCloud" => "удалено — возможно, по жалобе правообладателя",
    404 => "не найдено",
    429 => "слишком много запросов, подожди минуту",
    451 => "недоступно в твоей стране",
    _ => "сервис ответил ошибкой",
  };
  anyhow::anyhow!("{service}: {why} (HTTP {})", status.as_u16())
}

/// Запрос не дошёл до сервиса: таймаут — «не ответил вовремя», иначе «нет сети» (офлайн-режим — своя фраза).
/// Фронт (`lib/service-error.ts`) узнаёт обе по словам.
pub fn net_error(service: &str, err: &reqwest::Error) -> anyhow::Error {
  if crate::offline::is_on() {
    return anyhow::anyhow!(crate::offline::MESSAGE);
  }
  net_failure(service, err.is_timeout())
}

const NO_ANSWER: &str = "сервис не ответил вовремя";
const NO_NETWORK: &str = "нет сети";

fn net_failure(service: &str, timeout: bool) -> anyhow::Error {
  anyhow::anyhow!("{service}: {}", if timeout { NO_ANSWER } else { NO_NETWORK })
}

/// Временный сбой, который ничего не говорит о самом ключе: запрос не дошёл или оборвался, сервис ответил 429
/// или 5xx, у Spotify сменилась защита веб-плеера, ключ не записался в хранилище этого компьютера. Те же правила — `CredentialSync` на iPhone и Android.
pub fn is_temporary(e: &anyhow::Error) -> bool {
  let broken = e.chain().any(|c| c.downcast_ref::<reqwest::Error>().is_some_and(|r| !r.is_builder()));
  let text = format!("{e:#}");
  let known = [NO_ANSWER, NO_NETWORK, crate::offline::MESSAGE, spotify::TOTP_STALE, spotify::GQL_STALE, soundcloud::UNVERIFIED];
  let unsaved = e.chain().any(|c| c.is::<keyring::Error>());
  broken || unsaved || known.iter().any(|k| text.contains(k)) || status_in(&text).is_some_and(|s| s == 429 || s >= 500)
}

/// Код из текста `http_error`: три цифры после «HTTP ».
fn status_in(text: &str) -> Option<u16> {
  let digits: String = text.split_once("HTTP ")?.1.chars().take_while(char::is_ascii_digit).collect();
  (digits.len() == 3).then(|| digits.parse().ok()).flatten()
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn page_cursors_stop_on_empty_immediate_and_long_cycles() {
    let mut pages = PageCursors::default();
    assert!(!pages.follow("  "));
    assert!(pages.follow("first"));
    assert!(pages.follow("second"));
    assert!(!pages.follow("second"));
    assert!(!pages.follow("first"));
    assert!(PageCursors::default().follow("first"));
  }

  #[test]
  fn net_failure_tells_timeout_from_no_network() {
    assert_eq!(net_failure("Spotify", true).to_string(), "Spotify: сервис не ответил вовремя");
    assert_eq!(net_failure("Spotify", false).to_string(), "Spotify: нет сети");
  }

  #[test]
  fn temporary_failure_says_nothing_about_the_key() {
    let http = |code| http_error("SoundCloud", reqwest::StatusCode::from_u16(code).unwrap());
    for e in [
      net_failure("Spotify", true), net_failure("Spotify", false), http(429), http(500), http(503),
      anyhow::anyhow!(crate::offline::MESSAGE), anyhow::anyhow!(spotify::TOTP_STALE), anyhow::anyhow!(soundcloud::UNVERIFIED),
    ] {
      assert!(is_temporary(&e), "{e}");
    }
    for e in [http(400), http(401), http(403), anyhow::anyhow!(spotify::SP_DC_BAD), anyhow::anyhow!("Яндекс Музыка: токен не подошёл")] {
      assert!(!is_temporary(&e), "{e}");
    }
  }

  #[test]
  fn unwritable_key_store_is_temporary() {
    for e in [keyring::Error::NoStorageAccess("закрыто".into()), keyring::Error::PlatformFailure("сбой".into())] {
      assert!(is_temporary(&anyhow::Error::from(e)));
    }
  }

  #[tokio::test]
  async fn dropped_connection_is_temporary() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    drop(listener);
    let e = anyhow::Error::from(reqwest::Client::builder().no_proxy().build().unwrap().get(url).send().await.unwrap_err());
    assert!(is_temporary(&e));
  }

  #[test]
  fn http_error_carries_real_status() {
    let e = http_error("Spotify", reqwest::StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(e.to_string(), "Spotify: сервис ответил ошибкой (HTTP 503)");
  }

  #[test]
  fn release_year_is_optional_and_not_the_upload_date() {
    use serde_json::json;
    let old = super::soundcloud::track_from_json(&json!({"id":1,"title":"Test","created_at":"2025-12-26"})).unwrap();
    let payload = serde_json::to_value(&old).unwrap();
    assert!(payload.get("release_year").is_none());
    assert_eq!(serde_json::from_value::<super::Track>(payload).unwrap().release_year, None);
    let sc = super::soundcloud::track_from_json(&json!({"id":1,"title":"Test","release_date":"2017-01-02"})).unwrap();
    let ym = super::yandex::track_from_json(&json!({"id":2,"title":"Test","albums":[{"id":3,"year":2018}]})).unwrap();
    let sp = super::spotify_gql::track(&json!({"uri":"spotify:track:0c6xIDDpzE81m2q797ordA","name":"Test","albumOfTrack":{"date":{"year":2019}}}), None).unwrap();
    assert_eq!([sc.release_year, ym.release_year, sp.release_year], [Some(2017),Some(2018),Some(2019)]);
  }

  #[test]
  fn account_old_json_without_premium() {
    let a: Account = serde_json::from_str(r#"{"name":"a","avatar_url":null,"uid":"1"}"#).unwrap();
    assert_eq!((a.name.as_deref(), a.uid.as_deref(), a.premium), (Some("a"), Some("1"), None));
    let b: Account = serde_json::from_str(r#"{"name":null,"avatar_url":null,"uid":null,"premium":true}"#).unwrap();
    assert_eq!(b.premium, Some(true));
  }
}
