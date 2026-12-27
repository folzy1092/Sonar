//! Страница исполнителя из сохранённого (PACK_3 §2.5): сервис не отвечает — шапка из каталога (прошлый ответ
//! `artist_page`), треки — только из Любимых и прослушанных (как iPhone `SavedArtistPage`, **правило менять в обоих
//! местах**): данные трека — из кэша `tracks`, где исполнитель среди `artists_json`. Порядок: сначала Любимые, потом
//! что чаще слушал, при равенстве — что слушал позже. Альбомов нет — их не сохраняем.

use super::{Store, LOCAL_USER};
use crate::providers::{Artist, ArtistPage, ArtistRef};
use anyhow::Result;
use rusqlite::{params, OptionalExtension};

/// Синк может принести те же кредиты в другом порядке, без фотографий.
/// Не переносим фото по индексу или по имени тёзки.
pub(super) fn track_credits(t: &crate::providers::Track, lookup: &mut rusqlite::Statement<'_>) -> Result<String> {
  let missing = |a: &ArtistRef| a.avatar_url.as_deref().is_none_or(|url| url.trim().is_empty());
  if !t.artists.iter().any(missing) {
    return Ok(serde_json::to_string(&t.artists)?);
  }
  let json: Option<String> = lookup.query_row([&t.ref_], |row| row.get(0)).optional()?;
  let Some(old) = json.and_then(|s| serde_json::from_str::<Vec<ArtistRef>>(&s).ok()) else {
    return Ok(serde_json::to_string(&t.artists)?);
  };
  let mut artists = t.artists.clone();
  for a in artists.iter_mut().filter(|a| missing(a)) {
    a.avatar_url = old.iter().find(|prev| {
      !a.ref_.is_empty() && a.ref_ == prev.ref_ && a.name.trim() == prev.name.trim() && !missing(prev)
    }).and_then(|prev| prev.avatar_url.clone());
  }
  Ok(serde_json::to_string(&artists)?)
}

/// Неполная карточка из лайков не должна стирать фотографию и данные страницы артиста.
impl Store {
  pub(super) fn merge_artist_card(&self, id: &str, incoming: &serde_json::Value) -> Result<Option<serde_json::Value>> {
    let Some(name) = incoming["name"].as_str().filter(|s| !s.trim().is_empty()) else { return Ok(None) };
    if incoming["ref"].as_str() != Some(id) {
      return Ok(None);
    }
    let mut card = incoming.clone();
    if let Some(old) = self.saved_artist(id)?.filter(|old| old.ref_ == id && old.name.trim() == name.trim()) {
      let prev = serde_json::to_value(old)?;
      for key in ["avatar_url", "url", "followers", "listeners"] {
        if !prev[key].is_null() && (card[key].is_null() || card[key].as_str().is_some_and(|s| s.trim().is_empty())) {
          card[key] = prev[key].clone();
        }
      }
    }
    Ok(Some(card))
  }
}

/// Сколько треков берём из кэша: страница всё равно показывает 10, остальное — по «Показать все».
const SAVED_TRACKS_LIMIT: i64 = 300;

impl Store {
  /// `None` — ни шапки, ни одного трека этого исполнителя не сохранено.
  pub fn saved_artist_page(&self, artist_ref: &str) -> Result<Option<ArtistPage>> {
    // artists_json пишет serde без пробелов: `[{"ref":"sca:1","name":…}]` — ищем точный кусок с ref и закрывающей кавычкой
    let needle = format!("\"ref\":{}", serde_json::to_string(artist_ref)?);
    let refs: Vec<String> = {
      let mut st = self.db.prepare(
        "SELECT t.ref FROM tracks t
         LEFT JOIN (SELECT ref, COUNT(*) AS n, MAX(played_at) AS last FROM plays WHERE user_id = ?2 GROUP BY ref) p
           ON p.ref = t.ref
         LEFT JOIN (SELECT ref FROM likes WHERE user_id = ?2 AND deleted = 0) l ON l.ref = t.ref
         WHERE instr(t.artists_json, ?1) > 0 AND (l.ref IS NOT NULL OR p.n IS NOT NULL)
         ORDER BY l.ref IS NOT NULL DESC, COALESCE(p.n, 0) DESC, COALESCE(p.last, 0) DESC, t.ref
         LIMIT ?3",
      )?;
      let rows = st.query_map(params![needle, LOCAL_USER, SAVED_TRACKS_LIMIT], |r| r.get(0))?;
      rows.collect::<rusqlite::Result<_>>()?
    };
    let top = self.tracks(&refs)?;
    let artist = match self.saved_artist(artist_ref)? {
      Some(a) => Some(a),
      None => top.iter().flat_map(|t| &t.artists).find(|a| a.ref_ == artist_ref).map(artist_from_ref),
    };
    Ok(artist.map(|artist| ArtistPage { artist, top, albums: Vec::new() }))
  }

