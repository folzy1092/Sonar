> **2 января 2027 · [iPhone 3355](IOS_VISUAL_BETA.md).** Владелец выбрал подборку по жанру при нажатии плитки. В визуальной бете SearchGenre проверяет жанр и теги трека SoundCloud либо жанр альбома Яндекс Музыки. Вручную введённый текст по-прежнему ищется обычным способом.

> **2 января 2027 · [iPhone 3354](IOS_VISUAL_BETA.md).** В отдельной визуальной бете обновлены меню трека, настройки, поиск, плеер, управление очередью и главной, пустые разделы. В поиске медиатеки свой ввод без передачи в каталог. Регулятор громкости использует MPVolumeView в стандартном плеере при высоте от 720 пт.

> **2 января 2027 · [iPhone 3353](IOS_VISUAL_BETA.md).** Только в SONAR_VISUAL_BETA общая шапка списков, поиск в медиатеке, плавающая панель с мини-плеером 108 пт, меню звука и компактные настройки. Сборка для личной проверки.

> **2 января 2027.** [IOS-VIS-2](IOS_VISUAL_BETA.md). После 3351 запросили меньше обложки в начале Главной и единый вид вторичных страниц и настроек по образцу Apple Music. Обновлять на месте только Sonar Beta, сохраняя остальные установки.

> **2 января 2027.** [IOS-VIS-1](IOS_VISUAL_BETA.md). По согласованным макетам реализован отдельный вариант Sonar Beta для iPhone. Условие SONAR_VISUAL_BETA оставляет обычный интерфейс доступным в стандартной сборке. Новая копия не использует контейнеры существующих приложений.

> **2 января 2027.** [SC-WIDGET-1](SONAR_SOUNDCLOUD_OPTIONAL_ACCOUNT_2026-12-24.md#sc-widget-1--официальный-плеер-на-iphone). На iPhone после проверки обычных вариантов SoundCloud плеер может открыть виджет самого сервиса до перехода на резерв. Выбор записи в SoundCloudWidgetRequest, события в SoundCloudWidgetPlayer, очередь в PlaybackEngine, панель в RootView.

> **2 января 2027.** [SC-3337-3](SONAR_SOUNDCLOUD_OPTIONAL_ACCOUNT_2026-12-24.md#sc-3337-3--исправление-выбора-источника). Мобильное воспроизведение SoundCloud выбирает пригодную версию до резерва и при неполной карточке проверяет тот же трек через подключённый аккаунт. Окно входа и выбор источника проверяются отдельно.

> **2 января 2027.** [SC-3337](SONAR_SOUNDCLOUD_OPTIONAL_ACCOUNT_2026-12-24.md#sc-3337--2-января-2027-вход-на-iphone). На iPhone за клавиатуру под окном SoundCloud отвечает RootKeyboard. В CookieLoginSheet переход на ленту без загрузки страницы вызывает повторную проверку. Адрес ленты сам по себе не подтверждает вход.

> **28 декабря 2026.** Владелец поручил перенести работу Studio по 87771cf04 с локальными дополнениями в main. [Сводка проверок](STUDIO_PROGRESS.md). Статус IOS-01 и решение о выдаче сборок остаются отдельными.

> **Актуализация 26 декабря 2026.** Studio до `b54ef4ef` перенесена в main через `efe0571b`.
> Кандидаты: Windows 569, iPhone и Android 2572 (CI прошёл; публичный выпуск 1.2.0 не подтверждён).
> В журнале Studio строки проверок есть у 106 из 208 основных ID, это не означает полную приёмку.
> Физическая проверка звука на iPhone/AirPods открыта. См. [актуальную передачу после Studio](SONAR_WINDOWS_AFTER_STUDIO_2026-12-26.md).

Последняя информация о сборках и публикации: [HANDOFF](HANDOFF.md). Ниже — датированные записи о проекте; их утверждения относятся к указанным срезам, а не обязательно к текущей версии.

Повторные операции (26 декабря 2026). В api/deps.py session_write сверяет сеанс при записи. Диалоги и группы объединяют повторы по ID и передают уведомление с повторной проверкой получателя. Лимит op_id синхронизации 300 символов. Одинаковые пары версий записей проверяют matching.rs, Matching.kt и Matching.swift. См. [шестую волну](SONAR_WAVE6_2026-12-26.md).

Места Deep (26 декабря 2026). effective_seat считает срок с учётом очереди тарифов владельца и номера места. Уведомление с баланса получает ID оплаченного периода. [Проверки](SONAR_WAVE5_2026-12-26.md).

2026-12-26 · [MPL-04](SONAR_MOBILE_PLAYLIST_SCROLL_2026-12-20.md#mpl-04--проверка-в-пятой-волне). На iPhone общий playlistToolbar задаёт начальный отступ через safeAreaInset. Материал применяется к отдельным кнопкам и капсулам. Промежутки пропускают касания к списку.

Комнаты и поиск (26 декабря 2026). Сервер сверяет версию условий входа. Хост управляет паролем и паузой входа отдельно от паузы воспроизведения. Существующие участники переподключаются без повторного подтверждения. Описание в [ROOMS](ROOMS.md). В Windows search_page разделяет категории и источники. Для Яндекса курсор обозначает страницу, для Spotify и SoundCloud смещение. [Пятая волна](SONAR_WAVE5_2026-12-26.md).

2026-12-26 · [iOS Blend после 2118](SONAR_IOS_BLEND_2118_2026-12-26.md) · P0 открыт. Для каждой B создаётся отдельный AVQueuePlayer, A снимается после рампы без таймеров. Убрано принудительное приглушение при возврате темпа. Нужна проверка на iPhone с AirPods, отдельно timeDomain.

26 декабря. Реализация 1.2.0 только в dev. Сведение читает карты v1 до обновления. В v2 маски низких атак, локальная надёжность ритма и высоты на трёх клиентах. Прогноз сета на ПК учитывает скорости, срезы и наложения одного прохода. Рецепты, сравнение баса и уточнения пары на ПК локальны. Вторая версия низа доступна только при сравнении на паузе. В iOS недавние запросы разделены по подтверждённому профилю и гостю. AccountStore.sessionStamp различает повторный вход и краткую смену адреса. На трёх клиентах формула сета учитывает планы и кроссфейды, см. набор set-builder-time.fixture.json. В новой копии сета повторные вхождения получают отдельное имя pi_<hex>_r2 и далее от хеша списка и трека. В iOS PlayHistory разделена по владельцу. Авто учитывает первое слово раньше сильной доли. Автономный стенд ПК windows/tests/studio/listen.py сравнивает стыки с 71d0dec9. Сет G02 использует три уровня 0–100 с шагом 5. При G05 один физический файл учитывается в объёме один раз. Замена касается только одного места черновика, исходный плейлист остаётся прежним. ПК проверяет файлы через store/set_files.rs и set-builder-offline.ts. В G06 «Следующим» учитывает конкретное вхождение. Уже принятая для перехода пара сохраняется, после ручной части продолжается подбор. Удаление действует только в этом сете. Повторно поставить песню вручную можно. Серия дизайна отделяется от функций. [Журнал ID и проверок](STUDIO_PROGRESS.md). Выдача и перенос в main остаются за владельцем. В dev на ПК первая медиатека в sonar.db, следующие в libraries/<область>/sonar.db, после выхода отдельная гостевая база. У комнат есть необязательные права на очередь, голос и готовность. См. [протокол](ROOMS.md). Предпросмотр ПК в dev обращается к friends/preview с ролью без указания пользователя. Приватный сеанс действует в памяти окна, серверу не передаётся.

Комнаты Windows (2026-12-26) — router.finishRoom убирает комнату из обеих сторон истории. При подтверждённом выходе возвращается диалог той же сессии либо Сообщество. Черновики с вложениями живут только в памяти и разделены по сеансам и диалогам.

Комнаты (2026-12-26) — [пульт версии 2](ROOMS.md). Общая пауза и запуск принадлежат хосту, скорость 0,5–2× меняют хост и назначенный диджей. Ведущий может переключать треки. Личная пауза действует до возврата в эфир или выхода. Подтверждение после потери ответа сверяется через `pause_check` только с запросившим устройством.

26 декабря 2026. Перенос очереди в комнату сохраняет порядок, номер вхождения и позицию. Промежуточные части и повтор создания описаны в [протоколе](ROOMS.md). [Рабочие ветки и ограничения](SONAR_WAVE3_2026-12-26.md).

25 декабря 2026. Обмен читает данные и ревизию в одной транзакции. Мобильные клиенты сохраняют курсоры после последней страницы. [Реестр 77 требований и проверки](SONAR_MASTER_EXECUTION_2026-12-25.md).

# Sonar — справочник проекта (перенесён из прежних корневых инструкций 2026-12-05)

iOS (2026-12-25) — в Dev штатный PlaybackEngine для допущенной локальной очереди использует RenderOutput, RenderDeck и RenderStream. Условия и ограничения в [аудите](IOS_RENDER_AUDIT.md). Слышимость на устройстве ещё не подтверждена.

Windows (2026-12-21) — автоматическую палитру с порогом покрытия 8% считает `theme/palette.ts` (`coverPalette`), гостевой поиск выбирает `commands.rs` (`use_guest_clips`). Приглашение из личного чата ведёт `lib/rooms/room-live.svelte.ts` (`inviteFromChat`). Подтверждение комнаты предшествует отправке карточки, первое `room.state` запускает добавление трека. API и роли прежние.

Новый выпуск (решение 2026-12-20): [все три сборки](RELEASE_CANDIDATES.md) для выбора в боте, без автоматического выбора аудитории.

- Решение владельца: сборки проверяет в Sonar, не отдельными установщиками из чата. Право тестера отдельно от подписки; подтвержденный статус можно использовать при пропавшей сети до часа, но не после прямого отказа сервера или известного срока права. [Порядок](OWNER_BUILD_DELIVERY_ACCESS_2026-12-19.md).

## Решение владельца 2026-12-10: активная доводка

Исполняемое задание — `docs/OWNER_TASK_2026-12-10.md`: Windows повторно просит войти; iPhone сообщает об успешном синке,
но созданный там плейлист не виден на Windows; на экране плейлиста iPhone подпись «Слушать» переносит последний знак;
копирование короткой ссылки ждёт несколько секунд. Бот: разбор присланных ссылок на треки/плейлисты с кнопками только
найденных сервисов, оформление уже существующих напоминаний Deep с кнопкой «Продлить» в кабинете и видимый 3-секундный
отсчёт кнопки разрешения входа. Эти пункты — исключение из общего решения 2026-12-05 не добавлять новые функции.

Раньше этот текст лежал в прежнем корневом файле и грузился в каждую сессию и каждому субагенту (~80 КБ). Теперь здесь.
**Целиком не читать** — искать по слову (имя файла, фича, настройка). Новые решения владельца дописывать сюда,
в `AGENTS.md` — только правила работы.

## Состояние проекта и где что в коде

> **Начало каждой сессии:** 1) мастер-промпт выше (остальное здесь — поиском); 2) `docs/HANDOFF.md` — верхняя передача; 3) задание, о котором просят (`docs/*.md`) — нужный этап;
> 3а) сводка заданий и порядок — `docs/NEXT.md`;
> 4) навыки под задачу — список и «когда какой» в `.claude/skills/README.md`, читать только нужные (UI —
> `frontend-ui-engineering`, `antislop-ui`, `ux-audit`; спек — `spec-driven-development`; баг —
> `debugging-and-error-recovery`; перед пушем — `ponytail-review`; ревью этапа — агент `sonar-reviewer`,
> агенты `.claude/agents/sonar-*`).
> **Как работать по заданию** (решение владельца 2026-11-28): по умолчанию — **один агент** (главная сессия, Opus
> 5.5 High) пишет сам и в конце каждого этапа один раз зовёт `sonar-reviewer` на дифф этапа (это разрешено без
> отдельной просьбы). Оркестр (`orchestra`: кодер Sonnet, разведчик, советник) — **только когда владелец сам попросит**
> («оркестром», `/orchestra`); `docs/FIXES_PROMPT.md` с 2026-12-05 идёт оркестром (Opus Medium + Sonnet, по две задачи). Открытые задания: `docs/COMMUNITY.md` (очередь, своя панель, «Вместе», групповые чаты, сайт — сейчас), `docs/IOS_COMPACT.md` (iPhone,
> макет `design/ios-compact/`), `docs/TASTE_AUTO.md` (вкус из статистики), `docs/ANDROID.md` (+ `ANDROID_PARITY.md`), `docs/PC_POLISH.md`, `docs/SITE_PROFILE.md` (профиль на сайте, 404, друзья). **Любой экран и текст — с оглядкой на `docs/NOT_AI.md`** (30 признаков «сделано ИИ», 2026-12-03).

