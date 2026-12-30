//! Отмена привязана к созданным вхождениям. Любое изменение строки после
//! импорта, в том числе с другого устройства, исключает её из удаления.
use super::{LOCAL_USER, Store, now_ms};
use crate::providers::Track;
use anyhow::{Result, ensure};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest,Sha256};
use std::collections::HashSet;

#[derive(Serialize,Deserialize,Debug,PartialEq)]
pub struct ImportPreview {
  pub stamp:String,
  pub playlist:Option<String>,
  pub added:Vec<usize>,
}

#[derive(Serialize)]
pub struct Batch {
  pub id: String,
  pub at: i64,
  pub count: i64,
}

#[derive(Serialize,Debug)]
pub struct Undone {
  pub removed: usize,
  pub conflicts: Vec<String>,
  pub deleted: bool,
}

/// Keep old playlist IDs, edits and item order. Never silently choose between two legacy copies.
/// Try exact references first, preserving the prior behavior of all non-Apple sources.
pub(super) fn find_copy(db:&Connection, source:Option<&str>) -> Result<Option<String>> {
  let Some(source)=source else {return Ok(None)};
  let exact=db.query_row("SELECT id FROM playlists WHERE user_id=?1 AND source_ref=?2 AND deleted=0",
    params![LOCAL_USER,source],|r|r.get(0)).optional()?;
  if exact.is_some(){return Ok(exact)}
  let Some(key)=crate::import_apple_catalog::identity(source) else {return Ok(None)};
  // Only live local library rows with this storefront, type and final ID can be legacy copies.
  let glob=format!("https://music.apple.com/{}/{}/*/{}",key.0,key.1,key.2);
  let mut q=db.prepare("SELECT id,source_ref FROM playlists WHERE user_id=?1 AND deleted=0 AND collab_json IS NULL AND (source_ref GLOB ?2 OR source_ref GLOB (?2||'/'))")?;
  let mut rows=q.query(params![LOCAL_USER,glob])?;
  let mut found=None;
  while let Some(row)=rows.next()? {
    let candidate:String=row.get(1)?;
    if crate::import_apple_catalog::identity(&candidate).as_ref()!=Some(&key) {continue}
    anyhow::ensure!(found.is_none(),"В медиатеке несколько копий этого списка Apple Music. Они оставлены без изменений.");
    found=Some(row.get(0)?);
  }
  Ok(found)
}

pub fn preview(db:&Connection, source:&str, tracks:&[Track], keep_repeats:bool) -> Result<ImportPreview> {
  let playlist=find_copy(db,Some(source))?;
  let mut seen = HashSet::new();
  let mut hash = Sha256::new();
  hash.update(serde_json::to_vec(&(source,&playlist,keep_repeats))?);
  let mut available = std::collections::HashMap::<String,usize>::new();
  if let Some(id) = &playlist {
    let mut q = db.prepare("SELECT id,ref,rev FROM playlist_items WHERE playlist_id=?1 AND deleted=0 ORDER BY position,added_at,id")?;
    let mut rows = q.query([id])?;
    while let Some(row) = rows.next()? {
      let item:String = row.get(0)?;
      let track:String = row.get(1)?;
      hash.update(serde_json::to_vec(&(item,&track,row.get::<_,i64>(2)?))?);
      if keep_repeats { *available.entry(track).or_default() += 1; } else { seen.insert(track); }
    }
  }
  let mut added = Vec::new();
  for (i,track) in tracks.iter().enumerate() {
    hash.update(serde_json::to_vec(&track.ref_)?);
    if keep_repeats {
      // Каждое существующее вхождение покрывает только одну строку источника.
      let count = available.entry(track.ref_.clone()).or_default();
      if *count > 0 { *count -= 1 } else { added.push(i) }
    } else if seen.insert(track.ref_.clone()) { added.push(i) }
  }
  Ok(ImportPreview { stamp:format!("{:x}",hash.finalize()),playlist,added })
}

impl Store {
  pub(crate) fn preview_import(&self, source:&str, tracks:&[Track], keep_repeats:bool) -> Result<ImportPreview> {
    preview(&self.db,source,tracks,keep_repeats)
  }

