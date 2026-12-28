import { invoke } from '@tauri-apps/api/core'
import { importScopeEpoch, acceptLibraryStamp } from './import-scope'
import { publishProfileV2Overlay, type ProfileV2ManualAcceptance, type ProfileV2Overlay, type ProfileV2RuntimeValue } from './settings-profile-v2-live'
// Настройки (docs/SETTINGS.md) одним хранилищем: читаются один раз при запуске (`all_settings`),
// меняются сразу в интерфейсе и пишутся в локальную базу. Значения по умолчанию — из каталога.
import { api } from './api'
import { defaultWindowButtons } from './window-buttons'
import { migrateSettings } from './settings-migrate'
import { WavePickRevision, waveChoiceKey, waveChoices } from './wave-controls'
import { preferredLanguages, systemLang, type Lang } from './system-lang'
import type { CoverStrength, Surface, Tint } from '../theme/palette'
import type { ServiceId, ServiceKey } from './services'
import type { NickEffect, NickFont, ProfileColor, ProfileLayout, ProfileLink, ShowcaseItem } from './profile-look'
import { isMac } from './desktop-platform'
import { isAppIcon, type AppIconId } from './app-icons'
import type { AnimLike, AnimNav, AnimTrack, CustomStyle, IconStroke, LoadingLook, ProgressLook, TitleStyle } from '../theme/style'
import type { ArtistPrefs } from './artist-prefs-core'
import type { PinItem } from '../app/rail-pins'
import { DEFAULT_SURFACE_OPACITY, type PlayerSurfaceMaterial } from '../theme/player-material'

export type MiniStyle = 'off' | 'full' | 'rounded' | 'hybrid' | 'deck'

/** Оверлей (SETTINGS_NEXT «Оверлей», 2026-11-18): Отключен · Полноэкранный · Остров · Карточка. */
export type OverlayMode = 'off' | 'fullscreen' | 'island' | 'card'
/** Клетка сетки 3×3 на экране: строка (t — сверху, m — посередине, b — снизу) и столбец (l, c, r). */
export type OverlayAnchor = `${'t' | 'm' | 'b'}${'l' | 'c' | 'r'}`

/** Чем показан прогресс в мини-плеере — можно несколько сразу (SETTINGS_NEXT «Мини плеер», 2026-11-18). */
export type MiniProgress = 'line' | 'background' | 'cover'

/** Пресеты стиля мини-плеера. */
export const MINI_PRESETS: Record<Exclude<MiniStyle, 'off'>, { bg: 'theme' | 'cover' | 'cover_color'; progress: readonly MiniProgress[]; cover: 'default' | 'circle'; shape: 'default' | 'capsule' }> = {
  full: { bg: 'theme', progress: ['line'], cover: 'default', shape: 'default' },
  rounded: { bg: 'theme', progress: ['cover'], cover: 'circle', shape: 'capsule' },
  hybrid: { bg: 'theme', progress: ['background'], cover: 'default', shape: 'default' },
  deck: { bg: 'cover', progress: ['background'], cover: 'default', shape: 'default' },
}

/** Обложка и форма мини-плеера двумя кнопками → скругление, % (тонкая подстройка — ползунками в «Ещё»). */
export const MINI_COVER_ROUND = { default: 20, circle: 100 } as const
export const MINI_SHAPE_ROUND = { default: 0, capsule: 100 } as const

