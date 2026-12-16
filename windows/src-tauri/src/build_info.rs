// Windows CI подписывает X.Y.Z+N. Версия продукта X.Y.Z и номер сборки N показываются отдельно.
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

/// CI фиксирует UTC до сборки. Одинаковый релиз не предлагаем повторно, даже если его
/// перенесли в другой канал позже. Без даты у локальных сборок остаётся старое сравнение.
pub fn should_update(current: &Version, remote: &Version, published: Option<i64>) -> bool {
  newer_by_date(current, remote, option_env!("SONAR_RELEASE_AT").and_then(|v| v.parse().ok()), published)
}

fn newer_by_date(current: &Version, remote: &Version, installed: Option<i64>, published: Option<i64>) -> bool {
  match installed {
    Some(own) => current != remote && published.is_some_and(|date| date > own),
    None => is_newer(current, build_number(), remote),
  }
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
  fn release_time_wins_over_patch_and_build_number() {
    let own = v("1.0.418");
    assert!(newer_by_date(&own, &v("1.0.1+2"), Some(100), Some(101)));
    assert!(!newer_by_date(&own, &v("9.0.0"), Some(100), Some(99)));
    assert!(!newer_by_date(&own, &own, Some(100), Some(105)));
    assert!(!newer_by_date(&own, &v("9.0.0"), Some(100), None));
    assert!(!newer_by_date(&own, &v("9.0.0"), Some(100), Some(100)));
    assert!(newer_by_date(&v("1.0.1+50"), &v("1.0.1+1"), Some(100), Some(101)));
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
