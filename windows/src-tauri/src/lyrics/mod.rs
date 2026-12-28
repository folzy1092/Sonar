//! Тексты песен на устройстве (SPEC §3.7б, docs/LYRICS.md): lrclib → упрощённый запрос →
//! NetEase (пословный YRC) → Genius. Порт `selfbot/code/lyrics.py` + Genius-часть `ai_lyrics.py`, те же шаги и имена
//! (`fetch_any`, `fetch`, `genius_text`, `genius_queries`). На выходе всегда `Lyrics` из §1.

pub(crate) mod cache;
pub mod display;
pub mod genius;
pub mod lrclib;
pub mod lyricsfile;
pub mod netease;
pub mod rules;
mod search;
pub mod server;
pub mod title_split;
pub mod translate;

use crate::providers::Track;
use anyhow::Result;
use regex::Regex;
use serde::{Deserialize, Serialize};
use std::sync::LazyLock;

/// «Текста нет» перепроверяется не чаще раза в 30 мин (как в selfbot).
pub const RECHECK_TTL_MS: i64 = 30 * 60 * 1000;
/// Текст без времени (обычно Genius) раз в столько перепроверяем: вдруг на lrclib появился
/// синхронный. Иначе однажды найденный Genius остаётся в кэше навсегда.
pub const UPGRADE_TTL_MS: i64 = 3 * 24 * 3600 * 1000;

