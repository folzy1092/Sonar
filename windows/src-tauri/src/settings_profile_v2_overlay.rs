//! У локальных профилей нет rev. Эти функции не вызывают обычную запись настроек / синк / backup.
use crate::settings_profile_v2_codec::{self as codec, FIELDS, Pairs, ProfileError};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};

const CREATE: &str = "CREATE TABLE IF NOT EXISTS settings_profile_overrides (
  scope TEXT NOT NULL, key TEXT NOT NULL, wire_json TEXT NOT NULL,
  PRIMARY KEY(scope,key)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS settings_portable(scope TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID";

fn storage<T>(result: rusqlite::Result<T>) -> Result<T, ProfileError> {
  result.map_err(|_| ProfileError::Unavailable)
}

pub(crate) fn init(conn: &Connection) -> Result<(), ProfileError> {
  storage(conn.execute_batch(CREATE))
}

pub(crate) fn read(conn: &Connection, scope: &str) -> Result<Pairs, ProfileError> {
  storage(load_overrides(conn,scope))
}

fn load_overrides(conn: &Connection, scope: &str) -> rusqlite::Result<Pairs> {
  let mut stmt=conn.prepare_cached("SELECT key, wire_json FROM settings_profile_overrides WHERE scope=?1")?;
  let rows=stmt.query_map([scope], |row| Ok((row.get::<_,String>(0)?,row.get::<_,String>(1)?)))?;
  let mut values=Pairs::new();
  for row in rows {
    let (key,raw)=row?;
    if let Ok(value)=serde_json::from_str::<Value>(&raw)
      && codec::valid_wire(&key,&value) && !codec::fixed_preference(&key) {
      let value=codec::canonical_wire(&key,value);
      values.insert(key,value);
    }
  }
  Ok(values)
}

pub(crate) fn read_base(conn: &Connection, local_user: &str, language: Option<&str>) -> Result<Pairs,ProfileError> {
  load_base(conn,local_user,language)
}

fn load_base(conn: &Connection, local_user: &str, language: Option<&str>) -> Result<Pairs,ProfileError> {
  // Indexed lookup per key. A profile never asks SQLite to return secrets or unrelated records.
  let mut stmt=storage(conn.prepare_cached("SELECT value_json FROM settings WHERE user_id=?1 AND key=?2"))?;
  let mut result=Pairs::new();
  for f in FIELDS {
    let mut get=|key|storage(stmt.query_row(params![local_user,key],|r|r.get::<_,String>(0)).optional());
    let base=get(f.key)?;
    let saved=base.as_deref().and_then(|b|serde_json::from_str::<Value>(b).ok());
    if let Some(v)=saved.as_ref().and_then(Value::as_array) {
      let max=match f.key {"appearance.custom_styles"=>codec::MAX_CUSTOM_STYLES,"audio.eq_presets"=>codec::MAX_EQ_PRESETS,_=>usize::MAX};
      if v.len()>max {return Err(ProfileError::TooLarge)}
    }
    let mut value=saved.as_ref().and_then(|v|codec::wire_from_base(f.key,v));
    if value.is_none() && saved.as_ref().is_some_and(|v|!v.is_null())
      && matches!(f.key,"appearance.custom_styles"|"audio.eq_presets") {
      // Не выдаем неполную коллекцию или пустую вместо пользовательских пресетов.
      // Список поврежден или содержит непереносимую запись; пользователь увидит ошибку.
      return Err(ProfileError::Invalid)
    }
    if value.is_none() && f.key=="player.tempo" && saved.as_ref().is_none_or(|v|!v.is_object()) {
      // Старый переключатель влиял на слышимую скорость. Это единственный legacy-источник
      // этой настройки; player.speed_mode сам никогда не попадает в профиль.
      let mode=get("player.speed_mode")?.and_then(|v|serde_json::from_str::<String>(&v).ok());
      let rate=match mode.as_deref() {Some("slowed")=>Some(0.8),Some("speed")=>Some(1.25),_=>None};
      value=rate.and_then(|rate|codec::wire_from_base(f.key,&json!({"rate":rate})));
    }
    if let Some(value)=value.or_else(||codec::default_wire(f.key,language)) {result.insert(f.key.to_owned(),value);}
  }
  if let Some(key)=result.get("appearance.style").and_then(Value::as_str).and_then(|v|v.strip_prefix("custom:"))
    && !result.get("appearance.custom_styles").and_then(Value::as_array).is_some_and(|a|a.iter().any(|entry|entry[0]==key)) {
    result.insert("appearance.style".into(),json!("custom"));
  }
  Ok(result)
}

pub(crate) fn snapshot(conn: &Connection, scope: &str, local_user: &str, language: Option<&str>) -> Result<Pairs,ProfileError> {
  let mut effective=read_base(conn,local_user,language)?;
  effective.extend(read(conn,scope)?);
  codec::validate_effective(&effective)?;
  Ok(effective)
}

/// Перекрыть только подтвержденные поля. Проверка полного эффективного набора и запись проходят
/// в одной транзакции; вызывающий уже держит guard актуального аккаунта.
pub(crate) fn apply(conn: &mut Connection, scope: &str, local_user: &str, language: Option<&str>, values: &Pairs) -> Result<Pairs,ProfileError> {
  if values.is_empty() || values.iter().any(|(k,v)| !codec::valid_wire(k,v)) { return Err(ProfileError::Invalid) }
  let tx=storage(conn.transaction())?;
  let mut overrides=storage(load_overrides(&tx,scope))?;
  overrides.extend(values.iter().filter(|(key,_)|!codec::fixed_preference(key)).map(|(key,value)|(key.clone(),value.clone())));
  let mut effective=load_base(&tx,local_user,language)?;
  effective.extend(overrides.clone());
  codec::validate_effective(&effective)?;
  {
    let mut write=storage(tx.prepare_cached(
      "INSERT INTO settings_profile_overrides(scope,key,wire_json) VALUES(?1,?2,?3)
        ON CONFLICT(scope,key) DO UPDATE SET wire_json=excluded.wire_json"
    ))?;
    for (key,value) in values {
      if codec::fixed_preference(key) { continue }
      storage(write.execute(params![scope,key,value.to_string()]))?;
    }
  }
  storage(tx.commit())?;
  Ok(overrides)
}

pub(crate) fn clear(conn: &Connection, scope: &str) -> Result<Pairs,ProfileError> {
  storage(conn.execute("DELETE FROM settings_profile_overrides WHERE scope=?1",[scope]))?;
  Ok(Pairs::new())
}

pub(crate) fn clear_key(conn: &Connection, scope: &str, key: &str) -> Result<(),ProfileError> {
  if codec::field(key).is_none() { return Ok(()) }
  storage(conn.execute("DELETE FROM settings_profile_overrides WHERE scope=?1 AND key=?2",params![scope,key]))?;
  Ok(())
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::settings_profile_v2_codec::{encode,parse};

  fn setup() -> Connection {
    let db=Connection::open_in_memory().unwrap();
    db.execute_batch("CREATE TABLE settings(user_id TEXT NOT NULL,key TEXT NOT NULL,value_json TEXT NOT NULL,rev INTEGER NOT NULL,client_ts INTEGER DEFAULT 0,
       PRIMARY KEY(user_id,key)); CREATE TABLE sync_rev(id INTEGER PRIMARY KEY,value INTEGER);
       INSERT INTO sync_rev VALUES(1,17);
       INSERT INTO settings(user_id,key,value_json,rev) VALUES('local','obs.token','private sentinel not even JSON',17);
       INSERT INTO settings(user_id,key,value_json,rev) VALUES('local','appearance.mode','\"dark\"',15);
       INSERT INTO settings(user_id,key,value_json,rev) VALUES('local','overlay.monitor','\"unique-local-monitor\"',16)") .unwrap();
    init(&db).unwrap();
    db
  }

  #[test]
  fn legacy_fixed_pref_records_are_read_as_fixed_and_never_advertised_on_reset() {
    let mut db=setup();
    db.execute("INSERT INTO settings(user_id,key,value_json,rev) VALUES('local','appearance.app_icon','\"echo\"',17)",[]).unwrap();
    db.execute("INSERT INTO settings_profile_overrides(scope,key,wire_json) VALUES('guest','appearance.font_weight','\"700\"')",[]).unwrap();
    assert!(read(&db,"guest").unwrap().is_empty());
    let snap=snapshot(&db,"guest","local",None).unwrap();
    assert_eq!(snap["appearance.app_icon"],"puff");
    assert_eq!(snap["appearance.font_weight"],"auto");
    let values=Pairs::from([("appearance.app_icon".into(),json!("black")),("appearance.font_weight".into(),json!("400"))]);
    assert!(apply(&mut db,"guest","local",None,&values).unwrap().is_empty());
    assert_eq!(snapshot(&db,"guest","local",None).unwrap(),snap);
  }

  #[test]
  fn old_overlay_and_export_match_the_actual_window_buttons() {
    let db=setup();
    db.execute("INSERT INTO settings_profile_overrides VALUES('guest','appearance.window_buttons',?1)",[json!("auto").to_string()]).unwrap();
    assert_eq!(read(&db,"guest").unwrap()["appearance.window_buttons"],"windows");
    let exported=encode(&snapshot(&db,"guest","local",None).unwrap()).unwrap();
    assert_eq!(parse(&exported).unwrap()["appearance.window_buttons"],"windows");
  }

  #[test]
  fn complete_file_survives_cancel_reopen_and_reset() {
    let source=setup();
    for (k,v) in [("player.surface_material",json!("glass")),("player.surface_opacity",json!(65)),
        ("audio.eq",json!([-3,2,1,-1,0,1,-1,-4,-2,3,0,0])),("audio.eq_enabled",json!(false))] {
      source.execute("INSERT INTO settings(user_id,key,value_json,rev) VALUES('local',?1,?2,17)",
          [k,&v.to_string()]).unwrap();
    }
    let bytes=encode(&snapshot(&source,"guest","local",None).unwrap()).unwrap();
    let file=parse(&bytes).unwrap();
    assert_eq!(file["player.surface_material"],"glass");
    assert_eq!(file["player.surface_opacity"],65);
    assert_eq!(file["audio.eq"][0],-3);
    let path=std::env::temp_dir().join(format!("sonar-profile-{}-{}.sqlite",
        std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
    let mut db=setup();
    db.execute("VACUUM INTO ?1",[path.to_str().unwrap()]).unwrap();
    db=Connection::open(&path).unwrap();
    let original=snapshot(&db,"A","local",None).unwrap();
    let preview=codec::plan_import(&original,&file).unwrap();
    drop(preview);
    assert_eq!(snapshot(&db,"A","local",None).unwrap(),original);
    apply(&mut db,"A","local",None,&file).unwrap();
    drop(db);
    let db=Connection::open(&path).unwrap();
    assert_eq!(snapshot(&db,"A","local",None).unwrap(),file);
    assert_eq!(snapshot(&db,"B","local",None).unwrap(),original);
    clear(&db,"A").unwrap();
    let restored=snapshot(&db,"A","local",None).unwrap();
    drop(db);
    std::fs::remove_file(path).unwrap();
    assert_eq!(restored,original);
  }

  #[test]
  fn snapshot_and_apply_do_not_expose_unlisted_or_touch_sync() {
    let mut db=setup();
    let c=Pairs::from([("appearance.mode".into(),json!("light")),("player.style".into(),json!("large"))]);
    apply(&mut db,"guest","local",Some("uk"),&c).unwrap();
    let raw=encode(&snapshot(&db,"guest","local",Some("uk")).unwrap()).unwrap();
    let text=std::str::from_utf8(&raw).unwrap();
    assert!(!text.contains("private") && !text.contains("monitor") && !text.contains("obs.token"));
    assert_eq!(parse(&raw).unwrap()["appearance.mode"],"light");
    assert_eq!(parse(&raw).unwrap()["general.language"],"uk");
    assert_eq!(db.query_row("SELECT value FROM sync_rev",[],|r|r.get::<_,i64>(0)).unwrap(),17);
    assert_eq!(db.query_row("SELECT value_json,rev FROM settings WHERE key='appearance.mode'",[],
      |r|Ok((r.get::<_,String>(0)?,r.get::<_,i64>(1)?))).unwrap(),("\"dark\"".into(),15));
    assert_eq!(db.query_row("SELECT value_json FROM settings WHERE key='obs.token'",[],|r|r.get::<_,String>(0)).unwrap(),"private sentinel not even JSON");
  }

  #[test]
  fn legacy_speed_and_implicit_reverb_match_actual_runtime_preferences() {
    let db=setup();
    db.execute("INSERT INTO settings (user_id,key,value_json,rev) VALUES('local','player.speed_mode','\"slowed\"',17)",[]).unwrap();
    let t=snapshot(&db,"guest","local",None).unwrap();
    assert_eq!(codec::native_value("player.tempo",&t["player.tempo"]).unwrap()["rate"],0.8);
    assert!(!t.contains_key("player.speed_mode"));
    db.execute("INSERT INTO settings (user_id,key,value_json,rev) VALUES('local','player.tempo','{\"reverb\":0.6}',18)",[]).unwrap();
    let t=snapshot(&db,"guest","local",None).unwrap();
    let value=codec::native_value("player.tempo",&t["player.tempo"]).unwrap();
    assert_eq!(value["rate"],1.);
    assert_eq!(value["reverb"],0.6);
    assert_eq!(value["reverbOn"],true);
  }

  #[test]
  fn refuses_to_export_a_silently_truncated_or_malformed_collection() {
    let db=setup();
    let huge=Value::Array((0..=codec::MAX_EQ_PRESETS).map(|id|json!({"name":format!("EQ {id}"),"gains":vec![0;12]})).collect());
    db.execute("INSERT INTO settings (user_id,key,value_json,rev) VALUES('local','audio.eq_presets',?1,18)",[huge.to_string()]).unwrap();
    assert_eq!(snapshot(&db,"guest","local",None),Err(ProfileError::TooLarge));
    db.execute("UPDATE settings SET value_json='[{\"name\":\"valid\",\"gains\":[0]}]' WHERE key='audio.eq_presets'",[]).unwrap();
    assert_eq!(snapshot(&db,"guest","local",None),Err(ProfileError::Invalid));
  }

  #[test]
  fn explicit_manual_edit_releases_only_one_override_and_keeps_normal_revision() {
    let mut db=setup();
    let a=Pairs::from([("appearance.mode".into(),json!("light")),("player.style".into(),json!("large"))]);
    apply(&mut db,"A","local",None,&a).unwrap();
    apply(&mut db,"B","local",None,&a).unwrap();
    let left=manual_setting(&mut db,"A","local","appearance.mode",&json!("system"),123).unwrap();
    assert!(!left.local_only);
    assert_eq!(left.values,Pairs::from([("player.style".into(),json!("large"))]));
    assert_eq!(read(&db,"B").unwrap(),a);
    assert_eq!(snapshot(&db,"A","local",None).unwrap()["appearance.mode"],"system");
    assert_eq!(db.query_row("SELECT rev FROM settings WHERE key='appearance.mode'",[],|r|r.get::<_,i64>(0)).unwrap(),18);
  }

  #[test]
  fn editing_imported_collections_does_not_promote_any_item_or_rev() {
    let eq="audio.eq_presets";
    let styles="appearance.custom_styles";
    let mut db=setup();
    let axes=json!({"surface":"classic","font":"Manrope Variable","font_display":"Manrope Variable","title_style":"plain",
      "icon_stroke":1.75,"anim_track":"classic","anim_like":"classic","anim_nav":"plate","progress_look":"line","loading":"color"});
    let base_eq=json!([{"name":"Account EQ","gains":vec![0;12]}]);
    let base_styles=json!([{"id":"base01","name":"Account Style","axes":axes.clone()}]);
    let imported_eq=json!([{"name":"Imported EQ","gains":vec![1;12]}]);
    let imported_styles=json!([{"id":"local1","name":"Imported Style","axes":axes.clone()}]);
    for (key,value) in [(eq,&base_eq),(styles,&base_styles)] {
      db.execute("INSERT INTO settings (user_id,key,value_json,rev) VALUES('local',?1,?2,17)",params![key,value.to_string()]).unwrap();
    }
    let incoming=Pairs::from([
      (eq.into(),codec::wire_from_base(eq,&imported_eq).unwrap()),
      (styles.into(),codec::wire_from_base(styles,&imported_styles).unwrap()),
    ]);
    apply(&mut db,"A","local",None,&incoming).unwrap();
    apply(&mut db,"B","local",None,&incoming).unwrap();
    let edited_eq=json!([imported_eq[0].clone(),{"name":"Local new EQ","gains":vec![2;12]}]);
    let edited_styles=json!([{"id":"local2","name":"Local new style","axes":axes}]);
    for (key,value,base) in [(eq,edited_eq,base_eq),(styles,edited_styles,base_styles)] {
      let edit=manual_setting(&mut db,"A","local",key,&value,111).unwrap();
      assert!(edit.local_only);
      assert_eq!(codec::native_value(key,&edit.values[key]).unwrap(),value);
      assert_eq!(read(&db,"B").unwrap(),incoming);
      let (saved,rev)=db.query_row("SELECT value_json,rev FROM settings WHERE key=?1",[key],
        |r|Ok((r.get::<_,String>(0)?,r.get::<_,i64>(1)?))).unwrap();
      assert_eq!(serde_json::from_str::<Value>(&saved).unwrap(),base);
      assert_eq!(rev,17);
    }
    let removed=manual_setting(&mut db,"A","local",eq,&json!([]),112).unwrap();
    assert!(removed.local_only);
    assert_eq!(removed.values[eq],json!([]));
    clear(&db,"A").unwrap();
    assert!(matches!(manual_setting(&mut db,"A","local",eq,&imported_eq,113),Err(ProfileError::Stale)));
    assert_eq!(db.query_row("SELECT value FROM sync_rev",[],|r|r.get::<_,i64>(0)).unwrap(),17);
  }

  #[test]
  fn deleting_selected_local_style_keeps_export_and_preview_valid_without_sync() {
    const STYLE:&str="appearance.style";
    const LIST:&str="appearance.custom_styles";
    for selected_in_overlay in [true,false] {
      let mut db=setup();
      let axes=json!({"surface":"classic","font":"Manrope Variable","font_display":"Manrope Variable","title_style":"plain",
        "icon_stroke":1.75,"anim_track":"classic","anim_like":"classic","anim_nav":"plate","progress_look":"line","loading":"color"});
      let selected=json!({"id":"local1","name":"Selected","axes":axes.clone()});
      let kept=json!({"id":"local2","name":"Kept","axes":axes});
      let catalog=codec::wire_from_base(LIST,&json!([selected.clone(),kept.clone()])).unwrap();
      for (key,value) in [(STYLE,json!("custom:local1")),(LIST,json!([selected.clone()]))] {
        db.execute("INSERT INTO settings (user_id,key,value_json,rev) VALUES('local',?1,?2,17)",params![key,value.to_string()]).unwrap();
      }
      let mut imports=Pairs::from([(LIST.into(),catalog),("appearance.mode".into(),json!("light"))]);
      if selected_in_overlay {imports.insert(STYLE.into(),json!("custom:local1"));}
      apply(&mut db,"A","local",None,&imports).unwrap();
      apply(&mut db,"B","local",None,&imports).unwrap();

      let renamed=json!({"id":"local1","name":"Renamed","axes":selected["axes"]});
      let changed=manual_setting(&mut db,"A","local",LIST,&json!([renamed,kept.clone()]),111).unwrap();
      assert_eq!(changed.values.get(STYLE),imports.get(STYLE));
      let deleted=manual_setting(&mut db,"A","local",LIST,&json!([kept]),112).unwrap();
      assert!(deleted.local_only);
      assert_eq!(deleted.values[STYLE],"custom");
      assert_eq!(deleted.values["appearance.mode"],"light");
      assert_eq!(deleted.values[LIST].as_array().unwrap().len(),1);

      let current=snapshot(&db,"A","local",None).unwrap();
      let file=encode(&current).unwrap();
      let preview=parse(&file).unwrap();
      assert_eq!(preview[STYLE],"custom");
      assert_eq!(codec::plan_import(&current,&preview).unwrap().allowed[STYLE],"custom");
      assert_eq!(snapshot(&db,"B","local",None).unwrap()[STYLE],"custom:local1");

      let (saved,rev)=db.query_row("SELECT value_json,rev FROM settings WHERE key='appearance.style'",[],
        |r|Ok((r.get::<_,String>(0)?,r.get::<_,i64>(1)?))).unwrap();
      assert_eq!(serde_json::from_str::<Value>(&saved).unwrap(),"custom:local1");
      assert_eq!(rev,17);
      assert_eq!(db.query_row("SELECT value FROM sync_rev",[],|r|r.get::<_,i64>(0)).unwrap(),17);
    }
  }

  #[test]
  fn overlay_survives_base_pull_and_clear_is_account_scoped() {
    let mut db=setup();
    let a=Pairs::from([("appearance.mode".into(),json!("light")),("player.style".into(),json!("large"))]);
    let b=Pairs::from([("appearance.mode".into(),json!("system"))]);
    apply(&mut db,"A","local",None,&a).unwrap();
    apply(&mut db,"B","local",None,&b).unwrap();
    db.execute("UPDATE settings SET value_json='\"system\"', rev=0 WHERE key='appearance.mode'",[]).unwrap();
    assert_eq!(snapshot(&db,"A","local",None).unwrap()["appearance.mode"],"light");
    assert_eq!(snapshot(&db,"guest","local",None).unwrap()["appearance.mode"],"system");
    clear_key(&db,"A","player.style").unwrap();
    assert!(!read(&db,"A").unwrap().contains_key("player.style"));
    assert!(clear(&db,"A").unwrap().is_empty());
    assert_eq!(read(&db,"B").unwrap(),b);
  }

  #[test]
  fn partial_patch_preserves_other_overrides_and_rolls_back_invalid_or_io_error() {
    let mut db=setup();
    let mode=Pairs::from([("appearance.mode".into(),json!("light"))]);
    let player=Pairs::from([("player.style".into(),json!("vinyl"))]);
    apply(&mut db,"guest","local",None,&mode).unwrap();
    apply(&mut db,"guest","local",None,&player).unwrap();
    let patch=Pairs::from([("appearance.mode".into(),json!("system")),("appearance.style".into(),json!("custom:abc123"))]);
    assert_eq!(apply(&mut db,"guest","local",None,&patch),Err(ProfileError::Invalid));
    db.execute_batch("CREATE TRIGGER broken BEFORE INSERT ON settings_profile_overrides
      WHEN NEW.key='player.style' BEGIN SELECT RAISE(FAIL,'io failed'); END;").unwrap();
    let patch=Pairs::from([("appearance.mode".into(),json!("system")),("player.style".into(),json!("large"))]);
    assert_eq!(apply(&mut db,"guest","local",None,&patch),Err(ProfileError::Unavailable));
    assert_eq!(read(&db,"guest").unwrap(),[mode,player].into_iter().flatten().collect());
  }
}

pub(crate) struct ManualSetting {
  pub values: Pairs,
  pub local_only: bool,
}

/// Явная ручная правка. Скалярные настройки можно вернуть в обычное хранилище, но
/// редакторы коллекций передают весь список, включая элементы из импортированного профиля.
/// Поэтому такую правку оставляем строго в локальном override.
pub(crate) fn manual_setting(
  conn:&mut Connection,scope:&str,local_user:&str,key:&str,value:&Value,now_ms:i64,
)->Result<ManualSetting,ProfileError> {
  let tx=storage(conn.transaction())?;
  if matches!(key,"appearance.custom_styles"|"audio.eq_presets") {
    let wire=codec::wire_from_base(key,value).ok_or(ProfileError::Invalid)?;
    let mut values=storage(load_overrides(&tx,scope))?;
    // Команда пришла из редактора импортированной коллекции. Если пользователь уже
    // сбросил override, старый полный список не должен записаться в синхронизацию.
    let previous=values.get(key).ok_or(ProfileError::Stale)?;
    let reset_style=if key=="appearance.custom_styles" {
      let selected=if let Some(value)=values.get("appearance.style") {
        value.as_str().map(str::to_owned)
      } else {
        storage(tx.query_row("SELECT value_json FROM settings WHERE user_id=?1 AND key='appearance.style'",
          [local_user],|r|r.get::<_,String>(0)).optional())?.and_then(|v|serde_json::from_str::<String>(&v).ok())
      };
      let contains=|list:&Value,id:&str|list.as_array().is_some_and(|rows|rows.iter().any(|row|row[0].as_str()==Some(id)));
      selected.as_deref().and_then(|v|v.strip_prefix("custom:"))
        .is_some_and(|id|contains(previous,id) && !contains(&wire,id))
    } else {false};
    let replaced=storage(tx.execute(
      "UPDATE settings_profile_overrides SET wire_json=?3 WHERE scope=?1 AND key=?2",
      params![scope,key,wire.to_string()],
    ))?;
    if replaced!=1 {return Err(ProfileError::Stale)}
    values.insert(key.to_owned(),wire);
    if reset_style {
      // Оси вида не меняются. Ручной стиль теперь несохраненный, а выбор другого
      // устройства/аккаунта и его ревизия остаются как были.
      let unsaved=json!("custom");
      storage(tx.execute(
        "INSERT INTO settings_profile_overrides(scope,key,wire_json) VALUES(?1,'appearance.style',?2)
         ON CONFLICT(scope,key) DO UPDATE SET wire_json=excluded.wire_json",
        params![scope,unsaved.to_string()],
      ))?;
      values.insert("appearance.style".into(),unsaved);
    }
    storage(tx.commit())?;
    return Ok(ManualSetting {values,local_only:true})
  }
  let rev:i64=storage(tx.query_row("UPDATE sync_rev SET value=value+1 WHERE id=1 RETURNING value",[],|r|r.get(0)))?;
  storage(tx.execute(
    "INSERT INTO settings (user_id,key,value_json,client_ts,rev) VALUES(?1,?2,?3,?4,?5)
     ON CONFLICT(user_id,key) DO UPDATE SET value_json=excluded.value_json,client_ts=excluded.client_ts,rev=excluded.rev",
    params![local_user,key,value.to_string(),now_ms,rev],
  ))?;
  storage(tx.execute("DELETE FROM settings_profile_overrides WHERE scope=?1 AND key=?2",params![scope,key]))?;
  let values=storage(load_overrides(&tx,scope))?;
  storage(tx.commit())?;
  Ok(ManualSetting {values,local_only:false})
}

pub(crate) fn quick_conflict(conn:&Connection,local_user:&str,choice:&Value)->Result<bool,ProfileError> {
  let Some(combo)=choice.as_str().filter(|s|!s.is_empty()) else {return Ok(false)};
  // Это только сравнение с уже назначенными комбинациями; Native RegisterHotKey не вызываем.
  let saved:Option<String>=storage(conn.query_row(
    "SELECT value_json FROM settings WHERE user_id=?1 AND key='hotkeys.map'",[local_user],|r|r.get(0),
  ).optional())?;
  let raw=saved.as_deref().and_then(|s|serde_json::from_str::<Value>(s).ok()).unwrap_or(Value::Null);
  // Зеркало DEFAULTS: в частичной старой карте отсутствующая кнопка имеет заводское сочетание.
  let defaults=[
    ("toggle","Ctrl+Alt+Space"),("next","Ctrl+Alt+ArrowRight"),("prev","Ctrl+Alt+ArrowLeft"),
    ("seek_back",""),("seek_fwd",""),("volume_up","Ctrl+Alt+ArrowUp"),("volume_down","Ctrl+Alt+ArrowDown"),
    ("mute","Ctrl+Alt+KeyM"),("shuffle",""),("repeat",""),("like","Ctrl+Alt+KeyL"),("search","Slash"),
    ("lyrics","Ctrl+KeyL"),("queue","Ctrl+KeyQ"),("settings","Ctrl+Comma"),("wave",""),
    ("overlay","Ctrl+Alt+KeyO"),("mini","Ctrl+Alt+KeyT"),("window","Ctrl+Alt+KeyS"),
  ];
  Ok(defaults.iter().any(|(key,default)|raw.get(*key).and_then(Value::as_str).unwrap_or(default)==combo))
}
