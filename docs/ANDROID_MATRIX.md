# Матрица паритета: iPhone → Android (срез 2026-12-10)

Эталон — `ios/Sonar/Features/*` и `ios/Sonar/Core/*`. Android — `android/app/src/main/java/com/folzy/sonar/` (248 файлов `.kt`).
Сверено с `docs/ANDROID_PARITY.md` и `docs/ANDROID.md` (этапы A0–A9). Состояние Android подтверждено поиском по коду.

Состояния: **есть** — компонент найден и покрывает функцию; **частично** — часть функции; **нет** — компонента нет;
**ограничение Android** — на платформе нет прямого аналога, указан ближайший вариант.
Все проверки «на устройстве» требуют физического телефона или эмулятора; зелёные юнит-тесты `testDebugUnitTest` проверкой на устройстве не считаются.
Пути Android — относительно `android/app/src/main/java/com/folzy/sonar/`, iPhone — относительно `ios/Sonar/`.

Общие критерии для всех строк: строки интерфейса через `t()` с переводом на en, uk, es, de, pl (`node android/scripts/gen-i18n.mjs`), запросы к серверу только через `core/account/ApiClient.kt`,
каждый сетевой вызов учитывает офлайн-режим (`core/offline/OfflineMode.kt`).

## 1. Ядро: каталог, воспроизведение, библиотека

