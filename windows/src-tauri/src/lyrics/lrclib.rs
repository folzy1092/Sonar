//! lrclib.net — открытая база LRC без ключа. Порт `fetch` / `_pick` из selfbot.

use super::clean_title;
use anyhow::{bail, Result};
use serde::Deserialize;
use std::time::Duration;

const API_URL: &str = "https://lrclib.net/api";
const USER_AGENT: &str = "Sonar (https://github.com/folzy1092/Sonar)";
/// Насколько длительность в lrclib может отличаться от трека, секунд.
const DURATION_SLACK: f64 = 4.0;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Record {
  track_name: Option<String>,
  duration: Option<f64>,
  #[serde(default)]
  instrumental: bool,
  synced_lyrics: Option<String>,
  plain_lyrics: Option<String>,
  /// Есть пословное время в `lyricsfile` (YAML, `lyricsfile.rs`).
  #[serde(default)]
  has_word_sync: bool,
  lyricsfile: Option<String>,
}

impl Record {
  /// Синхронный текст: пословный из `lyricsfile`, если есть, иначе обычный `syncedLyrics`. `bool` — пословный ли.
  fn synced(&self) -> Option<(String, bool)> {
    let words = self.lyricsfile.as_deref().filter(|_| self.has_word_sync).and_then(super::lyricsfile::to_lrc);
    if let Some(lrc) = words {
      return Some((lrc, true));
    }
    self.synced_lyrics.clone().filter(|t| !t.trim().is_empty()).map(|t| (t, false))
  }
}

#[derive(Debug, Default)]
pub struct Found {
  pub synced: Option<String>,
  pub plain: Option<String>,
}

fn fits(r: &Record, duration: f64) -> bool {
  duration <= 0.0 || r.duration.is_none_or(|d| (d - duration).abs() <= DURATION_SLACK)
}

/// Сравниваем пометки версии в заголовке. Первое слово может быть самим названием («Live»).
/// Менять вместе с Lrclib.pick в LyricsSources.swift и LyricsSources.kt.
fn version(name: &str) -> u8 {
  let title = name.to_lowercase();
  let words: Vec<_> = title.split(|c: char| !c.is_alphanumeric()).filter(|w| !w.is_empty()).skip(1).collect();
  let mut bits = 0;
  if words.contains(&"live") || words.contains(&"концертная") { bits |= 1 }
  if words.contains(&"remix") || words.contains(&"ремикс") { bits |= 2 }
  if words.contains(&"spedup") || words.windows(2).any(|w| w == ["sped", "up"]) { bits |= 4 }
  bits
}