export const DEFAULTS = {
  'general.platform': 'soundcloud' as ServiceKey,
  /** Язык интерфейса (lib/i18n.svelte.ts), меняется на лету. */
  // не выбран — язык системы, если он есть в Sonar, иначе русский
  'general.language': systemLang(preferredLanguages()) as Lang,
  'general.restore': 'queue' as 'none' | 'track' | 'queue',
  'general.similar_autoplay': true,
  /** Офлайн-режим (docs/OFFLINE.md): ни байта в сеть. Владелец — Rust (offline.rs), в синк не идёт. */
  'general.offline': false,
  /** Пропала сеть, а режим выключен — одна плашка «Включить офлайн-режим» (сам режим не включается). Только это устройство. */
  'general.offline_suggest': true,
  /** Первый запуск (docs/ONBOARDING.md §4, lib/onboarding-core.ts): поток пройден или пропущен на этом устройстве. Только это устройство. */
  'onboarding.done': false,
  /** Какие подсказки уже показаны: JSON-список id (разбор — `parseSeenTips`). Только это устройство. */
  'onboarding.tips': '[]' as string,
  'general.add_position': 'start' as 'start' | 'end',
  /** Тема: тёмная / светлая / как в системе (меняется на лету). */
  'appearance.mode': 'dark' as 'dark' | 'light' | 'system',
  /** Профиль (Аккаунт → Профиль): имя, @username, аватар (WebP data URL 256×256, круг). Уходит на сервер
   *  синком настроек, публичная страница берёт его оттуда. Пусто — имя и аватар из подключённого сервиса. */
  'profile.name': '' as string,
  'profile.username': '' as string,
  'profile.avatar': '' as string,
  /** Вид профиля (SETTINGS_NEXT «Профиль», lib/profile-look.ts): баннер 900×300 и фон 960×540 — WebP
   *  data URL; цвет ('' — цвет темы); статус и «о себе»; ссылки; раскладка шапки; шрифт и эффект ника;
   *  витрина до 6 мест. Публикуется синком настроек. */
  'profile.banner': '' as string,
  'profile.background': '' as string,
  'profile.color': '' as '' | ProfileColor,
  'profile.status': '' as string,
  'profile.bio': '' as string,
  'profile.links': [] as ProfileLink[],
  'profile.layout': 'avatar' as ProfileLayout,
  'profile.nick_font': 'default' as NickFont,
  'profile.nick_effect': 'none' as NickEffect,
  /** Второй цвет переливающегося ника; '' — розоватый по умолчанию. */
  'profile.nick_color2': '' as '' | ProfileColor,
  'profile.showcase': [] as ShowcaseItem[],
  /** Приватность профиля (Аккаунт → Приватность, lib/public-profile.ts): что видит гость по ссылке. */
  'privacy.friend_requests': 'everyone' as 'everyone' | 'fof' | 'nobody',
  'privacy.now_playing': 'everyone' as 'everyone' | 'friends' | 'nobody',
  'privacy.stats': 'everyone' as 'everyone' | 'friends' | 'nobody',
  'privacy.likes': 'everyone' as 'everyone' | 'friends' | 'nobody',
  'privacy.playlists': 'everyone' as 'everyone' | 'friends' | 'nobody',
  /** Список друзей и их число в профиле (сервер — `public_profile.friends_block`). */
  'privacy.friends': 'everyone' as 'everyone' | 'friends' | 'nobody',
  /** Друзьям в «Сейчас слушают друзья»: в сети ли я и когда был, с какого устройства играю (`GET /friends/now`). */
  'privacy.online': 'friends' as 'everyone' | 'friends' | 'nobody',
  'privacy.device': 'friends' as 'everyone' | 'friends' | 'nobody',
  /** Кто может кинуть трек мне в очередь (комнаты и ЛС, docs/ROOMS.md); «Все» нет. */
  'privacy.queue_add': 'friends' as 'friends' | 'nobody',
  /** Комнаты и сообщения (docs/ROOMS.md, docs/DM.md): кто может писать, звать в комнату и видит мою комнату. */
  /** Писать — только друзьям (антиспам): `everyone` не бывает. */
  'privacy.messages': 'friends' as 'friends' | 'nobody',
  'privacy.room_invites': 'friends' as 'everyone' | 'friends' | 'nobody',
  'privacy.room_visible': 'friends' as 'everyone' | 'friends' | 'nobody',
  /** Плейлисты, скрытые ото всех (меню плейлиста → «Скрыть от других»). */
  'privacy.hidden_playlists': [] as string[],
  /** «Помогать улучшать Sonar Mix и сведение»: раз в сутки — обезличенная сводка без названий, логина и IP
   *  (`lib/telemetry.ts`, RELEASE_1.0 §Д). Выключили — ничего не копится и не шлётся, накопленное стирается. */
  'privacy.improve_mix': true,
  /** Накопитель сводки по дням (JSON, `lib/telemetry.ts`). Только это устройство (префикс `system.`). */
  'system.telemetry': '' as string,
  /** Согласие на статистику запусков отдельно для этого устройства. */
  'system.reliability_consent': false,
  /** Очередь наблюдений и активный запуск; только это устройство. */
  'system.reliability_queue': '' as string,
  'appearance.cover_theme': true,
  /** Насколько тема идёт за обложкой: поверхности темнее / светлее (palette.ts COVER_STRENGTH). */
  'appearance.cover_strength': 'strong' as CoverStrength,
  /** Подкраска интерфейса цветом темы: как раньше / весь интерфейс / два цвета обложки (palette.ts Tint). */
  'appearance.tint': 'full' as Tint,
  /** Прозрачность окна (Mica / Acrylic под окном, glass.rs). */
  'appearance.glass': false,
  /** Непрозрачность фона окна и карточек при прозрачности, % (100 — как без неё). */
  'appearance.opacity': 80 as number,
  /** Размытие стекла — больше не используется (ползунок убран 2026-11-17), ключ оставлен для старых настроек. */
  'appearance.glass_blur': 16 as number,
  'appearance.preset': 'neutral' as string,
  'appearance.animations': true,
  'appearance.scale_window': 100,
  /** Масштаб, когда окно развёрнуто; `0` — «Авто», как в окне. */
  'appearance.scale_fullscreen': 0 as number,
  /** Кнопки окна: `auto` — как в системе (на Windows — Windows), `windows` — значки, `macos` — три кружка. */
  'appearance.window_buttons': defaultWindowButtons() as 'auto' | 'windows' | 'macos',
  /** Значок сервиса рядом с длительностью трека в списках («Показывать площадки»). */
  'appearance.show_sources': false,
  /** Шрифт интерфейса; по умолчанию — как в стиле Sonar (theme/style.ts). */
  'appearance.font': 'Manrope Variable' as string,
  /** Размер шрифта: 16 — как задумано, остальные — множитель n / 16 ко всему тексту. */
  'appearance.font_size': 16 as number,
  'appearance.library_density': 'normal' as import('../theme/library-density').LibraryDensity,
  /** Жирность обычного текста; заголовки и выделенное — как в вёрстке. */
  'appearance.font_weight': 'auto' as 'auto' | '400' | '500' | '600' | '700',
  'appearance.corner_radius': 'soft' as 'none' | 'soft' | 'rounded' | 'pill',
  // ---- Стиль (Интерфейс → Стиль, theme/style.ts): готовый стиль ставит оси ниже ----
  /** `sonar` / `echo` / `signal` / `edge` / `tactile` / `monolith` / `custom:<id>`. */
  'appearance.style': 'classic' as string,
  /** Формулы фона, поверхностей, границ, теней и бликов (palette.ts SURFACES). */
  'appearance.surface': 'classic' as Surface,
  'appearance.studio_layout': false,
  /** Шрифт заголовков (Sonar Mix, названия страниц и разделов). */
  'appearance.font_display': 'Manrope Variable' as string,
  'appearance.title_style': 'plain' as TitleStyle,
  /** Толщина линий иконок левой панели и мини-плеера. */
  'appearance.icon_stroke': 1.75 as IconStroke,
  'appearance.anim_track': 'classic' as AnimTrack,
  'appearance.anim_like': 'classic' as AnimLike,
  'appearance.anim_nav': 'plate' as AnimNav,
  /** Как нарисован прогресс (место — `mini.progress`). */
  'appearance.progress_look': 'line' as ProgressLook,
  /** Как показана загрузка трека: обложка из ч/б в цвет или кольцо-сектор. */
  'appearance.loading': 'color' as LoadingLook,
  'appearance.custom_styles': [] as CustomStyle[],
  /** «Классика» стала основным видом (2026-11-22): один раз переключаем на неё и тех, у кого был прежний стиль. */
  'appearance.classic_switched': false as boolean,
  /** Значок приложения: окно, панель задач и трей (Rust `app_icon.rs`); список — `lib/app-icons.ts`. */
  'appearance.app_icon': 'puff' as AppIconId,
  /** Панель вкладок (Интерфейс → Вкладки): где она, какая, подстраивается ли под страницу. */
  'tabs.position': 'left' as 'left' | 'top' | 'bottom' | 'right',
  /** `titlebar` — «Вкладки в заголовке» (основной с 2026-12-11: чёлка перекрывала левое меню): полоса над карточкой с
   *  разделами словами и поиском-командой; `notch` — «Чёлка» (прежний основной, COMMUNITY Э2): боковой панели нет, разделы в выемке по центру
   *  карточки. Обоим `tabs.position` не указ. `sonar` — колонка с подписями и плейлистами, по клику на знак раскрывается в полку
   *  (`tabs.expanded`); `default` — прежняя колонка из одних значков. */
  'tabs.style': 'titlebar' as 'notch' | 'titlebar' | 'sonar' | 'default' | 'compact' | 'full' | 'round' | 'floating',
  /** Умолчание сменилось с `notch` на `titlebar` (2026-12-11): один раз переводим тех, у кого стоял прежний `notch`. */
  'tabs.titlebar_switched': false as boolean,
  /** Панель Sonar раскрыта в полку (клик по знаку); только слева и справа. */
  'tabs.expanded': false as boolean,
  /** Закрепы в боковой панели (PC_POLISH 2.2в, `app/rail-pins.ts`): по порядку, в любом стиле. `null` — ещё не заполняли:
   *  при первом запуске кладём Любимые и свежие свои плейлисты, дальше — только руками. */
  'tabs.pins': null as PinItem[] | null,
  /** Панель Sonar стала основной (2026-11-25): один раз переключаем на неё тех, у кого была прежняя. */
  'tabs.sonar_switched': false as boolean,
  /** Плавающая панель вкладок — центр в долях окна (перетаскивается куда угодно). */
  'tabs.float_x': 0.045 as number,
  'tabs.float_y': 0.5 as number,
  /** Подстраивать вкладки: цвет панели — от страницы (подкраска обложки). */
  'tabs.adapt': true,
  /** Скрытие элементов: мышь не двигается 3 с — панель вкладок и мини-плеер гаснут. */
  'tabs.autohide': false,
  /** Кеширование треков: прослушанное складывается на диск и играет оттуда (track_cache.rs). */
  'storage.cache_tracks': false,
  /** Лимит кэша треков, МБ; сверх — вытесняются давно не игравшие. */
  'storage.cache_limit_mb': 2048 as number,
  /** Sonar Mix офлайн: следующие 15 треков Sonar Mix заранее скачиваются в кэш треков. */
  'storage.wave_offline': false,
  /** Скачивать Любимые: новый лайк — в очередь «Скачать», при запуске докачиваются недостающие (downloads.rs). */
  'storage.auto_download_liked': false,
  /** Потолок автоскачивания Любимых, ГБ (весь объём скачанного); дальше Sonar не ставит в очередь. */
  'storage.auto_download_limit_gb': 5 as number,
  /** Папки с музыкой на этом компьютере (local/, «На этом компьютере» в Медиатеке). */
  'storage.music_folders': [] as string[],
  'audio.output_device': '' as string,
  'audio.quality': 'max' as 'low' | 'medium' | 'high' | 'max',
  'audio.sc_via_yandex': false,
  /** YouTube Music: обычное — AAC 128 кбит/с, высокое — Opus 160 кбит/с (services/yt.rs, тот же ключ на iPhone). */
  'audio.yt_quality': 'high' as 'normal' | 'high',
  /** Нормализация громкости (player/leveler.ts) — выравнивание тихих и громких треков. */
  'audio.normalize': false,
  'audio.eq_headroom': false,
  /** Пространство 0…16 (0 — выкл), меню скорости (player/space.ts); пишет и читает `tempo.svelte.ts`. */
  'audio.space': 0 as number,
  /** Коррекция наушников AutoEq (player/headphones.ts): модель и фильтры с сервера; только это устройство. */
  'audio.headphones': null as import('../player/headphones').HeadphoneProfile | null,
  /** Переключатель «Коррекция» в Звук → «Наушники»: выключена — модель помнится, звучит ровно. */
  'audio.headphones_on': true,
  /** Кроссфейд, секунды (0 — выкл): следующий трек нарастает, пока текущий затухает. */
  'audio.crossfade': 0 as number,
  /** Бесшовное: без кроссфейда следующий трек стыкуется без паузы (короткое перекрытие). */
  'audio.gapless': true,
  /** Сведение: DJ-переход по долям вместо кроссфейда (player/blend/, docs/BLEND.md). */
  'audio.blend': false,
  /** Вид перехода сведения: авто или один из пяти (player/blend/planner.ts). */
  'audio.blend_type': 'auto' as 'auto' | 'bass' | 'filter' | 'echo' | 'smooth' | 'drop',
  /** Длина перехода сведения, с: 6 · 10 · 16. */
  'audio.blend_length': 10 as number,
  /** Сколько можно срезать у конца A и начала B, с (0–45). */
  'audio.blend_cut': 16 as number,
  'audio.blend_timing': 'auto' as 'auto' | 'cutLimit' | 'startBefore',
  'audio.blend_start_before': 16 as number,
  /** Допуск темпа для сведения бит в бит, % (0–12). */
  'audio.blend_tempo': 8 as number,
  /** Подгонять тональность B под A на ±2 полутона. */
  'audio.blend_key': true,
  /** Отладочная панель сведения (видна только подписке Dev). */
  'audio.blend_debug': false,
  /** Тише во время звонков: пока другое приложение пишет с микрофона, музыка на 20 % (calls.rs). */
  'audio.duck_calls': true,
  /** Звук при запуске: аккорд рояля под волны заставки (index.html, public/splash-chord.wav). Выключен,
   *  чтобы не был назойливым (решение владельца 2026-11-22); заставка читает зеркало в localStorage. */
  'audio.splash_sound': false,
  /** Файлы FLAC / MP3 — через MediaSource: в памяти только окно вокруг позиции, а не весь сыгранный трек
   *  (player/mse/). Выключено или не вышло — прямая ссылка. */
  'audio.mse': true,
  /** Резервный сервис: свой сервис трек не играет — тот же трек из другого (services/fallback.rs). */
  'audio.fallback': true,
  /** Порядок резервных сервисов (id реестра); пусто — порядок реестра (lib/fallback.ts). */
  'audio.fallback_order': [] as ServiceId[],
  /** Единый поиск: чей результат сверху (lib/unified-search.ts); дальше — порядок `audio.fallback_order`. */
  'search.preferred': 'sc' as ServiceId,
  /** Медиатека → Исполнители: список плиток или карта (app/artist-map/ArtistMap.svelte). */
  'library.artists_view': 'list' as 'list' | 'map',
  /** Баннер «Вот твоя музыкальная карта» уже показан и закрыт (или по нему перешли). */
  'library.map_banner_done': false,
  'player.cover_position': 'left' as 'left' | 'right',
  'queue.show': true,
  /** Предпросмотр следующего трека: карточка «Дальше» за 10 с до конца трека. */
  'queue.preview': true,
  /** Где очередь на странице плеера: снизу / слева / справа колонкой. */
  'queue.position': 'bottom' as 'bottom' | 'left' | 'right',
  /** Вид строк очереди: развёрнутый (с обложками) / обычный (компактно, без обложек). */
  'queue.view': 'extended' as 'normal' | 'extended',
  'queue.add_following': true,
  'mini.style': 'hybrid' as MiniStyle,
  /** Где мини-плеер: сверху / снизу (под карточкой) / снизу во всю ширину (и под левой панелью) / плавающий. */
  'mini.position': 'bottom' as 'top' | 'bottom' | 'bottom_full' | 'floating',
  /** Плавающий мини-плеер: центр капсулы в долях окна. */
  'mini.float_x': 0.5 as number,
  'mini.float_y': 0.86 as number,
  'mini.background': 'theme' as 'theme' | 'cover' | 'cover_color',
  'mini.progress': ['background'] as readonly MiniProgress[],
  'mini.cover_shape': 'default' as 'default' | 'circle',
  'mini.shape': 'default' as 'default' | 'capsule',
  /** Скругление концов капсул (мини-плеер и левая панель), % от половины высоты: 100 — капсула. */
  'mini.shape_round': 100 as number,
  /** Скругление обложки в мини-плеере, %: 100 — круг. */
  'mini.cover_round': 100 as number,
  /** Оверлей поверх других программ и игр (mini.rs): режим; `off` — горячая клавиша и «само» молчат. */
  'overlay.mode': 'card' as OverlayMode,
  /** Появляться само, когда окно Sonar свёрнуто или спрятано в трей. */
  'overlay.auto': false,
  'overlay.shape': 'rounded' as 'square' | 'rounded',
  /** Клетка сетки 3×3 на экране: строка t/m/b + столбец l/c/r. */
  'overlay.position': 'tc' as OverlayAnchor,
  /** Монитор оверлея: `primary` (основной, какой бы ни был) или `monitorDevicePath` (monitors.rs);
   *  выбранный отключили — оверлей на основном, настройка не стирается. */
  'overlay.monitor': 'primary' as string,
  /** Непрозрачность, %. */
  'overlay.opacity': 90 as number,
  /** Масштаб, %: умножает ширину и высоту. */
  'overlay.scale': 100 as number,
  'overlay.width': 340 as number,
  'overlay.height': 58 as number,
  'player.title_align': 'center' as 'left' | 'center' | 'right',
  'player.artist_avatars': true,
  'player.visualizer': 'bar' as 'off' | 'bar' | 'cover' | 'slider',
  /** Стиль страницы плеера: обычный / пластинка (винил крутится, игла) / большой (обложка на всю высоту). */
  'player.style': 'standard' as 'standard' | 'vinyl' | 'large',
  'player.surface_material': 'matte' as PlayerSurfaceMaterial,
  'player.surface_opacity': DEFAULT_SURFACE_OPACITY as number,
  /** Стиль визуализатора: волна или столбцы. */
  'player.visualizer_style': 'wave' as 'wave' | 'bars',
  /** Спектр звука на дне полноэкранного плеера (тихо, за текстом). */
  'player.visualizer_full': false,
  /** Строка «Почему этот трек» под артистом у треков Sonar Mix. */
  'player.wave_why': false,
  /** Перезаливы (TITLE_SPLIT «Показ»): в плеере — настоящий артист и чистое название, мелко «залил …». */
  'lyrics.reupload_display': true,
  /** Тип ползунка прогресса (Плеер → Вид). */
  'player.waveform': false,
  'player.slider': 'normal' as 'normal' | 'thin' | 'smooth' | 'wavy' | 'wave_bars',
  /** Маленькая копия обложки в углу большой. */
  'player.pip_cover': false,
  /** Кнопка таймера сна в плеере. По умолчанию нет: нужна немногим и бросается в глаза (владелец 2026-11-22). */
  'player.sleep_button': false,
  'integrations.discord.enabled': true,
  'integrations.discord.cover': true,
  'integrations.discord.progress': true,
  /** Заголовок «Слушает …»: исполнитель / трек / «исполнитель — трек» / «трек — исполнитель» / Sonar. */
  'integrations.discord.status_format': 'artist' as 'artist' | 'title' | 'artist_title' | 'title_artist' | 'app',
  'integrations.discord.artist_photo': true,
  'integrations.discord.show_paused': false,
  'integrations.discord.button_listen': true,
  'integrations.discord.button_download': true,
  'system.autostart': true,
  /** Где действуют сочетания (`HotkeyScope`): только в окне · ещё и пока открыто мини-окно / оверлей · везде,
   *  даже из трея (hotkeys.rs). Старое `hotkeys.enabled = true` читается как `global` — `settings-migrate.ts`. */
  'hotkeys.scope': 'app' as 'app' | 'top' | 'global',
  /** Пульт с iPhone по Wi-Fi (remote/): сервер в локальной сети и объявление `_sonar._tcp`. Только на этом устройстве. */
  'remote.enabled': false,
  /** Действие (`HOTKEY_ACTIONS`) → сочетание (коды KeyboardEvent.code); пустая строка — без клавиши. Чего нет
   *  в сохранённой карте (новые действия) — берётся отсюда. Всё, что может работать по всей системе, — с
   *  Ctrl+Alt: голый Ctrl+O / Ctrl+T перехватил бы «Открыть» и «Новую вкладку» во всех программах. */
  'hotkeys.map': {
    toggle: isMac ? 'Ctrl+Alt+KeyP' : 'Ctrl+Alt+Space',
    next: 'Ctrl+Alt+ArrowRight',
    prev: 'Ctrl+Alt+ArrowLeft',
    seek_back: '',
    seek_fwd: '',
    volume_up: 'Ctrl+Alt+ArrowUp',
    volume_down: 'Ctrl+Alt+ArrowDown',
    mute: isMac ? 'Ctrl+Alt+KeyU' : 'Ctrl+Alt+KeyM',
    shuffle: '',
    repeat: '',
    like: 'Ctrl+Alt+KeyL',
    search: 'Slash',
    lyrics: 'Ctrl+KeyL',
    queue: isMac ? 'Ctrl+KeyJ' : 'Ctrl+KeyQ',
    settings: 'Ctrl+Comma',
    wave: '',
    overlay: 'Ctrl+Alt+KeyO',
    mini: 'Ctrl+Alt+KeyT',
    window: 'Ctrl+Alt+KeyS',
  } as Record<string, string>,
  /** Быстрое окно (Ctrl+K) — только внутри окна Sonar, от `hotkeys.scope` не зависит; пусто — выключено. */
  'hotkeys.quick': 'Ctrl+KeyK',
  /** Только идентификаторы действий, без запросов, имён и истории. */
  'hotkeys.favorites': [] as string[],
  'system.tray': true,
  /** Новинки исполнителей: колокольчик справа сверху и тост «У … вышел …» (lib/new-releases.svelte.ts). */
  'notify.releases': true,
  /** Новое личное сообщение, когда Sonar закрыт, — пуш ботом в Telegram (сервер читает из синка, api/dm.py). */
  'notify.messages': true,
  /** Реакции друзей на «сейчас играет»: тост в Sonar и сообщение бота, когда Sonar закрыт (PACK_2 §12). */
  'notify.reactions': true,
  /** Память колокольчика «Новинки»: что уже открывали и о чём уже был тост (ссылки релизов, остаются на устройстве). */
  'notify.releases_seen': [] as string[],
  'notify.releases_toasted': [] as string[],
  'system.power_saving': 'background' as 'off' | 'minimized' | 'background',
  /** Настроение Sonar Mix (`WAVE_MODES`); старое `new` («Незнакомое») читается как `own` — `settings-migrate.ts`. */
  'wave.mode': 'own' as 'own' | 'fun' | 'calm' | 'sad' | 'hard' | 'night' | 'sleep' | 'popular' | 'focus' | 'fresh',
  /** Вкус по артистам (Плеер → Вкус, меню трека): ключ — имя в нижнем регистре, `never` — не ставить в Sonar Mix и
   *  похожие, `more` / `less` — признак оценки волны (`wave.rs` `artist_prefs`). Ядро — `lib/artist-prefs-core.ts`. */
  'wave.artist_prefs': {} as ArtistPrefs,
  'wave.discovery': 'medium' as 'low' | 'medium' | 'high',
  'wave.track_language': 'any' as 'any' | 'en' | 'ru',
  'wave.genre': 'any' as 'any' | 'rap',
  /** Закрытые крестиком подсказки «Может, чаще?» на экране «Вкус»: `<вид>:<ключ артиста>` → когда закрыли (мс);
   *  не показываются 30 дней (`lib/taste-shades.ts` `tasteHints`). */
  'wave.taste_hidden': {} as Record<string, number>,
  /** Итоги, которые уже открывали или закрыли на Главной: id через запятую (`month-2026-11,year-2026`), до 24 последних; пусто — никакие. */
  'stats.recap_seen': '' as string,
  /** Музыка итогов: с первого слайда играет трек №1 периода (`lib/recap-music-run.svelte.ts`). */
  'stats.recap_music': true,
  'home.sections': { order: [] as string[], hidden: [] as string[] },
  /** Трек-затравка подборки «Похоже на трек» на Главной (`lib/home-mixes.ts` `SeedTrack`); пусто — последний прослушанный. */
  'home.similar_seed': null as { ref: string; title: string; artist: string; cover_url: string | null } | null,
  'obs.style': 'card' as 'card' | 'island' | 'strip',
  'obs.lyrics': false,
  'obs.hide_paused': true,
  /** Токен ссылки плашки OBS; пусто — плашка выключена (первый создаёт Rust при запуске). */
  'obs.token': '' as string,
  'update.auto_check': true,
  'update.auto_download': true,
  'update.channel': 'stable' as 'stable' | 'beta' | 'dev',
  /** `build_channels` из последнего успешного `/me` (docs/UPDATE_CHANNELS.md): по нему «Только мне» видно и без
   *  сервера Sonar. Только это устройство (`update.*` в синк не идёт), выход из аккаунта стирает. */
  'update.known_channels': [] as string[],
  'update.reviewed_account': '', // strictly local: exact account choosing the reviewed feed
}
export type SettingKey = keyof typeof DEFAULTS
type Value<K extends SettingKey> = (typeof DEFAULTS)[K]
const PREVIEW_EFFECTS = ['appearance.anim_track', 'appearance.anim_like', 'appearance.loading'] as const
type PreviewEffect = (typeof PREVIEW_EFFECTS)[number]