/// Пора ли искать синхронную замену тексту из кэша, которому `age_ms`.
/// Свой текст из Sonar (`server.rs`) не меняем на lrclib: его выбрал владелец.
pub fn wants_synced_upgrade(l: &Lyrics, age_ms: i64) -> bool {
  !l.is_synced && cache::uses_provider_fallback(Some(l)) && age_ms >= UPGRADE_TTL_MS
}
/// Последняя строка длится до конца трека, но не дольше 10 с.
const LAST_LINE_MAX: f64 = 10.0;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Lyrics {
  pub is_synced: bool,
  pub source: String,
  pub lines: Vec<Line>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Line {
  pub time: f64,
  pub duration: f64,
  pub text: String,
  #[serde(skip_serializing_if = "Option::is_none", default)]
  pub translation: Option<String>,
  #[serde(skip_serializing_if = "Option::is_none", default)]
  pub agent: Option<String>,
  pub is_background: bool,
  #[serde(skip_serializing_if = "Option::is_none", default)]
  pub words: Option<Vec<Word>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Word {
  pub time: f64,
  pub duration: f64,
  pub text: String,
  pub is_background: bool,
  pub has_space_after: bool,
}

/// Что ищем: исполнитель, название, длительность в секундах.
#[derive(Debug, Clone)]
pub struct Meta {
  pub artist: String,
  pub title: String,
  pub duration: f64,
}

impl Meta {
  pub fn of(t: &Track) -> Self {
    Self { artist: t.artist.clone(), title: t.title.clone(), duration: t.duration_ms as f64 / 1000.0 }
  }
}

// ——— LRC ———

static TIME_TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\[(\d+):(\d+(?:[.:]\d+)?)\]").unwrap());
/// Тег слова внутри строки: `<mm:ss.xx>` (enhanced-LRC) или `[mm:ss.xxx]` (так отдают часть источников).
/// Группы 1–2 — угловой тег, 3–4 — квадратный.
static WORD_TAG: LazyLock<Regex> =
  LazyLock::new(|| Regex::new(r"<(\d+):(\d+(?:[.:]\d+)?)>|\[(\d+):(\d+(?:[.:]\d+)?)\]").unwrap());
static OFFSET_TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^\[offset:\s*([+-]?\d+)\s*\]").unwrap());
/// Любой остаток таймкода в тексте: `[mm:ss.xxx]` и `<mm:ss.xx>`.
static STRAY_TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\[\d+:\d+(?:[.:]\d+)?\]|<\d+:\d+(?:[.:]\d+)?>").unwrap());
static SPACE_RUN: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s{2,}").unwrap());
static SPACE_BEFORE_COMMA: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+,").unwrap());

fn seconds(m: &str, s: &str) -> f64 {
  m.parse::<f64>().unwrap_or(0.0) * 60.0 + s.replace(':', ".").parse::<f64>().unwrap_or(0.0)
}

/// Текст для показа без таймкодов: вырезает `[mm:ss.xxx]` и `<mm:ss.xx>`, схлопывает пробелы, убирает пробел
/// перед запятой. Единственное место, где это делается: `parse_lrc`, `plain_lines`, YRC, чтение кэша.
pub fn strip_timecodes(s: &str) -> String {
  let t = STRAY_TAG.replace_all(s, "");
  let t = SPACE_RUN.replace_all(&t, " ");
  SPACE_BEFORE_COMMA.replace_all(&t, ",").trim().to_string()
}

/// Вычистить таймкоды из готового текста (кэш, записанный старым разбором). Слова, ставшие пустыми, выбрасываются.
pub fn sanitize(l: &mut Lyrics) {
  for line in &mut l.lines {
    line.text = strip_timecodes(&line.text);
    if let Some(ws) = line.words.as_mut() {
      for w in ws.iter_mut() {
        if STRAY_TAG.is_match(&w.text) {
          w.text = STRAY_TAG.replace_all(&w.text, "").trim().to_string();
        }
      }
      ws.retain(|w| !w.text.is_empty());
      if ws.is_empty() {
        line.words = None;
      }
    }
  }
}

/// Строка целиком в скобках — бэк-вокал.
fn is_background(text: &str) -> bool {
  let t = text.trim();
  t.len() > 2 && t.starts_with('(') && t.ends_with(')')
}

/// Слова внутри строки: теги `<mm:ss.xx>` (enhanced-LRC) и `[mm:ss.xxx]` — тег стоит перед своим словом.
/// `line_t` — время строки (сырое, без `[offset]`), `shift` — сдвиг. Нет тегов — None.
///
/// Мусор не показываем никогда: квадратный тег `[00:00.000]` и с временем раньше строки минус 1 с выбрасывается,
/// а текст вокруг него склеивается. Текст до первого тега — слово на времени строки. Время слов не по порядку —
/// пословной синхронизации нет, текст чистый. Длительности слов считаются потом (`fill_durations`).
fn parse_words(raw: &str, shift: f64, line_t: f64) -> (String, Option<Vec<Word>>) {
  let mut segs: Vec<(Option<f64>, String)> = vec![(None, String::new())];
  let mut pos = 0;
  for c in WORD_TAG.captures_iter(raw) {
    let m = c.get(0).unwrap();
    segs.last_mut().unwrap().1.push_str(&raw[pos..m.start()]);
    pos = m.end();
    let square = c.get(3).is_some();
    let t = if square { seconds(&c[3], &c[4]) } else { seconds(&c[1], &c[2]) };
    if square && (t <= 0.0 || t < line_t - 1.0) {
      continue;
    }
    segs.push((Some(t), String::new()));
  }
  segs.last_mut().unwrap().1.push_str(&raw[pos..]);
  if segs.len() == 1 {
    return (strip_timecodes(&segs[0].1), None);
  }
  let plain = || strip_timecodes(&segs.iter().map(|s| s.1.as_str()).collect::<String>());
  let tag_times: Vec<f64> = segs.iter().filter_map(|s| s.0).collect();
  if tag_times.windows(2).any(|w| w[1] < w[0]) {
    return (plain(), None);
  }
  let first_t = tag_times[0].min(line_t);
  let mut words: Vec<Word> = Vec::new();
  for (t, chunk) in &segs {
    let time = (t.unwrap_or(first_t) - shift).max(0.0);
    let text = chunk.trim();
    if chunk.starts_with(char::is_whitespace) {
      if let Some(w) = words.last_mut() {
        w.has_space_after = true;
      }
    }
    if text.is_empty() {
      // пустой тег в конце строки — конец последнего слова
      if t.is_some() {
        if let Some(w) = words.last_mut() {
          w.duration = (time - w.time).max(0.0);
        }
      }
      continue;
    }
    words.push(Word {
      time,
      duration: -1.0,
      text: text.to_string(),
      is_background: is_background(text),
      has_space_after: chunk.ends_with(char::is_whitespace),
    });
  }
  let text = words.iter().map(|w| if w.has_space_after { format!("{} ", w.text) } else { w.text.clone() }).collect::<String>();
  let text = strip_timecodes(&text);
  if words.is_empty() { (text, None) } else { (text, Some(words)) }
}

/// LRC → строки по времени (LYRICS.md §1): несколько таймкодов на строку, `[offset:±ms]`,
/// пустые строки — паузы, строки в `( )` — бэк-вокал, слова из enhanced-LRC.
/// `track_len` — длительность трека в секундах (для последней строки), 0 — неизвестна.
pub fn parse_lrc(text: &str, track_len: f64) -> Vec<Line> {
  let mut shift = 0.0;
  let mut lines: Vec<Line> = Vec::new();
  for raw in text.lines() {
    let raw = raw.trim_end_matches('\r');
    if let Some(c) = OFFSET_TAG.captures(raw.trim()) {
      // положительный offset в LRC — текст раньше
      shift = c[1].parse::<f64>().unwrap_or(0.0) / 1000.0;
      continue;
    }
    let tags: Vec<_> = TIME_TAG.captures_iter(raw).collect();
    // теги должны идти подряд с начала строки
    let mut end = 0;
    let mut times = Vec::new();
    for c in &tags {
      let m = c.get(0).unwrap();
      if raw[end..m.start()].trim().is_empty() {
        end = m.end();
        times.push(seconds(&c[1], &c[2]));
      } else {
        break;
      }
    }
    if times.is_empty() {
      continue;
    }
    let line_t = times.iter().copied().fold(f64::INFINITY, f64::min);
    // Только явно размеченная партия, без угадывания голоса по тексту или исполнителю.
    let value = raw[end..].trim_start();
    let (agent, value) = match value.split_once(':') {
      Some((tag @ ("v1" | "v2" | "bg"), rest)) if !rest.trim().is_empty() => (Some(tag), rest.trim_start()),
      _ => (None, value),
    };
    let (body, words) = parse_words(value, shift, line_t);
    // Первое слово может вступить позже строки, в том числе на повторе.
    let base = (line_t - shift).max(0.0);
    for t in times {
      let time = (t - shift).max(0.0);
      // у повтора строки (несколько таймкодов) слова сдвигаются вместе с ней
      let words = words.as_ref().map(|ws| {
        ws.iter().map(|w| Word { time: time + (w.time - base).max(0.0), ..w.clone() }).collect::<Vec<_>>()
      });
      lines.push(Line {
        time,
        duration: 0.0,
        text: body.clone(),
        translation: None,
        agent: agent.filter(|name| *name != "bg").map(str::to_owned),
        is_background: agent == Some("bg") || is_background(&body),
        words,
      });
    }
  }
  lines.sort_by(|a, b| a.time.total_cmp(&b.time));
  // подряд идущие пустые строки — одна пауза
  lines.dedup_by(|b, a| a.text.is_empty() && b.text.is_empty());
  fill_durations(&mut lines, track_len);
  // пустые строки в начале не нужны: до первой строки и так «•••»
  while lines.first().is_some_and(|l| l.text.is_empty()) {
    lines.remove(0);
  }
  lines
}

fn fill_durations(lines: &mut [Line], track_len: f64) {
  let n = lines.len();
  let mut next_line = 0;
  for i in 0..n {
    // Одновременные партии заканчиваются на следующей отличающейся метке.
    while next_line < n && lines[next_line].time == lines[i].time {
      next_line += 1;
    }
    let end = if next_line < n {
      lines[next_line].time
    } else if track_len > lines[i].time {
      (lines[i].time + LAST_LINE_MAX).min(track_len)
    } else {
      lines[i].time + LAST_LINE_MAX
    };
    let line = &mut lines[i];
    line.duration = (end - line.time).max(0.0);
    let line_end = end;
    if let Some(words) = line.words.as_mut() {
      let m = words.len();
      for j in 0..m {
        if words[j].duration < 0.0 {
          let next = if j + 1 < m { words[j + 1].time } else { line_end };
          words[j].duration = (next - words[j].time).max(0.0);
        }
      }
    }
  }
}

/// Обычный текст (plain из lrclib, Genius) — строки без таймкодов.
pub fn plain_lines(text: &str) -> Vec<Line> {
  let mut out: Vec<Line> = Vec::new();
  for raw in text.lines() {
    let t = strip_timecodes(raw);
    let t = t.as_str();
    if t.is_empty() && out.last().is_none_or(|l| l.text.is_empty()) {
      continue;
    }
    out.push(Line { time: 0.0, duration: 0.0, text: t.to_string(), translation: None, agent: None, is_background: is_background(t), words: None });
  }
  while out.last().is_some_and(|l| l.text.is_empty()) {
    out.pop();
  }
  out
}

// ——— названия и исполнители ———

/// «(prod. …)», «[Official Video]», «feat. …» мешают найти трек.
static TITLE_NOISE: LazyLock<Regex> = LazyLock::new(|| {
  Regex::new(r"(?i)\s*[(\[][^)\]]*(?:prod|feat|ft\.|official|video|audio|lyric|remaster)[^)\]]*[)\]]|\s+(?:feat|ft)\.?\s.*$").unwrap()
});
/// «A, B», «A & B», «A x B», «A feat. B», «A и B» — несколько артистов.
static ARTIST_SPLIT: LazyLock<Regex> =
  LazyLock::new(|| Regex::new(r"(?i)\s*,\s*|\s+(?:&|feat\.?|ft\.?|x\+?|\+|×|и|and|with|w/)\s+").unwrap());
static ANY_BRACKETS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s*[(\[][^)\]]*[)\]]").unwrap());
static FEAT_CREDIT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\b(?:feat|ft)\b\.?\s+([^()\[\],&+]+)").unwrap());
static FEAT_SPLIT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\s+(?:\+|&|w/|feat\.?|ft\.?)\s*").unwrap());
static FEAT_HEAD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^(?:\+|&|w/|feat\.?|ft\.?)\s*(\S+)\s+").unwrap());
static EMOTICON: LazyLock<Regex> =
  LazyLock::new(|| Regex::new(r"^(?:[:;=8][-'^]?[()\[\]DdPpOo3|/*]+|<3+|x[Dd]+|\^[_.-]?\^|T_T)$").unwrap());

