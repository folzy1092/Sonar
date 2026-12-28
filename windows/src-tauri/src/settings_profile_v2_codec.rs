//! Полный профиль Windows. Файл содержит только явно допущенные настройки, а не содержимое базы.
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashSet};

pub(crate) const MAX_BYTES: usize = 65_536;
pub(crate) const MAX_CUSTOM_STYLES:usize=64;
pub(crate) const MAX_EQ_PRESETS:usize=128;
pub(crate) type Pairs = BTreeMap<String, Value>;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ProfileError {
  Invalid,
  TooLarge,
  WrongPlatform(&'static str),
  Stale,
  Unavailable,
}

impl ProfileError {
  pub(crate) fn code(self) -> &'static str {
    match self {
      Self::Invalid => "profile_invalid",
      Self::TooLarge => "profile_too_large",
      Self::WrongPlatform("ios") => "profile_wrong_platform:ios",
      Self::WrongPlatform("android") => "profile_wrong_platform:android",
      Self::WrongPlatform(_) => "profile_invalid",
      Self::Stale => "profile_stale",
      Self::Unavailable => "profile_unavailable",
    }
  }
}

pub(crate) struct Field {
  pub key: &'static str,
  pub group: &'static str,
  pub label: &'static str,
  rule: Rule,
  default_json: &'static str,
}

