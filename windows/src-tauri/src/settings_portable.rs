//! Добровольный межплатформенный профиль. Неизвестные расширения допускаются
//! только в ограниченном формате. Их не читает обычное хранилище настроек.
use crate::settings_profile_v2_codec::{self as codec, Pairs, ProfileError as Error};
use crate::settings_profile_v2_overlay as overlay;
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize,Serialize};
use serde_json::{Value,json};

pub(crate) const FIELDS:[&str;4]=["appearance.animations","audio.eq","audio.eq_enabled","audio.eq_presets"];
const MAX:usize=64;
const STYLE:&str="x.appearance_style";
const SURFACE:&str="x.appearance_surface";
const STYLE_KEYS:[&str;2]=[STYLE,SURFACE];

// Таблица встроенных стилей общая с theme/style.ts. Настраиваемые стили и их имена не покидают v2.
type Styles=std::collections::BTreeMap<String,Pairs>;
fn presets()->&'static Styles {
  static PRESETS:std::sync::OnceLock<Styles>=std::sync::OnceLock::new();
  PRESETS.get_or_init(||serde_json::from_str(include_str!("../../src/theme/style-axes.json")).expect("built-in styles"))
}

fn applies(k:&str)->bool {
  FIELDS.contains(&k) || k=="appearance.style" ||
    k.strip_prefix("appearance.").is_some_and(|axis|presets()["classic"].contains_key(axis))
}

fn expand_style(extra:&Pairs)->Option<Pairs>{
  let mut values=Pairs::new();
  if let Some(style)=extra.get(STYLE) {
    let axes=presets().get(style.as_str()?)?;
    values.insert("appearance.style".into(),style.clone());
    for (name,value) in axes { values.insert(format!("appearance.{name}"),value.clone()); }
  }
  if let Some(surface)=extra.get(SURFACE) {
    if !codec::valid_wire("appearance.surface",surface) {return None}
    values.insert("appearance.surface".into(),surface.clone());
  }
  Some(values)
}

fn export_style(current:&Pairs, saved:&Saved)->Pairs {
  if STYLE_KEYS.iter().any(|k|saved.extra.contains_key(*k)){return Pairs::new()}
  let mut result=Pairs::new();
  let Some(surface)=current.get("appearance.surface") else {return result};
  let Some(style)=current.get("appearance.style").and_then(Value::as_str) else {return result};
  let Some(axes)=presets().get(style) else {return result};
  let matches=axes.iter().all(|(k,v)|k=="surface" || current.get(&format!("appearance.{k}"))==Some(v));
  let asked=saved.priority.iter().any(|k|STYLE_KEYS.contains(&k.as_str()));
  // Повторный экспорт старого переносимого файла со стандартным видом не дополняем парой по умолчанию.
  if !asked && !saved.priority.is_empty() && style=="classic" && surface=="classic" {return result}
  if matches {result.insert(STYLE.into(),json!(style));}
  result.insert(SURFACE.into(),surface.clone());
  result
}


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