| Функция iPhone | Компонент Android | Состояние | Зависимость | Критерий готовности | Как проверить |
|---|---|---|---|---|---|
| Модель трека, реестр сервисов (`Core/Models/Track.swift`, `ServiceRegistry.swift`) | `core/model/Track.kt`, `ServiceRegistry.kt` | есть | — | поля и ключи совпадают с iPhone | юнит-тесты `core/model` |
| SoundCloud: поиск, лайки, плейлисты, вход (`Core/Providers/SoundCloud.swift`, `SoundCloudRepair.swift`, `Features/Settings/CookieLoginSheet.swift`, `SoundCloudRelogin.swift`) | `core/providers/SoundCloud.kt`, `SoundCloudRepair.kt`, `SoundCloudSession.kt`, `features/settings/SoundCloudLogin.kt` (+`SoundCloudLoginAttempt.kt`, в работе, не закоммичено) | есть | аккаунт SoundCloud | вход, лайк, плейлисты загружаются, повторный вход при просрочке | вход на устройстве |
| Яндекс Музыка (`Providers/Yandex.swift`, `YandexLogin.swift`) | `core/providers/Yandex.kt`, `YandexLogin.kt` | есть | аккаунт Яндекса | вход, лайки, воспроизведение | на устройстве |
| YouTube Music (`Providers/YouTube.swift`, `YouTubeParse.swift`, `GVideo.swift`, `Features/Settings/YouTubeLoginSheet.swift`) | `core/providers/YouTube.kt`, `YouTubeParse.kt`, `GVideo.kt`, `MusicCoreYouTube.kt`, `features/settings/YouTubeLogin*.kt` | есть (Р4е-4, 2026-12-10); выбора качества в интерфейсе нет (нет экрана «Аудио») | аккаунт YouTube | вход, поиск, лайки, воспроизведение | на устройстве |
| Spotify (`Providers/Spotify*.swift`, `Features/Settings/SpotifyServiceSection.swift`) | `core/providers/Spotify*.kt`, `MusicCoreSpotify.kt`, `features/settings/SpotifyLogin*.kt` | есть (Р4е-4, 2026-12-10) | аккаунт Spotify | вход, плейлисты, воспроизведение с подписью «играет с SoundCloud» | на устройстве |
| Резервный сервис, «играет с …» (`Providers/Fallback.swift`, `MusicCore+Fallback.swift`) | `core/providers/Fallback.kt`, `FallbackAnnouncer.kt`, `MusicCoreFallback.kt` | есть | — | подпись и значок при подмене источника | юнит-тесты; на устройстве |
| Сопоставление треков, ссылки (`Matching.swift`, `Links.swift`) | `core/providers/Matching.kt`, `Links.kt` | есть | — | короткие ссылки SoundCloud раскрываются | юнит-тесты `Links` |
| Конвертация трека между сервисами (`Providers/Converter.swift`, `Features/Menus/ConvertSheet.swift`) | `core/providers/Converter.kt`, `features/menus/ConvertSheet.kt`, пункт в `ListToolsMenu.kt` | есть (Р4е-4); у пустого списка пункта нет | YouTube/Spotify на Android | «Конвертировать» из меню списка, как на iPhone | на устройстве |
| Тексты ошибок сервисов (`ServiceErrorText.swift`, `Core/Services/ServiceCheck.swift`, `Features/Settings/ServiceCheckCard.swift`) | `core/providers/ServiceErrorText.kt`; карточки проверки сервиса — `features/settings/ServiceCards.kt` | частично (нет `ServiceCheck`) | — | карточка «Проверить сервис» | на устройстве |
| Движок и очередь (`Playback/PlaybackEngine`, `Queue`) | `playback/PlayerController.kt`, `Queue.kt`, `QueueOps.kt`, `QueuePlayer.kt`, `QueueDrop.kt`, `PlaybackService.kt` (Media3) | есть | — | очередь, перетаскивание, повтор, перемешивание | на устройстве; `testDebugUnitTest` |
| Лист очереди (`Features/Player`) | `features/player/QueueSheet.kt` | есть | — | совпадает по действиям | на устройстве |
| Системные кнопки, экран блокировки (`Playback/RemoteControl`) | `playback/PlaybackService.kt` (MediaSession), уведомление MediaStyle | есть (кнопка ♥ в уведомлении — по `ANDROID.md`, на устройстве не проверена) | — | пауза, следующий, ♥ с экрана блокировки | на устройстве |
| Автопродолжение, волна (`Playback/Autoplay`, `MyWave`, `WaveCache`) | `playback/WaveDriver.kt`, `WaveQueue.kt`, `WaveCache.kt`, `playback/wave/*` | есть | — | волна догружает треки, настроение трека учитывается | на устройстве |
| Офлайн-воспроизведение (`Core/Offline/*`, `Features/Offline/*`) | `core/offline/*`, `features/offline/*`, `playback/OfflinePlayback.kt` | есть | — | офлайн-режим скрывает недоступное | режим «в самолёте» |
| Загрузки, автоскачивание Любимых (`Core/Storage/DownloadStore.swift`, `LikedAutoDownload.swift`, `DownloadPlan.swift`) | `core/downloads/*` | есть | — | скачать, удалить, автоскачивание | на устройстве |
| Режим «в дорогу» (`Core/Storage/TravelSet.swift`) | есть (Р4г) `core/storage/TravelSet.kt`, `TravelSetRow.kt` | есть | — | набор для поездки скачивается одной кнопкой | на устройстве |
| Кэш треков (`TrackCache.swift`) | `core/downloads/*` (общий механизм); отдельного кэша прослушанного нет | частично | — | лимит кэша в «Хранилище» | экран «Хранилище» |

## 2. Звук и сведение