/** Заставка (index.html) рисуется раньше, чем настройки дочитываются из базы, — ей нужен свой
 *  быстрый флаг: «Звук при запуске» дублируется в localStorage. */
function mirrorSplashSound(on: boolean) {
  try {
    localStorage.setItem('sonar.splash_sound', on ? '1' : '0')
  } catch {
    // хранилище недоступно — заставка просто молчит
  }
}

class Settings {
  primaryLibrary = false
  private values = $state<Record<string, unknown>>({})
  private profileOverrides = $state<Record<string, ProfileV2RuntimeValue>>({})
  private profileListDrafts = $state<Record<string, ProfileV2RuntimeValue[]>>({})
  private previewChoices = $state<Record<string, unknown>>({})
  private profileScopeToken = $state<string | undefined>(undefined)
  private readonly profileKeyRevisions = new Map<string, number>()
  private profileEditTail: Promise<void> = Promise.resolve()
  private queuedProfileEdits = new Map<string, { token: string }>()
  loaded = $state(false)
  /** База не отдала настройки: значения — по умолчанию. Кто хранит в настройках память (новинки), писать её не должен. */
  loadFailed = false
  private loading: Promise<void> | null = null
  private readRevision = 0
  readonly #wavePickRevision = new WavePickRevision()
  waveOptionsRevision = $state(0)

