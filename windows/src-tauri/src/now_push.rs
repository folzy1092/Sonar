//! «Сейчас играет» на сервере (SERVER_PROMPT этап 5, API.md §5 и §7): каждое сохранение состояния плеера
//! уходит `PUT /player/state` вместе с названием трека — из этого сервер собирает `GET /oauth/now` для selfbot.
//! Таблицу `tracks` на сервере наполняют только серверные записи и синк, поэтому название, артист и обложка едут в `track`.
use std::sync::Arc;

use serde_json::{json, Value};
use tauri::{AppHandle, Manager};

use crate::commands::Db;
use crate::providers::Track;
use crate::services::Core;
use crate::store::PlayerState;

/// Очередь серверу — окном вокруг текущего трека: длинный плейлист иначе не влезет в 64 КБ `PlayerState`.
const QUEUE_BEFORE: usize = 50;
const QUEUE_MAX: usize = 200;

/// Отправки по очереди (tokio-мьютекс честный): старое состояние не перетрёт новое.
static SENDING: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// Ссылку серверу шлём только https: сервер всё равно отбросит остальное, а клиентский мусор — лишние байты.
fn https_url(t: &Track) -> Option<&str> {
  t.url.as_deref().filter(|u| u.starts_with("https://"))
}

/// `played` для `PUT /player/state`: звук идёт с другого сервиса (фолбэк). `alias_ref` — ref замены, `alias` — её карточка
/// из кэша треков (если есть): ссылка берётся из `Track.url`, из id адрес не строим. Сервис — тот же ключ, что префикс ref.
pub fn played(alias_ref: &str, alias: Option<&Track>) -> Option<Value> {
  use crate::providers::registry::{parse_ref, RefKind};
  let id = parse_ref(alias_ref).filter(|(_, k)| *k == RefKind::Track).map(|(s, _)| s.id)?;
  let mut out = json!({ "source": id.as_str() });
  if let Some(url) = alias.filter(|a| a.ref_ == alias_ref).and_then(https_url) {
    out["url"] = json!(url);
  }
  Some(out)
}

/// Тело `PUT /player/state`: состояние с окном очереди и `track` (если трек есть в кэше).
/// Длительность — из кэша, нет там — какую знает плеер (`player_duration_ms`); неизвестна — поля нет вовсе,
/// как и пустой обложки: бот должен видеть «не знаю», а не 0 (docs/NOW_ACCURACY_PROMPT.md §2).
pub fn body(state: &PlayerState, track: Option<&Track>, player_duration_ms: Option<u64>) -> Value {
  let index = state.queue_index.and_then(|i| usize::try_from(i).ok()).filter(|&i| i < state.queue.len());
  let start = index.map_or(0, |i| i.saturating_sub(QUEUE_BEFORE));
  let queue: Vec<&String> = state.queue.iter().skip(start).take(QUEUE_MAX).collect();
  let mut out = json!({
    "device_id": state.device_id,
    "ref": state.ref_,
    "context": state.context,
    "is_playing": state.is_playing,
    "position_ms": state.position_ms,
    "queue": queue,
    "queue_index": index.map(|i| (i - start) as i64),
    // вся длина очереди — другое устройство напишет «и ещё N треков» про то, что в окно не влезло
    "queue_total": state.queue.len(),
    "shuffle": state.shuffle,
    "repeat": state.repeat,
    "client_ts": state.client_ts,
  });
  if let Some(t) = track.filter(|t| Some(&t.ref_) == state.ref_.as_ref()) {
    let mut card = json!({ "title": t.title, "artist": t.artist });
    if let Some(cover) = t.cover_url.as_deref().filter(|c| !c.is_empty()) {
      card["cover_url"] = json!(cover);
    }
    // каноническая ссылка выбранного трека — только та, что дал сервис (`Track.url`)
    if let Some(url) = https_url(t) {
      card["url"] = json!(url);
    }
    if let Some(ms) = Some(t.duration_ms).filter(|&ms| ms > 0).or(player_duration_ms.filter(|&ms| ms > 0)) {
      card["duration_ms"] = json!(ms);
    }
    // альбом — для чарта альбомов на сервере (charts.py); пустой не шлём
    if let Some(a) = t.album.as_ref().filter(|a| !a.ref_.is_empty() && !a.title.trim().is_empty()) {
      card["album"] = json!({ "ref": a.ref_, "title": a.title });
    }
    out["track"] = card;
  }
  out
}

