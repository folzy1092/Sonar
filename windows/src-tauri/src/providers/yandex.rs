//! Яндекс Музыка: поиск, трек, ссылка на mp3. Заголовки и подпись — как в
//! server/tools/check_ym.py (проверено с ПК владельца 2026-11-12). Запросы — с IP компьютера
//! (вариант 3 из SPEC §3.7а), не чаще, чем просит пользователь.

use super::unplayable::Unplayable;
use super::{http_error, Account, Album, AlbumRef, Artist, ArtistRef, SearchKind, SearchResults, ServicePlaylist, Source, Track};
use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;

const API: &str = "https://api.music.yandex.net";
/// Соль подписи ссылки на mp3 (как в yandex-music-api).
const SALT: &str = "XGRlBW9FXlekgbPrRHuSiA";
/// Ключ подписи `get-file-info` (как в yandex-music-api).
const SIGN_KEY: &[u8] = b"p93jhgh689SBReK6ghtw62";

fn hmac_sha256(key: &[u8], msg: &[u8]) -> [u8; 32] {
  use sha2::{Digest, Sha256};
  let mut k = [0u8; 64];
  if key.len() > 64 {
    k[..32].copy_from_slice(&Sha256::digest(key));
  } else {
    k[..key.len()].copy_from_slice(key);
  }
  let (mut ipad, mut opad) = ([0x36u8; 64], [0x5cu8; 64]);
  for i in 0..64 {
    ipad[i] ^= k[i];
    opad[i] ^= k[i];
  }
  let inner = Sha256::new().chain_update(ipad).chain_update(msg).finalize();
  Sha256::new().chain_update(opad).chain_update(inner).finalize().into()
}

/// Подпись `get-file-info`: base64(HMAC-SHA256(ts + trackId + quality + codecs без запятых + transports)) без последнего символа.
pub fn file_info_sign(ts: &str, id: &str, quality: &str, codecs: &str, transports: &str) -> String {
  use base64::Engine;
  let msg = format!("{ts}{id}{quality}{}{transports}", codecs.replace(',', ""));
  let mut s = base64::engine::general_purpose::STANDARD.encode(hmac_sha256(SIGN_KEY, msg.as_bytes()));
  s.pop();
  s
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Creds {
  pub token: String,
}

pub struct Yandex<'a> {
  pub http: &'a reqwest::Client,
  pub creds: &'a Creds,
}

