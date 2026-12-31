//! Shared Windows/macOS catalog enrichment. No music, user tokens or preview URLs leave this layer.
use crate::{account, commands::Db, import_link::check_scope, providers::{links::{parse, Link}, Track},
  services::{import::{ImportHead,ImportSource}, Core}};
use serde::Deserialize;


#[derive(Deserialize)]
struct Catalog {
  provider: String, source: String, album: bool, title: String, owner: String, cover_url: Option<String>,
  total: u32, complete: bool, tracks: Vec<CatalogRow>,
}
#[derive(Deserialize)]
struct CatalogRow { id: String, title: String, artist: String, duration_ms: u64, cover_url: Option<String> }

fn safe_cover(value: Option<String>) -> Option<String> {
  let raw = value?;
  let url = url::Url::parse(&raw).ok()?;
  let label = url.host_str()?.strip_suffix(".mzstatic.com")?;
  (url.scheme()=="https" && url.username().is_empty() && url.password().is_none() && url.port().is_none() &&
    !label.is_empty() && label.bytes().all(|c| c.is_ascii_alphanumeric() || c==b'-')).then_some(raw)
}

// Slugs are localized labels, not catalog IDs. Only a public HTTPS Apple collection is eligible.
pub(crate) fn identity(raw: &str) -> Option<(String, String, String)> {
  let link = url::Url::parse(raw).ok()?;
  if link.scheme()!="https" || link.host_str()!=Some("music.apple.com") || !link.username().is_empty() ||
     link.password().is_some() || link.port().is_some() || link.query().is_some() || link.fragment().is_some() {return None}
  let path:Vec<_>=link.path().trim_matches('/').split('/').collect();
  let [store,kind,slug,id]=path.as_slice() else {return None};
  if store.len()!=2 || !store.bytes().all(|c|c.is_ascii_alphabetic()) || slug.is_empty(){return None}
  if !match *kind {
    "album" | "song"=> !id.is_empty() && id.len()<=24 && id.bytes().all(|c|c.is_ascii_digit()),
    "playlist"=> id.strip_prefix("pl.").is_some_and(|id|!id.is_empty() && id.len()<=160 &&
        id.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c,b'-'|b'.'|b'_'))),
    _=>false,
  } {return None}
  Some((store.to_ascii_lowercase(),(*kind).to_owned(),(*id).to_owned()))
}

fn decoded(value: serde_json::Value, url: &str) -> Option<ImportSource> {
  let c: Catalog = serde_json::from_value(value).ok()?;
  let expected=identity(url)?;
  if c.provider!="apple" || identity(&c.source).as_ref()!=Some(&expected) || c.album!=(expected.1=="album") || c.title.trim().is_empty() || c.title.chars().count()>300 ||
     c.owner.chars().count()>300 || c.tracks.len()>2000 || c.total < c.tracks.len() as u32 ||
     c.complete && c.total != c.tracks.len() as u32 { return None }
  let mut tracks = Vec::with_capacity(c.tracks.len());
  for row in c.tracks {
    if row.id.is_empty() || row.id.len()>24 || !row.id.bytes().all(|c| c.is_ascii_digit()) ||
       row.title.trim().is_empty() || row.title.chars().count()>300 || row.artist.chars().count()>300 { return None }
    tracks.push(Track { ref_:format!("am:{}",row.id), title:row.title, artist:row.artist, artists:vec![], album:None,
      duration_ms:row.duration_ms, cover_url:safe_cover(row.cover_url), url:None, explicit:false, available:false,
      plays:None, tags:None, release_year:None });
  }
  Some(ImportSource { head: ImportHead{ service:"am".into(), source:format!("https://music.apple.com/{}/{}/-/{}",expected.0,expected.1,expected.2), album:c.album, title:c.title, owner:c.owner,
    cover_url:safe_cover(c.cover_url), partial:!c.complete, total:c.total }, tracks })
}

pub(crate) const SIGN_IN:&str="Войди в Sonar, чтобы перенести список из Apple Music.";
pub(crate) const UNAVAILABLE:&str="Сервер Sonar пока не подключен к каталогу Apple Music. Сохраненные плейлисты доступны.";
pub(crate) const BAD_RESPONSE:&str="Не удалось подтвердить список из Apple Music. Импорт не выполнен.";
const RATE_LIMIT:&str="Слишком много запросов к каталогу. Попробуй позже.";

