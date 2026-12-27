use crate::settings_portable as portable;
use std::sync::Mutex;
use tauri::{Emitter,Manager};
use super::settings_profile_codec::parse;

#[derive(Default)]
pub struct Inbox(Mutex<Option<String>>);
impl Inbox {
  pub fn new(args: impl Iterator<Item=String>) -> Self {let this=Self::default();this.put(args);this}
  fn put(&self,args: impl Iterator<Item=String>) -> bool {
    // Ссылка лишь открывает предпросмотр. Битый профиль тоже получит явную ошибку.
    let Some(value) = args.filter_map(|a| a.strip_prefix("sonar://settings/").map(|v| {
      if parse(v).is_some(){v.to_string()}else{String::new()}
    })).last() else{return false};
    *self.0.lock().unwrap_or_else(|e|e.into_inner())=Some(value);true
  }
}
pub fn offer(app:&tauri::AppHandle,args:impl Iterator<Item=String>){
  if app.state::<Inbox>().put(args){let _=app.emit_to("main","settings-profile:ready",());}
}
#[tauri::command]
pub fn take_settings_profile(window:tauri::WebviewWindow,state:tauri::State<'_,Inbox>)->Option<String>{
  if window.label()!="main"{return None}
  state.0.lock().unwrap_or_else(|e|e.into_inner()).take()
}
#[tauri::command]
pub fn apply_settings_profile(window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,raw:String,scope_token:String)->Result<Pairs,String>{
  if window.label()!="main"{return Err("invalid window".into())}
  let pairs=parse(&raw).ok_or("invalid settings profile")?.into_iter().map(|(k,v)|
    (k,if k=="appearance.animations"{serde_json::Value::Bool(v=="on")}else{serde_json::Value::String(v.to_string())})).collect::<Vec<_>>();
  PROFILE_REVIEWS.with_expected_owner(&scope_token,|scope|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let v2=overlay::read(store.settings_profile_database()?,scope)?;
    if pairs.iter().any(|(k,_)|v2.contains_key(*k)) { return Ok(false) }
    store.set_settings_profile(&pairs).map_err(|_|ProfileError::Unavailable)?;
    Ok(true)
  }).map_err(ipc_error).and_then(|done|if done {Ok(pairs.into_iter().map(|(key,value)|(key.to_owned(),value)).collect())}else{Err("profile_conflict".into())})
}
#[tauri::command]
pub async fn save_settings_profile(window:tauri::WebviewWindow,raw:String,title:String)->Result<Option<String>,String>{
  if window.label()!="main" || parse(&raw).is_none(){return Err("invalid settings profile".into())}
  crate::export::save_with_dialog(window,"Sonar Windows",crate::export::Format::SettingsProfile,&title,raw.into_bytes()).await
}

use crate::settings_profile_v2_codec::{self as v2, Pairs, ProfileError};
use crate::settings_profile_v2_overlay as overlay;
use crate::settings_profile_v2_scope::{Action, Reviews};
use crate::store::LOCAL_USER;
use serde::Serialize;
use serde_json::{Value,json};
use std::sync::{Arc,LazyLock};

pub(crate) static PROFILE_REVIEWS: LazyLock<Reviews> = LazyLock::new(Reviews::default);

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
pub struct ProfileV2Preview {
  token: String,
  rows: Vec<ProfileV2Row>,
  allow_partial: bool,
}

#[derive(Serialize)]
struct ProfileV2Row {
  key: String,
  label: &'static str,
  group: &'static str,
  before: Value,
  after: Value,
  #[serde(skip_serializing_if="Option::is_none")]
  blocked: Option<&'static str>,
}

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
pub struct ProfileV2Effective {
  values: Vec<(String,Value)>,
  scope_token:String,
  available:bool,
  #[serde(skip_serializing_if="Option::is_none")]
  accepted:Option<ProfileV2Accepted>,
}

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
struct ProfileV2Accepted {key:String,value:Value,local_only:bool}

fn in_main(window: &tauri::WebviewWindow) -> Result<(),String> {
  if window.label() == "main" { Ok(()) } else { Err(ProfileError::Unavailable.code().into()) }
}

