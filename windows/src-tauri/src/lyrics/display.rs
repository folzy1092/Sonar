//! Показ перезаливов (docs/TITLE_SPLIT.md «Показ», настройка `lyrics.reupload_display`): у трека, который залил не
//! автор («juchen» — «gothviolence – не могу уснуть»), плеер и текст показывают настоящего артиста и чистое название,
//! а залившего — мелкой строкой «залил …». Сам трек, ref, лайки и история не меняются — только показ.
//!
//! Источник пары — правила текстов (`rules.rs`, админка «Тексты»): ручная пара с `display: true` важнее разбора;
//! затем список настоящих авторов (`authors`) — как есть; иначе — `search_pair`. Пара iPhone — `ios/Sonar/Core/Lyrics/ReuploadDisplay.swift`, **правила менять в обоих местах**.

use super::rules::Rules;
use super::title_split::{fold, search_pair};
use regex::Regex;
use serde::Serialize;
use std::sync::LazyLock;

/// Хвостовая скобка с версией трека: «(Kygo Remix)», «[sped up]», «(Live)». Разбор для поиска текста её срезает,
/// а в показе она нужна — иначе ремикс выглядит как оригинал. Мусор вроде «(official video)» сюда не попадает.
static VERSION_TAIL: LazyLock<Regex> = LazyLock::new(|| {
  Regex::new(
    r"(?i)\s*([(\[][^()\[\]]*\b(?:remix|rmx|edit|mix|version|ver|sped ?up|slowed|reverb|nightcore|live|acoustic|cover|flip|bootleg|vip|extended|instrumental|mashup|remaster(?:ed)?)\b[^()\[\]]*[)\]])\s*$",
  )
  .unwrap()
});

/// Название для показа: чистое из разбора плюс версия из исходного, если разбор её срезал.
fn with_version(clean: &str, original: &str) -> String {
  let Some(tail) = VERSION_TAIL.captures(original).and_then(|c| c.get(1)) else {
    return clean.to_string();
  };
  if fold(clean).contains(&fold(tail.as_str())) {
    return clean.to_string();
  }
  format!("{} {}", clean.trim(), tail.as_str())
}

/// Что показать вместо исходных названия и артиста.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct ReuploadView {
  pub title: String,
  pub artist: String,
}

/// Перезаливы бывают только там, где трек заливает кто угодно: SoundCloud и YouTube.
fn may_be_reupload(track_ref: &str) -> bool {
  track_ref.starts_with("sc:") || track_ref.starts_with("yt:")
}

/// Пара для показа или `None` — показывать как есть.
pub fn reupload_view(rules: &Rules, track_ref: &str, artist: &str, title: &str) -> Option<ReuploadView> {
  if !may_be_reupload(track_ref) {
    return None;
  }
  if let Some(p) = rules.pair(track_ref).filter(|p| p.display) {
    let same = fold(&p.artist) == fold(artist) && fold(&p.title) == fold(title);
    return (!same).then(|| ReuploadView { title: p.title.trim().to_string(), artist: p.artist.trim().to_string() });
  }
  // загрузивший — настоящий автор из списка `authors`: заливы — оригиналы, показываем как есть
  if rules.is_author(artist) {
    return None;
  }
  let (real, clean) = search_pair(artist, title, &rules.dash);
  // тот же артист — это не перезалив, а хвост в названии («east coast - alex g»): показываем как есть
  if fold(&real) == fold(artist) || real.trim().is_empty() || clean.trim().is_empty() {
    return None;
  }
  Some(ReuploadView { title: with_version(&clean, title), artist: real })
}

#[cfg(test)]
mod tests {
  use super::*;

  fn rules(json: &str) -> Rules {
    Rules::parse(json).unwrap()
  }

  #[test]
  fn dash_reupload_shows_real_artist() {
    let v = reupload_view(&Rules::default(), "sc:1", "juchen", "gothviolence – не могу уснуть").unwrap();
    assert_eq!(v, ReuploadView { title: "не могу уснуть".into(), artist: "gothviolence".into() });
  }

