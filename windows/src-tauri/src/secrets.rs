//! Токены сервисов — в Диспетчере учётных данных Windows или Связке ключей macOS через keyring.
//! Запись: служба `com.folzy.sonar`, имя `soundcloud` / `yandex` / …, значение — JSON ключей.
//!
//! У одной записи Диспетчера предел — 2560 байт (UTF-16), а cookie YouTube Music длиннее. Большой JSON
//! режется на части ≤ `PART_UNITS` UTF-16-символов: `<name>#1`, `<name>#2`…, а в `<name>` — заголовок
//! с числом частей. Короткие секреты, как и раньше, лежат одной записью — старые входы читаются как были.

use anyhow::Result;
use serde::{de::DeserializeOwned, Serialize};

const SERVICE: &str = "com.folzy.sonar";
/// Часть ≤ 1200 UTF-16-символов = ≤ 2400 байт — с запасом до предела 2560.
const PART_UNITS: usize = 1200;
/// Заголовок разбитой записи: `sonar-parts:<N>` (JSON с такого не начинается).
const HEADER: &str = "sonar-parts:";

/// Где лежат записи: keyring в приложении, словарь в тестах.
trait Vault {
  /// `Ok(None)` — записи нет; `Err` — Диспетчер учётных данных не отдал (текст без значения секрета).
  fn try_get(&self, name: &str) -> Result<Option<String>, String>;
  /// Как раньше: сбой читается как «нет записи», но попадает в журнал.
  fn get(&self, name: &str) -> Option<String> {
    match self.try_get(name) {
      Ok(v) => v,
      // сбой Диспетчера учётных данных, а не «записи нет» — в журнал: так выглядел вылет из аккаунта на ПК
      Err(e) => {
        log::warn!("keyring: не прочитал {name}: {e}");
        None
      }
    }
  }
  fn set(&self, name: &str, value: &str) -> Result<()>;
  fn remove(&self, name: &str) -> Result<()>;
}

struct Keyring;

impl Vault for Keyring {
  fn try_get(&self, name: &str) -> Result<Option<String>, String> {
    classify(name, keyring::Entry::new(SERVICE, name).and_then(|e| e.get_password()))
  }
  fn set(&self, name: &str, value: &str) -> Result<()> {
    keyring::Entry::new(SERVICE, name)?.set_password(value)?;
    Ok(())
  }
  fn remove(&self, name: &str) -> Result<()> {
    match keyring::Entry::new(SERVICE, name)?.delete_credential() {
      Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
      Err(e) => Err(e.into()),
    }
  }
}

/// Итог чтения keyring. Временными (`Err`, стоит повторить) считаем только сбой платформы и закрытое хранилище;
/// остальное (кривая кодировка, лишние записи, плохие атрибуты) от повтора не пройдёт — это «записи нет» с записью
/// в журнал (без значения секрета и без текста ошибки: он может нести данные записи).
fn classify(name: &str, res: Result<String, keyring::Error>) -> Result<Option<String>, String> {
  match res {
    Ok(v) => Ok(Some(v)),
    Err(keyring::Error::NoEntry) => Ok(None),
    Err(e @ (keyring::Error::PlatformFailure(_) | keyring::Error::NoStorageAccess(_))) => Err(e.to_string()),
    Err(e) => {
      let kind = match e {
        keyring::Error::BadEncoding(_) => "не UTF-8",
        keyring::Error::TooLong(..) => "атрибут длиннее предела",
        keyring::Error::Invalid(..) => "неверный атрибут",
        keyring::Error::Ambiguous(_) => "несколько записей",
        _ => "прочее",
      };
      log::warn!("keyring: запись {name} не читается ({kind}) — считаю, что её нет");
      Ok(None)
    }
  }
}

pub fn load<T: DeserializeOwned>(name: &str) -> Option<T> {
  serde_json::from_str(&read(&Keyring, name)?).ok()
}

