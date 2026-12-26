//! Неподделываемая область подтверждения. Смена/выход/повторный вход даже в тот же аккаунт
//! происходят под тем же замком, что атомарная запись подтвержденного локального профиля.
use crate::settings_profile_v2_codec::{Pairs,ProfileError};
use serde_json::json;
use std::sync::{Arc,Mutex,MutexGuard};
use std::time::{Duration,Instant};

const REVIEW_TTL: Duration=Duration::from_secs(10*60);

#[derive(Clone,Debug,PartialEq,Eq)]
pub(crate) enum Owner {
  Unknown,
  Guest,
  Account { namespace: String, id: String },
}

impl Owner {
  pub(crate) fn store_key(&self) -> Result<String,ProfileError> {
    match self {
      Self::Unknown => Err(ProfileError::Unavailable),
      Self::Guest => Ok("guest".into()),
      // Внутренний ключ SQLite, никогда не в IPC/файле. JSON различает границы обеих строк.
      Self::Account { namespace,id } => Ok(json!(["account",namespace,id]).to_string()),
    }
  }
}

pub(crate) enum Action {
  Portable(Box<crate::settings_portable::Plan>),
  Apply { values: Pairs, before: Pairs },
  Clear { before: Pairs, base: Pairs },
}

struct Pending {
  token: String,
  action: Action,
  generation: u64,
  when: Instant,
  language: Option<String>,
}

struct Scope {
  owner: Owner,
  generation: u64,
  pending: Option<Pending>,
  notify: Option<Arc<dyn Fn()+Send+Sync>>,
}

impl Scope {
  fn stamp(&self) -> String { format!("v2-{:016x}",self.generation) }
}

pub(crate) struct Reviews(Mutex<Scope>);

impl Default for Reviews {
  fn default() -> Self {
    Self(Mutex::new(Scope { owner:Owner::Unknown,generation:0,pending:None,notify:None }))
  }
}

