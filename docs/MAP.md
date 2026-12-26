# Sonar — карта проекта

Актуальный срез структуры на 26 декабря 2026, main `2dd43a25`. Это карта исходников,
не реестр готовности функций. Для состояния продукта — [README](../README.md),
[HANDOFF](HANDOFF.md) и [SONAR_PLAN_INDEX](SONAR_PLAN_INDEX.md).

## Корень

| Путь | Назначение |
|---|---|
| `AGENTS.md`, `README.md`, `LICENSE` | правила работы, обзор, лицензия |
| `windows/`, `ios/`, `android/` | три клиента |
| `server/`, `site/` | сервер и сайт |
| `shared/` | контракт профиля настроек, знак Deep, проверочные данные Studio |
| `brand/`, `design/` | фирменные материалы, дизайн и прототипы |
| `updates/` | исторические манифесты, история выпусков, векторы и подписи |
| `.github/workflows/` | проверки, сборки и подготовка кандидатов |

## Windows · Tauri 2 + Svelte 5

| Путь внутри windows/ | Назначение |
|---|---|
| `src/App.svelte`, `src/app/` | оболочка, навигация, окно, мини-плеер |
| `src/pages/`, `src/components/` | страницы и общие UI-компоненты |
| `src/player/`, `src/lyrics/` | транспорт, очередь, сведение, тексты |
| `src/theme/`, `src/i18n/`, `src/lib/` | токены, локализация, состояния и IPC |
| `src-tauri/src/providers/`, `src-tauri/src/local/` | каталог, источники и локальные файлы |
| `src-tauri/src/store/`, `src-tauri/src/account.rs` | локальная БД и аккаунт |
| `src-tauri/src/stream.rs`, `src-tauri/src/media.rs` | локальный транспорт, медиа-клавиши |
| `src-tauri/src/secrets.rs`, `src-tauri/src/github_dev.rs` | хранилище доступа и обновления Dev |
| `src-tauri/tauri.conf.json`, `package.json` | конфигурация клиента и версия |
| `tests/`, `scripts/` | стенды и проверочные сценарии |

[README Windows](../windows/README.md).

## iPhone · SwiftUI

| Путь внутри ios/ | Назначение |
|---|---|
| `project.yml` | XcodeGen, версия, цели Sonar, SonarWidget, SonarTests |
| `Sonar/App/` | точка входа, навигация и deep links |
| `Sonar/Core/` | модели, API, источники, медиатека, настройки, синк |
| `Sonar/Playback/` | аудиодвижок, деки, очередь, аудиосессия, системный плеер |
| `Sonar/DesignSystem/`, `Sonar/Features/` | темы, компоненты и экраны |
| `Sonar/Update/`, `Packages/` | обновления и локальные пакеты подписи/ZIP |
| `SonarWidget/`, `SonarTests/`, `scripts/` | виджет, XCTest и проверочные стенды |

[README iPhone](../ios/README.md).

## Android · Kotlin + Compose + Media3

Основной код: `android/app/src/main/java/com/folzy/sonar/`.

| Путь внутри этого пакета | Назначение |
|---|---|
| `SonarActivity.kt`, `SonarApp.kt`, `app/` | запуск, навигация, оболочка |
| `features/`, `ui/` | экраны, компоненты, дизайн |
| `playback/` | PlaybackService, QueuePlayer, очередь и аудиофокус |
| `core/providers/`, `core/library/`, `core/home/` | источники, библиотека, Mix |
| `core/blend/`, `core/account/`, `core/sync/`, `core/update/` | сведение, аккаунт, синхронизация, обновление |

Версия и SDK: `android/app/build.gradle.kts`; зависимости: `android/gradle/libs.versions.toml`.
Переводы/иконки: `android/i18n/`, `android/scripts/`; тесты: `android/app/src/test/`, `android/qa/`.
[README Android](../android/README.md).

## Сервер · Python 3.13 + FastAPI + aiogram + SQLite

| Путь внутри server/ | Назначение |
|---|---|
| `sonar/__main__.py`, `sonar/web.py` | запуск HTTP и Telegram-бота, маршрутизация |
| `sonar/config.py`, `sonar/startup_environment.py`, `sonar/env_sort.py` | конфигурация и диагностика запуска |
| `sonar/db.py`, `sonar/accounts.py`, `sonar/sessions.py` | SQLite, аккаунты и сессии |
| `sonar/api/`, `sonar/admin/`, `sonar/bot/` | API, админка и бот |
| `sonar/sync.py`, `sonar/rooms.py`, `sonar/friends.py`, `sonar/dm.py` | синк, комнаты, друзья, сообщения |
| `sonar/payments.py`, `sonar/platega.py`, `sonar/premium.py` | платежи, провайдер и подписки |
| `sonar/backup_jobs.py`, `sonar/backup_archive.py`, `sonar/backup_store.py` | создание, расписание, хранение резервных копий |
| `sonar/builds.py`, `sonar/releases.py`, `sonar/update_signing.py` | сборки и проверка обновлений |
| `sonar/release-notes/` | заметки по версиям для сборок и публикации |
| `deploy/sync.py`, `sonar/updater.py` | обновление серверной части и сайта |
| `tests/`, `scripts/`, `tools/` | тесты, обслуживание и диагностика |

Данные хостинга и секреты находятся вне Git, не в дереве исходников.
Основные контракты: [API](API.md), [DB](DB.md), [SETTINGS](SETTINGS.md), [ROOMS](ROOMS.md),
[BACKUP_RESTORE](BACKUP_RESTORE.md).

## Сайт · Astro

`site/src/pages/` — страницы (включая языковые маршруты), `site/src/components/` — компоненты,
`site/src/layouts/` — оболочки, `site/src/styles/` — стили, `site/src/i18n/` — переводы,
`site/src/scripts/` — интерактивность, `site/public/` — статические данные, `site/tests/` — тесты.
Сборка `site/dist/` упаковывается CI в служебный релиз `site-latest` и устанавливается сервером,
а не GitHub Pages.

## CI и выпуск

| Workflow | Назначение |
|---|---|
| [release-candidates.yml](../.github/workflows/release-candidates.yml) | координатор кандидатов из main |
| [windows.yml](../.github/workflows/windows.yml), [ios.yml](../.github/workflows/ios.yml), [android.yml](../.github/workflows/android.yml) | платформенные проверки и пакеты |
| [server.yml](../.github/workflows/server.yml), [site.yml](../.github/workflows/site.yml) | pytest и сборка сайта |
| [dev-studio.yml](../.github/workflows/dev-studio.yml) | проверочные стенды Studio |

Кандидат в GitHub, доступность в боте и публичный выпуск — разные состояния.
[RELEASE_CANDIDATES](RELEASE_CANDIDATES.md), [UPDATE_CHANNELS](UPDATE_CHANNELS.md).

## Правила раскладки

- Клиентские провайдеры работают со своими источниками; серверные API и хранилище не заменяют аудиодвижок клиента.
- Новые экраны используют общие компоненты, семантические токены темы, иконки и переводные ключи.
- Настройки и API меняются вместе с контрактами, тестами и затрагиваемыми платформами.
- Не использовать старые пути или схемы как доказательство реализации; проверять дерево текущего SHA.
- Частные архивы, ключи подписи и окружение не включать в Git.

Предыдущая подробная схема (история раннего проекта): [MAP.md до актуализации](https://github.com/folzy1092/Sonar/blob/2dd43a2564d8797d9909a6127d813c41322a48e1/docs/MAP.md).
