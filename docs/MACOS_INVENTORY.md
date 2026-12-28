# Инвентаризация исходного клиента 9e58b199

Дополнение к [реестру](MACOS_PARITY.md) от 28 декабря 2026. Здесь фиксируется исходная ревизия, итоговые статусы и результаты испытаний находятся в реестре. Имена настроек и команды — схема, без значений из профиля. Не все ключи видны пользователю. Есть внутренние отметки, флаги, миграции и устаревшие значения.

## Платформенные ветви Rust и внешние команды

Поиск по исходникам охватил 163 файла Rust, а также 678 файлов TS, Svelte и CSS вне тестов интерфейса и переводов. Номера строк относятся к `git show 9e58b199:windows/src-tauri/src/<путь>`. Учтены cfg, cfg!, cfg_attr, unix, Win32, платформенные команды и переменные пути.

| Файл | Строки | Проверки |
|---|---|---|
| account.rs | 174, 176, 179 | R-02, R-03 |
| app_icon.rs | 56, 59, 73 | M-17 |
| autostart.rs | 16, 20, 121, 127, 204 | M-01 |
| background.rs | 107, 131 | P-02, S-10 |
| calls.rs | 14, 33, 75 | S-12 |
| commands.rs | 1471, 1473, 1480, 1482, 1558, 2813, 2817, 2833, 2848, 2852, 2862, 2865, 2868 | M-02, M-14 |
| crashlog.rs | 365 | M-14, R-01 |
| downloads.rs | 399, 409, 421 | M-14, M-15 |
| glass.rs | 10, 22 | M-11 |
| hotkeys.rs | 20 | M-05 |
| launch_marker.rs | 30, 206, 211, 216, 223 | R-01 |
| lib.rs | 62, 179, 561 | M-18, M-02 |
| local/mod.rs | 84 | F-05 |
| local/queue.rs | 34, 45, 393, 398 | F-05 |
| login.rs | 57, 61 | M-13 |
| lyrics/genius.rs | 81, 87 | F-03 |
| main.rs | 2 | AU-01 |
| media.rs | 15, 19, 31, 47, 49, 74 | M-03, M-04 |
| monitors.rs | 205, 210, 215 | M-09 |
| placement.rs | 117 | M-08 |
| thumbbar.rs | 13, 14, 15, 16, 17, 21 | M-02 |
| track_cache/storage_map.rs | 11, 17 | F-04 |
| track_cache.rs | 688 | F-04 |
| update_commands.rs | 194 | R-03 |

- Cargo.toml. windows-version, windows-registry, windows, webview2-com подключены под cfg(windows). Общие зависимости keyring, souvlaki, tray, global-shortcut, notify, rfd, discord-rich-presence и mdns-sd имеют разные системные части. Фича spotify-playback по умолчанию выключена. В main.rs используется атрибут windows_subsystem. build.rs вызывает tauri_build.
- Настройки сборки. У macOS отдельный массив окон, поэтому параметры WebView2 не наследуются. Установщик NSIS, шаблон, powershell для ярлыков и флаги Chromium относятся к Windows. Проверки macOS включают plist, разрешения, Bundle ID, схему ссылок и подпись.
- WebKit. Отличаются предоставление разрешения на аудиовход, список устройств, громкость MediaElementAudioSourceNode, поддержка форматов MediaSource, работа в фоне, указатель, Cmd и масштаб окна. Для проверок нужны настоящий tauri://localhost, Range и CORS, а также реальные AudioWorklet. Документ, загруженный через loadHTMLString с baseURL, дал ложный результат по secure context.
- Отдельные Windows-значения. Сессии, метрики, история, ключи подписанного решения и область флагов должны различать платформу. Имена таблиц и старые форматы профилей, тестовые векторы, User-Agent провайдеров и названия стилей не являются меткой платформы сеанса. Механическая замена испортила бы совместимость.
- Команды process::Command с current_exe в тестах восстановления и кэша запускают собственную фикстуру, не зависят от оболочки Windows. lyrics/genius.rs имеет основной HTTP-путь и отдельный запасной вызов системного curl для Windows. track_cache/storage_map.rs использует inode на Unix. local/queue.rs проверяет ссылки и повторные файлы.

## Интерфейс

