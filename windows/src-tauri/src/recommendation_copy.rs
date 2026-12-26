//! Local recommendation snapshots: identity includes shelf + exact ordered unique track refs, not a title.
use crate::{commands::Db, providers::Track, settings_profile::PROFILE_REVIEWS, store::{Playlist, Store}};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use tauri::State;

fn unique(refs: impl IntoIterator<Item=String>) -> Vec<String> {
  let mut seen = HashSet::new();
  refs.into_iter().filter(|r| seen.insert(r.clone())).collect()
}
fn identity(shelf: &str, refs: &[String]) -> Result<String, String> {
  if !matches!(shelf, "capsule" | "daypart" | "recent" | "discoveries" | "fresh" | "like" | "for-you") || refs.is_empty() || refs.len() > 1000 {
    return Err("Плейлист не найден".into());
  }
  let data = serde_json::to_vec(refs).map_err(|e| e.to_string())?;
  Ok(format!("sonar:reco/v1/{shelf}/{:x}", Sha256::digest(data)))
}

// Old MixPage used copyName(title, ..., copyWord). Only recognize an ordinary own playlist
// with that generated name AND the entire ordered track sequence, never a title alone.
fn is_legacy_name(name: &str, title: &str, copy_word: &str) -> bool {
  let start = format!(" ({copy_word}");
  let Some((_, suffix)) = name.rsplit_once(&start) else { return false };
  let Some(number) = suffix.strip_suffix(')') else { return false };
  if !number.is_empty() && !number.strip_prefix(' ').and_then(|n| n.parse::<u32>().ok()).is_some_and(|n| n >= 2 && number == format!(" {n}")) { return false; }
  let tail = format!("{start}{suffix}");
  let head: String = title.trim().chars().take(100usize.saturating_sub(tail.chars().count())).collect();
  name == format!("{}{tail}",head.trim_end())
}
fn own(p: &Playlist) -> bool { p.owner.is_none() && p.collaborators.is_empty() }
fn exact(p: &Playlist, refs: &[String]) -> bool {
  p.tracks.as_ref().is_some_and(|t| t.iter().map(|t| t.track.ref_.as_str()).eq(refs.iter().map(String::as_str)))
}
fn find(store: &Store, source: &str, title: &str, copy_word: &str, refs: &[String]) -> anyhow::Result<Option<Playlist>> {
  let list = store.playlists()?;
  if let Some(p) = list.iter().filter(|p| own(p) && p.source_ref.as_deref() == Some(source)).min_by(|a,b| a.id.cmp(&b.id)) {
    return store.playlist(&p.id);
  }
  if store.playlist_source_seen(source)? { return Ok(None); }
  // Old duplicate copies stay untouched. Prefer oldest recognizable copy, so repeated
  // visits choose the same row. Its explicit deletion records a marker; never consume the rest.
  for p in list.into_iter().rev() {
    if own(&p) && p.source_ref.is_none() && p.track_count as usize == refs.len() && is_legacy_name(&p.name, title, copy_word) {
      if let Some(p) = store.playlist(&p.id)?.filter(|p| exact(p, refs)) { return Ok(Some(p)); }
    }
  }
  Ok(None)
}
fn save(store: &mut Store, source: &str, title: &str, copy_word: &str, name: &str, refs: &[String], tracks: &[Track]) -> anyhow::Result<Playlist> {
  if let Some(p) = find(store, source, title, copy_word, refs)? { return Ok(p); }
  let id = store.create_recommendation(name, refs, source, tracks)?;
  store.playlist(&id)?.ok_or_else(|| anyhow::anyhow!("плейлист пропал"))
}
fn remove(store: &mut Store, source: &str, title: &str, copy_word: &str, refs: &[String], expected_id: &str) -> anyhow::Result<()> {
  let p = find(store, source, title, copy_word, refs)?.ok_or_else(|| anyhow::anyhow!("Плейлист не найден"))?;
  // A stale prompt can never remove a different list, even if it replaced the matching one.
  anyhow::ensure!(p.id == expected_id && own(&p), "Плейлист не найден");
  store.delete_recommendation(&p.id, source)
}

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
pub struct RecommendationState { scope_token: String, playlist: Option<Playlist> }

#[tauri::command]
pub fn recommendation_state(db: State<'_, Db>, shelf: String, title: String, copy_word: String, refs: Vec<String>) -> Result<RecommendationState, String> {
  let refs = unique(refs);
  let source = identity(&shelf, &refs)?;
  PROFILE_REVIEWS.with_runtime_owner(|_, token| {
    let store=db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(find(&store,&source,&title,&copy_word,&refs).map(|playlist| RecommendationState { scope_token: token.into(), playlist }).map_err(|e|e.to_string()))
  }).map_err(|e|e.code().to_owned())?
}