Свой музыкальный плеер владельца (Folzy): SoundCloud + Яндекс Музыка, свои лайки и смешанные
плейлисты, «Моя волна», статистика, синхронизация. Пользователи — владелец и несколько друзей.
Сейчас стадия: **блок W, Windows-клиент.** W1 (каркас Tauri 2 + Svelte 5, окно без рамки,
левая панель, строка поиска, мини-плеер, CI `windows.yml`) и W2 (токены SC/Яндекса в keyring,
поиск треков, локальный аудио-сервер Rust + `<audio>`/hls.js, очередь, медиа-клавиши SMTC,
`player_state`/`plays` в локальный SQLite, кнопка скорости Slowed/Sped up) и W3 (медиатека:
Любимые, смешанные плейлисты, перенос плейлистов SC/Яндекса, страницы исполнителя и альбома, меню
трека, трей) и W4 (тексты lrclib → Genius с караоке и меню текста, полноэкранный плеер, эквалайзер,
качество до FLAC Яндекса, панель настроек с 3D-открытием, кнопки мыши назад/вперёд, иконка в SVG)
готовы 2026-11-14, W5 (анимации везде, главная и своя волна с 👎, статистика из `plays`, тема под
обложку и готовые темы, разделы настроек и Хранилище, Discord RPC, меню трея, автозапуск) и W6
(автообновление `tauri-plugin-updater` из релиза `windows-latest`, Система → Автообновление,
всплывашка «Доступно обновление», CI-релиз `windows-v<версия>`, версия 0.1.0) — 2026-11-15.
Ключ подписи обновлений — только `C:\Users\Folzy\.tauri\sonar-updater.key` и секрет окружения
`default` `TAURI_SIGNING_PRIVATE_KEY` (в репо — лишь открытый ключ в `tauri.conf.json`). Каждый пуш в main
с изменениями `windows/` сам собирает сборку (с 2026-12-07, WEB_ACCOUNT Э9: тег `windows-v<X.Y.Z>+<N>`, N — номер запуска CI, версия
не растёт сама; сборка идёт только в dev-канал сервера; до этого был авто-патч `<patch+run_number>`, не Latest; копия —
`releases/download/windows-latest/Sonar-setup.exe`); крупная версия с описанием —
`version` в `tauri.conf.json` / `Cargo.toml` / `package.json` + запись в `updates/changelog.json`.
**Android начат 2026-12-08** (A0, `docs/ANDROID.md`): `android/`, Kotlin + Compose, пакет `com.folzy.sonar`, minSdk 26, compileSdk 37.2; словари — из `windows/src/i18n` через `android/scripts/gen-i18n.mjs`, иконки — `gen-icons.mjs` (MAP как у iOS); CI `android.yml`. Расхождения с iPhone — `docs/PLATFORMS.md`. Живого Android-устройства нет ни у владельца, ни у друга (2026-12-08) — проверять на эмуляторе, не просить «проверь на телефоне».

**Android плеер (A2, 2026-12-08)**: `android/.../playback/` — очередь держит `PlaybackService`, в ExoPlayer только текущий и следующий трек; `QueuePlayer` заворачивает кнопки уведомления и гарнитуры в нашу очередь. Цепочка повторов и подгрузка за 30 с — зеркало iOS `PlaybackEngine.swift`. Лайки — `LibraryStore` (A3), `NowPushGate.sender` пустой до A4.

**Android медиатека (A3, 2026-12-08)**: `core/storage/` — `LibraryStore` на `library.sqlite` (схема iPhone, DB.md), `PlaylistStore` на `collections.json`; плейлисты сервисов — `MusicCorePlaylists`, перенос по ссылке — `core/importer/` (повторный перенос, как на iPhone, создаёт новый плейлист). Имя копии плейлиста `copyName` — **менять во всех трёх местах**: iOS, Windows, `features/library/PlaylistCopy.kt`. Меню трека — один хост `features/menus/TrackMenuHost.kt` через `LocalTrackMenu`, строки не знают о меню. «Похожие» у исполнителя считаются только по Любимым (истории на Android ещё нет).

**Android аккаунт и синк (A4, 2026-12-08)**: `core/account/` — один `ApiClient` (401 / `account_banned` стирают сессию), токен в Keystore (`SessionVault`), ворота входа = сервер включён и доступен и нет сессии (как iOS `needsGate`). `core/sync/` — порт движка iOS (журнал `filesDir/sync.json`); адаптеры работают под замком движка, порядок замков движок → хранилище; применение чужих строк — через `LibraryStore.applySynced` под замком хранилища. Синка настроек и прослушиваний нет до A6/A7. Строки, которые в словаре ПК переведены не так, как нужно на Android («Войти» = “Join”), перебиваются в `android/i18n/extra.*.json`.

**Android плеер и текст (A5, 2026-12-08)**: `features/player/` — полный плеер по макету Э5 (не по нынешнему iOS); `core/lyrics/` — порт iOS `Core/Lyrics` (lrclib → Genius, свои тексты через `ApiClient`, кэш `LyricsCache`, хранилище `SonarApp.lyrics`), шапки iOS-файлов указывают на зеркало — **менять в обоих местах**. Эквалайзер — свой `AudioProcessor` (`playback/fx/`), настройки звука — `SoundPrefs` (SharedPreferences "player"); скорость не сохраняется и сбрасывается на каждом треке, как iOS.

**Android Главная, статистика, итоги, «Вкус» (A6, 2026-12-08)**: история и журнал прослушиваний — `core/history/` (пишет только сервис, `ListeningRecorder`); Главная — `core/home/` + `features/home/`; статистика и итоги — `core/stats/` + `features/stats/`, музыка итогов идёт через общий плеер (`playback/RecapSession.kt`, хосты сервиса — `playback/ServiceHosts.kt`), во время итогов `PlaybackState.isRecap` глушит тост, NowPush и учёт; «Вкус» — `core/library/TasteShades.kt`, «Никогда» чистит очередь (`playback/QueueDrop.kt`). Всё — порты iOS, шапки iOS-файлов указывают на зеркало — **менять в обоих местах**.

