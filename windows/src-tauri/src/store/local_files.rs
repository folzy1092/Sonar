//! Локальные файлы (`local_files`, docs/DB.md): что нашёл скан папок с музыкой. Только на этом
//! устройстве — в синк не идёт; лайки и плейлисты хранят обычный ref `local:<sha1 пути>`.

use super::Store;
use crate::providers::{AlbumRef, Track};
use anyhow::Result;
use rusqlite::{params, OptionalExtension, Row};
use serde::{Deserialize, Serialize};
use std::path::Path;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LocalFile {
  #[serde(rename = "ref")]
  pub ref_: String,
  pub path: String,
  /// Время изменения файла, мс.
  pub mtime: i64,
  pub size: i64,
  pub title: String,
  pub artist: String,
  pub album: Option<String>,
  pub duration_ms: i64,
  /// Обложка в кэше обложек: `<кэш>/covers/local-<sha1>.<ext>`.
  pub cover_path: Option<String>,
  #[serde(default,skip_serializing)]
  pub fingerprint: Option<String>,
}

impl LocalFile {
  fn from_row(r: &Row<'_>) -> rusqlite::Result<Self> {
    Ok(Self {
      ref_: r.get(0)?,
      path: r.get(1)?,
      mtime: r.get(2)?,
      size: r.get(3)?,
      title: r.get(4)?,
      artist: r.get(5)?,
      album: r.get(6)?,
      duration_ms: r.get(7)?,
      cover_path: r.get(8)?,
      fingerprint: r.get(9)?,
    })
  }

  /// Файл на месте (иначе строка серая: «Файл не найден»).
  pub fn exists(&self) -> bool {
    Path::new(&self.path).is_file()
  }

  /// Обычный трек Sonar. Альбом — без ref (страницы у локального альбома нет).
  pub fn to_track(&self, available: bool) -> Track {
    let cover_name = self.cover_path.as_deref().and_then(|p| Path::new(p).file_name()).map(|n| n.to_string_lossy().into_owned());
    Track {
      ref_: self.ref_.clone(),
      title: self.title.clone(),
      artist: self.artist.clone(),
      artists: vec![],
      album: self.album.as_ref().map(|t| AlbumRef { ref_: String::new(), title: t.clone() }),
      duration_ms: self.duration_ms.max(0) as u64,
      cover_url: cover_name.map(|n| crate::local::cover_url(&n)),
      url: None,
      explicit: false,
      available,
      plays: None,
      tags: None,
      release_year: None,
    }
  }
}

const COLS: &str = "ref, path, mtime, size, title, artist, album, duration_ms, cover_path, fingerprint";

impl Store {
  /// Все найденные файлы: по исполнителю, потом по названию.
  pub fn local_files(&self) -> Result<Vec<LocalFile>> {
    let mut st = self.db.prepare(&format!(
      "SELECT {COLS} FROM local_files ORDER BY artist COLLATE NOCASE, title COLLATE NOCASE, path"
    ))?;
    let rows = st.query_map([], LocalFile::from_row)?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(rows)
  }

