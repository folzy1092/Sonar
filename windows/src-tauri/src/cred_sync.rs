//! Входы в сервисы на всех устройствах (SERVER_PROMPT этап 4, API.md «Сервисы»): ключи из keyring ↔
//! `GET/PUT /services/credentials`.
//!
//! Слияние трёхстороннее: в keyring (`sonar_cred_base`) лежит хэш того, что было на сервере после прошлого
//! обмена. По нему видно, кто поменялся: своё изменилось — едет на сервер, поменялся сервер — входим здесь,
//! на одной стороне пропало, а другая не менялась — отключаем и там. Первый обмен (базы нет) — своё побеждает,
//! остальное берём с сервера. Значения ключей в журнал не пишутся — только имена сервисов.

use crate::services::Core;
use crate::settings_profile::PROFILE_REVIEWS;
use crate::settings_profile_v2_scope::Reviews;
use crate::store::Store;
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use std::sync::Mutex;

/// Поля одного сервиса — как на сервере (`server/sonar/api/services.py` `FIELDS`), без пустых.
pub type Fields = BTreeMap<String, String>;
/// Сервис → хэш полей, которые были на сервере после прошлого обмена.
type Base = BTreeMap<String, String>;

const BASE: &str = "sonar_cred_base";
/// Сервисы, которые знает сервер; остальные (VK, локальные файлы) не синкаются.
pub const SERVICES: [&str; 4] = ["soundcloud", "yandex", "youtube", "spotify"];

/// Пришедший ключ сервис не принял — второй раз тот же ключ до перезапуска не пробуем.
static FAILED: Mutex<BTreeSet<String>> = Mutex::new(BTreeSet::new());
/// Обмен после входа и фоновый не должны идти одновременно.
static RUNNING: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

const STALE: &str = "Сессия сменилась — повтори";

/// Поколение проверяется до и после каждого ожидания. Запись на устройстве совмещена
/// с проверкой под тем же замком, что и смена входа. Сеть и ожидание сервисов вне замка.
pub(crate) struct Session<'a> {
  reviews: &'a Reviews,
  stamp: String,
}

impl Session<'static> {
  fn matching(db: &Mutex<Store>) -> Option<Self> {
    Some(Self { reviews: &PROFILE_REVIEWS, stamp: crate::sync::credential_session(db)? })
  }
}

impl<'a> Session<'a> {
  /// Исправление входа SoundCloud также работает без аккаунта Sonar. Здесь только
  /// фиксируем момент начала, а доступ к серверной копии требует отдельной проверки.
  pub(crate) fn observe(reviews: &'a Reviews) -> anyhow::Result<Self> {
    let stamp = reviews.with_runtime_owner(|_, current| Ok(current.to_owned()))
      .map_err(|_| anyhow::anyhow!(STALE))?;
    Ok(Self { reviews, stamp })
  }

  fn with_current<T>(&self, work: impl FnOnce() -> T) -> Result<T, String> {
    self.reviews.with_runtime_owner(|_, current| Ok((self.stamp == current).then(work)))
      .ok().flatten().ok_or_else(|| STALE.to_owned())
  }

  async fn wait<F: std::future::Future>(&self, work: F) -> Result<F::Output, String> {
    self.with_current(|| ())?;
    let result = work.await;
    self.with_current(|| result)
  }

  async fn request<T>(&self, send: impl std::future::Future<Output = Result<T, String>>) -> Result<T, String> {
    self.with_current(|| ())?;
    let result = send.await;
    // Штатный 401 сам переводит локальный профиль в гостя. Не теряем сигнал
    // окну о завершении входа и не передаём его поверх следующей сессии.
    self.reviews.with_runtime_owner(|key, current| {
      let ended = key == Some("guest") && matches!(&result, Err(e) if crate::account::session_ended(e));
      Ok(if self.stamp == current || ended { result } else { Err(STALE.to_owned()) })
    }).map_err(|_| STALE.to_owned())?
  }

  pub(crate) fn check(&self) -> anyhow::Result<()> {
    self.with_current(|| ()).map_err(anyhow::Error::msg)
  }
}