**Android офлайн и загрузки (A7, 2026-12-08)**: флаг «ни байта» — `core/offline/` + `OfflineFlag` в `core/net/Http.kt` (все запросы через `Http.client` его уважают); загрузки — `core/downloads/` (`DownloadStore`: файлы `filesDir/Downloads`, список `downloads.json`, читается `load()` на IO из `SonarApp.connectDownloads()`, до этого пусто; обложки качаются в `.part` и переносятся); плеер берёт локальный файл первым (`playback/PlaybackSource.kt`), кэш волны — тот же `DownloadStore` в `filesDir/WaveCache` (`playback/WaveCache.kt`); экраны — `features/offline/`, Хранилище — `features/settings/StorageSettings.kt`. Порт iOS `Core/Storage/` + `Core/Offline/` — **менять в обоих местах**.
**Android автообновление (A8, 2026-12-08)**: сервер — платформа `android` в `builds.py` (`Sonar.apk`, теги `android-build-N`), фид `/api/updates/android/{channel}.json`; клиент — `core/update/` (проверка, скачивание, PackageInstaller) + `features/update/`; CI `android.yml` задача `release` подписывает ключом из секретов `ANDROID_KEYSTORE_*` (оригинал — `~/.sonar-android-key/` у владельца, без него обновления поверх не встанут), `versionCode` = `git rev-list --count HEAD` (`SONAR_BUILD`).
**Каналы обновлений 1.2.0 (2026-12-18)**: «Для всех» и «Бета» — с сервера Sonar (бета — с проверкой прав при каждой проверке и скачивании), «Только мне» (`dev`) — напрямую из GitHub Releases ветки main, без сервера; правило одно на три платформы — `docs/UPDATE_CHANNELS.md`. Код: ПК `src-tauri/src/github_dev.rs`, iPhone `ios/Sonar/Update/GitHubBuilds.swift` (+ `SigningPreflight`, `SignedBundleCheck`), Android `core/update/GithubDevUpdate.kt` (+ `ApkSigners`).
**iOS начата автономно, до сервера** (решение владельца 2026-11-17): каркас `ios/` (XcodeGen, свой таб-бар,
CI `ios.yml` → неподписанная `Sonar.ipa`, подписывает каждый пользователь сам), задание с этапами и
автообновлением как в Shadow — `docs/IOS_PROMPT.md` (ROADMAP «Блок I»). **Языки es / de / pl (выбор языка списком с флагами) и подпись мест Sonar Deep** — задание `docs/LANGS_DEEP_PROMPT.md`, **сделано 2026-11-20** (ПК, iPhone, сайт). **Доводка после проверки владельца** — задание `docs/POLISH_PROMPT.md`, часть «до сервера» **сделана 2026-11-19** (кроме юр-текстов — п. 12; языки — п. 11 — 2026-11-20): автозапуск — свой `autostart.rs` (не `tauri-plugin-autostart`, сверка `HKCU…\Run` с `system.autostart` при каждом запуске, галочка в `installer.nsi`); YouTube — вход в keyring кусками (`secrets.rs`, предел 2560); название в полноэкранном плеере — `lib/fit-title.ts`; повтор/перемешивание — `player/repeat-ui.ts`, iPhone `PlayerToggle.swift`; коллажи без повторов — `lib/covers.ts` / `store/covers.rs` / `Core/Library/Covers.swift`; SoundCloud 401 — `services/sc_repair.rs` + `lib/sc-relogin.ts`, iPhone `SoundCloudRepair.swift` (cookie входа — в постоянном хранилище); Spotify TOTP — шифр из `updates/spotify-totp.json` (`providers/spotify.rs`, iPhone `SpotifyTotp.swift`); Siri и виджет на iPhone скрыты флагом `Features.widgetsVisible`; перезаливы «АРТИСТ - ТРЕК» — разбор `lyrics/title_split.rs` / `Core/Lyrics/TitleSplit.swift` по `docs/TITLE_SPLIT.md`, правила `updates/lyrics-rules.json` (`lyrics/rules.rs` / `LyricsRules.swift`, раз в сутки, позже — `GET /lyrics/rules`), порядок поиска и память промахов — `lyrics/search.rs` / `LyricsSearch.swift`; показ перезалива (настоящий артист + мелко «· залил …», `lyrics.reupload_display`, 2026-12-02) — ПК `lyrics/display.rs` + `lib/reupload.svelte.ts`, iPhone `Core/Lyrics/ReuploadDisplay.swift` (**правила в обоих**), ручная пара с `display` — галочка в админке «Тексты». **Следующая волна фич** (YouTube Music, VK Музыка — убрана 2026-11-25, Spotify, резерв из другого сервиса, импорт по ссылке, умные плейлисты, дубли, экспорт, Ctrl+K, локальные файлы, итоги, пульт с iPhone по Wi-Fi) — задание `docs/NEXT_PROMPT.md` (2026-11-17), **сделана 2026-11-18 и влита в `main`** (по просьбе владельца); приватность профиля (`pages/settings/Privacy.svelte`, на iPhone — `Core/Account/Privacy.swift`) и единый поиск (`lib/unified-search.ts`, кнопка «Все», только ПК) и подсказка-дописывание в поиске (`lib/autocomplete.ts`, на iPhone — чип, `Core/Search/Autocomplete.swift`, 2026-11-19) и вкладка «Подписка» (`pages/settings/Subscription.svelte`, на iPhone — `Core/Account/SonarDeep.swift`, цены — зеркало `lib/subscription.ts`) — 2026-11-18; настройки ПК по `docs/SETTINGS_NEXT.md` и оверлей (окно `overlay`, `commands.rs` `overlay_window`) — 2026-11-18. Пакет 2026-11-18 (ночь): подборки «Для тебя» на своей странице (`lib/home-mixes.ts`, `pages/mixes.svelte.ts`, `pages/MixPage.svelte`), стрелки полок — `lib/hscroll.ts`, строки настроек по ширине — `components/settings/settings-row.css`, подписка Dev для `@folzy` — `subscriptionOf(profile)` в `lib/subscription.ts` (локально до `GET /me`; iPhone — `SonarDeep.swift`), схема мониторов оверлея — `monitors.rs` + `MonitorScheme.svelte` (`overlay.monitor`), **карта исполнителей** — `artist_graph/` + миграция № 13 + `lib/artist-map/` + `app/artist-map/` (соседи — доп. сигнал волны и Главной). Где что: реестр сервисов — `providers/registry.rs` / `lib/services.ts` / `Core/Models/ServiceRegistry.swift`; YouTube Music — свой InnerTube (`services/yt.rs`, не rustypipe — GPL); **VK убран** (решение владельца 2026-11-25: вход Kate Mobile упирается в лимиты VK) — в реестре без возможностей, старые `vk:` разбираются и играют через резерв, плашка в «Сервисах»; Spotify — `services/sp.rs`, метаданные — внутренний GraphQL веб-плеера (`providers/spotify_gql.rs`, iPhone `SpotifyGQL.swift`; открытый Web API с декабря 2025 отвечает 429 — не трогать; хэши запросов сами перечитываются из скрипта веб-плеера на HTTP 412, docs/API.md «Spotify»), поток за фичей `spotify-playback` (`spotify_play.rs`); резерв из другого сервиса — `services/fallback.rs` + таблица `track_alias` (миграция № 11); «Играть из» у трека (2026-11-25: «Авто» или закреплённый сервис, синк — поле `source` в `track_pref`) — ПК `store/track_source.rs` (миграция № 19) + `lib/track-source.ts`, iPhone `Core/Library/TrackSource.swift` (`LibraryStore.sources`), **правила менять в обоих местах**; импорт по ссылке — `import_link.rs`, `providers/apple.rs`, `ImportPage`; умные плейлисты — `smart.rs`, таблица `smart_playlists` (миграция № 12), `app/smart/`; дубли — `dupes/`, `DupesPage`; экспорт — `export.rs`; Ctrl+K — `app/QuickOpen.svelte`; локальные файлы — `local/`; итоги — `app/RecapViewer.svelte`; пульт с iPhone — `remote/` (mDNS, привязка кодом, «Система → Пульт»), iPhone `Core/Remote/`, протокол — `docs/API.md`. Свои строки экранов iOS — отдельные словари `Core/I18n/Strings+<Экран>.swift`, сливаются в `I18n.dictionaries`. Сделано 2026-11-17: релизы `ios-build-<N>` +
постоянная `releases/download/ios-latest/Sonar.ipa` (`--latest=false`), объявление — только сервер (`POST /api/updates/ci` → бета,
релиз — админка; `updates/ios-update.json` заморожен с 2026-12-02, его никто не читает); автообновление `ios/Sonar/Update/` (пара .p12 +
.mobileprovision в «Система → Обновления → Сертификат», zsign `ios/Packages/Zsign` на Security.framework —
**в нём исправлен перевёрнутый флаг профиля, не откатывать**, установка через itms-services + api.palera.in);
ядро `ios/Sonar/Core/` (SoundCloud и Яндекс с телефона, MusicCore — порт `services.rs`); плеер `ios/Sonar/Playback/`; свои смешанные плейлисты, сохранённые альбомы и подписки — `Core/Storage/PlaylistStore.swift` (JSON до сервера); Любимые, звук трека, «Играть из» и 👎 — SQLite `Core/Storage/LibraryDB.swift` (`library.sqlite`, старый `library.json` → `.migrated`, 2026-12-03); что ещё только на ПК — `docs/PLATFORMS.md` «Сверка Windows → iOS».
Вид iOS (2026-11-17, по скринам владельца) — своя нижняя панель `App/RootView.swift` `BottomChrome` (таб-бар-капсула ⇄ строка «круг вкладки · мини-плеер · круг поиска» при прокрутке), тема под обложку `DesignSystem/Palette.swift` + `ThemeStore` (порт palette.ts), значки — MingCute в SwiftUI-путях `DesignSystem/Icons/IconPaths.swift` из `ios/scripts/gen-icons.mjs` (не SF Symbols), иконка приложения — «Стекло» (основной с 2026-11-24, плюс одиннадцать на выбор: Интерфейс → Вид → «Значок приложения», `appearance.app_icon`, у каждого устройства свой; ПК — `app_icon.rs` на лету: окно, панель задач через `WM_SETICON`, трей, ярлыки остаются с основным; iPhone — альтернативные значки `AppIcon-<Имя>`, `Core/Settings/AppIcon.swift`); всё делает `brand/app-icons/build.mjs` (`brand/README.md`), `ios/scripts/gen-appicon.mjs` удалён, герой Главной — своё поле точек `Features/Home/SonarField.swift`, переходы и листы — `App/Router.swift`. Виджет «Домой» — цель `SonarWidget` (`ios/SonarWidget/`, статичный, без App Groups: кнопки → `sonar://play/liked|wave|quick`, `App/DeepLink.swift`), Siri и «Команды» — App Intents `App/SonarIntents.swift` (без entitlement), «Быстрый плейлист» — `widget.quick_playlist`; CarPlay не делаем (entitlement только от Apple). Каждая новая логика на iOS — с XCTest; Foundation-часть можно гонять Swift'ом для Linux, остальное — только CI. Сервер — после покупки Velt, см. `docs/ROADMAP.md`. До сервера — «Моя волна 2» по спеке
`docs/WAVE.md` (шесть этапов, отметки в ROADMAP; сделаны 1, 5, 6 и профиль тегов по режимам из этапа 2 — 2026-11-16). Бот `@SonarMusicApp` уже написан
(`server/sonar`, aiogram 3 + SQLite, без API) и пока крутится на ПК владельца: «Запустить бота.bat» в корне
(создаёт `server/.env` из `server/env.example`, токен вписывает владелец). Файлы `.env*` агенту закрыты.
Текст песен — формулы анимации текста в `lyrics/core/motion.ts`, фон плеера — WebGL `player/art-field.ts`,
значки: левая панель — свои контуры из частей (`components/NavIcon.svelte`), кнопки плеера — свои
(`components/sonar-icons.ts`), толщина — `appearance.icon_stroke`; остальные пока MingCute (Apache-2.0)
`components/mingcute.ts` из `windows/scripts/gen-icons.mjs` (Tabler `icons.ts` — чего нет в MingCute).
Шрифты интерфейса — `theme/look.ts` + `theme/fonts.css` из `windows/scripts/gen-fonts.mjs` (fontsource, латиница+кириллица).
Языки — `lib/i18n.svelte.ts`: **каждая новая строка интерфейса — через `t('русский текст')`** (ключ — сама
русская строка, множественное — `tn`, одно слово с разным смыслом — `t('контекст::Слово')`), переводы — **на все пять языков**
`src/i18n/{en,uk,es,de,pl}/*.ts` (тест `i18n.test.ts`; iPhone — `ios/scripts/gen-i18n.mjs`, сайт — `site/src/i18n/<язык>.ts`; es/de/pl без строки показывают английскую). Барабан iPhone (`DrumRuler`) применяет значение только при отпускании пальца — жест в `DrumRulerGesture.swift`, число под пальцем наружу — `onPreview` (2026-11-25). «Для этого трека» (свой звук трека: скорость, тон, реверб, эквалайзер; 2026-11-22) — ПК `store/track_sound.rs` + `player/tempo.svelte.ts`, iPhone `Core/Library/TrackSound.swift` + `Playback/SoundFX.swift` (тон и реверб в `AudioTap`, на HLS не слышны), синк `track_pref.sound`; **пространство 1D–16D** (2026-11-25, `audio.space`, поле `sound.space`) — ПК `player/space.ts` (таблица + AudioWorklet в `Effects`), iPhone `Playback/Space.swift` (`Spatializer` в `AudioTap`), **таблицу и алгоритм менять в обоих местах**, SETTINGS.md «Пространство»; плашка «Свой звук · …» у названия — `player/OwnSoundChip.svelte` / `Features/Player/OwnSoundChip.swift`, значок в списках — `lib/own-sound.svelte.ts` (`track_sound_refs`). **Сведение** (DJ-переходы, только ПК, Sonar Deep; спека `docs/BLEND.md`, сделано 2026-11-24, Э1–Э7) — код в `player/blend/`: анализ `analysis.ts` + воркер, очередь `analyze-queue.ts` / `analyze.svelte.ts`, Rust `blend.rs` + `store/blend.rs` (миграция № 17, оценки `blend_rate` / `blend_balance`), Camelot и планировщик `camelot.ts` / `planner.ts`, кривые `curves.ts`, контроллер `controller.svelte.ts` (деки — `deck-chain.ts`, связь с плеером — `player-host.ts`), вечеринка `party-core.ts` / `party.svelte.ts`, оценки `ratings.svelte.ts`; кнопка — `player/BlendButton.svelte`, строка 👍/👎 — `BlendRate.svelte`, отладка Dev — `BlendDebug.svelte`, настройки — `pages/settings/BlendSettings.svelte`. Строка «Сведение» в `PERKS` есть (2026-11-24; тест сайта сверяет её с `plans.json`, менять вместе с зеркалами). iPhone — Э8 сделан 2026-11-24: ядро `ios/Sonar/Core/Blend/` (анализ с векторами ПК — **формат и алгоритм менять в обоих местах**, Camelot, планировщик, кривые, контроллер, оценки), деки `Playback/BlendPlayerDeck.swift` + `BlendDeckDSP.swift`, анализ `Playback/BlendAnalysisHub.swift` / `BlendAnalysisStore.swift` + `Core/Blend/BlendAnalyzeQueue.swift`, вечеринка `Playback/BlendPartyStore.swift`, кнопка и шторка `Features/Player/BlendSheet.swift`, настройки `Features/Settings/Player/BlendSettingsCard.swift`, строки `Core/I18n/Strings+Blend.swift`; HLS SoundCloud анализируется склейкой во временный файл (как «Скачать»), и с 2026-11-25 HLS-дек играет этот склеенный файл — полное сведение (`Playback/BlendStitchCache.swift`, BLEND §13). Проверено только CI. **Вкус по артистам** «Чаще · Реже · Никогда» (2026-11-25, настройка `wave.artist_prefs`, `docs/TASTE_ROOMS_PROMPT.md` §1) — ПК `lib/artist-prefs-core.ts` + `artist-prefs.svelte.ts`, ряд `components/ArtistTasteSeg.svelte` (меню трека, страница исполнителя), Плеер → Вкус `pages/settings/Taste.svelte`, Rust `wave.rs` `artist_prefs` / `Filter::is_never`; iPhone `Core/Library/ArtistPrefs.swift` (там это строка JSON — синк переводит в объект ПК), `Features/Settings/Player/ArtistTasteChips.swift`; Android `core/library/ArtistPrefs.kt` (строка JSON под `wave.artist_prefs`, пока без синка — A7); ключи артистов — как `artist_keys`, менять во всех четырёх местах. **Волна Sonar Mix на Android** (A6, 2026-12-08) — `playback/wave/` (`WaveMath.kt` формулы, `WaveModels.kt` сессия / `SkipSeries` / режимы, `TrackMoods.kt`, `WaveFresh.kt` «Свежее», `MyWave.kt` подбор порций, `WaveAdapters.kt`, `WaveStore.kt` режим `wave.mode` + состояние) и `playback/WaveDriver.kt` (подключение к очереди сервиса: догрузка при <3 до конца, пересборка «Далее» после двух ранних пропусков); формулы и пороги — один в один с iPhone `Playback/MyWave.swift` и ПК `wave.rs` + `my-wave.svelte.ts` + `skip-series.ts`, **менять во всех местах**; журнал выдач на сервер, «почему этот трек» и офлайн-кэш волны на Android пока не перенесены. **Оттенки вкуса** (TASTE_AUTO, 2026-11-30) — ядро ПК
`lib/taste-shades.ts` = iPhone `Core/Library/TasteShades.swift` (**правила в обоих**), сырьё ПК `store/taste.rs`, экран
`pages/settings/Taste.svelte` / `TasteSettingsView`, новинки фильтруются по оттенкам (`release_feed(allow, block)`). **Комнаты и ЛС до сервера** (2026-11-25, `docs/ROOMS.md`, `docs/DM.md`) — ядра ПК `lib/rooms/room-core.ts` + `room-sync.ts`, `lib/dm/dm-core.ts`, iPhone `Core/Rooms/`, `Core/DM/`, Android `core/rooms/` (2026-12-11), `core/dm/` (**правила менять во всех местах**), демо «Вместе» на выдуманных друзьях — ПК `pages/SocialPage.svelte` (`social`, Ctrl+K, Приватность → «Как это будет выглядеть»), iPhone `Features/Social/SocialPreviewView.swift`, Android `features/social/RoomsScreen.kt` (живая связь `RoomLive`, плеер `RoomPlayback` + `playback/ServiceRoom.kt`, тост `app/root/RoomToastHost.kt`, 2026-12-11); `privacy.messages` (только друзья / никто), `privacy.room_invites`, `privacy.room_visible`. **ЛС с сервером** (2026-11-30):
`server/sonar/dm.py` + `api/dm.py`, общий WebSocket `server/sonar/live.py` (`WS /api/live` — на нём же пойдут комнаты), пуш
ботом (`notify.messages`); ПК `src-tauri/src/live.rs` + `lib/dm/dm-live.svelte.ts`, iPhone `Core/DM/DMLive.swift`.
**Комнаты с сервером** (Р5, 2026-12-11) — сервер `server/sonar/rooms.py` + `api/rooms.py` (события `room.*` по `WS /api/live`, схема — DB.md, API — API.md), ПК `lib/rooms/room-live.svelte.ts` + `room-playback*.ts` (Rust `live.rs`), iPhone `Core/Rooms/RoomLive.swift`, `RoomLiveDeps.swift`, `RoomPlayback.swift` (правила слушателя `RoomRules` = ПК `room-playback.ts`, **менять в обоих местах**); Android комнат нет. На двух устройствах не проверено. **Android 2026-12-11:** пульт ПК и обмен по Wi‑Fi — `core/remote/*` (NSD), сведение — `core/blend/*` (формат анализа = ПК / iPhone), деки `playback/blend/*`, шторка `features/player/blend/*`; режима «HLS только громкость», журнала сведения и нормализации громкости на Android нет. Релиз 0.6.0 (2026-12-11, `d5ef7511`) — Android на сайте, «Что нового» только для ПК. Друзья — `server/sonar/friends.py`, совместные плейлисты — `collab.py`, чарты — `charts.py` (`GET /charts`), реакции на «сейчас играет» и «Предложить другу» в очередь — `inbox.py` + `api/inbox.py`
(событие `inbox.item` по `WS /api/live`, без сокета — опрос `GET /inbox?since=`; ПК `lib/inbox-core.ts` = iPhone `Core/Account/Inbox.swift`
`InboxCore`, **правила в обоих**), «Микс на двоих» — ПК `lib/duo-mix.ts` = iPhone `Core/Library/DuoMix.swift` (общий `duo-mix.fixture.json`), «Капсула дня» (2026-12-03) — ПК `lib/daily-capsule.ts` = iPhone `Core/Home/DailyCapsule.swift` = Android `core/home/DailyCapsule.kt` (общий `daily-capsule.fixture.json`, **правила во всех**; виджет — `sonar://play/capsule`), теги настроения на треке (2026-12-03, `track_prefs.moods`, миграция № 21, синк `track_pref.moods`) — ПК `store/track_moods.rs` + `lib/track-moods.ts` = iPhone `Core/Library/TrackMoods.swift` (**ключи и режимы во всех трёх**; волна — `mood_score` / `WaveMath.moodScore`, умные плейлисты — условие `mood`),
«прогулка» Sonar Mix по соседям (2026-12-03) — ПК `lib/artist-map/walk.ts` + `player/artist-walk.svelte.ts` (с карты, камера за треком) = iPhone `Core/Library/ArtistWalk.swift` + `Playback/ArtistWalkFeed.swift` (от «Похожих» исполнителя; **правила в обоих**),
«Продолжить с …» — `GET /player/elsewhere` (колонки `play_*`), с очередью до 200 треков — ПК `lib/queue-handoff.ts` = iPhone `Core/Account/QueueHandoff.swift` (**правила в обоих**). **«Вместе» и групповые чаты** (COMMUNITY, 2026-12-01): навигация ПК по умолчанию — «Чёлка»
(`tabs.style = notch`: `app/NotchNav.svelte`, вырез — `lib/notch.ts` `cardCut`) или «Вкладки в заголовке» (`titlebar`,
`app/TitleBar.svelte`), закрепы при них — `components/PinShelf.svelte`; страница «Вместе» — ПК `pages/CommunityPage.svelte` +
`lib/community*.ts` = iPhone `Core/Community/CommunityCore.swift` (**правила в обоих**), экран `Features/Community/` (вход —
карточка на Главной); групповые чаты «Общий» / «Deep» (чат «Новости» убран 2026-12-15, решение владельца: «2 чатов достаточно, а новостей не для чего»; сервер чистит его миграцией `db._drop_news_chat`) — сервер `groups.py`, ПК `lib/groups/` (тот же `ChatView`),
iPhone `GroupsCore.swift` / `GroupsStore` (живые `group.*` — сокетом ЛС, разбираются до ЛС). Профиль на сайте (Э5) — ритм,
топ недели, Deep: `public_profile.py` (`listening_rhythm`, `top_tracks`, `deep`), 404 — трек из `GET /api/public/charts/pick`,
поиск ника, поле точек на указатель (`lib/field.ts` `seek`). Вид профиля с сервера (2026-12-02) — `server/sonar/profile_look.py` (картинки `profile.*` из синка, белые списки
цвета / шрифта / эффекта ника, ссылки по домену) = ПК `lib/profile-look.ts` `lookFromServer` = сайт `lib/profile.ts` `readLook`
(**списки менять во всех трёх**); превью `og.png` — `profile_og.py` (Pillow, шрифт Fira Sans в `server/sonar/assets/`). **⊕ «В мои плейлисты» и «Сохранить очередь»** (Э10, 2026-12-01) — правила
ПК `lib/playlist-copy.ts` = iPhone `Core/Library/PlaylistCopy.swift` (**правила в обоих**, общий `playlist-copy.fixture.json`),
действия — ПК `lib/save-mine.svelte.ts`, iPhone `Features/Library/SaveToMine.swift`; тост с кнопками — ПК `toast.second`,
iPhone `Router.ToastAction`. «Проверка сервисов» на iPhone (2026-11-25) — `Core/Services/ServiceCheck.swift` + `Features/Settings/ServiceCheckCard.swift` в «Сервисах», как на ПК. Нижняя панель iPhone (компактный вид, IOS_COMPACT Э4, 2026-11-29): таб-бар 52, мини-плеер 56, круги 52; тап по левому кругу свёрнутой панели только разворачивает её (`TabTap.expand`); на вложенном экране — только мини-плеер на всю ширину. Левая панель ПК (2026-11-25) — стиль `sonar` по умолчанию: значки с подписями + Любимые и свои плейлисты обложками (`app/rail-pins.ts`), клик по знаку раскрывает полку (`tabs.expanded`, ширина — `--rail-w` через `@property` в `app.css`), прежняя колонка — «Значки» (`default`); всё в `app/Rail.svelte`. **«Поделиться» через сайт** (2026-11-25, `docs/SPACE_SHARE_PROMPT.md` §3) — ссылка `try-sonar.ru/t/#<base64url JSON>`, формат `site/src/lib/share-link.ts` = `windows/src/lib/share-link.ts` (байт в байт, тест) = `ios/Sonar/Core/Share/ShareLinkCodec.swift`, общий пример `share-link.fixture.json` — **менять во всех трёх**; страница `site/src/pages/[...lang]/t.astro` + `scripts/track.ts` (встройки YouTube nocookie / SoundCloud по postMessage только по «Слушать», lrclib, кнопки сервисов); двойники ищет приложение — ПК `services/share.rs` (`share_twins`), iPhone `MusicCore+Share.swift` (song.link API закрыт). Кэш треков — `track_cache.rs`, прозрачность
окна — `glass.rs`, раскладки вкладок и мини-плеера — сетка в `App.svelte`. Анимации — общие приёмы `windows/src/lib/` (`motion.ts`, `use:cascade`, `use:indicator`, `use:pulse`; длинные списки очереди — окно `QUEUE_WINDOW` + сторож `lib/near-end.ts` + `content-visibility`),
новые экраны собирать на них; настройки — `lib/settings.svelte.ts` (ключи и значения по умолчанию).
**Компактный вид iPhone** (IOS_COMPACT, 2026-11-29): сетка `DesignSystem/Tokens.swift` (`Sp`, `Ctl`, `TypeScale` + `.sonarFont`, `SectionTitle`; сторож `TokensTests` — список переведённых файлов растёт), фоновая задача плеера `Playback/BackgroundHold.swift`, «сейчас играет» с повторами (`NowPusher`), звезда на экране блокировки (`likeCommand` в `NowPlaying`), низ — `BottomChrome` (вложенный экран по `Router.depth`), плеер — `PlayerCompact.swift` (`CoverSwipe`), исполнитель — `Core/Library/ArtistPageCore.swift` + `ArtistTracksScreen`. **Закрепы панели ПК** — `tabs.pins` (`app/rail-pins.ts`, `lib/pins.svelte.ts`; `null` — засев в памяти, в настройку пишет только ручная правка). **Скачать обложку / аватар** — ПК `export.rs` `save_cover` + `lib/cover-save.ts`, iPhone `Core/Share/CoverSave.swift` (правила крупной копии — **в обоих местах**), `docs/COVER_SAVE.md`. Починка SoundCloud 401: client_id → тихий вход → **вход с сервера** → плашка (`sc_repair.rs` / `SoundCloudRepair.swift`, менять в обоих).
**Сетка интерфейса** (2026-11-25) — токены `theme/tokens.css`: отступы `--sp-1…8` (4…64), шрифты `--fs-meta/2/1/sub/h2`, контролы `--ctl-s/m/l` (32/40/48), значки `--ic-*`, карточка полки `--card-w`, ритм `--section-gap` / `--head-gap`; новые и переделанные экраны — только на них (пока переведены Главная, полки, плашка обновления).
**Подкраска интерфейса** (ПК 2026-11-25, iPhone 2026-12-03 — `Palette.swift` `Tint`, `Theme.card` / `plate` / `placeholderWash`, **правила в обоих**) — `appearance.tint` (`calm` · `full` · `duo`, по умолчанию `duo`): `palette.ts` красит ещё `--hover` / `--press` / `--plate` и заглушки обложек `--ph-wash` / `--ph-ink`; «Два цвета» — фон из основного цвета обложки (`pickBase`), акцент из самого яркого. Наведение и подложки в компонентах — только через эти токены, не `rgba(255,255,255,…)`. Слово-акцент в заголовке Главной — `--accent-word` (`palette.ts`, токен `word`): светлый оттенок акцента обложки или бежевый, без чисто белого, контраст к фону ≥ 7; на iPhone такого слова нет.
**Память и нагрузка ПК** (2026-11-29): позицию трека в DOM пишем только через `lib/progress-step.ts` (`progressStepper`) и
на тот элемент, который её рисует — **не ставить CSS-переменные, меняющиеся каждый кадр, на корень блока**: наследники
пересчитывают стили 60 раз в секунду (так мини-плеер давал +5 МБ/с). Обложка — `offline.src(url, размер_px)` (`lib/cover-size.ts`,
в офлайне — исходная с диска; цвет темы считается по исходной, она же наполняет кэш `/cover`; iPhone — `Core/Images/CoverSize.swift`
+ `ImageLoader` (память, `URLCache.shared`, подгрузка заранее `coverPrefetch`), **правила размеров в обоих**, 2026-12-05). Каскад
(`Cascade` iPhone / `.cascade` ПК) — только короткие наборы при открытии: ≤ 8 элементов, ≤ 150 мс, на строках длинных списков — нет. Трей и свёрнутое окно —
`background.rs` (`IsVisible = false` + `MemoryUsageTargetLevel = Low`; перед `show()` — `background::wake`).
Файлы FLAC / MP3 играют через MSE (2026-12-03) — `player/mse/` (`mse-stream.ts` `mountFile`, окно — `window.ts`),
рубильник `audio.mse` «Экономный буфер»; HLS, Opus, AAC — прямой ссылкой / hls.js; сбой MSE — откат на прямую ссылку (`recoverMse`).
**Тексты из админки** (PACK_1 §5, 2026-11-29) — сервер `sonar/lyrics.py` + `/admin/lyrics`, API `GET /api/lyrics/{ref}`,
`POST /api/lyrics/misses`, `GET /api/lyrics/rules`; ПК `lyrics/server.rs`, iPhone `Core/Lyrics/LyricsServer.swift`
(`ServerFirstLyrics`) — **правила менять в обоих местах**. **Короткие ссылки** (PACK_1 §2) — `sonar/shares.py`,
`POST /api/share`, страница `/t/<код>` с превью трека (`web.py` `_short_page`); клиенты — ПК `lib/share.ts`
`shareLinkShort`, iPhone `Core/Share/ShareLinkClient.swift`. Превью страниц сайта — `site/src/lib/og.ts` (карточки при
сборке). Проверка сертификатов ПК — `tls.rs` (`UnknownIssuer` → встроенные корни).
Журнал ошибок — `windows/src-tauri/src/crashlog.rs` (плашка после сбоя; «Отправить лог» — сначала через сервер
`POST /api/reports` → `LogGroup.report`, тема «Sonar · Отчёты»; сервер не принял — файл в «Загрузках»
(ПК) / «Поделиться» (iPhone), токена бота в сборках нет (AUDIT № 1); iPhone — `Core/Diagnostics/ReportServer.swift` + `CrashReportCenter`, **порядок менять в обоих местах**;
секреты в строках журнала ПК закрывает `crashlog::mask`; токен в репо не класть). Новинки исполнителей на ПК (2026-11-22) — `release_feed` (commands.rs) + `lib/new-releases.svelte.ts` + колокольчик `app/ReleasesBell.svelte`, `notify.releases`, память «увидел / тост был» — настройки `notify.releases_seen` / `_toasted` в базе (не localStorage: WebView его не держал; 2026-11-29); на iPhone — `App/ReleaseNotifier.swift` (BGAppRefresh `com.folzy.sonar.releases` + локальное уведомление, тап → `sonar://album|track/<ref>`), расчёт `Core/Home/Releases.swift`. «Схожесть» вкуса в профиле друга — `lib/taste-match.ts` + `pages/profile/TasteMatch.svelte` (до сервера — демо-друг в предпросмотре «Друг»; iPhone — только расчёт `Core/Account/TasteMatch.swift`, формулу менять во всех трёх местах). Совместный плейлист — `lib/collab.ts`, миграция № 15 (`playlists.collab_json`, `playlist_items.added_by`; участников ведёт сервер), договор — `docs/API.md` «Совместные плейлисты»; сервер — `server/sonar/collab.py` (раздача правок через синк, 2026-11-30), «Пригласить друга» / «Выйти» — ПК и iPhone. Синк на стороне клиента готов (`store/sync.rs`, `sync.rs`). **Синк ПК ↔ iPhone по Wi‑Fi, пока нет сервера** (2026-11-25, `docs/API.md` «Синк по Wi‑Fi»): ПК отвечает как сервер §6 только привязанным пультом телефонам — хаб `store/hub.rs` (миграция № 18: `hub_rows`, `hub_ops`, `hub_peers`), ответы и участие ПК — `remote/sync_hub.rs` (`sync_push` / `sync_pull` по связи пульта), сторона синка — `sync_state.sync_target` (сменилась — курсоры с нуля); настроен сервер — ПК отвечает `server_sync`, в офлайне — `offline`; прослушивания по Wi‑Fi не едут. iPhone — `Core/Remote/RemoteSync.swift` (выбор стороны `SyncTarget`), свои плейлисты в синке — `Core/Sync/PlaylistSync.swift` (`playlist` / `playlist_item` ↔ `PlaylistStore`, пачкой через `finishApply`, старые «чужие» строки — `replayForeign` при запуске), `LANSyncTransport.swift`, карточка `Features/Player/LANSyncCard.swift` в «Где играть»; перенос скачанного с ПК на телефон (2026-12-03) — ПК `remote/files.rs` (`file_list` / `file_get` по связи пульта, только `<кэш>/pinned`), iPhone `Core/Remote/PCFileTransfer.swift` (докачка с `.part`, в «Скачанное» через `DownloadStore.adopt`) + `Features/Player/PCFilesCard.swift`. Журнал волны iPhone едет в синк (`wave_event`, `Core/Sync/WaveEvents.swift`, 60 дней); «Отправить всё / Получить всё» (только с сервером) — `SyncEngine.sendAll` / `takeAll` через `/sync/snapshot`, `SyncService.syncWhole` (2026-12-03). **Админка на сервере** (2026-11-22) — `server/sonar/admin/` (FastAPI + Jinja без JS, `docs/ADMIN.md` §0): вход `folzy` с обязательной сменой заводского пароля (случайный при первом запуске, печатается один раз в журнал; в коде ни пароля, ни хэша; сброс — `python -m sonar.admin passwd`), пользователи, дашборд из `plays`, сессий и `player_state` + события `open` (ПК `app_open.rs`, iPhone `AppOpen.swift`, PACK_1 §5а), подписки — `subs.py`, выход пользователя с одного или всех устройств, журнал с фильтром и страницами (неудачные входы, CSV), свои сессии админки на смене пароля; настройки без деплоя — `admin/prefs.py` → `GET /config`; HTTP поднимается в процессе бота (`sonar/web.py`), локально на выдуманных данных — `python server/tools/admin_demo.py`. **С 2026-12-07 адрес скрыт** (WEB_ACCOUNT Э10, `ADMIN.md` §0а–0б): только поддомен `SONAR_ADMIN_HOST` и путь `SONAR_ADMIN_PATH` (≥ 16 символов) из `.env`, без них админка выключена; всё остальное — 404 сайта (ASGI `AdminGuard` в `web.py`, база — `app.state.admin_base`, в шаблонах `{{ BASE }}`); ссылку даёт `/admin` бота. Тревога о входах — `admin/alarm.py` → тема «Sonar · Админка» (первая попытка с IP сразу, дальше сводка раз в 15 минут; ник по cookie сайта, сам токен — никогда). Cloudflare Access перед поддоменом — руками владельца; сервер сам проверяет его подпись (`admin/access.py`, `SONAR_ADMIN_ACCESS_TEAM` / `_AUD`, без них админка выключена). **Веб-сессии сайта** (WEB_ACCOUNT Э1, ревью Э11) — cookie `sonar_web` (`web_sessions.py`, `api/web.py`), Bearer её токена нигде не принимается (`sessions.app_session`); вход через Telegram с сайта — опрос `POST` с секретом в cookie `sonar_tg_login`; отвязка Telegram и завершение чужих сессий — только со входа старше 24 часов; заголовки против фреймов и `no-store` кабинета — `web.py` `harden_headers`.
Discord RPC: ID приложения Discord пользователь **не вводит** — до сервера он вшит в сборку
(`discord.rs` `APP_ID` = 1571615944449466510, с 2026-11-15), потом приходит с сервера (`GET /config`). Тесты Windows: `npm test` (vitest),
`cargo test` в `src-tauri`; живые проверки SC — `SC_CLIENT_ID=… cargo test -- --ignored`.
Запуск без команд — батники в корне: «Собрать и запустить.bat» (`tauri build --no-bundle` + запуск),
«Запустить.bat». Окно Sonar только одно (single-instance), при запуске и Ctrl+R — заставка «сонар-поле» (`index.html`, уход — `main.ts`; прототипы — `design/splash/`), звук при запуске — `audio.splash_sound` (выкл. по умолчанию, зеркало в `localStorage`, файл — `scripts/gen-splash-sound.mjs`, рояль VCSL CC0).
Вид — **«Классика»** (основной с 2026-11-22: прототип и передача — `design/classic/` + `HANDOFF.md`, поверхность `classic` — `theme/palette.ts` / `DesignSystem/Palette.swift`, разовый переход — `appearance.classic_switched`), это первый из готовых стилей Sonar (Интерфейс → Стиль: готовые стили и «Свой», оси — `theme/style.ts`,
`docs/SETTINGS.md` «Стиль»); макеты — прототип `design/classic/`; ориентир — ясность. Владелец просит «не слопно»; всплывашки открываются и закрываются **только кликом**.
Крестик окна прячет Sonar в трей (музыка играет), «Выход» — из меню трея. Окно Sonar одно, поэтому
агент собирает проверочный exe в `CARGO_TARGET_DIR=src-tauri/target-check` и **не закрывает** запущенный
у владельца Sonar без спроса. Установщик — свой шаблон NSIS `windows/src-tauri/installer.nsi` (страница «Ярлыки»; сверять с `tauri-bundler` при обновлении `@tauri-apps/cli`). Знак и иконки — из вектора `brand/logo.svg` / `brand/icon/*.svg`. Название и артист в плеере
выделяются и копируются.