#[tauri::command]
pub fn save_recommendation(db: State<'_, Db>, shelf: String, title: String, copy_word: String, name: String, tracks: Vec<Track>, scope_token: String) -> Result<Playlist, String> {
  let refs=unique(tracks.iter().map(|t| t.ref_.clone()));
  let source=identity(&shelf,&refs)?;
  PROFILE_REVIEWS.with_runtime_owner(|_, token| {
    if scope_token != token { return Err(crate::settings_profile_v2_codec::ProfileError::Stale); }
    let mut store=db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(save(&mut store,&source,&title,&copy_word,&name,&refs,&tracks).map_err(|e|e.to_string()))
  }).map_err(|e|e.code().to_owned())?
}

#[tauri::command]
pub fn remove_recommendation(db: State<'_, Db>, shelf: String, title: String, copy_word: String, refs: Vec<String>, scope_token: String, id: String) -> Result<(), String> {
  let refs=unique(refs);
  let source=identity(&shelf,&refs)?;
  PROFILE_REVIEWS.with_runtime_owner(|_, token| {
    if scope_token != token { return Err(crate::settings_profile_v2_codec::ProfileError::Stale); }
    let mut store=db.0.lock().map_err(|_| crate::settings_profile_v2_codec::ProfileError::Unavailable)?;
    Ok(remove(&mut store,&source,&title,&copy_word,&refs,&id).map_err(|e|e.to_string()))
  }).map_err(|e|e.code().to_owned())?
}

#[cfg(test)]
mod tests {
  use super::*;
  fn refs() -> Vec<String> { vec!["sc:1".into(),"ym:2".into()] }
  #[test]
  fn identity_uses_shelf_and_order_not_title() {
    let r=refs(); let a=identity("discoveries",&r).unwrap();
    assert_ne!(a,identity("fresh",&r).unwrap());
    assert_ne!(a,identity("discoveries",&r.clone().into_iter().rev().collect::<Vec<_>>()).unwrap());
    assert_eq!(unique([r[0].clone(), r[0].clone(), r[1].clone()]),r);
  }
  #[test]
  fn oldest_exact_legacy_copy_removed_only_once() {
    let mut s=Store::memory().unwrap(); let r=refs(); let source=identity("discoveries",&r).unwrap();
    let wrong=s.create_playlist("Новое (копия 3)",&r.clone().into_iter().rev().collect::<Vec<_>>(),None).unwrap();
    let unrelated=s.create_playlist("Мой список",&r,None).unwrap();
    let first=s.create_playlist("Новое (копия)",&r,None).unwrap();
    let second=s.create_playlist("Новое (копия 2)",&r,None).unwrap();
    let old=find(&s,&source,"Новое","копия",&r).unwrap().unwrap();
    assert!([first.clone(),second.clone()].contains(&old.id));
    assert_eq!(save(&mut s,&source,"Новое","копия","Новое (копия 4)",&r,&[]).unwrap().id,old.id);
    assert!(remove(&mut s,&source,"Новое","копия",&r,&wrong).is_err());
    remove(&mut s,&source,"Новое","копия",&r,&old.id).unwrap();
    assert!(find(&s,&source,"Новое","копия",&r).unwrap().is_none());
    assert!(s.playlist(&unrelated).unwrap().is_some());
    assert!(s.playlist(&wrong).unwrap().is_some());
    assert_eq!(s.playlists().unwrap().len(),3);
  }
  #[test]
  fn linked_copy_idempotent_even_after_edit_and_remove_readd() {
    let mut s=Store::memory().unwrap(); let r=refs(); let source=identity("discoveries",&r).unwrap();
    let p=save(&mut s,&source,"Новое","копия","Новое (копия)",&r,&[]).unwrap();
    s.update_playlist(&p.id,Some("Моё имя"),None).unwrap();
    s.add_to_playlist(&p.id,&["sc:9".into()],false).unwrap();
    let q=save(&mut s,&source,"New","copy","New (copy)",&r,&[]).unwrap();
    assert_eq!(p.id,q.id); assert_eq!(q.track_count,3);
    remove(&mut s,&source,"New","copy",&r,&p.id).unwrap();
    assert!(find(&s,&source,"New","copy",&r).unwrap().is_none());
    let readded = save(&mut s,&source,"New","copy","New (copy)",&r,&[]).unwrap();
    assert_ne!(p.id,readded.id);
    let changed = vec!["sc:1".into(),"ym:3".into()];
    let other_source=identity("discoveries",&changed).unwrap();
    let other=save(&mut s,&other_source,"New","copy","New (copy 2)",&changed,&[]).unwrap();
    assert_ne!(readded.id,other.id);
    assert!(remove(&mut s,&source,"New","copy",&r,&other.id).is_err());
    assert_eq!(s.playlists().unwrap().len(),2);
  }
}