Подразделы настроек (24) согласно pages/settings-section.svelte.ts. Профиль (`profile`), Вход (`login`), Приватность (`privacy`), Уведомления (`notifications`), Статистика (`stats`), Sonar Deep (`plans`), Стиль (`style`), Вид (`look`), Аудио (`audio`), Вкус (`taste`), Вид (`view`), Мини плеер (`mini`), Оверлей (`overlay`), Сервисы (`services`), Приложения (`apps`), Сообщество (`community-home`), Эквалайзер (`community-eq`), Общее (`general`), Клавиши (`hotkeys`), Пульт (`remote`), Обновления (`update`), История версий (`history`), Хранилище (`storage`), О приложении (`about`).

- `pages` (33). AlbumPage, ArtistPage, CollectionFolders, CommunityPage, ContinueListening, DupesPage, FriendLikesPage, FriendsPage, Home, HomeRecent, HomeSections, ImportChoice, ImportHistory, ImportPage, Library, LibraryBatch, MixPage, OfflineHome, Player, PlaylistCompare, PlaylistPage, PlaylistVersions, ProfilePage, Search, SearchLink, SettingsPanel, SharedListPage, SmartPlaylistPage, SocialPage, SongEditions, UserPage, WaveOptionsButton, WaveOverview.
- `pages/settings` (48). About, AccessCard, Audio, BlendSettings, CommunityEq, CommunityEqCatalog, CommunityEqCurve, CommunityHome, DeepStatus, General, Headphones, History, Hotkeys, Integrations, ListeningCorrection, ListeningDetails, ListeningHistory, Login, Look, LookShape, LookText, Mini, Notifications, Overlay, PlaybackTransfer, PlayerStyle, PlayerView, PlayerViz, Privacy, Profile, Queue, Remote, ServiceCard, Services, SettingsProfile, SettingsProfileV2Review, ShowcasePicker, Stats, StatsRecaps, StereoCheck, Storage, Style, Subscription, SyncRow, TabsView, Taste, TravelPlaylists, Update.
- `pages/profile` (4). ProfileArtist, ProfilePortrait, ProfileView, TasteMatch.
- `pages/social` (4). ChatView, RoomPassword, RoomStart, RoomView.
- `app` (30). AvatarPanel, ConfirmDialog, CrashNotice, ExportItems, FreeTestChip, HistoryButton, InboxCard, MiniPlayer, MiniWindow, MusicQuery, NavCorner, NotchNav, PlaylistMenu, QuickOpen, Rail, RecapViewer, ReleasesBell, SearchBar, SetBuilder, SetEnergyEditor, SetMapDialog, SetVersions, SidePane, TitleBar, Toast, Tooltip, TrackMenu, UpdateDetails, UpdatePopup, WindowControls.
- `app/onboarding` (5). AccountStep, FirstArtistsStep, Onboarding, ServiceStep, Tips.
- `player` (21). ArtBackdrop, BlendButton, BlendDebug, BlendLanes, BlendRate, ClipLines, ClipMenu, ClipSeek, EqButton, FixedTempoBadge, FullPlayer, OwnSoundChip, RoomSpeed, SeekBar, SignalDetails, SleepButton, SpeedButton, TrackBookmarks, Volume, Wave, WhyLine.
- `lyrics` (3). LyricCardDialog, LyricsMenu, LyricsView.

## Действующие ключи DEFAULTS (195)

Префикс и имена после точки из lib/settings.svelte.ts.

