use crate::{account, commands::Db, providers::Track, services::Core};
use reqwest::Method;
use serde_json::{json, Value};
use std::sync::Arc;
use tauri::State;
type Res<T> = Result<T, String>;

#[tauri::command]
pub async fn starter_artists_state(core: State<'_, Arc<Core>>, db: State<'_, Db>) -> Res<Value> {
  account::call(&core, &db.0, Method::GET, "onboarding/artists", None, true).await
}

#[tauri::command]
pub async fn starter_artists_service(core: State<'_, Arc<Core>>, db: State<'_, Db>, source: String, connected: bool) -> Res<Value> {
  account::call(
    &core, &db.0, Method::PUT, "onboarding/artists/service", Some(json!({ "source": source, "connected": connected })), true,
  ).await
}

#[tauri::command]
pub async fn starter_artists_commit(core: State<'_, Arc<Core>>, db: State<'_, Db>, artists: Vec<Value>) -> Res<Value> {
  account::call(&core, &db.0, Method::PUT, "onboarding/artists", Some(json!({ "artists": artists })), true).await
}

#[tauri::command]
pub async fn starter_artists_likes(core: State<'_, Arc<Core>>, source: String) -> Res<Vec<Track>> {
  crate::offline::guard()?;
  core.starter_likes(&source).await.map_err(|e| e.to_string())
}
