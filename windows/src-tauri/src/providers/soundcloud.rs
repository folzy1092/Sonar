//! SoundCloud через api-v2: поиск, трек, ссылка на поток. Опыт — selfbot `sc_api.py`, `sc_audio.py`.

use super::{http_error, Account, Album, Artist, ArtistRef, SearchKind, ServicePlaylist, Source, Track, UA};
use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;

const API: &str = "https://api-v2.soundcloud.com";
/// SoundCloud ответил без id аккаунта: чей это вход, пока не ясно.
pub const UNVERIFIED: &str = "SoundCloud: не удалось проверить аккаунт";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Creds {
  pub client_id: String,
  /// OAuth-токен необязателен: без него играют только открытые треки.
  pub oauth_token: Option<String>,
}

impl SearchKind {
  fn endpoint(self) -> (&'static str, u32) {
    match self {
      Self::Tracks => ("tracks", 30),
      Self::Artists => ("users", 12),
      Self::Albums => ("albums", 12),
      Self::Playlists => ("playlists_without_albums", 12),
    }
  }
}

fn search_chunk(mut data: Value, offset: u32, limit: u32) -> Result<(Vec<Value>, Option<u32>)> {
  let Some(Value::Array(items)) = data.get_mut("collection").map(Value::take) else {
    return Err(anyhow!("SoundCloud: нет списка результатов"));
  };
  // Сдвиг относится к исходной выдаче, до разбора и удаления дублей.
  let more = match data.get("next_href") {
    Some(next) => next.as_str().is_some_and(|s| !s.trim().is_empty()),
    None => items.len() >= limit as usize,
  };
  // Берём только число, сам URL продолжения в запрос не переходит.
  let supplied = data["next_href"].as_str()
    .and_then(|href| reqwest::Url::parse(href).ok())
    .and_then(|url| url.query_pairs().find(|(name, _)| name == "offset")?.1.parse::<u32>().ok())
    .filter(|next| *next > offset);
  let next = if more { supplied.or_else(|| offset.checked_add(limit)) } else { None };
  Ok((items, next))
}

pub struct SoundCloud<'a> {
  pub http: &'a reqwest::Client,
  pub creds: &'a Creds,
}

