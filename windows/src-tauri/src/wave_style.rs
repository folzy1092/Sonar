use std::collections::{HashMap, HashSet};
use std::hash::{DefaultHasher, Hash, Hasher};
use std::sync::LazyLock;

const SOURCE_LANG: [&str; 6] = ["en", "ru", "es", "uk", "de", "pl"];
const WORDS: [&str; 6] = [
  "the and you that this they their there where when what with from for have has had were was will would could should been being because into between without about again underneath before after every your yours while ourselves through never always something somebody nothing everything still tonight feel heart light night only why away through holding we me my wanted walking mountains streets return take going learning waiting can shall alone home speak lonely",
  "это что чтобы как когда где куда уже ещё если между через потому для меня тебя тебя ему неё нами наших твоих свой мои твой всем только совсем здесь снова никогда всегда почему который которая будет были было даже этого твоё душа сердце ночь домой дороги улицы никто увидеть понять идти люблю помню один сегодня завтра холод тепло небо вместе станем слышу светят сейчас знаю слышишь жду вокруг возле тихо едва разбуди неужели",
  "los las una uno unos unas del para pero porque donde cuando como aunque desde hasta estoy estamos eres tengo tenemos tienes quieren quieren nunca ahora noche calles calles corazón cielo mañana siempre puedo quiero contigo nosotros vuestras nuestros nuestras nosotros aquello sobre nada nadie vida deseo fuera espacio volver siento conocer caminar ciudad mis tus esta este aquí allá ayer quizás mientras alrededor silencio escuchar primero voy canción",
  "що щоб який яка якого коли куди звідки зараз навколо поруч відтоді тому через після проте поки треба мене тебе вони вчора сьогодні завтра ніч світло серце небо мій твій свої їду їй його її цієї цією вже іще ніколи завжди чому люблю пам’ятаю памятаю знаю чую бачу тихенько залишу чекати місто вулиці ходити збираю навіть також разом повертатися хочу тобі дуже немає будь має український",
  "der die das den dem des ein eine einer und ich mich dich sich kein nicht nach doch noch waren wird werden wurde jetzt heute morgen immer nie wegen zwischen deshalb obwohl vielleicht schon einmal zurück zuhause dabei für durch ohne oder sondern dort etwas alles mein deine euch unser seine uns ihr gehen sehen hören bleiben kennen leben leben liebe straße stadt nacht allein leise kalt warm",
  "oraz albo żeby jestem jesteśmy będzie będziemy który która gdzie kiedy tutaj teraz zawsze nigdy tylko jeszcze jednak chociaż przecież dla przez między właśnie także nawet twoje nasze wasze swoje mój twój moje ciebie niego mnie sobie dzisiaj dzisiaj wczoraj jutro noc serce świat miasto domu ulice gdziekolwiek wracać słyszę widzę chcę muszę kocham pamiętam światło ciemność cisza",
];
static LEXICON: LazyLock<HashMap<&str, Option<usize>>> = LazyLock::new(|| {
  let mut map = HashMap::new();
  for (i, words) in WORDS.iter().enumerate() {
    for word in words.split_whitespace() {
      map.entry(word).and_modify(|previous| if *previous != Some(i) { *previous = None }).or_insert(Some(i));
    }
  }
  map
});

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Language {
  Unknown,
  Instrumental,
  Primary(usize),
  Mixed { counts: [usize; 6], recognized: usize },
}

/// Апостроф внутри слова: «пам'ятаю», «пам’ятаю» и «памʼятаю» — одно слово в форме с ’ (как в словаре).
const APOSTROPHES: [char; 3] = ['\'', '\u{2019}', '\u{02BC}'];
const APOSTROPHE: char = '\u{2019}';

/// Слова строки — одинаково на ПК, iPhone и Android (`WaveStyle.swift`, `WaveStyle.kt`, общий набор —
/// docs/fixtures/wave-style.tsv): нижний регистр, буквы по свойству Unicode Alphabetic, апострофы внутри слова
/// остаются (приводятся к ’), по краям слова — отбрасываются; всё остальное разделяет слова.
pub(crate) fn tokens(value: &str) -> Vec<String> {
  let mut out = Vec::new();
  let mut word = String::new();
  fn flush(word: &mut String, out: &mut Vec<String>) {
    let trimmed = word.trim_matches(APOSTROPHE);
    if !trimmed.is_empty() { out.push(trimmed.to_owned()); }
    word.clear();
  }
  for c in value.to_lowercase().chars() {
    if APOSTROPHES.contains(&c) { word.push(APOSTROPHE); }
    else if c.is_alphabetic() { word.push(c); }
    else { flush(&mut word, &mut out); }
  }
  flush(&mut word, &mut out);
  out
}

fn words_in_line(line: &str) -> Vec<String> {
  let line = line.trim();
  if line.starts_with('[') || line.starts_with("http:") || line.starts_with("https:") {
    return Vec::new();
  }
  tokens(line).into_iter().take(80).collect()
}

