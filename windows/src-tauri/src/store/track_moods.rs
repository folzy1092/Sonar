//! Свои теги настроения на треке («Бег», «Работа», «Ночь»…): ставятся в меню трека, хранятся в
//! `track_prefs.moods` (миграция № 21, JSON-массив ключей) и едут синком в `track_pref` полем `moods`.
//! Sonar Mix и умные плейлисты верят им сильнее, чем жанру (`wave.rs` `mood_score`, `smart_rules.rs`
//! `Condition::Mood`). Ключи и какие настроения волны они подходят — **менять в обоих местах**:
//! ПК `lib/track-moods.ts` + этот файл, iPhone `Core/Library/TrackMoods.swift`.

use super::{track_sound::MARK_EMPTY, Store, LOCAL_USER};
use anyhow::Result;
use rusqlite::{params, OptionalExtension};
use serde_json::Value;
use std::collections::HashMap;

/// Ключи в порядке показа.
pub const MOOD_KEYS: [&str; 7] = ["run", "work", "night", "sleep", "chill", "sad", "party"];

/// Каким настроениям Sonar Mix (`wave.mode`) подходит тег.
fn modes_of(tag: &str) -> &'static [&'static str] {
  match tag {
    "run" => &["hard", "fun"],
    "work" => &["focus"],
    "night" => &["night"],
    "sleep" => &["sleep"],
    "chill" => &["calm"],
    "sad" => &["sad"],
    "party" => &["fun", "popular"],
    _ => &[],
  }
}

/// Подходит ли тег настроению волны.
pub fn mood_fits(tag: &str, mode: &str) -> bool {
  modes_of(tag).contains(&mode)
}

/// Только известные ключи, без повторов, в порядке `MOOD_KEYS`.
pub fn normalize<S: AsRef<str>>(keys: &[S]) -> Vec<String> {
  MOOD_KEYS.iter().filter(|k| keys.iter().any(|x| x.as_ref() == **k)).map(|k| k.to_string()).collect()
}

/// Значение из синка: массив строк (чужое — мимо).
pub fn moods_from_sync(v: &Value) -> Vec<String> {
  let list: Vec<&str> = v.as_array().map(|a| a.iter().filter_map(Value::as_str).collect()).unwrap_or_default();
  normalize(&list)
}

/// Как лежит в базе: пусто — `NULL`.
pub fn moods_json(keys: &[String]) -> Option<String> {
  let keys = normalize(keys);
  (!keys.is_empty()).then(|| serde_json::to_string(&keys).unwrap_or_default())
}

fn parse(json: Option<String>) -> Vec<String> {
  let v: Value = json.and_then(|j| serde_json::from_str(&j).ok()).unwrap_or(Value::Null);
  moods_from_sync(&v)
}

impl Store {
  /// Свои теги трека (пусто — тегов нет).
  pub fn track_moods(&self, r: &str) -> Result<Vec<String>> {
    let v: Option<Option<String>> = self
      .db
      .query_row("SELECT moods FROM track_prefs WHERE user_id = ?1 AND ref = ?2 AND deleted = 0", [LOCAL_USER, r], |row| row.get(0))
      .optional()?;
    Ok(parse(v.flatten()))
  }

  /// Поставить теги трека (пусто — снять все). Возвращает, поменялось ли.
  pub fn set_track_moods(&self, r: &str, keys: &[String]) -> Result<bool> {
    let keys = normalize(keys);
    if self.track_moods(r)? == keys {
      return Ok(false);
    }
    let rev = self.next_rev()?;
    self.db.execute(
      "INSERT INTO track_prefs (user_id, ref, moods, deleted, rev) VALUES (?1, ?2, ?3, 0, ?4)
       ON CONFLICT(user_id, ref) DO UPDATE SET moods = ?3, deleted = 0, rev = ?4",
      params![LOCAL_USER, r, moods_json(&keys), rev],
    )?;
    self.db.execute(MARK_EMPTY, [LOCAL_USER, r])?;
    Ok(true)
  }