| Функция iPhone | Компонент Android | Состояние | Зависимость | Критерий готовности | Как проверить |
|---|---|---|---|---|---|
| Эквалайзер (`Core/Settings/EqualizerExtras.swift`, `Playback/SoundFX`) | `features/player/EqualizerSheet.kt`, `EqualizerCurve.kt`, `playback/SoundFx.kt`, `playback/fx/Equalizer.kt`, `EqMath.kt` | есть | — | кривая, пресеты, сохранение | на устройстве |
| Скорость, высота тона, «Звук» (`FullPlayer` лист скорости) | `features/player/SoundSheet.kt`, `DrumRuler.kt` | есть | — | 0.75–2, линейка | на устройстве |
| Пространство, реверберация (`Playback/Space`) | нет | нет | `AudioProcessor` Media3 | ползунок «Пространство» | на слух |
| Эквалайзер наушников, AutoEq (`Playback/HeadphoneEQ`) | нет; в `core/sync/SyncModels.kt` только поле | нет | — | профиль по модели наушников | на слух |
| Свой звук трека (`Features/Player/OwnSoundChip.swift`, `Core/Library/TrackSound.swift`) | `core/sync/TrackSoundSync.kt` (синхронизация); интерфейса нет | частично | — | чип «свой звук» в плеере | на устройстве |
| Таймер сна (`Features/Player/SleepTimerSheet.swift`) | `playback/SleepTimer.kt`, `ServiceSleep.kt`, `features/player/SleepTimerSheet.kt` (блок в листе «Звук», пункт в меню играющего трека) | есть (Р4а, 2026-12-10) | — | лист таймера, остановка по времени и «после трека» | на устройстве: затухание, фон, выключенный экран |
| Сведение треков, набор в сет (`Core/Blend/*`, `Features/Player/BlendSheet.swift`, `SetBuilderSheet.swift`, `Playback/BlendDeck*`) | `core/blend/*`, `playback/blend/*` (второй ExoPlayer + `BlendDeckDsp`), `features/player/blend/*` | есть (Р4е-5, 2026-12-11); нет журнала сведения и режима «HLS только громкость», вместо плашки «Открыть» — тост | свой микшер, два декодера | «Свести в сет» с кривыми и темпом | на слух; журнал сборки |
| Анализ треков (BPM, тональность, FFT) (`BlendAnalyzer`, `BlendFFT`, `BlendKey`) | `core/blend/BlendAnalyzer.kt` и соседи, `playback/blend/BlendAnalysisHub.kt` (MediaCodec) | есть (2026-12-11) | сведение | анализ в фоне | юнит-тесты на тестовых аудио |
| Громкость: нормализация (`BlendLoudness`) | `core/blend/BlendLoudness.kt` (расчёт есть) | частично: к плееру не подключена | — | ровная громкость между треками | на слух |
| Настроения треков (`Core/Library/TrackMoods.swift`, `Features/Menus/TrackMoodsSheet.swift`) | `playback/wave/TrackMoods.kt`, `core/storage/LibraryStore.kt` (хранение); листа настроения в меню трека не найдено | частично | — | выбор настроения из меню трека | на устройстве |

## 3. Плеер, тексты, поделиться

