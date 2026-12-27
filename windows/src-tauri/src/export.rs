//! Экспорт плейлиста в файл (NEXT_PROMPT, этап 8): интерфейс сам собирает текст файла
//! (`src/lib/export.ts` — M3U8, CSV или JSON), а здесь — только окно «Сохранить как» и запись.
//! Окно открывает Rust, а не JS: у интерфейса нет права писать файлы куда угодно, он
//! передаёт готовый текст, а путь выбирает сам пользователь в системном окне.
//! Так же сохраняются карточки итогов (этап 11): PNG рисует canvas, сюда приходит base64.
//! И обложки / аватары (`save_cover`, 2026-11-29): картинку с сервиса качает Rust (через сторож офлайна), формат —
//! по первым байтам, дальше то же окно «Сохранить как».

use base64::Engine;
use std::io::Write;
use std::path::{Path, PathBuf};
use tauri_plugin_dialog::DialogExt;

/// Имя файла длиннее — обрезаем (Windows держит 255 символов на имя, оставляем запас на расширение).
const MAX_NAME_CHARS: usize = 100;
/// Заголовок окна сохранения приходит из интерфейса — не даём прислать что угодно.
const MAX_TITLE_CHARS: usize = 200;
/// Больше этого текста плейлист не бывает (десятки тысяч треков в JSON — единицы МБ).
const MAX_CONTENTS_BYTES: usize = 64 * 1024 * 1024;
/// Карточка итогов 1080×1350 в PNG — сотни КБ; больше — точно не наша картинка.
const MAX_IMAGE_BYTES: usize = 16 * 1024 * 1024;
/// Первые байты любого PNG.
const PNG_MAGIC: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
/// Имя, если от названия плейлиста ничего не осталось.
const FALLBACK_NAME: &str = "Sonar";
/// Знаки, которых не бывает в именах файлов Windows (и `/` на macOS).
const FORBIDDEN: [char; 9] = ['<', '>', ':', '"', '/', '\\', '|', '?', '*'];
/// Имена устройств Windows: файл «CON.m3u8» не создать.
const RESERVED: [&str; 22] = [
  "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1",
  "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
];

/// Формат файла экспорта.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Format {
  SettingsProfile,
  M3u8,
  Csv,
  Json,
  /// Картинка карточки итогов — только через `save_image`, в `parse` её нет.
  Png,
  /// Обложка или аватар с сервиса — только через `save_cover`.
  Jpeg,
  Webp,
}

impl Format {
  /// Формат экспорта плейлиста по имени из интерфейса.
  pub fn parse(s: &str) -> Option<Self> {
    match s {
      "m3u8" => Some(Self::M3u8),
      "csv" => Some(Self::Csv),
      "json" => Some(Self::Json),
      _ => None,
    }
  }

  pub fn ext(self) -> &'static str {
    match self {
      Self::SettingsProfile => "sonarprefs",
      Self::M3u8 => "m3u8",
      Self::Csv => "csv",
      Self::Json => "json",
      Self::Png => "png",
      Self::Jpeg => "jpg",
      Self::Webp => "webp",
    }
  }

  /// Подпись фильтра в окне сохранения — название формата, его не переводят.
  fn label(self) -> &'static str {
    match self {
      Self::SettingsProfile => "Sonar",
      Self::M3u8 => "M3U8",
      Self::Csv => "CSV",
      Self::Json => "JSON",
      Self::Png => "PNG",
      Self::Jpeg => "JPEG",
      Self::Webp => "WebP",
    }
  }
}

