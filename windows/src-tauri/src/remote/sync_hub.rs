//! Синк по Wi‑Fi без входа в аккаунт Sonar: ПК отвечает привязанным телефонам как сервер (API.md §6), сообщения
//! идут по уже открытой связи пульта (`sync_push`, `sync_pull`, `plays` — docs/API.md «Пульт»).
//! Хаб — своя копия строк в базе ПК (`store/hub.rs`). Сам ПК — такой же участник: перед ответом на `sync_pull`
//! он отдаёт хабу своё, после `sync_push` забирает чужое — тем же `sync_once`, что и с сервером, поэтому
//! правила слияния одни. Вошли в аккаунт — ПК и телефон переключаются на сервер, курсоры сбрасываются
//! (`Store::sync_target`), повторная отправка безопасна: сервер узнаёт `op_id`.
//! Без Tauri — весь обмен проверяется тестами на базе в памяти.

use super::protocol::{self, SyncRequest};
use crate::settings_profile_v2_scope::Reviews;
use crate::store::{Op, PlayUpload, Store};
use crate::sync::{sync_once, PullReply, PushReply, Transport};
use anyhow::{Result, anyhow, ensure};
use serde_json::json;
use std::sync::Mutex;

/// Сколько байт изменений в одном ответе `sync_pull`: телефон по умолчанию принимает сообщение до 1 МБ.
pub const PULL_BUDGET: usize = 512 * 1024;

/// Обмены ПК с хабом — по одному: два телефона сразу не должны гонять `sync_once` наперегонки.
static TURN: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// ПК как участник обмена с хабом в той же базе. Прослушивания хаб не берёт.
pub(super) struct LocalHub<'a> {
  db: &'a Mutex<Store>,
  reviews: &'a Reviews,
  session: String,
}

impl<'a> LocalHub<'a> {
  /// Снимок берём при приёме запроса, до ожидания TURN. При первом запуске область
  /// профиля может ещё не определиться, поэтому отсутствие входа проверяем отдельно.
  pub(super) fn connect(db: &'a Mutex<Store>, reviews: &'a Reviews, signed_out: impl FnOnce() -> bool) -> Option<Self> {
    reviews.with_runtime_owner(|owner, stamp| {
      Ok((owner.is_none_or(|key| key == "guest") && signed_out()).then(|| Self { db, reviews, session: stamp.to_owned() }))
    }).ok().flatten()
  }

  pub(super) fn is_current(&self) -> bool {
    self.with_current(|| Ok(())).is_ok()
  }
}

impl Transport for LocalHub<'_> {
  /// Вход и выход между двумя шагами отменяют даже запрос из предыдущей гостевой сессии.
  /// Под замком профиля выполняется только синхронная операция, без ожидания другого запроса.
  fn with_current<R>(&self, f: impl FnOnce() -> Result<R>) -> Result<R> {
    self.reviews.with_runtime_owner(|_, stamp| {
      Ok(if self.session == stamp { f() } else { Err(anyhow!("сессия сменилась")) })
    }).map_err(|_| anyhow!("недоступно состояние сессии"))?
  }

  /// Хаб не режет массовые удаления — флаг ему не нужен.
  async fn push(&self, ops: &[Op], _: bool) -> Result<PushReply> {
    self.with_current(|| {
      let (_, applied) = self.db.lock().unwrap().hub_push(ops)?;
      Ok(PushReply { applied })
    })
  }

  async fn pull(&self, since: i64) -> Result<PullReply> {
    self.with_current(|| {
      let p = self.db.lock().unwrap().hub_pull(since, usize::MAX)?;
      Ok(PullReply { rev: p.rev, changes: p.changes, more: false })
    })
  }

  async fn plays(&self, _: &[PlayUpload]) -> Result<usize> {
    Ok(0)
  }

  fn sends_plays(&self) -> bool {
    false
  }
}

/// Обмен ПК с хабом. Вернёт, сколько изменений ПК применил у себя.
async fn participate(hub: &LocalHub<'_>) -> Result<usize> {
  hub.with_current(|| hub.db.lock().unwrap().sync_target("lan"))?;
  Ok(sync_once(hub.db, hub).await?.pulled)
}

/// Ответ телефону и сколько изменений применил ПК (больше нуля — интерфейс перечитывает библиотеку).
#[derive(Debug)]
pub struct Answer {
  pub reply: String,
  pub applied_on_pc: usize,
}