| Функция iPhone | Компонент Android | Состояние | Зависимость | Критерий готовности | Как проверить |
|---|---|---|---|---|---|
| Полный плеер, мини-плеер (`Features/Player/FullPlayerView.swift`, `MiniPlayer.swift`, `MiniStyle.swift`, `PlayerCompact`, `ControlsLayout`, `PlayerSlider`, `PlayerToast`, `PlayerToggle`) | `features/player/FullPlayerScreen.kt`, `FullPlayerParts.kt`, `PlayerControls.kt`, `PlayerCover.kt`, `PlayerSlider.kt`, `app/root/MiniPlayer.kt` | есть; настройка вида мини-плеера (`MiniPlayerSettingsView`) не найдена | — | раскладка совпадает с iPhone | скриншот рядом |
| Жесты по треку (`TrackGestures.swift`) | не найдено в `features/player` | нет | — | свайп по обложке, по строке | на устройстве |
| Тексты песен, подсветка слов (`Core/Lyrics/*`, `LyricsView.swift`, `LyricsMenuSheet.swift`) | `core/lyrics/*`, `features/player/LyricsPane.kt` (караоке `KaraokeText`), `LyricsMenu.kt`, `LyricsGenius.kt` | есть | lrclib, Genius | синхронизированные строки, поиск текста | на устройстве |
| Перевод текста, аннотации, анимация (`LyricsTranslate`, `LyricsAnnotations`, `LyricsMotion`, `ReuploadDisplay`) | нет | нет | — | перевод строки, примечания | на устройстве |
| Карточка с цитатой (`LyricCardSheet`, `LyricCardArt`, `Core/Share/LyricCardLayout.swift`) | нет | нет | — | картинка-цитата для «Поделиться» | на устройстве |
| Ссылки «Поделиться» треком и списком (`Core/Share/ShareLinkClient`, `ShareLinkCodec`, `ListShare`, `Features/Library/ListShareButton.swift`) | `core/share/ShareLink.kt` (кодек — порт ПК, сверка с `site/src/lib/share-link.fixture.json`; быстрый код 1,5 с, кэш по аккаунту), «Поделиться» и «Копировать ссылку» в `TrackMenuHost.kt` (2026-12-10); ссылок на список нет | трек — есть, список — нет | `server/sonar/shares.py` | короткая ссылка `try-sonar.ru`, открытие внутри приложения | отправить и открыть |
| Сохранить обложку (`Core/Share/CoverSave.swift`, `Features/Menus/CoverSaveAction.swift`) | `core/share/CoverSave.kt`, `features/menus/CoverSaveAction.kt` (MediaStore `Pictures/Sonar`) | есть (Р4а, 2026-12-10) | — | пункт «Скачать обложку» | на устройстве, Android 8–9 — разрешение |
| Меню трека, источник трека (`Features/Menus/TrackSheet.swift`, `TrackSourceSheet.swift`) | `features/menus/TrackSheet.kt`, `TrackMenuHost.kt`, `TrackMenuLogic.kt`; `core/library/TrackSource.kt` | есть (лист «Источник» не найден) | — | пункты меню совпадают | сверить список пунктов |
| Пульт ПК, обмен по Wi-Fi (`Core/Remote/*`, `Features/Player/RemotePlayerView.swift`, `DevicePickerSheet`, `LANSyncCard`, `PCFilesCard`) | `core/remote/*` (`NsdRemoteBrowser`, `RemoteController`, `LANSyncTransport`, `PCFileTransfer`) | есть (Р4е-5, 2026-12-11) | ПК в одной сети | выбор устройства, управление, файлы | ПК и телефон в одной сети |
| Передача очереди между устройствами (`Core/Account/QueueHandoff.swift`) | `core/home/HomeServer.kt`, `features/home/HomeServerSection.kt` | есть | сервер | «продолжить с другого устройства» | два устройства |
| «Сейчас играет» на сервер (`Core/Account/NowPush.swift`) | `core/account/NowPush.kt` | есть | — | друзья и `/oauth/now` видят трек | запрос `/oauth/now` |

## 4. Главная, поиск, библиотека