impl Yandex<'_> {
  fn req(&self, url: &str) -> reqwest::RequestBuilder {
    self.with_headers(self.http.get(url))
  }

  fn with_headers(&self, rb: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
    rb
      .header("X-Yandex-Music-Client", "YandexMusicAndroid/24023621")
      .header("User-Agent", "Yandex-Music-API")
      .header("Accept-Language", "ru")
      .header("Authorization", format!("OAuth {}", self.creds.token))
  }

  async fn get(&self, url: &str, query: &[(&str, &str)]) -> Result<Value> {
    let r = self.req(url).query(query).send().await?;
    if !r.status().is_success() {
      return Err(http_error("Яндекс Музыка", r.status()));
    }
    let v: Value = r.json().await?;
    Ok(v["result"].clone())
  }

  pub async fn account(&self) -> Result<Account> {
    let st = self.get(&format!("{API}/account/status"), &[]).await?;
    if st["account"]["uid"].is_null() {
      return Err(anyhow!("Яндекс Музыка: токен не подошёл"));
    }
    Ok(account_from_status(&st))
  }

  pub async fn search_page(&self, q: &str, kind: SearchKind, page: u32) -> Result<(SearchResults, Option<u32>)> {
    let category = match kind {
      SearchKind::Tracks => "track",
      SearchKind::Artists => "artist",
      SearchKind::Albums => "album",
      SearchKind::Playlists => "playlist",
    };
    let data = self.get(&format!("{API}/search"), &[
      ("text", q), ("type", category), ("page", &page.to_string()), ("nocorrect", "false"),
    ]).await?;
    search_chunk(&data, kind, page)
  }

  /// Исполнители, альбомы и плейлисты для вкладок поиска (один запрос `type=all`).
  pub async fn search_more(&self, q: &str, limit: u32) -> Result<(Vec<Artist>, Vec<Album>, Vec<ServicePlaylist>)> {
    let data = self
      .get(&format!("{API}/search"), &[("text", q), ("type", "all"), ("page", "0"), ("nocorrect", "false")])
      .await?;
    let list = |k: &str| data[k]["results"].as_array().cloned().unwrap_or_default();
    let n = limit as usize;
    Ok((
      list("artists").iter().filter_map(artist_from_json).take(n).collect(),
      list("albums").iter().filter_map(album_from_json).take(n).collect(),
      list("playlists").iter().filter_map(playlist_from_json).take(n).collect(),
    ))
  }

  /// Все треки исполнителя (до `max`) в порядке популярности Яндекса, с датой выхода альбома.
  pub async fn artist_tracks(&self, id: &str, max: usize) -> Result<Vec<(Track, Option<String>)>> {
    let mut out = Vec::new();
    let mut page = 0;
    loop {
      let v = self.get(&format!("{API}/artists/{id}/tracks"), &[("page", &page.to_string()), ("page-size", "100")]).await?;
      let list = v["tracks"].as_array().cloned().unwrap_or_default();
      if list.is_empty() {
        break;
      }
      for j in &list {
        let a = &j["albums"][0];
        let released = a["releaseDate"].as_str().map(|d| d.chars().take(10).collect()).or_else(|| a["year"].as_u64().map(|y| format!("{y}-01-01")));
        if let Some(t) = track_from_json(j) {
          out.push((t, released));
        }
      }
      let total = v["pager"]["total"].as_u64().unwrap_or(0) as usize;
      page += 1;
      if out.len() >= max || out.len() >= total {
        break;
      }
    }
    out.truncate(max);
    Ok(out)
  }

  /// Похожие исполнители (`/artists/{id}/similar` → `similarArtists`) — «Похожие» на странице исполнителя.
  pub async fn similar_artists(&self, id: &str) -> Result<Vec<Artist>> {
    let v = self.get(&format!("{API}/artists/{id}/similar"), &[]).await?;
    Ok(v["similarArtists"].as_array().map(|a| a.iter().filter_map(artist_from_json).collect()).unwrap_or_default())
  }

  /// Артист: шапка, популярные треки, альбомы (`brief-info`).
  pub async fn artist(&self, id: &str) -> Result<(Artist, Vec<Track>, Vec<Album>)> {
    let v = self.get(&format!("{API}/artists/{id}/brief-info"), &[]).await?;
    artist_page(&v).ok_or_else(|| anyhow!("Яндекс Музыка: артист не найден"))
  }

  pub async fn album(&self, id: &str) -> Result<(Album, Vec<Track>)> {
    let v = self.get(&format!("{API}/albums/{id}/with-tracks"), &[]).await?;
    let album = album_from_json(&v).ok_or_else(|| anyhow!("Яндекс Музыка: альбом не найден"))?;
    let tracks = v["volumes"]
      .as_array()
      .map(|vols| vols.iter().flat_map(|vol| vol.as_array().cloned().unwrap_or_default()).filter_map(|t| track_from_json(&t)).collect())
      .unwrap_or_default();
    Ok((album, tracks))
  }

  pub async fn user_playlists(&self, uid: &str) -> Result<Vec<ServicePlaylist>> {
    let v = self.get(&format!("{API}/users/{uid}/playlists/list"), &[]).await?;
    Ok(v.as_array().map(|a| a.iter().filter_map(playlist_from_json).collect()).unwrap_or_default())
  }

  /// Плейлист целиком: шапка и треки. Если треки пришли без данных — дозапрашиваем по id.
  pub async fn playlist(&self, uid: &str, kind: &str) -> Result<(ServicePlaylist, Vec<Track>)> {
    let v = self.get(&format!("{API}/users/{uid}/playlists/{kind}"), &[("rich-tracks", "true")]).await?;
    let head = playlist_from_json(&v).ok_or_else(|| anyhow!("Яндекс Музыка: плейлист не найден"))?;
    let items = v["tracks"].as_array().cloned().unwrap_or_default();
    let tracks = if items.iter().all(|i| i["track"].is_object()) {
      items.iter().filter_map(|i| track_from_json(&i["track"])).collect()
    } else {
      let ids: Vec<String> = items.iter().filter_map(|i| id_str(&i["id"])).collect();
      self.tracks(&ids).await?
    };
    Ok((head, tracks))
  }

  /// Лайки в Яндексе (до `max`, новые первыми).
  pub async fn likes(&self, uid: &str, max: usize) -> Result<Vec<Track>> {
    let v = self.get(&format!("{API}/users/{uid}/likes/tracks"), &[]).await?;
    let ids: Vec<String> = v["library"]["tracks"]
      .as_array()
      .map(|a| {
        a.iter()
          .filter_map(|t| {
            let id = id_str(&t["id"])?;
            Some(match id_str(&t["albumId"]) {
              Some(alb) => format!("{id}:{alb}"),
              None => id,
            })
          })
          .take(max)
          .collect()
      })
      .unwrap_or_default();
    self.tracks(&ids).await
  }

  /// Похожие треки (`/tracks/{id}/similar`) — кандидаты своей волны (SPEC §3.7). rotor не трогаем.
  pub async fn similar(&self, id: &str) -> Result<Vec<Track>> {
    let v = self.get(&format!("{API}/tracks/{id}/similar"), &[]).await?;
    Ok(v["similarTracks"].as_array().map(|a| a.iter().filter_map(track_from_json).collect()).unwrap_or_default())
  }

  /// Новинки Яндекса (`landing3/new-releases` → альбомы по id) — запасной вариант «Релизов».
  pub async fn new_releases(&self) -> Result<Vec<Album>> {
    let v = self.get(&format!("{API}/landing3/new-releases"), &[]).await?;
    let ids: Vec<String> = v["newReleases"].as_array().into_iter().flatten().filter_map(id_str).collect();
    let mut out = Vec::new();
    // Даты доступны только после запроса альбомов. Первый десяток ID может оказаться архивом.
    for batch in ids.chunks(50) {
      out.extend(self.release_batch(batch).await?);
    }
    Ok(out)
  }

  async fn release_batch(&self, ids: &[String]) -> Result<Vec<Album>> {
    let body = format!("album-ids={}", urlencoding::encode(&ids.join(",")));
    let r = self
      .with_headers(self.http.post(format!("{API}/albums")))
      .header("Content-Type", "application/x-www-form-urlencoded")
      .body(body)
      .send()
      .await?;
    if !r.status().is_success() {
      return Err(http_error("Яндекс Музыка", r.status()));
    }
    let v: Value = r.json().await?;
    Ok(v["result"].as_array().into_iter().flatten().filter_map(album_from_json).collect())
  }

  /// Треки по id (`POST /tracks`, порциями по 100), в том же порядке.
  pub async fn tracks(&self, ids: &[String]) -> Result<Vec<Track>> {
    let mut out = Vec::with_capacity(ids.len());
    for chunk in ids.chunks(100) {
      let body = format!("track-ids={}", urlencoding::encode(&chunk.join(",")));
      let r = self
        .with_headers(self.http.post(format!("{API}/tracks")))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .body(body)
        .send()
        .await?;
      if !r.status().is_success() {
        return Err(http_error("Яндекс Музыка", r.status()));
      }
      let v: Value = r.json().await?;
      out.extend(v["result"].as_array().into_iter().flatten().filter_map(track_from_json));
    }
    Ok(out)
  }

  pub async fn search(&self, q: &str, limit: u32) -> Result<Vec<Track>> {
    let data = self
      .get(&format!("{API}/search"), &[("text", q), ("type", "track"), ("page", "0"), ("nocorrect", "false")])
      .await?;
    Ok(data["tracks"]["results"]
      .as_array()
      .map(|a| a.iter().filter_map(track_from_json).take(limit as usize).collect())
      .unwrap_or_default())
  }

  /// Без потерь: `get-file-info` с `quality=lossless` → FLAC
  /// без шифрования (`transports=raw`). Подпись — HMAC-SHA256 параметров, как в yandex-music-api.
  /// Нет FLAC (нет Плюса, трек не в lossless) — None, дальше обычный mp3.
  pub async fn lossless_info(&self, id: &str) -> Result<Option<(String, String, u32)>> {
    let ts = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)?.as_secs().to_string();
    let codecs = "flac,flac-mp4,aac,he-aac,mp3";
    let transports = "raw";
    let sign = file_info_sign(&ts, id, "lossless", codecs, transports);
    let data = self
      .get(
        &format!("{API}/get-file-info"),
        &[("ts", &ts), ("trackId", id), ("quality", "lossless"), ("codecs", codecs), ("transports", transports), ("sign", &sign)],
      )
      .await?;
    Ok(full_lossless(&data["downloadInfo"]))
  }

  /// Сначала FLAC, затем полный MP3 с наибольшим битрейтом.
  pub async fn stream(&self, id: &str) -> Result<Source> {
    match self.lossless_info(id).await {
      Ok(Some((url, _, _))) => return Ok(Source::File { url, quality: "FLAC".into() }),
      Ok(None) => {}
      Err(e) => log::warn!("[yandex] lossless: {e}"),
    }
    let infos = self.get(&format!("{API}/tracks/{id}/download-info"), &[]).await?;
    let info = pick_mp3(&infos).ok_or_else(|| super::unplayable::unavailable("Яндекс Музыка: нет mp3 для этого трека"))?;
    // Never resolve or download the URL of a marked Yandex preview.
    if is_preview(info) {
      return Err(Unplayable::new(super::unplayable::Reason::Preview, "Яндекс Музыка: доступно только превью").into());
    }
    let xml_url = info["downloadInfoUrl"].as_str().ok_or_else(|| anyhow!("Яндекс Музыка: нет downloadInfoUrl"))?;
    let r = self.req(xml_url).send().await?;
    if !r.status().is_success() {
      return Err(http_error("Яндекс Музыка", r.status()));
    }
    let xml = r.text().await?;
    let url = signed_link(&xml).ok_or_else(|| anyhow!("Яндекс Музыка: не разобрал ссылку на файл"))?;
    let quality = match info["bitrateInKbps"].as_u64() {
      Some(kbps) if kbps > 0 => format!("MP3 {kbps}"),
      _ => "MP3".into(),
    };
    Ok(Source::File { url, quality })
  }
}