fn ticket() -> Result<String,ProfileError> {
  let mut bytes=[0u8;16];
  getrandom::fill(&mut bytes).map_err(|_|ProfileError::Unavailable)?;
  Ok(bytes.iter().map(|b|format!("{b:02x}")).collect())
}

fn ipc_error(e:ProfileError) -> String { e.code().into() }

fn row(key:&str, before:Value, after:Value, blocked:Option<&'static str>) -> Option<ProfileV2Row> {
  let (label,group)=if key=="player.tempo.reverb" { ("Реверберация","audio") }
  else { let f=v2::field(key)?; (f.label,f.group) };
  Some(ProfileV2Row { key:key.into(),label,group,before,after,blocked })
}

fn reverb_part(value:Option<&Value>) -> Value {
  let value=value.and_then(|v|v2::native_value("player.tempo",v)).unwrap_or(Value::Null);
  json!([["reverb",value["reverb"]],["reverbOn",value["reverbOn"]]])
}

fn present(values:Pairs, scope_token:&str)->ProfileV2Effective {
  ProfileV2Effective { values:values.into_iter().filter_map(|(key,value)| {
    let val=v2::native_value(&key,&value)?;
    Some((key,val))
  }).collect(),scope_token:scope_token.into(),available:true,accepted:None }
}

/// Эти читаются нативно, а не только реактивными компонентами. Список намеренно короткий.
fn runtime_values(store:&crate::store::Store,overrides:&Pairs)->Pairs {
  const STATE:&[&str]=&["appearance.scale_window","appearance.scale_fullscreen","appearance.app_icon",
    "system.tray","system.power_saving","audio.sc_via_yandex","audio.fallback","audio.fallback_order","audio.quality","audio.yt_quality"];
  STATE.iter().filter_map(|&key|{
    let safe=overrides.get(key).cloned().or_else(||store.setting(key).ok().flatten().and_then(|v|v2::wire_from_base(key,&v)))
      .or_else(||v2::default_wire(key,None))?;
    Some((key.into(),safe))
  }).collect()
}

fn v1_snapshot(overrides:&Pairs,mut base:impl FnMut(&str)->Option<Value>)->Pairs {
  const PRESET_KEYS:[&str;8]=["wave.mode","wave.discovery","wave.track_language","wave.genre",
    "lyrics.size","lyrics.mode","lyrics.style","appearance.animations"];
  PRESET_KEYS.into_iter().filter_map(|key|{
    let val=overrides.get(key).cloned().or_else(||base(key).and_then(|v|v2::wire_from_base(key,&v)))
      .or_else(||v2::default_wire(key,None))?;
    Some((key.into(),val))
  }).collect()
}

#[tauri::command]
pub fn settings_profile_v1_snapshot(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,scope_token:Option<String>,
)->Result<Pairs,String>{
  in_main(&window)?;
  let read=|scope:Option<&str>|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let overrides=if let Some(scope)=scope {overlay::read(store.settings_profile_database()?,scope)?}else{Pairs::new()};
    Ok(v1_snapshot(&overrides,|key|store.setting(key).ok().flatten()))
  };
  // The bundled Copy action pins the renderer-observed native generation at the read.
  // Never fall back to another owner if that stamp is stale or no longer known.
  if let Some(expected)=scope_token {
    return PROFILE_REVIEWS.with_expected_owner(&expected,|scope|read(Some(scope))).map_err(ipc_error)
  }
  match PROFILE_REVIEWS.with_owner(|scope|read(Some(scope))) {
    // Legacy read-only callers without a stamp still use the original unscoped fallback.
    Err(ProfileError::Unavailable)=>read(None).map_err(ipc_error),
    result=>result.map_err(ipc_error),
  }
}