| Функция iPhone | Компонент Android | Состояние | Зависимость | Критерий готовности | Как проверить |
|---|---|---|---|---|---|
| Главная, лента (`Features/Home/HomeView.swift`, `Core/Home/HomeFeed.swift`) | `features/home/HomeScreen.kt`, `HomeCards.kt`, `HomeLogic.kt`, `core/home/HomeFeed.kt` | есть | — | блоки и порядок совпадают | сравнение экранов |
| Поле «Sonar» (`SonarField.swift`, `FieldFrame.swift`) | `features/home/SonarField.kt`, `FieldFrame.kt` | есть | — | анимация поля | на устройстве |
| Режим волны (`WaveModeSheet.swift`) | `features/home/WaveModeSheet.kt` | есть | — | выбор режима | на устройстве |
| Серверные блоки главной (`HomeServerViews.swift`, `Core/Home/HomeServer.swift`) | `features/home/HomeServerSection.kt`, `core/home/HomeServer.kt` | есть | сервер | блоки с сервера | на устройстве |
| Капсула дня, дуэт-микс (`Core/Home/DailyCapsule.swift`, `Core/Library/DuoMix.swift`) | `core/home/DailyCapsule.kt` (упоминание `DuoMix`) | частично: дуэт-микс интерфейса не найден | друзья | — | на устройстве |
| Новые релизы (`Core/Home/Releases.swift`, `MusicCore+Releases.swift`) | `core/home/Releases.kt` | есть | — | список релизов | на устройстве |
| Поиск и подсказки (`Features/Search/SearchView.swift`, `Core/Search/Autocomplete.swift`) | `features/search/*`, `core/search/Autocomplete.kt` | есть | — | подсказки, история | на устройстве |
| Библиотека, вкладки (`Features/Library/LibraryView.swift`) | `features/library/LibraryScreen.kt`, `LibraryTab.kt`, `LibraryBar.kt`, `LikedScreen.kt`, `DownloadedScreen` (в `offline`) | есть | — | вкладки и сортировка | на устройстве |
| Плейлисты Sonar, правка, копия (`PlaylistScreen.swift`, `SonarPlaylistViews.swift`, `Core/Library/PlaylistCopy.swift`, `Core/Storage/PlaylistStore.swift`) | `features/library/PlaylistScreen.kt`, `PlaylistCopy.kt`, `AddToPlaylistSheet.kt`, `core/storage/PlaylistStore.kt` | есть | — | создать, добавить, копировать | на устройстве |
| Плейлисты сервисов (`ServicePlaylistsBlock.swift`) | `features/library/ServicePlaylist*.kt`, `ServiceListsModel.kt` | есть | — | список по сервису | на устройстве |
| Исполнитель, альбом (`ArtistAlbumScreens.swift`, `Core/Library/ArtistPageCore.swift`, `ArtistPrefs`, `ArtistWalk`) | `features/library/ArtistScreen.kt`, `ArtistSections.kt`, `AlbumScreen.kt`, `core/library/ArtistPrefs.kt` | частично: «прогулки по исполнителям» (`ArtistWalk`) нет | — | страница исполнителя | на устройстве |
| Умные плейлисты (`Core/Smart/*`, `SmartEditorSheet.swift`, `SmartPlaylistScreen.swift`) | есть (Р4г) `core/smart/*`, `SmartEditorSheet.kt`, `SmartPlaylistScreen.kt`; без синка, как на iPhone | есть | — | правила, редактор, пересчёт | на устройстве |
| Поиск дублей (`DupeFinder.swift`, `DupesSheet.swift`) | `core/library/DupeFinder.kt`, `features/library/DupesSheet.kt` | есть (Р4в, 2026-12-10) | — | список дублей и слияние | на устройстве |
| Импорт плейлистов по ссылке (`Core/Import/*`, `ImportScreen.swift`) | `core/importer/*`, `features/library/ImportScreen.kt`, `ImportPlaylistsSheet.kt` | есть | — | вставить ссылку, получить плейлист | на устройстве |
| Экспорт плейлиста (`Core/Export/PlaylistExport.swift`, `ExportSheet.swift`) | `core/export/PlaylistExport.kt`, `features/library/ExportSheet.kt` | есть (Р4в, 2026-12-10); вместо листа «Поделиться» — системное «Сохранить как» | — | файл или текст из плейлиста | на устройстве |
| Общий плейлист по ссылке (`SharedListScreen.swift`, `SaveToMine.swift`) | `core/share/SharedList.kt`, `features/library/SharedListScreen.kt`, `SharedListSave.kt` | есть (Р4в, 2026-12-10); без плейлистов из профиля друзей (друзей на Android нет), https-ссылки без `autoVerify` (нет `assetlinks.json`) | `shares.py`, ссылка `try-sonar.ru` | открыть и сохранить к себе | по ссылке |
| Удалённые треки (`Core/Library/RemovedTracks.swift`) | `core/library/RemovedTracks.kt` | есть | — | подпись «удалено — возможно, по жалобе…» и значок ✕ | на устройстве |
| Обложки (`Core/Library/Covers.swift`, `Core/Images/*`) | `core/library/Covers.kt`, `ui/components/Cover.kt`, `Collage.kt` (Coil) | есть | — | коллаж, размеры | на устройстве |
| База и хранилище (`Core/Storage/LibraryDB.swift`, `LibraryStore.swift`, `PlayHistory.swift`) | `core/storage/LibraryDB.kt`, `LibraryStore.kt`, `core/history/PlayHistory.kt` | есть | — | миграции, история | юнит-тесты |