fn full_lossless(info: &Value) -> Option<(String, String, u32)> {
  let codec = info["codec"].as_str()?;
  if is_preview(info) || !matches!(codec, "flac" | "flac-mp4") || info["transport"] != "raw" {
    return None;
  }
  let url = info["url"].as_str().filter(|s| !s.trim().is_empty())
    .or_else(|| info["urls"][0].as_str().filter(|s| !s.trim().is_empty()))?;
  let bitrate = info["bitrate"].as_u64().unwrap_or(0) as u32;
  Some((url.to_owned(), codec.to_owned(), bitrate))
}

/// Вариант download-info — превью (отрывок), а не весь трек.
pub fn is_preview(info: &Value) -> bool {
  info["preview"].as_bool() == Some(true)
}

/// Выбирает полный MP3 перед превью, затем сравнивает битрейт.
fn pick_mp3(infos: &Value) -> Option<&Value> {
  infos.as_array()?.iter().filter(|info| info["codec"] == "mp3")
    .max_by_key(|info| (!is_preview(info), info["bitrateInKbps"].as_u64().unwrap_or(0)))
}

fn tag<'a>(xml: &'a str, name: &str) -> Option<&'a str> {
  let open = format!("<{name}>");
  let start = xml.find(&open)? + open.len();
  let end = xml[start..].find(&format!("</{name}>"))? + start;
  Some(&xml[start..end])
}

/// `https://{host}/get-mp3/{md5(SALT + path[1:] + s)}/{ts}{path}`.
pub fn signed_link(xml: &str) -> Option<String> {
  let (host, path, ts, s) = (tag(xml, "host")?, tag(xml, "path")?, tag(xml, "ts")?, tag(xml, "s")?);
  let sign = md5::compute(format!("{SALT}{}{s}", path.get(1..)?));
  Some(format!("https://{host}/get-mp3/{sign:x}/{ts}{path}"))
}

/// Ответ `/account/status` → аккаунт: имя, uid и есть ли Плюс (`plus.hasPlus`; нет поля — None).
pub(crate) fn account_from_status(st: &Value) -> Account {
  let acc = &st["account"];
  let name = acc["displayName"].as_str().or(acc["login"].as_str()).map(str::to_owned);
  // страница профиля — по логину (формат уже используется для ссылок на плейлисты)
  let profile_url = acc["login"]
    .as_str()
    .filter(|l| !l.is_empty())
    .map(|l| format!("https://music.yandex.ru/users/{}", urlencoding::encode(l)));
  Account { name, avatar_url: None, uid: id_str(&acc["uid"]), premium: st["plus"]["hasPlus"].as_bool(), profile_url }
}

fn id_str(v: &Value) -> Option<String> {
  v.as_str().map(str::to_owned).or_else(|| v.as_u64().map(|n| n.to_string()))
}

/// `avatars.yandex.net/…/%%` → `https://avatars.yandex.net/…/400x400`.
pub fn cover(uri: &str) -> String {
  format!("https://{}", uri.replace("%%", "400x400"))
}

fn artist_refs(v: &Value) -> Vec<ArtistRef> {
  v.as_array()
    .map(|a| {
      a.iter()
        .filter_map(|x| {
          Some(ArtistRef {
            ref_: format!("yma:{}", id_str(&x["id"])?),
            name: x["name"].as_str()?.to_owned(),
            avatar_url: x["cover"]["uri"].as_str().map(cover),
          })
        })
        .collect()
    })
    .unwrap_or_default()
}

/// Ответ `brief-info` → артист (со слушателями за месяц), популярные треки, альбомы.
pub fn artist_page(v: &Value) -> Option<(Artist, Vec<Track>, Vec<Album>)> {
  let mut artist = artist_from_json(&v["artist"])?;
  artist.listeners = v["stats"]["lastMonthListeners"].as_u64();
  let top = v["popularTracks"].as_array().map(|a| a.iter().filter_map(track_from_json).collect()).unwrap_or_default();
  let albums = v["albums"].as_array().map(|a| a.iter().filter_map(album_from_json).collect()).unwrap_or_default();
  Some((artist, top, albums))
}