pub fn clean_title(title: &str) -> String {
  TITLE_NOISE.replace_all(title, "").trim().to_string()
}

pub fn first_artist(artist: &str) -> String {
  ARTIST_SPLIT.split(artist).next().unwrap_or("").trim().to_string()
}

/// «Big Baby Tape, Kizaru» → [«Big Baby Tape, Kizaru», «Big Baby Tape»]: в lrclib чаще только первый.
pub fn artist_variants(artist: &str) -> Vec<String> {
  let mut out = vec![artist.trim().to_string()];
  let first = first_artist(artist);
  if !first.is_empty() && first != out[0] {
    out.push(first);
  }
  out.retain(|s| !s.is_empty());
  out
}

fn is_pictograph(c: char) -> bool {
  let u = c as u32;
  (0x1F000..=0x1FAFF).contains(&u) || (0x2190..=0x2BFF).contains(&u) || (0x2600..=0x27BF).contains(&u) || u == 0xFE0F || u == 0x200D
}

/// Название без мусора SoundCloud: (ключевые слова, ядро без фитов, фиты).
/// «+ elox1m PAGER =( #2016» → («elox1m PAGER», «PAGER», [«elox1m»]).
pub fn keyword_title(title: &str) -> (String, String, Vec<String>) {
  let mut feats: Vec<String> =
    FEAT_CREDIT.captures_iter(title).map(|c| c[1].trim().to_string()).filter(|s| !s.is_empty()).collect();
  let text: String = ANY_BRACKETS.replace_all(title, " ").chars().map(|c| if is_pictograph(c) { ' ' } else { c }).collect();
  let text = TITLE_NOISE.replace_all(&text, " ").to_string();
  let words: Vec<&str> = text
    .split_whitespace()
    .filter(|w| !w.starts_with('#') && !w.starts_with('@') && !EMOTICON.is_match(w))
    .filter(|w| w.chars().any(|c| c.is_alphanumeric()) || matches!(*w, "+" | "&" | "w/"))
    .collect();
  let text = words.join(" ");
  let mut core = text.clone();
  if let Some(c) = FEAT_HEAD.captures(&text) {
    feats.push(c[1].to_string());
    core = text[c.get(0).unwrap().end()..].to_string();
  }
  let parts: Vec<&str> = FEAT_SPLIT.split(&core).collect();
  if parts.len() > 1 && !parts[0].trim().is_empty() {
    feats.extend(parts[1..].iter().map(|p| p.trim().to_string()).filter(|p| !p.is_empty()));
    core = parts[0].to_string();
  }
  let core = core.trim_matches(|c: char| c == '+' || c == '&' || c.is_whitespace()).to_string();
  let keywords = words.iter().filter(|w| !matches!(**w, "+" | "&" | "w/")).copied().collect::<Vec<_>>().join(" ");
  (keywords, core, feats)
}