fn outside(lines: &[super::Line], duration: f64) -> bool {
  duration > 0.0 && lines.iter().any(|line| !line.text.is_empty() &&
    (line.time > duration + 0.5 || line.words.iter().flatten().any(|w| w.time > duration + 0.5)))
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Edition {
  title: String,
  duration: Option<f64>,
  warnings: Vec<&'static str>,
  lyrics: super::Lyrics,
}

// Оставляем сомнительные варианты только для явного выбора. Исходный кеш не меняется.
fn editions(records: &[Record], meta: &super::Meta) -> Vec<Edition> {
  let mut out = Vec::<Edition>::new();
  for r in records.iter().take(50).filter(|r| !r.instrumental) {
    let title = r.track_name.as_deref().map(str::trim).filter(|s| !s.is_empty()).unwrap_or(&meta.title);
    let mut warnings = Vec::new();
    if version(title) != version(&meta.title) { warnings.push("version"); }
    if !fits(r, meta.duration) { warnings.push("duration"); }
    let mut lines = r.synced().filter(|(text, _)| text.len() <= 128 * 1024)
      .map(|(text, _)| super::parse_lrc(&text, meta.duration)).unwrap_or_default();
    let is_synced = lines.iter().any(|l| !l.text.trim().is_empty());
    if !is_synced {
      let Some(text) = r.plain_lyrics.as_deref().filter(|s| s.len() <= 128 * 1024) else { continue };
      lines = super::plain_lines(text);
      warnings.push("plain");
    } else if outside(&lines, meta.duration) {
      warnings.push("late");
    }
    if lines.len() > 2000 || !lines.iter().any(|l| !l.text.trim().is_empty()) { continue }
    let lyrics = super::Lyrics { is_synced, source: "lrclib".into(), lines };
    if out.iter().any(|e| e.lyrics == lyrics) { continue }
    out.push(Edition { title: title.chars().take(180).collect(), duration: r.duration, warnings, lyrics });
  }
  out.sort_by_key(|e| (e.warnings.len(), e.duration.map(|d| ((d-meta.duration).abs()*1000.0) as u64).unwrap_or(u64::MAX)));
  out.truncate(8);
  out
}

pub async fn alternatives(http: &reqwest::Client, m: &super::Meta) -> Result<Vec<Edition>> {
  let clean = clean_title(&m.title);
  let title = if clean.is_empty() { m.title.clone() } else { clean };
  if title.trim().is_empty() || m.artist.trim().is_empty() { return Ok(Vec::new()) }
  let q = [("artist_name", m.artist.clone()), ("track_name", title)];
  let records = get_json::<Vec<Record>>(http, "search", &q).await?.unwrap_or_default();
  Ok(editions(&records, m))
}

fn pick(results: &[Record], duration: f64, title: &str) -> Found {
  let wanted = clean_title(title).to_lowercase();
  let edition = version(title);
  let fitting = results.iter().filter(|r| !r.instrumental && fits(r, duration) &&
    version(r.track_name.as_deref().unwrap_or("")) == edition);
  let rank = |r: &Record| {
    let same = !wanted.is_empty() && clean_title(r.track_name.as_deref().unwrap_or("")).to_lowercase() == wanted;
    let delta = if duration > 0.0 {
      r.duration.map(|d| ((d - duration).abs() * 1000.0).round() as u32).unwrap_or(u32::MAX)
    } else { 0 };
    (!same, delta)
  };
  let synced = fitting.clone().filter_map(|r| {
    let (text, words) = r.synced()?;
    let (other, delta) = rank(r);
    // Времена после [offset] важнее наличия пословной разметки. Не выбираем слова за концом записи.
    let lines = super::parse_lrc(&text, duration);
    if !lines.iter().any(|line| !line.text.trim().is_empty()) || outside(&lines, duration) {
      return None;
    }
    Some(((other, delta > 1000, !words, delta), text))
  }).min_by_key(|(score, _)| *score).map(|(_, text)| text);
  let plain = fitting.filter(|r| r.plain_lyrics.as_deref().is_some_and(|s| !s.trim().is_empty()))
    .min_by_key(|r| rank(r)).and_then(|r| r.plain_lyrics.clone());
  Found { synced, plain }
}

async fn get_json<T: for<'de> Deserialize<'de>>(http: &reqwest::Client, path: &str, query: &[(&str, String)]) -> Result<Option<T>> {
  let r = http
    .get(format!("{API_URL}/{path}"))
    .query(query)
    .header("User-Agent", USER_AGENT)
    .timeout(Duration::from_secs(10))
    .send()
    .await?;
  let status = r.status();
  if status.as_u16() == 404 {
    return Ok(None);
  }
  if !status.is_success() {
    bail!("lrclib {path}: HTTP {status}");
  }
  Ok(Some(r.json().await?))
}

/// Поиск по исполнителю и названию: `/get` (точно, с длительностью), потом `/search`.
/// Синхронный текст важнее: plain запоминается, но поиск synced идёт дальше.
pub async fn fetch(http: &reqwest::Client, artist: &str, title: &str, duration: f64) -> Result<Found> {
  let mut best = Found::default();
  for name in super::artist_variants(artist) {
    let mut q = vec![("artist_name", name.clone()), ("track_name", title.to_string())];
    if duration > 0.0 {
      q.push(("duration", (duration.round() as i64).to_string()));
    }
    // 5xx на /get — не сбой: lrclib не дождался внешних источников. Дальше спрашиваем /search.
    if let Ok(Some(r)) = get_json::<Record>(http, "get", &q).await {
      let f = pick(std::slice::from_ref(&r), duration, title);
      if f.synced.is_some() {
        return Ok(f);
      }
      best.plain = best.plain.or(f.plain);
    }
    let mut titles = vec![title.to_string()];
    let clean = clean_title(title);
    if !clean.is_empty() && clean != title {
      titles.push(clean);
    }
    for t in titles {
      let found = get_json::<Vec<Record>>(http, "search", &[("artist_name", name.clone()), ("track_name", t)]).await?;
      let f = pick(&found.unwrap_or_default(), duration, title);
      if f.synced.is_some() {
        return Ok(f);
      }
      best.plain = best.plain.or(f.plain);
    }
  }
  Ok(best)
}

#[cfg(test)]
mod tests {
  use super::*;

  fn rec(name: &str, d: f64, synced: Option<&str>, plain: Option<&str>) -> Record {
    Record {
      track_name: Some(name.into()),
      duration: Some(d),
      instrumental: false,
      synced_lyrics: synced.map(Into::into),
      plain_lyrics: plain.map(Into::into),
      has_word_sync: false,
      lyricsfile: None,
    }
  }

  const WORDS: &str = "lines:\n- text: hi\n  start_ms: 1000\n  end_ms: 1500\n  words:\n  - text: hi\n    start_ms: 1000\n";

  #[test]
  fn version_duration_and_offset_are_consistent() {
    let rows = [
      rec("North (Live)", 120.0, Some("[00:01.00]A"), None),
      rec("North - Remix", 120.0, Some("[00:02.00]B"), None),
      rec("North (Sped Up)", 120.0, Some("[00:03.00]C"), None),
      rec("North", 120.0, Some("[offset:-2000]\n[01:59.00]D"), None),
      rec("North", 123.0, Some("[00:04.00]E"), None),
      rec("North", 120.2, Some("[00:05.00]F"), None),
    ];
    for (name, mark) in [("North", "F"), ("North - Live", "A"), ("North (remix)", "B"), ("North sped-up", "C")] {
      assert!(pick(&rows, 120.0, name).synced.unwrap().ends_with(mark));
    }
    assert!(pick(&rows[..3], 120.0, "North").synced.is_none());
    let late = rec("North", 15.0, Some("[00:10.00]<00:14.00>A <00:18.00>B"), None);
    assert!(pick(&[late], 15.0, "North").synced.is_none());
    assert_eq!(version("Live Forever"), 0);
  }

  #[test]
  fn alternatives_keep_reasons_without_overriding_the_auto_choice() {
    let m = super::super::Meta { artist: "Test".into(), title: "North".into(), duration: 120.0 };
    let good = rec("North", 120.0, Some("[00:05.00]F"), None);
    let mut instrumental = rec("North", 120.0, Some("[00:01.00]X"), None);
    instrumental.instrumental = true;
    let rs = [rec("North (Live)", 131.0, Some("[offset:-2000]\n[01:59.00]A"), None),
      rec("North", 120.0, Some("bad"), Some("B")), good.clone(), good, instrumental,
      rec("North", 121.0, None, Some("   "))];
    let result = editions(&rs, &m);
    assert_eq!(result.len(), 3);
    assert!(result[0].warnings.is_empty());
    assert_eq!(result[1].warnings, ["plain"]);
    assert!(!result[1].lyrics.is_synced);
    assert_eq!(result[2].warnings, ["version", "duration", "late"]);
    assert_eq!(pick(&rs, m.duration, &m.title).synced.as_deref(), Some("[00:05.00]F"));
  }

  #[test]
  fn pick_prefers_word_sync_within_same_title() {
    let mut worded = rec("gates", 120.0, Some("[00:01.00]lines"), None);
    worded.has_word_sync = true;
    worded.lyricsfile = Some(WORDS.into());
    let rs = vec![rec("gates", 120.0, Some("[00:01.00]lines"), None), worded, rec("other", 120.0, Some("[00:01.00]x"), None)];
    let f = pick(&rs, 120.0, "gates");
    assert_eq!(f.synced.as_deref(), Some("[00:01.000]<00:01.000>hi<00:01.500>"));
  }

  #[test]
  fn pick_keeps_same_title_over_word_sync_elsewhere() {
    let mut worded = rec("remix", 120.0, Some("[00:01.00]r"), None);
    worded.has_word_sync = true;
    worded.lyricsfile = Some(WORDS.into());
    let f = pick(&[worded, rec("gates", 120.0, Some("[00:01.00]orig"), None)], 120.0, "gates");
    assert_eq!(f.synced.as_deref(), Some("[00:01.00]orig"));
  }

  #[test]
  fn broken_lyricsfile_falls_back_to_synced() {
    let mut r = rec("gates", 120.0, Some("[00:01.00]orig"), None);
    r.has_word_sync = true;
    r.lyricsfile = Some("lines:\n- text: a\n      deep: 1\n".into());
    assert_eq!(pick(&[r], 120.0, "gates").synced.as_deref(), Some("[00:01.00]orig"));
  }

  #[test]
  fn pick_prefers_same_title_and_duration() {
    let rs = vec![
      rec("gates (altered)", 120.0, Some("[00:01.00]alt"), None),
      rec("gates", 121.0, Some("[00:01.00]orig"), None),
      rec("gates", 200.0, Some("[00:01.00]long"), None),
    ];
    let f = pick(&rs, 120.0, "gates (prod. x)");
    assert_eq!(f.synced.as_deref(), Some("[00:01.00]orig"));
  }

  #[test]
  fn pick_keeps_plain_when_no_synced() {
    let rs = vec![rec("a", 100.0, None, Some("слова"))];
    let f = pick(&rs, 100.0, "a");
    assert!(f.synced.is_none());
    assert_eq!(f.plain.as_deref(), Some("слова"));
  }

  #[tokio::test]
  #[ignore = "живой запрос к lrclib"]
  async fn live_lrclib() {
    let http = reqwest::Client::new();
    let f = fetch(&http, "Coldplay", "Yellow", 269.0).await.unwrap();
    assert!(f.synced.is_some());
    // у lrclib есть пословное время (`hasWordSync`) — приходит enhanced-LRC
    let words = fetch(&http, "The Weeknd", "Blinding Lights", 200.0).await.unwrap();
    let lines = super::super::parse_lrc(words.synced.as_deref().unwrap(), 200.0);
    assert!(lines.iter().filter(|l| l.words.is_some()).count() > 10);
  }
}
