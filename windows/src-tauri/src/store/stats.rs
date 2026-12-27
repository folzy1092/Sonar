//! Статистика из локальной таблицы `plays` (SPEC §3.8, pc/Screenshot_32). Формат — `Stats` из
//! docs/API.md §5 (`GET /stats`) плюс поля экрана «Статистика»: на сервере считается так же.

use super::{now_ms, Store, LOCAL_USER};
use crate::providers::{
  registry::{parse_ref, RefKind},
  ArtistRef,
};
use anyhow::Result;
use rusqlite::params;
use serde::Serialize;
use std::collections::{HashMap, HashSet};

pub(super) const HOUR: i64 = 3600 * 1000;
pub(super) const DAY: i64 = 24 * HOUR;
const WEEKDAYS: [&str; 7] = ["пн", "вт", "ср", "чт", "пт", "сб", "вс"];
const MONTHS: [&str; 12] = ["янв", "фев", "мар", "апр", "май", "июн", "июл", "авг", "сен", "окт", "ноя", "дек"];

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Bucket {
  pub label: String,
  pub value_ms: i64,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct ArtistStat {
  pub name: String,
  pub avatar_url: Option<String>,
  #[serde(rename = "ref")]
  pub ref_: Option<String>,
  pub ms: i64,
  pub plays: i64,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct TrackStat {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub title: String,
  pub artist: String,
  pub cover_url: Option<String>,
  pub plays: i64,
  pub ms: i64,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Stats {
  pub period: String,
  pub total_ms: i64,
  /// Изменение времени к прошлому такому же периоду, % (None — сравнивать не с чем).
  pub delta_pct: Option<i64>,
  pub buckets: Vec<Bucket>,
  pub top_artist: Option<ArtistStat>,
  pub more_artists: Vec<ArtistStat>,
  pub top_tracks: Vec<TrackStat>,
  /// Прослушиваний, разных треков, разных артистов.
  pub plays: i64,
  pub tracks: i64,
  pub artists: i64,
  /// Дней подряд со слушанием (по сегодня или вчера) — за всё время.
  pub streak_days: i64,
  /// Час, когда слушаешь больше всего (0–23, местное время).
  pub peak_hour: Option<u32>,
  /// Треков в день (в среднем по дням, когда слушал).
  pub per_day: i64,
  /// Любимый день недели: 0 — пн … 6 — вс.
  pub fav_weekday: Option<u32>,
}

pub(super) struct Row {
  pub(super) ref_: String,
  pub(super) artist: String,
  pub(super) played_at: i64,
  pub(super) listened_ms: i64,
}

/// Начала текущего и предыдущего периода по тем же календарным дням и месяцам, что на графике.
fn period_starts(period: &str, today: i64, tz: i64) -> Option<(i64, i64)> {
  let at_midnight = |day| day * DAY - tz * 60_000;
  if let Some(n) = day_count(period) {
    return Some((at_midnight(today - n + 1), at_midnight(today - 2 * n + 1)));
  }
  let n = month_count(period);
  if period != "half_year" && period != "year" {
    return None;
  }
  let current = month_index(today);
  let start = |i| at_midnight(month_start(i));
  Some((start(current - n + 1), start(current - 2 * n + 1)))
}

fn day_count(period: &str) -> Option<i64> {
  match period {
    "day" => Some(1),
    "week" => Some(7),
    "month" => Some(30),
    _ => None,
  }
}

fn month_count(period: &str) -> i64 {
  match period {
    "half_year" => 6,
    "year" => 12,
    _ => 24,
  }
}

fn month_index(day: i64) -> i64 {
  let (year, month) = year_month(day);
  year * 12 + i64::from(month) - 1
}

fn month_start(index: i64) -> i64 {
  let month = index.rem_euclid(12) + 1;
  let year = index.div_euclid(12) - i64::from(month <= 2);
  let era = year.div_euclid(400);
  let year_of_era = year.rem_euclid(400);
  let march_index = (month + 9) % 12;
  era * 146_097 + year_of_era * 365 + year_of_era / 4 - year_of_era / 100
    + (153 * march_index + 2) / 5 - 719_468
}

/// Дни от эпохи в местном времени (смещение — минуты к UTC, как `-getTimezoneOffset()`).
pub(super) fn local_day(ts: i64, tz_min: i64) -> i64 {
  (ts + tz_min * 60_000).div_euclid(DAY)
}

/// 1970-01-01 — четверг; 0 = пн.
fn weekday(day: i64) -> u32 {
  ((day + 3).rem_euclid(7)) as u32
}

/// Гражданская дата по дню от эпохи (алгоритм Howard Hinnant) — нужен только месяц и год.
pub(super) fn year_month(day: i64) -> (i64, u32) {
  let z = day + 719_468;
  let era = z.div_euclid(146_097);
  let doe = z - era * 146_097;
  let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
  let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
  let mp = (5 * doy + 2) / 153;
  let m = (if mp < 10 { mp + 3 } else { mp - 9 }) as u32;
  let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
  (y, m)
}

fn buckets(period: &str, rows: &[Row], now: i64, tz: i64) -> Vec<Bucket> {
  let today = local_day(now, tz);
  match period {
    "day" => {
      let mut v = vec![0i64; 24];
      for r in rows {
        let h = ((r.played_at + tz * 60_000).rem_euclid(DAY) / HOUR) as usize;
        v[h] += r.listened_ms;
      }
      v.into_iter().enumerate().map(|(h, ms)| Bucket { label: format!("{h}"), value_ms: ms }).collect()
    }
    "week" | "month" => {
      let n = day_count(period).unwrap() as usize;
      let mut v = vec![0i64; n];
      for r in rows {
        let back = today - local_day(r.played_at, tz);
        if (0..n as i64).contains(&back) {
          v[n - 1 - back as usize] += r.listened_ms;
        }
      }
      v.into_iter()
        .enumerate()
        .map(|(i, ms)| {
          let d = today - (n as i64 - 1 - i as i64);
          let label = if period == "week" { WEEKDAYS[weekday(d) as usize].to_owned() } else { format!("{}", d - today) };
          Bucket { label, value_ms: ms }
        })
        .collect()
    }
    _ => {
      // по месяцам: полгода — 6, год — 12, всё время — до 24 последних
      let n = month_count(period) as usize;
      let cur = month_index(today);
      let mut v = vec![0i64; n];
      for r in rows {
        let back = cur - month_index(local_day(r.played_at, tz));
        if (0..n as i64).contains(&back) {
          v[n - 1 - back as usize] += r.listened_ms;
        }
      }
      let mut out: Vec<Bucket> = v
        .into_iter()
        .enumerate()
        .map(|(i, ms)| {
          let k = cur - (n as i64 - 1 - i as i64);
          Bucket { label: MONTHS[k.rem_euclid(12) as usize].to_owned(), value_ms: ms }
        })
        .collect();
      if period == "all" {
        // всё время: без пустых месяцев в начале
        // всё время: без пустых месяцев в начале, но не меньше полугода — график читается
        let first = out.iter().position(|b| b.value_ms > 0).unwrap_or(out.len()).min(out.len().saturating_sub(6));
        out.drain(..first);
      }
      out
    }
  }
}

/// Дни подряд со слушанием, заканчивая сегодня (или вчера — сегодня ещё не слушал).
fn streak(days: &HashSet<i64>, today: i64) -> i64 {
  let mut d = if days.contains(&today) { today } else { today - 1 };
  let mut n = 0;
  while days.contains(&d) {
    n += 1;
    d -= 1;
  }
  n
}

impl Store {
  pub(super) fn play_rows(&self, from: Option<i64>, to: i64) -> Result<Vec<Row>> {
    let mut st = self.db.prepare(
      "SELECT ref, artist, played_at, listened_ms FROM listening_corrected
       WHERE user_id = ?1 AND played_at >= ?2 AND played_at < ?3 ORDER BY played_at",
    )?;
    let rows = st.query_map(params![LOCAL_USER, from.unwrap_or(0), to], |r| {
      Ok(Row { ref_: r.get(0)?, artist: r.get(1)?, played_at: r.get(2)?, listened_ms: r.get(3)? })
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
  }

  /// Статистика за период (`day` / `week` / `month` / `half_year` / `year` / `all`).
  pub fn stats(&self, period: &str, tz_min: i64) -> Result<Stats> {
    self.stats_at(period, tz_min, now_ms())
  }

  fn stats_at(&self, period: &str, tz_min: i64, now: i64) -> Result<Stats> {
    let bounds = period_starts(period, local_day(now, tz_min), tz_min);
    let from = bounds.map(|(current, _)| current);
    let rows = self.play_rows(from, now + 1)?;
    let total_ms: i64 = rows.iter().map(|r| r.listened_ms).sum();

    let delta_pct = match bounds {
      Some((current, previous)) => {
        let prev: i64 = self.play_rows(Some(previous), current)?.iter().map(|r| r.listened_ms).sum();
        (prev > 0).then(|| ((total_ms - prev) as f64 / prev as f64 * 100.0).round() as i64)
      }
      None => None,
    };

    // артисты и треки
    let mut by_artist: HashMap<String, (String, i64, i64)> = HashMap::new();
    let mut by_track: HashMap<String, (i64, i64)> = HashMap::new();
    let mut hours = [0i64; 24];
    let mut weekdays = [0i64; 7];
    let mut days = HashSet::new();
    for r in &rows {
      let e = by_artist.entry(r.artist.to_lowercase()).or_insert_with(|| (r.artist.clone(), 0, 0));
      e.1 += r.listened_ms;
      e.2 += 1;
      let t = by_track.entry(r.ref_.clone()).or_insert((0, 0));
      t.0 += 1;
      t.1 += r.listened_ms;
      hours[((r.played_at + tz_min * 60_000).rem_euclid(DAY) / HOUR) as usize] += 1;
      let d = local_day(r.played_at, tz_min);
      weekdays[weekday(d) as usize] += 1;
      days.insert(d);
    }

    let mut artists: Vec<(String, i64, i64)> = by_artist.into_values().collect();
    artists.sort_by(|a, b| b.1.cmp(&a.1).then(b.2.cmp(&a.2)).then_with(|| a.0.cmp(&b.0)));
    let mut tracks: Vec<(String, i64, i64)> = by_track.iter().map(|(r, &(n, ms))| (r.clone(), n, ms)).collect();
    tracks.sort_by(|a, b| b.1.cmp(&a.1).then(b.2.cmp(&a.2)).then_with(|| a.0.cmp(&b.0)));

    let mut top_tracks = Vec::new();
    for batch in tracks.chunks(32) {
      let refs: Vec<_> = batch.iter().map(|t| t.0.clone()).collect();
      for t in self.tracks(&refs)?.into_iter().take(10 - top_tracks.len()) {
        let (plays, ms) = by_track[&t.ref_];
        top_tracks.push(TrackStat { ref_: t.ref_, title: t.title, artist: t.artist, cover_url: t.cover_url, plays, ms });
      }
      if top_tracks.len() == 10 {
        break;
      }
    }

    let mut artist_stats: Vec<ArtistStat> = artists
      .iter()
      .take(9)
      .map(|(name, ms, n)| {
        let (r, avatar) = self.artist_face(name).unwrap_or((None, None));
        ArtistStat { name: name.clone(), avatar_url: avatar, ref_: r, ms: *ms, plays: *n }
      })
      .collect();
    let top_artist = if artist_stats.is_empty() { None } else { Some(artist_stats.remove(0)) };

    // за всё время — для серии дней
    let all_days: HashSet<i64> = if from.is_none() {
      days.clone()
    } else {
      self.play_rows(None, now + 1)?.iter().map(|r| local_day(r.played_at, tz_min)).collect()
    };
    let peak_hour = hours.iter().enumerate().max_by_key(|(_, n)| **n).filter(|(_, n)| **n > 0).map(|(h, _)| h as u32);
    let fav_weekday = weekdays.iter().enumerate().max_by_key(|(_, n)| **n).filter(|(_, n)| **n > 0).map(|(d, _)| d as u32);

    Ok(Stats {
      period: period.to_owned(),
      total_ms,
      delta_pct,
      buckets: buckets(period, &rows, now, tz_min),
      top_artist,
      more_artists: artist_stats,
      top_tracks,
      plays: rows.len() as i64,
      tracks: rows.iter().map(|r| &r.ref_).collect::<HashSet<_>>().len() as i64,
      artists: artists.len() as i64,
      streak_days: streak(&all_days, local_day(now, tz_min)),
      peak_hour,
      per_day: if days.is_empty() { 0 } else { (rows.len() as f64 / days.len() as f64).round() as i64 },
      fav_weekday,
    })
  }

  /// ref и аватар артиста по точному кредиту из кэша треков (artists_json).
  pub(super) fn artist_face(&self, name: &str) -> Result<(Option<String>, Option<String>)> {
    let mut st = self.db.prepare("SELECT DISTINCT artists_json FROM tracks WHERE artist = ?1 COLLATE NOCASE AND artists_json IS NOT NULL")?;
    let rows = st.query_map([name], |r| r.get::<_, String>(0))?;
    let (reference, mut avatar) = exact_artist_face(name, rows.flatten().filter_map(|json| serde_json::from_str::<Vec<ArtistRef>>(&json).ok()).flatten());
    // An opened artist page supplies a richer cached card than some providers' track credits
    // (YouTube/Spotify omit the artist photo). Never resolve a name to an arbitrary catalog row.
    if avatar.is_none() {
      if let Some(ref_) = &reference {
        let catalog = self.saved_artist(ref_)?;
        if let Some(card) = catalog.filter(|card| &card.ref_ == ref_) {
          avatar = exact_artist_face(name, [ArtistRef { ref_: card.ref_, name: card.name, avatar_url: card.avatar_url }]).1;
        }
      }
    }
    Ok((reference, avatar))
  }
}

fn exact_artist_face(name: &str, credits: impl IntoIterator<Item = ArtistRef>) -> (Option<String>, Option<String>) {
  fn key(name: &str) -> String {
    name.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase()
  }
  let wanted = key(name);
  if wanted.is_empty() {
    return (None, None);
  }
  let mut found = (None, None);
  for artist in credits {
    if key(&artist.name) != wanted
      || !matches!(parse_ref(&artist.ref_), Some((service, RefKind::Artist)) if service.implemented)
      || !artist.ref_.split_once(':').is_some_and(|(_, id)| !id.is_empty() && id.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_'))
    {
      continue;
    }
    if found.0.as_ref().is_some_and(|id| id != &artist.ref_) {
      return (None, None);
    }
    found.0 = Some(artist.ref_);
    if found.1.is_none() {
      found.1 = artist.avatar_url.filter(|url| !url.is_empty());
    }
  }
  found
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::store::Play;

  #[test]
  fn calendar() {
    assert_eq!(weekday(0), 3); // 1970-01-01 — четверг
    assert_eq!(year_month(0), (1970, 1));
    assert_eq!(year_month(20_454), (2026, 1)); // 2026-01-01
    assert_eq!(year_month(20_772), (2026, 11)); // 2026-11-15
  }

  #[test]
  fn streak_counts_back_from_today() {
    let days: HashSet<i64> = [10, 9, 8, 6].into_iter().collect();
    assert_eq!(streak(&days, 10), 3);
    assert_eq!(streak(&days, 11), 3);
    assert_eq!(streak(&days, 12), 0);
  }

  fn credit(ref_: &str, name: &str, avatar: Option<&str>) -> ArtistRef {
    ArtistRef { ref_: ref_.into(), name: name.into(), avatar_url: avatar.map(str::to_owned) }
  }

  #[test]
  fn artist_face_uses_same_exact_credited_identity_for_link_and_avatar() {
    let credits = [credit("sca:99", "Перезаливщик", Some("cover-uploader")), credit("sca:42", " Артист  Имя ", None),
      credit("sca:42", "АРТИСТ ИМЯ", Some("cover-artist"))];
    assert_eq!(exact_artist_face("артист имя", credits), (Some("sca:42".into()), Some("cover-artist".into())));
    assert_eq!(exact_artist_face("артист имя", [credit("sca:99", "Перезаливщик", Some("cover-uploader"))]), (None, None));
  }

  #[test]
  fn artist_face_rejects_namesakes_and_non_artist_refs() {
    assert_eq!(exact_artist_face("Artist", [credit("sca:1", "Artist", None), credit("sca:2", "artist", Some("other"))]), (None, None));
    assert_eq!(exact_artist_face("Artist", [credit("sc:1", "Artist", Some("track")), credit("sca:", "Artist", Some("invalid"))]), (None, None));
  }

  #[test]
  fn artist_face_checks_all_cached_credits_without_mixing_ids() {
    let store = Store::memory().unwrap();
    let insert = |track: &str, artist: &str, credits: &[ArtistRef]| {
      store.db.execute(
        "INSERT INTO tracks (ref, title, artist, artists_json, duration_ms, fetched_at) VALUES (?1, 'Трек', ?2, ?3, 0, 0)",
        params![track, artist, serde_json::to_string(credits).unwrap()],
      ).unwrap();
    };
    insert("sc:1", "Artist", &[credit("sca:99", "Uploader", Some("other")), credit("sca:42", "ARTIST", None)]);
    store.put_catalog("sca:42", "artist", &serde_json::json!({"ref":"sca:42", "name":"Artist", "avatar_url":"catalog-avatar"})).unwrap();
    assert_eq!(store.artist_face("Artist").unwrap(), (Some("sca:42".into()), Some("catalog-avatar".into())));
    store.put_catalog("sca:42", "artist", &serde_json::json!({"ref":"sca:42", "name":"Different artist", "avatar_url":"wrong-avatar"})).unwrap();
    assert_eq!(store.artist_face("Artist").unwrap(), (Some("sca:42".into()), None));
    insert("sc:2", "artist", &[credit("sca:42", "Artist", Some("artist-avatar"))]);
    assert_eq!(store.artist_face("Artist").unwrap(), (Some("sca:42".into()), Some("artist-avatar".into())));
    insert("sc:3", "Artist", &[credit("sca:55", "Artist", Some("namesake-avatar"))]);
    assert_eq!(store.artist_face("Artist").unwrap(), (None, None));
  }

  #[test]
  fn calendar_boundaries_match_totals_and_graph() {
    // Keep the clock past midnight in every test zone so both sides of the start fit before now.
    let now = 1_798_027_200_000i64 + HOUR;
    for tz in [-720, 0, 840] {
      for (period, count) in [("day", 24), ("week", 7), ("month", 30), ("half_year", 6), ("year", 12)] {
        let (start, previous) = period_starts(period, local_day(now, tz), tz).unwrap();
        let store = Store::memory().unwrap();
        for (played_at, listened_ms) in [(previous - 1, 300), (previous, 100), (start - 1, 100),
          (start, 100), (start + 1, 100), (now, 100), (now + 1, 300)]
        {
          store.add_play(&Play { ref_: "sc:1".into(), artist: "A".into(), context: None, played_at, listened_ms }).unwrap();
        }
        let stats = store.stats_at(period, tz, now).unwrap();
        assert_eq!(stats.total_ms, 300, "{period}, {tz}");
        assert_eq!(stats.delta_pct, Some(50));
        assert_eq!(stats.buckets.len(), count);
        assert_eq!(stats.buckets.iter().map(|b| b.value_ms).sum::<i64>(), stats.total_ms);
      }
    }
    assert_eq!(month_start(2026 * 12), 20_454);
  }

  #[test]
  fn ties_are_stable_and_the_top_reaches_ten_cached_tracks() {
    let store = Store::memory().unwrap();
    let now = 1_798_027_200_000i64;
    for i in (0..11).rev() {
      let ref_ = format!("sc:{i:02}");
      let artist = format!("Artist {i:02}");
      store.add_play(&Play { ref_: ref_.clone(), artist: artist.clone(), context: None, played_at: now, listened_ms: 100 }).unwrap();
    }
    let empty = store.stats_at("week", 0, now).unwrap();
    assert!(empty.top_tracks.is_empty());
    assert_eq!(empty.top_artist.unwrap().name, "Artist 00");

    for i in (0..11).filter(|&i| i != 4) {
      store.db.execute("INSERT INTO tracks (ref, title, artist, duration_ms, fetched_at) VALUES (?1, 'Трек', 'A', 0, 0)",
        [format!("sc:{i:02}")]).unwrap();
    }
    let stats = store.stats_at("week", 0, now).unwrap();
    let actual: Vec<_> = stats.top_tracks.into_iter().map(|track| track.ref_).collect();
    let expected: Vec<_> = (0..11).filter(|&i| i != 4).map(|i| format!("sc:{i:02}")).collect();
    assert_eq!(actual, expected);
    assert_eq!(stats.more_artists.last().unwrap().name, "Artist 08");
  }

  #[test]
  fn stats_from_plays() {
    let mut s = Store::memory().unwrap();
    let now = now_ms();
    let t = |r: &str, a: &str| crate::providers::Track {
      ref_: r.into(),
      title: format!("T{r}"),
      artist: a.into(),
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
    };
    s.upsert_tracks(&[t("sc:1", "A"), t("sc:2", "B")]).unwrap();
    for (i, (r, a)) in [("sc:1", "A"), ("sc:1", "A"), ("sc:2", "B")].iter().enumerate() {
      s.add_play(&Play { ref_: (*r).into(), artist: (*a).into(), context: None, played_at: now - i as i64 * 1000, listened_ms: 60_000 })
        .unwrap();
    }
    let st = s.stats("week", 0).unwrap();
    assert_eq!(st.plays, 3);
    assert_eq!(st.tracks, 2);
    assert_eq!(st.artists, 2);
    assert_eq!(st.total_ms, 180_000);
    assert_eq!(st.top_artist.as_ref().map(|a| a.name.as_str()), Some("A"));
    assert_eq!(st.top_tracks[0].ref_, "sc:1");
    assert_eq!(st.top_tracks[0].plays, 2);
    assert_eq!(st.buckets.len(), 7);
    assert_eq!(st.buckets.iter().map(|b| b.value_ms).sum::<i64>(), 180_000);
    assert_eq!(st.streak_days, 1);
    assert_eq!(st.per_day, 3);
  }
}