impl Reviews {
  fn lock(&self) -> Result<MutexGuard<'_,Scope>,ProfileError> {
    self.0.lock().map_err(|_|ProfileError::Unavailable)
  }

  pub(crate) fn on_change(&self,notify:impl Fn()+Send+Sync+'static) {
    self.0.lock().unwrap_or_else(|e|e.into_inner()).notify=Some(Arc::new(notify));
  }

  /// Не вызываем listeners под lock: они снова читают текущее поколение, а не значения
  /// из устаревшего события. У Unknown есть токен, но нет ни одной области SQLite.
  fn notify_after(guard:MutexGuard<'_,Scope>,changed:bool) {
    let notify=if changed {guard.notify.clone()}else{None};
    drop(guard);
    if let Some(notify)=notify {notify()}
  }

  /// Для существующего нативного auth lifecycle, не из WebView payload. Вызывать на каждую
  /// границу session install/forget, не на /me refresh. Один guard линеаризует смену с записью.
  pub(crate) fn change(&self, owner: Owner) -> Result<(),ProfileError> {
    self.transition(||Ok(owner))
  }

  pub(crate) fn transition(&self, auth: impl FnOnce()->Result<Owner,ProfileError>) -> Result<(),ProfileError> {
    let mut guard=self.lock()?;
    let owner=auth()?;
    guard.owner=owner;
    guard.generation=guard.generation.wrapping_add(1);
    guard.pending=None;
    Self::notify_after(guard,true);
    Ok(())
  }

  /// Нативные переходы сессии: mutating auth IO и смена области происходят вместе.
  /// Результат исходной auth-команды не скрывается из-за локального профиля.
  pub(crate) fn session_update<T>(&self, f: impl FnOnce()->(Option<Owner>,T)) -> T {
    let mut guard=self.0.lock().unwrap_or_else(|e|e.into_inner());
    let (owner,res)=f();
    let changed=owner.is_some();
    if let Some(owner)=owner {
      guard.owner=owner;
      guard.generation=guard.generation.wrapping_add(1);
      guard.pending=None;
    }
    Self::notify_after(guard,changed);
    res
  }

  /// Первичное состояние и повторная локальная сверка не сбивают превью того же входа.
  pub(crate) fn observe<T>(&self, f: impl FnOnce()->(Option<Owner>,T)) -> T {
    let mut guard=self.0.lock().unwrap_or_else(|e|e.into_inner());
    let (owner,res)=f();
    let changed=owner.as_ref().is_some_and(|new|new!=&guard.owner);
    if let Some(owner)=owner && changed {
      guard.owner=owner;
      guard.generation=guard.generation.wrapping_add(1);
      guard.pending=None;
    }
    Self::notify_after(guard,changed);
    res
  }

  pub(crate) fn with_owner<T>(&self, read: impl FnOnce(&str)->Result<T,ProfileError>) -> Result<T,ProfileError> {
    self.with_scoped_owner(|scope,_|read(scope))
  }

  pub(crate) fn with_runtime_owner<T>(&self, read:impl FnOnce(Option<&str>,&str)->Result<T,ProfileError>)->Result<T,ProfileError> {
    let guard=self.lock()?;
    let token=guard.stamp();
    let known=guard.owner.store_key().ok();
    read(known.as_deref(),&token)
  }

  pub(crate) fn with_scoped_owner<T>(&self, read: impl FnOnce(&str,&str)->Result<T,ProfileError>) -> Result<T,ProfileError> {
    let guard=self.lock()?;
    let token=guard.stamp();
    read(&guard.owner.store_key()?,&token)
  }

  /// Keep the reviewed generation and the actual commit under the same lock.
  pub(crate) fn with_expected_owner<T>(&self, expected: &str, run: impl FnOnce(&str)->Result<T,ProfileError>) -> Result<T,ProfileError> {
    self.with_scoped_owner(|scope,current| if expected == current {run(scope)} else {Err(ProfileError::Stale)})
  }

  /// Очередь принадлежит конкретному входу. Совпадения id после A → B → A недостаточно.
  pub(crate) fn with_player<T>(&self, expected: &str, account: &str, run: impl FnOnce() -> T) -> Result<T,ProfileError> {
    let guard=self.lock()?;
    let matches=match &guard.owner {
      Owner::Account { id, .. } => account==id,
      Owner::Guest => account=="local",
      Owner::Unknown => false,
    };
    if !matches || guard.stamp()!=expected { return Err(ProfileError::Stale) }
    Ok(run())
  }

  pub(crate) fn prepare<T>(
    &self, expected: &str, token: String, language: Option<String>, view: impl FnOnce(&str)->Result<(Action,T),ProfileError>,
  ) -> Result<T,ProfileError> {
    let mut guard=self.lock()?;
    // Выбор файла мог начаться в другой сессии даже при том же id аккаунта.
    let owner=guard.owner.store_key()?;
    if guard.stamp()!=expected { return Err(ProfileError::Stale) }
    guard.pending=None;
    let (action,shown)=view(&owner)?;
    guard.pending=Some(Pending { token,action,generation:guard.generation,when:Instant::now(),language });
    Ok(shown)
  }

  /// Поздняя отмена от закрытого диалога не должна погасить более новое подтверждение.
  pub(crate) fn cancel(&self, token:&str) -> Result<(),ProfileError> {
    let mut guard=self.lock()?;
    if guard.pending.as_ref().is_some_and(|p| p.token==token) { guard.pending=None }
    Ok(())
  }

  #[cfg(test)]
  fn preview<T>(
    &self, token: String, action: Action, language: Option<String>, view: impl FnOnce(&str,&Action)->Result<T,ProfileError>,
  ) -> Result<T,ProfileError> {
    let stamp=self.lock()?.stamp();
    self.prepare(&stamp,token,language,|scope| {
      let shown=view(scope,&action)?;
      Ok((action,shown))
    })
  }

  #[cfg(test)]
  fn confirm<T>(
    &self, token: &str, run: impl FnOnce(&str,Action,Option<&str>)->Result<T,ProfileError>,
  ) -> Result<T,ProfileError> {
    self.confirm_scoped(token,|scope,_,action,language|run(scope,action,language))
  }

  pub(crate) fn confirm_scoped<T>(
    &self, token: &str, run: impl FnOnce(&str,&str,Action,Option<&str>)->Result<T,ProfileError>,
  ) -> Result<T,ProfileError> {
    let mut guard=self.lock()?;
    if !guard.pending.as_ref().is_some_and(|p| p.token==token && p.generation==guard.generation && p.when.elapsed()<=REVIEW_TTL) {
      return Err(ProfileError::Stale)
    }
    let pending=guard.pending.take().ok_or(ProfileError::Stale)?;
    let token=guard.stamp();
    run(&guard.owner.store_key()?,&token,pending.action,pending.language.as_deref())
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  fn owner(id:&str) -> Owner { Owner::Account { namespace:"test".into(),id:id.into() } }

  #[test]
  fn guest_unknown_and_accounts_do_not_alias() {
    let reviews=Reviews::default();
    assert_eq!(reviews.with_owner(|s|Ok(s.to_owned())),Err(ProfileError::Unavailable));
    reviews.change(Owner::Guest).unwrap();
    let guest=reviews.with_owner(|s|Ok(s.to_owned())).unwrap();
    reviews.change(owner("guest")).unwrap();
    assert_ne!(guest,reviews.with_owner(|s|Ok(s.to_owned())).unwrap());
  }

  #[test]
  fn scope_notification_reads_latest_and_unknown_has_no_sqlite_owner() {
    let reviews=Arc::new(Reviews::default());
    let latest=Arc::new(Mutex::new(Vec::new()));
    let monitor=latest.clone();
    let weak=Arc::downgrade(&reviews);
    reviews.on_change(move||{
      let bound=weak.upgrade().unwrap().with_runtime_owner(|s,t|Ok((s.map(str::to_owned),t.to_owned()))).unwrap();
      monitor.lock().unwrap().push(bound);
    });
    reviews.change(owner("A")).unwrap();
    reviews.change(Owner::Unknown).unwrap();
    assert_eq!(reviews.with_owner(|s|Ok(s.to_owned())),Err(ProfileError::Unavailable));
    let g=latest.lock().unwrap();
    assert!(g[0].0.is_some() && g[1].0.is_none());
    assert_ne!(g[0].1,g[1].1);
  }

  #[test]
  fn same_id_relogin_and_a_b_a_invalidate_old_preview_and_clear() {
    let reviews=Reviews::default();
    reviews.change(owner("A")).unwrap();
    reviews.preview("read".into(),Action::Clear { before:Pairs::new(), base:Pairs::new() },None,|_,_|Ok(())).unwrap();
    reviews.change(owner("B")).unwrap();
    reviews.change(owner("A")).unwrap();
    assert_eq!(reviews.confirm("read",|_,_,_|Ok(())),Err(ProfileError::Stale));
    reviews.preview("again".into(),Action::Apply { values:Pairs::new(), before:Pairs::new() },None,|_,_|Ok(())).unwrap();
    reviews.change(owner("A")).unwrap();
    assert_eq!(reviews.confirm("again",|_,_,_|Ok(())),Err(ProfileError::Stale));
  }

  #[test]
  fn old_short_preset_stamp_cannot_commit_after_aba() {
    let reviews=Reviews::default();
    reviews.change(owner("A")).unwrap();
    let original=reviews.with_scoped_owner(|_,token|Ok(token.to_owned())).unwrap();
    assert_eq!(reviews.with_expected_owner(&original,|_|Ok(())),Ok(()));
    reviews.change(owner("B")).unwrap();
    reviews.change(owner("A")).unwrap();
    assert_eq!(reviews.with_expected_owner(&original,|_|panic!("stale write")), Err::<(),_>(ProfileError::Stale));
  }

  #[test]
  fn stale_file_chooser_cannot_review_a_new_session_or_revoke_its_dialog() {
    let reviews=Reviews::default();
    reviews.change(owner("A")).unwrap();
    let stamp=reviews.lock().unwrap().stamp();
    reviews.change(owner("B")).unwrap();
    reviews.change(owner("A")).unwrap();
    let reset=||Action::Clear { before:Pairs::new(),base:Pairs::new() };
    reviews.preview("fresh".into(),reset(),None,|_,_|Ok(())).unwrap();
    assert_eq!(reviews.prepare(&stamp,"late".into(),None,|_|panic!("stale read")),Err::<(),_>(ProfileError::Stale));
    reviews.cancel("late").unwrap();
    assert!(reviews.confirm("fresh",|_,_,_|Ok(())).is_ok());
    reviews.preview("cancel".into(),reset(),None,|_,_|Ok(())).unwrap();
    reviews.cancel("cancel").unwrap();
    reviews.cancel("cancel").unwrap();
    assert_eq!(reviews.confirm("cancel",|_,_,_|panic!("cancelled commit")),Err::<(),_>(ProfileError::Stale));
  }

  #[test]
  fn only_latest_ticket_can_commit_once_even_after_error() {
    let reviews=Reviews::default();
    reviews.change(Owner::Guest).unwrap();
    reviews.preview("one".into(),Action::Clear { before:Pairs::new(), base:Pairs::new() },None,|_,_|Ok(())).unwrap();
    reviews.preview("two".into(),Action::Clear { before:Pairs::new(), base:Pairs::new() },Some("en".into()),|_,_|Ok(())).unwrap();
    assert_eq!(reviews.confirm("one",|_,_,_|Ok(())),Err(ProfileError::Stale));
    assert_eq!(reviews.confirm("two",|scope,action,language|{
      assert_eq!(scope,"guest");
      assert!(matches!(action,Action::Clear{..}));
      assert_eq!(language,Some("en"));
      Err::<(),_>(ProfileError::Unavailable)
    }),Err(ProfileError::Unavailable));
    assert_eq!(reviews.confirm("two",|_,_,_|Ok(())),Err(ProfileError::Stale));
  }
}


