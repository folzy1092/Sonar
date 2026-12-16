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

/// Ручное назначение канала допускает откат, но не повторную установку того же файла.
pub fn should_update(current: &Version, remote: &Version, published: Option<i64>, selected: bool) -> bool {
  (selected && remote != current)
    || newer_by_date(current, remote, option_env!("SONAR_RELEASE_AT").and_then(|v| v.parse().ok()), published)
}

fn newer_by_date(current: &Version, remote: &Version, installed: Option<i64>, published: Option<i64>) -> bool {
  current != remote && installed.zip(published).is_some_and(|(own, date)| date > own)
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
  fn pinned_release_can_go_back_once() {
    assert!(should_update(&v("1.0.418"), &v("1.0.1"), Some(1), true));
    assert!(!should_update(&v("1.0.1"), &v("1.0.1"), Some(1), true));
    assert!(!newer_by_date(&v("1.0.1"), &v("9.0.0"), None, Some(1)));
  }
}