impl SoundCloud<'_> {
  async fn get(&self, url: &str, query: &[(&str, &str)]) -> Result<Value> {
    let mut req = self
      .http
      .get(url)
      .header("User-Agent", UA)
      .query(&[("client_id", self.creds.client_id.as_str())])
      .query(query);
    if let Some(t) = self.creds.oauth_token.as_deref().filter(|t| !t.is_empty()) {
      req = req.header("Authorization", format!("OAuth {t}"));
    }
    // client_id едет в адресе — убираем адрес из ошибок reqwest, чтобы ключ не попал в текст
    let r = req.send().await.map_err(reqwest::Error::without_url)?;
    if !r.status().is_success() {
      return Err(http_error("SoundCloud", r.status()));
    }
    Ok(r.json().await.map_err(reqwest::Error::without_url)?)
  }

  /// Проверка ключей: с токеном — профиль, без — пробный поиск.
  pub async fn account(&self) -> Result<Account> {
    if self.creds.oauth_token.as_deref().is_some_and(|t| !t.is_empty()) {
      let me = self.get(&format!("{API}/me"), &[]).await?;
      return Ok(Account {
        name: me["username"].as_str().map(str::to_owned),
        avatar_url: me["avatar_url"].as_str().map(str::to_owned),
        uid: me["id"].as_u64().map(|n| n.to_string()),
        premium: None,
        profile_url: me["permalink_url"].as_str().filter(|u| u.starts_with("https://")).map(str::to_owned),
      });
    }
    self.get(&format!("{API}/search/tracks"), &[("q", "a"), ("limit", "1")]).await?;
    Ok(Account::default())
  }

  /// Поиск треков. Вместе с моделью отдаём сырой JSON — в нём данные для потока.
  pub async fn search(&self, q: &str, limit: u32) -> Result<Vec<(Track, Value)>> {
    let limit = limit.to_string();
    let data = self.get(&format!("{API}/search/tracks"), &[("q", q), ("limit", &limit)]).await?;
    Ok(data["collection"]
      .as_array()
      .map(|items| items.iter().filter_map(|j| track_from_json(j).map(|t| (t, j.clone()))).collect())
      .unwrap_or_default())
  }

  pub async fn search_page(&self, q: &str, kind: SearchKind, offset: u32) -> Result<(Vec<Value>, Option<u32>)> {
    let (path, limit) = kind.endpoint();
    let url = format!("{API}/search/{path}");
    let data = self.get(&url, &[("q", q), ("limit", &limit.to_string()), ("offset", &offset.to_string())]).await?;
    search_chunk(data, offset, limit)
  }

  /// Исполнители, альбомы и плейлисты для вкладок поиска.
  pub async fn search_more(&self, q: &str, limit: u32) -> Result<(Vec<Artist>, Vec<Album>, Vec<ServicePlaylist>)> {
    let limit = limit.to_string();
    let query = [("q", q), ("limit", limit.as_str())];
    let (u1, u2, u3) =
      (format!("{API}/search/users"), format!("{API}/search/albums"), format!("{API}/search/playlists_without_albums"));
    let (users, albums, lists) = futures_util::join!(self.get(&u1, &query), self.get(&u2, &query), self.get(&u3, &query));
    let coll = |r: Result<Value>| r.ok().and_then(|v| v["collection"].as_array().cloned()).unwrap_or_default();
    Ok((
      coll(users).iter().filter_map(artist_from_json).collect(),
      coll(albums).iter().filter_map(album_from_json).collect(),
      coll(lists).iter().filter_map(playlist_from_json).collect(),
    ))
  }

  pub async fn user(&self, id: &str) -> Result<Value> {
    self.get(&format!("{API}/users/{id}"), &[]).await
  }

  /// Популярные треки пользователя (сырой JSON треков).
  /// Все треки пользователя (до `max`), постранично по `next_href`.
  pub async fn user_tracks(&self, id: &str, max: usize) -> Result<Vec<Value>> {
    let mut pages = super::PageCursors::default();
    let mut out: Vec<Value> = Vec::new();
    let mut v = self.get(&format!("{API}/users/{id}/tracks"), &[("limit", "200"), ("linked_partitioning", "true")]).await?;
    loop {
      out.extend(v["collection"].as_array().cloned().unwrap_or_default());
      let Some(next) = v["next_href"].as_str().filter(|url| out.len() < max && pages.follow(url)) else { break };
      v = self.get(next, &[]).await?;
    }
    out.truncate(max);
    Ok(out)
  }

  /// На кого подписан пользователь (до `max`), постранично — связи карты исполнителей.
  pub async fn followings(&self, id: &str, max: usize) -> Result<Vec<Artist>> {
    let mut pages = super::PageCursors::default();
    let mut out: Vec<Artist> = Vec::new();
    let mut v =
      self.get(&format!("{API}/users/{id}/followings"), &[("limit", "200"), ("linked_partitioning", "true")]).await?;
    loop {
      out.extend(v["collection"].as_array().into_iter().flatten().filter_map(artist_from_json));
      let Some(next) = v["next_href"].as_str().filter(|url| out.len() < max && pages.follow(url)) else { break };
      v = self.get(next, &[]).await?;
    }
    out.truncate(max);
    Ok(out)
  }

  /// Похожие исполнители (`/users/{id}/relatedartists`) — «Похожие» на странице исполнителя (IOS_COMPACT §4).
  pub async fn related_artists(&self, id: &str) -> Result<Vec<Artist>> {
    let v = self.get(&format!("{API}/users/{id}/relatedartists"), &[("limit", "20")]).await?;
    Ok(v["collection"].as_array().into_iter().flatten().filter_map(artist_from_json).collect())
  }

  pub async fn top_tracks(&self, id: &str, limit: u32) -> Result<Vec<Value>> {
    let limit = limit.to_string();
    let v = self.get(&format!("{API}/users/{id}/toptracks"), &[("limit", &limit)]).await?;
    Ok(v["collection"].as_array().cloned().unwrap_or_default())
  }

  pub async fn user_albums(&self, id: &str) -> Result<Vec<Album>> {
    self.albums_for(id, album_from_json).await
  }

  pub async fn released_albums(&self, id: &str) -> Result<Vec<Album>> {
    self.albums_for(id, released_album).await
  }

  async fn albums_for(&self, id: &str, parse: fn(&Value) -> Option<Album>) -> Result<Vec<Album>> {
    let v = self.get(&format!("{API}/users/{id}/albums"), &[("limit", "30")]).await?;
    Ok(v["collection"].as_array().map(|a| a.iter().filter_map(parse).collect()).unwrap_or_default())
  }

  /// Репосты пользователя (как вкладка «Reposts» в профиле SoundCloud) — сырой JSON треков, новые первыми.
  pub async fn user_reposts(&self, id: &str, limit: u32) -> Result<Vec<Value>> {
    let limit = limit.to_string();
    let v = self.get(&format!("{API}/stream/users/{id}/reposts"), &[("limit", &limit)]).await?;
    Ok(repost_tracks(&v))
  }

  /// Свои плейлисты пользователя (без альбомов) — фантомные плейлисты в медиатеке.
  pub async fn user_playlists(&self, id: &str) -> Result<Vec<ServicePlaylist>> {
    let v = self.get(&format!("{API}/users/{id}/playlists_without_albums"), &[("limit", "50")]).await?;
    Ok(v["collection"].as_array().map(|a| a.iter().filter_map(playlist_from_json).collect()).unwrap_or_default())
  }

  /// Плейлист или альбом целиком: JSON шапки + сырой JSON всех треков по порядку.
  /// SoundCloud отдаёт полностью только первые треки, остальные — заглушки с id: дозапрашиваем по 50.
  pub async fn playlist(&self, id: &str) -> Result<(Value, Vec<Value>)> {
    let pl = self.get(&format!("{API}/playlists/{id}"), &[("representation", "full")]).await?;
    let items = pl["tracks"].as_array().cloned().unwrap_or_default();
    let tracks = self.fill_stubs(items).await?;
    Ok((pl, tracks))
  }

  /// Лайки пользователя в SoundCloud (до `max` треков, новые первыми).
  pub async fn user_likes(&self, id: &str, max: usize) -> Result<Vec<Value>> {
    let mut pages = super::PageCursors::default();
    let mut out = Vec::new();
    let mut url = format!("{API}/users/{id}/track_likes?limit=200&linked_partitioning=1");
    loop {
      let page = self.get(&url, &[]).await?;
      for it in page["collection"].as_array().into_iter().flatten() {
        if it["track"].is_object() {
          out.push(it["track"].clone());
        }
      }
      match page["next_href"].as_str() {
        Some(next) if out.len() < max && pages.follow(next) => url = next.to_owned(),
        _ => break,
      }
    }
    out.truncate(max);
    Ok(out)
  }

  pub async fn user_likes_first(&self, id: &str, limit: usize) -> Result<Vec<Value>> {
    let v = self.get(&format!("{API}/users/{id}/track_likes?limit={limit}&linked_partitioning=1"), &[]).await?;
    Ok(v["collection"].as_array().into_iter().flatten().filter_map(|row| row["track"].as_object().map(|_| row["track"].clone())).take(limit).collect())
  }

  async fn fill_stubs(&self, items: Vec<Value>) -> Result<Vec<Value>> {
    let missing: Vec<String> = items
      .iter()
      .filter(|t| t["title"].is_null())
      .filter_map(|t| t["id"].as_u64().map(|n| n.to_string()))
      .collect();
    let mut full = std::collections::HashMap::new();
    for t in self.tracks_by_ids(&missing).await? {
      if let Some(n) = t["id"].as_u64() {
        full.insert(n, t);
      }
    }
    Ok(items
      .into_iter()
      .filter_map(|t| if t["title"].is_null() { t["id"].as_u64().and_then(|n| full.get(&n).cloned()) } else { Some(t) })
      .collect())
  }

  /// Похожие треки (`/tracks/{id}/related`) — кандидаты для своей волны и «Похожего» (SPEC §3.7).
  pub async fn related(&self, id: &str, limit: u32) -> Result<Vec<Value>> {
    let limit = limit.to_string();
    let v = self.get(&format!("{API}/tracks/{id}/related"), &[("limit", &limit)]).await?;
    Ok(v["collection"].as_array().cloned().unwrap_or_default())
  }

  /// Что за адресом soundcloud.com (трек, плейлист / альбом, пользователь) — `/resolve`.
  pub async fn resolve(&self, url: &str) -> Result<Value> {
    // 404 на `/resolve` — адрес не нашёлся, а не «трек удалён»: сам трек по id отвечает другим путём
    self.get(&format!("{API}/resolve"), &[("url", url)]).await.map_err(|e| {
      if e.to_string().ends_with("(HTTP 404)") { anyhow::anyhow!("SoundCloud: по ссылке ничего не нашлось") } else { e }
    })
  }

  /// Полные JSON треков по id (`/tracks?ids=`, порциями по 50); удалённых и закрытых в ответе нет.
  pub async fn tracks_by_ids(&self, ids: &[String]) -> Result<Vec<Value>> {
    let mut out = Vec::with_capacity(ids.len());
    for chunk in ids.chunks(50) {
      let v = self.get(&format!("{API}/tracks"), &[("ids", &chunk.join(","))]).await?;
      out.extend(v.as_array().into_iter().flatten().cloned());
    }
    Ok(out)
  }

  pub async fn track_json(&self, id: &str) -> Result<Value> {
    self.get(&format!("{API}/tracks/{id}"), &[]).await
  }

  /// JSON трека → ссылка на поток (вариант выбирает `pick_transcoding`).
  pub async fn stream(&self, track: &Value) -> Result<Source> {
    let t = pick_transcoding(track).ok_or_else(|| super::unplayable::unavailable("SoundCloud: у трека нет доступного потока"))?;
    if self.creds.oauth_token.is_none() && track["policy"] == "SNIP" && t["snipped"].as_bool() != Some(true) {
      return Err(super::unplayable::Unplayable::new(super::unplayable::Reason::Preview, "SoundCloud: доступен только отрывок").into());
    }
    let url = t["url"].as_str().ok_or_else(|| anyhow!("SoundCloud: пустая ссылка потока"))?;
    let auth = track["track_authorization"].as_str().unwrap_or("");
    if self.creds.oauth_token.is_none() && !public_stream_authority(url, auth) {
      return Err(super::unplayable::unavailable("SoundCloud: поток недоступен без входа"));
    }
    let data = self.get(url, &[("track_authorization", auth)]).await?;
    let link = data["url"].as_str().ok_or_else(|| anyhow!("SoundCloud: поток без ссылки"))?.to_owned();
    let quality = quality_label(t);
    Ok(if t["format"]["protocol"] == "progressive" {
      Source::File { url: link, quality }
    } else {
      Source::Hls { url: link, quality }
    })
  }
}