/// Название плейлиста → безопасное имя файла без расширения (на ПК — только здесь; на iPhone то же
/// правило — `PlaylistExport.safeFileName`): запрещённые знаки и управляющие символы — пробел,
/// пробелы схлопываются, точки и пробелы по краям убираются, длина — до `MAX_NAME_CHARS`,
/// имя устройства Windows получает `_` в начале, пустое — `Sonar`.
pub fn sanitize_file_name(name: &str) -> String {
  let replaced: String = name
    .chars()
    .map(|c| if c.is_control() || FORBIDDEN.contains(&c) { ' ' } else { c })
    .collect();
  let collapsed = replaced.split_whitespace().collect::<Vec<_>>().join(" ");
  let cut: String = collapsed.chars().take(MAX_NAME_CHARS).collect();
  let trimmed = cut.trim_matches(|c: char| c == '.' || c.is_whitespace());
  if trimmed.is_empty() {
    return FALLBACK_NAME.to_string();
  }
  let stem = trimmed.split('.').next().unwrap_or(trimmed).trim();
  if RESERVED.iter().any(|r| r.eq_ignore_ascii_case(stem)) {
    return format!("_{trimmed}");
  }
  trimmed.to_string()
}

/// Окно сохранения на некоторых системах отдаёт путь без нужного расширения — дописываем.
/// Второе значение — `true`, если расширение дописано: такого пути пользователь в окне не подтверждал.
fn with_extension(path: PathBuf, format: Format) -> (PathBuf, bool) {
  // «cover.jpeg» у JPEG — тоже правильное расширение, второе не дописываем
  let has_ext = path
    .extension()
    .and_then(|e| e.to_str())
    .is_some_and(|e| e.eq_ignore_ascii_case(format.ext()) || (format == Format::Jpeg && e.eq_ignore_ascii_case("jpeg")));
  if has_ext {
    return (path, false);
  }
  let mut name = path.file_name().map(|n| n.to_os_string()).unwrap_or_default();
  name.push(".");
  name.push(format.ext());
  (path.with_file_name(name), true)
}

/// Записать файл. `replace` — путь подтверждён в окне сохранения (оно само спросило про замену);
/// иначе (расширение дописали мы) чужой файл с тем же именем не трогаем: ошибка `AlreadyExists`.
fn write_export(path: &Path, contents: &[u8], replace: bool) -> std::io::Result<()> {
  let mut options = std::fs::OpenOptions::new();
  options.write(true);
  if replace {
    options.create(true).truncate(true);
  } else {
    options.create_new(true);
  }
  let mut file = options.open(path)?;
  file.write_all(contents)?;
  file.flush()
}

/// Для истории проверяем байты повторным чтением того же открытого файла.
/// При ошибке данные файла и его полный путь не отправляются в интерфейс.
fn write_listening(path: &Path, bytes: &[u8], replace: bool) -> std::io::Result<()> {
  use std::io::{Read, Seek};
  let mut file = std::fs::OpenOptions::new().read(true).write(true)
    .create(replace).truncate(replace).create_new(!replace).open(path)?;
  file.write_all(bytes)?;
  file.flush()?;
  file.rewind()?;
  let mut readback = Vec::with_capacity(bytes.len());
  file.take(bytes.len() as u64 + 1).read_to_end(&mut readback)?;
  if readback != bytes || serde_json::from_slice::<serde_json::Value>(&readback).is_err() {
    return Err(std::io::ErrorKind::InvalidData.into());
  }
  Ok(())
}

#[tauri::command]
pub async fn save_listening_export(
  window: tauri::WebviewWindow, title: String, contents: String, scope_token: String,
) -> Result<Option<String>, String> {
  crate::import_link::check_scope(&scope_token)?;
  if contents.len() > MAX_CONTENTS_BYTES {
    return Err("Не удалось сохранить файл".into());
  }
  let data: serde_json::Value = serde_json::from_str(&contents).map_err(|_| "Не удалось сохранить файл")?;
  if data["schema"] != "sonar.listening.v1" || !data["rows"].is_array() {
    return Err("Не удалось сохранить файл".into());
  }
  drop(data);
  let Some((path, ext_added)) = choose_export(window, "Sonar", Format::Json, &title).await? else { return Ok(None) };
  tokio::task::spawn_blocking(move || {
    crate::settings_profile::PROFILE_REVIEWS.with_expected_owner(&scope_token, |_| {
      let result = write_listening(&path, contents.as_bytes(), !ext_added);
      Ok(export_result(&path, result))
    }).map_err(|_| "Сессия сменилась — повтори".to_owned())?
  }).await.map_err(|_| "Не удалось сохранить файл".to_owned())?
}

