//! `lyricsfile` из lrclib (`hasWordSync`) — YAML с пословным временем → enhanced-LRC для `parse_lrc`.
//! Разбираем только то, что отдаёт lrclib: `lines:` → `- text / start_ms / end_ms / words:` →
//! `  - text / start_ms`. Что-то другое (перенос значения, вложенность глубже) — не наш формат, `None`.
//! **Правила менять в обоих местах** — iPhone `ios/Sonar/Core/Lyrics/Lyricsfile.swift`, общий пример
//! `lyricsfile.fixture.json` рядом.

/// Промежуток между строками длиннее — вставляем пустую строку-паузу (как в обычном LRC lrclib).
const PAUSE_MS: u64 = 3000;
/// Время дальше суток — мусор (и `e + PAUSE_MS` на таком числе переполняется): считаем, что времени нет.
const MAX_MS: f64 = 86_400_000.0;

#[derive(Default)]
struct Word {
  text: String,
  start: Option<u64>,
}

#[derive(Default)]
struct Line {
  text: String,
  start: Option<u64>,
  end: Option<u64>,
  words: Vec<Word>,
}

/// Скаляр YAML: `'…'` (`''` — кавычка), `"…"` (простые escape), иначе как есть.
fn scalar(v: &str) -> Option<String> {
  let v = v.trim();
  if let Some(inner) = v.strip_prefix('\'') {
    return inner.strip_suffix('\'').map(|s| s.replace("''", "'"));
  }
  if let Some(inner) = v.strip_prefix('"') {
    let inner = inner.strip_suffix('"')?;
    let mut out = String::new();
    let mut chars = inner.chars();
    while let Some(c) = chars.next() {
      if c != '\\' {
        out.push(c);
        continue;
      }
      match chars.next()? {
        'n' => out.push('\n'),
        't' => out.push('\t'),
        'u' => {
          let hex: String = chars.by_ref().take(4).collect();
          out.push(char::from_u32(u32::from_str_radix(&hex, 16).ok()?)?);
        }
        other => out.push(other),
      }
    }
    return Some(out);
  }
  Some(if v == "~" || v == "null" { String::new() } else { v.to_string() })
}

/// `ключ: значение` → (ключ, значение). Строка без `:` — не наш формат.
fn key_value(t: &str) -> Option<(&str, &str)> {
  if let Some(k) = t.strip_suffix(':') {
    return Some((k, ""));
  }
  let (k, v) = t.split_once(": ")?;
  Some((k, v))
}

fn ms(v: &str) -> Option<u64> {
  v.trim().parse::<f64>().ok().filter(|x| (0.0..=MAX_MS).contains(x)).map(|x| x.round() as u64)
}

fn set_line(line: &mut Line, t: &str) -> Option<()> {
  let (k, v) = key_value(t)?;
  match k {
    "text" => line.text = scalar(v)?,
    "start_ms" => line.start = ms(v),
    "end_ms" => line.end = ms(v),
    _ => {}
  }
  Some(())
}

fn set_word(word: &mut Word, t: &str) -> Option<()> {
  let (k, v) = key_value(t)?;
  match k {
    "text" => word.text = scalar(v)?,
    "start_ms" => word.start = ms(v),
    _ => {}
  }
  Some(())
}

fn parse(src: &str) -> Option<Vec<Line>> {
  let mut lines: Vec<Line> = Vec::new();
  let mut in_lines = false;
  for raw in src.lines() {
    let raw = raw.trim_end_matches('\r');
    if raw.trim().is_empty() || raw.trim_start().starts_with('#') {
      continue;
    }
    let indent = raw.len() - raw.trim_start_matches(' ').len();
    let t = raw.trim_start_matches(' ');
    if indent == 0 {
      if let Some(rest) = t.strip_prefix("- ").filter(|_| in_lines) {
        let mut line = Line::default();
        set_line(&mut line, rest)?;
        lines.push(line);
      } else {
        in_lines = t == "lines:";
      }
      continue;
    }
    if !in_lines {
      continue;
    }
    let line = lines.last_mut()?;
    match indent {
      2 => match t.strip_prefix("- ") {
        Some(rest) => {
          let mut word = Word::default();
          set_word(&mut word, rest)?;
          line.words.push(word);
        }
        None => set_line(line, t)?,
      },
      4 => set_word(line.words.last_mut()?, t)?,
      _ => return None,
    }
  }
  Some(lines)
}

fn stamp(ms: u64) -> String {
  format!("{:02}:{:02}.{:03}", ms / 60_000, ms / 1000 % 60, ms % 1000)
}

/// `lyricsfile` → enhanced-LRC (`[мм:сс.ммм]<мм:сс.ммм>слово …<конец>`). Ни одной строки со словами — `None`:
/// тогда берётся обычный `syncedLyrics`.
pub fn to_lrc(src: &str) -> Option<String> {
  let lines: Vec<Line> = parse(src)?.into_iter().filter(|l| l.start.is_some()).collect();
  let worded = |l: &Line| !l.words.is_empty() && l.words.iter().all(|w| w.start.is_some());
  if !lines.iter().any(worded) {
    return None;
  }
  let mut out: Vec<String> = Vec::new();
  for (i, l) in lines.iter().enumerate() {
    let start = l.start.unwrap_or(0);
    // строка начинается с первого слова: `parse_lrc` ставит первое слово на время строки
    let first = l.words.first().and_then(|w| w.start).filter(|_| worded(l)).unwrap_or(start);
    let mut row = format!("[{}]", stamp(first));
    if worded(l) {
      for w in &l.words {
        row.push_str(&format!("<{}>{}", stamp(w.start.unwrap_or(start)), w.text));
      }
      let last = l.words.last().and_then(|w| w.start).unwrap_or(start);
      if let Some(end) = l.end.filter(|e| *e > last) {
        row.push_str(&format!("<{}>", stamp(end)));
      }
    } else {
      row.push_str(l.text.trim());
    }
    out.push(row);
    let next = lines.get(i + 1).and_then(|n| n.start);
    if let Some(end) = l.end.filter(|e| next.is_some_and(|n| n >= e + PAUSE_MS)) {
      out.push(format!("[{}]", stamp(end)));
    }
  }
  Some(out.join("\n"))
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn fixture_matches() {
    let fixture: serde_json::Value = serde_json::from_str(include_str!("lyricsfile.fixture.json")).unwrap();
    for case in fixture["cases"].as_array().unwrap() {
      let got = to_lrc(case["lyricsfile"].as_str().unwrap());
      assert_eq!(got.as_deref(), case["lrc"].as_str(), "{}", case["name"]);
    }
  }

  #[test]
  fn words_reach_parse_lrc() {
    let fixture: serde_json::Value = serde_json::from_str(include_str!("lyricsfile.fixture.json")).unwrap();
    let lrc = to_lrc(fixture["cases"][0]["lyricsfile"].as_str().unwrap()).unwrap();
    let lines = super::super::parse_lrc(&lrc, 200.0);
    let call = lines.iter().find(|l| l.text == "I've been tryna call").unwrap();
    let words = call.words.as_ref().unwrap();
    assert_eq!(words.iter().map(|w| w.text.as_str()).collect::<Vec<_>>(), ["I've", "been", "tryna", "call"]);
    assert!((words[0].time - 27.209).abs() < 1e-6);
    assert!((words[3].duration - 0.068).abs() < 1e-6);
  }
}