/// Публичный client_id с soundcloud.com (как `_sc_refresh_client_id` в selfbot): страница →
/// скрипты `a-v2.sndcdn.com/assets/*.js` с конца → `client_id:"<32 символа>"`.
pub async fn public_client_id(http: &reqwest::Client) -> Result<String> {
  let get = |url: String| async move {
    let r = http.get(&url).header("User-Agent", UA).send().await?;
    if !r.status().is_success() {
      return Err(http_error("SoundCloud", r.status()));
    }
    Ok::<String, anyhow::Error>(r.text().await?)
  };
  let page = get("https://soundcloud.com/".into()).await?;
  for src in script_urls(&page).into_iter().rev() {
    if let Ok(js) = get(src).await {
      if let Some(id) = find_client_id(&js) {
        return Ok(id);
      }
    }
  }
  Err(anyhow!("SoundCloud: не нашёл client_id на сайте — вставь свой в Настройки → Сервисы"))
}

fn script_urls(html: &str) -> Vec<String> {
  const START: &str = "https://a-v2.sndcdn.com/assets/";
  let mut out = Vec::new();
  let mut rest = html;
  while let Some(i) = rest.find(START) {
    let tail = &rest[i..];
    let end = tail.find('"').unwrap_or(tail.len());
    if tail[..end].ends_with(".js") {
      out.push(tail[..end].to_owned());
    }
    rest = &tail[end..];
  }
  out
}