## Офлайн-режим (2026-11-23)

Настройка `general.offline` («Офлайн-режим», ПК и iPhone): ни байта в сеть, играет только скачанное / кэшированное / локальное,
остальное скрыто, не синхронизируется. Задание — `docs/OFFLINE.md` (этапы, механизм «ни байта», вопросы владельцу в разд. 15);
ROADMAP — «Блок O». **ПК сделан 2026-11-23 (этапы 0–1):** флаг держит Rust — `offline.rs` (`is_on`, событие
`offline-changed`), все `reqwest`-клиенты — `net.rs` (`connector_layer` + клиент без пула в офлайне, `Core::http()`), сетевые команды —
`offline::guard()`; что играет без сети — таблица `offline_tracks` (миграция № 16, `offline_index.rs` ← `track_cache`, `store/offline.rs`
`offline_refs`); фронт — `lib/offline.svelte.ts` (зеркало, `allows`/`only`/`countText`) + чистые фильтры `lib/offline-core.ts`, главная —
`pages/OfflineHome.svelte`; **каждый `<img>` — через `offline.src(url)`** (в офлайне — локальный `/cover`), сторож —
`lib/offline-net.test.ts` (новый `fetch`/сокет/`<img>` мимо — красный тест). **«Скачать» на ПК (этап 2) сделан 2026-11-23:** очередь —
`downloads.rs` (в памяти, по 2, пауза/повтор/отмена, офлайн держит очередь), файлы — `<кэш>/pinned` (`kind = pinned`, LRU не трогает) +
`pinned/covers` + текст в `lyrics_cache` (чистка его не трогает); фронт — `lib/downloads.svelte.ts` + `lib/downloads-core.ts`, «Скачанное» —
`pages/settings/Storage.svelte`. **Этап 5 на ПК** (2026-11-23): плашка «Сеть пропала» (`general.offline_suggest`), счётчик
заблокированных, трей и Ctrl+K, Sonar Mix офлайн — `lib/offline-mix.ts`, альбомы и исполнители из доступного — `lib/offline-groups.ts`
(id `offline:<вид>:<ключ>`), автоскачивание Любимых — `fillLiked`. **iPhone (этапы 3–5) сделан 2026-11-23:** флаг — `Core/Offline/OfflineFlag.swift`
(из сохранённых настроек до первого запроса), сторож — `OfflineGuard` первым в `Net.configuration` (**каждая `URLSession` — через
`Net.configuration`**, тест `testEverySessionUsesNetConfiguration`), фильтры — `OfflineFilter` / `OfflineMode`, экраны — `Features/Offline/`;
«Скачать» — `DownloadStore` (очередь по 2, `mayStart` — «Только по Wi‑Fi»), правила — `DownloadPlan.swift` (оценка, лимит, HLS склейкой),
автоскачивание Любимых — `LikedAutoDownload.swift`. Sonar Mix и альбомы офлайн на iPhone — нет. Проверено только CI, не на устройстве.

