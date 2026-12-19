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
pub fn apply_settings_profile(window:tauri::WebviewWindow,db:tauri::State<'_,crate::commands::Db>,raw:String)->Result<(),String>{
  if window.label()!="main"{return Err("invalid window".into())}
  let pairs=parse(&raw).ok_or("invalid settings profile")?.into_iter().map(|(k,v)|
    (k,if k=="appearance.animations"{serde_json::Value::Bool(v=="on")}else{serde_json::Value::String(v.to_string())})).collect::<Vec<_>>();
  let mut store=db.0.lock().map_err(|_|"settings unavailable")?;
  store.set_settings_profile(&pairs).map_err(|e|e.to_string())
}
#[tauri::command]
pub async fn save_settings_profile(window:tauri::WebviewWindow,raw:String,title:String)->Result<Option<String>,String>{
  if window.label()!="main" || parse(&raw).is_none(){return Err("invalid settings profile".into())}
  crate::export::save_with_dialog(window,"Sonar Windows",crate::export::Format::SettingsProfile,&title,raw.into_bytes()).await
}