  private observeWaveSettings() {
    const choices = waveChoices(this.get('wave.discovery'), this.get('wave.track_language'), this.get('wave.genre'))
    this.waveOptionsRevision = this.#wavePickRevision.observe(waveChoiceKey(this.get('wave.mode'), choices))
  }
  /** Поменяли до того, как база дочиталась, — после загрузки эти значения не перетираются. */
  private early: Record<string, unknown> = {}

  load(): Promise<void> {
    if (this.loading) return this.loading
    const revision = ++this.readRevision
    this.loading = api
      .allSettings()
      .then((all) => {
        if (revision !== this.readRevision) return
        this.loadFailed = false
        const { __primary_library, ...values } = all
        this.primaryLibrary = __primary_library === true
        this.values = { ...migrateSettings(values), ...this.early }
        this.early = {}
        this.observeWaveSettings()
        mirrorSplashSound(this.get('audio.splash_sound'))
      })
      .catch(() => {
        if (revision === this.readRevision) this.loadFailed = true
      })
      .finally(() => { if (revision === this.readRevision) this.loaded = true })
    return this.loading
  }

  /** Presentation-only projection. Neither base values, mirrors, nor unioned values are written to sync here. */
  replaceProfileOverrides(profile: ProfileV2Overlay) {
    if (this.profileScopeToken !== profile.scopeToken) this.previewChoices = {}
    this.profileScopeToken = profile.scopeToken
    acceptLibraryStamp(profile.scopeToken)
    const next = Object.fromEntries(profile.values)
    // A reset may clear this list without changing the native session token.
    for (const key of Object.keys(this.profileListDrafts)) {
      if (!Object.hasOwn(next, key)) {
        delete this.profileListDrafts[key]
        this.queuedProfileEdits.delete(key)
      }
    }
    // Per-key invalidation is important: unrelated effects (e.g. hotkeys and glass) must not run on a profile import.
    for (const key of Object.keys(this.profileOverrides)) {
      if (!Object.hasOwn(next, key)) {
        delete this.profileOverrides[key]
        this.bumpProfileValue(key)
      }
    }
    for (const [key, value] of Object.entries(next)) {
      const previous = this.profileOverrides[key]
      if (previous !== value && (typeof value !== 'object' || JSON.stringify(previous) !== JSON.stringify(value))) {
        this.profileOverrides[key] = value
        this.bumpProfileValue(key)
      }
    }
    this.observeWaveSettings()
  }