/// Отправить в фоне. Не вошли в аккаунт или офлайн — молча ничего; сбой сети — только в журнал, без значений.
pub fn spawn(app: AppHandle, state: PlayerState, player_duration_ms: Option<u64>, session: String) {
  if crate::offline::is_on() || crate::sync::configured(&app.state::<Db>().0).is_none() {
    return;
  }
  tauri::async_runtime::spawn(async move {
    let _turn = SENDING.lock().await;
    let db = &app.state::<Db>().0;
    if crate::sync::matching_session(db).as_ref() != Some(&session) { return; }
    let core = app.state::<Arc<Core>>().inner().clone();
    let track = state.ref_.as_ref().and_then(|r| db.lock().unwrap().tracks(std::slice::from_ref(r)).ok()?.into_iter().next());
    let mut body = body(&state, track.as_ref(), player_duration_ms);
    // звук идёт с другого сервиса — какого и откуда (замена уже в кэше треков: `stream_url` кладёт её туда)
    let routed = state.ref_.as_deref().and_then(|r| core.fallback.routed_ref(r));
    if let Some(alias_ref) = routed {
      let alias = db.lock().unwrap().tracks(std::slice::from_ref(&alias_ref)).ok().and_then(|t| t.into_iter().next());
      if let Some(p) = played(&alias_ref, alias.as_ref()) {
        body["played"] = p;
      }
    }
    if let Err(e) = crate::account::scoped_request(&core, db, reqwest::Method::PUT, "player/state", Some(body), &session).await {
      log::debug!("«сейчас играет» на сервер не ушло: {e}");
      crate::account::notify_ended(&app, &e);
    }
  });
}

#[cfg(test)]
mod tests {
  use super::*;

  fn state(queue: usize, index: Option<i64>) -> PlayerState {
    PlayerState {
      device_id: None,
      ref_: Some("sc:1".into()),
      context: Some("favorites".into()),
      is_playing: true,
      position_ms: 1000,
      queue: (0..queue).map(|i| format!("sc:{i}")).collect(),
      queue_index: index,
      shuffle: false,
      repeat: "off".into(),
      client_ts: 7,
    }
  }

  fn track(r: &str) -> Track {
    serde_json::from_value(json!({
      "ref": r, "title": "море стало моим домом.", "artist": "одиссея", "artists": [], "album": null,
      "duration_ms": 123000, "cover_url": "https://i1.sndcdn.com/a.png", "url": null, "explicit": false, "available": true
    }))
    .unwrap()
  }

  #[test]
  fn adds_track_of_current_ref_only() {
    let b = body(&state(3, Some(1)), Some(&track("sc:1")), None);
    assert_eq!(b["track"]["title"], "море стало моим домом.");
    assert_eq!(b["track"]["duration_ms"], 123000);
    assert_eq!(b["ref"], "sc:1");
    assert!(body(&state(3, Some(1)), Some(&track("sc:2")), None).get("track").is_none(), "чужой трек не подписываем");
    assert!(body(&state(3, Some(1)), None, Some(5000)).get("track").is_none());
  }