fn find_client_id(js: &str) -> Option<String> {
  for pat in ["client_id:\"", "client_id=\""] {
    let mut rest = js;
    while let Some(i) = rest.find(pat) {
      let after = &rest[i + pat.len()..];
      let id: String = after.chars().take_while(|c| c.is_ascii_alphanumeric()).collect();
      if id.len() == 32 && after[32..].starts_with('"') {
        return Some(id);
      }
      rest = after;
    }
  }
  None
}

/// Лучший вариант, который умеют `<audio>` и hls.js: AAC HLS (больший битрейт) → mp3 файлом → mp3 HLS.
/// Зашифрованные (DRM) и Opus пропускаем; превью 30 с — только если другого нет.
/// «aac_160k» → «AAC 160», mp3 → «MP3 128» (битрейт у mp3_* в пресете не пишут).
pub fn quality_label(t: &Value) -> String {
  let preset = t["preset"].as_str().unwrap_or("");
  let codec = if t["format"]["mime_type"].as_str().unwrap_or("").contains("mpeg") { "MP3" } else { "AAC" };
  let kbps = preset.split('_').find_map(|p| p.strip_suffix('k').and_then(|n| n.parse::<u32>().ok())).unwrap_or(128);
  format!("{codec} {kbps}")
}

pub fn pick_transcoding(track: &Value) -> Option<&Value> {
  let list = track["media"]["transcodings"].as_array()?;
  let score = |t: &Value| -> Option<i32> {
    let proto = t["format"]["protocol"].as_str()?;
    let mime = t["format"]["mime_type"].as_str()?;
    let preset = t["preset"].as_str().unwrap_or("");
    // битрейт из пресета: "aac_160k" → 160; у mp3_* его нет — 128
    let kbps: i32 = preset
      .split('_')
      .find_map(|p| p.strip_suffix('k').and_then(|n| n.parse().ok()))
      .unwrap_or(128);
    let base = match (proto, mime) {
      ("hls", m) if m.starts_with("audio/mp4") => 3000,
      ("progressive", "audio/mpeg") => 2000,
      ("hls", "audio/mpeg") => 1000,
      _ => return None,
    } + kbps;
    Some(if t["snipped"].as_bool() == Some(true) { base - 10_000 } else { base })
  };
  list.iter().filter_map(|t| score(t).map(|s| (s, t))).max_by_key(|(s, _)| *s).map(|(_, t)| t)
}

pub fn catalog_metadata(track: &Value) -> Value {
  // Retain only fields used to match exact catalog entries and determine snippet policy.
  let formats = track["media"]["transcodings"].as_array().into_iter().flatten().map(|t|
    serde_json::json!({"format": {"protocol": t["format"]["protocol"], "mime_type": t["format"]["mime_type"]},
      "preset": t["preset"], "snipped": t["snipped"]})).collect::<Vec<_>>();
  serde_json::json!({"id": track["id"], "title": track["title"],
    "user": {"username": track["user"]["username"]},
    "publisher_metadata": {"artist": track["publisher_metadata"]["artist"]},
    "duration": track["duration"], "full_duration": track["full_duration"],
    "policy": track["policy"], "sharing": track["sharing"], "streamable": track["streamable"],
    "media": {"transcodings": formats}})
}

pub fn public_stream_authority(url: &str, authorization: &str) -> bool {
  !authorization.trim().is_empty() && url::Url::parse(url).ok().is_some_and(|u|
    u.scheme() == "https" && u.host_str() == Some("api-v2.soundcloud.com")
      && u.username().is_empty() && u.password().is_none() && u.port().is_none())
}