fn prepare_apply(conn:&rusqlite::Connection, scope:&str, language:Option<&str>, requested:&Pairs, token:String)
  -> Result<(Action,ProfileV2Preview),ProfileError> {
  let before=overlay::snapshot(conn,scope,LOCAL_USER,language)?;
  let mut plan=v2::plan_import(&before,requested)?;
  let quick="hotkeys.quick";
  let blocked_quick=if let Some(v)=plan.allowed.get(quick) && before.get(quick)!=Some(v)
     && overlay::quick_conflict(conn,LOCAL_USER,v)? { plan.allowed.remove(quick) }else{None};
  // Не создавать скрытых переопределений для значений, которых нет в списке изменений.
  plan.allowed.retain(|key,value|before.get(key)!=Some(value));
  let mut rows:Vec<_>=plan.allowed.iter().filter_map(|(key,after)| {
    row(key,before.get(key)?.clone(),after.clone(),None)
  }).collect();
  let allow_partial=!rows.is_empty() && (!plan.blocked.is_empty() || blocked_quick.is_some());
  for (key,after) in plan.blocked {
    let old=if key=="player.tempo.reverb" { reverb_part(before.get("player.tempo")) }
      else { before.get(&key).cloned().unwrap_or(Value::Null) };
    if let Some(r)=row(&key,old,after,Some("Только с Sonar Deep")) { rows.push(r) }
  }
  if let Some(after)=blocked_quick && let Some(r)=row(quick,before[quick].clone(),after,Some("Сочетание уже назначено")) {
    rows.push(r)
  }
  let relevant=plan.allowed.keys().filter_map(|k|Some((k.clone(),before.get(k)?.clone()))).collect();
  Ok((Action::Apply { values:plan.allowed,before:relevant },ProfileV2Preview {token,rows,allow_partial}))
}

fn confirm_apply(conn:&mut rusqlite::Connection, scope:&str, language:Option<&str>, action:Action) -> Result<Pairs,ProfileError> {
  match action {
    Action::Portable(plan) => portable::apply(conn,scope,LOCAL_USER,language,*plan),
    Action::Apply {values,before} => {
      let now=overlay::snapshot(conn,scope,LOCAL_USER,language)?;
      if before.iter().any(|(key,v)|now.get(key)!=Some(v)) { return Err(ProfileError::Stale) }
      if let Some(v)=values.get("hotkeys.quick") && now.get("hotkeys.quick")!=Some(v)
        && overlay::quick_conflict(conn,LOCAL_USER,v)? { return Err(ProfileError::Stale) }
      let checked=v2::plan_import(&now,&values)?;
      if !checked.blocked.is_empty() || checked.allowed!=values { return Err(ProfileError::Stale) }
      if values.is_empty() { return Err(ProfileError::Invalid) }
      overlay::apply(conn,scope,LOCAL_USER,language,&values)
    }
    Action::Clear {before,base} => {
      if overlay::read(conn,scope)?!=before { return Err(ProfileError::Stale) }
      let now=overlay::read_base(conn,LOCAL_USER,language)?;
      if base.iter().any(|(key,value)|now.get(key)!=Some(value)) {return Err(ProfileError::Stale)}
      overlay::clear(conn,scope)
    }
  }
}

#[tauri::command]
pub fn preview_settings_profile_v2(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,bytes:Vec<u8>,scope_token:String,language_default:Option<String>,
) -> Result<ProfileV2Preview,String> {
  in_main(&window)?;
  let requested=match v2::parse(&bytes) {
    Ok(pairs)=>Ok(pairs),
    Err(ProfileError::Invalid)=>Err(portable::decode(&bytes).map_err(ipc_error)?),
    Err(e)=>return Err(ipc_error(e)),
  };
  let token=ticket().map_err(ipc_error)?;
  PROFILE_REVIEWS.prepare(&scope_token,token.clone(),language_default.clone(),|scope|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let conn=store.settings_profile_database()?;
    match requested {
      Ok(pairs)=>prepare_apply(conn,scope,language_default.as_deref(),&pairs,token),
      Err(input)=>prepare_portable(conn,scope,language_default.as_deref(),Some(input),token),
    }
  }).map_err(ipc_error)
}

fn prepare_portable(conn:&rusqlite::Connection,scope:&str,lang:Option<&str>,input:Option<Pairs>,token:String)
    ->Result<(Action,ProfileV2Preview),ProfileError> {
  let plan=portable::prepare(conn,scope,LOCAL_USER,lang,input)?;
  let rows=plan.rows.iter().map(|(k,from,to)|row(k,from.clone(),to.clone(),None)
    .unwrap_or_else(||ProfileV2Row {key:k.clone(),label:"Сохранится для других устройств",group:"portable",
      before:from.clone(),after:to.clone(),blocked:None})).collect();
  Ok((Action::Portable(Box::new(plan)),ProfileV2Preview {token,rows,allow_partial:false}))
}