/// Спросить, куда сохранить, и записать готовый текст. `None` — пользователь закрыл окно,
/// иначе — имя сохранённого файла (для всплывашки «Сохранено»).
#[tauri::command]
pub async fn export_playlist(
  window: tauri::WebviewWindow,
  name: String,
  format: String,
  title: String,
  contents: String,
) -> Result<Option<String>, String> {
  let format = Format::parse(&format).ok_or("Неизвестный формат экспорта")?;
  if contents.len() > MAX_CONTENTS_BYTES {
    return Err("Плейлист слишком большой для экспорта".into());
  }
  save_with_dialog(window, &name, format, &title, contents.into_bytes()).await
}

/// Карточка итогов картинкой: интерфейс рисует PNG на canvas и шлёт base64, здесь — проверка,
/// окно «Сохранить как» и запись. Ответ — как у `export_playlist`.
#[tauri::command]
pub async fn save_image(
  window: tauri::WebviewWindow,
  name: String,
  title: String,
  png_base64: String,
) -> Result<Option<String>, String> {
  let bytes = decode_png(&png_base64)?;
  save_with_dialog(window, &name, Format::Png, &title, bytes).await
}

/// base64 → байты PNG: не больше `MAX_IMAGE_BYTES` и с подписью PNG в начале.
fn decode_png(b64: &str) -> Result<Vec<u8>, String> {
  // base64 длиннее данных на треть — режем до декодирования
  if b64.len() > MAX_IMAGE_BYTES / 3 * 4 + 4 {
    return Err("Картинка слишком большая".into());
  }
  let bytes = base64::engine::general_purpose::STANDARD.decode(b64.trim()).map_err(|_| "Картинка повреждена")?;
  if !bytes.starts_with(&PNG_MAGIC) {
    return Err("Картинка повреждена".into());
  }
  Ok(bytes)
}

/// Ссылок на обложку больше не пробуем (крупная → исходная → запасная).
const MAX_COVER_URLS: usize = 4;
/// Обложка оригинального размера у SoundCloud — до нескольких МБ; больше — не картинка обложки.
const MAX_COVER_BYTES: usize = 25 * 1024 * 1024;
const COVER_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);

/// Формат картинки по первым байтам: JPEG, PNG, WebP; остальное (HTML с ошибкой, SVG) — не сохраняем.
pub fn image_format(bytes: &[u8]) -> Option<Format> {
  if bytes.starts_with(&[0xFF, 0xD8, 0xFF]) {
    Some(Format::Jpeg)
  } else if bytes.starts_with(&PNG_MAGIC) {
    Some(Format::Png)
  } else if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
    Some(Format::Webp)
  } else {
    None
  }
}

/// Какие ссылки пробовать: только https, не длиннее 2048, без повторов, не больше `MAX_COVER_URLS`.
pub fn cover_urls(urls: &[String]) -> Vec<String> {
  let mut out: Vec<String> = Vec::new();
  for u in urls {
    let u = u.trim();
    if u.len() <= 2048 && u.starts_with("https://") && !out.iter().any(|x| x == u) {
      out.push(u.to_string());
    }
    if out.len() >= MAX_COVER_URLS {
      break;
    }
  }
  out
}