/// При ручном подключении сессия обмена не требуется.
pub(crate) fn commit<T>(session: Option<&Session<'_>>, write: impl FnOnce() -> anyhow::Result<T>) -> anyhow::Result<T> {
  match session {
    Some(session) => session.with_current(write).map_err(anyhow::Error::msg)?,
    None => write(),
  }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Step {
  /// Своё — на сервер.
  Push(String),
  /// Отключили здесь — убрать и с сервера.
  Delete(String),
  /// С сервера — войти здесь.
  Apply(String),
  /// Отключили на другом устройстве — отключить здесь.
  Forget(String),
}

pub fn hash(f: &Fields) -> String {
  let canon = serde_json::to_string(f).unwrap_or_default(); // BTreeMap — ключи уже по порядку
  Sha256::digest(canon.as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

/// Что сделать по каждому сервису. Чистая функция — вся логика слияния здесь.
pub fn plan(local: &BTreeMap<String, Fields>, remote: &BTreeMap<String, Fields>, base: &Base) -> Vec<Step> {
  let services: BTreeSet<&String> = local.keys().chain(remote.keys()).collect();
  services
    .into_iter()
    .filter_map(|svc| {
      let was = base.get(svc);
      let s = svc.clone();
      match (local.get(svc).map(hash), remote.get(svc).map(hash)) {
        (Some(l), Some(r)) if l == r => None,
        (Some(l), Some(_)) if was == Some(&l) => Some(Step::Apply(s)),
        (Some(_), Some(_)) => Some(Step::Push(s)),
        (Some(l), None) if was == Some(&l) => Some(Step::Forget(s)),
        (Some(_), None) => Some(Step::Push(s)),
        (None, Some(r)) if was == Some(&r) => Some(Step::Delete(s)),
        (None, Some(_)) => Some(Step::Apply(s)),
        (None, None) => None,
      }
    })
    .collect()
}

fn service_of(step: &Step) -> &str {
  match step {
    Step::Push(s) | Step::Delete(s) | Step::Apply(s) | Step::Forget(s) => s,
  }
}

/// Сервисы, где войти по ключу с сервера не вышло.
#[derive(Default)]
pub struct Missed {
  /// Ключ не подошёл (сейчас или раньше).
  failed: BTreeSet<String>,
  /// Временный сбой (нет сети, сервис лежит): про ключ ничего не известно, следующий обмен попробует снова.
  postponed: BTreeSet<String>,
}

/// База после обмена: хэш того, что теперь лежит на сервере. Где войти по ключу с сервера не вышло —
/// правило в начале цикла ниже.
pub fn next_base(local: &BTreeMap<String, Fields>, remote: &BTreeMap<String, Fields>, old: &Base, steps: &[Step], missed: &Missed) -> Base {
  let services: BTreeSet<&String> = local.keys().chain(remote.keys()).collect();
  services
    .into_iter()
    .filter_map(|svc| {
      let kept = || old.get(svc).map(|h| (svc.clone(), h.clone()));
      // временный сбой — база прежняя: свой старый ключ не должен затереть на сервере новый
      if missed.postponed.contains(svc) {
        return kept();
      }
      // ключ с сервера не подошёл (сейчас или пропущен как уже не прошедший):
      // свой есть — базы нет, следующий обмен зальёт свой рабочий вместо протухшего;
      // своего нет — база прежняя, иначе следующий обмен решит «у меня отключили» и удалит вход для всех
      if missed.failed.contains(svc) {
        return if local.contains_key(svc) { None } else { kept() };
      }
      let h = match steps.iter().find(|s| service_of(s) == svc) {
        None => remote.get(svc).map(hash), // совпадают
        Some(Step::Push(_)) => local.get(svc).map(hash),
        Some(Step::Apply(_)) => remote.get(svc).map(hash),
        Some(Step::Delete(_) | Step::Forget(_)) => None,
      };
      h.map(|h| (svc.clone(), h))
    })
    .collect()
}

/// Ответ `GET /services/credentials` → поля известных сервисов (лишнее и не строки — мимо).
pub fn parse_remote(v: &Value) -> BTreeMap<String, Fields> {
  let Some(obj) = v.as_object() else { return BTreeMap::new() };
  obj
    .iter()
    .filter(|(svc, _)| SERVICES.contains(&svc.as_str()))
    .filter_map(|(svc, f)| {
      let fields: Fields = f.as_object()?.iter().filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_owned()))).collect();
      Some((svc.clone(), fields))
    })
    .collect()
}

