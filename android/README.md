# Sonar для Android

Kotlin, Jetpack Compose, Media3/ExoPlayer; Android 8+ (API 26). Версия исходников — **1.2.0**,
публичный релиз — 1.1.1. [Статус всех платформ](../README.md).

## Сборка и проверки

JDK 17, Android SDK согласно `app/build.gradle.kts`, Gradle Wrapper из репозитория.

```bash
cd android
./gradlew testDebugUnitTest assembleDebug --no-daemon
```

На Windows — `gradlew.bat`. Версии зависимостей задаёт `gradle/libs.versions.toml`, номер сборки — CI.
Локальный debug APK не предназначен для публикации. Подписанный штатный кандидат собирается из main
через [android.yml](../.github/workflows/android.yml) по [порядку выпуска](../docs/RELEASE_CANDIDATES.md).
Устанавливается APK с проверкой совместимости подписи; [каналы обновлений](../docs/UPDATE_CHANNELS.md).

## Где что

Относительно `app/src/main/java/com/folzy/sonar/`:

| Путь | Назначение |
|---|---|
| `SonarActivity.kt`, `SonarApp.kt` | точка входа приложения, системные ссылки |
| `app/root/`, `app/nav/` | навигация, оболочка, мини-плеер |
| `features/`, `ui/` | экраны, общие элементы и тема |
| `playback/` | очередь, MediaSession, аудиофокус, воспроизведение |
| `core/providers/`, `core/library/` | источники и медиатека |
| `core/blend/`, `core/home/` | сведение и рекомендации |
| `core/account/`, `core/sync/`, `core/update/` | аккаунт, синхронизация, обновление |
| `core/i18n/` | локализация |

Переводы и иконки генерируются существующими скриптами в `scripts/`.
Тесты — `app/src/test/`, протоколы проверки — `qa/`.
Android следует общей логике мобильного интерфейса, но паритет проверяется по конкретным функциям.
См. [матрицу платформ](../docs/ANDROID_MATRIX.md) (исторический срез), [карту](../docs/MAP.md),
[текущую передачу](../docs/HANDOFF.md). Unit-тест и успешный APK не подтверждают поведение на реальном телефоне.