/// Разбирается только локальная оригинальная лирика. Строки с достаточным количеством
/// уникальных слов задают язык фразы; на двуязычных и неясных считаем только уверенные слова.
pub fn classify(lines: &[String]) -> Language {
  let mut counts = [0; SOURCE_LANG.len()];
  let mut total = 0usize;
  for line in lines.iter().take(300) {
    let words = words_in_line(line);
    if words.is_empty() { continue; }
    total += words.len();
    let mut hits = [0; SOURCE_LANG.len()];
    let mut unique = HashSet::new();
    for word in &words {
      if let Some(Some(language)) = LEXICON.get(word.as_str()) {
        hits[*language] += 1;
        unique.insert(word);
      }
    }
    let votes = hits.iter().sum::<usize>();
    let top = (0..hits.len()).max_by_key(|&i| hits[i]).unwrap();
    // Даже несколько случайных слов не должны приписать неизвестный куплет целому языку.
    if unique.len() >= 2 && hits[top] * 4 >= words.len() && hits[top] * 10 >= votes * 8 {
      counts[top] += words.len() - (votes - hits[top]);
      for (i, &hit) in hits.iter().enumerate() {
        if i != top { counts[i] += hit; }
      }
    } else {
      for (count, hit) in counts.iter_mut().zip(hits) { *count += hit; }
    }
  }
  let recognized = counts.iter().sum::<usize>();
  if total < 20 || recognized * 5 < total * 3 { return Language::Unknown; }
  let top = (0..counts.len()).max_by_key(|&i| counts[i]).unwrap();
  if counts[top] * 5 >= recognized * 3 { Language::Primary(top) }
  else { Language::Mixed { counts, recognized } }
}

#[derive(Default)]
pub struct Memo(HashMap<String, (u64, Language)>);
impl Memo {
  pub fn assess(&mut self, reference: &str, lines: &[String]) -> Language {
    let mut hash = DefaultHasher::new();
    lines.hash(&mut hash);
    let digest = hash.finish();
    if let Some(&(saved, state)) = self.0.get(reference) {
      if saved == digest { return state; }
    }
    let state = classify(lines);
    if self.0.len() >= 512 { self.0.clear(); }
    self.0.insert(reference.to_owned(), (digest, state));
    state
  }
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub struct Policy { language: Option<usize>, rap: bool }

fn phrase(tokens: &[String], wanted: &[&str]) -> bool {
  tokens.windows(wanted.len()).any(|part| part.iter().map(String::as_str).eq(wanted.iter().copied()))
}

impl Policy {
  pub fn new(language: Option<&str>, genre: Option<&str>) -> Self {
    Self { language: match language { Some("en") => Some(0), Some("ru") => Some(1), _ => None }, rap: genre == Some("rap") }
  }
  pub fn needs_lyrics(self) -> bool { self.language.is_some() }
  pub fn active(self) -> bool { self.needs_lyrics() || self.rap }

  /// Fixed discovery queries widen the pool; the query itself is never evidence about a track.
  pub fn supplement_queries(self, mode: &str) -> Vec<String> {
    let (language, vocal) = match self.language {
      Some(0) => ("english", "english vocals"),
      Some(1) => ("русский", "русский вокал"),
      _ => ("", ""),
    };
    let genre = if self.rap { if self.language == Some(1) { "хип-хоп" } else { "hip hop" } } else { "" };
    let mood = match (mode, self.language) {
      ("sad", Some(1)) => "грустная музыка",
      ("sad", _) => "melancholic songs",
      ("fun", Some(1)) => "весёлая музыка",
      ("fun", _) => "upbeat songs",
      ("calm" | "sleep" | "focus", Some(1)) => "спокойная музыка",
      ("calm" | "sleep" | "focus", _) => "soft chill songs",
      ("hard", Some(1)) => "энергичная музыка",
      ("hard", _) => "high energy songs",
      ("night", Some(1)) => "ночная музыка",
      ("night", _) => "late night songs",
      (_, Some(1)) => "современная музыка",
      _ => "alternative pop songs",
    };
    let join = |parts: &[&str]| parts.iter().copied().filter(|value| !value.is_empty()).collect::<Vec<_>>().join(" ");
    let first = join(&[language, mood, genre]);
    let second = join(&[vocal, genre]);
    std::iter::once(first).chain((!second.is_empty()).then_some(second)).collect()
  }