| Префикс | Ключи | Проверки |
|---|---|---|
| general (7) | `platform`, `language`, `restore`, `similar_autoplay`, `offline`, `offline_suggest`, `add_position` | F-04, F-06, F-15 |
| onboarding (2) | `done`, `tips` | F-16 |
| profile (14) | `name`, `username`, `avatar`, `banner`, `background`, `color`, `status`, `bio`, `links`, `layout`, `nick_font`, `nick_effect`, `nick_color2`, `showcase` | F-16 |
| privacy (14) | `friend_requests`, `now_playing`, `stats`, `likes`, `playlists`, `friends`, `online`, `device`, `queue_add`, `messages`, `room_invites`, `room_visible`, `hidden_playlists`, `improve_mix` | F-16 |
| system (6) | `telemetry`, `reliability_consent`, `reliability_queue`, `autostart`, `tray`, `power_saving` | M-01, M-02, P-02, R-01 |
| appearance (32) | `mode`, `cover_theme`, `cover_strength`, `tint`, `glass`, `opacity`, `glass_blur`, `preset`, `animations`, `scale_window`, `scale_fullscreen`, `window_buttons`, `show_sources`, `font`, `font_size`, `library_density`, `font_weight`, `corner_radius`, `style`, `surface`, `studio_layout`, `font_display`, `title_style`, `icon_stroke`, `anim_track`, `anim_like`, `anim_nav`, `progress_look`, `loading`, `custom_styles`, `classic_switched`, `app_icon` | F-13, M-06, M-11, M-12, M-17 |
| tabs (10) | `position`, `style`, `titlebar_switched`, `expanded`, `pins`, `sonar_switched`, `float_x`, `float_y`, `adapt`, `autohide` | F-13 |
| storage (6) | `cache_tracks`, `cache_limit_mb`, `wave_offline`, `auto_download_liked`, `auto_download_limit_gb`, `music_folders` | F-04, F-05, M-15 |
| audio (25) | `output_device`, `quality`, `sc_via_yandex`, `yt_quality`, `normalize`, `eq_headroom`, `space`, `headphones`, `headphones_on`, `crossfade`, `gapless`, `blend`, `blend_type`, `blend_length`, `blend_cut`, `blend_timing`, `blend_start_before`, `blend_tempo`, `blend_key`, `blend_debug`, `duck_calls`, `splash_sound`, `mse`, `fallback`, `fallback_order` | S-01…14 |
| search (1) | `preferred` | F-15 |
| library (2) | `artists_view`, `map_banner_done` | F-06 |
| player (14) | `cover_position`, `title_align`, `artist_avatars`, `visualizer`, `style`, `surface_material`, `surface_opacity`, `visualizer_style`, `visualizer_full`, `wave_why`, `waveform`, `slider`, `pip_cover`, `sleep_button` | F-02, S-01, S-07, S-11 |
| queue (5) | `show`, `preview`, `position`, `view`, `add_following` | S-14 |
| mini (10) | `style`, `position`, `float_x`, `float_y`, `background`, `progress`, `cover_shape`, `shape`, `shape_round`, `cover_round` | F-01 |
| overlay (9) | `mode`, `auto`, `shape`, `position`, `monitor`, `opacity`, `scale`, `width`, `height` | F-18, M-09 |
| lyrics (1) | `reupload_display` | F-03 |
| integrations (8) | `discord.enabled`, `discord.cover`, `discord.progress`, `discord.status_format`, `discord.artist_photo`, `discord.show_paused`, `discord.button_listen`, `discord.button_download` | F-12 |
| hotkeys (4) | `scope`, `map`, `quick`, `favorites` | M-05, M-06 |
| remote (1) | `enabled` | F-11 |
| notify (5) | `releases`, `messages`, `reactions`, `releases_seen`, `releases_toasted` | M-07 |
| wave (6) | `mode`, `artist_prefs`, `discovery`, `track_language`, `genre`, `taste_hidden` | S-05 |
| stats (2) | `recap_seen`, `recap_music` | F-07 |
| home (2) | `sections`, `similar_seed` | F-15 |
| obs (4) | `style`, `lyrics`, `hide_paused`, `token` | F-18 |
| update (5) | `auto_check`, `auto_download`, `channel`, `known_channels`, `reviewed_account` | R-03, R-04 |

## Границы WebView и системных вызовов

