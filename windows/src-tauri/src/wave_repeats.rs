//! Повторы исполнителей в волне (docs/WAVE_ARTIST_REPEATS.md). Лимиты разнообразия раньше смотрели только на главного
//! артиста трека, и один исполнитель проходил в 7 из 10 треков — то как соавтор, то как фит, то в названии перезалива.
//! Здесь — набор ключей повторов на трек и окно по выданным трекам. Вкус, «Никогда», пауза и лимит сессии остаются
//! по старым ключам (`wave::artist_keys` / `artist_key`) — этот модуль их не трогает.
//!
//! Контракт один на платформах, **менять во всех местах**: iPhone `ios/Sonar/Playback/WaveRepeats.swift`, Android
//! `playback/wave/WaveRepeats.kt`; общий набор примеров — `docs/fixtures/wave-repeats.tsv`.
//!
//! Правило обычной волны: в любом окне из [`WINDOW`] треков один исполнитель — не больше [`CAP`] раз, между его
//! появлениями — не меньше [`GAP`] других треков. Не хватает кандидатов — сначала ослабляется интервал, потом
//! лимит, и берётся наименее повторяющийся. Артист волны по треку (сид) — вне правила.

use crate::lyrics::title_split::{fold, search_pair, split_artists, DashArtists};
use crate::providers::{ArtistRef, Track};
use regex::Regex;
use serde::Serialize;
use std::collections::HashSet;
use std::sync::LazyLock;

/// Окно, в котором считаются появления.
pub const WINDOW: usize = 10;
/// Появлений исполнителя в окне — не больше.
pub const CAP: usize = 2;
/// Других треков между появлениями — не меньше.
pub const GAP: usize = 3;

/// Явный фит в имени исполнителя: «Другой feat. OBLADAET», «A ft B», «A при участии B».
static FEAT_NAME: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\s+(?:feat\.?|ft\.?|featuring|при\s+участии)\s+").unwrap());
/// Фит в скобках названия: «Трек (feat. OBLADAET)», «[ft. A & B]».
static FEAT_BRACKET: LazyLock<Regex> =
  LazyLock::new(|| Regex::new(r"(?i)[(\[]\s*(?:feat\.?|ft\.?|featuring|при\s+участии)\s+([^()\[\]]+?)\s*[)\]]").unwrap());
/// Фит в названии без скобок — только с точкой или полным словом: «Трек feat. OBLADAET».
static FEAT_TAIL: LazyLock<Regex> = LazyLock::new(|| {
  Regex::new(r"(?i)\s(?:feat\.|ft\.|featuring|при\s+участии)\s+(.+?)\s*(?:$|[(\[]|\s[-\x{2013}\x{2014}]\s)").unwrap()
});

/// Ключи повторов трека. `strong` — исполнитель точно есть в треке (структурный, явный фит, настоящий артист
/// перезалива). `weak` — часть составного имени («kill me, obladaet» → «obladaet»): сама по себе ничего не значит,
/// совпадает только с чужим `strong` — так «Tyler, The Creator» не дробится, а неизвестные не склеиваются.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Keys {
  pub strong: Vec<String>,
  pub weak: Vec<String>,
}

impl Keys {
  #[cfg(test)]
  /// Все ключи строкой для тестов: слабые — с `~`.
  pub fn flat(&self) -> Vec<String> {
    self.strong.iter().cloned().chain(self.weak.iter().map(|w| format!("~{w}"))).collect()
  }
}

fn push(list: &mut Vec<String>, name: &str) {
  let k = fold(name.trim_matches(|c: char| c.is_whitespace() || c == ',' || c == '&'));
  if k.chars().any(char::is_alphanumeric) && !list.contains(&k) {
    list.push(k);
  }
}

