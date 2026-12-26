# Sonar — карта проекта

Что должно лежать в каждой папке. Папки создаются по мере работы; если файла ещё нет —
значит, этап не начат (см. `ROADMAP.md`).

```
Sonar/
├── AGENTS.md                 инструкции для агента (читать первым)
├── README.md                 коротко о проекте
├── LICENSE                   проприетарная лицензия
├── .gitignore
│
├── docs/                     вся теория
│   ├── SONAR_PROJECT_MEMORY.md    постоянная память владельца
│   ├── SONAR_NEXT_SESSION.md      задание и договор квот
│   ├── SONAR_PROGRESS.md          состояние этапов и проверки
│   ├── TZ.md                 что делаем и зачем, объём MVP
│   ├── SPEC.md               как устроено: архитектура, стек, алгоритмы
│   ├── API.md                контракт сервера (эндпоинты, JSON)
│   ├── DB.md                 схема SQLite
│   ├── SETTINGS.md           каталог всех настроек с ключами и умолчаниями
│   ├── LYRICS.md             модуль синхронизации текстов: часы, поиск строки, прогресс слова, оффсет
│   ├── WAVE.md               спека доработки «Моей волны»: этапы, веса, проверки
│   ├── BOT.md                Telegram-бот: экраны, вход и быстрая ссылка, окно подтверждения, репорты, /status
│   ├── ADMIN.md              админ-панель на сайте (с сервером): сборки в два клика, аккаунты, устройства, флаги
│   ├── HANDOFF.md            передача контекста между сессиями: сделано, решения, открытые вопросы
│   ├── PLATFORMS.md          iOS и Windows: одна структура разделов, что где, что отличается
│   ├── MAP.md                этот файл
│   ├── PSEUDOCODE.md         псевдокод ключевых алгоритмов
│   └── ROADMAP.md            этапы и план по дням
│
│   ├── mobile/               photo_1..20, player, likes
│   └── pc/                   Screenshot_1..18
│
├── site/                     GitHub Pages → try-sonar.ru (статический сайт)
│   ├── index.html            что такое Sonar + «Скачать IPA» (последний релиз)
│   ├── 404.html              трюк для /@username: рисует профиль через GET /public/users/…
│   ├── CNAME                 try-sonar.ru
│   └── assets/
│
├── brand/                    иконки, лого, фирменные материалы (brand/README.md); app-icons/ — генератор значков приложения
│
├── updates/                  читается приложением с raw.githubusercontent.com
│   ├── update.json           какую сборку объявить (общий, формат Shadow)
│   ├── ios-update.json       заморожен с 2026-12-02: iPhone-сборки объявляет сервер (API.md «Обновления»)
│   └── changelog.json        изменения по сборкам, новые сверху (`platform`: windows / ios)
│
├── server/                   Python 3.13
│   ├── sonar/                пакет приложения
│   │   ├── __main__.py       `python -m sonar`: uvicorn + бот + cloudflared в одном процессе
│   │   ├── config.py         env → Settings (pydantic-settings)
│   │   ├── app.py            FastAPI(), подключение роутеров, обработчик ошибок
│   │   ├── db/
│   │   │   ├── engine.py     async engine, WAL, сессии
│   │   │   ├── models.py     SQLAlchemy-модели (по DB.md)
│   │   │   └── rev.py        next_rev() — глобальный счётчик синка
│   │   ├── security/
│   │   │   ├── passwords.py  argon2id hash/verify
│   │   │   ├── tokens.py     сессии, ключи API, хэши
│   │   │   ├── crypto.py     Fernet для токенов сервисов
│   │   │   └── ratelimit.py  лимиты входа/регистрации (в памяти)
│   │   ├── routers/          тонкие: валидация → вызов services → ответ
│   │   │   ├── auth.py       register, login, logout, telegram start/poll
│   │   │   ├── me.py         профиль, пароль, устройства
│   │   │   ├── services.py   подключение SC/Яндекса, фантомные плейлисты, импорт
│   │   │   ├── catalog.py    search, tracks, stream, related, albums, artists
│   │   │   ├── home.py       главная, волна
│   │   │   ├── library.py    лайки, плейлисты
│   │   │   ├── player.py     состояние, plays, stats
│   │   │   ├── sync.py       pull, push, snapshot, replace
│   │   │   ├── integrations.py  ключ API
│   │   │   ├── now.py        GET /oauth/now (формат для внешних виджетов)
│   │   │   └── updates.py    manifest.plist
│   │   ├── providers/        вся работа с внешними сервисами — только здесь
│   │   │   ├── base.py       Protocol Provider + модели Track/StreamInfo/...
│   │   │   ├── soundcloud.py
│   │   │   ├── yandex.py
│   │   │   └── registry.py   ref "sc:…" → нужный провайдер с токеном пользователя
│   │   ├── domain/           логика без HTTP
│   │   │   ├── wave.py       своя волна: кандидаты, сигналы, разнообразие
│   │   │   ├── stats.py      агрегаты
│   │   │   ├── sync.py       применение ops, конфликты
│   │   │   ├── now.py        сборка JSON «сейчас играет» из player_state
│   │   ├── bot/              aiogram 3: вход, привязка, команды админа
│   │   │   ├── handlers.py   /start (приветствие, login_…, link_…), подтверждение входа
│   │   │   ├── user.py       /services, /profile, /stats (кратко по периодам), /apikey (сброс ключа),
│   │   │   │                 удаление присланных токенов
│   │   │   ├── texts.py      все тексты бота (ru, en)
│   │   │   └── admin.py      /user, /setlogin, /ban, /unban, /logout_all, /stats,
│   │   │                     /broadcast (только владелец)
│   │   ├── media.py          аватары и свой фон: проверка, ресайз (Pillow), лимиты
│   │   └── util/             время, ULID, логирование с фильтром токенов
│   ├── tools/                разовые скрипты проверки, не часть сервера
│   │   ├── check_sc.py       поток SoundCloud по client_id + OAuth
│   │   └── check_ym.py       пускает ли Яндекс с этого IP: поиск, трек, download-info, похожие
│   ├── migrations/           Alembic
│   ├── tests/                pytest, без сети: провайдеры подменяются фейками
│   ├── bin/                  cloudflared (бинарник, коммитит workflow)
│   ├── data/                 (вне git) sonar.db, аватарки, картинки фона
│   ├── requirements.txt
│   └── .env.example
│
├── ios/
│   ├── project.yml           XcodeGen: таргеты Sonar, SonarWidget, SonarTests; bundle com.folzy.sonar
│   ├── SonarWidget/          виджет «Домой» (WidgetKit, com.folzy.sonar.widget): кнопки → sonar://play/…;
│   │                         «Моя волна» в Пункте управления и на экране блокировки, символ знака sonar.mark
│   │                         en.lproj / uk.lproj — переводы подписей (ключ — русская строка)
│   ├── Sonar/
│   │   ├── App/
│   │   │   ├── SonarApp.swift        @main, сцена
│   │   │   ├── DeepLink.swift        ссылки sonar:// (play/liked|wave|quick — виджет)
│   │   │   ├── SonarIntents.swift    Siri и «Команды» (App Intents, без entitlement)
│   │   │   ├── AppState.swift        вошёл/не вошёл, текущий пользователь
│   │   │   ├── RootView.swift        свой таб-бар + мини-плеер + полный плеер
│   │   │   ├── ChromeState.swift     свёрнут ли таб-бар (прокрутка, гистерезис)
│   │   │   └── Dependencies.swift    сборка сервисов (APIClient, Player, Sync…)
│   │   ├── Core/
│   │   │   ├── API/          APIClient, эндпоинты, ошибки, DTO (зеркало API.md)
│   │   │   ├── Models/       Track, TrackRef, Playlist, User, PlayerState…
│   │   │   ├── Storage/      база (DB.md), Keychain.swift
│   │   │   ├── Sync/         SyncEngine: очередь ops, pull по таймеру
│   │   │   ├── Lyrics/       тексты на устройстве: Lyrics.swift (fetchAny), Lrclib.swift, Genius.swift — порт selfbot
│   │   │   ├── Shortcuts/    PlayTarget (цели sonar://play/…), OpenWaveIntent — кнопка Пункта управления; общие с виджетом
│   │   │   └── Settings/     SettingsStore: ключи из SETTINGS.md, умолчания (пока UserDefaults), потом синк
│   │   ├── Playback/
│   │   │   ├── PlaybackEngine.swift  AVQueuePlayer, предзагрузка, ошибки потока
│   │   │   ├── QueueManager.swift    очередь, shuffle, repeat, «следующим», похожие
│   │   │   ├── NowPlaying.swift      MPNowPlayingInfoCenter, RemoteCommandCenter
│   │   │   ├── PlayReporter.swift    plays + /player/state (heartbeat)
│   │   │   ├── AudioCache.swift      кэш и скачивание (HLS и progressive)
│   │   │   └── Normalizer.swift      audioMix по gain_db
│   │   ├── DesignSystem/
│   │   │   ├── ThemeStore.swift      акцент, режим, пресеты, анимация смены
│   │   │   ├── CoverColor.swift      извлечение цвета из обложки
│   │   │   ├── Glass.swift           модификатор стекла по настройкам
│   │   │   ├── Components/           кнопки, тогглы, карточки-опции, ползунки 5 видов,
│   │   │   │                          строка трека, коллаж обложек, нижний лист выбора
│   │   │   └── Gestures/             SwipeActionRow, CoverTapHandler
│   │   ├── Features/
│   │   │   ├── Auth/         вход, регистрация (2 шага), быстрый вход через Telegram
│   │   │   ├── Home/         Моя волна, Для вас, Открытия, Недавнее
│   │   │   ├── Search/
│   │   │   ├── Library/      Любимые, плейлисты, фантомные плейлисты сервисов
│   │   │   ├── Playlist/     экран плейлиста, редактирование, импорт
│   │   │   ├── Player/       полный плеер, мини-плеер, очередь, текст
│   │   │   ├── Profile/      шапка, меню настроек, статистика
│   │   │   ├── Settings/     Основные, Аудио, Вид, Плеер, Жесты, Безопасность,
│   │   │   │                 Сервисы, Интеграции, Кэш, Язык, Приватность(🔒), Обновления, Сертификат
│   │   │   └── Update/       экран «Обновление», архив версий, всплывашка «Доступно обновление»
│   │   ├── Update/           порт ShadowSelfUpdate (2026-11-17):
│   │   │   ├── UpdateManifest.swift   ответ сервера обновлений, changelog.json, счётчики
│   │   │   ├── UpdateChecker.swift    при запуске и раз в 6 ч, всплывашка один раз на сборку
│   │   │   ├── SelfUpdater.swift      скачать → распаковать → подписать → упаковать → установить
│   │   │   ├── SigningStore.swift     пара .p12 + .mobileprovision (вне бэкапа), пароль в Keychain; AppSigner
│   │   │   ├── ProvisioningProfile.swift, BundlePreparer.swift   разбор профиля, бандл «как установленный»
│   │   │   ├── InstallServer.swift    HTTP на 127.0.0.1 с Range; HTTPRange.swift
│   │   │   ├── InstallLinks.swift     itms-services, манифест api.palera.in (Semi Local), страница /install
│   │   │   ├── InstallDiagnostics.swift  строка диагностики и причина, если окна iOS нет
│   │   │   └── InstallPage.swift      SFSafariViewController поверх всего
│   │   └── Resources/
│   │       ├── Assets.xcassets       иконка, цвета
│   │       ├── Localizable.xcstrings ru, en
│   │       ├── Fonts/                шрифты Google Fonts (OFL) из SETTINGS.md
│   │       └── Info.plist            фон. аудио, ATS, URL-схема sonar://
│   ├── Packages/             локальные SwiftPM-пакеты из Shadow: Zsign (MIT, на Security.framework,
│   │                         без OpenSSL), ZipArchive (SSZipArchive MIT + minizip zlib) — README в каждом
│   └── SonarTests/           модели, синк, очередь, CoverColor; UpdateTests, SigningTests (пару даёт CI)
│
├── android/                Kotlin + Jetpack Compose, один в один с iPhone (docs/ANDROID.md, этапы A0–A9)
│   ├── app/src/main/java/com/folzy/sonar/
│   │   ├── MainActivity.kt   edge-to-edge, только портрет (как iPhone) → RootScreen
│   │   ├── SonarApp.kt       Application: словари переводов
│   │   ├── app/root/         ChromeState (порт iOS ChromeState), RootScreen, BottomChrome, MiniPlayer
│   │   ├── core/i18n/        t("русская строка") — ключи и откаты как на iOS
│   │   └── ui/theme/         Tokens (Sp, Ctl, TypeScale — порт Tokens.swift), Theme (тёмная по умолчанию)
│   ├── app/src/main/assets/i18n/  словари en/uk/es/de/pl — генерирует scripts/gen-i18n.mjs из windows/src/i18n
│   ├── app/src/main/res/drawable/ic_*.xml  иконки MingCute и знаки сервисов — генерирует scripts/gen-icons.mjs
│   ├── i18n/extra.<язык>.json  строки, которых нет на ПК (главнее сгенерированных)
│   └── scripts/              gen-i18n.mjs, gen-icons.mjs (+ node --test)
│
├── windows/                  Tauri 2 — ПЕРВАЯ платформа (SPEC §9)
│   ├── package.json          Svelte 5 + TS + Vite
│   ├── src/                  интерфейс (WebView)
│   │   ├── App.svelte        оболочка: колонка иконок + карточка-страница + мини-плеер
│   │   ├── app/              Rail, WindowControls, SearchBar, MiniPlayer, router.svelte.ts
│   │   ├── pages/            Home, Library, Playlist, Artist, Album, Search, Player, Settings/*
│   │   ├── player/           движок на <audio>: очередь, бесшовность, кроссфейд, гейн, визуализатор
│   │   ├── lyrics/           core/ (чистые функции + vitest), LyricsView, LyricsMenu — docs/LYRICS.md
│   │   ├── theme/            tokens.css (CSS-переменные); потом цвет из обложки, темы, стекло
│   │   ├── components/       Icon (Tabler, icons.ts), IconButton, Tile, EmptyState; потом ползунки, строки, меню
│   │   └── lib/              tauri.ts (окно), потом вызовы Rust (invoke), стор настроек, i18n ru/en
│   └── src-tauri/
│       ├── tauri.conf.json   окно без рамки, id com.folzy.sonar, флаги WebView2, NSIS, updater
│       ├── capabilities/     права окна: перетаскивание, свернуть/развернуть/закрыть
│       ├── icons/            из brand/icon (npx tauri icon ../brand/icon/sonar_icon_windows.svg); icons/app/ — значки на выбор (brand/app-icons)
│       └── src/
│           ├── main.rs       точка входа → sonar_lib::run()
│           ├── lib.rs        сборка Tauri; потом трей, автозапуск, медиа-клавиши
│           ├── commands.rs   команды для интерфейса
│           ├── services.rs   ядро: HTTP, ключи сервисов, кэш ссылок на поток
│           ├── media.rs      медиа-клавиши и плашка Windows (souvlaki, SMTC)
│           ├── providers/    mod.rs (трейт Provider), soundcloud.rs, yandex.rs
│           ├── stream.rs     локальный сервер 127.0.0.1: /stream, /cover, кэш
│           ├── lyrics/       mod.rs (fetch_any), lrclib.rs, genius.rs — порт selfbot
│           ├── store/        SQLite по схеме DB.md: лайки, плейлисты, plays, player_state, настройки
│           ├── secrets.rs    токены в keyring
│           ├── discord.rs    Discord RPC
│           └── sync.rs       (потом) сервер Sonar: вход, синхронизация, отправка now/plays
│   └── README.md             стек и план (SPEC §9)
│
└── .github/workflows/
    ├── android.yml           ubuntu: node --test генераторов + свежесть словарей, gradle testDebugUnitTest assembleDebug → APK (артефакт)
    ├── ios.yml               macOS: XcodeGen → тесты → archive без подписи → IPA → Release ios-build-N + ios-latest
    ├── windows.yml           windows-latest: tauri build → установщик NSIS (артефакт)
    ├── server.yml            pytest при изменениях в server/
    └── pages.yml             публикация site/ на GitHub Pages
```

## Правила раскладки

- Внешние сервисы (SoundCloud, Яндекс) трогаются **только** в `server/sonar/providers`
  и `server/sonar/integrations`. Роутеры и домен о деталях сервисов не знают.
- В iOS экраны (`Features`) не ходят в сеть напрямую — только через `Core` и `Playback`.
- Цвета и размеры в iOS — только из `DesignSystem` (`ThemeStore`), без хардкода в экранах:
  иначе тема под обложку не перекрасит всё.
- Новая настройка: сначала строка в `SETTINGS.md`, потом ключ в `SettingsStore`.
- Новый эндпоинт: сначала `API.md`, потом роутер, потом DTO в `ios/Sonar/Core/API`.