// Android записывает коэффициенты в дБ как Double. Для целого коэффициента
// сохраняем одно представление, дробные значения оставляем без округления.
fn normalize_eq(key:&str, value:&mut Value) {
  fn gains(array:&mut Value) {
    if let Some(values)=array.as_array_mut(){
      for gain in values {
        if let Some(number)=gain.as_f64().filter(|n|n.fract()==0. && n.abs()<=12.) {
          *gain=json!(number as i64);
        }
      }
    }
  }
  match key {
    "audio.eq"=>gains(value),
    "audio.eq_presets"=>if let Some(presets)=value.as_array_mut(){
      for entry in presets {if let Some(values)=entry.get_mut(1){gains(values);}}
    },
    _=>{}
  }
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
    if !valid {return Err(Error::Invalid)}
    let mut input=value.clone();
    normalize_eq(k,&mut input);
    if result.insert(k.into(),input).is_some(){return Err(Error::Invalid)}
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
  let style=export_style(current,saved);
  for key in &saved.priority {
    let value=if FIELDS.contains(&key.as_str()){current.get(key)}else{style.get(key)};
    if let Some(v)=value {fields.insert(key.clone(),v.clone());}
  }
  if fields.len()>MAX{return Err(Error::TooLarge)}
  for key in FIELDS {
    if fields.len()==MAX {break}
    if let Some(v)=current.get(key){fields.insert(key.into(),v.clone());}
  }
  if fields.keys().chain(style.keys()).collect::<std::collections::BTreeSet<_>>().len()<=MAX {fields.extend(style);}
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
    let (mut common,mut extra):(Pairs,Pairs)=input.into_iter().partition(|(k,_)|FIELDS.contains(&k.as_str()));
    after.saved.priority=common.keys().cloned().collect();
    if STYLE_KEYS.iter().any(|k|extra.contains_key(*k)) {
      for k in STYLE_KEYS {after.saved.extra.remove(k);}
      // Сохраняем неизвестную пару целиком: даже известная поверхность не меняет текущий вид.
      if let Some(values)=expand_style(&extra) {
        common.extend(values);
        for k in STYLE_KEYS {
          if extra.remove(k).is_some(){after.saved.priority.push(k.into());}
        }
      }
    }
    let mut applied=codec::plan_import(&old,&common)?.allowed;
    applied.retain(|k,v|old.get(k).is_none_or(|before| {
      let mut normalized=before.clone();
      normalize_eq(k,&mut normalized);
      &normalized!=v
    }));
    let previous=local.iter().filter(|(k,_)|applied.contains_key(*k)).map(|(k,v)|(k.clone(),v.clone())).collect();
    local.extend(applied.clone());
    after.saved.extra.extend(extra);
    if after.saved.extra.len()+after.saved.priority.len()>MAX {return Err(Error::TooLarge)}
    after.undo=Some(Backup {previous:before.saved.clone(),local:previous,applied});
  } else if let Some(backup)=after.undo.take() {
    for (k,v) in backup.applied {
      if !applies(k.as_str()) || local.get(&k)!=Some(&v) {return Err(Error::Stale)}
      local.remove(&k);
    }
    if backup.local.keys().any(|k|!applies(k.as_str())) {return Err(Error::Invalid)}
    local.extend(backup.local);
    after.saved=backup.previous;
  }
  let mut new=overlay::read_base(c,user,lang)?;
  new.extend(local.clone());
  codec::validate_effective(&new)?;
  encode(&new,&after.saved)?;
  let mut rows=Vec::new();
  let mut keys=FIELDS.iter().map(|k|k.to_string()).collect::<std::collections::BTreeSet<_>>();
  keys.insert("appearance.style".into());
  keys.extend(presets()["classic"].keys().map(|k|format!("appearance.{k}")));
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
    if !applies(k.as_str()){continue}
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

  fn portable_style(style:&str,surface:&str)->Pairs {
    let doc=json!(["sonarprefs",3,"ios",[[STYLE,style],[SURFACE,surface]]]);
    decode(doc.to_string().as_bytes()).unwrap()
  }

  #[test]
  fn builtins_have_valid_axes_and_preview_every_change_before_applying() {
    let mut c=prepare_db();
    let original=overlay::snapshot(&c,"A","u",None).unwrap();
    let first=decode(&export(&c,"A",&original).unwrap()).unwrap();
    assert_eq!(first[STYLE],"classic");
    assert_eq!(first[SURFACE],"classic");
    for (style,axes) in presets() {
      assert_eq!(axes.len(),10);
      let input=portable_style(style,axes["surface"].as_str().unwrap());
      let plan=prepare(&c,"A","u",None,Some(input.clone())).unwrap();
      let mut expected=original.clone();
      for (key,before,after) in &plan.rows {
        assert!(applies(key));
        assert_eq!(expected[key],*before);
        expected.insert(key.clone(),after.clone());
      }
      assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),original);
      if !plan.rows.is_empty(){apply(&mut c,"A","u",None,plan).unwrap();}
      let full=overlay::snapshot(&c,"A","u",None).unwrap();
      assert_eq!(full,expected);
      for (key,value) in axes { assert_eq!(&full[&format!("appearance.{key}")],value); }
      let repeated=decode(&export(&c,"A",&full).unwrap()).unwrap();
      assert_eq!(repeated[STYLE],input[STYLE]);
      assert_eq!(repeated[SURFACE],input[SURFACE]);
      if style=="sonar" {
        if let Some(path)=std::env::var_os("SONAR_PORTABLE_STYLE_RESULT"){
          std::fs::write(path,export(&c,"A",&full).unwrap()).unwrap();
        }
      }
      if full!=original {
        let undo=prepare(&c,"A","u",None,None).unwrap();
        apply(&mut c,"A","u",None,undo).unwrap();
        assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),original);
      }
    }
  }

  #[test]
  fn unknown_pair_is_roundtripped_without_repainting_and_undo_restores_it() {
    let mut c=prepare_db();
    let original=overlay::snapshot(&c,"A","u",None).unwrap();
    for input in [portable_style("future","echo"),portable_style("sonar","future"),portable_style("custom","edge")] {
      let unknown=prepare(&c,"A","u",None,Some(input.clone())).unwrap();
      assert!(unknown.rows.iter().all(|(k,_,_)|STYLE_KEYS.contains(&k.as_str())));
      apply(&mut c,"A","u",None,unknown).unwrap();
      assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),original);
      let known=prepare(&c,"A","u",None,Some(portable_style("sonar","signal"))).unwrap();
      apply(&mut c,"A","u",None,known).unwrap();
      let full=overlay::snapshot(&c,"A","u",None).unwrap();
      assert_eq!(full["appearance.style"],"sonar");
      assert_eq!(full["appearance.surface"],"signal");
      assert_eq!(full["appearance.font"],"Golos Text Variable");
      let undo=prepare(&c,"A","u",None,None).unwrap();
      apply(&mut c,"A","u",None,undo).unwrap();
      assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),original);
      let result=decode(&export(&c,"A",&original).unwrap()).unwrap();
      assert_eq!(result[STYLE],input[STYLE]);
      assert_eq!(result[SURFACE],input[SURFACE]);
      assert_eq!(decode(&export(&c,"B",&original).unwrap()).unwrap()[STYLE],"classic");
    }
  }

  #[test]
  fn later_manual_edits_are_not_overwritten_by_undo() {
    let mut c=prepare_db();
    let plan=prepare(&c,"A","u",None,Some(portable_style("sonar","monolith"))).unwrap();
    apply(&mut c,"A","u",None,plan).unwrap();
    overlay::apply(&mut c,"A","u",None,&Pairs::from([("appearance.surface".into(),json!("edge"))])).unwrap();
    assert!(matches!(prepare(&c,"A","u",None,None),Err(Error::Stale)));
    let full=overlay::snapshot(&c,"A","u",None).unwrap();
    assert_eq!(full["appearance.surface"],"edge");
    let exported=decode(&export(&c,"A",&full).unwrap()).unwrap();
    assert_eq!(exported[SURFACE],"edge");
    assert_eq!(exported[STYLE],"sonar");
  }

  #[test]
  fn mobile_eq_integral_gains_are_not_edits_but_fractions_survive(){
    let mut c=prepare_db();
    let input=decode(FIXTURE).unwrap();
    let plan=prepare(&c,"A","u",None,Some(input.clone())).unwrap();
    apply(&mut c,"A","u",None,plan).unwrap();
    let wire=json!(["sonarprefs",3,"android",[
      ["audio.eq",[-3.0,1.0,2.0,0.0,-2.0,1.0,0.0,2.0,1.0,0.0,2.0,-1.0]],
      ["audio.eq_presets",[["Ночь [L] (2)",[0.0,1.0,2.0,3.0,4.0,5.0,4.0,3.0,2.0,1.0,0.0,-1.0]]]]
    ]]);
    let mut back=decode(wire.to_string().as_bytes()).unwrap();
    assert!(prepare(&c,"A","u",None,Some(back.clone())).unwrap().rows.is_empty());
    back.get_mut("audio.eq").unwrap()[0]=json!(-3.25);
    let plan=prepare(&c,"A","u",None,Some(back)).unwrap();
    assert_eq!(plan.rows.len(),1);
    assert_eq!(plan.rows[0].2[0],-3.25);
  }

  #[test]
  fn trial17_style_and_eq_return_together() {
    let mut c=prepare_db();
    let mut input=decode(FIXTURE).unwrap();
    input.extend(portable_style("sonar","monolith"));
    input.get_mut("audio.eq_presets").unwrap()[0][0]=json!("Ночь [L], (2) 音");
    let initial=prepare(&c,"A","u",None,Some(input.clone())).unwrap();
    let classic=overlay::snapshot(&c,"A","u",None).unwrap();
    apply(&mut c,"A","u",None,initial).unwrap();
    let full=overlay::snapshot(&c,"A","u",None).unwrap();
    let raw=export(&c,"A",&full).unwrap();
    let from_windows=decode(&raw).unwrap();
    for (key,val) in &input {assert_eq!(&from_windows[key],val);}
    if let Some(path)=std::env::var_os("SONAR_TRIAL17_EXPORT"){std::fs::write(path,raw).unwrap();}
    let undo=prepare(&c,"A","u",None,None).unwrap();
    apply(&mut c,"A","u",None,undo).unwrap();
    assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),classic);
    for os in ["IOS","ANDROID"] {
      let Some(path)=std::env::var_os(format!("SONAR_TRIAL17_{os}")) else {continue};
      let back=decode(&std::fs::read(path).unwrap()).unwrap();
      for (key,val) in &input {assert_eq!(&back[key],val);}
      let plan=prepare(&c,"A","u",None,Some(back)).unwrap();
      apply(&mut c,"A","u",None,plan).unwrap();
      assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),full);
      let undo=prepare(&c,"A","u",None,None).unwrap();
      apply(&mut c,"A","u",None,undo).unwrap();
      assert_eq!(overlay::snapshot(&c,"A","u",None).unwrap(),classic);
    }
  }

  #[test]
  fn mobile_style_returns_survive_windows_preview_apply_and_export() {
    let samples=[("ios","sonar","monolith"),("android","sonar","monolith"),("android","classic","classic")];
    for ((platform,style,surface),key) in samples.into_iter().zip(["IOS","ANDROID","ANDROID_CLASSIC"]) {
      let mut c=prepare_db();
      let initial=if style=="classic" {portable_style("sonar","monolith")} else {portable_style("echo","echo")};
      let start=prepare(&c,"A","u",None,Some(initial)).unwrap();
      apply(&mut c,"A","u",None,start).unwrap();
      let raw=std::env::var_os(format!("SONAR_STYLE_RETURN_{key}"))
        .map(|path|std::fs::read(path).unwrap()).unwrap_or_else(||{
          json!(["sonarprefs",3,platform,[[STYLE,style],[SURFACE,surface]]]).to_string().into_bytes()
        });
      let document:Value=serde_json::from_slice(&raw).unwrap();
      assert_eq!(document[2],platform);
      let plan=prepare(&c,"A","u",None,Some(decode(&raw).unwrap())).unwrap();
      assert!(plan.rows.iter().any(|(k,_,v)|k=="appearance.style" && v==style));
      apply(&mut c,"A","u",None,plan).unwrap();
      let full=overlay::snapshot(&c,"A","u",None).unwrap();
      let back=decode(&export(&c,"A",&full).unwrap()).unwrap();
      assert_eq!(back[STYLE],style);
      assert_eq!(back[SURFACE],surface);
    }
  }
}
