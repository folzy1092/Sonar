//! Оценка выбранных плейлистов без обращения к провайдеру. При подтверждении
//! читаем состав и файлы заново в том же поколении библиотеки.
use super::{disk_free, pump, queue, Db, Job, Queue, Res, Track};
use crate::{settings_profile::PROFILE_REVIEWS, settings_profile_v2_codec::ProfileError, store::Store, stream, track_cache};
use std::{collections::HashSet, hash::{DefaultHasher, Hash, Hasher}};
use tauri::{AppHandle, State};

#[derive(Debug, serde::Serialize)]
pub struct TravelPreview {
  stamp: String,
  count: usize,
  bytes: u64,
  covers: usize,
  lyrics: usize,
  free: Option<u64>,
  added: usize,
}

fn estimate(
  store: &Store, ids: &[String], jobs: &Queue, free: Option<u64>,
  excluded: impl Fn(&str) -> bool, has_cover: impl Fn(&str) -> bool,
) -> anyhow::Result<(TravelPreview, Vec<Track>)> {
  let mut seen = HashSet::new();
  let mut covers = HashSet::new();
  let mut tracks = Vec::new();
  let mut lyrics = 0;
  let mut bytes = 0u64;
  let mut stamp = DefaultHasher::new();
  let quality = store.setting("audio.quality")?.unwrap_or_default();
  let quality = quality.as_str().unwrap_or("max");
  quality.hash(&mut stamp);
  for id in ids {
    let list = store.playlist(id)?.ok_or_else(|| anyhow::anyhow!("playlist_changed"))?;
    id.hash(&mut stamp);
    list.name.hash(&mut stamp);
    for row in list.tracks.unwrap_or_default() {
      let track = row.track;
      let r = track.ref_.as_str();
      row.item_id.hash(&mut stamp);
      r.hash(&mut stamp);
      if !track.available || !matches!(r.split_once(':'), Some(("ym" | "sc" | "yt", key)) if !key.is_empty())
        || !seen.insert(r.to_owned()) || matches!(jobs.jobs.get(r), Some((_, Job::Active | Job::Queued))) || excluded(r) {
        continue;
      }
      // Согласовано с trackBytes в downloads-core.ts.
      let kbps = if r.starts_with("ym:") {
        match quality { "low" => 192, "medium" => 256, "high" => 320, _ => 1000 }
      } else { 160 };
      let ms = if track.duration_ms == 0 { 210_000 } else { track.duration_ms };
      bytes = bytes.saturating_add(ms.saturating_mul(kbps).saturating_add(4) / 8);
      if let Some(url) = &track.cover_url {
        if url.starts_with("https://") || url.starts_with("http://") {
          covers.insert(stream::cover_key(url));
        }
      }
      if !matches!(store.lyrics_cached(r)?, Some((Some(_), _))) { lyrics += 1 }
      r.hash(&mut stamp);
      track.duration_ms.hash(&mut stamp);
      track.cover_url.hash(&mut stamp);
      tracks.push(track);
    }
  }
  let covers = covers.iter().filter(|key| !has_cover(key)).count();
  (covers, lyrics).hash(&mut stamp);
  Ok((TravelPreview {
    stamp: format!("{:016x}", stamp.finish()), count: tracks.len(), bytes, covers, lyrics, free, added: 0,
  }, tracks))
}

fn confirm(plan: &mut TravelPreview, tracks: Vec<Track>, expected: &str, jobs: &mut Queue) -> Res<()> {
  if plan.stamp != expected { return Err("playlist_changed".into()) }
  if plan.free.is_some_and(|free| plan.bytes > free) { return Err("no_space".into()) }
  plan.added = jobs.add(tracks);
  Ok(())
}

#[tauri::command(async)]
pub fn travel_playlists(app: AppHandle, db: State<'_, Db>, scope_token: String, ids: Vec<String>, removed: HashSet<String>, stamp: Option<String>) -> Res<TravelPreview> {
  let plan = PROFILE_REVIEWS.with_expected_owner(&scope_token, |_| {
    let store = db.0.lock().map_err(|_| ProfileError::Unavailable)?;
    let mut jobs = queue();
    let (mut plan, tracks) = estimate(&store, &ids, &jobs, disk_free(), |r| removed.contains(r) || track_cache::is_pinned(r), |key| {
      track_cache::pinned_covers_dir().and_then(|dir| dir.join(key).metadata().ok())
        .is_some_and(|m| m.is_file() && m.len() > 0)
    }).map_err(|_| ProfileError::Unavailable)?;
    if let Some(expected) = &stamp {
      if crate::offline::is_on() { return Ok(Err("offline".to_string())) }
      if let Err(e) = confirm(&mut plan, tracks, expected, &mut jobs) { return Ok(Err(e)) }
    }
    Ok(Ok(plan))
  }).map_err(|_| "playlist_changed".to_string())??;
  if plan.added > 0 { pump(&app) }
  Ok(plan)
}

#[cfg(test)]
mod tests {
  use super::*;
  use super::super::tests::tr;

  #[test]
  fn preview_deduplicates_files_and_requires_explicit_confirmation() {
    let mut store = Store::memory().unwrap();
    let mut tracks: Vec<_> = ["sc:1","ym:2","yt:3","sc:4","sc:5","local:6","sp:7","sc:8"].into_iter().map(tr).collect();
    for t in &mut tracks { t.cover_url = Some("https://example.invalid/shared".into()); }
    // Кэш SQLite не хранит available провайдера. Отметки об удалении передаёт клиент отдельно.
    let removed = HashSet::from(["sc:8"]);
    store.upsert_tracks(&tracks).unwrap();
    let refs: Vec<_> = tracks.iter().map(|t| t.ref_.clone()).collect();
    let a = store.create_playlist("A", &refs, None).unwrap();
    let b = store.create_playlist("B", &refs[..2], None).unwrap();
    let mut jobs = Queue::default();
    jobs.add(vec![tracks[3].clone()]);
    let (mut plan, pending) = estimate(&store, &[a,b], &jobs, Some(1_000_000), |r| r=="sc:5" || removed.contains(r), |_| false).unwrap();
    assert_eq!((plan.count,plan.bytes,plan.covers,plan.lyrics), (3,165_000,1,3));
    assert_eq!(jobs.jobs.len(),1);
    let stamp = plan.stamp.clone();
    confirm(&mut plan, pending, &stamp, &mut jobs).unwrap();
    assert_eq!(plan.added,3);
    assert_eq!(jobs.jobs.len(),4);
  }

  #[test]
  fn changed_playlist_or_space_does_not_enqueue_anything() {
    let mut store = Store::memory().unwrap();
    store.upsert_tracks(&[tr("sc:1"), tr("sc:2")]).unwrap();
    let ids = [store.create_playlist("A", &["sc:1".into()], None).unwrap()];
    let mut jobs = Queue::default();
    let (original, _) = estimate(&store,&ids,&jobs,None, |_| false, |_| true).unwrap();
    store.add_to_playlist(&ids[0], &["sc:2".into()], false).unwrap();
    let (mut plan, pending) = estimate(&store,&ids,&jobs,Some(0), |_| false, |_| true).unwrap();
    assert_eq!(confirm(&mut plan,pending.clone(),&original.stamp,&mut jobs).unwrap_err(),"playlist_changed");
    let stamp = plan.stamp.clone();
    assert_eq!(confirm(&mut plan,pending,&stamp,&mut jobs).unwrap_err(),"no_space");
    assert!(jobs.jobs.is_empty());
  }
}