#[tauri::command]
pub fn preview_portable_undo(window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,
  scope_token:String,language_default:Option<String>)->Result<ProfileV2Preview,String>{
  in_main(&window)?;
  let token=ticket().map_err(ipc_error)?;
  PROFILE_REVIEWS.prepare(&scope_token,token.clone(),language_default.clone(),|scope|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    prepare_portable(store.settings_profile_database()?,scope,language_default.as_deref(),None,token)
  }).map_err(ipc_error)
}

#[tauri::command]
pub fn preview_reset_settings_profile_v2(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,scope_token:String,language_default:Option<String>,
) -> Result<ProfileV2Preview,String> {
  in_main(&window)?;
  let token=ticket().map_err(ipc_error)?;
  PROFILE_REVIEWS.prepare(&scope_token,token.clone(),language_default.clone(),|scope|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let conn=store.settings_profile_database()?;
    let before=overlay::read(conn,scope)?;
    let mut base=overlay::read_base(conn,LOCAL_USER,language_default.as_deref())?;
    base.retain(|key,_|before.contains_key(key));
    let rows=before.iter().filter_map(|(key,old)|row(key,old.clone(),base.get(key)?.clone(),None)).collect();
    Ok((Action::Clear { before,base },ProfileV2Preview { token,rows,allow_partial:false }))
  }).map_err(ipc_error)
}

#[tauri::command]
pub fn cancel_settings_profile_v2(window:tauri::WebviewWindow,token:String)->Result<(),String> {
  in_main(&window)?;
  PROFILE_REVIEWS.cancel(&token).map_err(ipc_error)
}

#[tauri::command]
pub fn apply_settings_profile_v2(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,core:tauri::State<'_,Arc<crate::services::Core>>,token:String,
) -> Result<ProfileV2Effective,String> {
  in_main(&window)?;
  PROFILE_REVIEWS.confirm_scoped(&token,|scope,scope_token,action,language|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let values=confirm_apply(store.settings_profile_database()?,scope,language,action)?;
    let native=runtime_values(&store,&values);
    drop(store);
    crate::commands::apply_profile_runtime(&window,core.inner(),&native);
    Ok(present(values,scope_token))
  }).map_err(ipc_error)
}

fn refresh_runtime_owner(
  window:&tauri::WebviewWindow,db:&crate::commands::Db,core:&Arc<crate::services::Core>,
)->Result<ProfileV2Effective,ProfileError> {
  PROFILE_REVIEWS.with_runtime_owner(|scope,scope_token|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let values=if let Some(scope)=scope {overlay::read(store.settings_profile_database()?,scope)?}else{Pairs::new()};
    let native=runtime_values(&store,&values);
    drop(store);
    // Даже при Unknown немедленно возвращаем только базовые настройки установки.
    // Это не разрешает экспорт/импорт и не назначает область Guest.
    crate::commands::apply_profile_runtime(window,core,&native);
    let mut result=present(values,scope_token);
    result.available=scope.is_some();
    Ok(result)
  })
}

#[tauri::command]
pub fn settings_profile_v2_effective(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,core:tauri::State<'_,Arc<crate::services::Core>>,
) -> Result<ProfileV2Effective,String> {
  in_main(&window)?;
  refresh_runtime_owner(&window,db.inner(),core.inner()).map_err(ipc_error)
}

pub(crate) fn install_scope_updates(app:&tauri::AppHandle) {
  let app=app.clone();
  PROFILE_REVIEWS.on_change(move||{
    crate::local::queue::clear(&app);
    let target=app.clone();
    let _=app.run_on_main_thread(move||{
      let (Some(window),Some(db),Some(core))=(target.get_webview_window("main"),
        target.try_state::<crate::commands::Db>(),target.try_state::<Arc<crate::services::Core>>()) else {return};
      // Ничего из прежней области не захватывать. Даже если было несколько переходов,
      // читаем последние данные под guard. В событии только счётчик поколения.
      let stamp=refresh_runtime_owner(&window,db.inner(),core.inner()).map(|r|r.scope_token)
        .or_else(|_|PROFILE_REVIEWS.with_runtime_owner(|_,token|Ok(token.to_owned())));
      if let Ok(stamp)=stamp {let _=target.emit_to("main","settings-profile-v2:scope-invalidated",stamp);}
    });
  });
}