pub fn artist_from_json(a: &Value) -> Option<Artist> {
  let id = id_str(&a["id"])?;
  Some(Artist {
    ref_: format!("yma:{id}"),
    name: a["name"].as_str()?.to_owned(),
    avatar_url: a["cover"]["uri"].as_str().or(a["ogImage"].as_str()).map(cover),
    followers: a["likesCount"].as_u64(),
    url: Some(format!("https://music.yandex.ru/artist/{id}")),
    listeners: None,
  })
}

pub fn album_from_json(a: &Value) -> Option<Album> {
  let id = id_str(&a["id"])?;
  let artists = artist_refs(&a["artists"]);
  Some(Album {
    ref_: format!("ymalb:{id}"),
    title: a["title"].as_str()?.to_owned(),
    artist: artists.iter().map(|x| x.name.trim()).filter(|n| !n.is_empty()).collect::<Vec<_>>().join(", "),
    artists,
    cover_url: a["coverUri"].as_str().or(a["ogImage"].as_str()).map(cover),
    year: a["year"].as_u64().map(|y| y as u32),
    released: a["releaseDate"].as_str().and_then(|d| d.get(..10)).map(str::to_owned),
    track_count: a["trackCount"].as_u64().unwrap_or(0) as u32,
    url: Some(format!("https://music.yandex.ru/album/{id}")),
    kind: None,
  })
}

pub fn playlist_from_json(p: &Value) -> Option<ServicePlaylist> {
  let uid = id_str(&p["uid"]).or_else(|| id_str(&p["owner"]["uid"]))?;
  let kind = id_str(&p["kind"])?;
  let pic = p["cover"]["uri"].as_str().or(p["cover"]["itemsUri"][0].as_str()).or(p["ogImage"].as_str());
  Some(ServicePlaylist {
    ref_: format!("ympl:{uid}:{kind}"),
    title: p["title"].as_str()?.to_owned(),
    owner: p["owner"]["name"].as_str().or(p["owner"]["login"].as_str()).unwrap_or("").to_owned(),
    cover_url: pic.map(cover),
    track_count: p["trackCount"].as_u64().unwrap_or(0) as u32,
  })
}

pub fn track_from_json(j: &Value) -> Option<Track> {
  let id = id_str(&j["id"])?;
  let mut title = j["title"].as_str()?.to_owned();
  if let Some(v) = j["version"].as_str().filter(|v| !v.is_empty()) {
    title = format!("{title} ({v})");
  }
  let artists = artist_refs(&j["artists"]);
  let album = &j["albums"][0];
  let album_id = id_str(&album["id"]);
  Some(Track {
    ref_: format!("ym:{id}"),
    title,
    artist: artists.iter().map(|a| a.name.trim()).filter(|n| !n.is_empty()).collect::<Vec<_>>().join(", "),
    album: album_id.as_ref().map(|a| AlbumRef {
      ref_: format!("ymalb:{a}"),
      title: album["title"].as_str().unwrap_or("").to_owned(),
    }),
    url: Some(match &album_id {
      Some(a) => format!("https://music.yandex.ru/album/{a}/track/{id}"),
      None => format!("https://music.yandex.ru/track/{id}"),
    }),
    artists,
    duration_ms: j["durationMs"].as_u64().unwrap_or(0),
    cover_url: j["coverUri"].as_str().or(album["coverUri"].as_str()).map(cover),
    explicit: j["contentWarning"].as_str() == Some("explicit"),
    available: j["available"].as_bool().unwrap_or(true),
    plays: None,
    release_year: album["year"].as_u64().and_then(|n| u32::try_from(n).ok())
      .or_else(|| album["releaseDate"].as_str()?.get(..4)?.parse().ok()).filter(|y| (1000..=9999).contains(y)),
    tags: j["albums"][0]["genre"].as_str().filter(|g| !g.is_empty()).map(|g| g.to_lowercase()),
  })
}

fn search_chunk(data: &Value, kind: SearchKind, page: u32) -> Result<(SearchResults, Option<u32>)> {
  let section = match kind {
    SearchKind::Tracks => &data["tracks"],
    SearchKind::Artists => &data["artists"],
    SearchKind::Albums => &data["albums"],
    SearchKind::Playlists => &data["playlists"],
  };
  if data["misspellResult"].as_bool() == Some(true) && section.is_null() {
    return Ok((SearchResults::default(), None));
  }
  let mut items = SearchResults::default();
  let total = section["total"].as_u64();
  if total == Some(0) { return Ok((items, None)); }
  let raw = section["results"].as_array().ok_or_else(|| anyhow!("Яндекс Музыка: нет списка результатов"))?;
  match kind {
    SearchKind::Tracks => items.tracks = raw.iter().filter_map(track_from_json).collect(),
    SearchKind::Artists => items.artists = raw.iter().filter_map(artist_from_json).collect(),
    SearchKind::Albums => items.albums = raw.iter().filter_map(album_from_json).collect(),
    SearchKind::Playlists => items.playlists = raw.iter().filter_map(playlist_from_json).collect(),
  }
  // Яндекс присылает номер страницы, а не смещение. Не отрезаем остаток ответа.
  let per_page = section["perPage"].as_u64().filter(|n| *n > 0).unwrap_or(raw.len() as u64);
  let next = page.checked_add(1).filter(|&next| match total {
    Some(total) if per_page > 0 => u64::from(next).saturating_mul(per_page) < total,
    _ => !raw.is_empty() && raw.len() as u64 >= per_page,
  });
  Ok((items, next))
}

#[cfg(test)]
mod tests {

  #[test]
  fn artist_page_reads_monthly_listeners() {
    let v = serde_json::json!({
      "artist": {"id": 41191, "name": "Земфира", "cover": {"uri": "avatars.yandex.net/get-music-content/1/a/%%"}},
      "stats": {"lastMonthListeners": 109_300},
      "popularTracks": [], "albums": []
    });
    let (artist, top, albums) = artist_page(&v).unwrap();
    assert_eq!(artist.listeners, Some(109_300));
    assert!(top.is_empty() && albums.is_empty());
    let none = serde_json::json!({"artist": {"id": 1, "name": "x"}});
    assert_eq!(artist_page(&none).unwrap().0.listeners, None, "нет статистики — без числа, а не 0");
    assert!(artist_page(&serde_json::json!({})).is_none());
  }
  use super::*;
  use serde_json::json;