/// Ключи повторов по полям трека.
pub fn keys(reference: &str, artist: &str, artists: &[ArtistRef], title: &str) -> Keys {
  let mut names: Vec<String> = artists.iter().map(|a| a.name.clone()).filter(|n| !n.trim().is_empty()).collect();
  if names.is_empty() {
    names.push(artist.to_string());
  } else {
    // Provider credits can omit the guest named in the display byline. Do not trust its unmarked head.
    names.extend(FEAT_NAME.split(artist).skip(1).map(str::to_owned));
  }
  for c in FEAT_BRACKET.captures_iter(title) {
    names.push(c[1].to_string());
  }
  if let Some(c) = FEAT_TAIL.captures(title) {
    names.push(c[1].to_string());
  }
  // перезалив SoundCloud / YouTube: настоящий артист из «АРТИСТ - ТРЕК» — по тем же правилам, что показ и поиск текста
  if reference.starts_with("sc:") || reference.starts_with("yt:") {
    let (real, _) = search_pair(artist, title, &DashArtists::default());
    if !real.trim().is_empty() && fold(&real) != fold(artist) {
      names.push(real);
    }
  }
  let mut strong = Vec::new();
  for name in &names {
    for part in FEAT_NAME.split(name) {
      push(&mut strong, part);
    }
  }
  let mut weak = Vec::new();
  for name in &strong {
    let parts = split_artists(name);
    if parts.len() > 1 {
      for p in parts {
        let k = fold(&p);
        if !strong.contains(&k) {
          push(&mut weak, &k);
        }
      }
    }
  }
  Keys { strong, weak }
}

pub fn track_keys(t: &Track) -> Keys {
  keys(&t.ref_, &t.artist, &t.artists, &t.title)
}

/// Насколько кандидат нарушает правило после уже стоящих треков. Сравнивается лексикографически: сначала уровень
/// (0 — правило соблюдено, 1 — нарушен только интервал, 2 — лимит окна), потом штраф внутри уровня.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, PartialOrd, Ord)]
pub struct Cost {
  pub level: u8,
  pub penalty: u16,
}

/// Диагностика порции (локально, в журнал приложения; ничего не отправляется).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize)]
pub struct Stats {
  /// Слотов, где пришлось ослабить интервал.
  pub relaxed_gap: usize,
  /// Слотов, где пришлось ослабить лимит окна.
  pub relaxed_cap: usize,
  /// Из них — нехватка: в пуле не было ни одного кандидата без повтора.
  pub short: usize,
  /// Из них — кандидат без повтора в пуле был, но его не пустили другие правила (стиль, лимит сессии, сид, …).
  pub blocked: usize,
}

/// Окно повторов: ключи выданных в сессии треков (старые первыми; хватает последних `WINDOW - 1`) и ключи,
/// к которым правило не применяется (артист волны по треку). `on: false` — правило выключено (старое поведение,
/// для симуляции «до»).
#[derive(Debug, Clone)]
pub struct Repeats {
  history: Vec<Keys>,
  exempt: HashSet<String>,
  pub on: bool,
}

impl Default for Repeats {
  fn default() -> Self {
    Self { history: Vec::new(), exempt: HashSet::new(), on: true }
  }
}

fn has(t: &Keys, key: &str) -> bool {
  t.strong.iter().any(|k| k == key) || t.weak.iter().any(|k| k == key)
}

fn sure(t: &Keys, key: &str) -> bool {
  t.strong.iter().any(|k| k == key)
}

impl Repeats {
  pub fn new(mut history: Vec<Keys>, exempt: HashSet<String>) -> Self {
    let drop = history.len().saturating_sub(WINDOW - 1);
    history.drain(..drop);
    Self { history, exempt, on: true }
  }

  #[cfg(test)]
  pub fn off() -> Self {
    Self { on: false, ..Self::default() }
  }

