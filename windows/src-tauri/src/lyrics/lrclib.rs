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

/// Лучший результат: сначала с тем же названием (без «(prod. …)»), потом любой подходящий.
fn pick(results: &[Record], duration: f64, title: &str) -> Found {
  let wanted = clean_title(title).to_lowercase();
  let fitting: Vec<&Record> = results.iter().filter(|r| !r.instrumental && fits(r, duration)).collect();
  let same = |r: &&&Record| !wanted.is_empty() && clean_title(r.track_name.as_deref().unwrap_or("")).to_lowercase() == wanted;
  let has = |s: &Option<String>| s.as_deref().is_some_and(|t| !t.trim().is_empty());
  // то же название важнее, пословный — важнее построчного
  let synced = fitting
    .iter()
    .filter_map(|r| r.synced().map(|(text, words)| (!same(&r), !words, text)))
    .min_by_key(|(other, lines_only, _)| (*other, *lines_only))
    .map(|(_, _, text)| text);
  let plain = fitting
    .iter()
    .filter(|r| has(&r.plain_lyrics))
    .find(same)
    .or_else(|| fitting.iter().find(|r| has(&r.plain_lyrics)))
    .and_then(|r| r.plain_lyrics.clone());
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