  #[test]
  fn search_uses_provider_page_width_even_for_empty_or_filtered_rows() {
    let mut data = json!({"artists":{"total":35,"perPage":12,"results":[]}});
    assert_eq!(search_chunk(&data, SearchKind::Artists, 0).unwrap().1, Some(1));
    data["artists"]["results"] = json!([null,{"id":1,"name":"Example"}]);
    let (items, next) = search_chunk(&data, SearchKind::Artists, 1).unwrap();
    assert_eq!(items.artists.len(), 1);
    assert_eq!(next, Some(2));
    assert_eq!(search_chunk(&data, SearchKind::Artists, 2).unwrap().1, None);
    assert!(search_chunk(&data, SearchKind::Albums, 1).is_err());
    assert_eq!(search_chunk(&json!({"tracks":{"total":0}}), SearchKind::Tracks, 0).unwrap().1, None);
  }

  #[test]
  fn full_track_beats_preview() {
    let infos = json!([
      {"codec": "mp3", "bitrateInKbps": 320, "preview": true},
      {"codec": "mp3", "bitrateInKbps": 192, "preview": false},
    ]);
    let got = pick_mp3(&infos).unwrap();
    assert!(!is_preview(got));
    assert_eq!(got["bitrateInKbps"], 192);
    let only = json!([{"codec": "mp3", "bitrateInKbps": 128, "preview": true}]);
    assert!(is_preview(pick_mp3(&only).unwrap()));
  }

  #[test]
  fn only_full_lossless_is_usable_as_a_full_stream() {
    let mut info = json!({"codec": "flac", "url": "test", "transport": "raw", "bitrate": 987});
    assert_eq!(full_lossless(&info), Some(("test".into(), "flac".into(), 987)));
    info["preview"] = json!(true);
    assert!(full_lossless(&info).is_none());
    info["preview"] = json!(false);
    info["transport"] = json!("encraw");
    assert!(full_lossless(&info).is_none());
    info["transport"] = json!("raw");
    info["codec"] = json!("flac-mp4");
    info["url"] = json!("");
    info["urls"] = json!(["alternative"]);
    assert_eq!(full_lossless(&info).unwrap().0, "alternative");
    for codec in ["aac", "mp3", "flac-unknown"] {
      info["codec"] = json!(codec);
      assert!(full_lossless(&info).is_none());
    }
  }

  #[test]
  fn account_from_status_premium() {
    let st = json!({"account": {"uid": 42, "login": "anna", "displayName": "Анна"}, "plus": {"hasPlus": true}});
    let a = account_from_status(&st);
    assert_eq!((a.name.as_deref(), a.uid.as_deref(), a.avatar_url, a.premium), (Some("Анна"), Some("42"), None, Some(true)));
    let no = json!({"account": {"uid": "42", "login": "anna"}, "plus": {"hasPlus": false}});
    assert_eq!((account_from_status(&no).name.as_deref(), account_from_status(&no).premium), (Some("anna"), Some(false)));
    let missing = json!({"account": {"uid": 42, "login": "anna"}});
    assert_eq!(account_from_status(&missing).premium, None);
  }

  #[test]
  fn account_profile_link_from_login() {
    let st = json!({"account": {"uid": 42, "login": "anna.k", "displayName": "Анна"}});
    assert_eq!(account_from_status(&st).profile_url.as_deref(), Some("https://music.yandex.ru/users/anna.k"));
    // логин с лишним — не ломает адрес; нет логина — нет ссылки
    let odd = json!({"account": {"uid": 42, "login": "a b/c"}});
    assert_eq!(account_from_status(&odd).profile_url.as_deref(), Some("https://music.yandex.ru/users/a%20b%2Fc"));
    assert_eq!(account_from_status(&json!({"account": {"uid": 42}})).profile_url, None);
  }

  #[test]
  fn signs_link_like_library() {
    let xml = "<?xml version=\"1.0\"?><download-info><host>s1.storage.yandex.net</host>\
      <path>/rmusic/abc</path><ts>0005f</ts><region>-1</region><s>deadbeef</s></download-info>";
    let want = format!("{:x}", md5::compute(format!("{SALT}rmusic/abcdeadbeef")));
    assert_eq!(signed_link(xml).unwrap(), format!("https://s1.storage.yandex.net/get-mp3/{want}/0005f/rmusic/abc"));
  }

  #[test]
  fn clean_edition_requires_marker_same_artist_and_length() {
    let row = |id: u64, title: &str, artist: &str, ms: u64, warning: &str| track_from_json(&json!({"id": id, "title": title,
      "durationMs": ms, "contentWarning": warning, "artists": [{"id": 1, "name": artist}]})).unwrap();
    let original = row(1, "Song (Explicit)", "Artist", 180_000, "explicit");
    let clean = row(2, "song  (Clean Version)", "artist", 179_500, "");
    let pick = |rows: &[&Track]| clean_edition(&original, rows.iter().map(|t| (*t).clone()).collect()).map(|t| t.ref_);
    assert_eq!(edition_query(&original), "Artist Song");
    // нет метки E — ещё не значит чистая версия
    assert_eq!(pick(&[&row(3, "Song", "Artist", 180_000, "")]), None);
    assert_eq!(pick(&[&row(4, "Song (Clean)", "Other", 180_000, "")]), None);
    assert_eq!(pick(&[&row(5, "Song (Clean)", "Artist", 182_001, "")]), None);
    assert_eq!(pick(&[&row(6, "Song (Clean)", "Artist", 180_000, "explicit")]), None);
    assert_eq!(pick(&[&row(7, "Song (Clean)", "Artist", 178_500, ""), &clean]).as_deref(), Some("ym:2"));
    // у трека без метки E искать нечего
    assert!(clean_edition(&row(8, "Song", "Artist", 180_000, ""), vec![clean.clone()]).is_none());
  }

