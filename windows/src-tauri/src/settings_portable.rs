//! Добровольный межплатформенный профиль. Неизвестные расширения допускаются
//! только в ограниченном формате. Их не читает обычное хранилище настроек.
use crate::settings_profile_v2_codec::{self as codec, Pairs, ProfileError as Error};
use crate::settings_profile_v2_overlay as overlay;
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize,Serialize};
use serde_json::{Value,json};

pub(crate) const FIELDS:[&str;4]=["appearance.animations","audio.eq","audio.eq_enabled","audio.eq_presets"];
const MAX:usize=64;

fn extension(k:&str, value:&Value)->bool {
  let Some((prefix,s))=k.split_once('.') else {return false};
  if !matches!(prefix,"windows"|"ios"|"android"|"x") || s.len()>63 ||
    !s.starts_with(|c:char|c.is_ascii_lowercase()) ||
    !s.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b"_.".contains(&b)) ||
    ["token","secret","pass","path","auth","email","login","user","url","key","cookie"].iter().any(|part|k.contains(part))
    {return false}
  value.is_boolean() || value.as_i64().is_some_and(|n|(-1_000_000..=1_000_000).contains(&n)) ||
    value.as_str().is_some_and(|s|s.len()<=24 && s.starts_with(|c:char|c.is_ascii_lowercase())
      && s.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b"_-".contains(&b)))
}

pub(crate) fn decode(raw:&[u8])->Result<Pairs,Error>{
  if raw.len()>codec::MAX_BYTES {return Err(Error::TooLarge)}
  let file:Value=serde_json::from_slice(raw).map_err(|_|Error::Invalid)?;
  let Some([tag,version,platform,rows])=file.as_array().map(Vec::as_slice) else {return Err(Error::Invalid)};
  if tag!="sonarprefs" || version.as_u64()!=Some(3) || !matches!(platform.as_str(),Some("windows"|"ios"|"android")) {
    return Err(Error::Invalid)
  }
  let rows=rows.as_array().filter(|v|(1..=MAX).contains(&v.len())).ok_or(Error::Invalid)?;
  let mut result=Pairs::new();
  for row in rows {
    let Some([key,value])=row.as_array().map(Vec::as_slice) else {return Err(Error::Invalid)};
    let k=key.as_str().ok_or(Error::Invalid)?;
    let valid=if FIELDS.contains(&k){codec::valid_wire(k,value)} else {extension(k,value)};
    if !valid || result.insert(k.into(),value.clone()).is_some(){return Err(Error::Invalid)}
  }
  Ok(result)
}

fn db<T>(r:rusqlite::Result<T>)->Result<T,Error>{r.map_err(|_|Error::Unavailable)}

#[derive(Clone,Debug,Default,PartialEq,Serialize,Deserialize)]
struct Saved {
  extra:Pairs,
  #[serde(default)]
  priority:Vec<String>,
}

#[derive(Clone,Debug,PartialEq,Serialize,Deserialize)]
struct Backup { previous:Saved, local:Pairs, applied:Pairs }

#[derive(Clone,Debug,Default,PartialEq,Serialize,Deserialize)]
struct Data { saved:Saved, undo:Option<Backup> }

fn load(c:&Connection,scope:&str)->Result<Data,Error>{
  let raw:Option<String>=db(c.query_row("SELECT payload FROM settings_portable WHERE scope=?1",[scope],|r|r.get(0)).optional())?;
  let Some(raw)=raw else {return Ok(Data::default())};
  let data:Data=serde_json::from_str(&raw).map_err(|_|Error::Invalid)?;
  if data.saved.extra.iter().any(|(k,v)|!extension(k,v)){return Err(Error::Invalid)}
  Ok(data)
}

fn encode(current:&Pairs, saved:&Saved)->Result<Vec<u8>,Error>{
  let mut fields=saved.extra.clone();
  for key in saved.priority.iter().map(String::as_str).chain(FIELDS) {
    if fields.len()==MAX {break}
    if FIELDS.contains(&key) && let Some(v)=current.get(key){fields.insert(key.into(),v.clone());}
  }
  let rows:Vec<_>=fields.iter().collect();
  let raw=serde_json::to_vec(&json!(["sonarprefs",3,"windows",rows])).map_err(|_|Error::Invalid)?;
  decode(&raw)?;
  Ok(raw)
}

pub(crate) fn export(c:&Connection,scope:&str,current:&Pairs)->Result<Vec<u8>,Error>{
  encode(current,&load(c,scope)?.saved)
}

pub(crate) struct Plan {
  before:Data,
  after:Data,
  old:Pairs,
  local:Pairs,
  pub rows:Vec<(String,Value,Value)>,
}