## Состояние и вопросы владельцу

- **2026-12-10, ссылки и приоритет сервиса.** Короткая ссылка трека на всех клиентах: код ждём 1,5 с, иначе длинная с честной подписью; кэш кодов по аккаунту, чистится при выходе (ПК `lib/share.ts`, iPhone `Core/Share/ShareLinkClient.swift`, Android `core/share/ShareLink.kt` — **менять в трёх местах**). Общий поиск ПК подменяет треки других сервисов двойником приоритетного (`services/priority.rs`, `preferred_twins`), закрепы «Играть из» не трогает. `/oauth/now` отдаёт `track.url` и `played_*` (API.md). Выдача Deep не оплатой — сообщение в бота (`deep.sub_notice`). Реестр открытого — `docs/OPEN_ITEMS.md`.
- **Сначала прочитай `docs/HANDOFF.md`** — передача контекста последней сессии: что сделано,
  решения владельца, что запущено, открытые вопросы, инструменты (Telegram через Quill, notify.py).

- Владелец не пишет на Rust и не выбирает технологии — стек решает агент по `docs/`
  (Tauri 2 + Svelte 5 + TS + Vite, свой CSS, иконки Tabler). Не спрашивать его про библиотеки.
- Приёмы Windows-клиента: hls.js, локальный аудио-сервер Rust, WebGL-фон текста, шрифты fontsource.
- **Velt и домен `try-sonar.ru` куплены** (2026-11-25): контейнер Python, 512 МБ, 25 % vCPU, 2 ГБ NVMe, 1 порт;
  DNS — на reg.ru, домен к контейнеру привязал хостер. Перед стартом серверной части спросить: токен бота `@SonarMusicApp` готов (секреты — только в `.env` на сервере, в чат не присылать)? Проверка Яндекса с Velt
  (`check_ym.py`) не нужна: сервер в Яндекс от имени пользователей не ходит, играет устройство со своего IP.

## Главные решения (не переигрывать без владельца)

- **Полный плеер iPhone «Д4» (владелец 2026-12-15, сделано 2026-12-15):** спека `docs/PLAYER_D4.md`, эталоны `docs/player-d4/`. Без панели: транспорт на обложке, одна капсула ♥ ＋ Т эквалайзер «1×» (цифра скорости), остальное — в «⋮»; шапка текста по центру растёт к краям; название и исполнитель привязаны к низу. Все числа — `ios/Sonar/Features/Player/PlayerMetrics.swift` (у каждой константы «PLAYER_D4 §N»), состав — `ControlsLayout.swift`. Состав кнопок iPhone и ПК больше не общий; Android повторит iPhone. Таймер сна — только в меню трека по `player.sleep_button`.
- **Поиск по «Sonar player» (владелец 2026-12-15, сделано 2026-12-15):** у главной сайта свои title и description на каждом языке со словом «плеер», JSON-LD `SoftwareApplication` + `WebSite` (`site/src/lib/seo.ts`, строки — `site/src/config.ts`), коды подтверждения поисковиков — `VERIFY` там же. После обновления сайта сервер шлёт адреса из `sitemap.xml` в IndexNow (`server/sonar/indexnow.py`, не чаще раза в час). Без лендингов под запросы и скрытого текста.
- **Визуализатор «На ползунке» (ПК, 2026-12-14):** одна полоса с прогрессом — `windows/src/player/seek-viz.ts` рисует, `Wave.svelte` (`seek`) кормит спектром, `SeekBar.svelte` (`bare`) лежит прозрачным поверх. Форма по «Вид визуализатора»: Волна — заливка, Столбцы — столбики; пройденное акцентом. Выбрано владельцем из трёх вариантов; только ПК.
- **Версии (решение владельца 2026-12-07, по сути SemVer):** `X.Y.Z` — Z исправления и мелочи (редко — маленькое
  новое), Y — заметные изменения и доработки функций, X — крупное новое, максимум добавлений и исправлений, без удаления
  функций. Версию ставит владелец (или агент по его слову) в `tauri.conf.json` / `Cargo.toml` / `package.json` /
  `ios/project.yml`; номер сборки CI — отдельно (iPhone `CFBundleVersion`). Windows с 2026-12-07 — только `X.Y.Z` без `+N`: CI берёт
  Z из `tauri.conf.json` и прибавляет номер запуска (`windows.yml`), та же версия в exe, подписи, теге `windows-vX.Y.Z`
  и `latest.json` (апдейтер Tauri не принимал `+N`); заметки первой сборки новой X.Y — из записи базовой версии
  в `changelog.json` (`SONAR_BASE_VERSION`). Две сборки iPhone одной версии различает номер сборки. Каналы: CI → dev
  (аккаунты разработчиков), в beta (выданные по логину) и release (все) — только руками владельца (админка, бот `/builds`).
- Источники музыки: **SoundCloud** (client_id + OAuth-токен вставляются вручную) и
  **Яндекс Музыка** (токен `y0_...` или вход в один клик). Входы в сервисы (токены)
  хранятся **на сервере** зашифрованными и **синхронизируются на все устройства пользователя** (вошёл на ПК —
  на iPhone уже подключено, `GET /services/credentials`). **Играет устройство само, через аккаунт пользователя
  и со своего IP** — сервер ссылок на поток не выдаёт и аудио не трогает (решение владельца 2026-11-19, отменяет
  «клиент получает ссылку от сервера»; `GET /tracks/{ref}/stream` клиенты не используют).