  #[test]
  fn not_a_reupload_stays() {
    let r = Rules::default();
    assert_eq!(reupload_view(&r, "sc:1", "x", "no separator"), None);
    assert_eq!(reupload_view(&r, "sc:1", "Alex G", "east coast - alex g"), None, "свой артист — не перезалив");
    assert_eq!(reupload_view(&r, "sc:1", "Some Band", "Creep - Live"), None, "хвост-метка");
  }

  #[test]
  fn only_open_upload_services() {
    let r = Rules::default();
    assert_eq!(reupload_view(&r, "ym:1", "juchen", "gothviolence - не могу уснуть"), None);
    assert!(reupload_view(&r, "yt:abc", "juchen", "gothviolence - не могу уснуть").is_some());
  }

  #[test]
  fn version_tail_stays_in_title() {
    let r = Rules::default();
    let v = reupload_view(&r, "sc:5", "Kygo", "Ed Sheeran - I See Fire (Kygo Remix)").unwrap();
    assert_eq!(v, ReuploadView { title: "I See Fire (Kygo Remix)".into(), artist: "Ed Sheeran".into() });
    let v = reupload_view(&r, "sc:6", "juchen", "gothviolence - не могу уснуть [sped up]").unwrap();
    assert_eq!(v.title, "не могу уснуть [sped up]");
    // мусорная скобка не версия — срезается, как в поиске
    let v = reupload_view(&r, "sc:7", "juchen", "gothviolence - не могу уснуть (official video)").unwrap();
    assert_eq!(v.title, "не могу уснуть");
  }

  const VZK: (&str, &str) = ("vzk1ll", "mesto smerti - heavy heart");

  #[test]
  fn listed_author_shown_as_is() {
    let r = rules(r#"{"authors":["VZK1LL"]}"#);
    assert_eq!(reupload_view(&r, "sc:9", VZK.0, VZK.1), None);
    // без списка — перезалив, как раньше
    let v = reupload_view(&Rules::default(), "sc:9", VZK.0, VZK.1).unwrap();
    assert_eq!(v, ReuploadView { title: "heavy heart".into(), artist: "mesto smerti".into() });
    // пустой список — то же
    assert!(reupload_view(&rules(r#"{"authors":[]}"#), "sc:9", VZK.0, VZK.1).is_some());
    // другой загрузивший — не автор
    assert!(reupload_view(&r, "sc:9", "juchen", VZK.1).is_some());
  }

  #[test]
  fn manual_pair_beats_authors() {
    let r = rules(
      r#"{"authors":["vzk1ll"],"pairs":{"sc:9":{"artist":"mesto smerti","title":"heavy heart","display":true}}}"#,
    );
    let v = reupload_view(&r, "sc:9", VZK.0, VZK.1).unwrap();
    assert_eq!(v, ReuploadView { title: "heavy heart".into(), artist: "mesto smerti".into() });
    // у пары без `display` список авторов остаётся в силе
    let r = rules(r#"{"authors":["vzk1ll"],"pairs":{"sc:9":{"artist":"mesto smerti","title":"heavy heart"}}}"#);
    assert_eq!(reupload_view(&r, "sc:9", VZK.0, VZK.1), None);
  }

  #[test]
  fn manual_pair_with_display_wins() {
    let r = rules(
      r#"{"pairs":{"sc:2":{"artist":"cowboyclicker","title":"doesnt matter","display":true},
                   "sc:3":{"artist":"cowboyclicker","title":"fall"}}}"#,
    );
    let v = reupload_view(&r, "sc:2", "Kleyy", "doesnt matter (sped up)").unwrap();
    assert_eq!(v, ReuploadView { title: "doesnt matter".into(), artist: "cowboyclicker".into() });
    // пара без `display` — только для поиска текста, показ — по разбору
    assert_eq!(reupload_view(&r, "sc:3", "Kleyy", "fall"), None);
    // пара совпала с исходным — показывать нечего
    let same = rules(r#"{"pairs":{"sc:4":{"artist":"A","title":"B","display":true}}}"#);
    assert_eq!(reupload_view(&same, "sc:4", "a", "b"), None);
  }
}