/// Для сравнения: нижний регистр, без знаков, ё → е.
pub fn norm(s: &str) -> String {
  s.to_lowercase().replace('ё', "е").chars().filter(|c| c.is_alphanumeric()).collect()
}

/// Похожесть строк 0..1 (как difflib.ratio: 2·совпадения / сумма длин, через LCS).
pub fn similarity(a: &str, b: &str) -> f64 {
  let a: Vec<char> = a.chars().collect();
  let b: Vec<char> = b.chars().collect();
  if a.is_empty() && b.is_empty() {
    return 1.0;
  }
  let mut prev = vec![0usize; b.len() + 1];
  for x in &a {
    let mut cur = vec![0usize; b.len() + 1];
    for (j, y) in b.iter().enumerate() {
      cur[j + 1] = if x == y { prev[j] + 1 } else { prev[j + 1].max(cur[j]) };
    }
    prev = cur;
  }
  2.0 * prev[b.len()] as f64 / (a.len() + b.len()) as f64
}

// ——— поиск ———

/// Найти текст без правил на трек (ref неизвестен) — для живой проверки; порядок — `search.rs`.
/// `Ok(None)` — текста нигде нет; `Err` — сеть не ответила (не кэшировать как «нет»).
#[cfg(test)]
pub async fn fetch_any(http: &reqwest::Client, meta: &Meta) -> Result<Option<Lyrics>> {
  let rules = rules::current();
  search::search(&search::Net(http), search::Query { meta, key: "" }, &rules, &rules::MISSES, std::time::Instant::now()).await
}