  #[test]
  fn original_edition_requires_explicit_candidate_and_clean_source_marker() {
    let row = |id: u64, title: &str, artist: &str, ms: u64, warning: &str| track_from_json(&json!({"id": id, "title": title,
      "durationMs": ms, "contentWarning": warning, "artists": [{"id": 1, "name": artist}]})).unwrap();
    let clean = row(1, "Song (Clean)", "Artist", 180_000, "");
    let original = row(2, "Song (Explicit)", "Artist", 179_500, "explicit");
    assert_eq!(edition_query(&clean), "Artist Song");
    assert!(needs_edition(&clean, false));
    assert!(!needs_edition(&clean, true));
    assert!(defer_cached_edition(&clean, false, false, false, false));
    assert!(defer_cached_edition(&original, true, false, false, false));
    assert!(!defer_cached_edition(&clean, false, true, false, false));
    assert!(!defer_cached_edition(&clean, false, false, true, false));
    assert!(!defer_cached_edition(&clean, false, false, false, true));
    // No alternate found is still an edition-policy response, not an exemption.
    assert!(!edition_request_current(true, false, true, false, false));
    assert!(!edition_request_current(false, false, false, false, false));
    assert!(!edition_request_current(false, false, true, true, true));
    assert!(edition_request_current(false, false, true, false, false));
    assert!(original_edition(&clean, vec![row(3, "Song", "Artist", 180_000, "")]).is_none());
    assert!(original_edition(&clean, vec![row(4, "Song", "Other", 180_000, "explicit")]).is_none());
    assert!(original_edition(&clean, vec![row(5, "Song", "Artist", 182_001, "explicit")]).is_none());
    assert!(original_edition(&clean, vec![row(6, "Song (Clean)", "Artist", 180_000, "explicit")]).is_none());
    let mut same_name = original.clone();
    same_name.artists[0].ref_ = "yma:999".into();
    assert!(original_edition(&clean, vec![same_name]).is_none());
    assert_eq!(preferred_edition(&clean, vec![original.clone()], false).map(|t| t.ref_).as_deref(), Some("ym:2"));
    assert!(original_edition(&row(7, "Song", "Artist", 180_000, ""), vec![original.clone()]).is_none());
    assert!(original_edition(&row(8, "Song (Clean]", "Artist", 180_000, ""), vec![original.clone()]).is_none());
    let mut unavailable = original.clone();
    unavailable.available = false;
    assert!(original_edition(&clean, vec![unavailable]).is_none());
    assert!(original_edition(&clean, vec![row(9, "Song [Explicit]", "Artist", 182_000, "explicit")]).is_some());
  }

  #[test]
  fn unmarked_source_requires_unique_exact_explicit_recording() {
    let source = track_from_json(&json!({"id": 1, "title": "Song", "durationMs": 180000,
      "artists": [{"id": 1, "name": "Artist"}]})).unwrap();
    let mut original = source.clone();
    original.ref_ = "ym:2".into();
    original.explicit = true;
    let mut other = original.clone();
    other.ref_ = "ym:3".into();
    let mut wrong = original.clone();
    wrong.artists[0].ref_ = "yma:9".into();
    let mut near = original.clone();
    near.duration_ms += 251;
    let mut unknown = original.clone();
    unknown.explicit = false;
    let mut unavailable = original.clone();
    unavailable.available = false;
    assert!(needs_unmarked_probe(&source));
    assert!(!needs_edition(&original, false));
    assert!(original_edition(&source, vec![wrong, near, unknown, unavailable]).is_none());
    assert!(original_edition(&source, vec![original.clone(), other]).is_none());
    let mut rounded = original.clone();
    rounded.duration_ms += 250;
    assert_eq!(original_edition(&source, vec![rounded.clone(), rounded]).unwrap().ref_, "ym:2");
    let mut art = original.clone();
    art.cover_url = Some("unrelated-cover".into());
    assert_eq!(original_edition(&source, vec![original.clone(), art]).unwrap().ref_, "ym:2");
    let mut contradictory = original.clone();
    contradictory.release_year = Some(2020);
    assert!(original_edition(&source, vec![original.clone(), contradictory]).is_none());
    assert_eq!(original_edition(&source, vec![original]).unwrap().ref_, "ym:2");
  }

  #[test]
  fn edition_ids_are_positive_bounded_decimal() {
    for id in ["ym:1", "ym:18446744073709551615"] { assert!(numeric_yandex_track_ref(id)); }
    for id in ["ym:", "ym:0", "ym:000", "ym:-1", "ym:１", "ym:123456789012345678901", "sp:1"] {
      assert!(!numeric_yandex_track_ref(id));
    }
  }

  #[test]
  fn unmarked_lookup_limits_and_revokes() {
    use std::time::{Duration, Instant};
    let now = Instant::now();
    let mut cache = EditionLookup::default();
    let EditionAdmission::Probe(first) = cache.begin("a", 1, now) else { panic!("first probe") };
    assert!(matches!(cache.begin("b", 1, now), EditionAdmission::Unavailable));
    cache.finish("a".into(), 1, first, Some(vec![]), now);
    assert!(matches!(cache.begin("a", 1, now), EditionAdmission::Rows(rows) if rows.is_empty()));
    let EditionAdmission::Probe(next) = cache.begin("a", 2, now) else { panic!("new scope") };
    cache.finish("a".into(), 1, first, Some(vec![]), now);
    assert!(matches!(cache.begin("a", 2, now), EditionAdmission::Unavailable));
    cache.finish("a".into(), 2, next, None, now);
    assert!(matches!(cache.begin("a", 2, now + Duration::from_secs(11)), EditionAdmission::Probe(_)));
  }

  #[test]
  fn picks_best_mp3_under_cap() {
    let infos = json!([
      {"codec": "mp3", "bitrateInKbps": 320}, {"codec": "mp3", "bitrateInKbps": 192},
      {"codec": "aac", "bitrateInKbps": 256}, {"codec": "mp3", "bitrateInKbps": 128}
    ]);
    assert_eq!(pick_mp3(&infos).unwrap()["bitrateInKbps"], 320);
  }