/// Обложка трека / плейлиста / альбома или аватар исполнителя — в файл. `urls` — по порядку (сначала крупная копия,
/// потом исходная ссылка), первая, что ответила картинкой, и сохраняется. `None` — окно закрыли.
#[tauri::command]
pub async fn save_cover(
  window: tauri::WebviewWindow,
  core: tauri::State<'_, std::sync::Arc<crate::services::Core>>,
  urls: Vec<String>,
  name: String,
  title: String,
) -> Result<Option<String>, String> {
  crate::offline::guard()?;
  let list = cover_urls(&urls);
  if list.is_empty() {
    return Err("У этого нет картинки".into());
  }
  let http = core.http().clone();
  let mut found: Option<(Vec<u8>, Format)> = None;
  for url in &list {
    let Ok(resp) = http.get(url).timeout(COVER_TIMEOUT).send().await else { continue };
    if !resp.status().is_success() || resp.content_length().is_some_and(|n| n as usize > MAX_COVER_BYTES) {
      continue;
    }
    // по кускам: без Content-Length (chunked) больше предела в память не берём
    let mut resp = resp;
    let mut body: Vec<u8> = Vec::new();
    let mut too_big = false;
    loop {
      match resp.chunk().await {
        Ok(Some(chunk)) => {
          if body.len() + chunk.len() > MAX_COVER_BYTES {
            too_big = true;
            break;
          }
          body.extend_from_slice(&chunk);
        }
        Ok(None) => break,
        Err(_) => {
          too_big = true;
          break;
        }
      }
    }
    if too_big {
      continue;
    }
    if let Some(format) = image_format(&body) {
      found = Some((body, format));
      break;
    }
  }
  // ссылки в журнал не пишем: в них бывают подписи доступа
  let Some((bytes, format)) = found else {
    log::warn!("обложка: ни одна из {} ссылок не ответила картинкой", list.len());
    return Err("Не удалось скачать картинку".into());
  };
  save_with_dialog(window, &name, format, &title, bytes).await
}

/// Окно сохранения с именем `name.<ext>` и запись `bytes` по выбранному пути.
pub(crate) async fn save_with_dialog(
  window: tauri::WebviewWindow,
  name: &str,
  format: Format,
  title: &str,
  bytes: Vec<u8>,
) -> Result<Option<String>, String> {
  let Some((path, ext_added)) = choose_export(window, name, format, title).await? else { return Ok(None) };
  let target = path.clone();
  let written = tokio::task::spawn_blocking(move || write_export(&target, &bytes, !ext_added))
    .await
    .map_err(|_| "Не удалось сохранить файл")?;
  export_result(&path, written)
}

async fn choose_export(window: tauri::WebviewWindow, name: &str, format: Format, title: &str)
  -> Result<Option<(PathBuf, bool)>, String> {
  let title: String = title.chars().take(MAX_TITLE_CHARS).collect();
  let file_name = format!("{}.{}", sanitize_file_name(name), format.ext());

  let (tx, rx) = tokio::sync::oneshot::channel();
  window
    .dialog()
    .file()
    .set_parent(&window)
    .set_title(title)
    .set_file_name(file_name)
    .add_filter(format.label(), &[format.ext()])
    .save_file(move |picked| {
      let _ = tx.send(picked);
    });
  let Some(picked) = rx.await.map_err(|_| "Окно сохранения закрылось")? else {
    return Ok(None);
  };
  let path = picked.into_path().map_err(|_| "Не удалось сохранить файл")?;
  let (path, ext_added) = with_extension(path, format);
  Ok(Some((path, ext_added)))
}

