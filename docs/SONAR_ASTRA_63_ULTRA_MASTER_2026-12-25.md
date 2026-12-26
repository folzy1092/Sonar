# SONAR · ASTRA 6.3 ULTRA FAST
## Единое задание на реализацию всего актуального плана проекта

Владелец: Folzy. Дата: 25.12.2026. Репозиторий https://github.com/folzy1092/Sonar. Основная ветка main.
Исполняй это задание, не ограничивайся планированием. Цель: максимальный полезный выхлоп до сброса лимитов, закрытие всех реально актуальных согласованных задач, качественная интеграция, тесты и независимое ревью. Не расходуй время искусственно, не повторяй выполненное. Если одна задача заблокирована внешней зависимостью, немедленно переходи к независимой. Не объявляй недоказанное готовым. Начни сразу.

## 0. Старт и исполнительский договор

- Работа строго в облаке, не на ПК владельца. Установи git root, remote, HEAD, branch, git status, git worktree list, fetch origin, актуальный origin/main, divergence. Репозиторий строго Sonar; не Shadow, Alone-Store, selfbot. Последний проверенный срез main 164f2155a7438226525dec80faaadfcde2cdaa63 (22:59 МСК), но свежий fetch важнее. Чужие изменения не затирать, force push запрещен. Для параллельной работы отдельные чистые worktree/topic branches на одном актуальном SHA. Не вливать целиком старый dev, codex/sonar-next, экспериментальные ветки и PR по старому названию.
- Прочитай AGENTS.md, README, docs/MAP.md, верх HANDOFF.md, CONTEXT.md по релевантным ключам, SONAR_PROJECT_MEMORY.md, SPEC_WORKFLOW.md. G0 и A0 в SONAR_NEXT_SESSION.md. При противоречии применяй более новое конкретное решение владельца; документация историческая и не делает каждую старую идею поручением. 
- В main уже перенесен PR #9 Windows UX; PR #8 мобильная история очереди тоже merged. PR #10 сайта с эмблемой Deep №6 подготовлен отдельно без выкладки, head fd41995ff7f96b6e15edebc91285f9fcad201979. Не переписывай продолженное и не вливай site PR без разрешения на выкладку. Проверить CI текущего main: Windows 51840069517, iOS 51840069460, Android 51840069544, coordinator 51840069457; другая сессия проверяет их. Старые экспериментальные PR #5/#6 не переносить слепо. 
- Никаких реальных платежей, возвратов, начислений, выдачи подписок, деплоя, перезапуска, боевой БД, доступа к секретам, изменения Actions secrets/vars или отключения CI. Никаких отправок в настоящие каналы. Разрабатывай с синтетическими фикстурами, выключенными новыми флагами, миграциями и восстановлением на изолированной базе. Легальные API и права на музыку, без обхода ограничений или извлечения закрытых записей; не обещай платный контент бесплатно. 
- После зеленых проверок обычный код в main. Кандидаты только из main. Выпуск, latest, канал, анонс, публикация сайта и production — отдельно по разрешению владельца; site/** и brand/** могут публиковать site-latest автоматически, поэтому сайт готовить в отдельном PR. Никаких ZIP/собственной упаковки вместо штатного подписанного кандидата. Если отдельно запрошена сборка, точный SHA, реальный CI, теги и состав Releases. Владелец сам выбирает «Только мне → Бета → Для всех». 
- Режим Astra 6.3 Ultra Fast выбирается в интерфейсе, если реально доступен. Не выдумывай наличие модели, запуск или лимит. Оставшийся лимит используй по делу. Дедлайн владельца до полуночи: не ждите его подтверждения на обратимые решения, сохраняйте готовые части каждые 8–10 минут, не стартуйте опасную архитектурную переделку в последние минуты. Если время вышло, передай проверенный результат и точный остаток, не имитируй завершение.

## 1. Семь подагентов, строгая оркестрация

Запусти семь ролей: A1 оркестратор/советчик, A2–A7 эксперты. Все на Astra 6.3 Ultra Fast, если доступно; реальные параметры проверить перед запуском. Если семь слотов включают root, запускай семь ролей волнами, не выдавай незапущенного агента за работающего. Основной агент интегрирует, A1 получает все результаты A2–A7, отслеживает ID, пересечения файлов, dependency graph и must-fix. В начале и каждой сдаче фиксировать фактические роли/состояние. Ни один агент не простаивает при наличии независимой задачи. Не порождай пустые параллельные патчи.

| Агент | Область | Проверяет |
|---|---|---|
| A1 | Оркестратор, инвентарь всех требований, приоритеты, независимое ревью интеграции, решение конфликтов, контроль тестов/CI | Все роли, высокорисковые изменения; не перезаписывает кодеров |
| A2 | iOS: аудиотракт, тишина, темп, декодирование, очередь, Bluetooth, iOS UI | Android audio contract A4 и A5 providers, не собственный diff |
| A3 | Windows: Svelte/Tauri, player и UI, настройки, очередь, локальные данные | A7 UI/E2E, A2 transport contract |
| A4 | Android: Kotlin/Compose/Media3, темп/очередь, Sonar Mix, parity, APK | A2 аудио, A3 UX |
| A5 | Провайдеры, импорт и каталог, Mix/Blend аналитика, общее ранжирование, источники | A2/A4 интеграция, A6 права/данные |
| A6 | Сервер, SQLite/sync, комнаты, аккаунт, платежи/Deep, промо, бот, резервные копии, надежность | A5 контракт, A7 UI/API, A1 |
| A7 | Сайт, кабинет, дизайн/переводы, E2E и независимое ревью | A3 UI, A6 сервер, A1 |

Кодеры работают в отдельных worktree, только закрепленные файлы. Схемы, shared registry, queue/sync protocol, translations — один назначенный владелец, согласованный контракт и адаптеры. Передать A1: ID, база, путь/функция, дефект/доказательство, изменение, тест до/после, SHA локального коммита, ограничения. Основной агент перечитывает общий diff, cherry-pick только проверенных изменений. Каждый рискованный этап получает независимое ревью чужого агента. MUST исправлять до объединения, потом интеграционные проверки. Не писать одинаковый код семью агентами, не гонять полный CI на каждый мелкий коммит.

## 2. Реестр: из планов в реализацию

Создай docs/SONAR_MASTER_EXECUTION_2026-12-25.md. Инвентарь актуальных 174 верхнеуровневых Markdown файлов docs (приложение ниже), вложенных спек, новых коммитов/задач и текущих реализаций. Сверить SONAR_PLAN_INDEX, SONAR_EXECUTION_LEDGER, OPEN_ITEMS, ROADMAP, SONAR_SPEC_RECHECK_2026-12-19, SONAR_1_2_0_EXECUTION, SONAR_TEMPO_QUEUE_AND_OPEN_WORK, AUDIT25, SONAR_NEXT_SESSION A0–A9 и Q1–Q12, SONAR_REBORN R1–R12, все профильные спецификации. Это не построчный перечень галочек: проверить вход UI/API → код → данные → контракт → тест → CI/устройство/флаг/выдача. 
Реестр: ID | требование+спека/дата | реальное состояние | путь/функция/SHA | недостающая часть | приоритет/зависимость | агент | тест до/после | код/CI/устройство/флаг/выдача | следующий шаг.
Статусы VERIFIED_CODE, DEVICE_VERIFIED, READY_UNRELEASED, PARTIAL, MISSING, IN_PROGRESS, BLOCKED_EXTERNAL, NEEDS_OWNER, DEFERRED, SUPERSEDED, CANCELLED. Дубли объединяй со ссылками. Старое «не начато» не доказательство отсутствия. Не ставь галку по наличию файла или mock. Первичный короткий отчет по реальному остатку, дальше сразу работа. Остальные агенты не ждут окончательного A0, анализируют и закрывают свои P0.
 
Приоритеты: P0 сохранность данных, слышимый звук, управление, деньги, auth/CI guards; P1 функциональность и parity; P2 пользовательская доводка, UI и сайт. Все актуальные требования ниже обязательны к сверке: реализовать недостающее согласованное, доказать готовое, подготовить безопасную часть при блокере. Не возвращать отмененное. Не активировать неподтвержденные коммерческие лимиты, внешние интеграции или массовый редизайн. 
Сводка подтвержденного на 22:59: Windows 2936/2936 Vitest, Svelte 0 ошибок/предупреждений, Vite build, 552 клика по разделам и 649 geometry checks Chromium; native проверяется. Исправлены Mix CTA contrast, Services grid, known avatars, Style preview, тема Strong+Full с advanced, Подушка, единый масштаб, оконные controls, шторка и фокус, queue diagrams, остров/card, volume wheel, отдельный EQ, hit targets, Deep №6, stale source timeupdate/HLS. Mobile queue history уже исправлена. iOS Dev локальный граф AVAudioEngine с 2 рингами и возвратом WSOLA по audio frames уже есть; legacy остается для неподдерживаемых источников. Платежный тест владелец провел 10 ₽/10.10 ₽/10 ₽. Не считать это полной аппаратной приемкой. Не переписывай последние достижения.

## 3. A2: iOS, звук, транспорт, очередь, интерфейс

Опорные документы IOS_RENDER_AUDIT, AUDIT25_IOS, SONAR_IOS_ASTRA_INTEGRATION_2026-12-25, SONAR_IOS_OUTPUT_REWRITE_2026-12-24, SONAR_IOS_PLAYBACK_DIAGNOSTICS_2026-12-22, SONAR_IOS_HANDOFF_OUTPUT_2026-12-23, SONAR_IOS_HANDOFF_STABILITY, SONAR_IOS_POST_PROMOTE_SILENCE, SONAR_IOS_STEREO_TELEMETRY, SONAR_BLEND_SPEED_BOUNDARY, TRACK_TEMPO_AND_FADE, PLAYER_D4, SONAR_IOS_CHROME_2026-12-25.

IOS-01 P0: Тишина при смене трека остается физически не доказанной исправленной. Известные кейсы Night Riders, wata wata, no one, Linux Champion, One Way Ticket, #keyoo, Tomorrow, Night Cafe, innocent, ##DJ/coinflip. В старом build2029 пользователь пометил нет звука около 25с после promote, свежий PCM и сигнал, почти нулевая перемотка вернула слышимость. Разговор с AirPods совпадал с восстановлением. Не считать PCM, clock, 2ch A2DP и player.playing доказательством звука в наушниках. Проверить реальный Dev graph vs legacy, локальный файл/HLS/fallback, deck/item/source/queue generation, interruption, route/HFP/Receiver/A2DP, media reset, gain/DSP state. Voice/Conversation Awareness как гипотеза, не включать микрофон и не записывать аудио. Воспроизвести на синтетических источниках и native tests, физический результат оставить владелец.

IOS-02 P0: Единый владелец графа. Проверить PlaybackEngine, PlayerDeck, BlendPlayerDeck/graph, AudioTap, DSP, rate return, session. release A не сбрасывает B, stale load/seek/callback не меняет другой track или duplicate ref, park/unpark, repeat-one, explicit pause, resume, lost route. Граф Dev уже существует, не возвращать старый dual handoff без необходимости. Не включать неподдерживаемый прямой HLS в новый граф насильно: технический admission, fallback, безопасный флаг. 
IOS-03 P0: Реальный цифровой stereo signal, L/R независимые синтетические тоны, correlation/frequency/peak, no downmix, DSP/limiter, muted, zero/flat PCM, track tap vs final mixed output. Отдельно аппаратная проверка iPhone speaker/AirPods. Логи bounded flight recorder, точные markers и поколения, без raw PCM/URLs/токенов.
IOS-04 P0: Темп: исключить скрытые последовательные rate writes, jump к 1x, паузу в миллисекундах, повторную инициализацию pitch outgoing A. User rate/key independent. WSOLA trajectory по output frames, fallback на корректный обычный переход если коррекция недоступна. Cases 0.962/1.035/1.083→1.0, 1×→1×, manual override, seek/phase pending, interruption, repeat, same-ref, длинный и короткий track.
IOS-05 P0: История «Ранее» tap exact occurrence, сохранение хвоста, shuffle/repeat, источник, queue restore after crash, remote and room permissions. PR8 уже merged, не переписать. Тест stale row after shuffle/reorder, old item late seek, 499→500 по Q, no auto-play blocked.
IOS-06 P1: Сессия, фон, AirPods, звонки, audio focus, NowPlaying/гарнитура, offline, быстрый seek/skip, слабая сеть, безопасные retries. Ясный status ошибок, нет отката на старый item.
IOS-07 P1: Settings navigation sticky header/back; материал matte default, стекло со slider 5…100 по договору, одинаково full/mini/compact/no-blur; Next capsule без счетчика секунд, title/artist, хаптик на accepted manual next/prev/swipe и раскрытие капсулы, no auto/cancel; respects system. Проверить actual hit targets/VoiceOver/Dynamic Type, выдачу по iOS 27/поддержанным OS. Не уничтожать удачный Д4.
IOS-08 P1: V2 переносимый профиль, EQ, пространственный звук, lyrics/перевод/аннотации/статы, image color, Sonar Mix, связанные жесты — проверка реального хранения, scope и старых значений, паритет с A3/A4. Без секретов и автоигры. 
IOS-09 P2: Live Activity/widget, NowPlaying accuracy, System APIs и самообновление из ESign/Sideloadly: BundleID explicit/wildcard provisioning, certificate compatibility, entitlements, проверка финальной подписи; синтетические profiles, не реальные P12. Не добавлять неподдерживаемый entitlement и не выдавать сравнение на макете за сборку.
Проверки: targeted XCTest + все релевантные native XCTest, native IPA preview CI; parse/Linux test/native CI/device отдельно. На iPhone владелец проверяет тот же exact build/route/source/Dev graph; отсутствие слышимой проверки = P0 device open.

## 4. A3: Windows, интерфейс, данные

Опорные WIN-01…18 SONAR_WINDOWS_UX_REVIEW_2026-12-25, HOME_WINDOWS_HIERARCHY, SONAR_WINDOWS_HOME_MIX_DATA, WINDOWS_PLAYER_PALETTE_AND_CLIPS_SPEC, WINDOWS_CLIP_LYRICS_UI, PC_POLISH, SONAR_SETTINGS_SIMPLIFICATION, SETTINGS_PROFILE_V2.
WIN-A01 P0: stale source clock уже исправлен (speedDeck + metadata guard и place при attach). Проверить native WebView2, old timeupdate after next/prev, duplicate ref, HLS restored nonzero seek, seek while loading, provider fallback, pause/resume, reattach. Новая regression только по доказательству, не возвращать старую ошибку.
WIN-A02 P0: очередь и восстановление: точное occurrence, shuffle/repeat, history/upcoming, old generation, park, remote, room access, preloading/Blend, offline no network, sync Q. Не пересоздавать очередь на простой tap. 
WIN-A03 P1: Sonar Mix CTA play/pause foreground непрозрачный на белом/темном background, real source/tracks, no fresh-data fiction, Continuation with device рядом с любимыми, recommendations, padding, empty/loading/offline. Не возвращать название «Моя волна» как бренд, Sonar Mix.
WIN-A04 P1: Настройки — один preview mini вместо «Показать», выбираемый эффект виден сразу даже profile override pending, advanced strength/tint только в контексте темы; Strong+Full default под трек, не уничтожать сохраненные custom. Подушка fixed и native package, retired settings не рекламируются. Один масштаб Ctrl+/−/0 и штатные Windows/macOS buttons, no Auto, без flicker/outline, единая шторка сверху вниз, header закрывает настройки без скрытого перехода, focus restore, reduce motion. Указанные правки уже в main, повторно не менять без регрессии.
WIN-A05 P1: Реальная медиана обложки, теплые/холодные/нейтральные, #481417 как пример burgundy, не хардкод. Contrast на glass/opaque (paired tokens), не gray/black когда цветная обложка, invalid colour и cache/late cover. Клавиатура, long names, real Windows .exe. 
WIN-A06 P1: Ровные карточки Services, 6 состояний, статус учетки/доступа/права, premium не переносит сетку, главное действие одно, ручной вход и отключение доступны в контексте. Не притворяться что поиск доказывает поток. Статистика: exact artist ref/photo (не guess name). Неизвестный артист честный placeholder, authorized exact-ID metadata repair при возможности. Сохранить library/cache при sparse sync.
WIN-A07 P1: Queue diagrams bottom/left/right, остров/card, не мешать header; volume wheel прокручивает, не меняет громкость/скорость. Кликабельные области 24px/28px, в плотной схеме не пересекаются; векторные icons not emoji. Не выкидывать основной fullscreen player из-за вопроса про оверлей. Separate EQ Community category, long catalogue не скрывает остальное. 
WIN-A08 P1: Тексты: source/проверенные переводы/аннотации, manual offset/scroll and return, empty/failed states, sync. Встроенные клипы до отдельного решения выключены server/build policy; наличие исходника не означает включение. Local quiet video background и YouTube link отдельно; никакого обхода прав. 
WIN-A09 P1: Профиль V2 и settings share совместно с A4/A7, полный allowlist, native override/commit guards, восстановление и old V1, ignored legacy fields не обещают эффекта.
WIN-A10 P1: Sonar Deep — firm mark №6, видимые disabled controls с причиной, server rights; не превращать бесплатные режимы в paid без решения. Quality label соответствует источнику, не принудительное lossless. 
QA: npm check/test/build, Rust cargo test --locked на подходящем Windows runner; Playwright real Svelte App/fixtures at 1280×720, 1340×1240, ширина1240, 1920×1080; both themes, Classic/Sonar, warm/cold, клавиатура и масштаб 125/150 OS отдельно native. Не живые аккаунты/платежи/мутация данных. UI contrast, long translations, hit regions, 0/1/3/500/2000 rows. Windows native build/test на exact SHA и user device отдельно.

## 5. A4: Android / native parity

Документы ANDROID.md, ANDROID_MATRIX.md, ANDROID_PARITY.md, PLAYER_D4, SONAR_ANDROID_*, SONAR_MOBILE_*, COMMUNITY_EQ_ANDROID, AUDIT25_PRODUCT/MIX. Считать каждый пункт старого A0–A9 по current code, а не заново начинать.
AND-01 P0: Media3 player/service, AudioFocus, headset, interruptions/reconnect, exact source/tag ownership, deck collapse, hls/local/fallback, native time updates, old events, smooth speed, restore after kill. PCM ≠ hardware.
AND-02 P0: история exact row and layout epoch (уже введено), same-ref duplicates, rapid taps/drag/shuffle/reorder, queue after restart/remote, Q gates and preloads. Согласованный invariant с iOS/Windows.
AND-03 P0: SoundCloud optional user OAuth для публичных разрешенных возможностей; user library import separated, auth retry, login через разрешенный WebView/system, manual path. Не ломать Google/Spotify/Yandex/YouTube, не читать чужие tokens.
AND-04 P1: Главная Sonar Mix, hero, recommendation/continue/liked, separate settings for filtering, loading/empty/error/offline, доступность реальных источников. Структура на текущих Compose компонентах; user Sonar Mix not My Wave.
AND-05 P1: Паритет Д4, haptics, matte/glass shared slider, sticky settings header, compact capsule, no countdown; swipe, cancellation, gestures, TalkBack, large text, narrow/wide and tablet landscape. Не плодить декоративные оси настройки.
AND-06 P1: Пространство 1D–16D, reverb, EQ12, AutoEq headphones, speed/pitch, Blend/filter. Реальные возможности конкретного тракта, тест gain/clip, admission, безопасный fallback, не UI fake. 
AND-07 P1: Lyrics/перевод/аннотации/цитаты/тайминг, статистика, настроение трека, импорты; заполнить фактические дыры матрицы, не вернуть старые удаленные функции.
AND-08 P1: Full portable local V2 settings with scoped override, preview+confirm, old V1, offline, invalid/mixed/account switch and export no secrets; все переносимые поля реального Android, не копия чужих ключей.
AND-09 P1: PackageInstaller, подпись, выбор SHA/канал, cancellation, stale manifest, mandatory, rollback; native CI testDebugUnitTest assembleDebug, gen-i18n, actual emulator/device если доступно; user сам Android не проверяет, не выдавать эмулятор за телефон.
AND-10 P2: Весь реальный Android UI click-through, 360/390/430/tablet, both themes, scale/keyboard, 0/1/long lists, process restart, accessibility, permissions. Unit/Compose UI/CI раздельны.

## 6. A5: провайдеры, импорт, Mix и Blend — системная работа

Документы SONAR_INDEPENDENT_MUSIC_IMPORT I1–I6, SONAR_SOUNDCLOUD_OPTIONAL_ACCOUNT SC01…09, SONAR_TEMPO_QUEUE_AND_OPEN_WORK TEMPO01…04, TRACK_TEMPO_AND_FADE, MIX_BLEND_LEARNING, AUDIT25_MIX, WAVE, WAVE_ARTIST_REPEATS, TASTE_AUTO, TRACK_LINKS_AND_SOUND_COPY.
SRC-01 P0: Shared service matrix, точные registry ref, Windows/Rust+TS, iOS/Swift, Android/Kotlin: авторизация, поиск/каталог/metadata, импорт ссылок/likes/playlists/artists, full stream/preview, подписка, доступные права по региону/платформе. Не выдавать successful login/search за playback. Apple public import separate, MusicKit и Deezer только подтвержденная официальная регистрация/доступ. VK/YouTube/Spotify только разрешенные возможности; нет обходов ограничений или скрейпинга защищенной музыки.
SRC-02 P0: SoundCloud необязательный OAuth для доступного разрешенного каталога, личная библиотека отдельно. Токен selfbot «жив с августа» — наблюдение, не доказательство бессрочности. Compare code refresh/client ID/auth via fixtures, 401 safe retry, ясное уведомление, stable library, не запрашивать credentials в чате, не копировать секреты. 
SRC-03 P0: Idempotent imports/refresh, partial/empty, repeated import, user order/name, source duplicates/entry IDs, existing downloads/likes, sync after logout/reconnect/restart, не удалять уже сохраненную музыку. Pagination, отмена, honest counters. 
SRC-04 P1: Matching exact ref/ISRC, artist/title/version/duration/album confidence; remix/live/acoustic/sped up ≠ original. Не подменять трек незаметно. Manual selection and persist correction; unavailable row stays with independent search option. Actual source/quality label, no false full audio if preview.
SRC-05 P1: Яндекс Plus/без/unknown/expired/changed user, реклама и actual fallback, импорт не зависит от continued auth, Sonar Deep — функции Sonar, не сторонняя подписка. Разрешенный альтернативный поток если существует, иначе объяснить. Не обходить ads/DRM. Истекший Spotify/Yandex не обосновывает free lossless.
SRC-06 P2: Исследование собственного разрешенного каталога I2: официальные поставщики/права на регионы, full background/storage/offline/mixing, качество, отчетность, cost/capacity, сравнить несколько сценариев и проверяемый пилот. Не закупать и не строить нелицензионный storage/proxy. Не делать ложные цены/право. 
MIX-01 P0: event identity, session / source / build / mode / queue outcome; known failure/preview ≠ real manual skip, exact duplicate CSV ≠ duplicate event без уникального ID, missing BPM ≠ poor quality. Privacy opt-in, no account/tokens/track names in unauthorized telemetry.
MIX-02 P1: Данные 13–24 Dec: Mix 2223 rows / 2163 track, 1229 finish / 660 skip / 274 partial, BPM 902/2163. Blend 1727 rows / 1240 rated / 487 unrated, 63 raw fallback, 168 zero duration/duplicates; перепроверить source if available. Не считать correlation causal. Separate by mode/source/platform/build/BPM presence, valid transition, manual marker. Реализовать versioned idempotent event contract, bounded retention, baseline/shadow offline eval, temporal train/test, A/B safe off; новые веса только доказательство и отдельный контроль. Не выдумывать +3pp/2% achieved.
MIX-03 P1: Одна «Настроить волну» familiar/mixed/new-to-user (not release date), настроение, язык, жанр/источник, filters, preserve old values. Next candidates change, not currently playing audio. Недостаток данных = clear empty and expand filters by choice. Long queue diversity, intentional duplicate and artist repeat constraints; valid sources.
TEMPO-01…04 P1: «В темпе трека» ориентир выбранная запись, bit/energy/mood прежде BPM. Calm/ агрессивное при одном BPM, natural tempo, 75/150 не считать равными без ритма, smooth long queue without drift. Start 1–2 готовых, refill behind, cache first, bounded concurrent analysis and time, cancellation, known/unknown bpm, unavailable vs no matches vs network. Не скрытое изменение playback rate: DJ correction only inside selected transition. 10 consecutive transitions, same source and fallback, actual hardware acceptance.
BLEND-01 P0: Planner contract and handoff, curves/gain/crossfade/filter/mono-stereo, support by source, HLS fallback честный. Адаптеры A2/A3/A4, не придумывать поддержку DSP. Audio sample synthetic, no protected tracks. 
BLEND-02 P1: Выдачи transition ID, exact plan/actual, phase error, measured rate, reason/fallback flags, valid/unknown vs silence, zero duration; statistics with proper denominator, baseline/shadow on own data, no raw audio. 
BLEND-03 P1: Общий план комнаты и host Deep scope как контракт A6; guest playback only legal accessible source, no shared stream proxy, no global state changes through local pause, fallback for unsupported.

## 7. A6: сервер, sync, права, платежи, бот, reliability, комнаты

Документы API, DB, ROOMS, ROOMS_MEASURE, SONAR_REBORN, DEEP, TEST_TOPUP, SONAR_PROMOTIONS, PAY_LEGAL_GAPS, ADMIN_1_2_DIAGNOSTICS, BOT, STARTUP_ENVIRONMENT, BACKUP_RESTORE, RELIABILITY_7/NEXT, NETWORK, RELEASE_CANDIDATES, UPDATE_SIGNING, RELEASE_GATES.
SVC-01 P0: Sync transactional, revision/idempotency and session scope, A→B→A, dual devices, reorder/delete/update, stable itemID duplicate refs, pending commands from old account rejected, no silent truncation/drop on partial cursor or offline, preserve local changes and rollback, clean queue/restart. Synthetic SQLite concurrency and faults. 
SVC-02 P0: Q1–Q12 latest owner contract. Free first500 entries of specific playlist canonical order (1–500), Deep target2000, other playlist/Любимые/search independent. All rows stored even beyond quota and sync/backup/export full. Delete allowed row promotes501, deleting locked changes nothing, temporary sort does not unlock. Same ref separate item IDs. Start499 stops after500; blocked prefetch, queue/restore/repeat/remote/Blend/manual play. Expiry/renewal, offline, two devices concurrent insert at499, delete/reorder. Four independent quantities: playlist count, per-list size, import size, likes count. Visible lock reason, independent search and removal, no whole row disabled if management allowed. Implement verified policy behind safe off flag, no public activation commercial changes until owner. 
SVC-03 P0: Platega strict idempotent money: invoice/provider UUID/order/user/method/RUB exact snapshot; nominal and buyer surcharge and seller fee separate. 10 ₽ invoice nominal/0.10 buyer fee/10.10 charged, credit exactly10.00; seller 7% settlement irrelevant to balance. 37/150/1000 exact integer kopecks, no floats. Mismatch -> no credit, safe operator check, never reopen terminal order/unknown legacy without evidence. Authorized GET confirmation/callback/retry/reversal/chargeback/refund duplicate/late, never credit on redirect. User already successful test; do not make real test payments. 
SVC-04 P0: Atomic hot reload merchant/API key for new payment requests, preserve snapshot binding for old orders, 401 clear distinction; env effective source panel vs .env, prior 10 chars process vs64 in file, Pterodactyl precedence. Missing env report same current log group at startup, sorting by function without mutating values, no raw secrets; actionable failure and no warnings for intentional off. No actual env file access/changes. 
SVC-05 P1: Test topup arbitrary valid nominal and method minima, not magic10; owner-only synthetic quote/tests, ledger/receipt and reconciliation no double. Plans, referral, pay from balance, manual grant, Deep seat add/revoke, notifications idempotent at right event, no live grant/announcement. 
SVC-06 P1: Promotions specs P01–P09 current source: percent/fixed nonstack, applicable terms, window, per-user/global count, concurrency last slot, 48h reservation, delayed confirmation, mismatch/refund, expiry, idempotency, operator admin filters and logs. Existing disabled implementation verify, remaining reversible under flag. Never create actual codes or use production checkout.
SVC-07 P0: Backup/restore: local copies now owner choice, no dependency warning for intentionally disabled age/rclone, personal data ZIP closed storage protection. Offsite copies not assumed; no external upload or real database restore. Synthetic archive + new dir/database verify hashes, row counts, attachments, mark verified, duration, disk-full/stale and failures, retention, recovery runbook. Actual production backup age and physical restore unverified. 
SVC-08 P0: Reliability7: signed manifests, exact platform/version/SHA/tag artifact; backup restore; monitoring; shadow/off automatic pause under crashes; admin errors by build; remote flags/scope/expiry; queue crash restore. Validate stale/bad signature, rights revocation, expired tokens, access state, retry loops. CI opt-in SONAR_ENFORCE_BUILD_ACCESS previously unset, no change without owner. No bypass update checks. 
SVC-09 P0: Standard release and bot: candidate actual GitHub Release from main, exact same package owner→beta→release, duplicate/stale keyboard, role revocation/expiry, no zip or archives in user path, actual webhook state, visible/unknown distinct. Site and server deploy separate. 
SVC-10 P1: Network diagnostics neutral endpoint + Sonar, categories both fail/only Sonar/only neutral/ok/DNS/TLS/auth, no inference definite VPN from one response. Clear user suggestions Internet/VPN/routing; no blanket claim server healthy. Status real history/missing values; private storage not public. Security: no raw secrets or PII in logs.
SVC-11 P1: Account/guest/Dev/Free/Deep/expired/test free, seats, privacy settings and scopes, deleted user, access protected endpoints, no self elevation/CSRF. Trial by device/HWID not enabled without explicit policy; prepare isolated contract if needed. Import independent library. 
ROOM-01 P0 R1–R3: no dead end after room closed, correct Back and preserve chat/draft, host pause/play all, guest pause self, DJ rights verified, not auto restart. Speed host/DJ op server auth, revision+anchor current position, drift correction distinct. Mixed versions, old events, reconnection. 
ROOM-02 P0 R4: snapshot actual whole queue 0/1/255/1000 rows including previously played, exact order/current entry 37th on 0:31, duplicates and shuffle. Atomic create idempotent; chunk validation/completion if needed, no partial publish and no quiet truncation, local/restoration separately, preserve user personal queue paused on leave, clear room stops playback and prepared decks while room survives. Exclude secrets, paths and unavailable local entries; show skips and confirm risk.
ROOM-03 P1 R5: invite/closed room/password+role rights, last slot atomic, attempts rate limit, no secret/hash in state/log, expired invitations, old client join/WS paths, private permissions. Owner can reset password, existing members scopes; error no consuming invite. Keep privacy and no public catalogue by default.
ROOM-04 P1 R6: host paid Blend permission only, guest allowed plan within room, host free can't enable via guest paid. Render only eligible authorized local source, no audio rebroadcast. Fallback for noneligible, room clock synchrony, network reconnect, native pair trials later.
SVC-12 P1: Admin/audit UI actual errors and version/device metrics, customer notices for grant/seat/balance payment/revoke, no duplicate pushes, bot test transport. Chat/friends/DM privacy, correct now playing source/time. Legal gap report owner inputs not invent terms. 
SVC-13 P2: Onboarding first sign-in/service/first session, honest no account/public eligible features, privacy consent, skip/no dead-end, new/returning users. Analyze remaining roadmap features off by policy separately; implement allowed ones without exposing new rights.
QA: full relevant server tests temp SQLite, parallel/concurrency, actual migration+rollback, read old schema, fault injection, fake provider/bot, logs no secrets. No prod DB, no restart/real payment/release.

## 8. A7: сайт, визуальная приемка, Reborn, документация

WEB-01 P0: /status API current/history/latency independently, no public storage, missing vs degraded, Genius never_ok/null, Apple import-only, empty groups, outage→recovery vs absent history, invalid/cached response. 
WEB-02 P0: /pay /account correct invoice and user scope, owner test topup, wait/failed/refunded/mismatch, receipt and actual credit, paid Deep rights only backend, disabled promo, no public flag flip. Free/Deep comparison sourced not misleading.
WEB-03 P1: Features F1–F10 and A7/A8 from NEXT_SESSION. Keep strong existing Home and Interface; show real Sonar components/meaningful actions with names/art/results (Mix, import progress/result, skip counters, remote control, queue, EQ, lyrics, profile stats, offline, playback source/quality). Desktop and mobile real UI, no arbitrary mock skeletons. Compare screenshots same window and actual version. 
WEB-04 P1: Sonar vs Spotify/Yandex/SoundCloud/Apple/YT/Deezer, dated official source, catalogue vs playback vs import, paid extras vs free, region/platform limits. No unsupported lossless, no fake advantages.
WEB-05 P1: Approved Deep #6 D+echo shared SVG identical Windows+site and at tiny scale, no wave substitute. PR10 exact source ready; only merge site if explicit approval for auto site-latest. Native mobile icon parity if in agreed task scope, no new pricing policy. 
WEB-06 P1: Short V1 link separate from full V2 manual .sonarprefs file. No complete profile to web server, no user credential/paths/signing/cached audio/history in portable export. Preview confirm/cancel, wrong platform rejects, duplicate keys/unknown invalid, size≤65536 bytes and bounded parser, legacy support, account-local overlay, scope A→B→A, offline no network; local reset to account. 
UX-01 P1: Actual components, Icon/SVG, theme tokens, motion, accessible sizes and key nav. No printed emoji as product icon, default HTML controls, random white outlines; reuse existing Sonar style. Open UI 21ar/open-ui references (not blindly dependency/license), svgdiagram for docs only, skills/impeccable if available review actual components. 
UX-02 P1: All platform materials and settings simplification: matte default, glass opacity adjustable in second mode 5…100 per platform contract, sticky nav and compact state. Font/theme/layout/icon/thickness/mini type independent. Existing settings profile values retained, eliminate real duplicate/dead controls not delete functional settings. 
UX-03 P1: Reborn R7–R12: search actual independent results/pagination, no loss beyond first page, queue readable and track identity, Sonar Mix separate route without interrupting playback, useful animation with reduce motion, current clip release-policy not overridden. Open UI visual references only; large redesign separate actual before/after, no unapproved whole replacement.
UX-04 P2: Favorite heart across platforms, recognizable Sonar mark, blurred/gradient cover with flash idea in user style, no emoji. Theme from cover concrete palette (black+red+beige, burgundy #481417 example only), preserve actual user chosen themes. 
QA-01 P0: independent review of all components and true user entry points, not only isolated unit or static HTML. Dark/light, Classic/Sonar, warm/cold, keyboard, screen reader, narrow/desktop/multiscale, long locales, empty/loading/error/offline/guest/expired, no live destructive actions. Actively find concrete issues, commit only reproducible fixes. 
QA-02 P0: duplicate and race property tests, deterministic fixtures, full affected suites, browser native differences, flake/runner vs regression. Serial heavy CI/browser on resource-limited machine, bounded retry once if transient. Do not hide failures or change tests to accept wrong behavior. 
QA-03 P0: Translate every new Windows string t/tn + en uk es de pl, run iOS and Android gen-i18n scripts and verify rerun has no diff. Real long locale display and native generated assets. 
QA-04 P1: Patch notes last public 1.1.1→1.2.0 if verified, not unreleased intermediate. Added/Changed/Fixed/Removed, platform/source capabilities, release and server flags separately. Owner checklist physical Windows and iOS, Android native CI/emulator only if available, exact SHA/build and limitations.
QA-05 P0: Before integrated push review real diff, secrets/assets/rights, conflicts, actual CI and release consequences. One exact source for candidate, no accidental deployment/release, no change latest, skip CI only docs as allowed.

## 9. Execute in waves, do not stop at an audit

Wave 0: A1 actual base/inventory, each expert immediately chooses proof and starts P0. User-facing brief status, not huge pause before work. Security/data/transport must first. A2/audio, A6/payments/sync, A5/source, A3/A4 queue & UX regression, A7 actual E2E start concurrently. 
Wave 1: fix proven P0 defects and safe disabled quota/room/sync contracts, protect data, independent review. 
Wave 2: provider matrix/import/matching, Mix/tempo and Blend, parity/settings/profile/UX, rooms R1–R4. 
Wave 3: R5–R12, full feature coverage, lyrics/space/EQ/community, website, analytics shadow, onboarding/admin/reliability. Resolve low-risk remaining from documentary inventory, do not stop if an independent P2 is feasible. 
Wave 4: final integration and full checks, native CI, docs checkpoint, exact HEAD. If there are 10 minutes left, finish current verified stage rather than risk a half-merged architecture. Commit and push checked logical stages to agreed branch; ready main only after applicable tests/review, unfinished work safe separate PR. No force. 
Keep file ownership and shared contracts coordinated. Before integration inspect diff, check dependencies, no other agent's edits. Each new requirement recorded and closure with evidence. A1 audit complete requirement IDs, not percentage based on number of filenames. Every agent tests their own code; orthogonal review from another; A1 review integrated changes after must fixes.

## 10. Checklist before final report

- Prove a real user entry point → effect → persisted state and errors. Test red before/green after when possible. For unmet device verification explicitly mark physical unconfirmed. Modeled sound, measured PCM and app clock do not certify sound in Bluetooth. 
- Affected native and software tests: Windows npm check/test/build, Rust cargo test --locked; iOS XCTest native/macOS CI plus parse when useful; Android Gradle unit+assemble and real UI checks as available; server pytest temp SQLite full/relevant; site Astro check/test/build in independent branch; real UI browser/fixture, accessibility and localization. For skipped/failed tests give reason. Do not sum overlapping tests. 
- No secret values in log, generated report, git diff or fixtures. No unapproved public feature enabling, spending, production action, unsafe package. Verify changed file list and exact SHAs; actual passing CI from same commit, signed candidates only from main, no hidden artifact replacement.
- Final read-only report: total IDs by status with denominator, which already existed, which implemented, which tested, which physical device pending, what blocked (permissions/external facts/owner decision), explicit remaining task with next action. Cite actual files/function/SHA and tests. 
- A1 gives main agent aggregated results from all A2–A7. Report exact role/model actually used, successes/failures, timeframe, no simulated agents. Do not stop at plan while feasible tasks remain. 
- Provide complete patchnotes grouped platform (Added/Changed/Fixed/Removed), correct public baseline, exact branch and commit, CI runs and candidacy/visibility distinct. Owner instructions for Windows/iPhone and server if needed, Android cannot owner-test. No public announce. Save updated execution ledger and HANDOFF.
 
## Приложение: документы для полного охвата
Автоматически собранный список фактически имеющихся Markdown верхнего уровня на локальном срезе текущего main. Проверь новые документы и вложенные спеки после fetch. Это источники, не указание выполнять устаревшие/отмененные решения.
- docs/ABUSE_GAPS.md — Лазейки: как пользователь может поиметь Sonar по нынешним правилам (2026-12-07); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ADMIN.md — Админ-панель Sonar (с сервером, решение владельца 2026-11-17); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ADMIN_1_2_DIAGNOSTICS.md — 1.2.0: список, карточка пользователя и ручная подписка; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ANDROID.md — Android: задание (2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ANDROID_MATRIX.md — Матрица паритета: iPhone → Android (срез 2026-12-10); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ANDROID_PARITY.md — Android: что переносится с iPhone и ПК (2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/API.md — Sonar — API сервера; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/AUDIT.md — Аудит репо Sonar — 2026-11-21; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/AUDIT25.md — Sonar · проверка 20 пунктов, 25 декабря 2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/AUDIT25_IOS.md — iPhone · передача дек, стерео и темп · 25 декабря 2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/AUDIT25_MIX.md — Mix и Blend · 25 декабря 2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/AUDIT25_PRODUCT.md — Плеер, подборки и перенос настроек · 25 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BACKUP_RESTORE.md — Резервные копии и восстановление Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BETA_CHECKLIST.md — Чек-лист перед бетой — ПК, iPhone и Android; незакрытых чекбоксов: 121 (проверить фактический код).
- docs/BLEND.md — Сведение — спека (Windows-клиент, локально); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BLEND_DIAG.md — Журнал переходов сведения (1.0.1); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BLEND_FIX_1211.md — Сведение на iPhone: что сломано по журналам сборки 1211 — спек починки; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BLEND_FULLSCREEN_REVIEW.md — Windows · Сведение и полноэкранный плеер; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BLEND_PROMPT.md — Задание агенту: «Сведение» на ПК; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BLEND_TELEMETRY_QA.md — Сведение: что измеряет CSV; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BOT.md — Sonar — Telegram-бот `@SonarMusicApp`; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BUG_REVIEW_2026-12-17.md — Sonar: ревью багов очереди, 17.12.2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BUILD_ACCESS_ROLLOUT_2026-12-19.md — Выдача сборок и порядок проверки; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/BUILD_INBOX_ACCESS_PLAN_2026-12-19.md — Приёмка: входящие сборки и допуск к установленной версии; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/COMMUNITY.md — Очередь, своя левая панель, вкладка «Вместе», групповые чаты, профиль и 404 на сайте (2026-11-30); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/COMMUNITY_EQ.md — Sonar: пресеты эквалайзера сообщества; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/COMMUNITY_EQ_ANDROID.md — Sonar Android: каталог эквалайзера; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/COMMUNITY_EQ_IOS.md — Пресеты эквалайзера сообщества: iPhone; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/CONTEXT.md — Sonar — справочник проекта (перенесён из CLAUDE.md 2026-12-05); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/COVER_SAVE.md — Скачать обложку и аватар исполнителя (решение владельца 2026-11-29); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/CRASH_ACTIONS.md — Что происходило перед сбоем Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DB.md — Sonar — схема базы (SQLite); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DEEP.md — Sonar Deep — что платно, что бесплатно (решения владельца); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DEEP_ACCESS_CHECK_20261218.md — Windows · Доступ к Deep без оплаты; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DEEP_FREE_TEST_AUDIT_2026-12-19.md — Sonar Deep: приёмка режима «Тестировать как бесплатный пользователь»; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DEPTH_CHARGE.md — Глубинная бомба — 25 ноября 2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DESIGN_PROMPT.md — Промпт для Claude Design — фирменный стиль Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/DM.md — Личные сообщения; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/FIXES_PROMPT.md — Фиксы после 2026-12-03 — задание; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/GOAL_CANDIDATE.md — Sonar: состояние кандидата; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/HANDOFF.md — Передача 2026-12-25 — iOS, исчезновение звука; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/HANDOFF_ARCHIVE.md — Передача 2026-12-21 — Windows, палитра плеера, поиск клипов и приглашения; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/HOME_WINDOWS_HIERARCHY.md — Главная Sonar на Windows — первый экран; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/IOS_COMPACT.md — iPhone: компактный вид, лайк с экрана блокировки, баги (утверждено 2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/IOS_LOOK_R6.md — Р6. Новый вид iPhone: «Эхо»; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/IOS_NETWORK_PROBE.md — Sonar Probe — парная диагностика iPhone для хостера; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/IOS_PROMPT.md — Sonar для iPhone — задание для ИИ-агента (старт 2026-11-18); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/IOS_RENDER_AUDIT.md — iOS · вывод при смене трека; незакрытых чекбоксов: 2 (проверить фактический код).
- docs/LANGS_DEEP_PROMPT.md — Задание: три новых языка и экран Sonar Deep; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/LASTFM_EXIT.md — Уход с Last.fm (спека, решение владельца 2026-11-18); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/LYRICS.md — Sonar — модуль синхронизации текстов (ПК, Tauri); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/MAP.md — Sonar — карта проекта; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/MIX_BLEND_LEARNING.md — Sonar Mix и сведение: что можно узнать из выгрузок; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/MOBILE_BUILD_INBOX.md — Кандидаты iPhone и Android для списка «Сборки»; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/NETWORK.md — Сеть: Sonar не достучаться до сервера — спека (2026-12-04); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/NEXT.md — Что делать дальше — сводка заданий (2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/NEXT_FRIEND.md — Задание: скорость без лагов на iPhone, пространство 1D–16D, «Поделиться» через сайт; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/NEXT_PROMPT.md — Sonar — следующая волна фич: задание для ИИ-агента (2026-11-17); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/NOT_AI.md — Чтобы Sonar не выглядел сделанным ИИ (2026-12-03); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/NOW_ACCURACY_PROMPT.md — Задание: точное время и обложки в «сейчас играет» (`/oauth/now`); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/OFFLINE.md — Офлайн-режим — техническое задание (ПК и iPhone); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ONBOARDING.md — Первый запуск: регистрация, первый сервис, подсказки; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/OPEN_ITEMS.md — Реестр открытых пунктов (срез 2026-12-10); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/OWNER_BUILD_DELIVERY_ACCESS_2026-12-19.md — Штатные сборки и право тестера; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/OWNER_TASK_2026-12-10.md — Sonar — исполнить доводку по проверке владельца (2026-12-10); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PACK_1.md — Пакет правок 1 (2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PACK_2.md — Пакет 2 — идеи владельца 2026-11-30 (Sonar); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PACK_3.md — Пакет 3 — вход SoundCloud, плеер iPhone, ошибка на ПК (2026-11-30); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PAY_LEGAL_GAPS.md — Оплата через Platega: чего не хватает в юр-текстах сайта; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PC_POLISH.md — ПК: доводка вида после проверки владельца (2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PLATFORMS.md — Sonar — iOS, Android и Windows: что где; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PLAYER_D4.md — Плеер iPhone: вид «Д4» (спека, решение владельца 2026-12-15); незакрытых чекбоксов: 13 (проверить фактический код).
- docs/PLAYER_D4_PROMPT.md — Задание агенту: плеер iPhone «Д4» (вставить в новую сессию целиком); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/POLISH_PROMPT.md — Доводка после проверки — задание (2026-11-19); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PRE_SERVER_PROMPT.md — Задание: что делаем, пока нет сервера (2026-11-24); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/PSEUDOCODE.md — Sonar — псевдокод ключевых частей; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/REDESIGN_PROMPT.md — Промпт для Claude Design — новый дизайн Sonar с нуля; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELEASE_1.0.md — До 1.0.0 (2026-12-12); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELEASE_1_1_1_BASELINE_2026-12-19.md — Sonar: опорные сборки 1.1.1 и подготовка следующего обновления; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELEASE_CANDIDATES.md — Новый выпуск Sonar: три платформы в боте; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELEASE_DATES.md — Выпуск по дате и ручной выбор; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELEASE_GATES.md — Разделение проверки и пользовательского выпуска Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELEASE_PLAN.md — План полного релиза (решение владельца 2026-12-10); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELIABILITY_7.md — Sonar — безопасность выпусков и устойчивость приложения; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/RELIABILITY_NEXT.md — Продолжение работы над надёжностью Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/REVIEW_2026_12_16.md — Sonar 1.0.1 · проверка 16 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ROADMAP.md — Sonar — план; незакрытых чекбоксов: 32 (проверить фактический код).
- docs/ROOMS.md — Комнаты совместного прослушивания; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/ROOMS_MEASURE.md — Замер синхронизации комнат (ROOMS.md §4.1); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SELFBOT_PROMPT.md — Задание: selfbot переходит на Sonar (2026-11-25); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SERVER_DIAG.md — Диагностика доступности `try-sonar.ru` — отчёт; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SERVER_DIAG_PROMPT.md — Задание: диагностика доступности сервера Sonar (`try-sonar.ru`); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SERVER_PROMPT.md — Задание: сервер на Velt и клиенты на нём (2026-11-25); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SETTINGS.md — Sonar — каталог настроек; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SETTINGS_NEXT.md — Настройки ПК — что подсмотрели у референса (скрины владельца 2026-11-18); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SETTINGS_PROFILE.md — Профиль настроек Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SETTINGS_PROFILE_V2.md — Sonar: полный файл настроек клиента; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SITE.md — Сайт Sonar — `try-sonar.ru` (спека, 2026-11-18); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SITE_PROFILE.md — Сайт: профиль `/@username`, 404 и подготовка друзей (2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_1_2_0.md — Sonar 1.2.0 · Плеер, клипы и переходы; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_1_2_0_EXECUTION.md — Sonar 1.2.0: план работ и проверки; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_1_2_0_NIGHT_2026-12-22.md — Sonar 1.2.0 — ночная приемка, 22 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ANDROID_BLEND_SEEK_HANDOFF.md — Android: не отдавать переход молчащему деку; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ANDROID_COVER_TAP_2026-12-20.md — Android: тап по обложке как кнопка паузы; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ANDROID_MATTE_PLAYER_FOOTER.md — Android: матовые плашки, следующий трек под шкалой и качество в меню; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ANDROID_RELATIVE_TIMELINE_SCRUB.md — Android: относительная перемотка таймлайна; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ANDROID_SC_MANUAL_2026-12-20.md — Android: ручное подключение SoundCloud; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ANDROID_SOUNDCLOUD_GOOGLE_2026-12-20.md — Android: вход в SoundCloud через Google; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_AUDIT_FIXES_2026-12-19.md — Sonar 1.2.0: исправления по аудиту 19 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_BLEND_SPEED_BOUNDARY.md — Скорость Sonar на границе сведения; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_BUGS_2026-12-20.md — Sonar · ошибки и недочёты шести компонентов; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_CONTRIBUTING.md — Рабочий порядок Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_DEV_DIFF_2026-12-19.md — Sonar: подтверждённые отставания спецификаций в dev; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_EXECUTION_LEDGER.md — Реестр исполнения спецификаций Sonar; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_HANDOFF_2026-12-19_PLAN.md — Sonar: доводка после параллельных сессий; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_INDEPENDENT_MUSIC_IMPORT.md — Sonar: независимый музыкальный каталог и импорт библиотек; незакрытых чекбоксов: 7 (проверить фактический код).
- docs/SONAR_IOS_ASTRA_INTEGRATION_2026-12-25.md — iOS · интеграция после Astra — 25.12.2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_BLEND_SEEK_HANDOFF.md — iOS: надежная подготовка второго трека; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_CHROME_2026-12-25.md — iPhone: закрепленные шапки и единый материал · 25.12.2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_HANDOFF_OUTPUT_2026-12-23.md — iOS: «играет, но в наушниках тихо» после DJ-перехода; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_HANDOFF_STABILITY_2026-12-23.md — iOS: штатная передача дек и аудиосессия — 23 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_IMMEDIATE_COVER_PAUSE.md — iPhone: тап по обложке как кнопка паузы; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_MATTE_PLAYER.md — iPhone: матовые капсулы, «Далее» и качество в меню; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_OUTPUT_REWRITE_2026-12-24.md — iOS P0: повторная тишина и плоское стерео, 24 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_PLAYBACK_DIAGNOSTICS_2026-12-22.md — Sonar iOS: источник, неготовый дек и подробная диагностика; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_POST_PROMOTE_SILENCE_2026-12-22.md — P0 · Sonar iOS: следующий трек играет без слышимого звука после передачи DJ-дека; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_RELATIVE_TIMELINE_SCRUB.md — iOS: относительная перемотка в полном плеере; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_IOS_STEREO_TELEMETRY.md — iOS: разделяем цифровой стереосигнал, маршрут и слышимость (24.12); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_LIBRARY_HOME_IOS_VERSIONS.md — Sonar · Главная Windows, первые артисты и новизна Sonar Mix; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_MOBILE_MATTE_PLAYER_2026-12-20.md — Sonar: матовый футер и очередь в полном плеере; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_MOBILE_PLAYLIST_SCROLL_2026-12-20.md — Любимые и плейлисты: прокрутка шапки и меню (20 декабря); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_NEXT_SESSION.md — Sonar · единое задание для новой сессии; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_OPEN_UI_REFERENCES.md — Sonar · Open UI: референсы взаимодействий; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_ORCHESTRATION_2026-12-22.md — Sonar 1.2.0 · интеграция шести независимых направлений, 22.12.2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md — Sonar · Общее задание для параллельной реализации; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_PLAN_INDEX.md — Sonar · что планировали и где остановились; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_PRODUCT_ICONS_AUDIT_2026-12-24.md — Sonar · аудит иконок интерфейса (24 декабря 2026); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_PROJECT_MEMORY.md — Sonar · постоянная память проекта; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_PROMOTIONS.md — Промокоды Sonar Deep: правила, учет и управление; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_REBORN.md — Sonar Reborn · Сообщество, комнаты, поиск и Моя волна; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_SETTINGS_SIMPLIFICATION_2026-12-24.md — Sonar: сокращение видимой перегрузки настроек — аудит; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_SOUNDCLOUD_OPTIONAL_ACCOUNT_2026-12-24.md — Sonar · SoundCloud: импорт отдельно от доступа к музыке; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_SPEC_RECHECK_2026-12-19.md — Sonar: повторная сверка спецификаций, 19 декабря; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_SURFACE_MATERIALS_2026-12-24.md — Материалы капсул плеера · 24.12.2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_SVGDIAGRAM_EVAL.md — Sonar · оценка svgdiagram для технической документации; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_TEMPO_QUEUE_AND_OPEN_WORK.md — Sonar · «В темпе трека» и незакрытые спеки; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WEB_AUDIO_AUDIT_2026-12-22.md — Sonar — проверка веб-воспроизведения 22 декабря 2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WINDOWS_BLEND_SEEK_HANDOFF.md — Windows Sonar: передача трека после реального старта; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WINDOWS_HOME_CLIPS_FOLLOWUP.md — Sonar Windows · Главная, полный плеер и поиск клипов; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WINDOWS_HOME_MIX_DATA.md — Windows · источники Sonar Mix и длина «Для тебя»; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WINDOWS_HOME_POLISH_475.md — Windows: полировка Главной и плеера по сборке 475; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WINDOWS_PLAYER_UI_2026-12-20.md — Windows: полный плеер, клипы и главная · 20.12.2026; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SONAR_WINDOWS_UX_REVIEW_2026-12-25.md — Windows · ревью интерфейса и настройка без перегрузки; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SPACE_SHARE_PROMPT.md — Задание: ползунок скорости без лагов, пространство 1D–16D, «Поделиться» через сайт; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SPEC.md — Sonar — техническая спецификация; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/SPEC_WORKFLOW.md — Как передавать анализ следующей модели; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/STARTUP_ENVIRONMENT.md — Проверка переменных при запуске сервера; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/Sonar_1.0.1_prompt.md — Sonar 1.0.1. Полное расследование и исправление обрыва звука; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TASTE_AUTO.md — Вкус сам: оттенки из статистики (ПК и iPhone, 2026-11-28); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TASTE_ROOMS_PROMPT.md — Задание: вкус по артистам, превью EQ, таймер сна, плашка сервиса, комнаты и личные сообщения; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TEST_TOPUP.md — Проверочное пополнение через Platega; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TITLE_SPLIT.md — Перезаливы: «АРТИСТ - ТРЕК» в названии — спецификация; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TRACK_LINKS_AND_SOUND_COPY.md — Обсуждение · Страница трека и компактное меню звука; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TRACK_TEMPO_AND_FADE.md — В темпе трека · идея для обсуждения; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/TZ.md — Sonar — техническое задание; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/UPDATE_CHANNELS.md — Каналы обновлений Sonar (с 1.2.0); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/UPDATE_SIGNING.md — Подписанная лента обновлений; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WAVE.md — Моя волна 2 — спека доработки (Windows-клиент, локально); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WAVE_ARTIST_REPEATS.md — Моя волна · Повторы исполнителей; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WEB_ACCOUNT.md — Веб-аккаунт, поддержка с кодом лога, каналы сборок, скрытая админка (2026-12-07); незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WINDOWS_BUILD_INBOX.md — Подписанный кандидат Windows для обычного списка «Сборки»; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WINDOWS_CLIP_LYRICS_UI.md — Windows · Клип с текстом и меню плеера; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WINDOWS_CLIP_SEARCH_WITHOUT_KEY.md — Поиск клипов без ключа Google на Windows; незакрытых чекбоксов: 0 (проверить фактический код).
- docs/WINDOWS_PLAYER_PALETTE_AND_CLIPS_SPEC.md — Windows · Палитра полноэкранного плеера, лайк, клипы и видеофон; незакрытых чекбоксов: 0 (проверить фактический код).