  #[test]
  fn unknown_duration_and_cover_are_omitted_not_zero() {
    let bare = Track { duration_ms: 0, cover_url: None, ..track("sc:1") };
    let b = body(&state(3, Some(1)), Some(&bare), None);
    assert!(b["track"].get("duration_ms").is_none(), "0 не шлём: {b}");
    assert!(b["track"].get("cover_url").is_none());
    assert_eq!(b["track"]["title"], "море стало моим домом.");
    let b = body(&state(3, Some(1)), Some(&Track { cover_url: Some(String::new()), ..bare.clone() }), Some(0));
    assert!(b["track"].get("cover_url").is_none() && b["track"].get("duration_ms").is_none());
    let b = body(&state(3, Some(1)), Some(&bare), Some(201_500));
    assert_eq!(b["track"]["duration_ms"], 201_500, "нет в кэше — берём из плеера");
    let b = body(&state(3, Some(1)), Some(&track("sc:1")), Some(1));
    assert_eq!(b["track"]["duration_ms"], 123000, "кэш важнее плеера");
  }

  #[test]
  fn album_goes_with_card_when_known() {
    assert!(body(&state(3, Some(1)), Some(&track("sc:1")), None)["track"].get("album").is_none());
    let with = Track {
      album: Some(crate::providers::AlbumRef { ref_: "scalb:7".into(), title: "дом".into() }),
      ..track("sc:1")
    };
    let b = body(&state(3, Some(1)), Some(&with), None);
    assert_eq!(b["track"]["album"], json!({ "ref": "scalb:7", "title": "дом" }));
    let blank = Track { album: Some(crate::providers::AlbumRef { ref_: "scalb:7".into(), title: " ".into() }), ..track("sc:1") };
    assert!(body(&state(3, Some(1)), Some(&blank), None)["track"].get("album").is_none());
  }

  #[test]
  fn track_url_goes_only_when_known_and_https() {
    assert!(body(&state(3, Some(1)), Some(&track("sc:1")), None)["track"].get("url").is_none());
    let with = |u: &str| Track { url: Some(u.into()), ..track("sc:1") };
    let b = body(&state(3, Some(1)), Some(&with("https://soundcloud.com/odissea/more")), None);
    assert_eq!(b["track"]["url"], "https://soundcloud.com/odissea/more");
    assert!(body(&state(3, Some(1)), Some(&with("http://soundcloud.com/a/b")), None)["track"].get("url").is_none());
    assert!(body(&state(3, Some(1)), Some(&with("")), None)["track"].get("url").is_none());
    assert!(body(&state(3, Some(1)), Some(&track("sc:1")), None).get("played").is_none(), "без фолбэка played нет");
  }

  #[test]
  fn played_names_service_and_url_of_replacement() {
    let twin = Track { url: Some("https://music.yandex.ru/album/5/track/2".into()), ..track("ym:2") };
    assert_eq!(
      played("ym:2", Some(&twin)),
      Some(json!({ "source": "ym", "url": "https://music.yandex.ru/album/5/track/2" }))
    );
    assert_eq!(played("ym:2", Some(&track("ym:2"))), Some(json!({ "source": "ym" })), "ссылки нет — только сервис");
    assert_eq!(played("yt:9", None), Some(json!({ "source": "yt" })));
    assert_eq!(played("ym:2", Some(&Track { url: Some("https://x.y/z".into()), ..track("ym:3") })), Some(json!({ "source": "ym" })), "чужая карточка не подходит");
    assert_eq!(played("мусор", None), None);
    assert_eq!(played("scalb:7", None), None, "не трек — не играет");
  }

  #[test]
  fn long_queue_is_cut_around_current() {
    let b = body(&state(1000, Some(500)), None, None);
    let q = b["queue"].as_array().unwrap();
    assert_eq!(q.len(), QUEUE_MAX);
    assert_eq!(q[0], "sc:450");
    assert_eq!(b["queue_index"], 50);
    assert_eq!(q[50], "sc:500");
    assert_eq!(b["queue_total"], 1000);
    let short = body(&state(3, Some(2)), None, None);
    assert_eq!(short["queue"].as_array().unwrap().len(), 3);
    assert_eq!(short["queue_index"], 2);
    assert!(body(&state(3, Some(9)), None, None)["queue_index"].is_null(), "индекс за очередью — без индекса");
  }
}