- Контекст и эффекты. `pages/settings/Audio.svelte`, `pages/settings/StereoCheck.svelte`, `player/blend/analyze.svelte.ts`, `player/blend/deck-chain.ts`, `player/blend/fake-audio.ts`, `player/blend/lanes.ts`, `player/blend/listen.svelte.ts`, `player/blend/low-mix.ts`, `player/blend/player-host.ts`, `player/blend/preview.ts`, `player/blend/set-map.svelte.ts`, `player/effects.ts`, `player/eq-monitor.ts`, `player/eq.svelte.ts`, `player/headphones.ts`, `player/leveler.ts`, `player/output-device.svelte.ts`, `player/player.svelte.ts`, `player/space.ts`, `player/stereo-test.ts`.
- Буфер, идентификаторы и разрешения. `app/PlaylistMenu.svelte`, `app/TrackMenu.svelte`, `components/CopyProfileLink.svelte`, `components/account/SignIn.svelte`, `components/settings/Webhooks.svelte`, `lib/list-share-action.ts`, `lib/local-video/device.svelte.ts`, `lib/local-video/storage.ts`, `lib/recap-share.ts`, `lib/reliability.svelte.ts`, `lib/rooms/room-live.svelte.ts`, `lib/rooms/room-seed.ts`, `lyrics/LyricCardDialog.svelte`, `pages/AlbumPage.svelte`, `pages/CollectionFolders.svelte`, `pages/PlaylistPage.svelte`, `pages/settings/About.svelte`, `pages/settings/Integrations.svelte`, `pages/settings/ServiceCard.svelte`, `pages/settings/SettingsProfile.svelte`, `player/BlendLanes.svelte`, `player/blend/analyze.svelte.ts`, `player/blend/fixed-tempo-wave.svelte.ts`, `player/blend/set-builder.svelte.ts`, `player/my-wave.svelte.ts`, `player/track-bookmarks.ts`.
- Сочетания и управление окном. `app/MusicQuery.svelte`, `app/QuickOpen.svelte`, `app/RecapViewer.svelte`, `app/WindowControls.svelte`, `app/onboarding/Tips.svelte`, `app/side-pane.svelte.ts`, `app/top-nav.ts`, `components/QueueTools.svelte`, `components/SelectBar.svelte`, `components/settings/MonitorScheme.svelte`, `components/settings/option-keys.ts`, `lib/hotkeys-core.ts`, `lib/hotkeys.svelte.ts`, `lib/hscroll.ts`, `lib/page-refresh.ts`, `lib/quick-catalog.ts`, `lib/quick-core.ts`, `lib/quick.svelte.ts`, `lib/search-navigation.ts`, `lib/settings.svelte.ts`, `lib/tauri.ts`, `lib/window-scale.ts`, `lyrics/LyricsView.svelte`, `pages/FriendsPage.svelte`, `pages/settings/Hotkeys.svelte`, `player/ClipLines.svelte`.
- Буквальная привязка к Windows. `app/WindowControls.svelte`, `components/Flag.svelte`, `components/settings/MonitorScheme.svelte`, `lib/access.ts`, `lib/account.svelte.ts`, `lib/api.ts`, `lib/app-icons.ts`, `lib/clips/session.svelte.ts`, `lib/device-icon.ts`, `lib/friends-core.ts`, `lib/home-server.svelte.ts`, `lib/local.ts`, `lib/lyric-card-draw.ts`, `lib/monitor-layout.ts`, `lib/quick-catalog.ts`, `lib/quick-core.ts`, `lib/reliability.ts`, `lib/remote-flags.svelte.ts`, `lib/settings-catalog.ts`, `lib/settings-migrate.ts`, `lib/settings-profile-live.ts`, `lib/settings.svelte.ts`, `lib/telemetry.ts`, `lib/update-core.ts`, `lib/window-buttons.ts`, `pages/settings/General.svelte`, `pages/settings/Login.svelte`, `pages/settings/LookShape.svelte`, `pages/settings/Overlay.svelte`, `pages/settings/PlaybackTransfer.svelte`, `pages/settings/Remote.svelte`, `pages/settings/Services.svelte`, `pages/settings/SettingsProfile.svelte`, `pages/settings/SettingsProfileV2Review.svelte`, `pages/settings/Update.svelte`, `pages/settings/autostart.svelte.ts`, `player/player.svelte.ts`, `player/queue.ts`, `player/snapshot.ts`, `theme/look.ts`.
- Видео, поток и работа в фоне. `App.svelte`, `app/PlaylistMenu.svelte`, `app/artist-map/ArtistMap.svelte`, `app/onboarding/Onboarding.svelte`, `app/onboarding/Tips.svelte`, `app/rail-pins.ts`, `components/ClipStage.svelte`, `components/HomeServer.svelte`, `components/LocalVideoBackdrop.svelte`, `components/SonarField.svelte`, `lib/clips/session.svelte.ts`, `lib/cover-journey.ts`, `lib/home-clock.ts`, `lib/home-sections.ts`, `lib/list-share-watch.ts`, `lib/quick.svelte.ts`, `lib/settings.svelte.ts`, `lib/workspace-start.ts`, `lyrics/LyricsView.svelte`, `lyrics/core/follow.ts`, `pages/Home.svelte`, `pages/HomeSections.svelte`, `pages/Library.svelte`, `pages/PlaylistCompare.svelte`, `pages/PlaylistPage.svelte`, `pages/settings/Profile.svelte`, `pages/settings/StereoCheck.svelte`, `pages/settings/SyncRow.svelte`, `pages/settings/TravelPlaylists.svelte`, `player/ClipLines.svelte`, `player/FixedTempoBadge.svelte`, `player/art-field.ts`, `player/continue-context.ts`, `player/mse/mse-stream.ts`, `player/player.svelte.ts`, `player/playlist-queue.ts`.