/// Найти текст трека: правила из `updates/lyrics-rules.json` (ручная пара, игнор, перезаливщики) и память
/// промахов по вариантам перезалива. `recheck` — ручная перепроверка: промах забывается.
pub async fn fetch_track(http: &reqwest::Client, track: &Track, recheck: bool) -> Result<Option<Lyrics>> {
  rules::refresh_in_background(http);
  if recheck {
    rules::MISSES.lock().unwrap().forget(&track.ref_);
  }
  let rules = rules::current();
  let meta = Meta::of(track);
  let q = search::Query { meta: &meta, key: &track.ref_ };
  search::search(&search::Net(http), q, &rules, &rules::MISSES, std::time::Instant::now()).await
}

#[cfg(test)]
mod tests {
  #[test]
  fn explicit_voice_tags_preserve_occurrences_and_unknown_prefixes() {
    let rows = super::parse_lrc("[00:01.00][00:05.00]v1: A\n[00:02.00]v2: B\n[00:03.00]bg: C\n[00:04.00]X: D", 6.0);
    assert_eq!(rows.iter().map(|line| line.agent.as_deref()).collect::<Vec<_>>(), [Some("v1"), Some("v2"), None, None, Some("v1")]);
    assert!(rows[2].is_background);
    assert_eq!(rows[3].text, "X: D");
  }

  use super::*;

  #[test]
  fn plain_lyrics_recheck_for_synced() {
    let plain = Lyrics { is_synced: false, source: "genius".into(), lines: vec![] };
    let synced = Lyrics { is_synced: true, source: "lrclib".into(), lines: vec![] };
    assert!(!wants_synced_upgrade(&plain, UPGRADE_TTL_MS - 1));
    assert!(wants_synced_upgrade(&plain, UPGRADE_TTL_MS));
    // синхронный не трогаем никогда
    assert!(!wants_synced_upgrade(&synced, UPGRADE_TTL_MS * 10));
    let own = Lyrics { is_synced: false, source: server::SOURCE.into(), lines: vec![] };
    assert!(!wants_synced_upgrade(&own, UPGRADE_TTL_MS * 10), "свой текст Sonar не подменяем");
  }