  pub(crate) fn import_batches(&self, owner:&str, id:&str) -> Result<Vec<Batch>> {
    let mut q = self.db.prepare("SELECT b.id,b.created_at,count(*) FROM import_batches b
      JOIN import_entries e ON e.batch_id=b.id JOIN playlists p ON p.id=b.playlist_id
      WHERE b.owner=?1 AND b.playlist_id=?2 AND p.user_id=?3 AND p.deleted=0
      GROUP BY b.id ORDER BY b.rev DESC")?;
    let rows = q.query_map(params![owner,id,LOCAL_USER], |r|Ok(Batch {id:r.get(0)?,at:r.get(1)?,count:r.get(2)?}))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
  }

  pub(crate) fn undo_import(&mut self, owner:&str, id:&str, batch:&str) -> Result<Undone> {
    let tx = self.db.transaction()?;
    let (original,created,header):(i64,bool,i64) = tx.query_row(
      "SELECT b.rev,b.created,p.rev FROM import_batches b JOIN playlists p ON p.id=b.playlist_id
       WHERE b.owner=?1 AND b.id=?2 AND b.playlist_id=?3 AND p.user_id=?4 AND p.deleted=0 AND p.collab_json IS NULL",
      params![owner,batch,id,LOCAL_USER], |r|Ok((r.get(0)?,r.get(1)?,r.get(2)?)))?;
    let mut conflicts = Vec::new();
    let mut remove = Vec::new();
    {
      let mut q = tx.prepare("SELECT e.item_id,e.ref,i.rev,i.deleted,COALESCE(t.title,e.ref)
        FROM import_entries e LEFT JOIN playlist_items i ON i.id=e.item_id AND i.playlist_id=?1 AND i.ref=e.ref
        LEFT JOIN tracks t ON t.ref=e.ref WHERE e.batch_id=?2 ORDER BY e.rowid")?;
      let mut cursor = q.query(params![id,batch])?;
      while let Some(row) = cursor.next()? {
        if row.get::<_,Option<i64>>(2)? != Some(original) || row.get::<_,bool>(3)? {
          conflicts.push(row.get::<_,String>(4)?);
        } else {
          remove.push(row.get::<_,String>(0)?);
        }
      }
    }
    let mut deleted = false;
    if !remove.is_empty() {
      let rev:i64 = tx.query_row("UPDATE sync_rev SET value=value+1 WHERE id=1 RETURNING value",[],|r|r.get(0))?;
      let mut del = tx.prepare("UPDATE playlist_items SET deleted=1,rev=?1 WHERE id=?2 AND playlist_id=?3 AND rev=?4 AND deleted=0")?;
      for item in &remove { ensure!(del.execute(params![rev,item,id,original])? == 1, "import_changed"); }
      // Не удалять ранее существовавший, переименованный или вручную дополненный список.
      deleted = created && header==original && conflicts.is_empty() && !tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM playlist_items WHERE playlist_id=?1 AND deleted=0)",[id],|r|r.get::<_,bool>(0))?;
      tx.execute("UPDATE playlists SET deleted=?1,updated_at=?2,rev=?3 WHERE id=?4",params![deleted,now_ms(),rev,id])?;
    }
    tx.execute("DELETE FROM import_batches WHERE id=?1",[batch])?;
    tx.commit()?;
    Ok(Undone {removed:remove.len(),conflicts,deleted})
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use super::super::stub_track;

  fn add(s:&mut Store,refs:&[&str])->String {
    let tracks:Vec<_> = refs.iter().map(|r|stub_track(r)).collect();
    let plan=s.preview_import("scpl:1",&tracks,false).unwrap();
    s.import_reviewed("a","a",Some("scpl:1"),"Original",&tracks,Some(("A",&plan.stamp,false))).unwrap()
  }

  #[test]
  fn repeated_rows_are_reviewed_by_occurrence_and_undo_targets_only_the_batch() {
    let mut s=Store::memory().unwrap();
    let id=add(&mut s,&["sc:1"]);
    let tracks=["sc:1","sc:2","sc:1","sc:2"].map(stub_track);
    let plan=s.preview_import("scpl:1",&tracks,true).unwrap();
    assert_eq!(plan.added,vec![1,2,3]);
    assert!(s.import_reviewed("a","a",Some("scpl:1"),"X",&tracks,Some(("A",&plan.stamp,false))).is_err());
    s.import_reviewed("a","a",Some("scpl:1"),"X",&tracks,Some(("A",&plan.stamp,true))).unwrap();
    assert!(s.preview_import("scpl:1",&tracks,true).unwrap().added.is_empty());
    let batch=s.import_batches("A",&id).unwrap().into_iter().find(|b| b.count==3).unwrap();
    s.add_to_playlist(&id,&["sc:2".into()],false).unwrap();
    let undo=s.undo_import("A",&id,&batch.id).unwrap();
    assert_eq!(undo.removed,3);
    assert_eq!(s.playlist(&id).unwrap().unwrap().tracks.unwrap().len(),2);
  }

  #[test]
  fn changed_destination_invalidates_review_before_cache_write() {
    let mut s=Store::memory().unwrap();
    let id=add(&mut s,&["sc:1"]);
    let tracks=[stub_track("sc:2"),stub_track("sc:1"),stub_track("sc:2")];
    let plan=s.preview_import("scpl:1",&tracks,false).unwrap();
    assert_eq!(plan.added,vec![0]);
    s.add_to_playlist(&id,&["sc:1".into()],false).unwrap();
    assert!(s.import_reviewed("a","a",Some("scpl:1"),"X",&tracks,Some(("A",&plan.stamp,false))).is_err());
    assert!(s.tracks(&["sc:2".into()]).unwrap().is_empty());
    assert_eq!(s.import_batches("A",&id).unwrap().len(),1);
  }

  #[test]
  fn undo_middle_batch_preserves_renames_other_imports_and_new_occurrence() {
    let mut s=Store::memory().unwrap();
    let id=add(&mut s,&["sc:1"]);
    add(&mut s,&["sc:1","sc:2","sc:3"]);
    let batch=s.import_batches("A",&id).unwrap().remove(0);
    assert_eq!(batch.count,2);
    add(&mut s,&["sc:4"]);
    let moved=s.playlist(&id).unwrap().unwrap().tracks.unwrap()[1].item_id.clone();
    s.reorder_playlist(&id,&[moved.clone()]).unwrap();
    s.add_to_playlist(&id,&["sc:3".into()],false).unwrap();
    s.update_playlist(&id,Some("Edited"),None).unwrap();
    assert!(s.import_batches("B",&id).unwrap().is_empty());
    assert!(s.undo_import("B",&id,&batch.id).is_err());
    let result=s.undo_import("A",&id,&batch.id).unwrap();
    assert_eq!((result.removed,result.conflicts.len(),result.deleted),(1,1,false));
    assert!(s.undo_import("A",&id,&batch.id).is_err());
    let p=s.playlist(&id).unwrap().unwrap();
    assert_eq!(p.name,"Edited");
    let rows=p.tracks.unwrap();
    assert_eq!(rows.len(),4);
    assert!(rows.iter().any(|r|r.item_id==moved));
    for n in 1..=4 { assert_eq!(rows.iter().filter(|r|r.track.ref_==format!("sc:{n}")).count(),1); }
  }

  #[test]
  fn undo_untouched_new_list_after_restart_is_atomic() {
    let dir=crate::local::fixtures::temp_dir("import-undo");
    let path=dir.join("test.db");
    let mut s=Store::open(&path).unwrap();
    let id=add(&mut s,&["sc:1","sc:2"]);
    drop(s);
    let mut s=Store::open(&path).unwrap();
    let batch=s.import_batches("A",&id).unwrap().remove(0);
    s.db.execute_batch("CREATE TEMP TRIGGER fail_undo BEFORE UPDATE ON playlist_items WHEN OLD.ref='sc:2'
      BEGIN SELECT RAISE(ABORT,'rollback'); END;").unwrap();
    assert!(s.undo_import("A",&id,&batch.id).is_err());
    assert_eq!(s.playlist(&id).unwrap().unwrap().track_count,2);
    s.db.execute_batch("DROP TRIGGER fail_undo").unwrap();
    assert!(s.undo_import("A",&id,&batch.id).unwrap().deleted);
    assert!(s.playlist(&id).unwrap().is_none());
    drop(s);
    std::fs::remove_dir_all(dir).unwrap();
  }
}