  #[test]
  fn playlist_album_artist_json() {
    let p = json!({"uid": 42, "kind": 3, "title": "Мне нравится", "trackCount": 217,
      "owner": {"uid": 42, "login": "folzy", "name": "Folzy"}, "cover": {"itemsUri": ["avatars.yandex.net/a/%%"]}});
    let pl = playlist_from_json(&p).unwrap();
    assert_eq!(pl.ref_, "ympl:42:3");
    assert_eq!(pl.owner, "Folzy");
    assert_eq!(pl.cover_url.as_deref(), Some("https://avatars.yandex.net/a/400x400"));
    let a = album_from_json(&json!({"id": 9, "title": "Come Over", "year": 2016, "trackCount": 7,
      "artists": [{"id": 7, "name": "Lil Peep"}], "coverUri": "x/%%"}))
    .unwrap();
    assert_eq!((a.ref_.as_str(), a.artist.as_str(), a.year), ("ymalb:9", "Lil Peep", Some(2016)));
    let ar = artist_from_json(&json!({"id": 7, "name": "Lil Peep", "likesCount": 100})).unwrap();
    assert_eq!((ar.ref_.as_str(), ar.followers), ("yma:7", Some(100)));
  }

  #[test]
  fn track_json_to_model() {
    let j = json!({"id": "123", "title": "Benz Truck", "version": "Remix", "durationMs": 160000,
      "coverUri": "avatars.yandex.net/get-music-content/1/%%", "available": true,
      "artists": [{"id": 7, "name": "Lil Peep"}], "albums": [{"id": 99, "title": "Come Over"}]});
    let t = track_from_json(&j).unwrap();
    assert_eq!(t.ref_, "ym:123");
    assert_eq!(t.title, "Benz Truck (Remix)");
    assert_eq!(t.artist, "Lil Peep");
    assert_eq!(t.cover_url.as_deref(), Some("https://avatars.yandex.net/get-music-content/1/400x400"));
    assert_eq!(t.url.as_deref(), Some("https://music.yandex.ru/album/99/track/123"));
  }

  #[test]
  fn hmac_matches_rfc4231() {
    // RFC 4231, тест 2
    let mac = super::hmac_sha256(b"Jefe", b"what do ya want for nothing?");
    let hex: String = mac.iter().map(|b| format!("{b:02x}")).collect();
    assert_eq!(hex, "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
  }

  #[tokio::test]
  #[ignore = "живой Яндекс на токене из keyring: печатает только форматы"]
  async fn live_quality_options() {
    let stored: crate::services::Stored<Creds> = crate::secrets::load("yandex").expect("Яндекс не подключён");
    let http = reqwest::Client::new();
    let ym = Yandex { http: &http, creds: &stored.creds };
    let q = std::env::var("YM_QUERY").unwrap_or_else(|_| "кизару дежавю".into());
    let found = ym.search(&q, 1).await.unwrap();
    let id = found[0].ref_.trim_start_matches("ym:").to_string();
    let infos = ym.get(&format!("{API}/tracks/{id}/download-info"), &[]).await.unwrap();
    let list: Vec<String> = infos.as_array().unwrap().iter().map(|i| format!("{} {}", i["codec"], i["bitrateInKbps"])).collect();
    println!("{} — {}: download-info {list:?}", found[0].artist, found[0].title);
    match ym.lossless_info(&id).await {
      Ok(Some((url, codec, br))) => {
        let r = http.get(&url).header("Range", "bytes=0-63").send().await.unwrap();
        let ct = r.headers().get("content-type").map(|v| v.to_str().unwrap_or("").to_owned());
        let len = r.headers().get("content-range").map(|v| v.to_str().unwrap_or("").to_owned());
        let b = r.bytes().await.unwrap();
        println!("lossless: {codec} {br} kbps, {ct:?} {len:?}, head {:?}", String::from_utf8_lossy(&b[4..12.min(b.len())]));
      }
      Ok(None) => println!("lossless: нет"),
      Err(e) => println!("lossless: ошибка {e}"),
    }
  }
}

fn edition_suffix(clean: bool) -> &'static regex::Regex {
  use std::sync::OnceLock;
  static CLEAN: OnceLock<regex::Regex> = OnceLock::new();
  static EXPLICIT: OnceLock<regex::Regex> = OnceLock::new();
  if clean {
    CLEAN.get_or_init(|| regex::Regex::new(r"(?i)\s*(?:\((?:clean(?: version| edit)?|censored|без мата|цензура)\)|\[(?:clean(?: version| edit)?|censored|без мата|цензура)\])\s*$").unwrap())
  } else {
    EXPLICIT.get_or_init(|| regex::Regex::new(r"(?i)\s*(?:\((?:explicit(?: version)?|uncensored|без цензуры)\)|\[(?:explicit(?: version)?|uncensored|без цензуры)\])\s*$").unwrap())
  }
}

pub(crate) fn edition_query(track: &Track) -> String {
  let title = edition_suffix(false).replace(&track.title, "");
  format!("{} {}", track.artist, edition_suffix(true).replace(&title, ""))
}

fn edition_artist_ids_agree(left: &Track, right: &Track) -> bool {
  fn ids(track: &Track) -> std::collections::BTreeSet<&str> {
    track.artists.iter().map(|artist| artist.ref_.as_str())
      .filter(|id| id.starts_with("yma:") && id.len() > 4).collect()
  }
  let (a, b) = (ids(left), ids(right));
  a.is_empty() || b.is_empty() || a == b
}

/// Bounded account-scoped metadata; positive and negative entries expire.
#[derive(Default)]
pub(crate) struct EditionLookup {
  epoch: Option<u64>,
  entries: std::collections::HashMap<String, (Vec<Track>, std::time::Instant)>,
  next_probe: Option<std::time::Instant>,
  active: Option<u64>,
  serial: u64,
}

pub(crate) enum EditionAdmission { Rows(Vec<Track>), Probe(u64), Unavailable }

impl EditionLookup {
  pub(crate) fn begin(&mut self, query: &str, epoch: u64, now: std::time::Instant) -> EditionAdmission {
    if self.epoch != Some(epoch) {
      *self = Self::default();
      self.epoch = Some(epoch);
    }
    if let Some((rows, expiry)) = self.entries.get(query) {
      if now < *expiry { return EditionAdmission::Rows(rows.clone()); }
    }
    if self.next_probe.is_some_and(|next| now < next) { return EditionAdmission::Unavailable; }
    let Some(ticket) = self.serial.checked_add(1) else { return EditionAdmission::Unavailable; };
    self.serial = ticket;
    self.active = Some(ticket);
    self.next_probe = Some(now + std::time::Duration::from_secs(5));
    EditionAdmission::Probe(ticket)
  }

