//! Yandex auth attempts and admitted catalog generations are different clocks.
//! All mutations are made under Core.ym's write lock; network calls happen outside it.
use std::sync::atomic::{AtomicU64, Ordering};

#[derive(Default)]
pub(super) struct Lifecycle {
  attempt: AtomicU64,
  generation: AtomicU64,
}

impl Lifecycle {
  pub(super) fn begin(&self) -> u64 { self.attempt.fetch_add(1, Ordering::AcqRel).wrapping_add(1) }
  pub(super) fn latest(&self, attempt: u64) -> bool { self.attempt.load(Ordering::Acquire) == attempt }
  pub(super) fn generation(&self) -> u64 { self.generation.load(Ordering::Acquire) }
  pub(super) fn changed(&self) { self.generation.fetch_add(1, Ordering::AcqRel); }
  pub(super) fn revoked(&self) { self.begin(); self.changed(); }
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn latest_started_attempt_survives_older_verification() {
    let life = Lifecycle::default();
    let first = life.begin();
    let latest = life.begin();
    assert!(!life.latest(first));
    assert!(life.latest(latest));
    assert_eq!(life.generation(), 0, "attempting a new login does not revoke the already admitted account");
    life.changed();
    assert_eq!(life.generation(), 1);
  }

  #[test]
  fn disconnect_and_aba_revoke_attempts_and_old_metadata_generation() {
    let life = Lifecycle::default();
    let in_flight = life.begin();
    let a = life.generation();
    life.revoked();
    assert!(!life.latest(in_flight));
    let again = life.begin();
    assert!(life.latest(again));
    life.changed();
    assert_ne!(life.generation(), a);
  }
}