fn export_result(path: &Path, written: std::io::Result<()>) -> Result<Option<String>, String> {
  match written {
    Ok(()) => Ok(path.file_name().map(|n| n.to_string_lossy().into_owned())),
    Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => Err("Файл с таким именем уже есть".into()),
    Err(e) => {
      // путь в журнал не пишем: в нём имя пользователя системы
      log::warn!("сохранение файла: запись не удалась ({:?})", e.kind());
      Err("Не удалось сохранить файл".into())
    }
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn format_parses_only_known_names() {
    assert_eq!(Format::parse("m3u8"), Some(Format::M3u8));
    assert_eq!(Format::parse("csv"), Some(Format::Csv));
    assert_eq!(Format::parse("json"), Some(Format::Json));
    assert_eq!(Format::parse("exe"), None);
    assert_eq!(Format::parse("CSV"), None);
    assert_eq!(Format::parse("png"), None); // картинка — только через save_image
    assert_eq!(Format::parse(""), None);
  }

  #[test]
  fn image_format_by_magic_bytes() {
    assert_eq!(image_format(&[0xFF, 0xD8, 0xFF, 0xE0, 0, 0]), Some(Format::Jpeg));
    assert_eq!(image_format(&PNG_MAGIC), Some(Format::Png));
    assert_eq!(image_format(b"RIFF\x10\0\0\0WEBPVP8 "), Some(Format::Webp));
    assert_eq!(image_format(b"<html>404</html>"), None);
    assert_eq!(image_format(b"RIFF\x10\0\0\0WAVE"), None);
    assert_eq!(image_format(&[]), None);
    assert_eq!(Format::Jpeg.ext(), "jpg");
    assert_eq!(Format::parse("jpg"), None); // обложка — только через save_cover
  }

  #[test]
  fn cover_urls_only_https_without_repeats() {
    let urls = |v: &[&str]| v.iter().map(|s| s.to_string()).collect::<Vec<_>>();
    assert_eq!(
      cover_urls(&urls(&["https://a/x.jpg", "http://a/x.jpg", "https://a/x.jpg", " https://b/y.png ", "file:///c"])),
      urls(&["https://a/x.jpg", "https://b/y.png"])
    );
    let many: Vec<String> = (0..10).map(|i| format!("https://a/{i}.jpg")).collect();
    assert_eq!(cover_urls(&many).len(), MAX_COVER_URLS);
    assert!(cover_urls(&[format!("https://a/{}", "x".repeat(3000))]).is_empty());
  }

  #[test]
  fn sanitize_keeps_ordinary_and_unicode_names() {
    assert_eq!(sanitize_file_name("Мой плейлист"), "Мой плейлист");
    assert_eq!(sanitize_file_name("Café ☕ 2024"), "Café ☕ 2024");
    assert_eq!(sanitize_file_name("日本の歌"), "日本の歌");
  }

  #[test]
  fn sanitize_replaces_forbidden_and_control_chars() {
    assert_eq!(sanitize_file_name("AC/DC: Best?"), "AC DC Best");
    assert_eq!(sanitize_file_name(r#"a<b>c"d\e|f*g"#), "a b c d e f g");
    assert_eq!(sanitize_file_name("line\nbreak\ttab\u{0}nul"), "line break tab nul");
  }

  #[test]
  fn sanitize_trims_dots_and_spaces() {
    assert_eq!(sanitize_file_name("  ..hidden.. "), "hidden");
    assert_eq!(sanitize_file_name("end."), "end");
  }

  #[test]
  fn sanitize_falls_back_when_empty() {
    assert_eq!(sanitize_file_name(""), "Sonar");
    assert_eq!(sanitize_file_name("???"), "Sonar");
    assert_eq!(sanitize_file_name(" . . "), "Sonar");
  }

  #[test]
  fn sanitize_guards_windows_device_names() {
    assert_eq!(sanitize_file_name("CON"), "_CON");
    assert_eq!(sanitize_file_name("nul"), "_nul");
    assert_eq!(sanitize_file_name("com1.backup"), "_com1.backup");
    assert_eq!(sanitize_file_name("Console"), "Console");
  }

  #[test]
  fn sanitize_limits_length_by_chars() {
    let long = "я".repeat(300);
    let out = sanitize_file_name(&long);
    assert_eq!(out.chars().count(), MAX_NAME_CHARS);
  }

  #[test]
  fn extension_is_added_only_when_missing() {
    let base = PathBuf::from("dir").join("list");
    assert_eq!(with_extension(base.clone(), Format::Csv), (PathBuf::from("dir").join("list.csv"), true));
    let done = PathBuf::from("dir").join("list.CSV");
    assert_eq!(with_extension(done.clone(), Format::Csv), (done, false));
    let other = PathBuf::from("dir").join("list.txt");
    assert_eq!(with_extension(other, Format::Json), (PathBuf::from("dir").join("list.txt.json"), true));
  }

  /// Своя пустая папка во временной — тесты не мешают друг другу.
  fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("sonar-export-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
  }

  #[test]
  fn profile_v2_writes_the_complete_catalog_and_keeps_an_unconfirmed_file() {
    use crate::settings_profile_v2_codec::{default_wire, encode, parse, Pairs, FIELDS};

    let dir = temp_dir("profile-v2");
    let (path, added) = with_extension(dir.join("Настройки Сонар (2)"), Format::SettingsProfile);
    assert!(added && path.ends_with("Настройки Сонар (2).sonarprefs"));
    let mut fields: Pairs = FIELDS.iter().map(|f| (f.key.to_owned(), default_wire(f.key, Some("uk")).unwrap())).collect();
    let raw = encode(&fields).unwrap();
    write_export(&path, &raw, !added).unwrap();
    assert_eq!(parse(&std::fs::read(&path).unwrap()).unwrap(), fields);
    fields.insert("lyrics.size".into(), serde_json::json!("XL"));
    let changed = encode(&fields).unwrap();
    assert_ne!(raw, changed);
    assert_eq!(write_export(&path, &changed, false).unwrap_err().kind(), std::io::ErrorKind::AlreadyExists);
    assert_eq!(std::fs::read(&path).unwrap(), raw);
    write_export(&path, &changed, true).unwrap();
    assert_eq!(parse(&std::fs::read(&path).unwrap()).unwrap(), fields);
    std::fs::remove_dir_all(&dir).unwrap();
  }

  #[test]
  fn write_replaces_only_a_confirmed_path() {
    let dir = temp_dir("replace");
    let path = dir.join("list.csv");
    std::fs::write(&path, "old old old").unwrap();
    write_export(&path, b"new", true).unwrap();
    assert_eq!(std::fs::read(&path).unwrap(), b"new");
    std::fs::remove_dir_all(&dir).unwrap();
  }

  #[test]
  fn write_keeps_existing_file_when_extension_was_added() {
    let dir = temp_dir("keep");
    let path = dir.join("notes.txt.csv");
    std::fs::write(&path, "someone else").unwrap();
    let err = write_export(&path, b"new", false).unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::AlreadyExists);
    assert_eq!(std::fs::read(&path).unwrap(), b"someone else");
    let fresh = dir.join("fresh.csv");
    write_export(&fresh, b"new", false).unwrap();
    assert_eq!(std::fs::read(&fresh).unwrap(), b"new");
    std::fs::remove_dir_all(&dir).unwrap();
  }

  #[test]
  fn listening_export_round_trip_and_no_implicit_replace() {
    let dir = temp_dir("listening");
    let path = dir.join("Sonar.json");
    let valid = r#"{"schema":"sonar.listening.v1","rows":[{"title":"Новая строка 🎵","listened_ms":30000}]}"#;
    write_listening(&path, valid.as_bytes(), false).unwrap();
    assert_eq!(write_listening(&path, b"{}", false).unwrap_err().kind(), std::io::ErrorKind::AlreadyExists);
    assert_eq!(std::fs::read_to_string(&path).unwrap(), valid);
    write_listening(&path, b"{}", true).unwrap();
    assert_eq!(std::fs::read_to_string(&path).unwrap(), "{}");
    assert_eq!(write_listening(&path, b"{", true).unwrap_err().kind(), std::io::ErrorKind::InvalidData);
    std::fs::remove_dir_all(&dir).unwrap();
  }

  #[test]
  fn png_is_checked_before_saving() {
    let png = [PNG_MAGIC.as_slice(), b"rest"].concat();
    let b64 = base64::engine::general_purpose::STANDARD.encode(&png);
    assert_eq!(decode_png(&b64).unwrap(), png);
    assert_eq!(with_extension(PathBuf::from("card"), Format::Png), (PathBuf::from("card.png"), true));
    let text = base64::engine::general_purpose::STANDARD.encode(b"not a picture");
    assert!(decode_png(&text).is_err());
    assert!(decode_png("@@@").is_err());
    assert_eq!(decode_png(&"A".repeat(MAX_IMAGE_BYTES * 2)), Err("Картинка слишком большая".into()));
  }
}