## 5. Аккаунт, синхронизация, социальное

| Функция iPhone | Компонент Android | Состояние | Зависимость | Критерий готовности | Как проверить |
|---|---|---|---|---|---|
| Вход и регистрация (`Features/Account/AuthGateView.swift`, `Core/Account/AccountStore.swift`) | `features/account/AuthGateScreen.kt`, `core/account/AccountStore.kt` | есть | бот Telegram | вход по коду | на устройстве |
| Сессия, ключи, Keychain (`SessionVault`, `KeychainSecrets`, `CredentialSync`) | `core/account/SessionVault.kt`, `CredentialSync.kt`, `core/storage/Secrets.kt` | есть | — | токены в защищённом хранилище | на устройстве |
| Бан (`AccountBan.swift`, `Strings+Ban`) | `core/account/BanInfo.kt` | есть | — | экран блокировки | тест с забаненным аккаунтом |
| Подтверждение входа с другого устройства (`ApproveLoginSheet.swift`) | `features/account/ApproveLoginSheet.kt`, `ApproveLoginLogic.kt`, `SonarActivity.kt` (ссылка `sonar://auth/<код>`), `core/account/AccountStore.kt` | есть (Р4б, 2026-12-10) | `GET /auth/link/{code}`, `POST …/approve`, `…/reject` | окно «Авторизация в аккаунт», «Разрешить» через 3 секунды | два устройства, настоящая ссылка |
| Устройства, безопасность (`DevicesView.swift`, `AccountSecurityView.swift`, `Core/Account/DeviceInfo.swift`) | `features/settings/AccountDevices.kt`, `AccountSettings.kt`, `core/account/DeviceInfo.kt` | частично: «Безопасность» отдельно не найдена | — | список устройств, выход | на устройстве |
| Приватность (`PrivacySettingsView.swift`, `Core/Account/Privacy.swift`) | `features/settings/PrivacyScreen.kt`, `core/account/Privacy.kt`, `core/sync/PrivacySync.kt` | есть (Р4б, 2026-12-10) | настройки `privacy.*` едут синком (`setting`), отдельного эндпоинта нет | выбор «кому» по разделам | на устройстве, обмен с сервером |
| Sonar Deep: подписка, места (`SonarDeepView.swift`, `DeepSeatsSection.swift`, `Core/Account/MySubscription`, `SonarDeep`, `DeepSeats`) | есть (Р4г) `SonarDeepScreen.kt`, `DeepSeatsSection.kt`, `core/account/SonarDeep.kt`, `DeepSeats.kt`; оплата — сайт `/pay` | есть | оплата за флагом | экран подписки, места | на устройстве |
| Синхронизация (`Core/Sync/*`) | `core/sync/*` (SyncEngine, Journal, Transport, PlaylistSync) | есть | сервер | лайки и плейлисты совпадают между устройствами | два устройства |
| Друзья, ЛС, группы (`Features/Friends/*`, `Features/Social/MessagesScreens.swift`, `Features/Community/*`, `Core/DM/*`, `Core/Community/*`, `Core/Account/Friends.swift`, `Inbox.swift`) | `core/social/*`, `core/dm/*`, `core/community/*`, `features/{friends,social,community}/*`, `app/SocialGraph.kt` | есть (Р4е-3, 2026-12-10); «Предложить другу» и «Пригласить» к меню не подключены | сервер `COMMUNITY`/`DM` | список друзей, диалог, группа | два аккаунта |
| «Совпадение вкусов» (`Core/Account/TasteMatch.swift`, `SuggestionCard`) | `features/settings/TasteScreen.kt` (мой вкус); сравнения с другом нет | частично | друзья | карточка совпадения | на устройстве |
| Комнаты (`Core/Rooms/*`, `Features/Social/RoomMeasureCard.swift`) | нет | есть 2026-12-11: ядро К1 `7e603b35`, живая связь и плеер К2 `031f0826`, экран, вход и тост К3 `1eb0a1b4`; замер `RoomMeasureCard` не перенесён (инструмент разработчика); на двух устройствах не проверено | серверные комнаты | совместное прослушивание | два устройства |
| Профиль, публичная страница (`Features/Profile/ProfileView.swift`, `Features/Social/SocialPreviewView.swift`) | только секция аккаунта в `features/settings/SettingsScreen.kt` | частично | — | профиль с аватаром, предпросмотр | на устройстве |
| Вебхуки, интеграции (`Core/Account/Webhooks.swift`) | `core/account/AccountAPI.kt`, `AccountStore.kt` (вызовы) | частично: экрана нет | — | настройка вебхука | на устройстве |
| Жалоба о сбое (`Features/Crash/CrashReportSheet.swift`, `Core/Diagnostics/*`) | `features/settings/ReportLog.kt`, `ReportLogSection.kt` | частично: нет перехвата падений и маркера | `POST /api/reports` | отправка журнала | на устройстве |