- Лайки и плейлисты — **свои**, на сервере Sonar; плейлисты смешанные (`sc:` и `ym:` треки вместе).
  Плейлисты сервисов видны «фантомно», переносятся в Sonar по выбору пользователя.
- «Моя волна» — **своя**; **переименовывается в «Sonar Mix»** (решение владельца 2026-11-18: «Моя волна» — продукт
  Яндекса) — во всём интерфейсе ПК и iPhone, ключи настроек `wave.*` не трогаем. Настроения (`wave.mode`) —
  Обычное · Весёлое · Спокойное · Грустное · Жёсткое · Ночное · Сон · Популярное · Концентрация («Незнакомое» убрать) (похожие треки SC и Яндекса + сигналы лайк/пропуск/дослушал),
  rotor Яндекса **не используем**: Яндекс банит запросы из-за границы (владелец в Латвии).
  Доступность Яндекса вообще — главный риск, план — SPEC §3.7а. Чужой Rust-движок (рекомендатель) смотрели — **не используем** (нужны
  аудио-эмбеддинги, которых нет; нет лицензии).
- Вход: логин + пароль или Telegram (отдельный бот, deep link `?start=`). Почты, Google и
  подписок нет. Логин неизменяемый (меняет только админ), `@username` меняется.
  Яндекс «в один клик» — **в браузере по умолчанию по коду** (OAuth device flow клиента Яндекс Музыки:
  Sonar показывает код, открывает `ya.ru/device`, забирает токен сам — `login.rs`, решение владельца
  2026-11-16); код недоступен — прежнее окно WebView с перехватом `#access_token=y0_...` (SPEC §4.3а).
  Last.fm — **убран** (с 1 декабря 2026 API только с Pro; решение владельца 2026-11-18, `docs/LASTFM_EXIT.md`):
  из ПК и iPhone убран 2026-11-18 (сохранённый вход стирается при запуске — `secrets::forget_retired`,
  `RetiredIntegrations.swift`), историю без ключа — импорт на ListenBrainz + `server/tools/export_listenbrainz.py` (ник — скрытым вводом) в `server/data/listenbrainz-export.jsonl` (с ключом Last.fm — `export_lastfm.py`);
  прослушивания и «сейчас играет» — свои, через API Sonar. SoundCloud — окно входа внутри Sonar (своего OAuth-приложения
  SoundCloud с адресом возврата нет, cookie чужого браузера не прочитать).
- Регистрация открыта для всех. **Друзья и личные сообщения — делаем с сервером** (решение 2026-11-18; ЛС —
  прежде всего «скинуть трек»); приватность уже учитывает друзей. Canvas, **Мастерская целиком**, уровни и
  значки профиля, прокси — **не делаем**; баннер, фон, вид, шрифт и эффект ника, витрина — делаем (2026-11-18,
  `docs/SETTINGS_NEXT.md` «Профиль»). **Приватность профиля — делаем** (2026-11-18, `privacy.*`).
  **Подписка — делаем** (решение владельца 2026-11-18; оплата — Platega, код 2026-12-02 за `PAYMENTS_ENABLED` — `server/sonar/payments.py`
  + `platega.py` + `api/pay.py`, места `sub_seats`, баланс `balance_ledger`, сайт `lib/pay-live.ts`, ПК `DeepStatus.svelte` +
  `lib/my-subscription.svelte.ts`, iPhone `MySubscription.swift`, замки — `docs/DEEP.md` «Что уже закрывается», бот `bot/deep.py`):
  оплата на сайте через платёжку, тарифы на
  1–4 слота, платно только функции Sonar (эффекты 3D/8D/12D/16D, реверб, расширенный пульт…), не доступ к
  музыке. Слушать без подключённых сервисов (анонимно) — **не делаем**. Подписка зовётся **Sonar Deep**, тарифы Ping · Echo ·
  Pod · Fleet; вкладка «Подписка» в настройках ПК (после «Аккаунта») → оплата на сайте `/pay`; скачивание треков — бесплатно; цены в `lib/subscription.ts` — черновик. **Состав Deep — `docs/DEEP.md`** (решение 2026-11-21: пространство, реверб,
  эквалайзер, пульт и устройства — бесплатно 2, статистика, Sonar Mix, бета, темы оверлея, приоритет в боте, умные
  плейлисты; кроссфейд бесплатный; профильные украшения и свои темы — пока не делаем). Музыка через сервер для
  подписчиков — открытый вопрос, риски там же. Единый поиск —
  один список, сверху `search.preferred`, **только ПК**. Можно: свой фон (картинка или видео до 10 с), только аватар в шапке.
  **Горячие клавиши теперь делаем** (решение владельца 2026-11-17): на ПК — по всей системе,
  `hotkeys.rs` + Система → Горячие клавиши, по умолчанию выключены.
- Канал новостей и обновлений — **`@SonarUpdates`** (`t.me/SonarUpdates`); кнопка «Телеграм» в «О приложении» ведёт туда. Сайт — **`try-sonar.ru`** (решение владельца 2026-11-15), кнопка «Сайт» берёт адрес из конфига.
  Сайт сделан 2026-11-18 (`site/`, Astro + свой CSS, без трекеров и cookie): тексты — `src/content/` (FAQ, документы,
  лицензии), строки — `t('русский текст')` с переводами в `src/i18n/en.ts` / `uk.ts` (тест `coverage.test.ts`
  ловит непереведённое), цены — `data/plans.json` (зеркало `lib/subscription.ts`), экраны на главной — живой макет кодом
  (`components/home/mock/*`, поле точек — движок героя `scripts/sonar-field.ts` (`data-mock-field`, `data-cols`), выдуманные треки; с 2026-12-13 вместо скриншотов), `/@username` — роутер в `404.html` (`scripts/notfound.ts`, профиль из `GET /api/public/users/…`; вид — `scripts/profile-view.ts` по `docs/SITE_PROFILE.md` §2, аватар — из настройки `profile.avatar` через `GET …/avatar`, сервер отвечает на `/@ник` 200 с превью — `web.py` `_profile_page`, 2026-11-29), статус — `GET /api/status` и `/status/history`. Юр-тексты — черновики «не проверено юристом»; продавец, контакты и возврат — из админки «Настройки → Юр-данные сайта» → `GET /config` `legal` (+ `updated`) → `site/src/lib/legal-live.ts` + `scripts/legal.ts` (только с JS; правила контакта — в обоих с `admin/prefs.py`, 2026-12-02). Деплой — `.github/workflows/site.yml`.
- Бот «Sonar» — **`@SonarMusicApp`**, спека — **`docs/BOT.md`** (2026-11-15): в меню только
  `/start` и `/status`, остальное кнопками (Профиль, Статистика, Сервисы, Ключ API, Баг / Идея).
  Экраны — баннер + текст + цитаты, навигация правит одно сообщение. Вход в боте — логин → пароль
  (сообщение с паролем удаляется) или быстрая ссылка на 5 мин с окном подтверждения в приложении
  («Разрешить» активна через 3 с). Репорты владелец принимает/отклоняет кнопками. `/status`:
  Медиа и Прокси — только владельцу. Токены бот не принимает. Почты нет; Google — «в теории»,
  не в плане. Админ — только владелец (TZ §4.16).
- Яндекс API с латвийского IP **работает** (проверено 2026-11-12, `server/tools/check_ym.py`);
  с сервера Velt (Германия) — проверить в субботу.
- API «сейчас играет» `GET /oauth/now` отдаёт JSON **в формате для внешних виджетов**. В selfbot Sonar —
  **дополнительный** источник (прежние источники, SoundCloud, Яндекс остаются; Last.fm селфбот тоже бросает).
- iOS и Windows — **одна структура** разделов и настроек (`docs/PLATFORMS.md`). Тексты песен ищет **приложение на устройстве** (не сервер): lrclib → Genius, логика и структура как в selfbot (SPEC §3.7б). Синхронизация текстов (часы, караоке, оффсет на трек) — `docs/LYRICS.md`.
- **Порядок работы (решение 2026-11-14): сначала Windows-клиент (Rust), потом сервер/API,
  потом iOS (Swift).** Windows — **Tauri 2** (Rust + Svelte 5), сначала автономно: токены в keyring, локальный SQLite по схеме DB.md, тексты с компьютера (SPEC §9, ROADMAP блок W). Цель — свой клиент вместо прежнего плеера, а selfbot и другие сервисы владельца берут треки/now/статистику из **API Sonar**: формат данных с первого дня совместим с API.md. Тексты песен — **в первой версии**. **Оверлей — сделан** (решение владельца 2026-11-18, спека — `docs/SETTINGS_NEXT.md`
  «Оверлей», окно `overlay` рядом с мини-окном). Поиск по тексту — **не делаем**. Открытие настроек на ПК — окно уезжает вправо с 3D-наклоном ~15° (PLATFORMS.md).
- iOS **18+**. Таб-бар свой, сворачивается при прокрутке (SPEC §4.5). Скорость 0.5–2× с
  «Запомнить» для трека.
- **Мини-окно поверх всех окон теперь делаем** (решение владельца 2026-11-16, отменяет «мини-окно не
  делаем»): только по кнопке в плеере, без перемотки (`mini.rs`). Кнопки в превью на панели задач — `thumbbar.rs`.
- Liner (`E:\downloads\desktop-main`, source-available) — брать только идеи, код не копировать.
- **Всё анимировано** (решение владельца 2026-11-15, «очень важно»): переходы страниц, появление
  и исчезание всплывашек и меню, списки (каскадом), наведение и нажатие, смена трека (обложка и фон
  — плавно), лайк, переключатели, вкладки, цифры. Это касается ПК, iOS, сайта и страницы статуса.
  Правила и список — `docs/PLATFORMS.md` «Анимации». «Меньше движения» в системе — только
  прозрачность, без сдвигов и размытия.
- **Статус сервиса** (решение 2026-11-15): страница `try-sonar.ru/status`, бот `/status`,
  `GET /status` — только наши пункты (Основной, Бот, Хранилище, Сайт; SoundCloud, Яндекс, lrclib,
  Genius, Telegram), аптайм за 30 дней — SPEC §3.11. Сервер владелец купит на неделе
  после 2026-11-15.
- **Монорепо** (сервер, iOS, Windows, сайт в одном репо) — решено. Владельцу важно, чтобы
  всё было спокойно, под контролем и **визуально красиво**: аккуратная структура, понятные
  коммиты, README с оформлением, красивый UI.
- Windows-клиент начинаем сразу (сервер не нужен). Сервер — после покупки хостинга.
- Shadow (Telegram-форк) — **GPL v2+**, закрытую лицензию туда ставить нельзя.
- Установка на iPhone — сторонней подписью (P12 + mobileprovision пользователя), без Apple
  Developer. Автообновление — порт модуля `ShadowSelfUpdate` из Shadow
  (`Desktop/projects/iphone app/iphone app/Telegram-iOS/submodules/ShadowSelfUpdate`).
- Bundle ID: `com.folzy.sonar`. Версия по схеме **Г.О.Ф** (как в Shadow): глобальная
  переделка . новая функция . фикс/доработка существующего.
- Бот и сайт (2026-12-06): бот не продаёт и не зовёт оплатить (правила Telegram), в нём — токен, быстрый вход, статистика,
  чек с нейтральной кнопкой «Статус подписки» и напоминания-карточки с кнопкой «Продлить» (ведёт в кабинет на сайте, 2026-12-10). Тарифы, оплата и аккаунт — на сайте. Веб-аккаунт — идея кабинета, но вид и тексты свои, не копия. Чаты: Sonar Chat (канала), Sonar Deep Lounge (подписчики).
  Места в Deep — только взаимным друзьям. Версии на сайте выбирает владелец в админке.
- Пределы бесплатного (2026-12-06): перенос из других сервисов — до 2000 треков за раз (было 500: строка «название, автор, ссылка»
  почти ничего не весит); пока оплата выключена, цифры пределов на `/pay` скрыты и открываются при `payments.enabled`
  (`FreeTier.astro`, `pay.ts`). Число живёт в `site/data/plans.json` ↔ `windows/src/lib/subscription.ts`; на сервере и iPhone предела пока нет.

## Ограничения сервера

- Velt, контейнер Python: 512 МБ ОЗУ, **25 % vCPU**, 2 ГБ NVMe (с 2026-11-22; можно расширить), 1 порт, своих поддоменов
  нет. Ориентир ≤150 МБ RAM на процесс, SQLite, без тяжёлых вычислений (SPEC §3.2).
  Сервер **не хранит и не проксирует аудио** — только метаданные, аккаунты, синхронизацию.
  **Из России сервер режут** (2026-12-03, `docs/SERVER_DIAG.md` §6): Франкфурт, обрыв после ~16 КБ на соединение. Клиенты
  ходят к серверу без keep-alive (ПК `Core::sonar()`, iPhone своя сессия в `APIClient`), pull — по 32 КБ, ответы API — gzip.
  Новые запросы к серверу — только через них; большие ответы — страницами.
  **Ноды хостинга** (наблюдение владельца 2026-12-06): с 4-й ноды Velt проблемы с подключением, с 5-й всё нормально; вход
  с российского адреса (FIXES Э2) — причина в хостинге, решает владелец. Э3 (вылет из аккаунта) и Э1а п. 3, 5 сняты.