#[tauri::command]
pub fn set_profile_v2_preference(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,core:tauri::State<'_,Arc<crate::services::Core>>,
  scope_token:String,key:String,value:Value,
) -> Result<ProfileV2Effective,String> {
  in_main(&window)?;
  PROFILE_REVIEWS.with_scoped_owner(|scope,current_token|{
    if current_token!=scope_token {return Err(ProfileError::Stale)}
    // Этот IPC существует для ручной правки уже перенесенного значения. Сырые объекты не передаем в БД.
    let wire=v2::wire_from_base(&key,&value).ok_or(ProfileError::Invalid)?;
    let value=v2::native_value(&key,&wire).ok_or(ProfileError::Invalid)?;
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let edited=overlay::manual_setting(store.settings_profile_database()?,scope,LOCAL_USER,&key,&value,crate::store::now_ms())?;
    if !edited.local_only {
      store.backup_settings();
      let native=runtime_values(&store,&edited.values);
      drop(store);
      crate::commands::apply_profile_runtime(&window,core.inner(),&native);
    }
    let mut result=present(edited.values,current_token);
    result.accepted=Some(ProfileV2Accepted {key,value,local_only:edited.local_only});
    Ok(result)
  }).map_err(ipc_error)
}

#[tauri::command]
pub async fn save_settings_profile_v2(
  window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,title:String,scope_token:String,language_default:Option<String>,portable:Option<bool>,
) -> Result<Option<String>,String> {
  in_main(&window)?;
  let raw=PROFILE_REVIEWS.with_expected_owner(&scope_token,|scope|{
    let mut store=db.0.lock().map_err(|_|ProfileError::Unavailable)?;
    let current=overlay::snapshot(store.settings_profile_database()?,scope,LOCAL_USER,language_default.as_deref())?;
    if portable==Some(true) { portable::export(store.settings_profile_database()?,scope,&current) }
    else { v2::encode(&current) }
  }).map_err(ipc_error)?;
  crate::export::save_with_dialog(window,"Sonar Windows",crate::export::Format::SettingsProfile,&title,raw).await
}

#[cfg(test)]
mod tests_v2 {
  use super::*;
  use rusqlite::{Connection,params};

  fn preview_db()->Connection {
    let conn=Connection::open_in_memory().unwrap();
    conn.execute(
      "CREATE TABLE settings(user_id TEXT NOT NULL,key TEXT NOT NULL,value_json TEXT NOT NULL, PRIMARY KEY(user_id,key))",[],
    ).unwrap();
    overlay::init(&conn).unwrap();
    conn
  }

  #[test]
  fn short_preset_accessor_only_reads_its_eight_known_fields() {
    let mut asked=Vec::new();
    let overrides=Pairs::from([("lyrics.size".into(),json!("XL")),("obs.token".into(),json!("never"))]);
    let snapshot=v1_snapshot(&overrides,|key|{asked.push(key.to_owned());None});
    assert_eq!(snapshot.len(),8);
    assert_eq!(snapshot["lyrics.size"],"XL");
    assert!(!snapshot.contains_key("obs.token"));
    assert_eq!(asked.len(),7);
    assert!(asked.iter().all(|key|key.starts_with("wave.") || key.starts_with("lyrics.") || key=="appearance.animations"));
  }

  #[test]
  fn only_reviewed_changes_can_create_local_overrides() {
    let mut conn=preview_db();
    let request=Pairs::from([("appearance.mode".into(),json!("light")),("lyrics.size".into(),json!("L")),
      ("appearance.app_icon".into(),json!("black"))]);
    let (action,preview)=prepare_apply(&conn,"guest",None,&request,"one".into()).unwrap();
    assert_eq!(preview.rows.len(),1);
    assert_eq!(preview.rows[0].key,"appearance.mode");
    let values=confirm_apply(&mut conn,"guest",None,action).unwrap();
    assert_eq!(values,Pairs::from([("appearance.mode".into(),json!("light"))]));
    let (unchanged,preview)=prepare_apply(&conn,"guest",None,&request,"two".into()).unwrap();
    assert!(preview.rows.is_empty());
    assert_eq!(confirm_apply(&mut conn,"guest",None,unchanged),Err(ProfileError::Invalid));
    assert_eq!(overlay::read(&conn,"guest").unwrap(),values);
  }