## Публичные команды окна (277)

Группировка по generate_handler в lib.rs. Подробности приёмки по функциям находятся в основном реестре.

- `track_links` — `take_shared_link`.
- `settings_profile` — `take_settings_profile`, `apply_settings_profile`, `save_settings_profile`, `settings_profile_v1_snapshot`, `preview_settings_profile_v2`, `preview_reset_settings_profile_v2`, `preview_portable_undo`, `cancel_settings_profile_v2`, `apply_settings_profile_v2`, `settings_profile_v2_effective`, `set_profile_v2_preference`, `save_settings_profile_v2`.
- `launch_marker` — `reliability_context`, `reliability_previous`, `reliability_begin`, `reliability_clear`.
- `remote_flags` — `remote_flags_state`, `remote_flags_refresh`.
- `update_commands` — `signed_update_enabled`, `signed_update_reviewed_capability`, `signed_update_check`, `signed_update_download`, `signed_update_install`.
- `installed_build_access` — `installed_build_access`.
- `account` — `account_status`, `account_ping`, `sonar_connection_check`, `account_login`, `account_register`, `account_logout`, `account_me`, `account_update`, `account_password`, `account_devices`, `account_report_device`, `account_sync`, `account_rename_device`, `account_revoke_device`, `account_api_key`, `account_api_key_new`, `account_api_key_delete`, `account_webhooks`, `account_webhook_add`, `account_webhook_delete`, `account_webhook_test`, `account_tg_start`, `account_tg_poll`, `account_tg_unlink`, `account_link_create`, `account_link_poll`, `account_link_info`, `account_link_decide`, `account_share`, `account_list_link`, `account_share_get`, `account_telemetry`, `account_launch_telemetry`, `update_history`, `eq_headphones`, `eq_headphone`, `account_api`.
- `first_artists` — `starter_artists_state`, `starter_artists_service`, `starter_artists_commit`, `starter_artists_remove`, `starter_artists_likes`.
- `blend` — `blend_source`, `blend_preview_source`, `blend_cancel`, `blend_release`, `blend_get`, `blend_put`, `blend_rate`, `blend_balance`.
- `downloads` — `download_tracks`, `downloads_state`, `downloads_schedule`, `downloaded_refs`, `downloads_pause`, `downloads_retry`, `downloads_cancel`, `downloads_remove`, `downloads_clear`, `downloads_reveal`, `disk_free`.
- `downloads::travel` — `travel_playlists`.
- `track_cache` — `track_audio_storage`.
- `glass` — `set_glass`.
- `hotkeys` — `set_hotkeys`.
- `remote` — `remote_set_enabled`, `remote_status`, `remote_set_pair_limit`, `remote_pair_start`, `remote_pair_cancel`, `remote_unpair`, `remote_state`.
- `export` — `export_playlist`, `save_listening_export`, `save_image`, `save_cover`.
- `commands` — `prefetch_tracks`, `set_track_cache`, `add_search_history`, `search_history`, `search_history_count`, `clear_search_history`, `services_status`, `services_fill_links`, `check_services`, `services_list`, `sync_now`, `sync_status`, `artist_tracks`, `artist_reposts`, `artist_similar`, `mini_window`, `overlay_window`, `list_monitors`, `thumbbar_init`, `thumbbar_state`, `show_main`, `obs_new_token`, `cancel_login`, `discord_status`, `resolve_link`, `report_pending`, `report_send`, `report_send_now`, `report_dismiss`, `log_frontend`, `connect_soundcloud`, `connect_yandex`, `connect_service_key`, `obs_status`, `obs_feed`, `obs_clock`, `login_service`, `disconnect_service`, `search`, `stream_url`, `stream_fallback`, `share_twins`, `cache_tracks`, `save_player_state`, `player_snapshot_save`, `player_snapshot_load`, `player_snapshot_restored`, `player_snapshot_clear`, `fill_tracks`, `load_player_state`, `record_play`, `collection_folders`, `get_setting`, `set_setting`, `offline_state`, `offline_refs`, `offline_tracks`, `offline_blocked`, `offline_mix_signals`, `media_update`, `search_page`, `search_more`, `artist_header`, `artist_page`, `artist_page_saved`, `album_page`, `service_playlists`, `service_playlist`, `import_playlist`, `set_like`, `liked_refs`, `favorites`, `clear_favorites`, `sync_allow_mass_delete`, `liked_catalog`, `playlists`, `playlist`, `create_playlist`, `update_playlist`, `delete_playlist`, `add_to_playlist`, `remove_from_playlist`, `reorder_playlist`, `lyrics`, `lyrics_editions`, `lyrics_offset`, `lyrics_annotations`, `reupload_view`, `lyrics_translate`, `lyrics_translate_server`, `clip_search`, `set_lyrics_offset`, `track_sound`, `set_track_sound`, `track_sound_refs`, `track_sources`, `preferred_twins`, `set_track_source`, `track_moods`, `set_track_moods`, `wave_portion`, `wave_feedback`, `wave_stats`, `disliked_refs`, `similar_tracks`, `recent_tracks`, `home_releases`, `release_feed`, `taste_sources`, `daypart_mix`, `stats`, `listening_page`, `edit_listening`, `save_returns`, `recap`, `recap_periods`, `cached_tracks`, `stream_port`, `all_settings`, `reset_settings`, `storage_usage`, `clear_storage`, `open_url`, `add_to_start_menu`, `reveal_start_shortcut`, `set_zoom`, `set_autostart`, `first_paint`, `prune_old_lyrics`, `autostart_enabled`, `set_tray_mode`.
- `recent_cache` — `recent_keep`.
- `store::set_files` — `offline_set_files`, `offline_set_candidates`.
- `import_link` — `import_link`, `import_cancel`, `import_checkpoint`, `import_refresh`, `import_retry`, `import_create`, `import_preview`, `import_batches`, `import_undo`, `playlist_versions`, `review_version`, `restore_version`, `remove_saved_playlist`.
- `recommendation_copy` — `recommendation_state`, `save_recommendation`, `remove_recommendation`.
- `smart` — `smart_playlists`, `smart_playlist`, `smart_preview`, `create_smart_playlist`, `update_smart_playlist`, `delete_smart_playlist`.
- `artist_graph` — `artist_graph`, `artist_neighbors`, `artist_cluster_tracks`.
- `artist_graph::follows` — `artist_graph_refresh`.
- `live` — `live_connected`, `live_send`, `room_api`.
- `local::queue` — `queue_drop_preview`, `queue_copy_preview`, `queue_files_accept`, `queue_files_cancel`.
- `local::commands` — `local_pick_folder`, `local_rescan`, `local_choices`, `local_choose`, `local_tracks`, `local_search`.
- `dupes::commands` — `find_duplicates`, `remove_duplicates`, `restore_duplicates`.