## 6. Статистика, настройки, обновление

| Функция iPhone | Компонент Android | Состояние | Зависимость | Критерий готовности | Как проверить |
|---|---|---|---|---|---|
| Статистика (`Core/Stats/ListeningStats.swift`, `PlayLog`) | `core/history/ListeningStats.kt`, `ListeningMeter.kt`, `PlayLog.kt`, `features/stats/StatsScreen.kt`, `StatsCharts.kt` | есть | — | числа совпадают с iPhone на одних данных | юнит-тесты |
| Итоги периода, Recap (`Features/Stats/Recap*`, `Core/Stats/Recap*`) | `features/stats/Recap*.kt`, `core/stats/Recap*.kt` | есть | — | карточки, музыка итогов | на устройстве |
| Настройки: поиск, разделы (`Features/Settings/*`, `Core/Settings/*`) | `features/settings/SettingsScreen.kt`, `SettingsKit.kt`, `SettingsToggles.kt` | частично: поиск по настройкам (`SettingsSearch`) и разделы «Вид», «Система» не найдены | `docs/SETTINGS.md` | все ключи каталога настроек | сверка со списком в каталоге |
| Значок приложения на выбор (`Core/Settings/AppIcon.swift`) | `core/appicon/AppIcon.kt`, `features/settings/AppIconScreen.kt`, 12 `activity-alias` в манифесте (по умолчанию — `.MainActivity` → `SonarActivity`) | есть (Р4е); на устройстве не проверено | иконки в `brand/` | выбор значка | на устройстве |
| Свои стили (`Core/Appearance/CustomStyles.swift`) | тема `ui/theme/*` | частично | — | свои цвета | на устройстве |
| Языки интерфейса (`Core/I18n/*`) | `core/i18n/I18n.kt`, `assets/i18n/*.json` | есть | — | en, uk, es, de, pl | переключить язык |
| Обновление, каналы (`Update/*`, `Features/Update/*`, `Features/Settings/UpdatesSettingsView.swift`) | `core/update/*`, `features/update/*` | есть; установка не проверена на устройстве (HANDOFF) | первый `android-build-N` | обновиться из приложения | на устройстве |
| Сборки / подписание (`Features/Settings/SigningPairView.swift`) | не нужно | ограничение Android | — | — | — |
| Первый запуск (спек `ONBOARDING.md`, `Features/Onboarding/*`, `Core/Onboarding/*`) | `core/onboarding/*` (ядро, стор, первый обмен), `features/onboarding/*` (шаги «аккаунт» и «сервис», предложение, подсказки `OnboardingTips*`), `app/root/RootScreen.kt`, кнопка «Показать подсказки снова» — `features/settings/ReportLogSection.kt` | есть (Р4д); на устройстве не проверено; подсказки `sync` нет на обоих (нет элемента), «Назад» на подсказке = «Дальше» | — | регистрация → сервис → подсказки; старый аккаунт — предложение | на устройстве |
| Сетевой слой, офлайн-флаг (`Net.configuration`) | `core/net/Http.kt`, `core/downloads/NetworkStatus.kt` | есть | — | офлайн блокирует сеть | режим «в самолёте» |

