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
pub async fn starter_artists_service(
  core: State<'_, Arc<Core>>, db: State<'_, Db>, source: String, connected: bool, expected_generation: u64,
) -> Res<Option<Value>> {
  let response = account::request(
    &core, &db.0, Method::PUT, "onboarding/artists/service",
    Some(json!({ "source": source, "connected": connected, "expectedGeneration": expected_generation })), true,
    std::time::Duration::from_secs(15),
  ).await;
  match response {
    Ok(value) => Ok(Some(value)),
    Err(account::CallError::Api(error)) if error.status == 409 => Ok(None),
    Err(error) => Err(error.into_front()),
  }
}

#[tauri::command]
pub async fn starter_artists_commit(
  core: State<'_, Arc<Core>>, db: State<'_, Db>, artists: Vec<Value>, connection_generation: Option<u64>,
) -> Res<Value> {
  let mut body = json!({ "artists": artists });
  if let Some(rev) = connection_generation { body["connectionGeneration"] = json!(rev); }
  account::call(&core, &db.0, Method::PUT, "onboarding/artists", Some(body), true).await
}

#[tauri::command]
pub async fn starter_artists_likes(core: State<'_, Arc<Core>>, source: String) -> Res<Vec<Track>> {
  crate::offline::guard()?;
  core.starter_likes(&source).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn starter_artists_remove(core: State<'_, Arc<Core>>, db: State<'_, Db>, source: String, artist_ref: String) -> Res<Value> {
  let valid = matches!(source.as_str(), "sc" | "ym" | "sp" | "yt") &&
    artist_ref.strip_prefix(&format!("{source}a:")).is_some_and(|id| {
      !id.is_empty() && id.len() <= 128 && id.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    });
  if !valid {
    return Err("Неизвестный исполнитель".into());
  }
  let path = format!("onboarding/artists/{source}?ref={artist_ref}");
  account::call(&core, &db.0, Method::DELETE, &path, None, true).await
}