## Повторный аудит от 28 декабря 2026

Сопоставлены 9e58b199 и 1620e4ed. Код приложения совпадает с d4195f49. В a368e9dc тип ответа о друзьях уточнён без изменения результата сборки. Все 195 файлов Vite совпадали с 1c88e0a9. В d4195f49 у общих кнопок TitleBar появились локализованные названия для экранного диктора при скрытых подписях. В DEFAULTS сохранены все 195 ключей и все 24 раздела SUBS. Список исходных команд generate_handler сверён по точным именам, 277 из 277 остаются в клиенте. В сборке Mac дополнительно 7 команд, все за cfg(target_os = "macos").

| Подсистема | Команды Rust | Приёмка |
|---|---|---|
| Аудиовыход CoreAudio и очередь PCM | `mac_outputs`, `mac_open_output`, `mac_close_output`, `mac_output_pcm` | S-08, S-09, S-10 |
| Активный аудиовход | `mac_call_active` | S-12 |
| Разрешение и отправка уведомления | `mac_notification_preference`, `mac_notify` | M-07 |

В src-tauri/src теперь 170 файлов Rust, в src — 684 файла TS, Svelte и CSS по прежнему фильтру без тестов и переводов. Поиск условий cfg, Windows API и команд по исходной маске дал 167 строк в 26 файлах. Отдельно проверены нативные исходники macos и модули src/macos.