  hasProfileOverride(key: string): boolean {
    return this.profileOverrides[key] !== undefined && Object.hasOwn(this.profileOverrides, key)
  }

  /** A non-secret native generation, invalidated on every account boundary including same-id relogin. */
  verifiedProfileStamp(): string | undefined { return this.profileScopeToken }

  /** Only the native legacy importer calls this, with its committed allowlisted keys. No global
   * preferences reload can come back late and repaint an unrelated session. */
  projectCommittedPreset(values: Record<string, string | boolean>) {
    this.values = { ...this.values, ...values }
    this.observeWaveSettings()
  }

  hasVerifiedProfileScope(): boolean { return !!this.profileScopeToken }

  private bumpProfileValue(key: string) { this.profileKeyRevisions.set(key, this.profileValueRevision(key) + 1) }
  profileValueRevision(key: string): number { return this.profileKeyRevisions.get(key) ?? 0 }

  /** Includes fields owned by specialized player stores, not just entries in DEFAULTS. */
  effectiveValue(key: string): unknown {
    if (key === 'appearance.app_icon' || key === 'appearance.font_weight') return this.normalValue(key)
    return this.hasProfileOverride(key) ? this.profileListDrafts[key] ?? this.profileOverrides[key] : this.normalValue(key)
  }

  normalValue(key: string): unknown {
    // Removed choices must not remain hidden, unchangeable customizations on Windows.
    // Keep storage/wire compatibility with legacy profiles, but the effective value is fixed.
    if (key === 'appearance.app_icon') return isMac && isAppIcon(this.values[key]) ? this.values[key] : 'puff'
    if (key === 'appearance.font_weight') return 'auto'
    const value = this.values[key]
    return value == null && Object.hasOwn(DEFAULTS, key) ? DEFAULTS[key as SettingKey] : value
  }

