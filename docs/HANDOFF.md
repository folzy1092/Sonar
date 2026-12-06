# Передача 2026-12-06 (облако, утро) → ветка `claude/gracious-gauss-ltab0l`, НЕ в `main`

Ветка включает `claude/trusting-meitner-shhacu` (влита первым делом) — влить в `main` её одну. Рабочее дерево ПК владельца
не трогали: `*/app.ts`, `*/pack2.ts`, профиль друга, новинки, `store/sync.rs`, iOS Friends, `Strings+Windows*.swift`.

- `24b7a4e` Э6 ПК ✅: все оставшиеся настройки без «—» (53 строки, 5 языков; `settings-catalog.ts` тоже), скелетоны в
  «Оттенках» и «Наушниках». **Не тронуты** строки из `app.ts` / `pack2.ts`: 4 в Headphones (AutoEq), 2 в Notifications,
  «{label} — скоро» (Choice / Cards / Select) — доделать после коммита владельца.
- Э7 хвосты iPhone ✅: «Найти дубли» в Любимых (`DupesSource`, `LibraryStore.removeLikedAt` / `restoreLiked`, остаётся
  ранняя копия как ПК — `DupeGroup.indices`), `TrackCache.remove` при смене «Играть из» и при синке `sources`, ряд
  «Исполнители» на офлайн-главной.
- Э6 iPhone ✅: Главная, плеер, «Вместе», настройки без «—» (94 строки); новые ключи — `Core/I18n/Strings+Wording.swift`
  (последним в `I18n.swift`, перебивает Windows-словари), скелетон `DesignSystem/Components/SkeletonLines.swift`.
- Ревью `sonar-reviewer`: 2 Must (сборка `scanKey`, тест строк) и Should 1–4 внесены (`26ff429`). Не делали (nit): одна
  ячейка отмены на все удаления в Любимых; `TrackCache.remove` во время дописи; тексты ПК и iPhone во «Вкусе» разошлись
  («Включать реже?» / «Ставить реже?») — свести; скелетон без порога 100 мс; строки iPhone мимо `t()` (`HintCard`,
  `PlayerCard(footer:)`, голые `Text("…")` в AudioSettings, SigningPair, FullPlayer:1622) — не переводятся, так было и раньше.
- **После слияния:** `cd ios/scripts && node gen-i18n.mjs` (ключи ПК поменялись; старые со «—» в `Strings+Windows*` iPhone
  уже не зовёт). CI iOS — `gh run list --branch claude/gracious-gauss-ltab0l --workflow ios.yml`, на `26ff429` зелёный (сборка и
  все тесты; на `8cbf156` был красный — `scanKey`, починено).

# Передача 2026-12-05 → `docs/FIXES_PROMPT.md` (оркестр), остановились после Э1а

Оркестр: Opus думает, `sonar-coder` пишет, `sonar-reviewer` в конце этапа. Порядок: Э0 → Э1 → Э1а → Э3 → Э4 → Э5 → Э5а →
Э5б → Э5в → Э7 → Э8 → Э6. Остановились по просьбе владельца (кончаются лимиты).

- **Э0** ✅ `11638e9f`: альбомы и подписки едут ПК ↔ iPhone (строка `like` с карточкой `album` / `artist`, общий пример
  `windows/src/lib/like-sync.fixture.json`, старые лайки ПК переотправляются один раз — `bump_like_cards`). Swift — только CI.
- **Э1** ✅ `59fa6d56`: заглушки картинок профиля в pull (`blobs=1`, `GET /api/sync/blob/<sha>` с Range), snapshot
  страницами, push и прослушивания телами ≤ 16 КБ (ПК и iPhone), докачка картинок кусками с повтором, живые сессии APIClient
  гаснут в офлайне. Правки второго ревью (iPhone п. 2, 3, 6, 9, 11–13; ПК — прослушивания, докачка отдельной задачей)
  внесены в этот же коммит, **повторно ревьюер их не смотрел** — первым делом следующей сессии: `sonar-reviewer` на
  `59fa6d56` (особенно `SyncEngine.swift`: курсор после `takeAll`, `.part`-докачка, резка прослушиваний по `playedAt`).
- **Э1а** частично ✅ `be14386d`: HTTP поднимается заново при живом боте, причины старта / остановки и RSS в журнале,
  `rss_mb` в `/api/status`, админка «Сервер»; SERVER_DIAG §7 (внешний монитор); черновик поста
  `docs/posts/2026-12-05-vpn.md`. **Не сделано:** п. 3 (задержки event loop в журнале за часы жалоб — нужен журнал
  сервера от владельца), п. 5 (запасной домен `try-sonar.online` — ждём ответ владельца, что это и куда смотрит).