  /// Цена кандидата `cand`, если поставить его после истории и `chosen` (уже выбранных в этой порции, по порядку).
  pub fn cost(&self, chosen: &[&Keys], cand: &Keys) -> Cost {
    if !self.on {
      return Cost::default();
    }
    let seq: Vec<&Keys> = self.history.iter().chain(chosen.iter().copied()).collect();
    let recent = &seq[seq.len().saturating_sub(WINDOW - 1)..];
    let (mut hits, mut nearest) = (0usize, usize::MAX);
    for key in cand.strong.iter().chain(&cand.weak).filter(|k| !self.exempt.contains(*k)) {
      // часть составного имени считается, только если в окне этот исполнитель есть точно
      if !sure(cand, key) && !recent.iter().any(|t| sure(t, key)) {
        continue;
      }
      let mut count = 0;
      for (i, t) in recent.iter().enumerate() {
        if has(t, key) {
          count += 1;
          nearest = nearest.min(recent.len() - i);
        }
      }
      hits = hits.max(count);
    }
    let gap = if nearest <= GAP { (GAP + 1 - nearest) as u16 } else { 0 };
    let level = if hits >= CAP { 2 } else if gap > 0 { 1 } else { 0 };
    let penalty = if level == 2 { hits as u16 * 4 } else { 0 } + gap;
    Cost { level, penalty }
  }

  #[cfg(test)]
  /// Чистый порядок по одному правилу повторов: на каждое место — кандидат с наименьшей ценой, при равной — выше
  /// по списку. Для общего набора примеров и симуляции; приложение зовёт [`Repeats::cost`] внутри своих отборов.
  pub fn arrange(&self, cands: &[Keys], n: usize) -> Vec<usize> {
    let mut out: Vec<usize> = Vec::new();
    while out.len() < n {
      let chosen: Vec<&Keys> = out.iter().map(|&i| &cands[i]).collect();
      let best = (0..cands.len()).filter(|i| !out.contains(i)).min_by_key(|&i| (self.cost(&chosen, &cands[i]), i));
      let Some(i) = best else { break };
      out.push(i);
    }
    out
  }

  /// Сколько мест порции пришлось ослабить и почему. `rest` — кандидаты пула, что не попали в порцию.
  pub fn audit(&self, out: &[&Keys], rest: &[&Keys]) -> Stats {
    let mut s = Stats::default();
    for i in 0..out.len() {
      let c = self.cost(&out[..i], out[i]);
      match c.level {
        0 => continue,
        1 => s.relaxed_gap += 1,
        _ => s.relaxed_cap += 1,
      }
      if rest.iter().any(|r| self.cost(&out[..i], r).level == 0) {
        s.blocked += 1;
      } else {
        s.short += 1;
      }
    }
    s
  }
}

#[cfg(test)]
/// Нарушения правила в готовой последовательности (история + выдача), начиная с места `from`: для проверки порядка
/// после всех перестановок и для симуляции.
pub fn violations(seq: &[Keys], exempt: &HashSet<String>, from: usize) -> usize {
  (from..seq.len())
    .filter(|&i| {
      let r = Repeats::new(seq[..i].to_vec(), exempt.clone());
      r.cost(&[], &seq[i]).level > 0
    })
    .count()
}

#[cfg(test)]
/// Метрики последовательности для симуляции: (наибольшее число появлений одного исполнителя в окне `WINDOW`,
/// уникальных исполнителей, наименьший интервал между повторами — других треков между ними; `None` — повторов нет).
/// Совпадения — как в правиле: часть составного имени считается, если в том же окне исполнитель есть точно.
pub fn metrics(seq: &[Keys], exempt: &HashSet<String>) -> (usize, usize, Option<usize>) {
  let mut artists: Vec<&String> = seq.iter().flat_map(|k| k.strong.iter()).filter(|k| !exempt.contains(*k)).collect();
  artists.sort();
  artists.dedup();
  let mut max_window = 0;
  let mut min_gap: Option<usize> = None;
  for a in &artists {
    for start in 0..seq.len() {
      let window = &seq[start..(start + WINDOW).min(seq.len())];
      if !window.iter().any(|t| sure(t, a)) {
        continue;
      }
      let pos: Vec<usize> = window.iter().enumerate().filter(|(_, t)| has(t, a)).map(|(i, _)| i).collect();
      max_window = max_window.max(pos.len());
      for w in pos.windows(2) {
        let g = w[1] - w[0] - 1;
        min_gap = Some(min_gap.map_or(g, |m| m.min(g)));
      }
    }
  }
  (max_window, artists.len(), min_gap)
}

#[cfg(test)]
#[path = "wave_repeats_tests.rs"]
mod tests;