  #[test]
  fn reset_respects_changed_base_even_when_override_was_not_touched() {
    let mut conn=preview_db();
    let before=overlay::apply(&mut conn,"guest",LOCAL_USER,None,&Pairs::from([("appearance.mode".into(),json!("light"))])).unwrap();
    let base=Pairs::from([("appearance.mode".into(),json!("dark"))]);
    conn.execute("INSERT INTO settings VALUES(?1,'appearance.mode','\"system\"')",[LOCAL_USER]).unwrap();
    assert_eq!(confirm_apply(&mut conn,"guest",None,Action::Clear{before,base}),Err(ProfileError::Stale));
    assert_eq!(overlay::read(&conn,"guest").unwrap()["appearance.mode"],"light");
  }

  #[test]
  fn quick_collision_before_preview_or_arriving_during_confirm_never_rebinds() {
    let mut conn=preview_db();
    let request=Pairs::from([("appearance.mode".into(),json!("light")),("hotkeys.quick".into(),json!("Ctrl+Alt+KeyS"))]);
    let (review,window)=prepare_apply(&conn,"guest",None,&request,"one".into()).unwrap();
    assert!(window.allow_partial && window.rows.iter().any(|r|r.key=="hotkeys.quick" && r.blocked.is_some()));
    assert!(!confirm_apply(&mut conn,"guest",None,review).unwrap().contains_key("hotkeys.quick"));
    let request=Pairs::from([("appearance.mode".into(),json!("system")),("hotkeys.quick".into(),json!("Ctrl+KeyP"))]);
    let (review,window)=prepare_apply(&conn,"guest",None,&request,"two".into()).unwrap();
    assert!(window.rows.iter().all(|r|r.blocked.is_none()));
    let map=json!({"window":"Ctrl+KeyP"}).to_string();
    conn.execute("INSERT INTO settings VALUES(?1,'hotkeys.map',?2)",params![LOCAL_USER,map]).unwrap();
    assert_eq!(confirm_apply(&mut conn,"guest",None,review),Err(ProfileError::Stale));
    assert_eq!(overlay::read(&conn,"guest").unwrap()["appearance.mode"],"light");
  }

  #[test]
  fn preview_then_manual_reverb_change_does_not_restore_stale_locked_values() {
    let mut conn=Connection::open_in_memory().unwrap();
    conn.execute(
      "CREATE TABLE settings(user_id TEXT NOT NULL,key TEXT NOT NULL,value_json TEXT NOT NULL, PRIMARY KEY(user_id,key))",[],
    ).unwrap();
    overlay::init(&conn).unwrap();
    let tempo=v2::wire_from_base("player.tempo",&json!({"rate":1.15,"pitch":-1.0,"reverb":0.65,"reverbOn":true})).unwrap();
    let input=Pairs::from([("player.tempo".into(),tempo),("appearance.mode".into(),json!("light")),("audio.space".into(),json!(8))]);
    let (review,window)=prepare_apply(&conn,"guest",None,&input,"local".into()).unwrap();
    assert!(window.allow_partial);
    assert_eq!(window.rows.iter().filter(|r|r.blocked.is_some()).count(),2);
    conn.execute("INSERT INTO settings VALUES(?1,'player.tempo',?2)",params![LOCAL_USER,json!({"reverb":0.5,"reverbOn":true}).to_string()]).unwrap();
    assert_eq!(confirm_apply(&mut conn,"guest",None,review),Err(ProfileError::Stale));
    assert!(overlay::read(&conn,"guest").unwrap().is_empty());
    let (fresh,_)=prepare_apply(&conn,"guest",None,&input,"local2".into()).unwrap();
    let result=confirm_apply(&mut conn,"guest",None,fresh).unwrap();
    assert_eq!(present(result,"test-token").values.iter().find(|(k,_)|k=="player.tempo").unwrap().1["reverb"],0.5);
    assert!(overlay::read(&conn,"guest").unwrap().get("audio.space").is_none());
  }
}