  /// Меньше — увереннее. None — кандидат точно не подходит или данных нет даже для добора.
  pub fn rank(self, reference: &str, tags: &str, original: Language) -> Option<u8> {
    let words = tokens(tags);
    let has = |p: &[&str]| phrase(&words, p);
    let mut rank = 0;
    if self.rap {
      let rap = has(&["rap"]) || has(&["рэп"]) || has(&["рэпа"]) || has(&["hiphop"]) || has(&["hip", "hop"])
        || has(&["хип", "хоп"]) || has(&["хипхоп"]) || has(&["boom", "bap"]) || has(&["uk", "drill"]) || has(&["trap", "rap"]);
      let conflict = has(&["rock"]) || has(&["рок"]) || has(&["classical"]) || has(&["классика"])
        || has(&["jazz"]) || has(&["джаз"]) || has(&["techno"]) || has(&["tech", "house"]) || has(&["country"]);
      if !rap || conflict { return None; }
      if reference.starts_with("ym:") { rank = 2; } // слабая подсказка жанра альбома
    }
    let Some(wanted) = self.language else { return Some(rank); };
    let language_names: [&[&str]; 6] = [
      &["english"], &["русский", "russian"], &["español", "spanish"], &["українська", "ukrainian"],
      &["deutsch", "german"], &["polski", "polish"],
    ];
    let language_rank = match original {
      Language::Primary(i) if i == wanted => 0,
      Language::Primary(_) | Language::Instrumental => return None,
      Language::Mixed { counts, recognized } if counts[wanted] * 10 >= recognized * 3 => 1,
      Language::Mixed { .. } => return None,
      Language::Unknown => {
        if has(&["instrumental"]) || has(&["no", "vocals"]) { return None; }
        let mut declarations = [false; SOURCE_LANG.len()];
        let mut voiced = false;
        for (i, code) in SOURCE_LANG.iter().enumerate() {
          let voice = std::iter::once(code).chain(language_names[i].iter()).any(|name| {
            has(&["vocals", name]) || has(&[name, "vocals"]) || has(&["vocal", "language", name])
              || has(&["lyrics", "language", name])
          }) || (i == 1 && (has(&["русский", "вокал"]) || has(&["вокал", "русский"])));
          let tag = std::iter::once(code).chain(language_names[i].iter())
            .any(|name| has(&["language", name]) || has(&["lang", name]))
            || (i == 0 && has(&["english", "rap"])) || (i == 1 && (has(&["russian", "rap"]) || has(&["русский", "рэп"])));
          declarations[i] = voice || tag;
          voiced |= voice;
        }
        if !declarations[wanted] || declarations.iter().filter(|&&declared| declared).count() != 1 { return None; }
        if voiced { 0 } else { 2 }
      }
    };
    Some(3 * language_rank + rank)
  }
}

#[cfg(test)]
mod tests {
  use super::{classify, tokens, Language, Memo, Policy};

  /// Тот же разбор — в WaveStyleTests.swift и WaveStyleTest.kt.
  #[test]
  fn apostrophes_stay_inside_words_in_one_form() {
    assert_eq!(tokens("Я пам'ятаю, памʼятаю і ПАМ’ЯТАЮ — 'rock'n'roll' l’amour ''тихо'' 42ночи"), ["я", "пам’ятаю", "пам’ятаю", "і", "пам’ятаю", "rock’n’roll", "l’amour", "тихо", "ночи"]);
  }

  #[test]
  fn shared_language_and_genre_fixture() {
    for row in include_str!("../../../docs/fixtures/wave-style.tsv").lines().filter(|row| !row.starts_with('#')) {
      let fields: Vec<_> = row.split('\t').collect();
      assert_eq!(fields.len(), 7, "{row}");
      let original = fields[6].split('|').map(str::to_owned).collect::<Vec<_>>();
      let style = Policy::new(Some(fields[1]), Some(fields[2]));
      let actual = style.rank(fields[3], fields[4], classify(&original)).map(i16::from).unwrap_or(-1);
      assert_eq!(actual, fields[5].parse::<i16>().unwrap(), "{}", fields[0]);
    }
  }

  #[test]
  fn english_any_genre_discovery_keeps_signal_per_record() {
    let policy = Policy::new(Some("en"), None);
    assert_eq!(policy.supplement_queries("sad"), ["english melancholic songs", "english vocals"]);
    assert!(!policy.supplement_queries("sad").iter().any(|q| q.contains("hip hop")));
    assert_eq!(policy.rank("sc:1", "indie English Vocals", Language::Unknown), Some(0));
    assert_eq!(policy.rank("yt:1", "english pop aesthetic", Language::Unknown), None);
    assert_eq!(policy.rank("sc:1", "English Vocals", Language::Primary(1)), None);
    assert_eq!(policy.rank("sc:1", "English Vocals instrumental", Language::Unknown), None);
    assert_eq!(policy.rank("sc:1", "English Vocals language ru", Language::Unknown), None);
    assert_eq!(policy.rank("sc:1", "English vocals Russian vocals", Language::Unknown), None);
    assert_eq!(policy.rank("sc:1", "English vocals Russian vocals", Language::Primary(0)), Some(0));
    assert_eq!(policy.rank("sc:1", "vocals English language en", Language::Unknown), Some(0));
  }

  #[test]
  fn corrected_original_replaces_previous_language_for_same_record() {
    let source = include_str!("../../../docs/fixtures/wave-style.tsv");
    let lines = |key: &str| source.lines().find(|line| line.starts_with(key)).unwrap().split('\t').nth(6).unwrap()
      .split('|').map(str::to_owned).collect::<Vec<_>>();
    let mut memo = Memo::default();
    assert_eq!(memo.assess("sc:777", &lines("en-60-40")), Language::Primary(0));
    assert_eq!(memo.assess("sc:777", &lines("ru-60-40")), Language::Primary(1));
    assert_eq!(memo.assess("sc:777", &[]), Language::Unknown);
  }
}
