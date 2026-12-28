[Паритет macOS с Windows](MACOS_PARITY.md) · 28 декабря 2026 · task/macos-local, 77/104 основных пунктов и 9/9 приёмки проверены. [27 проверок на устройствах и в сервисах](MACOS_PARITY.md#оставшаяся-приёмка-на-устройствах-и-в-сервисах) · [Инвентаризация](MACOS_INVENTORY.md). Без публикации.

> **Актуализация 27 декабря 2026.** [Поручение UX и P0](SONAR_UX_ORCHESTRA_EXECUTION_2026-12-27.md) выполняется в отдельной ветке, PR №15, без выпуска. База main 58e67949 содержит dev 3459e6d6. iPhone/Android 3050, Windows 612 — комплект из 9e58c594. P0 iPhone открыт до физического сравнения с 1.1.1.

> **Актуализация 26 декабря 2026.** Studio до `b54ef4ef` перенесена в main через `efe0571b`.
> Кандидаты: Windows 569, iPhone и Android 2572 (CI прошёл; публичный выпуск 1.2.0 не подтверждён).
> В журнале Studio строки проверок есть у 106 из 208 основных ID, это не означает полную приёмку.
> Физическая проверка звука на iPhone/AirPods открыта. См. [актуальную передачу после Studio](SONAR_WINDOWS_AFTER_STUDIO_2026-12-26.md).

[Шестая волна](SONAR_WAVE6_2026-12-26.md) · 26 декабря 2026 · синхронизация, диалоги, настройки, версии записей и проверки клиентов

[Пятая волна](SONAR_WAVE5_2026-12-26.md) · 26 декабря 2026 · комнаты, списки, импорт, подбор по темпу, поиск и проверки расчётов

[Студия 1.2.0, исторический журнал dev (перенесён в main)](STUDIO_PROGRESS.md) · [перенос функций отдельно](STUDIO_TRANSFER.md) · 26 декабря 2026

[Четвёртая волна, открытые сценарии и проверки](SONAR_WAVE4_2026-12-26.md) · 26 декабря 2026

[Реестр 77 требований и проверки](SONAR_MASTER_EXECUTION_2026-12-25.md) · 25 декабря 2026

[Третья волна 26 декабря, проверенные изменения и открытые сценарии](SONAR_WAVE3_2026-12-26.md)

# Sonar · что планировали и где остановились

Срез main на [0faa780d](https://github.com/folzy1092/Sonar/commit/0faa780d), 21 декабря. Статус «только анализ». Внизу индекс всех 148 файлов Markdown в docs на исходном коммите. Сверка требований с кодом выборочная. Для длинной истории использовать [реестр 17 декабря](SONAR_EXECUTION_LEDGER.md) с привязкой к 74 записям [OPEN_ITEMS](OPEN_ITEMS.md) и 30 открытым флажкам [ROADMAP](ROADMAP.md), [перепроверку 19 декабря](SONAR_SPEC_RECHECK_2026-12-19.md), [план 1.2.0](SONAR_1_2_0_EXECUTION.md) и [актуальную передачу](HANDOFF.md). Ни один старый список по отдельности не отражает текущую готовность.

Обновление 22 декабря: [аудит воспроизведения, сеть, темп и подробный журнал iOS](SONAR_IOS_PLAYBACK_DIAGNOSTICS_2026-12-22.md). Это отдельная проверка от более старого инвентаря ниже; там зафиксированы измерения и оставшаяся приемка.

Обновление 23 декабря: [Open UI — референсы и критерии UX OUI-01–06](SONAR_OPEN_UI_REFERENCES.md). Только исследование; без изменений интерфейса и без новых зависимостей.

Обновление 24 декабря: [SoundCloud — библиотека отдельно от OAuth, разрешенное публичное воспроизведение](SONAR_SOUNDCLOUD_OPTIONAL_ACCOUNT_2026-12-24.md). Контракт SC-01–09, реализация поручена владельцем.

Дополнительная оценка: [svgdiagram — графические технические схемы SD-01–04](SONAR_SVGDIAGRAM_EVAL.md), отдельный инструмент для документации, не зависимость продукта.

## Где не найдена реализация или решение отложено

| Требование | Факт на этом срезе | Чтобы снять неопределённость |
|---|---|---|
| Spotify Connect, OPEN_ITEMS 10, OLD-02 | Идея явно отложена. Поиск SpotifyConnect/spotify_connect в клиентском коде не дал самостоятельного приёмника | Сначала решить, нужен ли приёмник. Обычная интеграция Spotify этого не закрывает |
| Live Activity на iPhone, OPEN_ITEMS 53, OLD-03 | В ios/Sonar нет найденной интеграции ActivityKit/ActivityConfiguration. Виджет и системный транспорт — отдельные функции | Уточнить, для чего нужен остров, проверить цели и подпись |
| Профили наушников AutoEq на Android, AND-01 | [Матрица](ANDROID_MATRIX.md) §звук. В core/sync/SyncModels.kt есть исключения audio.headphones, в iOS Playback/HeadphoneEQ.swift есть реализация. Отдельный Android-процессор AutoEq по этим именам не найден | Проследить от выбора модели до тракта воспроизведения, сравнить на слух |
| Синк правил умных плейлистов, SYNC-01 | Локальные списки существуют. windows/src-tauri/src/store/sync.rs:494 упоминает исключение. Общего типа smart_playlist для правил в синке клиентов и server/sonar не найдено | Проверить передачу правил, изменения и удаления между тремя клиентами, в том числе офлайн |
| Новые требования [Reborn](SONAR_REBORN.md) | R1–R12 — предложения и макет. Существующие комнаты и экраны не доказывают новые права, пароль, общую скорость, импорт всей очереди, сведение гостям и глубокую выдачу | Работать по ID ниже. Не переносить статус макета на клиент |

«Не найдено» означает результат проверки указанной области. История всех веток, работа вне репозитория и незапушенные изменения неизвестны. Нельзя утверждать, что к задаче никогда не приступали.

## Где уже есть код, но остался следующий шаг

| Направление | Доказательство | Что осталось проверить |
|---|---|---|
| Комнаты · OPEN_ITEMS 8, 69 | server/sonar/rooms.py, api/rooms.py, windows/src/lib/rooms, ios/Sonar/Core/Rooms, Android core/rooms | В [таблице измерений](ROOMS_MEASURE.md) строки 36–37 пусты. Замер HLS и MP3, повтор R2, роли и два устройства |
| Первый запуск · 22, 68, 71 | windows/src/app/onboarding, ios/Sonar/Features/Onboarding, Android features/onboarding, server/sonar/onboarding_artists.py | [ONBOARDING](ONBOARDING.md) Э6 и повторный вход. Факт кода не доказывает физическую приёмку |
| Телефонный пульт · SYNC-02 | ios/Sonar/Core/Remote/RemoteProtocol.swift:71–105 и windows/src/lib/remote-core.ts, src-tauri/src/remote/protocol.rs уже содержат queue_cycle_repeat и queue_toggle_shuffle | Ранее в реестре вне main. Теперь проверить новую и старую пару устройств |
| Виджет iPhone · SYNC-03 | В ios/SonarWidget есть ru/en/uk/es/de/pl.lproj | Проверить ключи, переключение языка и подписанную сборку |
| Данные Mix / сведения · 39 | server/sonar/telemetry.py:139–171 содержит mix и blend, есть api/telemetry.py и админский просмотр | Сбор данных сам по себе не доказывает обучение, применение результата и улучшение рекомендаций |
| Sonar Mix | Windows lib/first-artists, wave-controls, Rust wave_style.rs содержит языковую и жанровую политику. [Новые источники](SONAR_WINDOWS_HOME_MIX_DATA.md) | Отдельно проверять качество на реальной коллекции, недостаток источников, повтор артистов, R8–R10 |
| Windows 1.2.0 | [Поэтапные результаты](SONAR_1_2_0_EXECUTION.md) для меню, текста, клипов, ссылок, переходов, главной и артистов | Сверить на установленной сборке. Более поздний bcd1af90 выключает встроенные клипы. [Действующая политика](WINDOWS_CLIP_LYRICS_UI.md) важнее прежнего отчёта |
| Android · 16, AND-01…04 | Есть клиент и тесты в android/app/src, в частности playback/ServiceRoom и features/onboarding. Старое «не начато» для всего A9 не годится | Сверять функции поштучно с [матрицей](ANDROID_MATRIX.md) и [паритетом](ANDROID_PARITY.md), проверять фон, гарнитуру, WebView и обновление |
| Сайт, WEB-01…04 | site/src/pages/[...lang]/account.astro и status.astro, server/sonar/status.py, api/status.py | Проверить приватность списков, инцидент и восстановление на стенде. Публичная выкладка не проверялась |
| Бот, BOT-01/02 | server/sonar/bot/h_share.py и deep.py. deep.py:141 явно исключает уведомление об отзыве подписки и снятии места | По заглушкам проверить отправку при выдаче и повторы, отдельно решить, нужно ли менять исключения |
| Обновления, копии, операции | [Доступ к сборкам](OWNER_BUILD_DELIVERY_ACCESS_2026-12-19.md), [надёжность](RELIABILITY_7.md), [восстановление](BACKUP_RESTORE.md), реестр UPD/OPS | Потребуются независимые доказательства восстановления на стенде, состояния сервера, CI, приёмки конкретной сборки и публикации. В данном обзоре не проверялись |

## Новые требования по одному на строку

| ID | Что пользователь ожидает | Состояние и ближайшее доказательство |
|---|---|---|
| R1 | Сообщество и возврат без тупика | Макет, нужен тест Back и закрытия |
| R2 | Хост ставит на паузу всех, остальные только себя | Есть наблюдение самозапуска, нужна трассировка всех источников команд |
| R3 | Скорость хоста/DJ едина | Старый механизм ±3%, нужен контракт общего темпа |
| R4 | Перенос всей очереди, очистка и восстановление | Макет, нужен тест 255 треков с повтором |
| R5 | Приглашение, пароль и права | Приглашения есть, новые настройки требуют серверных проверок |
| R6 | Сведение по праву хоста слышат гости | Нужен общий план двух дек и замер на устройствах |
| R7 | Полная выдача с дальними треками и артистами | Есть Search, Ctrl+K ограничен. Нужны курсоры и тест позиции 87 |
| R8 | Отдельная волна | Макет, нужен маршрут без перезапуска воспроизведения |
| R9 | Существующие темы и раскладки | Пример трёх тем и двух положений. Нужен прогон матрицы клиента |
| R10 | Анимированный Sonar Mix | В браузере демобит и анализатор. Нужна проверка на реальном тракте |
| R11 | Удобные клипы, контролы и прокрутка | Локальная иллюстрация. Режим релиза выключен, см. ограничения |
| R12 | Читаемая очередь | Макет. Нужна сверка с TrackRow и узкой SidePane |

При передаче сессии обновлять строку, оставлять SHA, тест и следующий незакрытый шаг. Отдельно отмечать «код», «тесты», «устройство», «выдано». Если запросили разбор, сначала отвечать по незакрытым пунктам. Не заменять ответ перечислением файлов или тем, что уже сделано.

## Индекс исходной документации

В скобках — число строк с незакрытым Markdown-чекбоксом, если они есть. Это подсказка для поиска. Старые галочки могут быть неверными, а задача может вообще не иметь чекбокса. Заголовки извлечены из документов, не являются новыми поручениями.

- [ABUSE_GAPS](ABUSE_GAPS.md) — Лазейки: как пользователь может поиметь Sonar по нынешним правилам (2026-12-07)
- [ADMIN](ADMIN.md) — Админ-панель Sonar (с сервером, решение владельца 2026-11-17)
- [ADMIN_1_2_DIAGNOSTICS](ADMIN_1_2_DIAGNOSTICS.md) — 1.2.0: список, карточка пользователя и ручная подписка
- [ANDROID](ANDROID.md) — Android: задание (2026-11-28)
- [ANDROID_MATRIX](ANDROID_MATRIX.md) — Матрица паритета: iPhone → Android (срез 2026-12-10)
- [ANDROID_PARITY](ANDROID_PARITY.md) — Android: что переносится с iPhone и ПК (2026-11-28)
- [API](API.md) — Sonar — API сервера
- [AUDIT](AUDIT.md) — Аудит репо Sonar — 2026-11-21
- [BACKUP_RESTORE](BACKUP_RESTORE.md) — Резервные копии и восстановление Sonar
- [BETA_CHECKLIST](BETA_CHECKLIST.md) — Чек-лист перед бетой — ПК, iPhone и Android (121)
- [BLEND](BLEND.md) — Сведение — спека (Windows-клиент, локально)
- [BLEND_DIAG](BLEND_DIAG.md) — Журнал переходов сведения (1.0.1)
- [BLEND_FIX_1211](BLEND_FIX_1211.md) — Сведение на iPhone: что сломано по журналам сборки 1211 — спек починки
- [BLEND_FULLSCREEN_REVIEW](BLEND_FULLSCREEN_REVIEW.md) — Windows · Сведение и полноэкранный плеер
- [BLEND_PROMPT](BLEND_PROMPT.md) — Задание агенту: «Сведение» на ПК
- [BLEND_TELEMETRY_QA](BLEND_TELEMETRY_QA.md) — Сведение: что измеряет CSV
- [BOT](BOT.md) — Sonar — Telegram-бот `@SonarMusicApp`
- [BUG_REVIEW_2026-12-17](BUG_REVIEW_2026-12-17.md) — Sonar: ревью багов очереди, 17.12.2026
- [BUILD_ACCESS_ROLLOUT_2026-12-19](BUILD_ACCESS_ROLLOUT_2026-12-19.md) — Выдача сборок и порядок проверки
- [BUILD_INBOX_ACCESS_PLAN_2026-12-19](BUILD_INBOX_ACCESS_PLAN_2026-12-19.md) — Приёмка: входящие сборки и допуск к установленной версии
- [COMMUNITY](COMMUNITY.md) — Очередь, своя левая панель, вкладка «Вместе», групповые чаты, профиль и 404 на сайте (2026-11-30)
- [COMMUNITY_EQ](COMMUNITY_EQ.md) — Sonar: пресеты эквалайзера сообщества
- [COMMUNITY_EQ_ANDROID](COMMUNITY_EQ_ANDROID.md) — Sonar Android: каталог эквалайзера
- [COMMUNITY_EQ_IOS](COMMUNITY_EQ_IOS.md) — Пресеты эквалайзера сообщества: iPhone
- [CONTEXT](CONTEXT.md) — Sonar — справочник проекта (перенесён из прежних корневых инструкций 2026-12-05)
- [COVER_SAVE](COVER_SAVE.md) — Скачать обложку и аватар исполнителя (решение владельца 2026-11-29)
- [CRASH_ACTIONS](CRASH_ACTIONS.md) — Что происходило перед сбоем Sonar
- [DB](DB.md) — Sonar — схема базы (SQLite)
- [DEEP](DEEP.md) — Sonar Deep — что платно, что бесплатно (решения владельца)
- [DEEP_ACCESS_CHECK_20261218](DEEP_ACCESS_CHECK_20261218.md) — Windows · Доступ к Deep без оплаты
- [DEEP_FREE_TEST_AUDIT_2026-12-19](DEEP_FREE_TEST_AUDIT_2026-12-19.md) — Sonar Deep: приёмка режима «Тестировать как бесплатный пользователь»
- [DEPTH_CHARGE](DEPTH_CHARGE.md) — Глубинная бомба — 25 ноября 2026
- [DESIGN_PROMPT](DESIGN_PROMPT.md) — Промпт для Claude Design — фирменный стиль Sonar
- [DM](DM.md) — Личные сообщения
- [FIXES_PROMPT](FIXES_PROMPT.md) — Фиксы после 2026-12-03 — задание
- [GOAL_CANDIDATE](GOAL_CANDIDATE.md) — Sonar: состояние кандидата
- [HANDOFF](HANDOFF.md) — Передача 2026-12-21 — Windows, палитра плеера, поиск клипов и приглашения
- [HANDOFF_ARCHIVE](HANDOFF_ARCHIVE.md) — Передача 2026-12-20: карточка продолжения на Главной Windows
- [HOME_WINDOWS_HIERARCHY](HOME_WINDOWS_HIERARCHY.md) — Главная Sonar на Windows — первый экран
- [IOS_COMPACT](IOS_COMPACT.md) — iPhone: компактный вид, лайк с экрана блокировки, баги (утверждено 2026-11-28)
- [IOS_LOOK_R6](IOS_LOOK_R6.md) — Р6. Новый вид iPhone: «Эхо»
- [IOS_NETWORK_PROBE](IOS_NETWORK_PROBE.md) — Sonar Probe — парная диагностика iPhone для хостера
- [IOS_PROMPT](IOS_PROMPT.md) — Sonar для iPhone — задание для ИИ-агента (старт 2026-11-18)
- [LANGS_DEEP_PROMPT](LANGS_DEEP_PROMPT.md) — Задание: три новых языка и экран Sonar Deep
- [LASTFM_EXIT](LASTFM_EXIT.md) — Уход с Last.fm (спека, решение владельца 2026-11-18)
- [LYRICS](LYRICS.md) — Sonar — модуль синхронизации текстов (ПК, Tauri)
- [MAP](MAP.md) — Sonar — карта проекта
- [MIX_BLEND_LEARNING](MIX_BLEND_LEARNING.md) — Sonar Mix и сведение: что можно узнать из выгрузок
- [MOBILE_BUILD_INBOX](MOBILE_BUILD_INBOX.md) — Кандидаты iPhone и Android для списка «Сборки»
- [NETWORK](NETWORK.md) — Сеть: Sonar не достучаться до сервера — спека (2026-12-04)
- [NEXT](NEXT.md) — Что делать дальше — сводка заданий (2026-11-28)
- [NEXT_FRIEND](NEXT_FRIEND.md) — Задание: скорость без лагов на iPhone, пространство 1D–16D, «Поделиться» через сайт
- [NEXT_PROMPT](NEXT_PROMPT.md) — Sonar — следующая волна фич: задание для ИИ-агента (2026-11-17)
- [NOT_AI](NOT_AI.md) — Чтобы Sonar не выглядел сделанным ИИ (2026-12-03)
- [NOW_ACCURACY_PROMPT](NOW_ACCURACY_PROMPT.md) — Задание: точное время и обложки в «сейчас играет» (`/oauth/now`)
- [OFFLINE](OFFLINE.md) — Офлайн-режим — техническое задание (ПК и iPhone)
- [ONBOARDING](ONBOARDING.md) — Первый запуск: регистрация, первый сервис, подсказки
- [OPEN_ITEMS](OPEN_ITEMS.md) — Реестр открытых пунктов (срез 2026-12-10)
- [OWNER_BUILD_DELIVERY_ACCESS_2026-12-19](OWNER_BUILD_DELIVERY_ACCESS_2026-12-19.md) — Штатные сборки и право тестера
- [OWNER_TASK_2026-12-10](OWNER_TASK_2026-12-10.md) — Sonar — исполнить доводку по проверке владельца (2026-12-10)
- [PACK_1](PACK_1.md) — Пакет правок 1 (2026-11-28)
- [PACK_2](PACK_2.md) — Пакет 2 — идеи владельца 2026-11-30 (Sonar)
- [PACK_3](PACK_3.md) — Пакет 3 — вход SoundCloud, плеер iPhone, ошибка на ПК (2026-11-30)
- [PAY_LEGAL_GAPS](PAY_LEGAL_GAPS.md) — Оплата через Platega: чего не хватает в юр-текстах сайта
- [PC_POLISH](PC_POLISH.md) — ПК: доводка вида после проверки владельца (2026-11-28)
- [PLATFORMS](PLATFORMS.md) — Sonar — iOS, Android и Windows: что где
- [PLAYER_D4](PLAYER_D4.md) — Плеер iPhone: вид «Д4» (спека, решение владельца 2026-12-15) (13)
- [PLAYER_D4_PROMPT](PLAYER_D4_PROMPT.md) — Задание агенту: плеер iPhone «Д4» (вставить в новую сессию целиком)
- [POLISH_PROMPT](POLISH_PROMPT.md) — Доводка после проверки — задание (2026-11-19)
- [PRE_SERVER_PROMPT](PRE_SERVER_PROMPT.md) — Задание: что делаем, пока нет сервера (2026-11-24)
- [PSEUDOCODE](PSEUDOCODE.md) — Sonar — псевдокод ключевых частей
- [REDESIGN_PROMPT](REDESIGN_PROMPT.md) — Промпт для Claude Design — новый дизайн Sonar с нуля
- [RELEASE_1.0](RELEASE_1.0.md) — До 1.0.0 (2026-12-12)
- [RELEASE_1_1_1_BASELINE_2026-12-19](RELEASE_1_1_1_BASELINE_2026-12-19.md) — Sonar: опорные сборки 1.1.1 и подготовка следующего обновления
- [RELEASE_CANDIDATES](RELEASE_CANDIDATES.md) — Новый выпуск Sonar: три платформы в боте
- [RELEASE_DATES](RELEASE_DATES.md) — Выпуск по дате и ручной выбор
- [RELEASE_GATES](RELEASE_GATES.md) — Разделение проверки и пользовательского выпуска Sonar
- [RELEASE_PLAN](RELEASE_PLAN.md) — План полного релиза (решение владельца 2026-12-10)
- [RELIABILITY_7](RELIABILITY_7.md) — Sonar — безопасность выпусков и устойчивость приложения
- [RELIABILITY_NEXT](RELIABILITY_NEXT.md) — Продолжение работы над надёжностью Sonar
- [REVIEW_2026_12_16](REVIEW_2026_12_16.md) — Sonar 1.0.1 · проверка 16 декабря
- [ROADMAP](ROADMAP.md) — Sonar — план (31)
- [ROOMS](ROOMS.md) — Комнаты совместного прослушивания
- [ROOMS_MEASURE](ROOMS_MEASURE.md) — Замер синхронизации комнат (ROOMS.md §4.1)
- [SELFBOT_PROMPT](SELFBOT_PROMPT.md) — Задание: selfbot переходит на Sonar (2026-11-25)
- [SERVER_DIAG](SERVER_DIAG.md) — Диагностика доступности `try-sonar.ru` — отчёт
- [SERVER_DIAG_PROMPT](SERVER_DIAG_PROMPT.md) — Задание: диагностика доступности сервера Sonar (`try-sonar.ru`)
- [SERVER_PROMPT](SERVER_PROMPT.md) — Задание: сервер на Velt и клиенты на нём (2026-11-25)
- [SETTINGS](SETTINGS.md) — Sonar — каталог настроек
- [SETTINGS_NEXT](SETTINGS_NEXT.md) — Настройки ПК — что подсмотрели у референса (скрины владельца 2026-11-18)
- [SETTINGS_PROFILE](SETTINGS_PROFILE.md) — Профиль настроек Sonar
- [SETTINGS_PROFILE_V2](SETTINGS_PROFILE_V2.md) — Sonar: полный файл настроек клиента
- [SITE](SITE.md) — Сайт Sonar — `try-sonar.ru` (спека, 2026-11-18)
- [SITE_PROFILE](SITE_PROFILE.md) — Сайт: профиль `/@username`, 404 и подготовка друзей (2026-11-28)
- [SONAR_1_2_0](SONAR_1_2_0.md) — Sonar 1.2.0 · Плеер, клипы и переходы
- [SONAR_1_2_0_EXECUTION](SONAR_1_2_0_EXECUTION.md) — Sonar 1.2.0: план работ и проверки
- [SONAR_ANDROID_BLEND_SEEK_HANDOFF](SONAR_ANDROID_BLEND_SEEK_HANDOFF.md) — Android: не отдавать переход молчащему деку
- [SONAR_ANDROID_COVER_TAP_2026-12-20](SONAR_ANDROID_COVER_TAP_2026-12-20.md) — Android: тап по обложке как кнопка паузы
- [SONAR_ANDROID_MATTE_PLAYER_FOOTER](SONAR_ANDROID_MATTE_PLAYER_FOOTER.md) — Android: матовые плашки, следующий трек под шкалой и качество в меню
- [SONAR_ANDROID_RELATIVE_TIMELINE_SCRUB](SONAR_ANDROID_RELATIVE_TIMELINE_SCRUB.md) — Android: относительная перемотка таймлайна
- [SONAR_ANDROID_SC_MANUAL_2026-12-20](SONAR_ANDROID_SC_MANUAL_2026-12-20.md) — Android: ручное подключение SoundCloud
- [SONAR_ANDROID_SOUNDCLOUD_GOOGLE_2026-12-20](SONAR_ANDROID_SOUNDCLOUD_GOOGLE_2026-12-20.md) — Android: вход в SoundCloud через Google
- [SONAR_AUDIT_FIXES_2026-12-19](SONAR_AUDIT_FIXES_2026-12-19.md) — Sonar 1.2.0: исправления по аудиту 19 декабря
- [SONAR_BLEND_SPEED_BOUNDARY](SONAR_BLEND_SPEED_BOUNDARY.md) — Скорость Sonar на границе сведения
- [SONAR_BUGS_2026-12-20](SONAR_BUGS_2026-12-20.md) — Sonar · ошибки и недочёты шести компонентов
- [SONAR_CONTRIBUTING](SONAR_CONTRIBUTING.md) — Рабочий порядок Sonar
- [SONAR_DEV_DIFF_2026-12-19](SONAR_DEV_DIFF_2026-12-19.md) — Sonar: подтверждённые отставания спецификаций в dev
- [SONAR_EXECUTION_LEDGER](SONAR_EXECUTION_LEDGER.md) — Реестр исполнения спецификаций Sonar
- [SONAR_HANDOFF_2026-12-19_PLAN](SONAR_HANDOFF_2026-12-19_PLAN.md) — Sonar: доводка после параллельных сессий
- [SONAR_IOS_BLEND_SEEK_HANDOFF](SONAR_IOS_BLEND_SEEK_HANDOFF.md) — iOS: надежная подготовка второго трека
- [SONAR_IOS_IMMEDIATE_COVER_PAUSE](SONAR_IOS_IMMEDIATE_COVER_PAUSE.md) — iPhone: тап по обложке как кнопка паузы
- [SONAR_IOS_MATTE_PLAYER](SONAR_IOS_MATTE_PLAYER.md) — iPhone: матовые капсулы, «Далее» и качество в меню
- [SONAR_IOS_RELATIVE_TIMELINE_SCRUB](SONAR_IOS_RELATIVE_TIMELINE_SCRUB.md) — iOS: относительная перемотка в полном плеере
- [SONAR_LIBRARY_HOME_IOS_VERSIONS](SONAR_LIBRARY_HOME_IOS_VERSIONS.md) — Sonar · Главная Windows, первые артисты и новизна Sonar Mix
- [SONAR_MOBILE_MATTE_PLAYER_2026-12-20](SONAR_MOBILE_MATTE_PLAYER_2026-12-20.md) — Sonar: матовый футер и очередь в полном плеере
- [SONAR_MOBILE_PLAYLIST_SCROLL_2026-12-20](SONAR_MOBILE_PLAYLIST_SCROLL_2026-12-20.md) — Любимые и плейлисты, прокрутка и меню. Пятая волна · IOS-07 / MPL-04, плавающие кнопки iPhone.
- [SONAR_PARALLEL_PLAYER_MIX_DEEP](SONAR_PARALLEL_PLAYER_MIX_DEEP.md) — Sonar · Общее задание для параллельной реализации
- [SONAR_REBORN](SONAR_REBORN.md) — Sonar Reborn · Сообщество, комнаты, поиск и Моя волна
- [SONAR_PROMOTIONS](SONAR_PROMOTIONS.md) — независимый план и приемка кодов скидки на собственную подписку
- [SONAR_SPEC_RECHECK_2026-12-19](SONAR_SPEC_RECHECK_2026-12-19.md) — Sonar: повторная сверка спецификаций, 19 декабря
- [SONAR_WINDOWS_BLEND_SEEK_HANDOFF](SONAR_WINDOWS_BLEND_SEEK_HANDOFF.md) — Windows Sonar: передача трека после реального старта
- [SONAR_WINDOWS_HOME_CLIPS_FOLLOWUP](SONAR_WINDOWS_HOME_CLIPS_FOLLOWUP.md) — Sonar Windows · Главная, полный плеер и поиск клипов
- [SONAR_WINDOWS_HOME_MIX_DATA](SONAR_WINDOWS_HOME_MIX_DATA.md) — Windows · источники Sonar Mix и длина «Для тебя»
- [SONAR_WINDOWS_HOME_POLISH_475](SONAR_WINDOWS_HOME_POLISH_475.md) — Windows: полировка Главной и плеера по сборке 475
- [SONAR_WINDOWS_PLAYER_UI_2026-12-20](SONAR_WINDOWS_PLAYER_UI_2026-12-20.md) — Windows: полный плеер, клипы и главная · 20.12.2026
- [SPACE_SHARE_PROMPT](SPACE_SHARE_PROMPT.md) — Задание: ползунок скорости без лагов, пространство 1D–16D, «Поделиться» через сайт
- [SPEC](SPEC.md) — Sonar — техническая спецификация
- [SPEC_WORKFLOW](SPEC_WORKFLOW.md) — Как передавать анализ следующей модели
- [STARTUP_ENVIRONMENT](STARTUP_ENVIRONMENT.md) — Проверка переменных при запуске сервера
- [Sonar_1.0.1_prompt](Sonar_1.0.1_prompt.md) — Sonar 1.0.1. Полное расследование и исправление обрыва звука
- [TASTE_AUTO](TASTE_AUTO.md) — Вкус сам: оттенки из статистики (ПК и iPhone, 2026-11-28)
- [TASTE_ROOMS_PROMPT](TASTE_ROOMS_PROMPT.md) — Задание: вкус по артистам, превью EQ, таймер сна, плашка сервиса, комнаты и личные сообщения
- [TEST_TOPUP](TEST_TOPUP.md) — Проверочное пополнение на выбранную сумму и сверка СБП Platega
- [TITLE_SPLIT](TITLE_SPLIT.md) — Перезаливы: «АРТИСТ - ТРЕК» в названии — спецификация
- [TRACK_LINKS_AND_SOUND_COPY](TRACK_LINKS_AND_SOUND_COPY.md) — Обсуждение · Страница трека и компактное меню звука
- [TRACK_TEMPO_AND_FADE](TRACK_TEMPO_AND_FADE.md) — В темпе трека · идея для обсуждения
- [TZ](TZ.md) — Sonar — техническое задание
- [UPDATE_CHANNELS](UPDATE_CHANNELS.md) — Каналы обновлений Sonar (с 1.2.0)
- [UPDATE_SIGNING](UPDATE_SIGNING.md) — Подписанная лента обновлений
- [WAVE](WAVE.md) — Моя волна 2 — спека доработки (Windows-клиент, локально)
- [WAVE_ARTIST_REPEATS](WAVE_ARTIST_REPEATS.md) — Моя волна · Повторы исполнителей
- [WEB_ACCOUNT](WEB_ACCOUNT.md) — Веб-аккаунт, поддержка с кодом лога, каналы сборок, скрытая админка (2026-12-07)
- [WINDOWS_BUILD_INBOX](WINDOWS_BUILD_INBOX.md) — Подписанный кандидат Windows для обычного списка «Сборки»
- [WINDOWS_CLIP_LYRICS_UI](WINDOWS_CLIP_LYRICS_UI.md) — Windows · Клип с текстом и меню плеера
- [WINDOWS_CLIP_SEARCH_WITHOUT_KEY](WINDOWS_CLIP_SEARCH_WITHOUT_KEY.md) — Поиск клипов без ключа Google на Windows
- [WINDOWS_PLAYER_PALETTE_AND_CLIPS_SPEC](WINDOWS_PLAYER_PALETTE_AND_CLIPS_SPEC.md) — Windows · Палитра полноэкранного плеера, лайк, клипы и видеофон
- [2026-12-05-vpn](posts/2026-12-05-vpn.md) — 2026-12-05-vpn
- [2026-12-13-1.0.0](posts/2026-12-13-1.0.0.md) — 2026-12-13-1.0.0
- [TEMPLATE-release](posts/TEMPLATE-release.md) — TEMPLATE-release