- CI после пуша `be14386d` — проверить `gh run list` (iOS собирается только там). Красный — чинить до Э3.
- Полный `pytest` на Windows даёт 5 падений + 2 ошибки в `test_api_site` / `test_list_shares` / `test_shares`
  (кодировка и переменная окружения длиннее 32 КБ) — на CI их нет, не наши.
- Владельцу: `/update` сервера (Э1, Э1а); завести внешний монитор по SERVER_DIAG §7; пост из `docs/posts/` — опубликовать
  сам; ответить про `try-sonar.online`.
- **Следующий шаг:** ревью `59fa6d56` → Э1а п. 3 и 5 (по ответам) → Э3 (нужен лог ПК после вылета из аккаунта).
- **Мелкие баги по одному (одиночный агент, 2026-12-05):**
  - Э5г п. 4 ✅: плитки «Позиция вкладок» — `placeTiles` в `lib/settings-open.ts` (всегда четыре, у чёлки и заголовка гаснут),
    блок пересобирается `{#key style}`. В Vite баг не повторился (DOM цел), причина — перекладка настроек в `column-count: 2`
    при смене стиля; проверить у владельца в собранном Sonar.
  - Э5б §4 ✅: экран блокировки iPhone — скорость по `timeControlStatus` слышимого дека (`Playback/LockScreenClock.swift`
    + тест), `playbackState`, при сведении время у громкого дека. Вживую — только у владельца.
  - Э5в §3 п. 1–3 ✅ (кроме кнопки «Вернуть» в тосте): резерв по сбою потока — только со второй неудачной попытки и не
    по сети (`may_fall_back` / `is_network` в `providers/unplayable.rs` = iPhone `FallbackGate`), замена от сбоя не
    держится между запусками трека, тост «Играет из {to}: {from} не отдал поток». Ревью: принято без правки — прогрев
    следующего трека (`stream_url` без `broken`) снимает замену от сбоя, у трека с повтором самого себя перемотка пойдёт
    в свой поток. Пп. 4–5 (шаг «поток» в «Проверке сервисов», лог у владельца) не делались.
  - Э8 п. 3 ✅: бот понимает `start=report` (`start_action` / `start_report` в `bot/handlers.py`): привязанным — сразу
    «Баг / Идея», гостю — экран «Привяжи аккаунт» (`S.report_guest`). Возврата к обращению после входа нет. Тест
    `tests/test_bot_start.py` сверяет все `SonarMusicApp?start=` в сайте, ПК и iPhone с обработчиком.
  - **Сессия 2026-12-05 (вечер, один агент):** CI iOS `fc6f0686` был красным из-за теста, `e2a73176` зелёный.
    Э5в §3 п. 2 и 4 ✅: «Вернуть» в тосте резерва после сбоя (ПК `canReturn` + `returnOwn`, iPhone `FallbackNotice.canReturn`
    + `PlaybackEngine.returnOwn`), замена после сбоя не пишется в кэш треков под ref трека (`routed_after_failure`), правило
    `keeps_route` = iPhone `FallbackGate.keepsRoute`; шаг «поток» в «Проверке сервисов» (`check_verdict` = `ServiceChecker.verdict`,
    до трёх треков, сбой — только `Failed`).
    Ревью `59fa6d56` ✅ (замечания ревьюера внесены): резка прослушиваний не теряет серию с одной меткой со второго
    элемента пачки, докачка картинок не двигает курсор pull (`apply(moveCursor:)`), сиротские `.part` чистятся, кусок
    не той длины отвергается, повтор куска — с паузой. Не делали (nit): перезапуск `fetchBlobs` для заглушек с последних
    страниц, отмена `blobTask` при выходе, ПК — 416 в докачке.
    Э5б §2 пп. 3–4 ✅ (iPhone): ссылки Spotify / YouTube / Apple — порт `links.rs` в `Links.swift` (тесты те же),
    `resolveLink` как ПК (трек Spotify / YouTube — пока отказ, как на ПК; спека хочет двойника через `MusicCore+Share` —
    не сделано, нет загрузки трека Spotify по id), ссылка в поиске — одна карточка с «Играть», без чипов.
    Э5б §1 ✅ (iPhone, проверено только CI): `player.wave_why` выкл. по умолчанию (ПК и iPhone); строка текста под
    названием схлопывается, если текста нет; колонка под обложкой по её краю (`CoverColumn`); транспорт — равный видимый
    шаг между значками (`transportSpacing`); точка под ⟲ в 2.5 pt; «Т» без текста — неактивна; «Далее» — `CappedWidth`.
    ПК: равные шаги уже были (`gap: 22px`), теста раскладки на ПК нет.
    Э5б §3 ✅ (кроме п. 7–8): с клавиатурой нижняя панель iPhone прячется целиком (`RootView` `barGone`), под ней —
    затемнение `BottomFade` (высота по правилу `BottomChrome.isCollapsed`); круги свёрнутой панели — сплошные; полоска
    «Линия» мини-плеера — внутри капсулы (iPhone и ПК `.line-track`); бегущая строка — края 12 pt; «Ключ API» без связи —
    строка «Повторить», кнопки неактивны (`serverDown` по `APIError` network + офлайн-режим); «Что нового» беты на сервере
    — `builds.beta_lines` (без `fix:`, служебных, ≤ 5; описание из `changelog.json` — целиком). П. 7 (полный обход краёв)
    и п. 8 (лог экрана обновления — ждём от владельца) не делали.
    Э5б §5 ✅ (iPhone, проверено только CI): обложки — `Core/Images/ImageLoader.swift` (NSCache под размер, `URLCache.shared`,
    одна загрузка на ключ, неудачные не повторяются, офлайн — только кэш) + `CoverSize.swift` (зеркало ПК `cover-size.ts`),
    `CoverImage` — размер задаёт подложка, из памяти в том же кадре; подгрузка заранее `coverPrefetch` (15 строк вниз,
    очередь на 4 слота с вытеснением). Каскад убран со строк длинных списков, `Cascade` — ≤ 8 элементов, ≤ 150 мс; ПК
    `app.css` — то же. Не сделано: подгрузка вверх при прокрутке назад.
  - **Стоп по лимиту 2026-12-05 (Э5б закрыт, Э5в начат, НЕ закоммичен — лежит в рабочем дереве):**
    Э5в §1 (профиль друга, всё нажимается) — код готов, проверки ПК зелёные, сервер `-k pages_and_playlist` зелёный,
    ревью ещё не учтено: сервер `public_profile.py` (`likes_page`, `playlist_tracks`), `api/public.py` (`/public/users/{u}/likes`,
    `/playlists/{id}`), `tests/test_api_site.py`, `docs/API.md`; ПК `pages/profile/ProfileView.svelte`, `profile-clickable.test.ts`,
    `lib/public-profile.ts` (`publicTrack`), `lib/friends.svelte.ts`, `pages/SharedListPage.svelte` (`@ник/id`), `i18n/*/pack2.ts`;
    iPhone `Core/Account/Friends.swift`, `Features/Friends/FriendsScreens.swift`, `Strings+Windows*.swift` (gen-i18n).
    iPhone `SharedListScreen` / `ShareLinkClient.openProfileList` уже в `cb6fa2a4`.
    Э5в §2 (новинки пачкой) — ПК в процессе: `lib/release-groups.ts` + `.test.ts` + `.fixture.json` (зелёные),
    `lib/new-releases.svelte.ts` переведён на записи, `app/ReleasesBell.svelte`, `i18n/*/app.ts`; **красные 2 теста**
    `new-releases.test.ts` (строки 119, 136: `r.fresh = h.feed` → нужно `groupReleases(h.feed)`). Не сделано: синк памяти
    (убрать `notify.releases_seen` / `_toasted` из `LOCAL_SETTINGS` в `store/sync.rs`; iPhone — адаптер строкой JSON в
    `SettingsSyncAdapter`, как `wave.artist_prefs`), iPhone `ReleaseMath.group` + `ReleaseNotifier` + тест на общей фикстуре.
    Э5в §1 п. 2 — найдено мёртвое (починить по экрану): ПК `pages/social/ChatView.svelte:227-242` (вложения трек / плейлист /
    комната), `components/RecapCardBody.svelte:39-54`; iPhone `Features/Social/MessagesScreens.swift:199-202`,
    `Features/Community/GroupChatScreen.swift:177` (плейлист и комната не рисуются), `Features/Friends/FriendsScreens.swift:166`
    и `SuggestionCard.swift` (карточка предложения), `Features/Home/HomeServerViews.swift:50` («Продолжить с …»).
    CI iOS для `cb6fa2a4` на момент остановки шёл — проверить `gh run list --workflow ios.yml` (изоляция `openList` починена в `6f28c446`).
    Ревью Э5в §1 (учесть до коммита): сервер отдаёт `top_artists.ref = None` — исполнители не открываются (подставить ref из
    карточек или поиск по имени); `likes()` считает `count` с карточками без названия — «и ещё N» не исчезает; плейлист — сервер
    до 200 треков (не 1000) и своя подпись вместо «В ссылке первые…»; гонка `loadMore` при смене профиля (ПК); iPhone — у
    исполнителя брать `cover_url`, если нет `avatar_url`; пустой плейлист друга — пустое состояние, а не ошибка; в тест —
    блокировка, `private, no-store`, чужой совместный, `limit` ≤ 50.
  - Стоп по лимиту: все четыре пункта закоммичены. CI iOS `fc6f0686` (там же Swift из `f8f6205f`, его прогон отменён) на
    момент остановки шёл — проверить `gh run list`, красный — чинить первым.

> Старые передачи — `docs/HANDOFF_ARCHIVE.md` (только поиском).