#[cfg(test)]
mod player_boundary {
  use super::*;
  use crate::store::Store;

  #[test]
  fn previous_player_request_cannot_delete_fresh_state_after_relogin() {
    let sessions = Reviews::default();
    let db = Store::memory().unwrap();
    let account = |id: &str| Owner::Account { namespace: "test".into(), id: id.to_owned() };
    let stamp = || sessions.with_runtime_owner(|_, token| Ok(token.to_owned())).unwrap();
    assert!(sessions.with_player(&stamp(), "local", || ()).is_err());
    sessions.change(account("a")).unwrap();
    let old = stamp();
    sessions.with_player(&old, "a", || db.snapshot_save("a", 1, "first")).unwrap().unwrap();
    sessions.change(account("b")).unwrap();
    assert!(sessions.with_player(&stamp(), "a", || panic!()).is_err());
    assert!(sessions.with_player(&old, "b", || panic!()).is_err());
    sessions.change(account("a")).unwrap();
    sessions.with_player(&stamp(), "a", || db.snapshot_save("a", 2, "second")).unwrap().unwrap();
    assert!(sessions.with_player(&old, "a", || db.snapshot_clear(Some("a"))).is_err());
    assert!(sessions.with_player(&old, "a", || db.snapshot_load("a")).is_err());
    assert!(sessions.with_player(&old, "a", || db.snapshot_save("a", 3, "late")).is_err());
    let cur = db.snapshot_load("a").unwrap();
    assert_eq!(cur.attempts, 0);
    assert_eq!(cur.cur.as_deref(), Some("second"));
    sessions.change(Owner::Guest).unwrap();
    sessions.with_player(&stamp(), "local", || ()).unwrap();
    assert!(sessions.with_player(&stamp(), "a", || panic!()).is_err());
  }
}