/// Anonymous playback only trusts explicit public policy and fresh metadata from
/// the anonymous request; absence of a field is not evidence of permission.
pub fn public_playback_metadata(track: &Value) -> bool {
  track["sharing"] == "public"
    && matches!(track["policy"].as_str(), Some("ALLOW" | "SNIP"))
    && track["streamable"].as_bool() == Some(true)
}

/// Играть можно только отрывок: `policy: SNIP` (без Go+) или лучший вариант потока — обрезанный.
pub fn is_snippet(track: &Value) -> bool {
  track["policy"] == "SNIP" || pick_transcoding(track).is_some_and(|t| t["snipped"].as_bool() == Some(true))
}

/// Ответ `/stream/users/{id}/reposts` → треки: только репосты треков (`track-repost`, у старых ответов —
/// просто `track`), репосты плейлистов и альбомов пропускаем. Повторный репост одного трека — один раз.
pub fn repost_tracks(page: &Value) -> Vec<Value> {
  let mut seen = std::collections::HashSet::new();
  page["collection"]
    .as_array()
    .into_iter()
    .flatten()
    .filter(|it| it["type"].as_str().is_none_or(|t| t.starts_with("track")))
    .map(|it| &it["track"])
    .filter(|t| t.is_object() && t["id"].as_u64().is_some_and(|id| seen.insert(id)))
    .cloned()
    .collect()
}

pub fn track_from_json(j: &Value) -> Option<Track> {
  let id = j["id"].as_u64()?;
  let user = &j["user"];
  let name = user["username"].as_str().unwrap_or("").to_owned();
  let cover = j["artwork_url"].as_str().or(user["avatar_url"].as_str()).map(big_artwork);
  Some(Track {
    ref_: format!("sc:{id}"),
    title: j["title"].as_str()?.to_owned(),
    artist: name.clone(),
    artists: vec![ArtistRef {
      ref_: format!("sca:{}", user["id"].as_u64().unwrap_or(0)),
      name,
      avatar_url: user["avatar_url"].as_str().map(str::to_owned),
    }],
    album: None,
    duration_ms: j["full_duration"].as_u64().or(j["duration"].as_u64()).unwrap_or(0),
    cover_url: cover,
    url: j["permalink_url"].as_str().map(str::to_owned),
    explicit: j["publisher_metadata"]["explicit"].as_bool().unwrap_or(false),
    available: j["policy"].as_str() != Some("BLOCK"),
    plays: j["playback_count"].as_u64(),
    tags: sc_tags(j),
    release_year: j["release_year"].as_u64().and_then(|n| u32::try_from(n).ok())
      .or_else(|| j["release_date"].as_str()?.get(..4)?.parse().ok()).filter(|y| (1000..=9999).contains(y)),
  })
}

pub fn artist_from_json(u: &Value) -> Option<Artist> {
  Some(Artist {
    ref_: format!("sca:{}", u["id"].as_u64()?),
    name: u["username"].as_str()?.to_owned(),
    avatar_url: u["avatar_url"].as_str().map(big_artwork),
    followers: u["followers_count"].as_u64(),
    url: u["permalink_url"].as_str().map(str::to_owned),
    listeners: None,
  })
}

/// Обложка плейлиста: своя, иначе первого трека.
fn playlist_cover(p: &Value) -> Option<String> {
  p["artwork_url"].as_str().or(p["tracks"][0]["artwork_url"].as_str()).map(big_artwork)
}

// На Главной нужна именно дата релиза. В каталоге по-прежнему допустима дата публикации.
fn released_album(p: &Value) -> Option<Album> {
  p["release_date"].as_str()?.get(..10)?;
  album_from_json(p)
}

/// Альбом SoundCloud — это плейлист с `set_type` album/ep; ref `scalb:<id>`.
pub fn album_from_json(p: &Value) -> Option<Album> {
  let user = &p["user"];
  let name = user["username"].as_str().unwrap_or("").to_owned();
  let date = p["release_date"].as_str().or(p["published_at"].as_str()).or(p["created_at"].as_str()).unwrap_or("");
  Some(Album {
    ref_: format!("scalb:{}", p["id"].as_u64()?),
    title: p["title"].as_str()?.to_owned(),
    artist: name.clone(),
    artists: user["id"]
      .as_u64()
      .map(|id| vec![ArtistRef { ref_: format!("sca:{id}"), name, avatar_url: user["avatar_url"].as_str().map(str::to_owned) }])
      .unwrap_or_default(),
    cover_url: playlist_cover(p),
    year: date.get(..4).and_then(|y| y.parse().ok()),
    released: date.get(..10).filter(|d| d.as_bytes().get(4) == Some(&b'-')).map(str::to_owned),
    track_count: p["track_count"].as_u64().unwrap_or(0) as u32,
    url: p["permalink_url"].as_str().map(str::to_owned),
    kind: None,
  })
}

pub fn playlist_from_json(p: &Value) -> Option<ServicePlaylist> {
  Some(ServicePlaylist {
    ref_: format!("scpl:{}", p["id"].as_u64()?),
    title: p["title"].as_str()?.to_owned(),
    owner: p["user"]["username"].as_str().unwrap_or("").to_owned(),
    cover_url: playlist_cover(p),
    track_count: p["track_count"].as_u64().unwrap_or(0) as u32,
  })
}

