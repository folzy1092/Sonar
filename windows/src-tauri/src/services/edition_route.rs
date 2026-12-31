//! Process-local capability to resolve an already selected provider edition.
//! No audio, provider secrets, or upstream URLs are stored here.
use std::collections::VecDeque;
use std::time::{Duration, Instant};

const CAPACITY: usize = 128;
const TTL: Duration = Duration::from_secs(30 * 60);

#[derive(Clone)]
pub(super) struct Route {
  pub(super) original: String,
  pub(super) alternate: String,
  pub(super) scope: (u64, u64),
  until: Instant,
}
#[derive(Default)]
pub(super) struct EditionRoutes {
  revision: u64,
  routes: VecDeque<(String, Route)>,
}
impl EditionRoutes {
  pub(super) fn revision(&self) -> u64 { self.revision }
  pub(super) fn invalidate(&mut self) {
    self.revision = self.revision.wrapping_add(1);
    self.routes.clear();
  }
  pub(super) fn invalidate_source(&mut self, original: &str) {
    self.revision = self.revision.wrapping_add(1);
    self.routes.retain(|(_, route)| route.original != original);
  }
  pub(super) fn issue(&mut self, original: &str, alternate: &str, scope: (u64, u64), revision: u64, now: Instant) -> Option<String> {
    if revision != self.revision || original == alternate { return None }
    let mut random = [0u8; 16];
    getrandom::fill(&mut random).ok()?;
    let token: String = random.iter().map(|byte| format!("{byte:02x}")).collect();
    if self.routes.iter().any(|(key, _)| key == &token) { return None }
    self.routes.retain(|(_, r)| r.until > now && r.scope == scope);
    if self.routes.len() >= CAPACITY { self.routes.pop_front(); }
    self.routes.push_back((token.clone(), Route { original: original.into(), alternate: alternate.into(), scope, until: now + TTL }));
    Some(token)
  }
  /// An already valid ticket stays available while its authorized stream
  /// actually delivers bytes. An expired/revoked ticket can never revive.
  pub(super) fn touch(&mut self, token: &str, scope: (u64, u64), now: Instant) -> bool {
    if let Some((_, route)) = self.routes.iter_mut().find(|(key, route)| key == token && route.scope == scope && route.until > now) {
      route.until = now + TTL;
      true
    } else { false }
  }
  #[cfg(test)]
  pub(super) fn expires_at(&self, token: &str) -> Option<Instant> {
    self.routes.iter().find(|(key, _)| key == token).map(|(_, route)| route.until)
  }
  pub(super) fn get(&self, token: &str, scope: (u64, u64), now: Instant) -> Option<Route> {
    if token.len() != 32 || !token.bytes().all(|b| b.is_ascii_hexdigit()) { return None }
    self.routes.iter().find(|(key, route)| key == token && route.scope == scope && route.until > now)
      .map(|(_, route)| route.clone())
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  #[test]
  fn repeated_ranges_bound_to_exact_epoch_and_preference() {
    let now = Instant::now();
    let mut map = EditionRoutes::default();
    let token = map.issue("ym:1", "ym:2", (7, 1), map.revision(), now).unwrap();
    assert_eq!(map.get(&token, (7, 1), now).unwrap().alternate, "ym:2");
    assert_eq!(map.get(&token, (7, 1), now + Duration::from_secs(10)).unwrap().original, "ym:1");
    assert!(map.get(&token, (8, 1), now).is_none());
    assert!(map.get(&token, (7, 2), now).is_none());
    assert!(map.get(&token, (7, 1), now + TTL).is_none());
    let revision = map.revision();
    map.invalidate();
    assert!(map.get(&token, (7, 1), now).is_none());
    assert!(map.issue("ym:1", "ym:2", (7, 1), revision, now).is_none());
  }
  #[test]
  fn only_current_active_delivery_extends_idle_expiry() {
    let now = Instant::now();
    let mut map = EditionRoutes::default();
    let token = map.issue("ym:1", "ym:2", (7, 1), 0, now).unwrap();
    let near = now + TTL - Duration::from_secs(1);
    assert!(!map.touch(&token, (8, 1), near));
    assert!(map.touch(&token, (7, 1), near));
    assert!(map.get(&token, (7, 1), now + TTL).is_some());
    assert!(!map.touch(&token, (7, 1), near + TTL));
    assert!(map.get(&token, (7, 1), near + TTL).is_none());
    map.invalidate();
    assert!(!map.touch(&token, (7, 1), near));
  }
  #[test]
  fn pin_revocation_and_capacity() {
    let now = Instant::now();
    let mut map = EditionRoutes::default();
    let first = map.issue("ym:1", "ym:2", (1, 1), 0, now).unwrap();
    let other = map.issue("ym:3", "ym:4", (1, 1), 0, now).unwrap();
    map.invalidate_source("ym:1");
    assert!(map.get(&first, (1, 1), now).is_none());
    assert!(map.get(&other, (1, 1), now).is_some());
    assert!(map.issue("ym:1", "ym:2", (1, 1), 0, now).is_none());
    for _ in 0..CAPACITY { map.issue("ym:3", "ym:4", (1, 1), map.revision(), now).unwrap(); }
    assert_eq!(map.routes.len(), CAPACITY);
    assert!(map.get(&other, (1, 1), now).is_none());
  }
}
