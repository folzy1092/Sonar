//! «Вкус» сам из статистики (docs/TASTE_AUTO.md): что слушал и лайкал каждый артист за 90 дней, связи соавторов —
//! сырьё для оттенков (`src/lib/taste-shades.ts`, iPhone `Core/Library/TasteShades.swift`), и круг артистов для
//! колокольчика новинок (§2.5). Ключ артиста — имя в нижнем регистре (`wave::artist_keys`, как `wave.artist_prefs`).

use super::{now_ms, Store, LOCAL_USER};
use crate::providers::registry::{parse_ref, RefKind};
use crate::providers::ArtistRef;
use anyhow::Result;
use rusqlite::params;
use serde::Serialize;
use std::collections::{HashMap, HashSet};

const DAY: i64 = 86_400_000;
/// Окно статистики оттенков.
pub const WINDOW_DAYS: i64 = 90;
/// «Слушаешь {artist}» — за две недели.
pub const RECENT_DAYS: i64 = 14;
/// Ранний пропуск — в первые 30 с.
pub const EARLY_SKIP_MS: i64 = 30_000;
const MAX_COVERS: usize = 4;

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct TasteArtist {
  pub key: String,
  pub name: String,
  pub plays: u32,
  pub recent: u32,
  pub liked: u32,
  pub skips: u32,
  pub covers: Vec<String>,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct TasteEdge {
  pub a: String,
  pub b: String,
  pub w: f64,
}

#[derive(Debug, Clone, Serialize, Default)]
pub struct TasteSources {
  pub artists: Vec<TasteArtist>,
  /// Соавторы: сколько общих треков (прослушанных или лайкнутых) у пары.
  pub edges: Vec<TasteEdge>,
}

#[derive(Default)]
struct Acc {
  name: String,
  plays: u32,
  recent: u32,
  liked: u32,
  skips: u32,
  covers: HashMap<String, u32>,
}

/// Имена артистов трека (как они на экране) — порядок и правила `wave::artist_names`, но без перевода в нижний регистр.
fn display_names(artist: &str, json: Option<&str>) -> Vec<String> {
  let list: Vec<ArtistRef> = json.and_then(|j| serde_json::from_str(j).ok()).unwrap_or_default();
  let mut out: Vec<String> = Vec::new();
  for a in &list {
    let n = a.name.trim();
    if !n.is_empty() && !out.iter().any(|o| o.to_lowercase() == n.to_lowercase()) {
      out.push(n.to_owned());
    }
  }
  if out.is_empty() && !artist.trim().is_empty() {
    out.push(artist.trim().to_owned());
  }
  out
}

impl Store {
  /// Сырьё оттенков за `WINDOW_DAYS`: прослушивания (и за 14 дней), лайки, ранние пропуски, обложки, пары соавторов.
  pub fn taste_sources(&self) -> Result<TasteSources> {
    let now = now_ms();
    let since = now - WINDOW_DAYS * DAY;
    let recent_since = now - RECENT_DAYS * DAY;
    let mut acc: HashMap<String, Acc> = HashMap::new();
    let mut pairs: HashMap<(String, String), HashSet<String>> = HashMap::new();
    let mut touch = |names: &[String], cover: Option<&str>, track: &str, f: &mut dyn FnMut(&mut Acc)| {
      let keys: Vec<String> = names.iter().map(|n| n.to_lowercase()).collect();
      for (n, k) in names.iter().zip(&keys) {
        let a = acc.entry(k.clone()).or_default();
        if a.name.is_empty() {
          a.name = n.clone();
        }
        f(a);
        if let Some(c) = cover.filter(|c| !c.is_empty()) {
          *a.covers.entry(c.to_owned()).or_insert(0) += 1;
        }
      }
      for i in 0..keys.len() {
        for j in i + 1..keys.len() {
          let (x, y) = if keys[i] < keys[j] {
            (&keys[i], &keys[j])
          } else {
            (&keys[j], &keys[i])
          };
          pairs.entry((x.clone(), y.clone())).or_default().insert(track.to_owned());
        }
      }
    };

    let mut st = self.db.prepare(
      "SELECT p.ref, p.artist, t.artists_json, t.cover_url, p.played_at FROM recommendation_plays p LEFT JOIN tracks t ON t.ref = p.ref
       WHERE p.user_id = ?1 AND p.played_at >= ?2",
    )?;
    let rows = st.query_map(params![LOCAL_USER, since], |r| {
      Ok((
        r.get::<_, String>(0)?,
        r.get::<_, String>(1)?,
        r.get::<_, Option<String>>(2)?,
        r.get::<_, Option<String>>(3)?,
        r.get::<_, i64>(4)?,
      ))
    })?;
    for row in rows {
      let (r, artist, json, cover, at) = row?;
      let names = display_names(&artist, json.as_deref());
      let fresh = at >= recent_since;
      touch(&names, cover.as_deref(), &r, &mut |a| {
        a.plays += 1;
        if fresh {
          a.recent += 1;
        }
      });
    }

    let mut st = self.db.prepare(
      "SELECT l.ref, t.artist, t.artists_json, t.cover_url FROM likes l JOIN tracks t ON t.ref = l.ref
       WHERE l.user_id = ?1 AND l.kind = 'track' AND l.deleted = 0",
    )?;
    let rows = st.query_map([LOCAL_USER], |r| {
      Ok((
        r.get::<_, String>(0)?,
        r.get::<_, String>(1)?,
        r.get::<_, Option<String>>(2)?,
        r.get::<_, Option<String>>(3)?,
      ))
    })?;
    for row in rows {
      let (r, artist, json, cover) = row?;
      let names = display_names(&artist, json.as_deref());
      touch(&names, cover.as_deref(), &r, &mut |a| a.liked += 1);
    }

    // пропуск пишется строкой `track.artist` (у Яндекса совместный трек — «A, B»), поэтому главного артиста берём из
    // карточки трека, как iPhone (`TasteSources.build`): иначе «A, B» стал бы отдельным «артистом» с подсказкой «Реже?»
    let mut st = self.db.prepare(
      "SELECT s.artist, t.artists_json FROM skips s LEFT JOIN tracks t ON t.ref = s.ref
       WHERE s.user_id = ?1 AND s.at >= ?2 AND s.played_ms < ?3",
    )?;
    let rows = st.query_map(params![LOCAL_USER, since, EARLY_SKIP_MS], |r| {
      Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?))
    })?;
    for row in rows {
      let (artist, json) = row?;
      let Some(name) = display_names(&artist, json.as_deref()).into_iter().next() else { continue };
      let key = name.to_lowercase();
      let a = acc.entry(key).or_default();
      if a.name.is_empty() {
        a.name = name;
      }
      a.skips += 1;
    }

    let mut artists: Vec<TasteArtist> = acc
      .into_iter()
      .filter(|(k, _)| !k.is_empty())
      .map(|(key, a)| {
        let mut covers: Vec<(String, u32)> = a.covers.into_iter().collect();
        covers.sort_by(|x, y| y.1.cmp(&x.1).then_with(|| x.0.cmp(&y.0)));
        TasteArtist {
          key,
          name: a.name,
          plays: a.plays,
          recent: a.recent,
          liked: a.liked,
          skips: a.skips,
          covers: covers.into_iter().take(MAX_COVERS).map(|c| c.0).collect(),
        }
      })
      .collect();
    artists.sort_by(|x, y| y.plays.cmp(&x.plays).then_with(|| x.key.cmp(&y.key)));
    let mut edges: Vec<TasteEdge> = pairs.into_iter().map(|((a, b), t)| TasteEdge { a, b, w: t.len() as f64 }).collect();
    edges.sort_by(|x, y| x.a.cmp(&y.a).then_with(|| x.b.cmp(&y.b)));
    Ok(TasteSources { artists, edges })
  }

  /// Исполнители для колокольчика новинок (TASTE_AUTO §2.5): подписки (кроме «Реже» / «Никогда») и артисты из `allow`
  /// (оттенки с долей ≥ 2 % и «Чаще» — считает `taste-shades.ts` `releaseArtistKeys`). `allow = None` — прежнее
  /// поведение: подписки и самые слушаемые. Ссылки `sca:` / `yma:` только реализованных сервисов, по одной на артиста.
  pub fn release_artist_refs_for(&self, n: usize, allow: Option<&HashSet<String>>, block: &HashSet<String>) -> Result<Vec<String>> {
    let Some(allow) = allow else {
      return self.release_artist_refs(n);
    };
    let ok = |r: &str| matches!(parse_ref(r), Some((s, RefKind::Artist)) if s.implemented);
    let mut out: Vec<String> = Vec::new();
    let mut keys: HashSet<String> = HashSet::new();
    for a in self.saved_artists()? {
      let k = a.name.trim().to_lowercase();
      if ok(&a.ref_) && !block.contains(&k) && !out.contains(&a.ref_) {
        keys.insert(k);
        out.push(a.ref_);
      }
    }
    let mut st = self.db.prepare(
      "SELECT t.artists_json, COUNT(p.id) AS c FROM tracks t LEFT JOIN recommendation_plays p ON p.ref = t.ref AND p.user_id = ?1
       WHERE t.artists_json IS NOT NULL GROUP BY t.ref ORDER BY c DESC LIMIT 3000",
    )?;
    let rows = st.query_map([LOCAL_USER], |r| r.get::<_, Option<String>>(0))?;
    for json in rows.flatten().flatten() {
      let Ok(list) = serde_json::from_str::<Vec<ArtistRef>>(&json) else {
        continue;
      };
      for a in list {
        let k = a.name.trim().to_lowercase();
        if allow.contains(&k) && !block.contains(&k) && !keys.contains(&k) && ok(&a.ref_) {
          keys.insert(k);
          out.push(a.ref_);
        }
      }
      if out.len() >= n {
        break;
      }
    }
    out.truncate(n);
    Ok(out)
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::providers::Track;
  use crate::store::Play;

  fn track(r: &str, artists: &[(&str, &str)], cover: &str) -> Track {
    Track {
      ref_: r.into(),
      title: format!("T{r}"),
      artist: artists.iter().map(|a| a.1).collect::<Vec<_>>().join(", "),
      artists: artists
        .iter()
        .map(|(r, n)| ArtistRef {
          ref_: (*r).into(),
          name: (*n).into(),
          avatar_url: None,
        })
        .collect(),
      album: None,
      duration_ms: 200_000,
      cover_url: Some(cover.into()),
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    }
  }

  #[test]
  fn sources_count_plays_likes_skips_and_co_artists() {
    let mut s = Store::memory().unwrap();
    let t1 = track("sc:1", &[("sca:1", "Lil Peep"), ("sca:2", "XXX")], "c1");
    let t2 = track("sc:2", &[("sca:1", "Lil Peep")], "c2");
    s.upsert_tracks(&[t1.clone(), t2.clone()]).unwrap();
    for (r, a) in [("sc:1", "Lil Peep"), ("sc:2", "Lil Peep"), ("sc:2", "Lil Peep")] {
      s.add_play(&Play {
        ref_: r.into(),
        artist: a.into(),
        context: None,
        played_at: now_ms(),
        listened_ms: 60_000,
      })
      .unwrap();
      std::thread::sleep(std::time::Duration::from_millis(2));
    }
    s.set_like(&t1.ref_, true).unwrap();
    s.add_skip("sc:9", "Other", 4_000).unwrap();
    s.add_skip("sc:9", "Other", 60_000).unwrap();
    let src = s.taste_sources().unwrap();
    let peep = src.artists.iter().find(|a| a.key == "lil peep").unwrap();
    assert_eq!((peep.plays, peep.recent, peep.liked, peep.name.as_str()), (3, 3, 1, "Lil Peep"));
    // c1: прослушивание + лайк, c2: два прослушивания — поровну, дальше по адресу
    assert_eq!(peep.covers, vec!["c1".to_owned(), "c2".to_owned()]);
    let xxx = src.artists.iter().find(|a| a.key == "xxx").unwrap();
    assert_eq!((xxx.plays, xxx.liked), (1, 1));
    assert_eq!(src.artists.iter().find(|a| a.key == "other").map(|a| a.skips), Some(1));
    assert_eq!(
      src.edges,
      vec![TasteEdge {
        a: "lil peep".into(),
        b: "xxx".into(),
        w: 1.0
      }]
    );
  }

  #[test]
  fn skip_of_joint_track_goes_to_main_artist() {
    let mut s = Store::memory().unwrap();
    s.upsert_tracks(&[track("ym:7", &[("yma:1", "Oxxxymiron"), ("yma:2", "Markul")], "c")]).unwrap();
    s.add_skip("ym:7", "Oxxxymiron, Markul", 3_000).unwrap();
    let src = s.taste_sources().unwrap();
    assert_eq!(src.artists.iter().find(|a| a.key == "oxxxymiron").map(|a| a.skips), Some(1));
    assert!(src.artists.iter().all(|a| a.key != "oxxxymiron, markul"));
  }

  #[test]
  fn release_refs_follow_allow_and_block() {
    let mut s = Store::memory().unwrap();
    let t1 = track("sc:1", &[("sca:1", "Big")], "c1");
    let t2 = track("sc:2", &[("sca:2", "Once")], "c2");
    s.upsert_tracks(&[t1, t2]).unwrap();
    let allow: HashSet<String> = ["big".to_owned()].into();
    let refs = s.release_artist_refs_for(10, Some(&allow), &HashSet::new()).unwrap();
    assert_eq!(refs, vec!["sca:1".to_owned()]);
    let block: HashSet<String> = ["big".to_owned()].into();
    assert!(s.release_artist_refs_for(10, Some(&allow), &block).unwrap().is_empty());
  }
}