pub(crate) async fn source(core:&Core, db:&Db, raw:&str, stamp:&str) -> anyhow::Result<ImportSource> {
  let Some(Link::Apple(url)) = parse(raw) else {return core.import_source(raw).await};
  identity(&url).ok_or_else(||anyhow::anyhow!("Это не ссылка на плейлист или альбом"))?;
  crate::offline::guard().map_err(anyhow::Error::msg)?;
  check_scope(stamp).map_err(anyhow::Error::msg)?;
  let logged_in=crate::settings_profile::PROFILE_REVIEWS.with_expected_owner(stamp,|owner|Ok(owner!="guest")).unwrap_or(false);
  if !logged_in {anyhow::bail!(SIGN_IN)}
  let response=account::apple_catalog_import(core,&db.0,&url,stamp).await;
  check_scope(stamp).map_err(anyhow::Error::msg)?;
  crate::offline::guard().map_err(anyhow::Error::msg)?;
  let value=response.map_err(|e|anyhow::Error::msg(match e {
    account::CallError::SignedOut=>SIGN_IN.to_owned(),
    account::CallError::Api(e) if e.status==401 || e.code=="auth_required"=>SIGN_IN.to_owned(),
    account::CallError::Api(e) if e.status==404 || e.code=="catalog_unavailable"=>UNAVAILABLE.to_owned(),
    account::CallError::Api(e) if e.status==429=>RATE_LIMIT.to_owned(),
    account::CallError::Api(e) if e.code=="invalid_link" || e.code=="invalid_response"=>BAD_RESPONSE.to_owned(),
    other=>other.into_front(),
  }))?;
  decoded(value,&url).ok_or_else(||anyhow::anyhow!(BAD_RESPONSE))
}

#[cfg(test)]
mod tests {
  use super::*;
  const URL:&str="https://music.apple.com/gb/album/sample/123";
  fn fixture()->serde_json::Value {serde_json::json!({"provider":"apple","source":URL,"album":true,
    "title":"Synthetic album","owner":"Test artist","cover_url":null,"total":1,"complete":true,
    "tracks":[{"id":"1234","title":"Synthetic","artist":"Test","duration_ms":42,"cover_url":"https://other.invalid/example",
    "url":"https://ignored.invalid/not-playback"}]})}
  #[test] fn metadata_never_becomes_a_stream(){let data=decoded(fixture(),URL).unwrap();assert_eq!(data.head.service,"am");
    assert_eq!(data.tracks[0].ref_,"am:1234");assert!(data.tracks[0].url.is_none() && data.tracks[0].cover_url.is_none());
    assert!(!data.tracks[0].available && !crate::services::import::keeps_own(&data.tracks[0].ref_));}
  #[test] fn equivalent_slug_same_identity_only(){let mut f=fixture();f["source"]="https://music.apple.com/gb/album/other-slug/123".into();
    assert_eq!(decoded(f.clone(),URL).unwrap().head.source,"https://music.apple.com/gb/album/-/123");
    assert!(decoded(f,"https://music.apple.com/us/album/other-slug/123").is_none());}
  #[test] fn reject_wrong_identity_progress_or_track(){for (k,v) in [("provider","vk".into()),("source","https://example.org".into()),
    ("total",0.into())] { let mut bad=fixture();bad[k]=v;assert!(decoded(bad,URL).is_none()); }
    let mut bad=fixture();bad["tracks"][0]["id"]="sp:1".into();assert!(decoded(bad,URL).is_none());}
  #[test] fn truncated_unknown_total_is_not_announced_as_complete(){let mut f=fixture();f["complete"]=false.into();
    let data=decoded(f,URL).unwrap();assert_eq!(data.head.total,1);assert!(data.head.partial);}
  #[test] fn preserve_duplicate_entries_and_report_truncation(){let mut f=fixture();let track=f["tracks"][0].clone();
    f["tracks"].as_array_mut().unwrap().push(track);f["complete"]=false.into();f["total"]=3.into();
    let data=decoded(f,URL).unwrap();assert_eq!(data.tracks.len(),2);assert_eq!(data.head.total,3);}
}