pub(crate) fn prepare(c:&Connection,scope:&str,user:&str,lang:Option<&str>,input:Option<Pairs>)->Result<Plan,Error>{
  let before=load(c,scope)?;
  let old=overlay::snapshot(c,scope,user,lang)?;
  let mut local=overlay::read(c,scope)?;
  let mut after=before.clone();
  if let Some(input)=input {
    let (common,extra):(Pairs,Pairs)=input.into_iter().partition(|(k,_)|FIELDS.contains(&k.as_str()));
    let mut applied=codec::plan_import(&old,&common)?.allowed;
    applied.retain(|k,v|old.get(k)!=Some(v));
    let previous=local.iter().filter(|(k,_)|applied.contains_key(*k)).map(|(k,v)|(k.clone(),v.clone())).collect();
    local.extend(applied.clone());
    after.saved.priority=common.keys().cloned().collect();
    after.saved.extra.extend(extra);
    if after.saved.extra.len()+common.len()>MAX {return Err(Error::TooLarge)}
    after.undo=Some(Backup {previous:before.saved.clone(),local:previous,applied});
  } else if let Some(backup)=after.undo.take() {
    for (k,v) in backup.applied {
      if !FIELDS.contains(&k.as_str()) || local.get(&k)!=Some(&v) {return Err(Error::Stale)}
      local.remove(&k);
    }
    if backup.local.keys().any(|k|!FIELDS.contains(&k.as_str())) {return Err(Error::Invalid)}
    local.extend(backup.local);
    after.saved=backup.previous;
  }
  let mut new=overlay::read_base(c,user,lang)?;
  new.extend(local.clone());
  codec::validate_effective(&new)?;
  encode(&new,&after.saved)?;
  let mut rows=Vec::new();
  let mut keys=FIELDS.iter().map(|k|k.to_string()).collect::<std::collections::BTreeSet<_>>();
  keys.extend(before.saved.extra.keys().cloned());
  keys.extend(after.saved.extra.keys().cloned());
  for k in keys {
    let from=old.get(&k).or_else(||before.saved.extra.get(&k)).cloned().unwrap_or(Value::Null);
    let to=new.get(&k).or_else(||after.saved.extra.get(&k)).cloned().unwrap_or(Value::Null);
    if from!=to {rows.push((k,from,to))}
  }
  Ok(Plan {before,after,old,local,rows})
}

pub(crate) fn apply(c:&mut Connection,scope:&str,user:&str,lang:Option<&str>,plan:Plan)->Result<Pairs,Error>{
  if plan.rows.is_empty(){return Err(Error::Invalid)}
  let tx=db(c.transaction())?;
  if load(&tx,scope)?!=plan.before || overlay::snapshot(&tx,scope,user,lang)?!=plan.old {return Err(Error::Stale)}
  for (k,_,_) in &plan.rows {
    if !FIELDS.contains(&k.as_str()){continue}
    if let Some(v)=plan.local.get(k) {
      if !codec::valid_wire(k,v){return Err(Error::Invalid)}
      db(tx.execute("INSERT OR REPLACE INTO settings_profile_overrides(scope,key,wire_json) VALUES (?1,?2,?3)",params![scope,k,v.to_string()]))?;
    } else {
      db(tx.execute("DELETE FROM settings_profile_overrides WHERE scope=?1 AND key=?2",params![scope,k]))?;
    }
  }
  let raw=serde_json::to_string(&plan.after).map_err(|_|Error::Invalid)?;
  db(tx.execute("INSERT OR REPLACE INTO settings_portable(scope,payload) VALUES (?1,?2)",params![scope,raw]))?;
  let result=overlay::read(&tx,scope)?;
  db(tx.commit())?;
  Ok(result)
}

#[cfg(test)]
mod tests {
  use super::*;
  const FIXTURE:&[u8]=include_bytes!("../../../shared/studio/portable-profile.json");
  fn prepare_db()->Connection{
    let c=Connection::open_in_memory().unwrap();
    c.execute_batch("CREATE TABLE settings(user_id TEXT,key TEXT,value_json TEXT, PRIMARY KEY(user_id,key))").unwrap();
    overlay::init(&c).unwrap();
    c
  }

  #[test]
  fn cross_client_profile_preserves_eq_brackets_and_unknown_fields_without_applying_them(){
    let mut c=prepare_db();
    let fixture=std::env::var_os("SONAR_PORTABLE_FIXTURE").map(|path|std::fs::read(path).unwrap()).unwrap_or_else(||FIXTURE.to_vec());
    let values=decode(&fixture).unwrap();
    let plan=prepare(&c,"A","u",None,Some(values.clone())).unwrap();
    let applied=apply(&mut c,"A","u",None,plan).unwrap();
    assert_eq!(applied["audio.eq_presets"][0][0],"Ночь [L] (2)");
    assert!(!applied.contains_key("x.future.mode"));
    assert!(!applied.contains_key("windows.visualizer"));
    let full=overlay::snapshot(&c,"A","u",None).unwrap();
    let bytes=export(&c,"A",&full).unwrap();
    assert_eq!(decode(&bytes).unwrap(),values);
    if let Some(path)=std::env::var_os("SONAR_PORTABLE_RESULT"){std::fs::write(path,bytes).unwrap()}
    let other=overlay::snapshot(&c,"B","u",None).unwrap();
    assert!(!decode(&export(&c,"B",&other).unwrap()).unwrap().contains_key("x.future.mode"));
    let undo=prepare(&c,"A","u",None,None).unwrap();
    assert!(apply(&mut c,"A","u",None,undo).unwrap().is_empty());
    assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),other);
    assert!(!decode(&export(&c,"A",&other).unwrap()).unwrap().contains_key("x.future.mode"));
  }

  #[test]
  fn extensions_are_bounded_unambiguous_and_never_used_for_private_data(){
    for rows in [json!([]),json!([["a",false]]),json!([["x.email",true]]),json!([["ios.mode","/home"]]),
      json!([["x.future",{}]]),json!([["android.future",true],["android.future",false]]),
      json!([["audio.eq",[1,2,3]]]),json!([["x.a",1000001]]),json!([["audio.eq_enabled","true"]])] {
      assert!(decode(json!(["sonarprefs",3,"ios",rows]).to_string().as_bytes()).is_err());
    }
    let mut c=prepare_db();
    let plan=prepare(&c,"A","u",None,Some(decode(FIXTURE).unwrap())).unwrap();
    overlay::apply(&mut c,"A","u",None,&Pairs::from([("audio.eq_enabled".into(),json!(false))])).unwrap();
    assert_eq!(apply(&mut c,"A","u",None,plan),Err(Error::Stale));
  }
}
