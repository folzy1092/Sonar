// Номер сборки CI отдельно от версии. С 2026-12-07 версия сборки — `X.Y.(Z+N)` без «+N» (N — `github.run_number`,
// CI передаёт его ещё в env SONAR_BUILD, Rust зашивает при сборке). Старые сборки и теги `X.Y.Z+N` ещё бывают в
// ленте и истории, поэтому сравнение — своё, «+N» понимает.
use semver::Version;

/// Номер сборки, зашитый при компиляции; без SONAR_BUILD (локальная сборка) его нет.
pub const BUILD: Option<&str> = option_env!("SONAR_BUILD");

pub fn build_number() -> Option<u64> {
  BUILD.and_then(|b| b.trim().parse().ok())
}

/// Номер сборки интерфейсу: «Настройки → О приложении» показывает `версия (сборка N)`.
#[tauri::command]
pub fn app_build() -> Option<u64> {
  build_number()
}

/// Номер из build-метаданных версии ленты (`0.5.0+4` → 4); нет метаданных или не число — 0.
fn remote_build(remote: &Version) -> u64 {
  remote.build.as_str().parse().unwrap_or(0)
}

/// Нужно ли ставить `remote` поверх текущей версии `current` со своим номером сборки `own_build`.
/// Сначала обычный порядок semver (без метаданных): новее — ставим, старее — нет. При равных версиях решает номер
/// сборки: ставим, только если номер в ленте больше своего (нет номера — считается 0).
pub fn is_newer(current: &Version, own_build: Option<u64>, remote: &Version) -> bool {
  match remote.cmp_precedence(current) {
    std::cmp::Ordering::Greater => true,
    std::cmp::Ordering::Less => false,
    std::cmp::Ordering::Equal => remote_build(remote) > own_build.unwrap_or(0),
  }
}

#[cfg(test)]
mod tests {
  use super::*;

  fn v(s: &str) -> Version {
    Version::parse(s).unwrap()
  }

  #[test]
  fn newer_patch_is_update() {
    assert!(is_newer(&v("0.5.0"), None, &v("0.5.1")));
  }

  #[test]
  fn same_version_bigger_build_is_update() {
    assert!(is_newer(&v("0.5.0+3"), Some(3), &v("0.5.0+4")));
  }

  #[test]
  fn same_version_equal_build_is_not_update() {
    assert!(!is_newer(&v("0.5.0+3"), Some(3), &v("0.5.0+3")));
  }

  #[test]
  fn same_version_smaller_build_is_not_update() {
    assert!(!is_newer(&v("0.5.0+3"), Some(3), &v("0.5.0+2")));
  }

  #[test]
  fn old_numbering_is_not_update() {
    assert!(!is_newer(&v("0.5.0"), Some(3), &v("0.4.355")));
  }

  #[test]
  fn remote_without_build_is_not_update() {
    assert!(!is_newer(&v("0.5.0"), Some(3), &v("0.5.0")));
    assert!(!is_newer(&v("0.5.0"), None, &v("0.5.0")));
  }

  #[test]
  fn local_build_without_number_updates_to_numbered_remote() {
    assert!(is_newer(&v("0.5.0"), None, &v("0.5.0+1")));
  }

  #[test]
  fn non_numeric_build_counts_as_zero() {
    assert!(!is_newer(&v("0.5.0"), None, &v("0.5.0+abc")));
  }

  #[test]
  fn prerelease_of_newer_version_is_update() {
    assert!(is_newer(&v("0.5.0"), None, &v("0.5.1-beta.1")));
  }
}