  /// Итог скана одной транзакцией: новые и изменённые строки, удалённые ref. Метаданные треков
  /// (`tracks`) обновляются тоже — Любимые и плейлисты сразу видят новые теги.
  pub fn apply_local_scan(&mut self, upserts: &[LocalFile], removed: &[String]) -> Result<()> {
    let tx = self.db.transaction()?;
    {
      let mut up = tx.prepare(&format!(
        "INSERT INTO local_files ({COLS}) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
         ON CONFLICT(ref) DO UPDATE SET path = ?2, mtime = ?3, size = ?4, title = ?5, artist = ?6, album = ?7,
           duration_ms = ?8, cover_path = ?9, fingerprint = ?10"
      ))?;
      for f in upserts {
        up.execute(params![f.ref_, f.path, f.mtime, f.size, f.title, f.artist, f.album, f.duration_ms, f.cover_path, f.fingerprint])?;
        tx.execute("DELETE FROM local_relinks WHERE old_ref=?1",[&f.ref_])?;
      }
      let mut del = tx.prepare("DELETE FROM local_files WHERE ref = ?1")?;
      for r in removed {
        tx.execute("INSERT OR REPLACE INTO local_relinks(old_ref,fingerprint,selected)
          SELECT ref,fingerprint,NULL FROM local_files WHERE ref=?1 AND fingerprint IS NOT NULL",[r])?;
        del.execute([r])?;
      }
    }
    let tracks: Vec<Track> = upserts.iter().map(|f| f.to_track(true)).collect();
    Self::upsert_tracks_on(&tx,&tracks)?;
    tx.commit()?;
    Ok(())
  }

  /// Путь файла по ref, если он есть в индексе.
  pub fn local_file(&self, r: &str) -> Result<Option<LocalFile>> {
    let direct=self.db.query_row(&format!("SELECT {COLS} FROM local_files WHERE ref=?1"),[r],LocalFile::from_row).optional()?;
    if direct.is_some() {return Ok(direct)}
    let mut candidates=self.db.prepare(&format!("SELECT {COLS} FROM local_files WHERE fingerprint=(
        SELECT fingerprint FROM local_relinks WHERE old_ref=?1)
        AND ref=COALESCE((SELECT selected FROM local_relinks WHERE old_ref=?1),ref) LIMIT 2"))?;
    let mut rows=candidates.query([r])?;
    let Some(row)=rows.next()? else {return Ok(None)};
    let mut candidate=LocalFile::from_row(row)?;
    if rows.next()?.is_some(){return Ok(None)}
    candidate.ref_=r.to_owned();
    Ok(Some(candidate))
  }

  /// Поиск по названию, исполнителю и альбому (без учёта регистра, для кириллицы тоже).
  pub fn search_local(&self, q: &str, limit: usize) -> Result<Vec<LocalFile>> {
    let words: Vec<String> = q.split_whitespace().map(str::to_lowercase).collect();
    if words.is_empty() {
      return Ok(vec![]);
    }
    // SQLite `lower` и `LIKE` без ICU не знают кириллицу — фильтруем в Rust, файлов немного
    let all = self.local_files()?;
    Ok(
      all
        .into_iter()
        .filter(|f| {
          let hay = format!("{} {} {}", f.title, f.artist, f.album.as_deref().unwrap_or("")).to_lowercase();
          words.iter().all(|w| hay.contains(w.as_str()))
        })
        .take(limit)
        .collect(),
    )
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  pub fn file(r: &str, path: &str, title: &str, artist: &str) -> LocalFile {
    LocalFile {
      ref_: r.into(),
      path: path.into(),
      mtime: 1,
      size: 10,
      title: title.into(),
      artist: artist.into(),
      album: Some("Альбом".into()),
      duration_ms: 1000,
      fingerprint: None,
      cover_path: Some(format!("/c/local-{}.jpg", "a".repeat(40))),
    }
  }

  #[test]
  fn scan_applies_upserts_and_removals() {
    let mut s = Store::memory().unwrap();
    let a = file("local:a", "/m/a.mp3", "One", "Zed");
    let b = file("local:b", "/m/b.mp3", "Two", "alpha");
    s.apply_local_scan(&[a.clone(), b.clone()], &[]).unwrap();
    // по исполнителю без регистра, потом по названию
    let refs: Vec<String> = s.local_files().unwrap().into_iter().map(|f| f.ref_).collect();
    assert_eq!(refs, ["local:b", "local:a"]);
    let mut a2 = a.clone();
    a2.title = "Новое".into();
    s.apply_local_scan(&[a2.clone()], &["local:b".into()]).unwrap();
    assert_eq!(s.local_files().unwrap(), vec![a2]);
    assert_eq!(s.local_file("local:a").unwrap().unwrap().title, "Новое");
    assert_eq!(s.local_file("local:b").unwrap(), None);
    // метаданные трека тоже обновились (Любимые, плейлисты)
    assert_eq!(s.tracks(&["local:a".into()]).unwrap()[0].title, "Новое");
  }

  #[test]
  fn search_matches_cyrillic_any_case() {
    let mut s = Store::memory().unwrap();
    s.apply_local_scan(&[file("local:a", "/m/a.mp3", "Звезда", "Кино"), file("local:b", "/m/b.mp3", "Other", "Band")], &[]).unwrap();
    let hit = |q: &str| s.search_local(q, 10).unwrap().into_iter().map(|f| f.ref_).collect::<Vec<_>>();
    assert_eq!(hit("кино звЕзда"), ["local:a"]);
    assert_eq!(hit("альбом"), ["local:b", "local:a"]);
    assert_eq!(hit("band"), ["local:b"]);
    assert!(hit("  ").is_empty());
    assert!(hit("нет такого").is_empty());
  }

  #[test]
  fn to_track_shape() {
    let t = file("local:a", "/m/a.mp3", "T", "A").to_track(false);
    assert_eq!(t.ref_, "local:a");
    assert!(!t.available);
    assert_eq!(t.album.unwrap().title, "Альбом");
    assert_eq!(t.cover_url, Some(crate::local::cover_url(&format!("local-{}.jpg", "a".repeat(40)))));
    assert!(t.artists.is_empty() && t.url.is_none());
  }
}

/// Отпечатки и пути не входят в синхронизацию. Одна новая запись может вернуть
/// доступ нескольким старым ссылкам, при этом в каталоге остаётся одна строка.
#[derive(Serialize)]
pub struct LocalChoice {
  old: String,
  title: String,
  candidates: Vec<(String,String)>,
}

impl Store {
  pub(crate) fn local_index(&self)->Result<Vec<LocalFile>> {
    use std::collections::HashMap;
    let mut all=self.local_files()?;
    let mut candidates:HashMap<String,Vec<usize>>=HashMap::new();
    for (i,f) in all.iter().enumerate() {
      if let Some(key)=&f.fingerprint { candidates.entry(key.clone()).or_default().push(i); }
    }
    let mut stmt=self.db.prepare("SELECT old_ref,fingerprint,selected FROM local_relinks")?;
    let mut rows=stmt.query([])?;
    while let Some(row)=rows.next()? {
      let Some(ids)=candidates.get(&row.get::<_,String>(1)?) else { continue };
      let selected=row.get::<_,Option<String>>(2)?;
      let idx=match selected {
        Some(key)=>ids.iter().find(|&&i|all[i].ref_==key).copied(),
        None if ids.len()==1=>Some(ids[0]),
        _=>None,
      };
      if let Some(i)=idx {
        let mut linked=all[i].clone();
        linked.ref_=row.get(0)?;
        all.push(linked);
      }
    }
    Ok(all)
  }

  pub(crate) fn local_choices(&self)->Result<Vec<LocalChoice>> {
    let mut result:Vec<LocalChoice>=Vec::new();
    let mut q=self.db.prepare("SELECT a.old_ref,COALESCE(t.title,''),f.ref,f.path
       FROM local_relinks a JOIN local_files f ON f.fingerprint=a.fingerprint
       LEFT JOIN tracks t ON t.ref=a.old_ref
       WHERE (a.selected IS NOT NULL AND NOT EXISTS(
          SELECT 1 FROM local_files p WHERE p.ref=a.selected AND p.fingerprint=a.fingerprint))
       OR (a.selected IS NULL AND EXISTS(
          SELECT 1 FROM local_files p WHERE p.fingerprint=a.fingerprint AND p.ref<>f.ref))
       ORDER BY a.old_ref,f.path")?;
    let mut rows=q.query([])?;
    while let Some(row)=rows.next()? {
      let old:String=row.get(0)?;
      if result.last().is_none_or(|last|last.old!=old) {
        result.push(LocalChoice {old,title:row.get(1)?,candidates:Vec::new()});
      }
      if let Some(group)=result.last_mut() {group.candidates.push((row.get(2)?,row.get(3)?))}
    }
    Ok(result)
  }

  pub(crate) fn local_choose(&self,old:&str,target:&LocalFile)->Result<()> {
    let n=self.db.execute("UPDATE local_relinks SET selected=?1 WHERE old_ref=?2 AND fingerprint=?3
      AND EXISTS(SELECT 1 FROM local_files WHERE ref=?1 AND fingerprint=?3 AND path=?4)",
        params![target.ref_,old,target.fingerprint,target.path])?;
    anyhow::ensure!(n==1,"local_changed");
    Ok(())
  }
}

#[cfg(test)]
mod relocation_tests {
  use super::*;
  use crate::local::fixtures::{tag_wav,temp_dir,write_wav};
  use crate::local::{Index,scan,local_ref};

  #[test]
  fn relocation_preserves_occurrence_and_defers_ambiguous_copies() {
    let dir=temp_dir("relocation");
    let old=dir.join("source.wav");
    let one=dir.join("first.wav");
    let two=dir.join("second.wav");
    write_wav(&old,300);
    tag_wav(&old,"Title","Name",None,None);
    let key=local_ref(&old);
    let original=std::fs::read(&old).unwrap();
    let path=dir.join("catalog.sqlite");
    let mut s=Store::open(&path).unwrap();
    let index=Index::default();
    let rescan=|s:&mut Store| {
      let result=scan(std::slice::from_ref(&dir),&s.local_files().unwrap(),None);
      s.apply_local_scan(&result.upserts,&result.removed).unwrap();
      index.replace(&s.local_index().unwrap());
    };
    rescan(&mut s);
    s.set_like(&key,true).unwrap();
    let tracks=s.tracks(std::slice::from_ref(&key)).unwrap();
    let playlist=s.import_tracks("a","a",None,"Local",&tracks).unwrap();
    std::fs::rename(&old,&one).unwrap();
    rescan(&mut s);
    assert_eq!(index.get(&key),Some(one.clone()));
    assert!(s.playlist(&playlist).unwrap().unwrap().tracks.unwrap()[0].track.available);
    std::fs::copy(&one,&two).unwrap();
    rescan(&mut s);
    assert!(index.get(&key).is_none());
    assert!(s.local_file(&key).unwrap().is_none());
    let choices=s.local_choices().unwrap();
    assert_eq!(choices.len(),1);
    assert_eq!(choices[0].candidates.len(),2);
    let chosen=s.local_file(&local_ref(&two)).unwrap().unwrap();
    s.local_choose(&key,&chosen).unwrap();
    drop(s);
    let mut s=Store::open(&path).unwrap();
    rescan(&mut s);
    assert_eq!(index.get(&key),Some(two.clone()));
    assert!(s.local_choices().unwrap().is_empty());
    assert_eq!(std::fs::read(&one).unwrap(),original);
    assert_eq!(std::fs::read(&two).unwrap(),original);
    assert_eq!(s.playlist(&playlist).unwrap().unwrap().tracks.unwrap()[0].track.ref_,key);
    drop(s);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn moved_folder_keeps_legacy_refs_after_first_complete_scan() {
    let dir = temp_dir("move-folder");
    let before = dir.join("old");
    let after = dir.join("new");
    std::fs::create_dir_all(before.join("nested")).unwrap();
    let song = before.join("nested").join("song.wav");
    write_wav(&song, 300);
    let original = std::fs::read(&song).unwrap();
    let key = local_ref(&song);
    let mut db = Store::open(&dir.join("catalog.sqlite")).unwrap();
    let mut initial = scan(std::slice::from_ref(&before), &[], None).upserts;
    initial[0].fingerprint = None;
    db.apply_local_scan(&initial, &[]).unwrap();
    let rescan = |db: &mut Store, folders: &[std::path::PathBuf]| {
      let result = scan(folders, &db.local_files().unwrap(), None);
      db.apply_local_scan(&result.upserts, &result.removed).unwrap();
    };
    rescan(&mut db, std::slice::from_ref(&before));
    assert!(db.local_file(&key).unwrap().unwrap().fingerprint.is_some());
    std::fs::rename(&before, &after).unwrap();
    rescan(&mut db, std::slice::from_ref(&before));
    assert!(db.local_choices().unwrap().is_empty());
    rescan(&mut db, &[before, after.clone()]);
    let moved = after.join("nested").join("song.wav");
    assert_eq!(db.local_file(&key).unwrap().unwrap().path, moved.to_string_lossy());
    assert_eq!(std::fs::read(moved).unwrap(), original);
    drop(db);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn equal_tags_and_size_are_not_a_match() {
    let dir=temp_dir("not-same");
    let old=dir.join("old.wav");
    let next=dir.join("new.wav");
    write_wav(&old,400);
    tag_wav(&old,"Song","Artist",None,None);
    let first=scan(std::slice::from_ref(&dir),&[],None);
    let mut bytes=std::fs::read(&old).unwrap();
    bytes[70]^=1;
    std::fs::write(&next,bytes).unwrap();
    std::fs::remove_file(&old).unwrap();
    let again=scan(std::slice::from_ref(&dir),&first.upserts,None);
    assert_eq!(first.upserts[0].size,again.upserts[0].size);
    assert_eq!(first.upserts[0].title,again.upserts[0].title);
    assert_ne!(first.upserts[0].fingerprint,again.upserts[0].fingerprint);
    assert_eq!(again.summary.missing,1);
    assert!(again.removed.is_empty());
    std::fs::remove_dir_all(dir).unwrap();
  }
}