  #[test]
  fn lrc_lines_durations_and_pauses() {
    let lrc = "[ar:x]\n[00:01.00]Раз\n[00:03.50]Два\n[00:05.00]\n[00:06.00]\n[00:08.00](эхо)\n";
    let l = parse_lrc(lrc, 12.0);
    assert_eq!(l.len(), 4);
    assert_eq!(l[0].text, "Раз");
    assert!((l[0].duration - 2.5).abs() < 1e-9);
    assert_eq!(l[2].text, "");
    assert!((l[2].duration - 3.0).abs() < 1e-9);
    assert!(l[3].is_background);
    assert!((l[3].duration - 4.0).abs() < 1e-9); // до конца трека
  }

  #[test]
  fn lrc_multiple_tags_and_offset() {
    let lrc = "[offset:+500]\n[00:10.00][00:02.00]Припев\n[00:05.00]Куплет";
    let l = parse_lrc(lrc, 0.0);
    let times: Vec<f64> = l.iter().map(|x| x.time).collect();
    assert_eq!(times, vec![1.5, 4.5, 9.5]);
    assert!((l[2].duration - 10.0).abs() < 1e-9); // трек неизвестен — 10 с
  }

  #[test]
  fn lrc_keeps_delayed_words_on_repeats_and_overlapping_voices() {
    let l = parse_lrc("[offset:500]\n[00:10.00][00:25.00]v1: <00:14.00>A <00:18.00>B\n[00:10.00]v2: C\n[00:10.00]bg: D\n[00:20.00]E", 40.0);
    assert_eq!(l.iter().map(|row| row.time).collect::<Vec<_>>(), [9.5, 9.5, 9.5, 19.5, 24.5]);
    let starts = |i: usize| l[i].words.as_ref().unwrap().iter().map(|w| w.time).collect::<Vec<_>>();
    assert_eq!(starts(0), [13.5, 17.5]);
    assert_eq!(starts(4), [28.5, 32.5]);
    assert!(l[..3].iter().all(|row| row.duration == 10.0));
    assert_eq!(l[0].words.as_ref().unwrap()[1].duration, 2.0);
  }

  #[test]
  fn lrc_enhanced_words() {
    let lrc = "[00:01.00]<00:01.00>Hello <00:01.50>world<00:02.40>\n[00:03.00]<00:03.00>Next";
    let l = parse_lrc(lrc, 5.0);
    assert_eq!(l[0].text, "Hello world");
    let w = l[0].words.as_ref().unwrap();
    assert_eq!(w.len(), 2);
    assert!(w[0].has_space_after);
    assert!((w[0].duration - 0.5).abs() < 1e-9);
    assert!((w[1].duration - 0.9).abs() < 1e-9);
    let w2 = l[1].words.as_ref().unwrap();
    assert!((w2[0].duration - 2.0).abs() < 1e-9);
  }

  fn word_texts(l: &Line) -> Vec<&str> {
    l.words.as_ref().unwrap().iter().map(|w| w.text.as_str()).collect()
  }

  #[test]
  fn lrc_square_word_tags_become_words() {
    let lrc = "[00:22.064]Я,[00:22.064] [00:00.000]а[00:23.774]\n\
               [00:24.329]BU[00:24.329]SHI,[00:24.631] [00:00.000]а,[00:25.241] [00:00.000]слу[00:25.943]шай,";
    let l = parse_lrc(lrc, 60.0);
    assert_eq!(l.len(), 2);
    assert_eq!(l[0].text, "Я, а");
    assert_eq!(l[1].text, "BUSHI, а, слушай,");
    for line in &l {
      assert!(!line.text.contains('[') && !line.text.contains(']'));
      let w = line.words.as_ref().unwrap();
      assert!(w.windows(2).all(|p| p[1].time >= p[0].time), "время слов по порядку: {w:?}");
      assert!(w.iter().all(|x| !x.text.contains('[')));
    }
    assert_eq!(word_texts(&l[0]), vec!["Я,", "а"]);
    assert_eq!(word_texts(&l[1]), vec!["BU", "SHI,", "а,", "слу", "шай,"]);
    assert!((l[0].words.as_ref().unwrap()[1].duration - 1.71).abs() < 1e-9); // конец «а» — 00:23.774
    let w = l[1].words.as_ref().unwrap();
    assert!((w[4].time - 25.943).abs() < 1e-9);
    assert!(w[2].has_space_after && !w[3].has_space_after);
    // мусорный 00:00.000 слова не даёт
    assert!(l.iter().flat_map(|x| x.words.iter().flatten()).all(|w| w.time > 20.0));
  }