  get<K extends SettingKey>(key: K): Value<K> {
    const value = this.effectiveValue(key)
    if (key === 'tabs.style' && (value === 'round' || value === 'full')) return 'default' as Value<K>
    if (key === 'appearance.window_buttons' && value === 'auto') return 'windows' as Value<K>
    return value as Value<K>
  }

  /** До ответа Windows только образец и его переключатели показывают новый эффект.
   * Сам плеер и сохранение стиля по-прежнему читают подтверждённые настройки. */
  previewChoice<K extends PreviewEffect>(key: K): Value<K> {
    return (this.previewChoices[key] ?? this.get(key)) as Value<K>
  }

  async saveReviewedAccount(id: string) {
    await this.load()
    await api.setSetting('update.reviewed_account', id)
    this.values = { ...this.values, 'update.reviewed_account': id }
  }

  /** Only a deliberate change gets to remove an override. The paired native write handles the base and override together. */
  editProfileOverride(key: string, value: unknown): boolean {
    const scopeToken = this.profileScopeToken
    if (!this.hasProfileOverride(key) && (!scopeToken || this.queuedProfileEdits.get(key)?.token !== scopeToken)) return false
    if (!scopeToken) return true // Never fall through to a base write with an unconfirmed renderer scope.
    const epoch = importScopeEpoch()
    const operation = { token: scopeToken }
    this.queuedProfileEdits.set(key, operation)
    if (PREVIEW_EFFECTS.some(effect => effect === key)) this.previewChoices[key] = value
    const localList = key === 'appearance.custom_styles' || key === 'audio.eq_presets'
    if (localList && this.hasProfileOverride(key) && Array.isArray(value)) this.profileListDrafts[key] = value
    this.profileEditTail = this.profileEditTail.catch(() => {}).then(async () => {
      const current = () => epoch === importScopeEpoch() && scopeToken === this.profileScopeToken
      try {
        if (!current() || (localList && this.queuedProfileEdits.get(key) !== operation)) return
        const result = await invoke<ProfileV2ManualAcceptance>('set_profile_v2_preference', { scopeToken, key, value })
        if (!current() || result.scopeToken !== scopeToken || result.accepted.key !== key) return
        if (!result.accepted.localOnly) this.values = { ...this.values, [key]: result.accepted.value }
        publishProfileV2Overlay(result)
      } catch {
        if (current()) {
          const [{ toast }, { t }] = await Promise.all([import('./toast.svelte'), import('./i18n.svelte')])
          if (current()) toast.show(t('Не удалось сохранить настройки'))
        }
      } finally {
        if (this.queuedProfileEdits.get(key) === operation) {
          this.queuedProfileEdits.delete(key)
          delete this.previewChoices[key]
          if (localList) delete this.profileListDrafts[key]
        }
      }
    })
    return true
  }