  pub(crate) fn saved_artist(&self, artist_ref: &str) -> Result<Option<Artist>> {
    let json: Option<String> = self
      .db
      .query_row("SELECT json FROM catalog WHERE ref = ?1 AND kind = 'artist'", [artist_ref], |r| r.get(0))
      .optional()?;
    Ok(json.and_then(|s| serde_json::from_str(&s).ok()))
  }
}

fn artist_from_ref(a: &ArtistRef) -> Artist {
  Artist { ref_: a.ref_.clone(), name: a.name.clone(), avatar_url: a.avatar_url.clone(), followers: None, url: None, listeners: None }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::providers::Track;
  use crate::store::{now_ms, Play};

  fn track(r: &str, artists: &[(&str, &str)]) -> Track {
    Track {
      ref_: r.into(),
      title: r.into(),
      artist: artists[0].1.into(),
      artists: artists.iter().map(|(r, n)| ArtistRef { ref_: (*r).into(), name: (*n).into(), avatar_url: None }).collect(),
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

  fn refs(p: &ArtistPage) -> Vec<&str> {
    p.top.iter().map(|t| t.ref_.as_str()).collect()
  }

  #[test]
  fn nothing_saved_gives_none() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("sc:9", &[("sca:10", "B")])]).unwrap();
    assert!(s.saved_artist_page("sca:1").unwrap().is_none(), "sca:10 — не sca:1");
  }

  #[test]
  fn liked_then_played_then_last_played_and_header_from_catalog() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[
      track("sc:1", &[("sca:1", "A")]),
      track("sc:2", &[("sca:2", "B"), ("sca:1", "A")]),
      track("sc:3", &[("sca:1", "A")]),
      track("sc:4", &[("sca:2", "B")]),
      track("sc:5", &[("sca:1", "A")]),
      track("sc:6", &[("sca:1", "A")]),
    ])
    .unwrap();
    s.set_like("sc:3", true).unwrap();
    let play = |s: &mut Store, r: &str, at: i64| {
      s.add_play(&Play { ref_: r.into(), artist: "A".into(), context: None, played_at: at, listened_ms: 1 }).unwrap();
    };
    let t = now_ms();
    play(&mut s, "sc:2", t - 10);
    play(&mut s, "sc:2", t - 9);
    // один раз каждый — выше тот, что слушал позже
    play(&mut s, "sc:5", t - 8);
    play(&mut s, "sc:6", t - 7);
    // без шапки в каталоге — имя из трека; sc:1 не лайкнут и не слушан — его нет (как на iPhone)
    let p = s.saved_artist_page("sca:1").unwrap().unwrap();
    assert_eq!(p.artist.name, "A");
    assert_eq!(refs(&p), ["sc:3", "sc:2", "sc:6", "sc:5"]);
    assert!(p.albums.is_empty());
    // прошлый ответ страницы — шапка с числами
    let full = Artist { ref_: "sca:1".into(), name: "A full".into(), avatar_url: None, followers: Some(5), url: None, listeners: None };
    s.put_catalog("sca:1", "artist", &serde_json::to_value(&full).unwrap()).unwrap();
    let p = s.saved_artist_page("sca:1").unwrap().unwrap();
    assert_eq!((p.artist.name.as_str(), p.artist.followers), ("A full", Some(5)));
  }
}