  pub(crate) fn finish(&mut self, query: String, epoch: u64, ticket: u64, rows: Option<Vec<Track>>, now: std::time::Instant) {
    if self.epoch != Some(epoch) || self.active != Some(ticket) { return; }
    self.active = None;
    if self.entries.len() >= 128 && !self.entries.contains_key(&query) { self.entries.clear(); }
    let ttl = if rows.is_some() { 300 } else { 10 };
    self.entries.insert(query, (rows.unwrap_or_default().into_iter().take(12).collect(), now + std::time::Duration::from_secs(ttl)));
  }
}

fn edition_artist_ids(track: &Track) -> std::collections::BTreeSet<&str> {
  track.artists.iter().map(|a| a.ref_.as_str()).filter(|r| {
    r.strip_prefix("yma:").is_some_and(|id| !id.is_empty() && id.bytes().all(|b| b.is_ascii_digit()))
  }).collect()
}

pub(crate) fn needs_unmarked_probe(track: &Track) -> bool {
  let ids = edition_artist_ids(track);
  numeric_yandex_track_ref(&track.ref_) && !track.explicit && track.duration_ms > 0 &&
    !track.title.trim().is_empty() && !track.artist.trim().is_empty() &&
    !track.title.contains(['(', ')', '[', ']']) && !ids.is_empty() && ids.len() == track.artists.len()
}

pub(crate) fn needs_edition(track: &Track, censor: bool) -> bool {
  track.ref_.starts_with("ym:") && track.duration_ms > 0 &&
    if censor { track.explicit } else { !track.explicit && (edition_suffix(true).is_match(&track.title) || needs_unmarked_probe(track)) }
}

pub(crate) fn defer_cached_edition(track: &Track, censor: bool, offline: bool, pinned_elsewhere: bool, downloaded: bool) -> bool {
  !offline && !pinned_elsewhere && !downloaded && needs_edition(track, censor)
}

pub(crate) fn edition_request_current(censor: bool, current_censor: bool, pin_unchanged: bool,
  offline: bool, alternate: bool) -> bool {
  censor == current_censor && pin_unchanged && !(offline && alternate)
}

pub(crate) fn preferred_edition(track: &Track, rows: Vec<Track>, censor: bool) -> Option<Track> {
  if censor { clean_edition(track, rows) } else { original_edition(track, rows) }
}

fn edition_normalize(value: &str) -> String {
  value.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase()
}

pub(crate) fn numeric_yandex_track_ref(r: &str) -> bool {
  r.strip_prefix("ym:").is_some_and(|id| (1..=20).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_digit())
    && id.bytes().any(|b| b != b'0'))
}

fn same_edition_metadata(a: &Track, b: &Track) -> bool {
  let artists = |t: &Track| {
    t.artists.iter().map(|a| (a.ref_.clone(), edition_normalize(&a.name))).collect::<Vec<_>>()
  };
  let album = |t: &Track| t.album.as_ref().map(|a| (a.ref_.clone(), edition_normalize(&a.title)));
  edition_normalize(&a.title) == edition_normalize(&b.title) &&
    edition_normalize(&a.artist) == edition_normalize(&b.artist) &&
    artists(a) == artists(b) && a.duration_ms == b.duration_ms &&
    a.explicit == b.explicit && a.available == b.available &&
    album(a) == album(b) && a.release_year == b.release_year
}

pub(crate) fn original_edition(track: &Track, rows: Vec<Track>) -> Option<Track> {
  if !needs_edition(track, false) { return None }
  let title = edition_normalize(&edition_suffix(true).replace(&track.title, ""));
  let artist = edition_normalize(&track.artist);
  if title.is_empty() || artist.is_empty() { return None }
  let unmarked = needs_unmarked_probe(track);
  let eligible = |row: &Track| {
    numeric_yandex_track_ref(&row.ref_) && row.ref_ != track.ref_ && row.available && row.explicit &&
      row.duration_ms > 0 && row.duration_ms.abs_diff(track.duration_ms) <= (if unmarked { 250 } else { 2000 }) &&
      edition_normalize(&row.artist) == artist && edition_artist_ids_agree(track, row) &&
      (!unmarked || (edition_artist_ids(track) == edition_artist_ids(row) && edition_artist_ids(row).len() == row.artists.len())) &&
      !edition_suffix(true).is_match(&row.title) &&
      edition_normalize(&edition_suffix(false).replace(&row.title, "")) == title
  };
  if !unmarked {
    return rows.into_iter().filter(eligible).min_by_key(|row| row.duration_ms.abs_diff(track.duration_ms));
  }
  // Repeated catalogue rows are harmless only when all recording metadata
  // agrees. Conflicting metadata is not evidence for a unique edition.
  let mut distinct: std::collections::BTreeMap<&str, &Track> = std::collections::BTreeMap::new();
  for row in &rows {
    if !numeric_yandex_track_ref(&row.ref_) { continue }
    if let Some(old) = distinct.insert(&row.ref_, row) && !same_edition_metadata(old, row) {
      log::debug!("[ym-edition] duplicate-conflict");
      return None;
    }
  }
  let mut matches = distinct.into_values().filter(|row| eligible(row));
  let first = matches.next()?;
  if matches.next().is_some() {
    log::debug!("[ym-edition] ambiguous-explicit-edition");
    return None;
  }
  Some((*first).clone())
}

pub(crate) fn clean_edition(track: &Track, rows: Vec<Track>) -> Option<Track> {
  fn normalize(value: &str) -> String {
    value.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase()
  }
  if !track.ref_.starts_with("ym:") || !track.explicit || track.duration_ms == 0 { return None }
  let title = normalize(&edition_suffix(false).replace(&track.title, ""));
  let artist = normalize(&track.artist);
  if title.is_empty() || artist.is_empty() { return None }
  let suffix = edition_suffix(true);
  rows.into_iter().filter(|row| {
    row.ref_.starts_with("ym:") && row.ref_ != track.ref_ && row.available && !row.explicit &&
      row.duration_ms > 0 && row.duration_ms.abs_diff(track.duration_ms) <= 2000 &&
      normalize(&row.artist) == artist && edition_artist_ids_agree(track, &row) && suffix.is_match(&row.title) &&
      normalize(&suffix.replace(&row.title, "")) == title
  }).min_by_key(|row| row.duration_ms.abs_diff(track.duration_ms))
}