- **Всё живёт на Velt** (решение владельца 2026-11-25, отменяет GitHub Pages, `sonar-api.folzy.ru` и
  Cloudflare Tunnel): сайт `try-sonar.ru` (`site/`), API и сборки отдаёт один сервер на своём порту, как
  сайт lengubot. HTTPS и домен (A-записи `@` и `www`) даёт прокси хостинга перед портом контейнера, Cloudflare
  не нужен. **DNS (сверено 2026-12-12):** NS домена — Cloudflare; `@` и `www` → `217.60.245.201` (нода 5 хостинга,
  `node5.rnhost.ru`; до 2026-12-12 — `.67`, нода 4) **без** оранжевого облака; оранжевое облако и Cloudflare Access —
  только у поддомена админки (ADMIN.md §0а). Обе ноды — одна подсеть и AS во Франкфурте: от замедления из России смена
  ноды не спасает (SERVER_DIAG §6). Запуск — `server/deploy/sync.py`: в контейнере только он и `.env`, он сам скачивает `server/` из `main`
  (архивом, без git), ставит `requirements-run.txt` в свой venv и запускает `python -m sonar`; база — `data/` рядом.
  **Обновление частей без панели** (2026-11-26, образец — `/update` lengubot): скрытая `/update` бота и админка «Сервер» —
  `server/sonar/updater.py` + `deploy/sync.py` (`status`, `update_site`, `SONAR_SYNC_SKIP`): сайт подменяется на лету, сервер
  (бот + API + админка — один процесс, по отдельности не обновляются) — стоп опроса и `os.execv(sync.py)` тем же PID; код
  качается, только если в коммитах есть правки `server/` (compare API). BOT.md §2.12б, ADMIN.md §0.
  **Блокировки** (2026-11-26, `server/sonar/bans.py`): бан аккаунта на срок или навсегда — API отвечает `403 account_banned` с
  `until` / `reason` (сессии не стираются), ПК и iPhone выходят сами и показывают экран бана; блок обращений «Баг / Идея»
  (`support_blocks`); команды владельца `/who /ban /unban /rban /runban /banned` и `/admin` (сброс пароля админки) — BOT.md §2.12в–г.
  **Диагностика доступности** (2026-11-26, `docs/SERVER_DIAG.md`): страница `/diag` (без входа, проверка тел 1…1024 КБ),
  `GET /api/diag` / `/api/diag/payload` (API.md §12), монитор event loop (`sonar/diag.py`, предупреждение > 200 мс), access-лог
  с байтами, UA и «ОБОРВАН», с компьютера — `server/tools/diag_probe.py`. Причина «открылось раз, потом всё» ещё не найдена.
  **Точное «сейчас играет» и помощники** (2026-11-26, `docs/NOW_ACCURACY_PROMPT.md`): обложку и длину трека дотягивают ПК
  (`services/backfill.rs`, `lib/track-backfill.ts`) и iPhone (`Core/Library/TrackBackfill.swift`); публичный профиль —
  `server/sonar/public_profile.py` + сайт `scripts/profile-view.ts`; права помощников (`panel` · `server` · `moderation`) —
  `server/sonar/staff.py`, таблица `staff`, админка «Доступ» (выдаёт только владелец). iPhone: поиск по настройкам —
  `Core/Settings/SettingsSearch.swift`; левый круг свёрнутой панели только разворачивает её (`TabTap.expand`, 2026-11-28), на вложенном экране (`Router.depth`) — только мини-плеер.
  **Вход на iPhone обязателен** (решение владельца 2026-11-26): ворота `AuthGateView` при живом `/health` (`AccountStore.needsGate`).
  **Каналы обновлений** (решение владельца 2026-11-26): релиз — всем и только с сайта (выпуск в админке «Сборки», GitHub у клиентов не
  опрашивается); с 2026-12-07 три канала: dev — каждая сборка CI, только `SONAR_DEV_USERS` / `users.dev`; beta — кому выдал владелец; release — всем (`build_access.py`, `api/updates.py`, API.md §8); версия 0.4.0 «Друзья и сообщения» (2026-12-01).
  Порт открыт наружу, поэтому IP клиента админка берёт из заголовков только от прокси (`SONAR_TRUSTED_PROXIES`).
  Адрес API в клиенте не зашит намертво. Подключение клиентов к серверу — задание `docs/SERVER_PROMPT.md` (2026-11-25).
  API — под `/api` (`<API>` = `https://try-sonar.ru/api`), код — `server/sonar/api/` по модулю на раздел API.md: ошибки,
  `Bearer` (`deps.session`) и лимит на IP — там же, общие (этап 1 сделан 2026-11-25). Аккаунт (этап 2, 2026-11-25) —
  `sessions.py` + `api/auth.py` / `api/me.py`; ПК — `src-tauri/src/account.rs` + `lib/account.svelte.ts`, вход на ПК
  обязателен, но ворота (с 2026-12-10 — поток первого запуска `app/onboarding/Onboarding.svelte`, docs/ONBOARDING.md) — только когда сервер отвечает; iPhone — вход по желанию.
  Синк (этап 3, 2026-11-25) — `server/sonar/sync.py` хранит строки как хаб ПК (`sync_rows`, без разбора значений);
  ПК синкается с сервером, как только вошёл (`sync::configured` = сессия в keyring).
  С 2026-12-10 (`OWNER_TASK_2026-12-10` Э1–Э2): сбой keyring — не выход (`sync::Access {Ready, SignedOut, Unreadable}`,
  обмен и пульт не выключаются, сессию стирают только 401/отзыв/бан); `store/sync.rs` `apply_changes` — каждая
  входящая строка в SAVEPOINT, битая пропускается, сбой своей базы валит пакет; элемент плейлиста без карточки —
  заглушка «Неизвестный трек» (`stub_track`), пустые title/artist не затирают нормальные и не уходят на сервер,
  дозаполнение (`merge_missing` / `track-backfill.ts` / `TrackBackfill.swift` — **менять в обоих местах**) дописывает их.
  iPhone: карточка синка — `Core/Sync/SyncCardState.swift` (готово только без неотправленного и к текущей цели;
  «нет цели», «ПК по Wi‑Fi» без входа, повреждённый файл лайков/плейлистов).
  Короткая ссылка списка на iPhone (Э4): `ShareLinkClient.swift` кэширует код по аккаунту (`sonar.list_share_codes`,
  живой — `pl:<id>`, снимок — sha256 состава; коды вечные, чистятся при выходе), первый ответ ждёт 1,5 с, поздний —
  только в кэш (`ShareAttemptGate`). ПК (`list-share-action.ts`) кэша не держит — расхождение.
  Бот: карточки ссылок (BOT.md §2.14, Э5) — `server/sonar/share_lookup.py` + `bot/h_share.py` / `s_share.py`:
  только снимки `shares` и таблица `tracks`, без сети и записи в БД, счётчиков прослушиваний нет (на сервере их нет).
  **Защита лайков от массового удаления** (после инцидента 2026-12-07: iPhone с недочитанной медиатекой разослал
  удаление ~255 из 262 лайков): сервер не применяет удаления `like`, если за 10 минут их больше 50 и больше 20 %
  живых, — подтверждает операцию и поднимает rev, клиент на pull получает лайк обратно; флаг `allow_mass_delete`
  в push пропускает. **Менять в обоих местах:** сервер `sync.MASS_DELETE_*` ↔ iPhone `SyncJournal.massDelete*` (своя
  проверка до отправки, `restoreBlocked` возвращает лайки в хранилище) ↔ окно разрешения 10 минут на явное снятие
  пачкой: ПК `store/sync.rs` `allow_mass_delete` (очистка Любимых, дубли, режим выбора), iPhone
  `SyncService.allowMassDelete(removing:)` (дубли, режим выбора). Медиатека iPhone, которая не дочиталась
  (`LibraryStore.loadFailed`), — `degraded`: синк её не сканирует, база не перезаписывается.
  Восстановить лайки из бэкапа — бот `/restore_likes <логин>` с zip бэкапа сервера в подписи (`bot/restore.py`,
  только владелец): превью и кнопка «Восстановить N»; лайки встают живыми с новым rev, клиенты получают их на pull.
  selfbot переходит на Sonar — `docs/SELFBOT_PROMPT.md`.
  Входы в сервисы (этап 4, 2026-11-26) — `api/services.py` (Fernet), ПК `cred_sync.rs`, iPhone `Core/Account/CredentialSync.swift`
  (трёхстороннее слияние с базой прошлого синка). Ключ API и `/api/oauth/now` в формате для внешних виджетов (этап 5) — `api/integrations.py`,
  состояние плеера шлют ПК `now_push.rs` и iPhone `Core/Account/NowPush.swift`. Публичный профиль — `api/public.py` (этап 6).
- **Сборки объявляет владелец сам** (решение 2026-11-25): CI только собирает, владелец проверяет сборку и
  выпускает её на сайте как релиз или бету (админка, `docs/ADMIN.md`), пишет описание. Автообновление ПК и
  iPhone смотрит на сайт (каналы релиз / бета), а не на GitHub Releases. На сервере — только последние
  несколько сборок каждого канала (exe ~13 МБ, ipa ~9 МБ). Сделано 2026-11-26 (этап 7): админка «Сборки» +
  `server/sonar/builds.py` (качает релиз CI в `data/builds`, 3 на канал), `api/updates.py` — `/api/updates/<платформа>/<канал>.json`,
  `manifest.plist`, `/downloads/<канал>/<файл>` (нет сборки — 404 / 302 на GitHub). С 2026-11-30: аудитория и «обязательно
  ниже» у сборки (с 2026-12-02 — и процент людей `25%`, `builds.in_rollout`; чистка канала не трогает последнюю сборку для всех), «В релиз» у беты, «Рассылка» в админке, `/users` в боте; CI объявляет сборки в бету сам
  (`POST /api/updates/ci`, секрет `SONAR_CI_TOKEN`), Windows-релизы на GitHub больше не Latest. ПК (`tauri.conf.json` endpoints) и iPhone
  (`UpdateChecker`) спрашивают сервер; без секрета `SONAR_CI_TOKEN` CI только предупреждает. Установка на iPhone — свой `manifest.plist` сервера,
  запасные — palera, потом plist из репо (`InstallLinks.reserveManifests`); сайт берёт версию и «Что нового» iOS с сервера.
- 2026-12-07: версии `X.Y.Z` — Z исправления и мелочи, Y заметные изменения функций, X крупное новое без удаления функций. Сборки CI — только dev-аккаунтам, в бету (выданным подписчикам) и всем — руками владельца (`docs/WEB_ACCOUNT.md` Э9). Вкладка «Вместе» переименована в «Сообщество» (ПК, iPhone). Кабинет, поддержка с кодом журнала, скрытая админка — `docs/WEB_ACCOUNT.md`.
- 2026-12-11: на ПК вкладки «Сообщество» нет (Э5г п.1) — аватар открывает панель `app/AvatarPanel.svelte` (логика `app/avatar-panel.ts`, точка `app/avatar-unread.svelte.ts`: ЛС и приглашения, без общих чатов — решение владельца 2026-12-11); `CommunityPage` — по Ctrl+K и из панели. iPhone не менялся. 2026-12-12: владелец вернул вход — кнопка «Сообщество» (глобус, с той же точкой непрочитанного) в заголовке левее настроек (`app/NavCorner.svelte`; в боковой колонке `Rail.svelte` — рядом с шестерёнкой).
- 2026-12-13: при открытых настройках ПК слой эффектов рисует только внутри панели (`fx-layer.ts` `outsidePanel`,
  `data-fx-panel`), фон панели — непрозрачный `--surface-0-solid`.
- 2026-12-16 (1.0.1): сведение — скорость слышимого дека во время и после передачи не пишется нигде (iPhone `AVPlayer.rate` встаёт на 160–490 мс, Android ExoPlayer флашит цепочку процессоров): iPhone/Android — ровный темп, B доигрывает трек на темпе сведения (скорость на экране — округлённая, точная — для следующего плана; свой звук трека не перезаписывается), ПК — плавный выезд к своей скорости. Если `promoteBar < endBar` (Эхо, На дроп), A отпускает `wrapUp`. Журнал переходов `BLEND <EVENT> id=…` — формат `docs/BLEND_DIAG.md`, **менять в трёх местах** (ПК `player/blend/trace.ts`, iPhone `Playback/BlendTrace.swift`, Android `core/blend/BlendTrace.kt`); ПК пишет его уровнем INFO (`crashlog.rs`, не больше половины файла журнала).
- 2026-12-13: сбор данных для обучения Sonar Mix и сведения (RELEASE_1.0 §Д) — сервер `server/sonar/telemetry.py` +
  `api/telemetry.py` (`POST /api/telemetry/daily`, API.md §5е, 30 дней, CSV в админке), клиенты: ПК `lib/telemetry*.ts`,
  iPhone `Core/Telemetry/`, Android `core/telemetry/` (правила сводки **менять во всех местах**), настройка
  `privacy.improve_mix` (вкл). Комнаты: приглашение из ЛС → `OpenRoom` / `.openRoom`, «Синхронизировать» —
  `resyncNow` / `canResync` (ПК `room-playback.ts`, iPhone `RoomPlayback.swift`, Android `RoomPlayback.kt`).
  Android «Новинки исполнителей» — `core/home/ReleaseNotifier.kt` + `ReleasesWorker.kt` (WorkManager, 3 ч).
  Бот «Версии» разбирает пост на разделы (`bot/s_releases.py` `notes_html`, `builds._parse_notes`).