/// Тело `PUT /services/credentials`: своё с именем аккаунта, отключённое — `null`.
fn push_body(steps: &[Step], local: &BTreeMap<String, (Fields, Option<String>)>) -> Map<String, Value> {
  let mut body = Map::new();
  for step in steps {
    match step {
      Step::Push(svc) => {
        let Some((fields, name)) = local.get(svc) else { continue };
        let mut v: Map<String, Value> = fields.iter().map(|(k, v)| (k.clone(), Value::String(v.clone()))).collect();
        if let Some(n) = name {
          v.insert("name".into(), Value::String(n.clone()));
        }
        body.insert(svc.clone(), Value::Object(v));
      }
      Step::Delete(svc) => {
        body.insert(svc.clone(), Value::Null);
      }
      _ => {}
    }
  }
  body
}

/// Вышли из аккаунта или вошли в другой — прошлый обмен больше ни о чём не говорит.
pub fn reset() {
  let _ = crate::secrets::delete(BASE);
  FAILED.lock().unwrap().clear();
}

/// Пришедший ключ, по которому уже не вошли, не дёргаем каждые 2 минуты: такие Apply выкинуть,
/// сервисы — в `failed` (их база не сдвигается).
fn drop_tried(steps: &mut Vec<Step>, remote: &BTreeMap<String, Fields>, failed: &mut BTreeSet<String>) {
  let tried = FAILED.lock().unwrap().clone();
  steps.retain(|s| {
    let Step::Apply(svc) = s else { return true };
    let skip = remote.get(svc).is_some_and(|f| tried.contains(&format!("{svc}:{}", hash(f))));
    if skip {
      failed.insert(svc.clone());
    }
    !skip
  });
}

/// Удаляем вход с сервера, только если записи о нём нет и в keyring. Запись есть, но при запуске не прочиталась
/// (сбой хранилища), — это не «отключили здесь»: шаг пропускаем, база прежняя.
fn hold_unread(steps: &mut Vec<Step>, postponed: &mut BTreeSet<String>, stored: impl Fn(&str) -> bool) {
  steps.retain(|step| {
    let Step::Delete(svc) = step else { return true };
    let unread = stored(svc);
    if unread {
      log::warn!("запись входа в {svc} не прочиталась при запуске — с сервера её не убираю");
      postponed.insert(svc.clone());
    }
    !unread
  });
}

/// Войти по ключу с сервера не вышло: временный сбой — повторим при следующем обмене, иначе ключ больше не пробуем.
fn note_miss(svc: &str, fields: &Fields, error: &anyhow::Error, missed: &mut Missed) {
  if crate::providers::is_temporary(error) {
    missed.postponed.insert(svc.to_owned());
    return;
  }
  FAILED.lock().unwrap().insert(format!("{svc}:{}", hash(fields)));
  missed.failed.insert(svc.to_owned());
}

/// Войти и отключить здесь по шагам плана. → было ли что-то изменено.
async fn apply_here(
  session: &Session<'_>, core: &Core, steps: &[Step], remote: &BTreeMap<String, Fields>, missed: &mut Missed,
) -> Result<bool, String> {
  let mut changed = false;
  for step in steps {
    match step {
      Step::Apply(svc) => {
        let fields = &remote[svc];
        match session.wait(core.apply_creds(svc, fields, session)).await? {
          Ok(()) => changed = true,
          Err(e) => {
            log::warn!("вход в {svc} с другого устройства не прошёл");
            session.with_current(|| note_miss(svc, fields, &e, missed))?;
          }
        }
      }
      Step::Forget(svc) => match session.wait(core.disconnect_synced(svc, session)).await? {
        Ok(()) => changed = true,
        Err(_) => log::warn!("отключить {svc} по другому устройству не вышло"),
      },
      _ => {}
    }
  }
  Ok(changed)
}

/// Вход SoundCloud с сервера (шаг починки 401 перед плашкой, IOS_COMPACT Э9): нет входа в Sonar, сети или там пусто — None.
pub async fn soundcloud_from_server(core: &Core, db: &Mutex<Store>) -> anyhow::Result<Option<crate::providers::soundcloud::Creds>> {
  match crate::sync::access(db) {
    crate::sync::Access::SignedOut => return Ok(None),
    crate::sync::Access::Unreadable => anyhow::bail!("SoundCloud: проверка входа на сервере Sonar недоступна"),
    crate::sync::Access::Ready { .. } => {},
  }
  let session = Session::matching(db).ok_or_else(|| anyhow::anyhow!("SoundCloud: ожидание подтверждения аккаунта"))?;
  let v = session.request(crate::account::credential_request(core, db, reqwest::Method::GET, None, &session.stamp))
    .await.map_err(|_| anyhow::anyhow!("SoundCloud: проверка входа на сервере Sonar недоступна"))?;
  let remote = parse_remote(&v);
  let Some(f) = remote.get("soundcloud") else { return Ok(None) };
  let Some(token) = f.get("oauth_token").filter(|t| !t.is_empty()).cloned() else { return Ok(None) };
  Ok(Some(crate::providers::soundcloud::Creds { client_id: f.get("client_id").cloned().unwrap_or_default(), oauth_token: Some(token) }))
}