  /// Все треки со своими тегами: ref → ключи (для волны и умных плейлистов).
  pub fn all_track_moods(&self) -> Result<HashMap<String, Vec<String>>> {
    let mut st = self
      .db
      .prepare("SELECT ref, moods FROM track_prefs WHERE user_id = ?1 AND deleted = 0 AND moods IS NOT NULL")?;
    let rows = st.query_map([LOCAL_USER], |row| Ok((row.get::<_, String>(0)?, row.get::<_, Option<String>>(1)?)))?;
    let mut out = HashMap::new();
    for row in rows {
      let (r, json) = row?;
      let keys = parse(json);
      if !keys.is_empty() {
        out.insert(r, keys);
      }
    }
    Ok(out)
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  fn keys(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
  }

  #[test]
  fn normalize_drops_unknown_and_orders() {
    assert_eq!(normalize(&["party", "nope", "run", "run"]), keys(&["run", "party"]));
    assert!(normalize::<&str>(&[]).is_empty());
  }

  #[test]
  fn every_key_fits_some_wave_mode() {
    for k in MOOD_KEYS {
      assert!(!modes_of(k).is_empty(), "{k} без настроения волны");
    }
    assert!(mood_fits("run", "hard"));
    assert!(!mood_fits("run", "sleep"));
    assert!(!mood_fits("nope", "hard"));
  }

  #[test]
  fn set_read_clear() {
    let s = Store::memory().unwrap();
    assert!(s.track_moods("sc:1").unwrap().is_empty());
    assert!(s.set_track_moods("sc:1", &keys(&["night", "run"])).unwrap());
    assert!(!s.set_track_moods("sc:1", &keys(&["run", "night"])).unwrap(), "тот же набор — без новой ревизии");
    assert_eq!(s.track_moods("sc:1").unwrap(), keys(&["run", "night"]));
    assert_eq!(s.all_track_moods().unwrap().get("sc:1"), Some(&keys(&["run", "night"])));
    assert!(s.set_track_moods("sc:1", &[]).unwrap());
    assert!(s.track_moods("sc:1").unwrap().is_empty());
    assert_eq!(s.track_prefs_count().unwrap(), 0, "пустая запись помечена удалённой");
    assert!(s.all_track_moods().unwrap().is_empty());
  }

  #[test]
  fn moods_keep_other_prefs() {
    let s = Store::memory().unwrap();
    s.set_track_source("sc:1", Some(crate::providers::registry::ServiceId::Ym)).unwrap();
    s.set_track_moods("sc:1", &keys(&["work"])).unwrap();
    s.set_track_moods("sc:1", &[]).unwrap();
    assert!(s.track_source("sc:1").unwrap().is_some(), "снятие тегов не трогает «Играть из»");
    assert_eq!(s.track_prefs_count().unwrap(), 1);
  }

  #[test]
  fn moods_ride_sync_both_ways() {
    let a = Store::memory().unwrap();
    a.set_track_moods("sc:1", &keys(&["sleep"])).unwrap();
    let plan = a.pending_ops(100).unwrap();
    let op = plan.ops.iter().find(|o| o.kind == "track_pref" && o.key == "sc:1").expect("теги уехали в синк");
    assert_eq!(op.value.as_ref().unwrap()["moods"], serde_json::json!(["sleep"]));
    let mut b = Store::memory().unwrap();
    let change = crate::store::Change { kind: "track_pref".into(), key: "sc:1".into(), value: op.value.clone(), rev: 5 };
    b.apply_changes(&[change]).unwrap();
    assert_eq!(b.track_moods("sc:1").unwrap(), keys(&["sleep"]));
    // чужие ключи с другого устройства — мимо
    let odd = serde_json::json!({ "speed": null, "lyrics_offset_ms": null, "sound": null, "source": null, "moods": ["gym", "work", 3] });
    b.apply_changes(&[crate::store::Change { kind: "track_pref".into(), key: "sc:2".into(), value: Some(odd), rev: 6 }]).unwrap();
    assert_eq!(b.track_moods("sc:2").unwrap(), keys(&["work"]));
  }
}