#[derive(Clone, Copy)]
enum Rule {
  Bool,
  Enum(&'static str),
  Number(f64, f64),
  Int(i64, i64),
  IntSet(&'static [i64]),
  FloatSet(&'static [f64]),
  EnumList(&'static str, usize, usize),
  Font,
  Style,
  CustomStyles,
  Gains,
  EqPresets,
  Tempo,
  QuickKey,
}

use self::Rule::*;

const LANG: &str = "ru|en|uk|es|de|pl";
const SURFACE: &str = "classic|echo|signal|edge|tactile|monolith";
const STYLES: &str = "classic|sonar|echo|signal|edge|tactile|monolith|custom";
const FONTS: &str = concat!(
  "default|Segoe UI Variable Display|Bahnschrift|Segoe UI|Arial|Verdana|Trebuchet MS|",
  "Inter Variable|Manrope Variable|Onest Variable|Golos Text Variable|Geologica Variable|Inter Tight Variable|Geist Variable|",
  "Wix Madefor Display Variable|Commissioner Variable|Roboto Flex Variable|Montserrat Variable|Rubik Variable|Nunito Variable|",
  "Raleway Variable|Exo 2 Variable|Comfortaa Variable|Jost Variable|Mulish Variable|Sofia Sans Variable|Sofia Sans Extra Condensed Variable|",
  "Open Sans Variable|IBM Plex Sans Variable|Fira Sans|Ubuntu|PT Sans|Oswald Variable|Play|Lora Variable|Playfair Display Variable|",
  "Literata Variable|Source Serif 4 Variable|Merriweather Variable|Noto Serif Variable|EB Garamond Variable|Cormorant Variable|",
  "Spectral|PT Serif|Alice|Prata|Yeseva One|JetBrains Mono Variable|Geist Mono Variable|Fira Code Variable|Martian Mono Variable|",
  "IBM Plex Mono|Source Code Pro Variable|Roboto Mono Variable|Ubuntu Mono|PT Mono|Cascadia Code|Consolas|Unbounded Variable|",
  "Science Gothic Variable|Tektur Variable|Dela Gothic One|Russo One|Days One|Rubik Mono One|Pixelify Sans Variable|Press Start 2P|",
  "Pacifico|Lobster|Caveat Variable|Amatic SC|Neucha|Marck Script"
);
const AXES: &[(&str, Rule)] = &[
  ("surface", Enum(SURFACE)),
  ("font", Font),
  ("font_display", Font),
  ("title_style", Enum("plain|editorial")),
  ("icon_stroke", FloatSet(&[1.5, 1.75, 2.])),
  ("anim_track", Enum("classic|echo|signal|edge|tactile|monolith|fade")),
  ("anim_like", Enum("classic|echo|signal|edge|tactile|monolith|pop")),
  ("anim_nav", Enum("dot|capsule|plate|inset")),
  ("progress_look", Enum("line|wave|groove")),
  ("loading", Enum("color|ring")),
];
const TEMPO_FIELDS: &[(&str, Rule)] = &[
  ("rate", Number(0.5, 2.)),
  ("pitch", Number(-12., 12.)),
  ("linked", Bool),
  ("keep", Bool),
  ("reverb", Number(0., 1.)),
  ("reverbOn", Bool),
];

macro_rules! catalog {
  ($(($key:literal, $group:literal, $label:literal, $rule:expr, $default:expr)),* $(,)?) => {
    pub(crate) const FIELDS: &[Field] = &[$(Field{
      key:$key,group:$group,label:$label,rule:$rule,default_json:$default
    }),*];
  };
}

catalog!(
  ("general.platform","general","Платформа",Enum("soundcloud|yandex|youtube"),r#""soundcloud""#),
  ("general.language","general","Язык приложения",Enum(LANG),r#""ru""#),
  ("general.restore","player","Продолжить с прошлого раза",Enum("none|track|queue"),r#""queue""#),
  ("general.similar_autoplay","player","Продолжать очередь",Bool,"true"),
  ("general.offline_suggest","general","Предлагать офлайн-режим",Bool,"true"),
  ("general.add_position","general","Добавление",Enum("start|end"),r#""start""#),
  ("search.preferred","general","Поиск сначала в",Enum("sc|ym|yt|sp"),r#""sc""#),
  ("library.artists_view","general","Вид артистов",Enum("list|map"),r#""list""#),
  ("stats.recap_music","general","Музыка итогов",Bool,"true"),
  ("notify.releases","general","Новинки исполнителей",Bool,"true"),
  ("appearance.mode","appearance","Тема",Enum("dark|light|system"),r#""dark""#),
  ("appearance.cover_theme","appearance","Под трек",Bool,"true"),
  ("appearance.cover_strength","appearance","Сила цвета обложки",Enum("weak|medium|strong"),r#""strong""#),
  ("appearance.tint","appearance","Подкраска интерфейса",Enum("calm|full|duo"),r#""full""#),
  ("appearance.glass","appearance","Прозрачность окна",Bool,"false"),
  ("appearance.opacity","appearance","Непрозрачность",Int(15,100),"80"),
  ("appearance.preset","appearance","Цветовая тема",Enum("neutral|amoled|crimson|nord|sky|mint|violet|blossom|sakura|terminal|aqua|sunset|slate"),r#""neutral""#),
  ("appearance.animations","appearance","Анимации",Bool,"true"),
  ("appearance.scale_window","appearance","Масштаб в окне",IntSet(&[75,90,100,110,125]),"100"),
  ("appearance.scale_fullscreen","appearance","Масштаб на весь экран",IntSet(&[0,75,90,100,110,125]),"0"),
  ("appearance.window_buttons","appearance","Кнопки окна",Enum("auto|windows|macos"),r#""windows""#),
  ("appearance.show_sources","appearance","Показывать площадки",Bool,"false"),
  ("appearance.font","appearance","Шрифт",Font,r#""Manrope Variable""#),
  ("appearance.font_size","appearance","Размер шрифта",IntSet(&[12,14,16,18,20]),"16"),
  ("appearance.font_weight","appearance","Жирность шрифта",Enum("auto|400|500|600|700"),r#""auto""#),
  ("appearance.corner_radius","appearance","Скругления",Enum("none|soft|rounded|pill"),r#""soft""#),
  ("appearance.style","appearance","Стиль",Style,r#""classic""#),
  ("appearance.surface","appearance","Поверхности",Enum(SURFACE),r#""classic""#),
  ("appearance.font_display","appearance","Шрифт заголовков",Font,r#""Manrope Variable""#),
  ("appearance.title_style","appearance","Оформление заголовков",Enum("plain|editorial"),r#""plain""#),
  ("appearance.icon_stroke","appearance","Толщина иконок",FloatSet(&[1.5,1.75,2.]),"1.75"),
  ("appearance.anim_track","appearance","Смена трека",Enum("classic|echo|signal|edge|tactile|monolith|fade"),r#""classic""#),
  ("appearance.anim_like","appearance","Анимация лайка",Enum("classic|echo|signal|edge|tactile|monolith|pop"),r#""classic""#),
  ("appearance.anim_nav","appearance","Активная вкладка",Enum("dot|capsule|plate|inset"),r#""plate""#),
  ("appearance.progress_look","appearance","Вид прогресса",Enum("line|wave|groove"),r#""line""#),
  ("appearance.loading","appearance","Загрузка трека",Enum("color|ring"),r#""color""#),
  ("appearance.custom_styles","appearance","Свои стили",CustomStyles,"[]"),
  ("appearance.app_icon","appearance","Значок приложения",Enum("glass|flat|bevel|puff|block|echo|well|chrome|carved|light|black|white"),r#""puff""#),
  ("tabs.position","layout","Положение вкладок",Enum("left|top|bottom|right"),r#""left""#),
  ("tabs.style","layout","Вид вкладок",Enum("notch|titlebar|sonar|default|compact|full|round|floating"),r#""titlebar""#),
  ("tabs.expanded","layout","Раскрытая панель вкладок",Bool,"false"),
  ("tabs.float_x","layout","Положение вкладок по горизонтали",Number(0.,1.),"0.045"),
  ("tabs.float_y","layout","Положение вкладок по вертикали",Number(0.,1.),"0.5"),
  ("tabs.adapt","layout","Подстраивать вкладки",Bool,"true"),
  ("tabs.autohide","layout","Скрытие элементов",Bool,"false"),
  ("mini.style","layout","Стиль мини-плеера",Enum("off|full|rounded|hybrid|deck"),r#""hybrid""#),
  ("mini.position","layout","Положение мини-плеера",Enum("top|bottom|bottom_full|floating"),r#""bottom""#),
  ("mini.float_x","layout","Положение мини-плеера по горизонтали",Number(0.,1.),"0.5"),
  ("mini.float_y","layout","Положение мини-плеера по вертикали",Number(0.,1.),"0.86"),
  ("mini.background","layout","Фон мини-плеера",Enum("theme|cover|cover_color"),r#""theme""#),
  ("mini.progress","layout","Прогресс мини-плеера",EnumList("line|background|cover",1,3),r#"["background"]"#),
  ("mini.cover_shape","layout","Обложка мини-плеера",Enum("default|circle"),r#""default""#),
  ("mini.shape","layout","Форма мини-плеера",Enum("default|capsule"),r#""default""#),
  ("mini.shape_round","layout","Скругление плеера",Int(0,100),"100"),
  ("mini.cover_round","layout","Скругление обложки",Int(0,100),"100"),
  ("overlay.mode","layout","Режим оверлея",Enum("off|fullscreen|island|card"),r#""card""#),
  ("overlay.shape","layout","Форма оверлея",Enum("square|rounded"),r#""rounded""#),
  ("overlay.position","layout","Положение оверлея",Enum("tl|tc|tr|ml|mc|mr|bl|bc|br"),r#""tc""#),
  ("overlay.opacity","layout","Непрозрачность оверлея",Int(30,100),"90"),
  ("overlay.scale","layout","Масштаб оверлея",Int(50,200),"100"),
  ("overlay.width","layout","Ширина оверлея",Int(240,600),"340"),
  ("overlay.height","layout","Высота оверлея",Int(44,120),"58"),
  ("player.cover_position","player","Положение обложки",Enum("left|right"),r#""left""#),
  ("player.title_align","player","Заголовок",Enum("left|center|right"),r#""center""#),
  ("player.artist_avatars","player","Фото артистов",Bool,"true"),
  ("player.visualizer","player","Визуализатор",Enum("off|bar|cover|slider"),r#""bar""#),
  ("player.surface_material","player","Материал плеера",Enum("matte|glass"),r#""matte""#),
  ("player.surface_opacity","player","Непрозрачность",IntSet(&[5,10,15,20,25,30,35,40,45,50,55,60,65,70,75,80,85,90,95,100]),"35"),
  ("player.style","player","Вид плеера",Enum("standard|vinyl|large"),r#""standard""#),
  ("player.visualizer_style","player","Стиль визуализатора",Enum("wave|bars"),r#""wave""#),
  ("player.visualizer_full","player","Визуализатор в полном плеере",Bool,"false"),
  ("player.wave_why","player","Почему этот трек",Bool,"false"),
  ("player.slider","player","Вид ползунка",Enum("normal|thin|smooth|wavy|wave_bars"),r#""normal""#),
  ("player.pip_cover","player","Обложка в углу",Bool,"false"),
  ("player.sleep_button","player","Таймер сна",Bool,"false"),
  ("queue.show","player","Показывать очередь",Bool,"true"),
  ("queue.preview","player","Предпросмотр очереди",Bool,"true"),
  ("queue.position","player","Положение очереди",Enum("bottom|left|right"),r#""bottom""#),
  ("queue.view","player","Вид очереди",Enum("normal|extended"),r#""extended""#),
  ("queue.add_following","player","Добавлять следующие",Bool,"true"),
  ("lyrics.reupload_display","lyrics","Названия перезаливов",Bool,"true"),
  ("lyrics.size","lyrics","Размер текста",Enum("S|M|L|XL"),r#""L""#),
  ("lyrics.mode","lyrics","Текст по строкам или словам",Enum("words|lines"),r#""words""#),
  ("lyrics.style","lyrics","Стиль текста",Enum("normal|scale|blur|cinema|shift"),r#""blur""#),
  ("lyrics.animation","lyrics","Анимация текста",Enum("normal|fade|blur|flip3d|bounce|wave|float|drift|zoom|ladder"),r#""normal""#),
  ("lyrics.view","lyrics","Обложка и текст",Enum("both|cover|lyrics"),r#""both""#),
  ("wave.mode","mix","Настроение",Enum("own|fun|calm|sad|hard|night|sleep|popular|focus|fresh"),r#""own""#),
  ("wave.discovery","mix","Незнакомое",Enum("low|medium|high"),r#""medium""#),
  ("wave.track_language","mix","Язык треков",Enum("any|en|ru"),r#""any""#),
  ("wave.genre","mix","Жанр",Enum("any|rap"),r#""any""#),
  ("audio.sc_via_yandex","audio","SoundCloud через Яндекс",Bool,"false"),
  ("audio.normalize","audio","Нормализация громкости",Bool,"false"),
  ("audio.space","audio","Пространство",Int(0,16),"0"),
  ("audio.headphones_on","audio","Коррекция",Bool,"true"),
  ("audio.crossfade","audio","Кроссфейд",Int(0,12),"0"),
  ("audio.gapless","audio","Бесшовное воспроизведение",Bool,"true"),
  ("audio.blend","audio","Сведение",Bool,"false"),
  ("audio.blend_type","audio","Вид сведения",Enum("auto|bass|filter|echo|smooth|drop"),r#""auto""#),
  ("audio.duck_calls","audio","Тише во время звонков",Bool,"true"),
  ("audio.mse","audio","Потоковая загрузка",Bool,"true"),
  ("audio.fallback","audio","Резервный сервис",Bool,"true"),
  ("audio.fallback_order","audio","Порядок резервных сервисов",EnumList("sc|ym|yt",0,3),"[]"),
  ("audio.eq","audio","Эквалайзер",Gains,"[0,0,0,0,0,0,0,0,0,0,0,0]"),
  ("audio.eq_enabled","audio","Включить эквалайзер",Bool,"true"),
  ("audio.eq_presets","audio","Свои пресеты эквалайзера",EqPresets,"[]"),
  ("player.tempo","audio","Скорость и тональность",Tempo,r#"[["rate",1],["pitch",0],["linked",true],["keep",true],["reverb",0.35],["reverbOn",false]]"#),
  ("player.volume","audio","Громкость",Number(0.,1.),"0.8"),
  ("hotkeys.quick","windows","Быстрое окно",QuickKey,r#""Ctrl+KeyK""#),
  ("system.tray","windows","Сворачивать в трей",Bool,"true"),
  ("system.power_saving","windows","Экономия ресурсов",Enum("off|minimized|background"),r#""background""#),
);

pub(crate) fn field(key: &str) -> Option<&'static Field> {
  FIELDS.iter().find(|f| f.key == key)
}

fn one_of(v: &Value, options: &str) -> bool {
  v.as_str().is_some_and(|s| options.split('|').any(|allowed| s == allowed))
}

fn id(v: &str) -> bool {
  v.len() == 6 && v.bytes().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit())
}

fn display_name(name: &str) -> bool {
  // Пользовательские названия пресетов, не имена файлов и не адреса.
  !name.is_empty() && name == name.trim() && name.encode_utf16().count() <= 80
    && !name.chars().any(|c| c.is_control() || matches!(c, '/' | '\\' | ':'))
}

fn pair_values(v: &Value, rules: &[(&str, Rule)]) -> bool {
  let Some(rows) = v.as_array() else { return false };
  if rows.len() != rules.len() { return false }
  let mut seen = HashSet::new();
  rows.iter().all(|r| {
    let Some([name, value]) = r.as_array().map(Vec::as_slice) else { return false };
    let Some(name) = name.as_str() else { return false };
    seen.insert(name) && rules.iter().any(|(k, rule)| k == &name && valid(*rule, value))
  })
}

fn quick_key(v: &str) -> bool {
  if v.is_empty() { return true }
  if v.len() > 56 { return false }
  let Some((mods, code)) = v.rsplit_once('+') else { return false };
  let canonical = ["Ctrl", "Alt", "Shift", "Win"];
  let mut next = 0;
  for m in mods.split('+') {
    let Some(ix) = canonical.iter().position(|k| *k == m) else { return false };
    if ix < next { return false }
    next = ix + 1;
  }
  let short = |prefix: &str, check: fn(u8) -> bool| code.strip_prefix(prefix)
    .is_some_and(|v| v.len() == 1 && check(v.as_bytes()[0]));
  short("Key", |c| c.is_ascii_uppercase()) || short("Digit", |c| c.is_ascii_digit())
    || short("Numpad", |c| c.is_ascii_digit())
    || code.strip_prefix('F').is_some_and(|s| s.parse::<u8>().ok().is_some_and(|n| (1..=24).contains(&n) && n.to_string() == s))
    || "Space|Enter|Tab|Escape|Backspace|Delete|Insert|Home|End|PageUp|PageDown|ArrowLeft|ArrowRight|ArrowUp|ArrowDown|Equal|Minus|Comma|Period|Slash|Backslash|BracketLeft|BracketRight|Semicolon|Quote|Backquote|NumpadAdd|NumpadSubtract|NumpadMultiply|NumpadDivide|NumpadDecimal|NumpadEnter|NumpadEqual|IntlBackslash|IntlRo|IntlYen|Pause|PrintScreen|ContextMenu|CapsLock|NumLock|ScrollLock|AudioVolumeDown|AudioVolumeUp|AudioVolumeMute|MediaPlayPause|MediaTrackNext|MediaTrackPrevious|MediaStop"
      .split('|').any(|s| s == code)
}

fn valid(rule: Rule, v: &Value) -> bool {
  match rule {
    Bool => v.is_boolean(),
    Enum(options) => one_of(v, options),
    Number(min, max) => v.as_f64().is_some_and(|n| n.is_finite() && (min..=max).contains(&n)),
    Int(min, max) => v.as_i64().is_some_and(|n| (min..=max).contains(&n)),
    IntSet(a) => v.as_i64().is_some_and(|n| a.contains(&n)),
    FloatSet(a) => v.as_f64().is_some_and(|n| a.contains(&n)),
    EnumList(options, min, max) => v.as_array().is_some_and(|a| {
      let mut seen = HashSet::new();
      (min..=max).contains(&a.len()) && a.iter().all(|v| one_of(v, options) && seen.insert(v.as_str().unwrap_or_default()))
    }),
    Font => one_of(v,FONTS),
    Style => one_of(v,STYLES) || v.as_str().and_then(|s| s.strip_prefix("custom:")).is_some_and(id),
    Gains => v.as_array().is_some_and(|a| a.len() == 12 && a.iter().all(|g| valid(Number(-12.,12.),g))),
    EqPresets => v.as_array().is_some_and(|a| {
      let mut seen = HashSet::new();
      a.len() <= MAX_EQ_PRESETS && a.iter().all(|row| matches!(row.as_array().map(Vec::as_slice), Some([name,gains])
        if name.as_str().is_some_and(|n| display_name(n) && seen.insert(n)) && valid(Gains,gains)))
    }),
    Tempo => pair_values(v,TEMPO_FIELDS),
    CustomStyles => v.as_array().is_some_and(|a| {
      let mut seen=HashSet::new();
      a.len() <= MAX_CUSTOM_STYLES && a.iter().all(|row| matches!(row.as_array().map(Vec::as_slice), Some([key,name,axes])
        if key.as_str().is_some_and(|s| id(s) && seen.insert(s)) && name.as_str().is_some_and(display_name)
        && pair_values(axes,AXES)))
    }),
    QuickKey => v.as_str().is_some_and(quick_key),
  }
}

// Разбираем старые .sonarprefs по исходным правилам. Эти поля исключены
// из штатных настроек, экспорта и плана применения.
const RETIRED_FIELDS: &[(&str, Rule)] = &[
  ("audio.quality", Enum("low|medium|high|max")),
  ("audio.yt_quality", Enum("normal|high")),
  ("audio.blend_length", IntSet(&[6, 10, 16])),
  ("audio.blend_cut", Int(0, 45)),
  ("audio.blend_timing", Enum("auto|cutLimit|startBefore")),
  ("audio.blend_start_before", Int(1, 45)),
  ("audio.blend_tempo", Int(0, 12)),
  ("audio.blend_key", Bool),
];

pub(crate) fn fixed_preference(key: &str) -> bool {
  matches!(key, "appearance.app_icon" | "appearance.font_weight")
    || RETIRED_FIELDS.iter().any(|(k, _)| *k == key)
}

pub(crate) fn valid_wire(key: &str, value: &Value) -> bool {
  let rule = field(key).map(|f| f.rule)
    .or_else(|| RETIRED_FIELDS.iter().find(|(k, _)| *k == key).map(|(_, rule)| *rule));
  rule.is_some_and(|rule| valid(rule, value))
}

/// Старый выбор должен совпадать и в превью, и при чтении уже применённого файла.
/// Зеркало settings-migrate.ts для значений, допустимых в V2.
pub(crate) fn canonical_wire(key:&str, value:Value)->Value {
  match (key,value.as_str()) {
    ("tabs.style",Some("full" | "round")) => json!("default"),
    ("appearance.window_buttons",Some("auto")) => json!("windows"),
    _ => value,
  }
}

pub(crate) fn parse(raw: &[u8]) -> Result<Pairs, ProfileError> {
  if raw.len() > MAX_BYTES { return Err(ProfileError::TooLarge) }
  if raw.starts_with(b"\xef\xbb\xbf") || std::str::from_utf8(raw).is_err() { return Err(ProfileError::Invalid) }
  let envelope: Value = serde_json::from_slice(raw).map_err(|_| ProfileError::Invalid)?;
  let Some([tag,version,platform,fields]) = envelope.as_array().map(Vec::as_slice) else { return Err(ProfileError::Invalid) };
  if tag.as_str() != Some("sonarprefs") || version.as_u64() != Some(2) { return Err(ProfileError::Invalid) }
  match platform.as_str() {
    Some("windows") => {},
    Some("ios") => return Err(ProfileError::WrongPlatform("ios")),
    Some("android") => return Err(ProfileError::WrongPlatform("android")),
    _ => return Err(ProfileError::Invalid),
  }
  let Some(rows) = fields.as_array().filter(|v| !v.is_empty() && v.len() <= FIELDS.len() + RETIRED_FIELDS.len()) else { return Err(ProfileError::Invalid) };
  let mut pairs=Pairs::new();
  for row in rows {
    let Some([key,value]) = row.as_array().map(Vec::as_slice) else { return Err(ProfileError::Invalid) };
    let Some(key) = key.as_str() else { return Err(ProfileError::Invalid) };
    if !valid_wire(key,value) || pairs.insert(key.to_owned(),canonical_wire(key,value.clone())).is_some() { return Err(ProfileError::Invalid) }
  }
  Ok(pairs)
}

pub(crate) fn encode(values: &Pairs) -> Result<Vec<u8>, ProfileError> {
  let rows: Vec<_> = values.iter().map(|(key,value)| json!([key,value])).collect();
  let raw = serde_json::to_vec(&json!(["sonarprefs",2,"windows",rows])).map_err(|_| ProfileError::Invalid)?;
  parse(&raw)?;
  Ok(raw)
}

pub(crate) fn default_wire(key: &str, language: Option<&str>) -> Option<Value> {
  let f=field(key)?;
  if key == "general.language" && let Some(language) = language.filter(|lang| LANG.split('|').any(|l| *lang == l)) {
    return Some(json!(language))
  }
  serde_json::from_str(f.default_json).ok()
}

fn pairs_from_object(obj: &Value, rules: &[(&str, Rule)], defaults: Option<&Value>, strip_font: bool) -> Value {
  // Преобразуем только известные ключи; legacy SQLite мог хранить частичный объект.
  let get = |key| defaults.and_then(Value::as_array).and_then(|rows| rows.iter().find(|r| r[0] == key)).map(|r| r[1].clone());
  Value::Array(rules.iter().map(|(key, rule)| {
    let mut value=obj.get(*key).cloned().or_else(|| get(*key)).unwrap_or(Value::Null);
    if strip_font && matches!(rule,Font) && !valid(Font,&value) { value=json!("Manrope Variable") }
    json!([key,value])
  }).collect())
}

/// Одна конкретная разрешенная запись из штатного стора → проводное значение, без копирования
/// произвольных полей из старого объекта. Имя локального файла шрифта не попадает в профиль.
pub(crate) fn wire_from_base(key: &str, base: &Value) -> Option<Value> {
  let f=field(key)?;
  if fixed_preference(key) { return default_wire(key,None) }
  match (key,base.as_str()) {
    ("tabs.style" | "appearance.window_buttons",Some(_)) => return valid(f.rule,base).then(||canonical_wire(key,base.clone())),
    ("mini.position",Some("bottom_inset")) => return Some(json!("floating")),
    ("mini.progress",Some(v @ ("line"|"background"|"cover"))) => return Some(json!([v])),
    _ => {},
  }
  let value = match f.rule {
    Font if !valid(Font,base) => return default_wire(key,None),
    Tempo => {
      if !base.is_object() { return None }
      let mut v=base.clone();
      if let Some(rate)=base.get("rate").and_then(Value::as_f64) { v["rate"]=json!((rate.clamp(0.5,2.)*100.).round()/100.); }
      if let Some(pitch)=base.get("pitch").and_then(Value::as_f64) { v["pitch"]=json!((pitch.clamp(-12.,12.)*10.).round()/10.); }
      if let Some(reverb)=base.get("reverb").and_then(Value::as_f64) {
        v["reverb"]=json!(if reverb>0. {reverb.min(1.)} else {0.35});
        if !base.get("reverbOn").is_some_and(Value::is_boolean) { v["reverbOn"]=json!(reverb>0.); }
      }
      let defaults=default_wire(key,None);
      pairs_from_object(&v,TEMPO_FIELDS,defaults.as_ref(),false)
    },
    CustomStyles => Value::Array(base.as_array()?.iter().map(|row| {
      Some(json!([row.get("id")?,row.get("name")?,pairs_from_object(row.get("axes")?,AXES,None,true)]))
    }).collect::<Option<_>>()?),
    EqPresets => Value::Array(base.as_array()?.iter().map(|row| {
      Some(json!([row.get("name")?,row.get("gains")?]))
    }).collect::<Option<_>>()?),
    _ => base.clone(),
  };
  valid(f.rule,&value).then_some(value)
}

fn object_from_pairs(rows: &Value) -> Value {
  let pairs = rows.as_array().into_iter().flatten().filter_map(|p| Some((p[0].as_str()?.to_owned(),p[1].clone())));
  Value::Object(pairs.collect())
}

/// Эффективный payload для стора UI: структура совпадает с текущей настройкой SQLite.
pub(crate) fn native_value(key: &str, wire: &Value) -> Option<Value> {
  let f=field(key)?;
  if !valid(f.rule,wire) { return None }
  Some(match f.rule {
    Tempo => object_from_pairs(wire),
    EqPresets => Value::Array(wire.as_array()?.iter().map(|p| json!({"name":p[0],"gains":p[1]})).collect()),
    CustomStyles => Value::Array(wire.as_array()?.iter().map(|p| json!({"id":p[0],"name":p[1],"axes":object_from_pairs(&p[2])})).collect()),
    _ => wire.clone(),
  })
}

#[derive(Debug,PartialEq)]
pub(crate) struct ImportPlan {
  pub allowed: Pairs,
  pub blocked: Pairs,
}

/// Rust не подтверждает Deep / Test Free: не меняем закрытые параметры через импорт.
/// Сохраняется только безусловно доступная часть, которую человек видит до Apply.
pub(crate) fn plan_import(before: &Pairs, requested: &Pairs) -> Result<ImportPlan,ProfileError> {
  let mut allowed=Pairs::new();
  let mut blocked=Pairs::new();
  for (key,value) in requested {
    if !valid_wire(key,value) { return Err(ProfileError::Invalid) }
    if fixed_preference(key) { continue }
    let old=before.get(key).ok_or(ProfileError::Invalid)?;
    let dj=key=="audio.blend" || key.starts_with("audio.blend_");
    if dj || (key=="audio.space" && value.as_i64().is_some_and(|v|v>2)) {
      if old!=value { blocked.insert(key.clone(),value.clone()); }
      continue
    }
    if key=="player.tempo" {
      let old=object_from_pairs(old);
      let wanted=object_from_pairs(value);
      let safe=Value::Array(TEMPO_FIELDS.iter().map(|(k,_)| {
        let v=if *k=="reverb" || *k=="reverbOn" { &old[*k] } else { &wanted[*k] };
        json!([k,v])
      }).collect());
      if old["reverb"]!=wanted["reverb"] || old["reverbOn"]!=wanted["reverbOn"] {
        blocked.insert("player.tempo.reverb".into(),json!([["reverb",wanted["reverb"]],["reverbOn",wanted["reverbOn"]]]));
      }
      allowed.insert(key.clone(),safe);
    } else {
      allowed.insert(key.clone(),value.clone());
    }
  }
  let mut effective=before.clone();
  effective.extend(allowed.clone());
  validate_effective(&effective)?;
  Ok(ImportPlan { allowed,blocked })
}

pub(crate) fn validate_effective(values: &Pairs) -> Result<(), ProfileError> {
  if let Some(selected) = values.get("appearance.style").and_then(Value::as_str).and_then(|s| s.strip_prefix("custom:")) {
    if !values.get("appearance.custom_styles").and_then(Value::as_array).is_some_and(|a| a.iter().any(|entry| entry[0] == selected)) {
      return Err(ProfileError::Invalid)
    }
  }
  Ok(())
}

#[cfg(test)]
mod tests {
  use super::*;

  fn one(k: &str, v: Value) -> Vec<u8> {
    serde_json::to_vec(&json!(["sonarprefs",2,"windows",[[k,v]]])).unwrap()
  }

  #[test]
  fn old_fixed_windows_fields_decode_but_do_not_create_import_preview_rows() {
    let old: Pairs = Pairs::from([
      ("appearance.app_icon".into(),json!("echo")),
      ("appearance.font_weight".into(),json!("700")),
      ("appearance.mode".into(),json!("light")),
      ("audio.quality".into(),json!("low")),
      ("audio.yt_quality".into(),json!("normal")),
      ("audio.blend_timing".into(),json!("startBefore")),
    ]);
    let bytes=encode(&old).unwrap();
    assert_eq!(parse(&bytes).unwrap(),old);
    let before=Pairs::from([
      ("appearance.app_icon".into(),json!("puff")),
      ("appearance.font_weight".into(),json!("auto")),
      ("appearance.mode".into(),json!("dark"))
    ]);
    let plan=plan_import(&before,&old).unwrap();
    assert_eq!(plan.allowed,Pairs::from([("appearance.mode".into(),json!("light"))]));
    assert!(plan.blocked.is_empty()); // not a Deep restriction
    assert_eq!(wire_from_base("appearance.app_icon",&json!("echo")),Some(json!("puff")));
    assert_eq!(wire_from_base("appearance.font_weight",&json!("700")),Some(json!("auto")));
  }

  #[test]
  fn all_defaults_valid_unique_and_round_trip() {
    let defaults: Pairs = FIELDS.iter().map(|f| (f.key.to_owned(),default_wire(f.key,Some("pl")).unwrap())).collect();
    assert_eq!(defaults.len(),FIELDS.len());
    assert_eq!(defaults["general.language"],json!("pl"));
    assert_eq!(parse(&encode(&defaults).unwrap()).unwrap(),defaults);
    validate_effective(&defaults).unwrap();
    assert!(FIELDS.len() > 100);
  }

  #[test]
  fn imported_legacy_aliases_match_the_visible_windows_preferences() {
    for (key,old,new) in [("appearance.window_buttons","auto","windows"),("tabs.style","full","default"),
      ("tabs.style","round","default")] {
      let parsed=parse(&one(key,json!(old))).unwrap();
      assert_eq!(parsed[key],json!(new));
      assert_eq!(wire_from_base(key,&json!(old)),Some(parsed[key].clone()));
    }
  }

  #[test]
  fn rejects_bom_foreign_versions_bad_sizes_and_duplicates() {
    let valid=one("appearance.mode",json!("light"));
    let mut bom=b"\xef\xbb\xbf".to_vec();
    bom.extend(&valid);
    assert_eq!(parse(&bom),Err(ProfileError::Invalid));
    let mut sized=valid.clone();
    sized.resize(MAX_BYTES,b' ');
    assert!(parse(&sized).is_ok());
    sized.push(b' ');
    assert_eq!(parse(&sized),Err(ProfileError::TooLarge));
    assert_eq!(parse(br#"["sonarprefs",2,"ios",[["appearance.mode","light"]]]"#),Err(ProfileError::WrongPlatform("ios")));
    assert_eq!(parse(br#"["sonarprefs",2,"android",[["appearance.mode","light"]]]"#),Err(ProfileError::WrongPlatform("android")));
    for bad in [br#"["sonarprefs",1,"windows",[]]"#.as_slice(),
      br#"["sonarprefs",2,"windows",[["appearance.mode","light"],["appearance.mode","light"]]]"#,
      br#"["sonarprefs",2,"windows",[["appearance.mode","light"],["appearance.\u006dode","dark"]]]"#,
      br#"["sonarprefs",2,"windows",[["appearance.mode","light"],["unknown.key",false]]]"#,
      br#"["sonarprefs",2,"windows",[["player.tempo",[["rate",1],["pitch",0],["linked",true],["keep",true],["reverb",0.35],["\u0072everb",0.4]]]]]"#,
      br#"["sonarprefs",2,"windows",{"appearance.mode":"dark"}]"#,
      br#"["sonarprefs",2,"windows",[]]"#] {
      assert_eq!(parse(bad),Err(ProfileError::Invalid));
    }
  }

  #[test]
  fn boot_splash_sound_is_not_part_of_the_account_profile() {
    assert!(field("audio.splash_sound").is_none());
    assert_eq!(parse(&one("audio.splash_sound",json!(true))),Err(ProfileError::Invalid));
  }

  #[test]
  fn strict_values_and_credential_or_local_resource_exclusions() {
    for k in ["obs.token","system.autostart","sync.server","storage.music_folders","audio.output_device","overlay.monitor","remote.enabled","hotkeys.map","profile.avatar","player.queue_extra","privacy.likes"] {
      assert_eq!(parse(&one(k,json!("do-not-expose"))),Err(ProfileError::Invalid));
    }
    for (k,v) in [("appearance.font",json!("custom:Fool.ttf")),("player.volume",json!(1.1)),
      ("appearance.mode",json!(true)),("player.style",json!("list")),("audio.blend_length",json!(12)),
      ("mini.progress",json!(["line","line"])),("appearance.scale_window",json!(0)),
      ("audio.eq",json!([1,2])),("audio.eq_presets",json!([["file:///folder",vec![0;12]]])),
      ("player.tempo",json!({"rate":1})),("hotkeys.quick",json!("Win+Ctrl+KeyQ"))] {
      assert_eq!(parse(&one(k,v)),Err(ProfileError::Invalid));
    }
  }

  #[test]
  fn rejects_changes_to_unverifiable_deep_settings_but_preserves_free_tempo() {
    let defaults: Pairs=FIELDS.iter().map(|f| (f.key.to_owned(),default_wire(f.key,None).unwrap())).collect();
    let tempo=wire_from_base("player.tempo",&json!({"rate":1.15,"pitch":-1.0,"linked":false,"keep":true,"reverb":0.65,"reverbOn":true})).unwrap();
    let set=Pairs::from([("audio.blend".into(),json!(true)),("audio.blend_type".into(),json!("filter")),
      ("audio.space".into(),json!(8)),("player.tempo".into(),tempo),("appearance.mode".into(),json!("light"))]);
    let plan=plan_import(&defaults,&set).unwrap();
    assert_eq!(plan.blocked.len(),4);
    assert_eq!(plan.allowed["appearance.mode"],"light");
    let safe=native_value("player.tempo",&plan.allowed["player.tempo"]).unwrap();
    assert_eq!(safe["rate"],json!(1.15));
    assert_eq!(safe["reverb"],json!(0.35));
    assert_eq!(safe["reverbOn"],json!(false));
    assert!(plan_import(&defaults,&Pairs::from([("audio.space".into(),json!(2))])).unwrap().blocked.is_empty());
    assert!(plan_import(&defaults,&Pairs::from([("audio.blend".into(),json!(false))])).unwrap().allowed.is_empty());
  }

  #[test]
  fn preserve_nested_safe_preferences_without_objects_or_file_labels() {
    let axes: serde_json::Map<String,Value> = AXES.iter().map(|(k,_)| (k.to_string(),default_wire(&format!("appearance.{k}"),None).unwrap())).collect();
    let mut axes=Value::Object(axes);
    axes["font"]=json!("custom:PRIVATE_FILE.ttf");
    let styles=json!([{"id":"abc123","name":"Мой стиль","axes":axes,"path":"NO"}]);
    let v=wire_from_base("appearance.custom_styles",&styles).unwrap();
    let mut p=Pairs::new();
    p.insert("appearance.custom_styles".into(),v.clone());
    p.insert("appearance.style".into(),json!("custom:abc123"));
    assert!(validate_effective(&p).is_ok());
    let out=String::from_utf8(encode(&p).unwrap()).unwrap();
    assert!(!out.contains("PRIVATE") && !out.contains('{') && !out.contains("NO"));
    assert_eq!(native_value("appearance.custom_styles",&v).unwrap()[0]["axes"]["font"],json!("Manrope Variable"));
    assert_eq!(wire_from_base("appearance.font",&json!("custom:private.ttf")),Some(json!("Manrope Variable")));
    let tempo=wire_from_base("player.tempo",&json!({"rate":1.15,"pitch":-1.0})).unwrap();
    assert_eq!(native_value("player.tempo",&tempo).unwrap()["linked"],json!(true));
  }
}