- 2026-12-13 (решение владельца по скринам): iPhone — у обычных вложенных списков шапка «‹ Название ⋯» как на экранах настроек
  (`HeaderTitleCapsule` в `SettingsKit.swift`; `PlaylistScreen` для своих, сервисных и подборок, `SmartPlaylistScreen`), без крупного
  заголовка; поиск и фильтр у `PlaylistScreen` — круглыми кнопками в ряду со «Слушать». Любимые, Скачанные, Недавние остаются
  с крупной иконкой, градиентом и кнопками сверху. Не сделано: `SharedListScreen`, страницы артиста и альбома (общий `PageHeader`),
  остальные вложенные экраны — ждут решения владельца, нужны ли они в том же виде.
- Решения владельца 2026-12-13 по виду iPhone (макеты «Расплав» в артефакте): плеер — стиль «Большой» (он и есть «Б», по умолчанию; кнопки общие со всеми стилями), нижняя панель — капсула, ♥ в плеере цвета темы (`Theme.accent`); верх «Любимых» — размытые обложки последних лайков, пустые Любимые — цвет темы; Главная без изменений. Фон профиля на iPhone — тот, что задан в оформлении профиля на ПК: `profile.background` (картинка, затемнена и тает вниз), `profile.color` (ник и обводка аватара), нет значений — как было (`ProfileLookBackdrop.swift`; цвета — как `PROFILE_COLORS` на ПК, **менять в обоих местах**). Редактора фона на iPhone нет, только чтение.
- iPhone «сейчас играет»: после загрузки трека снимок уходит ещё раз с первым тиком идущего звука (`startPushPending`), иначе бот отстаёт на задержку старта (замена с другого сервиса грузится секунд пять). Сведение iPhone: скорость дека пишется не чаще раза в секунду и ступенькой от 0,3 % (`BlendController.setRate`, «лесенка», 4-й заход; проверить на слух, журнал владелец не прислал).
- 2026-12-13: Р6 — вид iPhone «Эхо» сделан агентом без прототипа и в тот же день откачен: владелец посмотрел на телефоне,
  не понравился (`docs/IOS_LOOK_R6.md` — для истории). Новый вид iPhone — только с прототипом или референсом от владельца.
- Правила текста патчноутов и постов о релизе (решение владельца 2026-12-13, `docs/posts/TEMPLATE-release.md`): в «Исправлено» только то, из-за чего страдали многие (вылеты, потеря данных, вход, синк, воспроизведение, оплата), мелочи и косметику не пишем; про безопасность молчок; заголовки и версия в посте — моношрифтом.
- 2026-12-13: макет экранов на сайте (`Shots.astro`, `mock/*`) — настоящие обложки и треки из лайков владельца (`site/public/shots/cv-N.jpg`, без лиц на обложках, решение владельца). Прокрутка колесом мыши на сайте плавная через Lenis (`site/src/scripts/smooth-scroll.ts`, lerp 0.25, только мышь и без «меньше движения»).
- 2026-12-13: сайт — плашка про cookie (`CookieNotice.astro`, `lib/cookie-notice.ts`): только уведомление, без «принять / отклонить» (рекламных и аналитических cookie нет, служебные ставятся после входа); «Понятно» → `localStorage['sonar-cookie-ok']`. На главной блок «Чего нет у других» (`home/Compare.astro`, данные `site/src/data/compare.ts`: пять возможностей Sonar против SoundCloud, Spotify и Яндекс Музыки; про чужие сервисы — только вписанное оттуда, спорное не добавлять) и таблетка «Пользователей: N» в герое (`GET /api/status` → `users`, скрыта, пока число < 1). Всё это — решение владельца 2026-12-13. «Жидкое стекло» (`site/src/scripts/liquid-glass.ts`): backdrop-filter с SVG-картой смещения, только Chromium, на `[data-glass]` и `.btn--ghost`, в остальных браузерах обычный blur; уважает prefers-reduced-transparency; шапка — плавающая стеклянная панель.
- 2026-12-13: Windows: обрезанный поток-отрывок (длина элемента <60% метаданных) → на конце тот же трек из резерва с той же позиции, сведение и кроссфейд до этого не стартуют (`player/truncated.ts`); iPhone/Android — не сделано.
- 2026-12-13: Android: полный плеер в виде «Большой» (обложка на весь экран, блюр снизу) — `PlayerBackdrop.kt`, константы зеркалят iOS.
- 2026-12-15: фон «Большого» плеера (iPhone `FullPlayerView.background`, Android `PlayerBackdropSpec` — **менять в обоих местах**): на светлых обложках белый текст тонул, потому размытие и затемнение начинаются с 40% высоты (было 58%), в точке названия (58%) затемнение 0.65, внизу 0.9, размытие 28 (было 22), копия внизу 0.95.
- 2026-12-14: ссылка на трек Spotify открывается карточкой (ПК, iPhone, Android): операция GraphQL `getTrack` (хэш из `web-player.630c22ed.js`, `trackUnion` — исполнители в `firstArtist` + `otherArtists`), ПК `providers/spotify_gql.rs` `track_union`, iPhone `SpotifyGQL.swift`, Android `SpotifyGQL.kt` — **менять в обоих местах**; YouTube Music — по-прежнему заглушка. Ctrl+K «Открыть ссылку»: плейлист и альбом — экран переноса, остальное — Поиск (`lib/import.ts` `isCollectionLink`). Страница артиста ПК: `Album.kind`, раздел «Синглы и EP», склейка дублей (`lib/artist-albums.ts`), значение сортировки в строке трека (`TrackRow` `stat`); на iPhone и Android — пока нет. Решение владельца 2026-12-14.
- 2026-12-14: карточка строк (PNG «Лента / Сторис») — вид C: резкая обложка сверху растворяется в тёмный тон её цвета, строки крупно слева, без плашек и размытия; перенос выровненный, предлоги в 1–2 буквы не висят в конце строки (`lyric-card-layout.ts` = `LyricCardLayout.swift` = `lyric-card.fixture.json`, **менять в обоих местах**; рендер — ПК `lyric-card-draw.ts`, iPhone `LyricCardArt.swift`).
- 2026-12-14: iPhone, YouTube Music: AVPlayer на DASH-AAC googlevideo иногда считает длину вдвое больше настоящей (дальше тишина) — движок верит известной длине (`dur` из ссылки или `durationMs`): `GVideo.duration` / `GVideo.trusted`, `PlaybackEngine.capInflatedDuration` (`forwardPlaybackEndTime` + `endCap`, страховка в `tick`). Только iPhone (Android — ExoPlayer, ПК — свой аудиосервер): на другие платформы не переносить без проверки, что там та же беда.
- 2026-12-15: значки и знаки — только готовые из популярных наборов с вольной лицензией (MingCute Apache-2.0, Simple Icons CC0, знаки сервисов из `brand/icon/*`); самодельные SVG-значки выдают нейросеть, пользователи это замечают (решение владельца). Сайт — `components/Icon.astro` (`mc:` / `si:`), приложения — свои генераторы `gen-icons.mjs`. Свой рисунок только там, где готового нет (знак Sonar, поле точек).
- 2026-12-15: сайт, блок «Сервисы те же, плеер один» — снова таблица ✓ / ✗ по SoundCloud, Яндекс Музыке, YouTube Music, Spotify (`Together.astro`, `data/together.ts`, источники и дата проверки — `docs/SITE.md` §3.5); в неё идёт только подтверждённое справкой или новостью самого сервиса, спорное нет; строки про свой каталог и права на музыку нет (решение владельца: пользователям это знать незачем, юридическое — в политике). iPhone: кнопки перевода в шапке экрана текста нет, перевод включается только в меню текста по зажатию (как на ПК); новые кнопки под это не добавлять, в том числе в новом виде плеера.
- 2026-12-15: iPhone, «Большой» плеер: свайп вбок по обложке больше не тянет её за пальцем и не показывает соседний трек (карусель Э9 убрана только отсюда, в мини-плеере она осталась): засчитанный свайп (`CoverSwipe`, действие из «Жестов») меняет трек, а обложка и фон коротко уходят на шестую часть ширины экрана в сторону свайпа и гаснут, новые приходят с другой стороны и проявляются, на краю виден чёрный фон (`FullPlayerView.flip`, `coverReleased`, 0,3 с; «Меньше движения» — только затухание; кнопками трек меняется сразу, как раньше). Кэш текстов на телефоне версионируется (`LyricsCache.parseVersion`): запись, сохранённая сборкой до версий, ищется заново — так пропадает текст, слипшийся в старом разборе. Поднимать версию при любой правке `LyricsParser` / `Lyricsfile`, меняющей результат.
- 2026-12-15: оплата — только СБП (2) и крипта (13), `method` в заказе обязателен (без «выбрать на форме кассы»); отказы `POST /api/pay/orders` — строка WARNING в журнале, сбой кассы — `pay_notify.order_error`; `/pay` берёт ник из cookie `sonar_who` (`pickUsername`, в адрес не пишет) и показывает причину неактивной кнопки (`site/src/lib/pay-block.ts`). Решение владельца 2026-12-15.
- 2026-12-17: восстановление очереди (RELIABILITY_7 п.7, ветка `sonar-reliability`) — снимок по аккаунту в двух ячейках с SHA-256 и `seq`, формат `v:2`; Windows `store/snapshot.rs` + `player/snapshot.ts`, iPhone `PlaybackSnapshotStore.swift` + `SnapshotWriter.swift`, Android `PlaybackSnapshot*.kt` + `ServiceSnapshot.kt` — **менять в обоих местах**. Правила одни на три платформы: выход и смена A → B стирают очередь и снимки, «без входа → вошёл» очередь оставляет; режим «Ничего» снимки не пишет; «Трек» сохраняет шаффл и повтор; после восстановления состояние на сервер не уходит до первого действия пользователя.
- 2026-12-17: надёжность, ветка `sonar-reliability` (RELIABILITY_7 п.4–6): статистика запусков и сбоев — контракт v2 (API.md §5ж), приём по умолчанию выключен; пауза распространения сборки по росту сбоев — `build_pauses`, `rollout_alerts` (API.md §8), на боевых данных не проверена; дистанционное отключение функций — «Флаги функций» в API.md, `feature_flag_revisions`, первый флаг — сведение, клиенты принимают только подписанный токен не старее последней ревизии (`remote-flags.mark`), без ключей флаги не действуют, по истечении срока функция снова доступна, настройка пользователя не меняется.
- 2026-12-18: скорость после сведения (P0, `docs/BLEND.md` §6.3): коэффициент перехода (1.05 / 0.97 / 0.93) — временный, после передачи дека плавно возвращается к цели трека (своя скорость, «В темпе трека», иначе 1×), не пишется в настройки и синк, индикатор и Now Playing — по слышимой скорости. ПК — `rate-glide.ts` + `fixedTempoSeedRate` в `player.svelte.ts`, iPhone — `Playback/BlendRateReturn.swift` (одна запись под провалом громкости: запись `AVPlayer.rate` рвёт звук), Android — `playback/BlendRateReturn.kt` (ступени, когда цепочка тихая). Менять в трёх местах.
- 2026-12-18: разнообразие артистов в волне — ≤ 2 трека одного артиста в окне 10, между повторами ≥ 3 трека; ключи артистов включают feat. / ft., составные имена и артиста из названия перезалива. ПК `src-tauri/src/wave_repeats.rs`, Android `playback/wave/WaveRepeats.kt`, iPhone `Playback/WaveRepeats.swift`, общий набор `docs/fixtures/wave-repeats.tsv`. При нехватке пула правило ослабляется по шагам (сначала интервал, потом лимит). Менять в трёх местах.
- 2026-12-18: «Тестировать как бесплатный пользователь» (только Dev, только память сессии, не синхронизируется): ПК `lib/access.ts` + `lib/free-test.svelte.ts` + `AccessCard.svelte` + плашка `FreeTestChip.svelte`, iPhone `Core/Account/DeepAccess.swift` + `DeepAccessCard.swift`, Android `core/account/DeepAccess.kt` + `DeepAccessCard.kt`. Пределы Free для всех выключены флагом `FREE_QUOTAS_LIVE = false` (решение о них — за владельцем, `docs/DEEP.md`); в тестовом режиме действуют всегда.
- 2026-12-18: режим клипа ПК — раскладка `player/clip-layout.ts` (высота видео min(0,85·H, H − резерв под текст, W·9/16), без потолка 960), управление видео через IFrame API `lib/clips/transport.ts` + `session.svelte.ts`; все «играть / пауза / дальше / назад» идут через `player.command` — в режиме клипа их забирает видео (единый источник звука и времени).