/// `…-large.jpg` → `…-t500x500.jpg`.
pub fn big_artwork(url: &str) -> String {
  url.replace("-large.", "-t500x500.")
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::json;

  #[test]
  fn search_pages_are_independent_and_do_not_count_displayed_items() {
    for (name, path, size) in [
      ("tracks", "tracks", 30), ("artists", "users", 12),
      ("albums", "albums", 12), ("playlists", "playlists_without_albums", 12),
    ] {
      let kind: SearchKind = serde_json::from_value(json!(name)).unwrap();
      assert_eq!(kind.endpoint(), (path, size));
      let full = json!({"collection": vec![Value::Null; size as usize]});
      assert_eq!(search_chunk(full.clone(), size, size).unwrap().1, Some(2 * size));
      assert_eq!(search_chunk(full, u32::MAX, size).unwrap().1, None);
      let gap = json!({"collection": [], "next_href": "next"});
      assert_eq!(search_chunk(gap, 0, size).unwrap().1, Some(size));
    }
  }

  #[test]
  fn search_pages_distinguish_the_end_from_an_invalid_reply() {
    assert!(search_chunk(json!({}), 0, 12).is_err());
    assert!(search_chunk(json!("bad reply"), 0, 12).is_err());
    assert!(search_chunk(json!({"collection":null}), 0, 12).is_err());
    let partial = json!({"collection": [1], "next_href": "https://example.invalid/?offset=17"});
    assert_eq!(search_chunk(partial, 12, 12).unwrap().1, Some(17));
    let last = json!({"collection": [1, 2], "next_href": null});
    assert_eq!(search_chunk(last, 2, 2).unwrap().1, None);
    assert_eq!(search_chunk(json!({"collection":[1]}), 30, 30).unwrap().1, None);
  }

  const SECRET: &str = "SECRETabcdefghijklmnopqrstuvwxyz";

  /// Текст ошибки `get` с секретным client_id (как его увидит пользователь).
  async fn sc_err(url: &str) -> String {
    let http = reqwest::Client::new();
    let creds = Creds { client_id: SECRET.into(), oauth_token: None };
    let e = SoundCloud { http: &http, creds: &creds }.get(url, &[("q", "a")]).await.unwrap_err();
    format!("{e:#}")
  }

  /// Сеть недоступна — client_id из адреса в текст ошибки не попадает.
  #[tokio::test]
  async fn send_error_hides_client_id() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    drop(listener);
    let e = sc_err(&format!("http://127.0.0.1:{port}/search/tracks")).await;
    assert!(!e.contains(SECRET), "{e}");
    assert!(!e.contains("client_id"), "{e}");
  }

  /// Ответ не JSON — client_id тоже не попадает.
  #[tokio::test]
  async fn decode_error_hides_client_id() {
    use std::io::{Read, Write};
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    std::thread::spawn(move || {
      let (mut sock, _) = listener.accept().unwrap();
      let mut buf = [0u8; 4096];
      let _ = sock.read(&mut buf);
      let body = "<html>не JSON</html>";
      let resp = format!("HTTP/1.1 200 OK\r\ncontent-type: text/html\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}", body.len());
      sock.write_all(resp.as_bytes()).unwrap();
    });
    let e = sc_err(&format!("http://127.0.0.1:{port}/search/tracks")).await;
    assert!(!e.contains(SECRET), "{e}");
    assert!(!e.contains("client_id"), "{e}");
  }

  #[test]
  fn anonymous_stream_requires_fresh_authorization_and_provider_https() {
    assert!(public_stream_authority("https://api-v2.soundcloud.com/media/fixture", "fixture"));
    for url in ["http://api-v2.soundcloud.com/media/fixture", "https://api-v2.soundcloud.com.evil.invalid/media",
      "https://name@api-v2.soundcloud.com/media", "https://api-v2.soundcloud.com:444/media"] {
      assert!(!public_stream_authority(url, "fixture"));
    }
    assert!(!public_stream_authority("https://api-v2.soundcloud.com/media", ""));
  }

  #[test]
  fn anonymous_metadata_requires_explicit_public_access() {
    let make = |sharing: &str, policy: &str, streamable: bool| json!({"sharing":sharing,"policy":policy,"streamable":streamable});
    assert!(public_playback_metadata(&make("public", "ALLOW", true)));
    assert!(public_playback_metadata(&make("public", "SNIP", true)));
    assert!(!public_playback_metadata(&make("private", "ALLOW", true)));
    assert!(!public_playback_metadata(&make("public", "BLOCK", true)));
    assert!(!public_playback_metadata(&make("public", "ALLOW", false)));
    assert!(!public_playback_metadata(&json!({"policy":"ALLOW"})));
    assert!(!public_playback_metadata(&json!({"sharing":"public","policy":"ALLOW"})));
  }

  #[test]
  fn catalog_cache_does_not_store_stream_authority() {
    let data = json!({"id": 123, "title": "fixture", "track_authorization": "secret", "policy": "SNIP",
      "media": {"transcodings": [{"url": "fixture-signed", "snipped": true, "format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}});
    let cached = catalog_metadata(&data);
    assert!(cached.get("track_authorization").is_none());
    assert!(cached["media"]["transcodings"][0].get("url").is_none());
    assert!(is_snippet(&cached));
    assert_eq!(cached["id"], 123);
  }

  #[test]
  fn reposts_keep_only_tracks_once() {
    let page = json!({"collection": [
      {"type": "track-repost", "track": {"id": 1, "title": "секундант"}},
      {"type": "playlist-repost", "playlist": {"id": 9, "title": "альбом"}},
      {"type": "track-repost", "track": {"id": 2, "title": "330"}},
      {"type": "track-repost", "track": {"id": 1, "title": "секундант"}},
      {"type": "track-repost", "track": null},
      {"track": {"id": 3, "title": "high"}}
    ]});
    let ids: Vec<u64> = repost_tracks(&page).iter().filter_map(|t| t["id"].as_u64()).collect();
    assert_eq!(ids, vec![1, 2, 3]);
    assert!(repost_tracks(&json!({})).is_empty());
  }

  fn tc(proto: &str, mime: &str, preset: &str, snipped: bool) -> Value {
    json!({"url": format!("u-{proto}-{preset}"), "preset": preset, "snipped": snipped,
           "format": {"protocol": proto, "mime_type": mime}})
  }

  #[test]
  fn picks_aac_hls_and_skips_drm_and_opus() {
    let t = json!({"media": {"transcodings": [
      tc("hls", "audio/mpeg", "mp3_1_0", false),
      tc("progressive", "audio/mpeg", "mp3_1_0", false),
      tc("ctr-encrypted-hls", "audio/mpeg", "mp3_1_0", false),
      tc("hls", "audio/ogg; codecs=\"opus\"", "opus_0_0", false),
      tc("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_160k", false),
      tc("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_96k", false),
    ]}});
    assert_eq!(pick_transcoding(&t).unwrap()["preset"], "aac_160k");
  }

  #[test]
  fn finds_scripts_and_client_id() {
    let html = r#"<script crossorigin src="https://a-v2.sndcdn.com/assets/0-a.js"></script>
      <link href="https://a-v2.sndcdn.com/assets/x.css"><script src="https://a-v2.sndcdn.com/assets/49-b.js"></script>"#;
    assert_eq!(script_urls(html), ["https://a-v2.sndcdn.com/assets/0-a.js", "https://a-v2.sndcdn.com/assets/49-b.js"]);
    let js = r#"a={client_id:"short"},b={client_id:"AbCdEfGhIjKlMnOpQrStUvWxYz012345",env:"production"}"#;
    assert_eq!(find_client_id(js).as_deref(), Some("AbCdEfGhIjKlMnOpQrStUvWxYz012345"));
  }

  /// Публичный client_id с сайта (сеть): `cargo test live_public -- --ignored`.
  #[tokio::test]
  #[ignore]
  async fn live_public_client_id() {
    let id = public_client_id(&reqwest::Client::new()).await.unwrap();
    assert_eq!(id.len(), 32);
  }

  #[test]
  fn snipped_only_if_nothing_else() {
    let t = json!({"media": {"transcodings": [
      tc("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_160k", true),
      tc("hls", "audio/mpeg", "mp3_1_0", false),
    ]}});
    assert_eq!(pick_transcoding(&t).unwrap()["preset"], "mp3_1_0");
  }

  #[test]
  fn snippet_by_policy_or_only_snipped_stream() {
    let full = tc("hls", "audio/mpeg", "mp3_1_0", false);
    let cut = tc("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_160k", true);
    assert!(!is_snippet(&json!({"policy": "ALLOW", "media": {"transcodings": [full.clone(), cut.clone()]}})));
    assert!(is_snippet(&json!({"policy": "ALLOW", "media": {"transcodings": [cut]}})));
    assert!(is_snippet(&json!({"policy": "SNIP", "media": {"transcodings": [full]}})));
  }

  /// Живая проверка: `SC_CLIENT_ID=… cargo test live -- --ignored --nocapture`.
  #[tokio::test]
  #[ignore]
  async fn live_search_and_stream() {
    let http = reqwest::Client::new();
    let client_id = match std::env::var("SC_CLIENT_ID") {
      Ok(id) => id,
      Err(_) => public_client_id(&http).await.unwrap(),
    };
    let creds = Creds { client_id, oauth_token: None };
    let sc = SoundCloud { http: &http, creds: &creds };
    let q = std::env::var("SC_QUERY").unwrap_or_else(|_| "lil peep".into());
    let found = sc.search(&q, 5).await.unwrap();
    assert!(!found.is_empty());
    let (track, json) = &found[0];
    let src = sc.stream(json).await.unwrap();
    let presets: Vec<_> = json["media"]["transcodings"].as_array().unwrap().iter()
      .map(|t| format!("{} {}", t["preset"], t["format"]["protocol"])).collect();
    println!("{} — {}: {presets:?} → {:?}", track.artist, track.title, pick_transcoding(json).unwrap()["preset"]);
    if let Source::Hls { url, .. } = src {
      let text = http.get(&url).send().await.unwrap().text().await.unwrap();
      assert!(text.starts_with("#EXTM3U"));
      println!("{}", &text[..text.len().min(1500)]);
    }
  }

  #[test]
  fn home_release_never_uses_upload_date() {
    let mut item = json!({"id": 77, "title": "GTA 666 GOLDEN EDITION", "created_at":"2026-12-21", "published_at":"2026-12-20"});
    assert!(released_album(&item).is_none());
    assert_eq!(album_from_json(&item).unwrap().released.as_deref(), Some("2026-12-20"));
    item["release_date"] = json!("2026-11-27T00:00:00Z");
    assert_eq!(released_album(&item).unwrap().released.as_deref(), Some("2026-11-27"));
  }

  #[test]
  fn playlist_json_to_album_and_phantom() {
    let p = json!({"id": 77, "title": "suffocate reality", "track_count": 9, "release_date": "2024-03-01T00:00:00Z",
      "artwork_url": null, "tracks": [{"id": 1, "artwork_url": "https://i1.sndcdn.com/a-large.jpg"}],
      "user": {"id": 5, "username": "extra"}, "permalink_url": "https://soundcloud.com/extra/sets/s"});
    let a = album_from_json(&p).unwrap();
    assert_eq!(a.ref_, "scalb:77");
    assert_eq!(a.year, Some(2024));
    assert_eq!(a.cover_url.as_deref(), Some("https://i1.sndcdn.com/a-t500x500.jpg"));
    assert_eq!(a.artists[0].ref_, "sca:5");
    let pl = playlist_from_json(&p).unwrap();
    assert_eq!((pl.ref_.as_str(), pl.owner.as_str(), pl.track_count), ("scpl:77", "extra", 9));
  }

  /// Живая проверка страниц (сеть): `cargo test live_pages -- --ignored --nocapture`.
  #[tokio::test]
  #[ignore]
  async fn live_resolve_links() {
    let http = reqwest::Client::new();
    let creds = Creds { client_id: public_client_id(&http).await.unwrap(), oauth_token: None };
    let sc = SoundCloud { http: &http, creds: &creds };
    // адрес берём из поиска — у треков он «имя-автора/имя-трека», угадывать нельзя
    let found = sc.search("lil peep", 1).await.unwrap();
    let link = found[0].1["permalink_url"].as_str().unwrap().to_owned();
    let t = sc.resolve(&link).await.unwrap();
    assert_eq!(t["kind"], "track", "{link}");
    assert!(track_from_json(&t).is_some());
    let user = link.rsplit_once('/').unwrap().0;
    let u = sc.resolve(user).await.unwrap();
    assert_eq!(u["kind"], "user", "{user}");
  }

  #[tokio::test]
  #[ignore]
  async fn live_pages() {
    let http = reqwest::Client::new();
    let creds = Creds { client_id: public_client_id(&http).await.unwrap(), oauth_token: None };
    let sc = SoundCloud { http: &http, creds: &creds };
    let (artists, albums, lists) = sc.search_more("lil peep", 5).await.unwrap();
    println!("{} артистов, {} альбомов, {} плейлистов", artists.len(), albums.len(), lists.len());
    let id = artists[0].ref_.trim_start_matches("sca:");
    let top = sc.top_tracks(id, 5).await.unwrap();
    assert!(top.iter().filter_map(track_from_json).count() > 0);
    if let Some(pl) = lists.first() {
      let (_, tracks) = sc.playlist(pl.ref_.trim_start_matches("scpl:")).await.unwrap();
      println!("{}: {} из {}", pl.title, tracks.len(), pl.track_count);
      assert!(tracks.iter().all(|t| !t["title"].is_null()));
    }
  }

  #[test]
  fn track_json_to_model() {
    let j = json!({"id": 2296053116u64, "title": "море стало моим домом.", "duration": 123000,
      "artwork_url": "https://i1.sndcdn.com/artworks-x-large.jpg", "permalink_url": "https://soundcloud.com/o/m",
      "policy": "ALLOW", "user": {"id": 5, "username": "одиссея", "avatar_url": "a"}});
    let t = track_from_json(&j).unwrap();
    assert_eq!(t.ref_, "sc:2296053116");
    assert_eq!(t.cover_url.as_deref(), Some("https://i1.sndcdn.com/artworks-x-t500x500.jpg"));
    assert_eq!(t.artists[0].ref_, "sca:5");
    assert!(t.available);
  }
}

/// Жанр и теги трека SoundCloud одной строкой в нижнем регистре — по ним волна понимает настроение.
fn sc_tags(j: &Value) -> Option<String> {
  let mut out = String::new();
  for k in ["genre", "tag_list"] {
    if let Some(v) = j[k].as_str().filter(|v| !v.trim().is_empty()) {
      if !out.is_empty() {
        out.push(' ');
      }
      out.push_str(&v.to_lowercase());
    }
  }
  (!out.is_empty()).then_some(out)
}