/// Ответить на запрос синка привязанного телефона `device`.
pub(super) async fn answer(
  hub: &LocalHub<'_>,
  device: &str,
  req: SyncRequest,
  re: Option<&str>,
  now: i64,
  ready: impl FnOnce() -> bool,
) -> Result<Answer> {
  let _turn = TURN.lock().await;
  hub.with_current(|| {
    ensure!(ready(), "обмен по Wi-Fi больше недоступен");
    hub.db.lock().unwrap().prepare_guest_hub()
  })?;
  let (reply, applied_on_pc) = match req {
    SyncRequest::Push(ops) => {
      let (rev, applied) = hub.with_current(|| hub.db.lock().unwrap().hub_push(&ops))?;
      // телефонное — сразу в библиотеку ПК
      let on_pc = participate(hub).await?;
      (protocol::message("sync_push", json!({ "rev": rev, "applied": applied }), re), on_pc)
    }
    SyncRequest::Pull { since } => {
      // сначала своё — в хаб, чтобы телефон забрал и его
      let on_pc = participate(hub).await?;
      let pull = hub.with_current(|| hub.db.lock().unwrap().hub_pull(since, PULL_BUDGET))?;
      (protocol::message("sync_pull", serde_json::to_value(&pull)?, re), on_pc)
    }
  };
  hub.with_current(|| hub.db.lock().unwrap().hub_touch(device, now))?;
  Ok(Answer { reply, applied_on_pc })
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::settings_profile_v2_scope::Owner;
  use crate::store::Play;
  use serde_json::Value;

  fn block<F: std::future::Future>(f: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(f)
  }

  fn body(reply: &str) -> Value {
    let v: Value = serde_json::from_str(reply).unwrap();
    assert_eq!(v["re"], "m1");
    v["body"].clone()
  }

  fn phone_op(id: &str, kind: &str, key: &str, value: Option<Value>, ts: i64) -> Op {
    Op { op_id: id.into(), kind: kind.into(), key: key.into(), value, client_ts: ts, rev: 0, move_only: false }
  }

  fn push(db: &Mutex<Store>, ops: Vec<Op>) -> Answer {
    let reviews = Reviews::default();
    let hub = LocalHub::connect(db, &reviews, || true).unwrap();
    block(answer(&hub, "phone", SyncRequest::Push(ops), Some("m1"), 100, || true)).unwrap()
  }

  fn pull(db: &Mutex<Store>, since: i64) -> Value {
    let reviews = Reviews::default();
    let hub = LocalHub::connect(db, &reviews, || true).unwrap();
    body(&block(answer(&hub, "phone", SyncRequest::Pull { since }, Some("m1"), 100, || true)).unwrap().reply)
  }

  fn account() -> Owner {
    Owner::Account { namespace: "https://example.invalid".into(), id: "a".into() }
  }

  #[test]
  fn waiting_push_is_cancelled_even_if_the_account_is_already_signed_out_again() {
    let pc = Mutex::new(Store::memory().unwrap());
    let reviews = Reviews::default();
    reviews.change(Owner::Guest).unwrap();
    let hub = LocalHub::connect(&pc, &reviews, || true).unwrap();
    let op = phone_op("ph:late", "like", "sc:2", Some(json!({ "kind": "track" })), 5);
    block(async {
      let held = TURN.lock().await;
      // Первый poll обязан дойти до занятого TURN до смены входа. Таймеры и задержки не нужны.
      let (result, ()) = tokio::join!(
        biased;
        answer(&hub, "phone", SyncRequest::Push(vec![op.clone()]), None, 100, || true),
        async {
          reviews.change(account()).unwrap();
          assert!(LocalHub::connect(&pc, &reviews, || true).is_none());
          reviews.change(Owner::Guest).unwrap();
          drop(held);
        },
      );
      assert!(result.is_err());
      assert!(!hub.is_current());
      assert_eq!(pc.lock().unwrap().hub_rev().unwrap(), 0);
      assert!(pc.lock().unwrap().hub_peers().unwrap().is_empty());

      // Новая просьба того же телефона после выхода принимается в обычном порядке.
      let fresh = LocalHub::connect(&pc, &reviews, || true).unwrap();
      let reply = answer(&fresh, "phone", SyncRequest::Push(vec![op]), None, 200, || true).await.unwrap();
      assert_eq!(reply.applied_on_pc, 1);
      assert_eq!(pc.lock().unwrap().hub_peers().unwrap().get("phone"), Some(&200));
    });
  }

  #[test]
  fn waiting_pull_cannot_reset_server_cursors_or_publish_the_new_library() {
    let pc = Mutex::new(Store::memory().unwrap());
    let reviews = Reviews::default();
    assert!(LocalHub::connect(&pc, &reviews, || false).is_none());
    let hub = LocalHub::connect(&pc, &reviews, || true).unwrap();
    block(async {
      let held = TURN.lock().await;
      let (result, ()) = tokio::join!(
        biased;
        answer(&hub, "phone", SyncRequest::Pull { since: 0 }, None, 100, || true),
        async {
          reviews.change(account()).unwrap();
          {
            let mut s = pc.lock().unwrap();
            s.sync_target("server").unwrap();
            s.set_pulled_rev(101).unwrap();
            s.set_like("sc:7", true).unwrap();
          }
          drop(held);
        },
      );
      assert!(result.is_err());
      // Проверки нужны и в самом транспорте, если сеанс сменился уже после TURN.
      assert!(participate(&hub).await.is_err());
      assert!(hub.push(&[phone_op("ph:old", "like", "sc:2", None, 3)], false).await.is_err());
      assert!(hub.pull(0).await.is_err());
    });
    let s = pc.lock().unwrap();
    assert_eq!(s.pulled_rev().unwrap(), 101);
    assert!(s.has_unpushed().unwrap());
    assert_eq!(s.hub_rev().unwrap(), 0);
    assert!(s.hub_peers().unwrap().is_empty());
  }

  #[test]
  fn device_must_still_be_ready_at_its_turn() {
    let pc = Mutex::new(Store::memory().unwrap());
    let reviews = Reviews::default();
    let hub = LocalHub::connect(&pc, &reviews, || true).unwrap();
    let op = phone_op("ph:old", "like", "sc:2", None, 3);
    assert!(block(answer(&hub, "phone", SyncRequest::Push(vec![op]), None, 100, || false)).is_err());
    assert_eq!(pc.lock().unwrap().hub_rev().unwrap(), 0);
    assert!(pc.lock().unwrap().hub_peers().unwrap().is_empty());
  }

  // До первого входа телефон уже получал данные по этому же pc_id. Затем владелец
  // занял основную базу, а при выходе хаб впервые переехал в отдельную гостевую.
  fn with_guest_library(via_second: bool, test: impl FnOnce(&Mutex<Store>, i64)) {
    let dir = std::env::temp_dir().join(crate::store::new_id("lan-guest"));
    std::fs::create_dir(&dir).unwrap();
    let pc = Mutex::new(Store::open(&dir.join("sonar.db")).unwrap());
    let a = "a".repeat(64);
    let b = "b".repeat(64);
    let since = {
      let mut db = pc.lock().unwrap();
      let ops: Vec<_> = (1..=100).map(|i| phone_op(&format!("ph:{i}"), "like", &format!("sc:{i}"), None, i)).collect();
      let (rev, _) = db.hub_push(&ops).unwrap();
      db.install_library(&a, || Ok(())).unwrap();
      if via_second { db.install_library(&b, || Ok(())).unwrap(); }
      db.select_library(None).unwrap();
      rev
    };
    assert_eq!(since, 100);
    test(&pc, since);
    let mut db = pc.into_inner().unwrap();
    db.select_library(Some(&a)).unwrap();
    assert_eq!(db.hub_rev().unwrap(), since);
    assert!(db.hub_peers().unwrap().is_empty());
    drop(db);
    std::fs::remove_dir_all(dir).unwrap();
  }

  #[test]
  fn guest_pc_changes_reach_old_phone_after_first_sign_out() {
    with_guest_library(false, |pc, since| {
      // Сначала телефон ничего нового не находит, включая строки прежней базы.
      let first = pull(pc, 0);
      assert_eq!(first["changes"], json!([]));
      assert_eq!(first["rev"], since);
      pc.lock().unwrap().set_like("ym:7", true).unwrap();
      let next = pull(pc, since);
      assert_eq!(next["changes"].as_array().unwrap().len(), 1);
      assert_eq!(next["changes"][0]["key"], "ym:7");
      assert_eq!(next["rev"], since + 1);
      assert_eq!(pull(pc, since + 1)["changes"], json!([]));
    });
  }

  #[test]
  fn guest_phone_push_before_pull_keeps_primary_cursor_after_second_account() {
    with_guest_library(true, |pc, since| {
      let reviews = Reviews::default();
      let stale = LocalHub::connect(pc, &reviews, || true).unwrap();
      block(async {
        let held = TURN.lock().await;
        let (result, ()) = tokio::join!(
          biased;
          answer(&stale, "phone", SyncRequest::Pull { since }, None, 100, || true),
          async {
            reviews.change(Owner::Account { namespace: "https://example.invalid".into(), id: "b".into() }).unwrap();
            let mut db = pc.lock().unwrap();
            db.select_library(Some(&"b".repeat(64))).unwrap();
            db.select_library(None).unwrap();
            drop(db);
            reviews.change(Owner::Guest).unwrap();
            drop(held);
          },
        );
        assert!(result.is_err());
      });
      assert_eq!(pc.lock().unwrap().hub_rev().unwrap(), 0, "отменённый запрос не инициирует хаб");
      // Совпавший id операции из другой базы не должен заглушить новую правку.
      let op = phone_op("ph:1", "like", "sc:500", Some(json!({ "kind": "track", "added_at": 1 })), 1);
      let reply = push(pc, vec![op.clone()]);
      assert_eq!(body(&reply.reply)["rev"], since + 1);
      assert_eq!(push(pc, vec![op]).applied_on_pc, 0);
      let page = pull(pc, since);
      assert_eq!(page["changes"].as_array().unwrap().len(), 1);
      assert_eq!(page["changes"][0]["key"], "sc:500");
      assert_eq!(page["rev"], since + 1);
    });
  }

  #[test]
  fn guest_hub_rechecks_active_database_before_any_write() {
    let pc = Mutex::new(Store::memory().unwrap());
    let reviews = Reviews::default();
    let hub = LocalHub::connect(&pc, &reviews, || true).unwrap();
    pc.lock().unwrap().bind_sync_owner(&"a".repeat(64)).unwrap();
    let op = phone_op("ph:old", "like", "sc:2", None, 3);
    assert!(block(answer(&hub, "phone", SyncRequest::Push(vec![op]), None, 100, || true)).is_err());
    assert_eq!(pc.lock().unwrap().hub_rev().unwrap(), 0);
    assert!(pc.lock().unwrap().hub_peers().unwrap().is_empty());
  }

  #[test]
  fn phone_like_and_setting_reach_pc_library() {
    let pc = Mutex::new(Store::memory().unwrap());
    let a = push(
      &pc,
      vec![
        phone_op("ph:like:1", "like", "sc:1", Some(json!({ "kind": "track", "added_at": 5 })), 5),
        phone_op("ph:setting:2", "setting", "appearance.cover_theme", Some(json!(true)), 6),
      ],
    );
    assert_eq!(body(&a.reply)["applied"], json!(["ph:like:1", "ph:setting:2"]));
    assert_eq!(a.applied_on_pc, 2, "ПК сразу забрал телефонное");
    let s = pc.lock().unwrap();
    assert_eq!(s.likes("track").unwrap().into_iter().map(|x| x.0).collect::<Vec<_>>(), vec!["sc:1".to_owned()]);
    assert_eq!(s.setting("appearance.cover_theme").unwrap(), Some(json!(true)));
    assert_eq!(s.hub_peers().unwrap().get("phone"), Some(&100), "время обмена запомнено");
  }

  #[test]
  fn pc_changes_reach_phone_on_pull_and_dont_bounce() {
    let pc = Mutex::new(Store::memory().unwrap());
    {
      let mut s = pc.lock().unwrap();
      s.set_like("ym:7", true).unwrap();
      s.create_playlist("дорога", &["ym:7".into()], None).unwrap();
    }
    let first = pull(&pc, 0);
    let kinds: Vec<&str> = first["changes"].as_array().unwrap().iter().map(|c| c["type"].as_str().unwrap()).collect();
    assert!(kinds.contains(&"like") && kinds.contains(&"playlist") && kinds.contains(&"playlist_item"), "{kinds:?}");
    assert_eq!(first["more"], false);
    let rev = first["rev"].as_i64().unwrap();
    // повторный обмен: ПК своё обратно не шлёт, телефону нового нет
    let again = pull(&pc, rev);
    assert!(again["changes"].as_array().unwrap().is_empty(), "{again}");
    assert_eq!(again["rev"].as_i64().unwrap(), rev);
  }

  #[test]
  fn repeated_push_is_harmless() {
    let pc = Mutex::new(Store::memory().unwrap());
    let op = phone_op("ph:like:3", "like", "sc:2", Some(json!({ "kind": "track", "added_at": 1 })), 1);
    push(&pc, vec![op.clone()]);
    let again = push(&pc, vec![op]);
    assert_eq!(body(&again.reply)["applied"], json!(["ph:like:3"]));
    assert_eq!(again.applied_on_pc, 0, "повтор не применяется дважды");
  }

  #[test]
  fn pc_plays_are_kept_for_the_server() {
    let pc = Mutex::new(Store::memory().unwrap());
    let play = Play { ref_: "sc:1".into(), artist: "A".into(), context: None, played_at: 5, listened_ms: 90_000 };
    pc.lock().unwrap().add_play(&play).unwrap();
    pull(&pc, 0);
    assert_eq!(pc.lock().unwrap().plays_to_upload(10).unwrap().len(), 1, "хаб прослушивания не забирает");
  }
}