/// Как [`load`], но «не прочитал» (сбой keyring) отличает от «записи нет»: `Err` — сбой, `Ok(None)` — записи нет
/// или она битая. Для решений вроде «сессия кончилась», где сбой чтения нельзя принимать за отсутствие.
pub fn load_checked<T: DeserializeOwned>(name: &str) -> Result<Option<T>, String> {
  Ok(read_checked(&Keyring, name)?.and_then(|s| serde_json::from_str(&s).ok()))
}

/// Запись есть, даже если сейчас не читается: `false` — только когда её точно нет (или она битая и уже не прочитается).
pub fn stored(name: &str) -> bool {
  !matches!(load_checked::<serde_json::Value>(name), Ok(None))
}

pub fn save<T: Serialize>(name: &str, value: &T) -> Result<()> {
  write(&Keyring, name, &serde_json::to_string(value)?)
}

pub fn delete(name: &str) -> Result<()> {
  erase(&Keyring, name)
}

fn part_name(name: &str, i: usize) -> String {
  format!("{name}#{i}")
}

fn parts_in(head: &str) -> Option<usize> {
  head.strip_prefix(HEADER)?.parse().ok()
}

/// Разрезать строку на части не длиннее `max` UTF-16-символов, не разрывая символ.
fn split_utf16(text: &str, max: usize) -> Vec<&str> {
  let mut parts = Vec::new();
  let (mut start, mut units) = (0, 0);
  for (i, c) in text.char_indices() {
    if units + c.len_utf16() > max {
      parts.push(&text[start..i]);
      start = i;
      units = 0;
    }
    units += c.len_utf16();
  }
  if start < text.len() || parts.is_empty() {
    parts.push(&text[start..]);
  }
  parts
}

fn read(v: &impl Vault, name: &str) -> Option<String> {
  let head = v.get(name)?;
  let Some(n) = parts_in(&head) else { return Some(head) };
  (1..=n).map(|i| v.get(&part_name(name, i))).collect()
}

/// Как [`read`], но сбой Vault (в заголовке или в любой части) — `Err`, а не «записи нет».
fn read_checked(v: &impl Vault, name: &str) -> Result<Option<String>, String> {
  let Some(head) = v.try_get(name).map_err(|e| format!("{name}: {e}"))? else { return Ok(None) };
  let Some(n) = parts_in(&head) else { return Ok(Some(head)) };
  let mut whole = String::new();
  for i in 1..=n {
    let part = part_name(name, i);
    match v.try_get(&part).map_err(|e| format!("{part}: {e}"))? {
      Some(p) => whole.push_str(&p),
      None => return Ok(None),
    }
  }
  Ok(Some(whole))
}

fn write(v: &impl Vault, name: &str, json: &str) -> Result<()> {
  let old = v.try_get(name).map_err(anyhow::Error::msg)?.as_deref().and_then(parts_in).unwrap_or(0);
  let parts = split_utf16(json, PART_UNITS);
  let n = if parts.len() == 1 {
    v.set(name, json)?;
    0
  } else {
    // Старый заголовок указывает на те же имена частей. До первой записи проверяем,
    // что их можно прочитать, и держим заменяемые значения в памяти только на время записи.
    let previous = (1..=old.min(parts.len()))
      .map(|i| v.try_get(&part_name(name, i)).map_err(anyhow::Error::msg))
      .collect::<Result<Vec<_>>>()?;
    let mut written = 0;
    let result = (|| {
      for (i, part) in parts.iter().enumerate() {
        v.set(&part_name(name, i + 1), part)?;
        written += 1;
      }
      v.set(name, &format!("{HEADER}{}", parts.len()))
    })();
    if let Err(error) = result {
      for i in (0..written).rev() {
        let key = part_name(name, i + 1);
        let restored = match previous.get(i) {
          Some(Some(value)) => v.set(&key, value),
          _ => v.remove(&key),
        };
        if restored.is_err() { log::warn!("keyring: не удалось восстановить часть записи {key}"); }
      }
      return Err(error);
    }
    parts.len()
  };
  for i in n + 1..=old {
    v.remove(&part_name(name, i))?;
  }
  Ok(())
}