  async saveMusicFolders(folders: string[]) {
    const key = 'storage.music_folders'
    await api.setSetting(key, folders)
    this.values = { ...this.values, [key]: folders }
  }

  set<K extends SettingKey>(key: K, value: Value<K>, source: 'user' | 'system' = 'user') {
    if (source === 'user' && this.editProfileOverride(key, value)) return
    if (!this.loaded) this.early[key] = value
    this.values = { ...this.values, [key]: value }
    if (key === 'wave.mode' || key === 'wave.discovery' || key === 'wave.track_language' || key === 'wave.genre') this.observeWaveSettings()
    if (key === 'notify.releases_seen' || key === 'notify.releases_toasted') {
      void api.setSetting(key, value, this.profileScopeToken).catch(() => {})
    } else {
      void api.setSetting(key, value).catch(() => {})
    }
    if (key === 'audio.splash_sound') mirrorSplashSound(value as boolean)
  }

  /** Стиль мини-плеера: пресет выставляет фон, прогресс, обложку и форму. */
  setMiniStyle(style: MiniStyle) {
    this.set('mini.style', style)
    if (style === 'off') return
    const p = MINI_PRESETS[style]
    this.set('mini.background', p.bg)
    this.set('mini.progress', p.progress)
    this.setMiniCover(p.cover)
    this.setMiniShape(p.shape)
  }