- В account.rs имя и ОС Mac вычисляются до ветки с номером сборки Windows. В monitors.rs AppKit опрашивается до общего запасного построения списка. Пустая таблица моделей Windows не заменяет экраны NSScreen.
- В app_icon.rs на Mac иконка передаётся AppKit. thumbbar_init проверяет готовность Dock, thumbbar_state обновляет подписи его меню. В media.rs реализация MPRemoteCommandCenter отделена от Windows.
- Вызовы explorer, powershell и rundll32 ограждены cfg. Выбор файлов, открытие папок, ссылки и показ отчёта на Mac проходят через системный open. Старые пути в пояснениях Windows не участвуют в выборе каталога на Mac.
- Уникальность ref относится к строкам каталога. Повторные позиции в альбомах, очереди и собственных списках сохранены. Тип ответа FLAC приводится к audio/flac, записанные ранее файлы читаются без преобразования.
- В hotkeys.rs дополнительная проверка доступности сочетания на Mac учитывает эксклюзивную регистрацию другой программой. Обработчик и настройка областей действия остаются общими.
- В secrets.rs формат записей сохранён. Приложение проверяет заменяемые части и пытается вернуть их при ошибке обновления. Временный отдельный набор данных прошёл перезапуск в Связке ключей.
- В friends-core.ts, DeviceInfo, AccountDevice и на экранах выбора получателя проверено значение macos. Сервер видит тот же id устройства при переходе со старого значения windows. Для пульта на iPhone проверены оба вида адреса, на Android тестовый адрес из QR.
- Доступность на устройстве и незакрытые сценарии отмечены по ID в [контрольном списке](MACOS_PARITY.md).

## Повторная проверка 19 тестов Rust

T-05. В исходном журнале 15 ошибок доступа, три ошибки общей блокировки и одно превышение времени ожидания. В доступном окружении на Mac все 19 тестов прошли ещё до правок. Установить причину каждого старого отказа без исходного окружения нельзя. Ни один из этих тестов не помечен ignored. Точные имена совпали в первоначальном полном прогоне, двух отдельных запусках и полном прогоне после изменений нативного клиента. Для 1620e4ed снова выполнены точный список и полный прогон в отдельном временном каталоге.

Команда запускается в корне рабочей копии. В результате должно быть 19 passed, 0 failed и 0 ignored. Один из тестов запускает отдельный процесс, его промежуточный результат не входит в число 19 второй раз.

```bash
cd windows/src-tauri
CARGO_TARGET_DIR="$PWD/target-check" cargo test --locked --lib -- --exact \
  account::tests::anonymous_probe_refuses_unsafe_target_without_contacting_either_endpoint \
  account::tests::health_checks_the_actual_reply_without_treating_http_as_a_transport_failure \
  account::tests::incomplete_health_after_200_does_not_suggest_a_vpn \
  account::tests::neutral_then_health_is_anonymous_and_concurrent_checks_share_one_pair \
  account::tests::route_matrix_with_local_dns_failures_and_no_external_requests \
  downloads::trial14::download_retry_offline_set \
  local::watch::tests::new_file_triggers_one_debounced_change \
  net::tests::active_stream_outlives_single_read_window \
  net::tests::idle_read_expires_before_headers_and_in_the_body \
  net::tests::offline_opens_no_connections_even_over_keep_alive \
  net::tests::strict_offline_never_reaches_rejecting_transport \
  providers::soundcloud::tests::decode_error_hides_client_id \
  providers::soundcloud::tests::send_error_hides_client_id \
  providers::tests::dropped_connection_is_temporary \
  recent_cache::tests::writes_reads_and_prunes_by_ring \
  stream::tests::foreign_cover_urls_still_refused \
  stream::tests::local_file_served_with_range_only_from_index \
  sync::tests::http_blob_is_fetched_with_range_header \
  sync::tests::pull_failure_on_second_page_returns_first_with_more
```
