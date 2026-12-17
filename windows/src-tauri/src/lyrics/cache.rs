//! Согласование запросов текста внутри одного процесса. Диск остаётся источником истины.
use super::{sanitize, Lyrics};
use crate::store::Store;
use anyhow::Result;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, Weak};

pub(crate) type Job = Arc<()>;
#[derive(Default)]
pub(crate) struct Jobs(Mutex<HashMap<String, Weak<()>>>);

/// Вызывать под блокировкой Store, как и finish. Ручной поиск отменяет прежний запрос;
/// предзагрузка и фоновая сверка не вытесняют уже запущенный поиск.
pub(crate) fn begin(store: &Store, track_ref: &str, refresh: bool) -> Option<Job> {
  let mut jobs = store.lyrics_jobs.0.lock().unwrap();
  jobs.retain(|_, token| token.strong_count() > 0);
  if !refresh && jobs.contains_key(track_ref) {
    return None;
  }
  let job = Arc::new(());
  jobs.insert(track_ref.to_owned(), Arc::downgrade(&job));
  Some(job)
}

pub(crate) fn cancel_pending(store: &Store) {
  store.lyrics_jobs.0.lock().unwrap().clear();
}

pub(crate) fn owns(store: &Store, track_ref: &str, job: &Job) -> bool {
  store.lyrics_jobs.0.lock().unwrap().get(track_ref).is_some_and(|token| token.ptr_eq(&Arc::downgrade(job)))
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct Snapshot {
  pub lyrics: Option<Lyrics>,
  /// Время записи в кэше, монотонное в пределах строки. Сверяем ответ команды с фоновым событием.
  pub revision: i64,
}

pub(crate) fn decode(row: Option<&(Option<String>, i64)>) -> Snapshot {
  let Some((json, at)) = row else { return Snapshot { lyrics: None, revision: 0 } };
  let lyrics = json.as_deref().and_then(|text| serde_json::from_str::<Lyrics>(text).ok()).and_then(|mut l| {
    sanitize(&mut l);
    has_text(&l).then_some(l)
  });
  Snapshot { lyrics, revision: *at }
}

fn has_text(l: &Lyrics) -> bool {
  l.lines.iter().any(|line| !line.text.trim().is_empty())
}

fn automatic(l: &Lyrics) -> bool {
  matches!(l.source.as_str(), "lrclib" | "netease" | "genius")
}

fn words(l: &Lyrics) -> bool {
  l.lines.iter().any(|line| line.words.as_ref().is_some_and(|w| !w.is_empty()))
}

fn can_replace(old: &Lyrics, new: &Lyrics) -> bool {
  new != old
    && (automatic(old) || old.source == new.source)
    && (!old.is_synced || new.is_synced)
    && (!words(old) || words(new))
}

/// Под общей блокировкой SQLite: перечитать состояние, проверить владельца запроса и только
/// потом записать. Пустой ответ может создать кэш промаха, но не удаляет годный текст.
pub(crate) fn finish(
  store: &Store,
  track_ref: &str,
  job: &Job,
  found: Option<Lyrics>,
  allow_miss: bool,
) -> Result<(Snapshot, bool)> {
  let row = store.lyrics_cached(track_ref)?;
  let old = decode(row.as_ref());
  if !owns(store, track_ref, job) {
    return Ok((old, false));
  }
  if let Some(mut found) = found {
    sanitize(&mut found);
    if has_text(&found) && old.lyrics.as_ref().is_none_or(|old| can_replace(old, &found)) {
      let json = serde_json::to_string(&found)?;
      let same_words = old.lyrics.as_ref().is_some_and(|old| {
        old.lines.iter().map(|l| &l.text).eq(found.lines.iter().map(|l| &l.text))
      });
      store.put_lyrics_with_translation(track_ref, Some(&json), Some(&found.source), same_words)?;
      let fresh = store.lyrics_cached(track_ref)?;
      return Ok((decode(fresh.as_ref()), true));
    }
  } else if allow_miss && old.lyrics.is_none() {
    store.put_lyrics(track_ref, None, None)?;
    let miss = store.lyrics_cached(track_ref)?;
    return Ok((decode(miss.as_ref()), false));
  }
  Ok((old, false))
}

/// Даже отвечая со старым текстом после сетевого сбоя, перечитываем актуальный кэш.
pub(crate) fn fallback(store: &Store, track_ref: &str) -> Result<Snapshot> {
  let row = store.lyrics_cached(track_ref)?;
  Ok(decode(row.as_ref()))
}

pub(crate) fn uses_provider_fallback(old: Option<&Lyrics>) -> bool {
  old.is_none_or(automatic)
}

/// Перевод относится к словам, а не только к количеству строк и ref трека.
pub(crate) fn matches_translation(store: &Store, track_ref: &str, lines: &[String]) -> Result<bool> {
  Ok(fallback(store, track_ref)?.lyrics.is_some_and(|lyrics| {
    lyrics.lines.iter().map(|l| l.text.trim()).filter(|s| !s.is_empty()).eq(lines.iter().map(String::as_str))
  }))
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::lyrics::{parse_lrc, plain_lines};

  fn lyrics(source: &str, text: &str, synced: bool) -> Lyrics {
    let lines = if synced { parse_lrc(text, 60.0) } else { plain_lines(text) };
    Lyrics { source: source.into(), is_synced: synced, lines }
  }

  #[test]
  fn repeat_keeps_same_text_revision_and_saved_translation() {
    let db = Store::memory().unwrap();
    let r = "sc:test-refresh-unchanged";
    let p = lyrics("genius", "words", false);
    let work = begin(&db, r, true).unwrap();
    let (a, true) = finish(&db, r, &work, Some(p.clone()), true).unwrap() else { panic!("text not published") };
    let tr = serde_json::json!({"lines": [{"tr": "слова", "translit": null}]});
    db.put_lyrics_translation(r, "ru", &tr).unwrap();

    let work = begin(&db, r, true).unwrap();
    for attempt in [None, Some(lyrics("genius", " ", false)), Some(p.clone())] {
      let (b, changed) = finish(&db, r, &work, attempt, true).unwrap();
      assert_eq!(a.revision, b.revision);
      assert_eq!(b.lyrics, Some(p.clone()));
      assert!(!changed);
    }
    assert_eq!(db.lyrics_translation(r, "ru").unwrap(), Some(tr.clone()));
    let synced = lyrics("lrclib", "[00:05]words", true);
    assert!(finish(&db, r, &work, Some(synced), true).unwrap().1);
    assert_eq!(db.lyrics_translation(r, "ru").unwrap(), Some(tr));
    let changed = lyrics("lrclib", "[00:05]different", true);
    assert!(finish(&db, r, &work, Some(changed), true).unwrap().1);
    assert_eq!(db.lyrics_translation(r, "ru").unwrap(), None);
    assert!(matches_translation(&db, r, &["different".into()]).unwrap());
    assert!(!matches_translation(&db, r, &["changed".into()]).unwrap());
  }

  #[test]
  fn newest_lookup_wins_and_can_upgrade_only_same_track() {
    let db = Store::memory().unwrap();
    let r = "sc:test-refresh-newest";
    let other = "sc:test-refresh-other";
    let old = begin(&db, r, false).unwrap();
    let p = lyrics("genius", "first", false);
    let s = lyrics("lrclib", "[00:05]first", true);
    finish(&db, r, &old, Some(p.clone()), true).unwrap();
    assert!(begin(&db, r, false).is_none());
    let new = begin(&db, r, true).unwrap();
    assert!(begin(&db, other, false).is_some());

    let (seen, changed) = finish(&db, r, &old, Some(lyrics("genius", "too late", false)), true).unwrap();
    assert!(!changed);
    assert_eq!(seen.lyrics, Some(p.clone()));
    let (seen, changed) = finish(&db, r, &new, Some(s.clone()), true).unwrap();
    assert!(changed);
    assert_eq!(seen.lyrics, Some(s.clone()));
    let (seen, changed) = finish(&db, r, &new, Some(p), true).unwrap();
    assert!(!changed);
    assert_eq!(seen.lyrics, Some(s));
    assert!(fallback(&db, other).unwrap().lyrics.is_none());
  }

  #[test]
  fn explicit_clear_invalidates_pending_non_pinned_work() {
    let db = Store::memory().unwrap();
    let r = "sc:test-refresh-cleared";
    let p = lyrics("genius", "words", false);
    let work = begin(&db, r, true).unwrap();
    finish(&db, r, &work, Some(p.clone()), true).unwrap();
    db.clear_lyrics_cache().unwrap();
    assert!(fallback(&db, r).unwrap().lyrics.is_none());
    assert!(!finish(&db, r, &work, Some(p), true).unwrap().1);
    assert!(fallback(&db, r).unwrap().lyrics.is_none());
  }

  #[test]
  fn manual_and_imported_text_are_never_replaced_by_a_provider() {
    let db = Store::memory().unwrap();
    for source in ["sonar", "manual", "imported"] {
      let r = format!("sc:test-refresh-manual-{source}");
      let work = begin(&db, &r, true).unwrap();
      let saved = lyrics(source, "chosen", false);
      finish(&db, &r, &work, Some(saved.clone()), true).unwrap();
      assert!(!uses_provider_fallback(Some(&saved)));
      let candidate = lyrics("lrclib", "[00:05]not chosen", true);
      assert!(!finish(&db, &r, &work, Some(candidate), true).unwrap().1);
      assert_eq!(fallback(&db, &r).unwrap().lyrics, Some(saved));
    }
  }
}