## 7. Платформенные возможности и ограничения Android

| Возможность iPhone | Что в iPhone | Ближайший вариант на Android | Состояние |
|---|---|---|---|
| CarPlay | `Playback` + сцена CarPlay | Android Auto: `MediaLibraryService` Media3 с деревом каталога | есть (Р4е): `PlaybackService` — `MediaLibraryService`, дерево Sonar Mix / Любимые / Плейлисты / Недавнее (`AutoBrowseTree.kt`, `AutoLibrary.kt`), медиатека — только Auto, системе и Ассистенту (`LibraryAccess.kt`); на DHU не проверено |
| Виджеты | `ios/SonarWidget` | Glance-виджет с ссылками `sonar://play/liked|wave|quick` | есть (Р4е): `features/widget/*` — 4×2, трек, ⏮ ⏯ ⏭, «Любимые / Sonar Mix / Капсула дня»; на устройстве не проверено |
| Live Activity / остров | ActivityKit (на iPhone тоже не сделан, FIXES Э5б п.4) | постоянное уведомление MediaStyle (уже есть) | ограничение Android |
| Siri, Shortcuts (`Core/Shortcuts/OpenWaveIntent.swift`, `PlayTarget.swift`) | App Intents | ярлыки приложения (`shortcuts.xml`) и App Actions / Google Assistant | есть (Р4е): динамические ярлыки `features/shortcuts/AppShortcuts.kt` (те же три), запуск ждёт поток первого запуска; App Actions нет |
| Значок приложения | `UIApplication.setAlternateIconName` | `activity-alias` с переключением компонента | есть (Р4е), см. раздел «Настройки» |
| Установка обновлений | TestFlight / IPA через CI | APK и `PackageInstaller` (`ApkInstaller.kt`) | есть, не проверено на устройстве |
| Фоновая работа | фоновое аудио | служба переднего плана `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (в манифесте есть) | есть |
| Системная кнопка «назад» | жест | обработка в `app/nav/Nav.kt` | есть |
| Горячие клавиши, оверлей, трей, Discord RPC, OBS (только ПК) | — | на Android не нужны | ограничение Android |
| Единый поиск, карта исполнителей, умные плейлисты, дубли, экспорт, локальные файлы (функции ПК, см. `ANDROID_PARITY.md` §2) | — | по решению владельца переносятся после iPhone | нет |
| Передача по воздуху (AirDrop, Handoff) | `QueueHandoff` через сервер | серверная передача очереди (уже есть); Nearby Share для файлов | частично |

## Сводка

Строк в матрице: 81 (разделы 1–6) плюс 11 строк раздела 7.
- Есть: 41.
- Частично: 14.
- Нет: 25 (в том числе закреплены за A9: YouTube Music, Spotify, сведение, пульт ПК, друзья/ЛС, значок приложения).
- Ограничение Android: 1 в разделах 1–6 (подписание сборок), ещё несколько в разделе 7 (Live Activity, горячие клавиши, оверлей, трей).

Главные пробелы вне A9, которые сейчас не запланированы ни в ANDROID.md, ни в ANDROID_PARITY.md: таймер сна, умные плейлисты, дубли, экспорт, общие ссылки и карточка-цитата, сохранение обложки, подтверждение входа, приватность, экран Sonar Deep, режим «в дорогу», перевод текста, «Пространство» и эквалайзер наушников.
Решение, в какой этап их включить, остаётся за владельцем (в режиме «только исправления» новые функции не добавляются).