fn erase(v: &impl Vault, name: &str) -> Result<()> {
  let n = v.get(name).as_deref().and_then(parts_in).unwrap_or(0);
  for i in 1..=n {
    v.remove(&part_name(name, i))?;
  }
  v.remove(name)
}

/// Записи интеграций, которых больше нет (Last.fm — docs/LASTFM_EXIT.md). Стираются при запуске, если
/// остались: после первого раза записи уже нет, и это одно чтение keyring.
const RETIRED: [&str; 2] = ["lastfm", "vk"];

pub fn forget_retired() {
  for name in RETIRED {
    if load::<serde_json::Value>(name).is_none() {
      continue;
    }
    match delete(name) {
      Ok(()) => log::info!("keyring: стёрта старая запись {name}"),
      Err(e) => log::warn!("keyring: не удалось стереть {name}: {e}"),
    }
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use std::{cell::RefCell, collections::BTreeMap};

  /// Как Диспетчер учётных данных: запись длиннее 2560 байт UTF-16 не принимается.
  #[derive(Default)]
  struct Memory(RefCell<BTreeMap<String, String>>);

  impl Vault for Memory {
    fn try_get(&self, name: &str) -> Result<Option<String>, String> {
      Ok(self.0.borrow().get(name).cloned())
    }
    fn set(&self, name: &str, value: &str) -> Result<()> {
      anyhow::ensure!(value.encode_utf16().count() * 2 <= 2560, "password encoded as UTF-16 is longer than 2560 chars");
      self.0.borrow_mut().insert(name.into(), value.into());
      Ok(())
    }
    fn remove(&self, name: &str) -> Result<()> {
      self.0.borrow_mut().remove(name);
      Ok(())
    }
  }

  /// Memory, у которого чтение выбранных имён падает, как при сбое Диспетчера учётных данных.
  struct Flaky {
    inner: Memory,
    broken: Vec<&'static str>,
  }

  impl Vault for Flaky {
    fn try_get(&self, name: &str) -> Result<Option<String>, String> {
      if self.broken.contains(&name) {
        return Err("Windows не отдал запись".into());
      }
      self.inner.try_get(name)
    }
    fn set(&self, name: &str, value: &str) -> Result<()> {
      self.inner.set(name, value)
    }
    fn remove(&self, name: &str) -> Result<()> {
      self.inner.remove(name)
    }
  }

  /// Ошибки записи при обновлении длинной сессии не должны смешивать старые
  /// и новые части, даже если заголовок остался от прежнего входа.
  struct RejectWrite<'a>(&'a Memory, &'a str);

  impl Vault for RejectWrite<'_> {
    fn try_get(&self, name: &str) -> Result<Option<String>, String> { self.0.try_get(name) }
    fn set(&self, name: &str, value: &str) -> Result<()> {
      anyhow::ensure!(name != self.1, "хранилище занято");
      self.0.set(name, value)
    }
    fn remove(&self, name: &str) -> Result<()> { self.0.remove(name) }
  }

  #[test]
  fn failed_refresh_keeps_previous_parts_and_removes_new_ones() {
    for rejected in ["youtube#2", "youtube#4", "youtube"] {
      for len in [0, 50, 2900] {
        let v = Memory::default();
        if len > 0 { write(&v, "youtube", &"a".repeat(len)).unwrap(); }
        let before = v.0.borrow().clone();
        let blocked = RejectWrite(&v, rejected);
        assert!(write(&blocked, "youtube", &"b".repeat(4800)).is_err());
        assert!(*v.0.borrow() == before, "{rejected}, {len}");
      }
    }
  }

  #[test]
  fn unreadable_previous_session_is_not_overwritten() {
    for name in ["youtube", "youtube#2"] {
      let v = Flaky { inner: Memory::default(), broken: vec![name] };
      let old = cookie_json(4500);
      write(&v.inner, "youtube", &old).unwrap();
      assert!(write(&v, "youtube", &"x".repeat(4000)).is_err());
      assert_eq!(read_checked(&v.inner, "youtube").unwrap(), Some(old));
    }
  }

  /// Реальный формат записей четырёх сервисов, в том числе длинная сессия YouTube.
  /// В хранилище нет данных машины, все четыре значения вымышленные.
  #[test]
  fn desktop_service_sessions_survive_reopen_and_separate_renewal() {
    use crate::providers::{Account, soundcloud, spotify, yandex, youtube};
    use crate::services::Stored;
    fn encode<C: serde::Serialize>(key: &str, creds: C) -> String {
      let account = Account { name: Some(key.to_owned()), ..Account::default() };
      serde_json::to_string(&Stored { creds, account, reauth_required: false }).unwrap()
    }
    let rows = [
      ("soundcloud", encode("soundcloud", soundcloud::Creds { client_id: "fixture".into(), oauth_token: Some("sample".into()) })),
      ("yandex", encode("yandex", yandex::Creds { token: "fixture".into() })),
      ("spotify", encode("spotify", spotify::Creds { sp_dc: "fixture".into() })),
      ("youtube", encode("youtube", youtube::Creds { cookie: "fixture".repeat(1500) })),
    ];
    let first = Memory::default();
    for (key, data) in &rows { write(&first, key, data).unwrap(); }
    let reopened = Memory(RefCell::new(first.0.into_inner()));
    for (key, data) in &rows {
      let text = read_checked(&reopened, key).unwrap().unwrap();
      assert_eq!(&text, data);
      let record: Stored<serde_json::Value> = serde_json::from_str(&text).unwrap();
      assert_eq!(record.account.name.as_deref(), Some(*key));
      assert!(!record.reauth_required);
      let new = data.replace("fixture", "updated");
      write(&reopened, key, &new).unwrap();
      assert_eq!(read_checked(&reopened, key).unwrap().unwrap(), new);
      write(&reopened, key, data).unwrap();
    }
    erase(&reopened, "youtube").unwrap();
    assert!(read_checked(&reopened, "youtube").unwrap().is_none());
    for (key, data) in &rows[..3] { assert_eq!(&read_checked(&reopened, key).unwrap().unwrap(), data); }
  }

  #[test]
  fn only_platform_failures_are_transient() {
    let boxed = || -> Box<dyn std::error::Error + Send + Sync> { "busy".into() };
    assert_eq!(classify("x", Ok("v".into())), Ok(Some("v".into())));
    assert_eq!(classify("x", Err(keyring::Error::NoEntry)), Ok(None));
    assert!(classify("x", Err(keyring::Error::PlatformFailure(boxed()))).is_err());
    assert!(classify("x", Err(keyring::Error::NoStorageAccess(boxed()))).is_err());
    assert_eq!(classify("x", Err(keyring::Error::BadEncoding(vec![0xff]))), Ok(None));
    assert_eq!(classify("x", Err(keyring::Error::TooLong("target".into(), 10))), Ok(None));
    assert_eq!(classify("x", Err(keyring::Error::Invalid("a".into(), "b".into()))), Ok(None));
    assert_eq!(classify("x", Err(keyring::Error::Ambiguous(vec![]))), Ok(None));
  }

  #[test]
  fn keyring_failure_is_error_not_absent() {
    let v = Flaky { inner: Memory::default(), broken: vec!["sonar_session"] };
    v.inner.set("sonar_session", r#""tok""#).unwrap();
    assert!(read_checked(&v, "sonar_session").is_err());
    // прежнее чтение сбой по-старому сводит к «нет записи»
    assert_eq!(read(&v, "sonar_session"), None);
  }

  #[test]
  fn no_entry_is_ok_none_and_present_is_ok_some() {
    let v = Flaky { inner: Memory::default(), broken: vec![] };
    assert_eq!(read_checked(&v, "sonar_session"), Ok(None));
    v.inner.set("sonar_session", r#""tok""#).unwrap();
    assert_eq!(read_checked(&v, "sonar_session"), Ok(Some(r#""tok""#.to_owned())));
  }

  #[test]
  fn failed_part_of_split_entry_is_error() {
    let v = Flaky { inner: Memory::default(), broken: vec!["youtube#2"] };
    let json = cookie_json(5 * 1024);
    write(&v.inner, "youtube", &json).unwrap();
    assert!(read_checked(&v, "youtube").is_err());
    // сбой заголовка — тоже ошибка
    let head = Flaky { inner: Memory::default(), broken: vec!["youtube"] };
    write(&head.inner, "youtube", &json).unwrap();
    assert!(read_checked(&head, "youtube").is_err());
    // все части читаются — запись собирается целиком
    let ok = Flaky { inner: Memory::default(), broken: vec![] };
    write(&ok.inner, "youtube", &json).unwrap();
    assert_eq!(read_checked(&ok, "youtube"), Ok(Some(json)));
  }

  #[test]
  fn missing_part_is_ok_none_for_checked_read() {
    let v = Memory::default();
    write(&v, "youtube", &cookie_json(5 * 1024)).unwrap();
    v.remove(&part_name("youtube", 2)).unwrap();
    assert_eq!(read_checked(&v, "youtube"), Ok(None));
  }

  fn cookie_json(bytes: usize) -> String {
    // cookie YouTube: латиница, `;`, `=`, плюс кириллица и эмодзи — проверка границ UTF-16
    let mut s = String::from(r#"{"cookie":""#);
    let alphabet = ["SAPISID=", "abcXYZ0123456789", ";", "ж", "🎵", "__Secure-3PSID="];
    let mut i = 0;
    while s.len() < bytes {
      s.push_str(alphabet[i % alphabet.len()]);
      i += 1;
    }
    s.push_str(r#""}"#);
    s
  }

  #[test]
  fn ten_kilobytes_round_trip_in_parts() {
    let v = Memory::default();
    let json = cookie_json(10 * 1024);
    write(&v, "youtube", &json).unwrap();
    assert_eq!(read(&v, "youtube").as_deref(), Some(json.as_str()));
    let n = parts_in(&v.get("youtube").unwrap()).unwrap();
    assert!(n > 1);
    assert!((1..=n).all(|i| v.get(&part_name("youtube", i)).unwrap().encode_utf16().count() <= PART_UNITS));
  }

  #[test]
  fn delete_removes_every_part() {
    let v = Memory::default();
    write(&v, "youtube", &cookie_json(10 * 1024)).unwrap();
    erase(&v, "youtube").unwrap();
    assert!(v.0.borrow().is_empty());
  }

  #[test]
  fn short_secret_stays_single_and_old_entries_read() {
    let v = Memory::default();
    // старая запись, сделанная до частей
    v.set("yandex", r#"{"token":"y0_abc"}"#).unwrap();
    assert_eq!(read(&v, "yandex").as_deref(), Some(r#"{"token":"y0_abc"}"#));
    write(&v, "soundcloud", r#"{"oauth":"x"}"#).unwrap();
    assert_eq!(v.0.borrow().len(), 2);
  }

  #[test]
  fn shrinking_secret_drops_leftover_parts() {
    let v = Memory::default();
    write(&v, "youtube", &cookie_json(10 * 1024)).unwrap();
    write(&v, "youtube", &cookie_json(3 * 1024)).unwrap();
    let n = parts_in(&v.get("youtube").unwrap()).unwrap();
    assert_eq!(v.0.borrow().len(), n + 1);
    write(&v, "youtube", r#"{"cookie":"short"}"#).unwrap();
    assert_eq!(v.0.borrow().len(), 1);
    assert_eq!(read(&v, "youtube").as_deref(), Some(r#"{"cookie":"short"}"#));
  }

  #[test]
  fn missing_part_reads_as_absent() {
    let v = Memory::default();
    write(&v, "youtube", &cookie_json(5 * 1024)).unwrap();
    v.remove(&part_name("youtube", 2)).unwrap();
    assert_eq!(read(&v, "youtube"), None);
  }

  #[test]
  fn split_keeps_surrogate_pairs_whole() {
    let s = "🎵".repeat(5);
    let parts = split_utf16(&s, 3);
    assert_eq!(parts.concat(), s);
    assert!(parts.iter().all(|p| p.encode_utf16().count() <= 3));
    assert_eq!(split_utf16("", 3), vec![""]);
  }
}