  #[test]
  fn lrc_garbage_and_out_of_order_tags_give_clean_text() {
    // только мусор — слов нет, текст чистый
    let l = parse_lrc("[00:10.00]Привет [00:00.000]мир", 0.0);
    assert_eq!(l[0].text, "Привет мир");
    assert_eq!(l[0].words.as_ref().map(|w| w.len()), None);
    // время слов не по порядку — без пословной синхронизации
    let l = parse_lrc("[00:30.00]раз[00:31.00] два[00:30.50] три", 0.0);
    assert_eq!(l[0].text, "раз два три");
    assert!(l[0].words.is_none());
    // время раньше строки больше чем на секунду — мусор
    let l = parse_lrc("[01:00.00]а[00:20.00]б", 0.0);
    assert_eq!(l[0].text, "аб");
    assert!(l[0].words.is_none());
    // угловые теги вне порядка
    let l = parse_lrc("[00:05.00]<00:06.00>а <00:05.50>б", 0.0);
    assert_eq!(l[0].text, "а б");
    assert!(l[0].words.is_none());
  }

  #[test]
  fn timecodes_never_reach_text() {
    assert_eq!(strip_timecodes("а  [00:01.5] б <00:02.00> , в"), "а б, в");
    let p = plain_lines("Строка [00:12.345] раз\n<00:01.00>Два");
    assert_eq!(p[0].text, "Строка раз");
    assert_eq!(p[1].text, "Два");
    // кэш со старым разбором
    let mut l = Lyrics {
      is_synced: true,
      source: "lrclib".into(),
      lines: vec![Line {
        time: 22.0,
        duration: 1.0,
        text: "Я,[00:22.064] [00:00.000]а[00:23.774]".into(),
        translation: None,
        agent: None,
        is_background: false,
        words: None,
      }],
    };
    sanitize(&mut l);
    assert_eq!(l.lines[0].text, "Я, а");
  }

  #[test]
  fn plain_text_collapses_blank_lines() {
    let l = plain_lines("\n\nОдин\n\n\nДва\n\n");
    let t: Vec<&str> = l.iter().map(|x| x.text.as_str()).collect();
    assert_eq!(t, vec!["Один", "", "Два"]);
  }

  #[test]
  fn titles_and_artists() {
    assert_eq!(clean_title("gates (prod. nepuhz)"), "gates");
    assert_eq!(clean_title("Song feat. X"), "Song");
    assert_eq!(artist_variants("Big Baby Tape, Kizaru"), vec!["Big Baby Tape, Kizaru", "Big Baby Tape"]);
    assert_eq!(artist_variants("Solo"), vec!["Solo"]);
    let (kw, core, feats) = keyword_title("+ elox1m PAGER =( #2016");
    assert_eq!(kw, "elox1m PAGER");
    assert_eq!(core, "PAGER");
    assert_eq!(feats, vec!["elox1m"]);
  }

  #[test]
  fn similarity_is_sane() {
    assert!((similarity("abc", "abc") - 1.0).abs() < 1e-9);
    assert!(similarity("gates", "gatesaltered") < 0.8);
    assert!(similarity(&norm("Дежавю!"), &norm("дежавю")) > 0.99);
  }
}

#[cfg(test)]
mod live {
  use super::*;

  #[tokio::test]
  #[ignore = "живые запросы к lrclib и Genius"]
  async fn live_fetch_any() {
    let http = reqwest::Client::new();
    let l = fetch_any(&http, &Meta { artist: "Coldplay".into(), title: "Yellow".into(), duration: 269.0 }).await.unwrap().unwrap();
    assert!(l.is_synced && l.lines.len() > 10);
    let g = genius::genius_text(&http, "Coldplay", "Yellow").await;
    println!("genius: {:?}", g.as_ref().map(|t| t.as_ref().map(|t| t.chars().take(120).collect::<String>())));
  }
}