  /** Обложка мини-плеера: по умолчанию (чуть скруглённая) или круглая. */
  setMiniCover(cover: 'default' | 'circle') {
    this.set('mini.cover_shape', cover)
    this.set('mini.cover_round', MINI_COVER_ROUND[cover])
  }

  /** Форма мини-плеера (и левой панели): по умолчанию или капсула. */
  setMiniShape(shape: 'default' | 'capsule') {
    this.set('mini.shape', shape)
    this.set('mini.shape_round', MINI_SHAPE_ROUND[shape])
  }

  /** Значение уже записано в базу другим путём (меню трея → Rust) — только обновить зеркало, без записи. */
  mirror<K extends SettingKey>(key: K, value: Value<K>) {
    this.values = { ...this.values, [key]: value }
    if (key === 'wave.mode' || key === 'wave.discovery' || key === 'wave.track_language' || key === 'wave.genre') this.observeWaveSettings()
  }

  /** Нативная смена медиатеки произошла до события. Не переносим черновики старого владельца в новую. */
  changeLibrary(): Promise<void> {
    this.primaryLibrary = false
    this.loaded = false
    this.loadFailed = false
    this.values = {}
    this.early = {}
    this.profileListDrafts = {}
    this.previewChoices = {}
    this.queuedProfileEdits.clear()
    return this.reload()
  }

  /** После «Сбросить настройки». */
  async reload() {
    this.loading = null
    await this.load()
  }
}

export const settings = new Settings()
