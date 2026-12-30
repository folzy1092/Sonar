//! Один снимок исходного списка на владельца. Строки подбора пишутся небольшими
//! транзакциями, исходные позиции сохраняются даже при одинаковом ref и ответах не по порядку.
use super::{Store, now_ms};
use crate::providers::Track;
use crate::services::import::{ImportHead, ImportStep};
use anyhow::{Result, ensure};
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Deserialize)]
#[serde(tag="kind", rename_all="snake_case")]
pub enum Checkpoint {
  Read { link: String },
  Begin { link: String, id: String, head: ImportHead, tracks: Vec<Track> },
  Page { id: String, rows: Vec<(ImportStep, Option<Track>)> },
  Clear { id: String },
}

#[derive(Serialize)]
pub struct Draft {
  id: String,
  head: ImportHead,
  tracks: Vec<Track>,
  rows: Vec<(ImportStep, Option<Track>)>,
}

fn key(link: &str) -> String {
  format!("{:x}", Sha256::digest(link.trim().as_bytes()))
}

impl Store {
  pub(crate) fn import_checkpoint(&mut self, owner: &str, op: Checkpoint) -> Result<Option<Draft>> {
    let tx = self.db.transaction()?;
    let mut result = None;
    match op {
      Checkpoint::Read { link } => {
        if crate::providers::links::catalog_address(&link) && !matches!(crate::providers::links::parse(&link), Some(crate::providers::links::Link::Apple(_))) {
          return Ok(None);
        }
        let saved = tx.query_row("SELECT draft_id,original FROM import_drafts WHERE owner=?1 AND link_hash=?2",
          params![owner,key(&link)], |r| Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).optional()?;
        if let Some((id,original)) = saved {
          let (head,tracks): (ImportHead,Vec<Track>) = serde_json::from_str(&original)?;
          let mut query = tx.prepare("SELECT idx,step,manual FROM import_draft_steps WHERE draft_id=?1 ORDER BY idx")?;
          let mut cursor = query.query([&id])?;
          let mut rows = Vec::new();
          while let Some(row) = cursor.next()? {
            let step: ImportStep = serde_json::from_str(&row.get::<_,String>(1)?)?;
            ensure!(step.index as i64 == row.get::<_,i64>(0)? && step.index < tracks.len(), "draft_index");
            let manual = row.get::<_,Option<String>>(2)?.map(|s|serde_json::from_str(&s)).transpose()?;
            rows.push((step,manual));
          }
          result = Some(Draft { id,head,tracks,rows });
        }
      }
      Checkpoint::Begin { link,id,head,tracks } => {
        ensure!(!id.is_empty() && !link.trim().is_empty(), "draft_id");
        if crate::providers::links::catalog_address(&link) || crate::providers::links::catalog_address(&head.source) {
          let Some(crate::providers::links::Link::Apple(clean)) = crate::providers::links::parse(&link) else {
            anyhow::bail!("draft_source");
          };
          let expected = crate::import_apple_catalog::identity(&clean);
          ensure!(expected.is_some() && expected==crate::import_apple_catalog::identity(&head.source), "draft_source");
        }
        let original = serde_json::to_string(&(&head,&tracks))?;
        tx.execute("DELETE FROM import_drafts WHERE owner=?1", [owner])?;
        tx.execute("INSERT INTO import_drafts(owner,link_hash,draft_id,original,row_count,updated_at)
          VALUES (?1,?2,?3,?4,?5,?6)", params![owner,key(&link),id,original,tracks.len() as i64,now_ms()])?;
      }
      Checkpoint::Page { id, rows } => {
        let len: i64 = tx.query_row("UPDATE import_drafts SET updated_at=?3 WHERE owner=?1 AND draft_id=?2 RETURNING row_count",
          params![owner,id,now_ms()], |r| r.get(0))?;
        let mut put = tx.prepare("INSERT INTO import_draft_steps(draft_id,idx,step,manual) VALUES(?1,?2,?3,?4)
          ON CONFLICT(draft_id,idx) DO UPDATE SET step=excluded.step,manual=excluded.manual")?;
        for (step,manual) in rows {
          ensure!((step.index as i64)<len, "draft_index");
          let body = manual.as_ref().map(serde_json::to_string).transpose()?;
          put.execute(params![id,step.index as i64,serde_json::to_string(&step)?,body])?;
        }
      }
      Checkpoint::Clear { id } => {
        tx.execute("DELETE FROM import_drafts WHERE owner=?1 AND draft_id=?2", params![owner,id])?;
      }
    }
    tx.commit()?;
    Ok(result)
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::services::import::StepStatus;
  use super::super::stub_track;

  #[test]
  fn private_catalog_input_does_not_replace_a_saved_draft() {
    let mut store = Store::memory().unwrap();
    let head = ImportHead { partial:false,service:"am".into(),album:true,title:"Synthetic".into(),owner:"".into(),cover_url:None,total:1,source:"https://music.apple.com/us/album/-/123".into() };
    let begin = |link: &str,id:&str| Checkpoint::Begin {link:link.into(),id:id.into(),head:head.clone(),tracks:vec![stub_track("am:1")]};
    let public="https://music.apple.com/us/album/fixture/123";
    store.import_checkpoint("A",begin(public,"public")).unwrap();
    let private=format!("{public}?access_token=SYNTHETIC");
    assert!(store.import_checkpoint("A",begin(&private,"private")).is_err());
    assert!(store.import_checkpoint("A",Checkpoint::Read {link:private}).unwrap().is_none());
    assert_eq!(store.import_checkpoint("A",Checkpoint::Read {link:public.into()}).unwrap().unwrap().id,"public");
  }

  #[test]
  fn process_exit_inside_next_page_keeps_only_committed_rows() {
    const CHILD: &str = "SONAR_IMPORT_CHILD_TEST_DIR";
    if let Some(dir) = std::env::var_os(CHILD) {
      let path = std::path::Path::new(&dir).join("process-exit.db");
      assert!(!path.exists());
      let mut store = Store::open(&path).unwrap();
      store.import_checkpoint("A", Checkpoint::Begin {
        id: "draft".into(), link: "scpl:1".into(),
        head: ImportHead { partial:false, service:"sc".into(), album:false, title:"Импорт".into(), owner:"".into(),
          cover_url:None, total:135, source:"scpl:1".into() },
        tracks:(0..135).map(|i| stub_track(&format!("sc:{}", i % 100))).collect(),
      }).unwrap();
      for start in [0, 50] {
        let rows = (start..start+50).map(|index| (
          ImportStep { index, status: StepStatus::Missing, track:None },
          (index == 49).then(|| stub_track("yt:chosen")),
        )).collect();
        store.import_checkpoint("A", Checkpoint::Page { id:"draft".into(), rows }).unwrap();
      }
      let tx = store.db.transaction().unwrap();
      for index in 100..121 {
        let step = ImportStep { index, status:StepStatus::Missing, track:None };
        tx.execute("INSERT INTO import_draft_steps(draft_id,idx,step) VALUES('draft',?1,?2)",
                   params![index as i64,serde_json::to_string(&step).unwrap()]).unwrap();
      }
      // Принудительно выходим без Drop транзакции и закрытия Store. Только дочерний тестовый процесс.
      std::process::exit(71);
    }
    let dir = crate::local::fixtures::temp_dir("interrupted-import");
    let name = std::thread::current().name().unwrap().to_owned();
    let status = std::process::Command::new(std::env::current_exe().unwrap())
      .args(["--exact", &name]).env(CHILD, &dir).status().unwrap();
    assert_eq!(status.code(), Some(71));
    let mut store = Store::open(&dir.join("process-exit.db")).unwrap();
    let read = || Checkpoint::Read { link: "scpl:1".into() };
    assert!(store.import_checkpoint("B",read()).unwrap().is_none());
    let draft = store.import_checkpoint("A",read()).unwrap().unwrap();
    assert_eq!(draft.rows.len(),100);
    assert_eq!(draft.tracks.len(),135);
    assert_eq!(draft.rows[49].1.as_ref().unwrap().ref_,"yt:chosen");
    for (i,(step,_)) in draft.rows.iter().enumerate() { assert_eq!(step.index,i); }
    drop(store);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn restart_keeps_complete_pages_and_occurrences_isolated() {
    let dir = crate::local::fixtures::temp_dir("import-page");
    let path = dir.join("import.db");
    let mut s = Store::open(&path).unwrap();
    let begin = |id:&str,n:usize| Checkpoint::Begin {
      id:id.into(), link:"scpl:1".into(),
      head:ImportHead { partial:false, service:"sc".into(),album:false,title:"Импорт".into(),owner:"".into(),
        cover_url:None,total:n as u32,source:"scpl:1".into() },
      tracks:(0..n).map(|i|stub_track(&format!("sc:{}",i%7))).collect(),
    };
    let page = |indexes:Vec<usize>| Checkpoint::Page { id:"one".into(), rows:indexes.into_iter().map(|i|(
      ImportStep { index:i,status:StepStatus::Missing,track:None }, (i==49).then(||stub_track("yt:choice"))
    )).collect() };
    let read = || Checkpoint::Read {link:"scpl:1".into()};
    s.import_checkpoint("A",begin("one",101)).unwrap();
    s.import_checkpoint("A",page((0..50).rev().collect())).unwrap();
    assert!(s.import_checkpoint("A",page(vec![50,101])).is_err());
    drop(s);
    let mut s = Store::open(&path).unwrap();
    assert!(s.import_checkpoint("B",read()).unwrap().is_none());
    assert!(s.import_checkpoint("B",page(vec![51])).is_err());
    assert!(s.import_checkpoint("A",Checkpoint::Read {link:"scpl:2".into()}).unwrap().is_none());
    let saved = s.import_checkpoint("A",read()).unwrap().unwrap();
    assert_eq!((saved.tracks.len(),saved.rows.len()),(101,50));
    assert_eq!(saved.tracks[7].ref_,saved.tracks[0].ref_);
    assert_eq!(saved.rows[49].1.as_ref().unwrap().ref_,"yt:choice");
    s.import_checkpoint("A",page((50..101).collect())).unwrap();
    s.import_checkpoint("A",page(vec![50,99])).unwrap();
    assert_eq!(s.import_checkpoint("A",read()).unwrap().unwrap().rows.len(),101);
    s.import_checkpoint("A",begin("new",4)).unwrap();
    assert!(s.import_checkpoint("A",page(vec![1])).is_err());
    s.import_checkpoint("A",Checkpoint::Clear {id:"one".into()}).unwrap();
    let fresh = s.import_checkpoint("A",read()).unwrap().unwrap();
    assert_eq!((fresh.tracks.len(),fresh.rows.len()),(4,0));
    assert_eq!(s.db.query_row("SELECT count(*) FROM import_draft_steps",[],|r|r.get::<_,i64>(0)).unwrap(),0);
    drop(s);
    std::fs::remove_dir_all(dir).unwrap();
  }
}