/// Один обмен. → true, если здесь что-то подключилось или отключилось (окну — `services-changed`).
pub async fn run(core: &Core, db: &Mutex<Store>) -> Result<bool, String> {
  let Some(session) = Session::matching(db) else { return Ok(false) };
  let _guard = session.wait(RUNNING.lock()).await?;
  let local_full = session.wait(core.cred_snapshot()).await?;
  let local: BTreeMap<String, Fields> = local_full.iter().map(|(k, (f, _))| (k.clone(), f.clone())).collect();
  let remote = parse_remote(&session.request(crate::account::credential_request(
    core, db, reqwest::Method::GET, None, &session.stamp,
  )).await?);
  let old: Base = session.with_current(|| crate::secrets::load(BASE).unwrap_or_default())?;
  let mut steps = plan(&local, &remote, &old);
  let mut missed = Missed::default();
  session.with_current(|| {
    drop_tried(&mut steps, &remote, &mut missed.failed);
    hold_unread(&mut steps, &mut missed.postponed, crate::secrets::stored);
  })?;

  let body = push_body(&steps, &local_full);
  if !body.is_empty() {
    session.request(crate::account::credential_request(
      core, db, reqwest::Method::PUT, Some(Value::Object(body)), &session.stamp,
    )).await?;
  }
  let changed = apply_here(&session, core, &steps, &remote, &mut missed).await?;
  let next = next_base(&local, &remote, &old, &steps, &missed);
  session.with_current(|| {
    let _ = crate::secrets::save(BASE, &next);
    changed
  })
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::settings_profile_v2_scope::Owner;

  fn account(id: &str) -> Owner {
    Owner::Account { namespace: "https://example.invalid".into(), id: id.into() }
  }

  #[tokio::test]
  async fn switching_while_waiting_for_turn_does_not_start_a_request() {
    let reviews = Reviews::default();
    reviews.change(account("a")).unwrap();
    let session = Session::observe(&reviews).unwrap();
    let gate = tokio::sync::Mutex::new(());
    let held = gate.lock().await;
    let (out, _) = tokio::join!(biased;
      session.wait(gate.lock()),
      async { reviews.change(account("b")).unwrap(); drop(held); }
    );
    assert!(out.is_err());
    let mut sent = false;
    assert!(session.request(async { sent = true; Ok(()) }).await.is_err());
    assert!(!sent);
  }

  #[tokio::test]
  async fn stale_get_or_put_cannot_reach_the_next_step_even_after_relogin() {
    for switch_at in ["get", "put", "provider", "base", "none"] {
      let reviews = Reviews::default();
      reviews.change(account("a")).unwrap();
      let session = Session::observe(&reviews).unwrap();
      let rotate = |step| if step == switch_at {
        reviews.change(account("b")).unwrap();
        reviews.change(account("a")).unwrap();
      };
      let mut trace = vec![];
      let result: Result<(), String> = async {
        let value = session.request(async { trace.push("get"); rotate("get"); Ok(42) }).await?;
        session.request(async { assert_eq!(value, 42); trace.push("put"); rotate("put"); Ok(()) }).await?;
        session.wait(async {
          trace.push("provider");
          rotate("provider");
          commit(Some(&session), || { trace.push("install"); Ok(()) })
        }).await?.map_err(|e| e.to_string())?;
        rotate("base");
        session.with_current(|| trace.push("base"))
      }.await;
      let expected = match switch_at {
        "get" => vec!["get"],
        "put" => vec!["get", "put"],
        "provider" => vec!["get", "put", "provider"],
        "base" => vec!["get", "put", "provider", "install"],
        _ => vec!["get", "put", "provider", "install", "base"],
      };
      assert_eq!(trace, expected);
      assert_eq!(result.is_ok(), switch_at == "none");
    }
  }

  #[tokio::test]
  async fn signed_out_reaches_guest_but_not_a_later_login() {
    for next in [Owner::Guest, account("b")] {
      let reviews = Reviews::default();
      reviews.change(account("a")).unwrap();
      let session = Session::observe(&reviews).unwrap();
      let result: Result<(), String> = session.request(async {
        reviews.change(next.clone()).unwrap();
        Err("signed_out".into())
      }).await;
      assert_eq!(result.unwrap_err(), if next == Owner::Guest { "signed_out" } else { STALE });
    }
  }

  fn f(pairs: &[(&str, &str)]) -> Fields {
    pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
  }
  fn m(items: &[(&str, Fields)]) -> BTreeMap<String, Fields> {
    items.iter().map(|(k, v)| (k.to_string(), v.clone())).collect()
  }
  fn b(items: &[(&str, &Fields)]) -> Base {
    items.iter().map(|(k, v)| (k.to_string(), hash(v))).collect()
  }

  #[test]
  fn first_sync_pushes_local_and_takes_remote() {
    let steps = plan(&m(&[("yandex", f(&[("token", "y0_a")]))]), &m(&[("soundcloud", f(&[("client_id", "c")]))]), &Base::new());
    assert_eq!(steps, vec![Step::Apply("soundcloud".into()), Step::Push("yandex".into())]);
  }

  #[test]
  fn first_sync_conflict_local_wins() {
    let steps = plan(&m(&[("yandex", f(&[("token", "mine")]))]), &m(&[("yandex", f(&[("token", "theirs")]))]), &Base::new());
    assert_eq!(steps, vec![Step::Push("yandex".into())]);
  }

  #[test]
  fn equal_does_nothing() {
    let ym = f(&[("token", "y0_a")]);
    assert!(plan(&m(&[("yandex", ym.clone())]), &m(&[("yandex", ym)]), &Base::new()).is_empty());
  }

  #[test]
  fn changed_elsewhere_is_applied_changed_here_is_pushed() {
    let old = f(&[("token", "old")]);
    let new = f(&[("token", "new")]);
    let base = b(&[("yandex", &old)]);
    assert_eq!(plan(&m(&[("yandex", old.clone())]), &m(&[("yandex", new.clone())]), &base), vec![Step::Apply("yandex".into())]);
    assert_eq!(plan(&m(&[("yandex", new)]), &m(&[("yandex", old)]), &base), vec![Step::Push("yandex".into())]);
  }

  #[test]
  fn disconnect_travels_both_ways() {
    let ym = f(&[("token", "y0_a")]);
    let base = b(&[("yandex", &ym)]);
    assert_eq!(plan(&BTreeMap::new(), &m(&[("yandex", ym.clone())]), &base), vec![Step::Delete("yandex".into())]);
    assert_eq!(plan(&m(&[("yandex", ym)]), &BTreeMap::new(), &base), vec![Step::Forget("yandex".into())]);
  }

  #[test]
  fn disconnected_elsewhere_but_relogged_here_is_pushed() {
    let base = b(&[("yandex", &f(&[("token", "old")]))]);
    assert_eq!(plan(&m(&[("yandex", f(&[("token", "new")]))]), &BTreeMap::new(), &base), vec![Step::Push("yandex".into())]);
  }

  #[test]
  fn next_base_follows_the_server() {
    let a = f(&[("token", "a")]);
    let sc = f(&[("client_id", "x")]);
    let sp = f(&[("sp_dc", "s")]);
    let local = m(&[("yandex", a.clone()), ("spotify", sp.clone())]);
    let remote = m(&[("soundcloud", sc.clone()), ("youtube", f(&[("cookie", "new")]))]);
    let old = b(&[("spotify", &sp), ("youtube", &f(&[("cookie", "old")]))]);
    let steps = plan(&local, &remote, &old);
    let missed = Missed { failed: ["youtube".to_string()].into(), ..Missed::default() };
    let next = next_base(&local, &remote, &old, &steps, &missed);
    assert_eq!(next.get("yandex"), Some(&hash(&a))); // Push
    assert_eq!(next.get("soundcloud"), Some(&hash(&sc))); // Apply
    assert_eq!(next.get("spotify"), None); // Forget
    assert_eq!(next.get("youtube"), old.get("youtube")); // Apply не прошёл — база прежняя
  }

  #[test]
  fn skipped_failed_apply_never_turns_into_delete() {
    // ключ с сервера уже не подошёл и пропущен (его нет в шагах) — база не должна стать хэшем сервера
    let sp = f(&[("sp_dc", "bad")]);
    let local = BTreeMap::new();
    let remote = m(&[("spotify", sp.clone())]);
    let mut steps = plan(&local, &remote, &Base::new());
    steps.clear();
    let missed = Missed { failed: ["spotify".to_string()].into(), ..Missed::default() };
    let next = next_base(&local, &remote, &Base::new(), &steps, &missed);
    assert_eq!(next.get("spotify"), None);
    assert_eq!(plan(&local, &remote, &next), vec![Step::Apply("spotify".into())]);
  }

  #[test]
  fn failed_apply_with_own_key_pushes_own_next_time() {
    // с сервера пришёл протухший ключ, свой рабочий — следующий обмен заливает свой
    let mine = f(&[("client_id", "good")]);
    let bad = f(&[("client_id", "bad")]);
    let local = m(&[("soundcloud", mine.clone())]);
    let remote = m(&[("soundcloud", bad)]);
    let old = b(&[("soundcloud", &mine)]);
    let steps = plan(&local, &remote, &old);
    assert_eq!(steps, vec![Step::Apply("soundcloud".into())]);
    let missed = Missed { failed: ["soundcloud".to_string()].into(), ..Missed::default() };
    let next = next_base(&local, &remote, &old, &steps, &missed);
    assert_eq!(plan(&local, &remote, &next), vec![Step::Push("soundcloud".into())]);
  }

  #[test]
  fn unread_record_is_not_deleted_on_server_but_real_sign_out_is() {
    let ym = f(&[("token", "y0_a")]);
    let (local, remote, old) = (m(&[]), m(&[("yandex", ym.clone())]), b(&[("yandex", &ym)]));
    for (stored, expected, base) in [(true, vec![], old.clone()), (false, vec![Step::Delete("yandex".into())], Base::new())] {
      let mut steps = plan(&local, &remote, &old);
      let mut missed = Missed::default();
      hold_unread(&mut steps, &mut missed.postponed, |_| stored);
      assert_eq!(steps, expected);
      assert_eq!(next_base(&local, &remote, &old, &steps, &missed), base);
    }
  }

  #[test]
  fn temporary_failure_does_not_overwrite_the_newer_key() {
    // ключ сменили на другом устройстве, а здесь в этот момент пропала сеть
    let mine = f(&[("token", "old")]);
    let newer = f(&[("token", "new")]);
    let (local, remote, old) = (m(&[("yandex", mine.clone())]), m(&[("yandex", newer.clone())]), b(&[("yandex", &mine)]));
    let steps = plan(&local, &remote, &old);
    assert_eq!(steps, vec![Step::Apply("yandex".into())]);
    let mut missed = Missed::default();
    let error = crate::providers::http_error("Яндекс Музыка", reqwest::StatusCode::SERVICE_UNAVAILABLE);
    note_miss("yandex", &newer, &error, &mut missed);

    let next = next_base(&local, &remote, &old, &steps, &missed);
    let mut again = plan(&local, &remote, &next);
    drop_tried(&mut again, &remote, &mut BTreeSet::new());
    assert_eq!(again, vec![Step::Apply("yandex".into())]);
  }

  #[test]
  fn after_sync_the_next_plan_is_empty() {
    let local = m(&[("yandex", f(&[("token", "a")]))]);
    let remote = m(&[("soundcloud", f(&[("client_id", "x")]))]);
    let steps = plan(&local, &remote, &Base::new());
    let next = next_base(&local, &remote, &Base::new(), &steps, &Missed::default());
    let both = m(&[("yandex", f(&[("token", "a")])), ("soundcloud", f(&[("client_id", "x")]))]);
    assert!(plan(&both, &both, &next).is_empty());
  }

  #[test]
  fn parse_remote_keeps_known_string_fields() {
    let v = serde_json::json!({"yandex": {"token": "t"}, "vk": {"token": "x"}, "soundcloud": {"client_id": "c", "n": 1}, "spotify": "bad"});
    let r = parse_remote(&v);
    assert_eq!(r.len(), 2);
    assert_eq!(r["soundcloud"], f(&[("client_id", "c")]));
  }

  #[test]
  fn push_body_has_name_and_nulls() {
    let local: BTreeMap<String, (Fields, Option<String>)> = [("yandex".to_string(), (f(&[("token", "t")]), Some("Folzy".to_string())))].into();
    let body = push_body(&[Step::Push("yandex".into()), Step::Delete("youtube".into()), Step::Apply("spotify".into())], &local);
    assert_eq!(Value::Object(body), serde_json::json!({"yandex": {"token": "t", "name": "Folzy"}, "youtube": null}));
  }
}
