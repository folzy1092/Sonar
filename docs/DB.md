# Sonar — схема базы (SQLite)

Файл `server/data/sonar.db`, режим WAL. Id — ULID-строки с префиксом (`u_`, `pl_`, `d_`…).
Время — `INTEGER` миллисекунды Unix. `rev` — значение глобального счётчика `sync_rev`
на момент изменения (для `/sync/pull`).

**Сервер на деле (2026-11-25, этап 3 `SERVER_PROMPT.md`):** таблиц `likes`, `playlists`, `playlist_items`,
`settings`, `dislikes`, `track_prefs` на сервере нет — он хранит синк как хаб ПК (`store/hub.rs`), не разбирая
значения: так новый тип клиента не требует правок сервера. Таблицы ниже — схема клиентов (ПК — локальный SQLite).

```sql
CREATE TABLE sync_rows (          -- строка синка: (тип, ключ) → JSON, value_json NULL — удалено
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  type TEXT NOT NULL,             -- like | playlist | playlist_item | setting | player_state | track_pref | dislike | wave_event
  key TEXT NOT NULL, value_json TEXT, rev INTEGER NOT NULL, client_ts INTEGER NOT NULL,
  PRIMARY KEY (user_id, type, key));
CREATE INDEX sync_rows_rev ON sync_rows(user_id, rev);
CREATE TABLE sync_ops (user_id TEXT NOT NULL, op_id TEXT NOT NULL, at INTEGER NOT NULL,  -- виденные op_id, 30 дней
  PRIMARY KEY (user_id, op_id));
CREATE TABLE sync_rev (id INTEGER PRIMARY KEY CHECK (id = 1), value INTEGER NOT NULL);   -- один счётчик на сервер
-- tracks сервера: + artists_json, url (карточки из серверных записей); player_state: + device_id, state_json (PUT /player/state)
-- tracks сервера пополняет и PUT /player/state (state.track играющего трека, не чаще раза в сутки на ref — чарты, этап 8)
-- player_state: + play_device, play_at, play_json — «где правда играло» для «Продолжить с …» (этап 8): играет — это
--   устройство; пауза — только если играло оно же (восстановленный трек на паузе с другого устройства не перебивает)
-- plays: + индекс plays_ref_time (ref, played_at) — «впервые сыграно за неделю» в чартах
```

Префиксы `ref` — из реестра сервисов (полная таблица и правило разбора — `API.md` §2 «Префиксы ref»):

| id | key | трек | альбом | артист | плейлист |
|---|---|---|---|---|---|
| `sc` | `soundcloud` | `sc:` | `scalb:` | `sca:` | `scpl:` |
| `ym` | `yandex` | `ym:` | `ymalb:` | `yma:` | `ympl:` |
| `yt` | `youtube` | `yt:` | `ytalb:` | `yta:` | `ytpl:` |
| `vk` | `vk` | `vk:` | `vkalb:` | `vka:` | `vkpl:` |
| `sp` | `spotify` | `sp:` | `spalb:` | `spa:` | `sppl:` |
| `local` | `local` | `local:` | — | — | — |

Работают `sc`, `ym`, `yt`, `vk`, `sp` и `local` (Spotify — медиатека и ссылки; ключ `sp_dc` — только в keyring / Keychain под
key `spotify`, в базу не попадает, API.md §2 «Spotify»). Префикс — текст до первого `:`, сравнивается целиком. Не сервисы: `pl_…`, `similar:<ref>`.

```sql
CREATE TABLE users (
  id            TEXT PRIMARY KEY,
  number        INTEGER UNIQUE NOT NULL,        -- #104633, по порядку
  login         TEXT UNIQUE NOT NULL COLLATE NOCASE,  -- не меняется (только админ)
  username      TEXT UNIQUE NOT NULL COLLATE NOCASE,  -- @username, меняется
  display_name  TEXT NOT NULL,
  avatar_path   TEXT,                           -- data/avatars/<id>.jpg
  bg_path       TEXT,                           -- data/backgrounds/<id>.<jpg|mp4>
  bg_kind       TEXT,                           -- image | video
  password_hash TEXT,                           -- NULL, если вошёл только через Telegram
  tg_id         INTEGER UNIQUE,
  tg_username   TEXT,
  is_admin      INTEGER NOT NULL DEFAULT 0,
  banned        INTEGER NOT NULL DEFAULT 0,
  ban_reason    TEXT,                           -- причина бана из админки (миграция в server/sonar/db.py COLUMNS)
  banned_at     INTEGER,
  ban_until     INTEGER,                        -- при banned = 1: до какого момента (мс); NULL — навсегда (sonar/bans.py)
  dev           INTEGER NOT NULL DEFAULT 0,     -- 1 — аккаунт разработчика: видит каналы dev, beta, release (build_access.py; миграция db.COLUMNS)
  beta          INTEGER NOT NULL DEFAULT 0,     -- 1 — владелец выдал бету по логину: видит beta и release
  created_at    INTEGER NOT NULL
);

CREATE TABLE sessions (                         -- одна строка = одно устройство в «Устройствах» (API.md §1)
  id            TEXT PRIMARY KEY,               -- d_... (id сессии, в API — Device.id)
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  token_hash    TEXT UNIQUE NOT NULL,           -- sha256(session)
  device_id     TEXT NOT NULL,                  -- постоянный id от клиента: iPhone — UUID из Keychain, ПК — HWID
  device_name   TEXT NOT NULL,                  -- «iPhone 15 Pro», «Windows 10 (Folzy)»; пользователь может переименовать
  platform      TEXT NOT NULL,                  -- ios | windows | android | browser (веб-сессия сайта, device_id = web_…, API.md §1а)
  os            TEXT,                           -- «iOS 18.1», «Windows 10 22H2»
  app_version   TEXT,                           -- последняя версия Sonar, о которой сообщило устройство
  build         INTEGER,
  created_at    INTEGER NOT NULL,               -- вход; моложе 24 ч — завершать другие сессии нельзя
  last_seen_at  INTEGER NOT NULL,               -- последний запрос (и PUT /me/device при запуске)
  UNIQUE (user_id, device_id)                   -- повторный вход с того же устройства заменяет строку
);

CREATE TABLE tg_requests (                      -- быстрый вход и привязка
  id            TEXT PRIMARY KEY,
  secret_hash   TEXT UNIQUE NOT NULL,
  purpose       TEXT NOT NULL,                  -- login | link
  user_id       TEXT REFERENCES users(id),      -- для link — кто привязывает; для login — кто вошёл
  device_json   TEXT,
  status        TEXT NOT NULL DEFAULT 'pending',-- pending | approved | rejected | expired
  session_plain TEXT,                           -- отдаётся один раз в poll, потом стирается
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL
);

-- Стартовые артисты (1.2.0). Без backfill: отсутствие строки = существующий аккаунт, не показывать.
-- Регистрация создаёт строку в транзакции пользователя; первое решение и удаление сериализуются BEGIN IMMEDIATE.
CREATE TABLE onboarding_artists (
  user_id        TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  status         TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','selected','skipped')),
  services_json  TEXT NOT NULL DEFAULT '[]', -- порядок явно подтверждённых и ещё подключённых сервисов; очищаем при решении
  generations_json TEXT NOT NULL DEFAULT '{}', -- ревизии подтверждения/отключения по источнику, без данных аккаунтов сервиса; очищаем при решении
  artists_json   TEXT NOT NULL DEFAULT '[]'  -- только ref, имя и источник, до двух. Отдельно от лайков и явных предпочтений
);
CREATE TABLE service_accounts (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  service       TEXT NOT NULL,                  -- soundcloud | yandex | youtube | spotify (старые vk не отдаются)
  credentials   BLOB NOT NULL,                  -- Fernet(JSON полей, как в API.md «Сервисы»: client_id, oauth_token / token / cookie / sp_dc)
  ext_user_id   TEXT,
  ext_name      TEXT,
  ext_avatar    TEXT,
  connected_at  INTEGER NOT NULL,
  PRIMARY KEY (user_id, service)
);

-- На сервере (server/sonar/db.py) `tracks` проще: ref, title, artist, duration_ms, artwork_url, artists_json, url,
-- album_ref, album_title (2026-12-02: альбом из карточки PUT /player/state — чарт альбомов), updated_at.
CREATE TABLE tracks (                           -- кэш метаданных
  ref           TEXT PRIMARY KEY,               -- ref трека по таблице префиксов: sc:123 | ym:456
  title         TEXT NOT NULL,
  artist        TEXT NOT NULL,
  artists_json  TEXT,
  album_json    TEXT,
  duration_ms   INTEGER NOT NULL,
  cover_url     TEXT,
  url           TEXT,
  fetched_at    INTEGER NOT NULL,
  tags          TEXT                            -- жанр + теги SoundCloud / жанр Яндекса (миграция 6);
                                                -- пустое значение при upsert старые теги не затирает
);

CREATE TABLE likes (                            -- треки, альбомы, исполнители
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,                  -- по таблице префиксов: sc:/ym: трек, scalb:/ymalb: альбом, sca:/yma: артист
  kind          TEXT NOT NULL,                  -- track | album | artist (вид по префиксу из таблицы, дублируется для индекса)
  added_at      INTEGER NOT NULL,
  deleted       INTEGER NOT NULL DEFAULT 0,     -- tombstone для синка
  rev           INTEGER NOT NULL,
  PRIMARY KEY (user_id, ref)
);

CREATE TABLE playlists (
  id            TEXT PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name          TEXT NOT NULL,
  cover_path    TEXT,                           -- NULL → коллаж из 4 обложек
  hidden        INTEGER NOT NULL DEFAULT 0,
  source_ref    TEXT,                           -- scpl:… / ympl:… / ytpl:… если перенесён
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL,
  deleted       INTEGER NOT NULL DEFAULT 0,
  rev           INTEGER NOT NULL
);

CREATE TABLE playlist_items (
  id            TEXT PRIMARY KEY,
  playlist_id   TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,
  position      REAL NOT NULL,                  -- дробные позиции: вставка без перенумерации
  added_at      INTEGER NOT NULL,
  added_by      TEXT REFERENCES users(id),      -- кто добавил; только в совместном плейлисте (API.md §4 «Совместные плейлисты»)
  deleted       INTEGER NOT NULL DEFAULT 0,
  rev           INTEGER NOT NULL
);
CREATE INDEX playlist_items_pl ON playlist_items(playlist_id, position);

-- Участники совместного плейлиста (2026-11-22). Владелец — playlists.user_id, сюда не пишется.
-- На клиенте (Windows, миграция № 15) таблицы нет: playlists.collab_json — {owner, collaborators}
-- из синка как есть (NULL — обычный плейлист), playlist_items.added_by — username.
CREATE TABLE playlist_collaborators (
  playlist_id   TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  added_at      INTEGER NOT NULL,
  PRIMARY KEY (playlist_id, user_id)
);
CREATE INDEX playlist_collaborators_user ON playlist_collaborators(user_id);

CREATE TABLE settings (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  key           TEXT NOT NULL,                  -- appearance.cover_theme
  value_json    TEXT NOT NULL,
  client_ts     INTEGER NOT NULL,               -- для «побеждает позднее»
  rev           INTEGER NOT NULL,
  PRIMARY KEY (user_id, key)
);

CREATE TABLE player_state (
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  device_id     TEXT,
  ref           TEXT,
  context       TEXT,
  is_playing    INTEGER NOT NULL DEFAULT 0,
  position_ms   INTEGER NOT NULL DEFAULT 0,
  queue_json    TEXT,
  queue_index   INTEGER,
  shuffle       INTEGER NOT NULL DEFAULT 0,
  repeat        TEXT NOT NULL DEFAULT 'off',
  updated_at    INTEGER NOT NULL,               -- время сервера при приёме
  rev           INTEGER NOT NULL
);

CREATE TABLE plays (
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,
  artist        TEXT NOT NULL,                  -- денормализовано для быстрых топов
  context       TEXT,
  played_at     INTEGER NOT NULL,
  listened_ms   INTEGER NOT NULL,
  scrobbled     INTEGER NOT NULL DEFAULT 0,
  UNIQUE (user_id, ref, played_at)              -- повторная отправка пачки не дублирует
);
CREATE INDEX plays_user_time ON plays(user_id, played_at);
CREATE INDEX plays_time ON plays(played_at, user_id);  -- сервер: дашборд админки читает прослушивания всех за период
-- сервер: что уже импортировано из выгрузки ListenBrainz / Last.fm (POST /plays/import) — повтор не дублирует
CREATE TABLE plays_imported (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  played_at     INTEGER NOT NULL,
  key           TEXT NOT NULL,                  -- sha1(исполнитель \0 название)[:16], нормализованные
  PRIMARY KEY (user_id, played_at, key)
) WITHOUT ROWID;
-- таблица `lastfm` (сессии скробблинга) убрана 2026-11-30: сервер стирает её при запуске (`db.DROPPED`)

CREATE TABLE api_keys (
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  key_hash      TEXT UNIQUE NOT NULL,           -- sha256, для поиска по запросу
  key_enc       TEXT NOT NULL,                  -- Fernet: токен виден в боте всегда (BOT.md §2.6а)
  created_at    INTEGER NOT NULL
);

CREATE TABLE track_prefs (                      -- «Запомнить» скорость и т.п. для трека
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,
  speed         REAL,                           -- 0.5 … 2.0
  lyrics_offset_ms INTEGER,
  eq_json       TEXT,                           -- эквалайзер трека (с 2026-11-16 не используется: кривая одна, audio.eq)
  sound_json    TEXT,                           -- «Для этого трека» (2026-11-22): {rate, pitch, linked, reverb 0…1 (0 — выкл), eq: [12]|null, space 0…16 (0 — выкл; нет поля — 0)}; speed = rate для старых клиентов
  source        TEXT,                           -- «Играть из» (2026-11-25; Windows — миграция № 19): sc | ym | yt, NULL — «Авто»
  moods         TEXT,                           -- свои теги настроения (2026-12-03; Windows — миграция № 21): JSON-массив ключей run|work|night|sleep|chill|sad|party, NULL — нет
  deleted       INTEGER NOT NULL DEFAULT 0,
  rev           INTEGER NOT NULL,
  PRIMARY KEY (user_id, ref)
);

CREATE TABLE catalog (                          -- кэш альбомов и исполнителей (как tracks)
  ref           TEXT PRIMARY KEY,               -- scalb:/ymalb: | sca:/yma: (таблица префиксов) | similar:<ref трека>
  kind          TEXT NOT NULL,                  -- album | artist | similar (кэш «похожих» волны, 24 ч, только локально)
  json          TEXT NOT NULL,                  -- Album / Artist (API.md §3) | [Track] для similar
  fetched_at    INTEGER NOT NULL
);
CREATE INDEX likes_kind ON likes(user_id, kind, deleted, added_at);

CREATE TABLE lyrics_cache (                     -- только на клиенте (ПК/iOS), не на сервере
  ref           TEXT PRIMARY KEY,
  json          TEXT,                           -- Lyrics (docs/LYRICS.md §1); NULL = «не найдено»
  source        TEXT,                           -- lrclib | genius
  fetched_at    INTEGER NOT NULL,
  used_at       INTEGER,                        -- последнее прослушивание; хранится 7 дней, у Любимых 14
  translations  TEXT                            -- ПК, миграция № 20 (PACK_2 §3): {язык: ответ POST /lyrics/translate};
                                                -- новый текст стирает; iPhone — файлы Caches/lyrics-translations
);

CREATE TABLE dislikes (                         -- 👎 своей волны (SPEC §3.7): трек больше не ставится
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,
  artist        TEXT NOT NULL,
  added_at      INTEGER NOT NULL,
  deleted       INTEGER NOT NULL DEFAULT 0,     -- снятый 👎 — tombstone для синка
  rev           INTEGER NOT NULL,
  PRIMARY KEY (user_id, ref)
);

CREATE TABLE search_history (                   -- история поиска (миграция 9), только локально, в синк не идёт
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL,
  kind          TEXT NOT NULL,                  -- query | track | artist | album | playlist
  query         TEXT NOT NULL DEFAULT '',       -- запрос (у результата — с которого открыли)
  ref           TEXT,                           -- открытый результат
  title         TEXT,
  subtitle      TEXT,
  cover_url     TEXT,
  at            INTEGER NOT NULL
);                                              -- повтор поднимает наверх, храним последние 100
CREATE INDEX search_history_time ON search_history(user_id, at);

CREATE TABLE skips (                            -- ручной пропуск в волне с оценкой < 0 (WAVE.md 1.3) — минус артисту и треку
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,
  artist        TEXT NOT NULL,
  played_ms     INTEGER NOT NULL,
  at            INTEGER NOT NULL
);
CREATE INDEX skips_user_time ON skips(user_id, at);

CREATE TABLE wave_events (                      -- журнал волны (WAVE.md, этап 6); едет в синк аккаунта (миграция № 8, WAVE.md §3а)
  id            TEXT PRIMARY KEY,               -- we_… (глобально уникальный); строки старше 180 дней удаляются при запуске
  user_id       TEXT NOT NULL,
  device_id     TEXT NOT NULL,                  -- d_… — откуда событие
  rev           INTEGER NOT NULL,               -- выдача и исход поднимают rev (синк)
  session_id    TEXT NOT NULL,                  -- сессия волны (создаёт клиент)
  ref           TEXT NOT NULL,
  artist        TEXT NOT NULL,                  -- главный артист, нижний регистр
  mode          TEXT NOT NULL,                  -- own | hard | calm | sad | fun | new
  source        TEXT NOT NULL,                  -- similar | hop2 | liked | artist | seed
  seed_ref      TEXT,                           -- от какого сида пришёл
  features_json TEXT,                           -- Features на момент выдачи (wave.rs), по ним подбирают веса
  served_at     INTEGER NOT NULL,
  reward        REAL,                           -- оценка исхода (WAVE.md 1.3); пусто, пока трек не сыгран
  listened_ms   INTEGER,
  ended_at      INTEGER
);
CREATE INDEX wave_events_time ON wave_events(user_id, served_at);
CREATE INDEX wave_events_ref ON wave_events(session_id, ref);
-- iPhone (2026-12-03): без таблицы — Application Support/Sonar/wave_events.json, массив строк выше без user_id, rev и
-- features_json (Core/Sync/WaveEvents.swift `WaveEventLog`); держит 60 дней, исход не перезаписывается (как COALESCE ПК).

CREATE TABLE notifications (
  id            TEXT PRIMARY KEY,
  user_id       TEXT REFERENCES users(id) ON DELETE CASCADE,   -- NULL = всем (рассылка)
  title         TEXT,
  text          TEXT NOT NULL,
  created_at    INTEGER NOT NULL
);

CREATE TABLE notification_reads (
  user_id         TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  notification_id TEXT NOT NULL REFERENCES notifications(id) ON DELETE CASCADE,
  PRIMARY KEY (user_id, notification_id)
);

CREATE TABLE sync_rev (id INTEGER PRIMARY KEY CHECK (id = 1), value INTEGER NOT NULL);

-- только клиент (Windows, миграция № 8): курсоры синка и id устройства
CREATE TABLE sync_state (key TEXT PRIMARY KEY, value TEXT NOT NULL);
-- device_id — d_…; pushed_rev — до какого локального rev всё отправлено (неотправленное = rev новее);
-- pulled_rev — до какого серверного rev получено; plays_uploaded_id — курсор POST /plays.
-- pending_blobs — JSON-список [{type, key, sha, bytes, rev}]: крупные значения (картинки профиля), которые pull отдал
--   заглушкой {"$blob", "bytes"} и которые ещё надо докачать (GET /sync/blob/<sha>, Range по 12 КБ); запись снимается,
--   когда значение применено, строку заменили, сервер ответил 404 или sha трижды не сошёлся; при смене sync_target — очищается.
-- like_cards_bumped — флаг «сделано»: один раз у живых лайков альбомов и исполнителей с карточкой в catalog
--   поднят rev (каждому свой), чтобы карточка ушла на сервер вместе с лайком.
-- Пришедшее с сервера пишется с rev = 0 (обратно не едет); своё неотправленное изменение строки
-- пришедшее не перезаписывает.

-- только клиент (Windows, миграция № 10): локальные файлы — «Папки с музыкой» (NEXT_PROMPT этап 10).
-- Только на этом устройстве, в синк не идёт; лайки и плейлисты хранят обычный ref.
CREATE TABLE local_files (
  ref           TEXT PRIMARY KEY,               -- local:<sha1 пути> — стабилен, пока файл лежит на месте
  path          TEXT UNIQUE NOT NULL,           -- полный путь файла
  mtime         INTEGER NOT NULL,               -- время изменения, мс; вместе с size решает, читать ли теги заново
  size          INTEGER NOT NULL,
  title         TEXT NOT NULL,                  -- из тегов (lofty), иначе из имени «Исполнитель - Название»
  artist        TEXT NOT NULL,                  -- пусто — «Неизвестный исполнитель»
  album         TEXT,
  duration_ms   INTEGER NOT NULL,
  cover_path    TEXT                            -- кэш обложек: covers/local-<sha1 картинки>.<ext>
);
-- Скан пишет и метаданные в tracks (Любимые и плейлисты видят новые теги). Пропавший файл и папка,
-- которой сейчас нет (флешка), строк не теряют — трек приходит с available = false («Файл не найден» с
-- «Найти в сервисах»). Строка удаляется, только если её папку убрали из storage.music_folders или файл
-- переехал (в тех же папках есть файл того же размера с теми же названием и исполнителем); обход
-- остановлен на 50 000 файлах — непросмотренные строки не трогаются. Неиспользуемые обложки local-* чистятся.

-- только клиент (Windows, миграция № 11): резервный сервис (NEXT_PROMPT этап 4, services/fallback.rs).
-- Свой сервис трек не играет — ищем тот же в другом (порядок audio.fallback_order); найденное и
-- «не нашлось» запоминаются, чтобы не искать заново. Только на этом устройстве, в синк не идёт.
CREATE TABLE track_alias (
  source_ref    TEXT NOT NULL,                  -- трек, который не играет: sc:… / ym:… / sp:…
  service       TEXT NOT NULL,                  -- где искали: короткий id реестра (sc, ym, yt, vk)
  alias_ref     TEXT,                           -- найденный тот же трек; NULL — там его нет
  found_at      INTEGER NOT NULL,               -- мс
  PRIMARY KEY (source_ref, service)
);
-- Сверка строгая (providers/matching.rs): длительность ±3 с, исполнитель, название, те же «версии»
-- (remix, live, slowed…). Найденное живёт, пока не перестанет играть (тогда ищется заново); «не
-- нашлось» — 7 дней, старше чистится при запуске. Метаданные найденного трека пишутся в tracks.
-- iPhone до сервера — без таблицы: пары держатся в памяти на сеанс (Core/Providers/MusicCore+Fallback.swift).

-- Умные плейлисты (NEXT_PROMPT этап 6; Windows — миграция № 12). Треков не хранят: при каждом открытии
-- считаются заново по правилам из plays, likes и playlist_items. Формат rules_json — общий для ПК и iPhone,
-- docs/PLATFORMS.md «Умные плейлисты». Синк — позже (поля deleted и rev уже под него).
CREATE TABLE smart_playlists (
  id            TEXT PRIMARY KEY,               -- sm_<16 hex>
  user_id       TEXT NOT NULL,
  name          TEXT NOT NULL,
  rules_json    TEXT NOT NULL,                  -- {"v":1,"source":…,"match":…,"conditions":[…],"sort":…,"limit":…}
  created_at    INTEGER NOT NULL,               -- мс
  updated_at    INTEGER NOT NULL,               -- мс
  deleted       INTEGER NOT NULL DEFAULT 0,
  rev           INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX smart_playlists_user ON smart_playlists(user_id, deleted);
-- iPhone до сервера: Application Support/Sonar/smart.json — [{id, name, rules, created_at, updated_at}]
-- (rules — тот же объект, не строка); дата лайка — likedAt в library.json.

-- Карта исполнителей (Медиатека → Исполнители → Карта; Windows — миграция № 13). Граф считается на
-- лету из likes, playlist_items, plays и tracks (artist_graph/); здесь — только то, что пришлось скачать.
-- Подписки исполнителей SoundCloud: кто на кого подписан — связь «подписаны друг на друга» / «подписан».
-- Качается фоном пачками с паузами, живёт 7 дней; 404 — пустой список, 429 — пауза на 30 мин.
CREATE TABLE artist_follows (
  artist_ref    TEXT PRIMARY KEY,               -- sca:<id> — чьи подписки
  follows_json  TEXT NOT NULL,                  -- [Artist] (docs/API.md), до 200 штук
  fetched_at    INTEGER NOT NULL                -- мс
);
-- Треки «фантомных» плейлистов сервисов (лайки SoundCloud, «Мне нравится» Яндекса…), которые ещё не
-- перенесены в Sonar: только ref, метаданные — в tracks. Обновляются раз в сутки, целиком по source_ref.
CREATE TABLE artist_phantom_tracks (
  source_ref    TEXT NOT NULL,                  -- scpl:likes | ympl:likes | ytpl:likes | vkpl:likes | sppl:likes
  ref           TEXT NOT NULL,                  -- sc:… / ym:… — трек
  fetched_at    INTEGER NOT NULL,               -- мс
  PRIMARY KEY (source_ref, ref)
);
-- iPhone — карты пока нет.

-- только клиент (Windows, миграция № 16): что из сервисов лежит на диске и играет без сети (OFFLINE.md §7.1).
-- Пишет кэш треков (track_cache → offline_index.rs), при запуске сверяется с папкой кэша. В синк не идёт.
-- Доступно в офлайне (offline_refs) = offline_tracks ∪ local_files ∪ source_ref двойников (track_alias) из кэша.
CREATE TABLE offline_tracks (
  ref           TEXT PRIMARY KEY,               -- sc:… / ym:… — трек
  file          TEXT NOT NULL,                  -- имя файла в папке кэша (<key>.audio)
  mime          TEXT NOT NULL,
  bytes         INTEGER NOT NULL,
  quality       TEXT,                           -- пока не заполняется (этап 2)
  kind          TEXT NOT NULL,                  -- cache — лёг сам; pinned — «Скачать» (этап 2)
  added_at      INTEGER NOT NULL,               -- мс
  last_played   INTEGER,
  meta_json     TEXT NOT NULL                   -- снимок Track (API.md): офлайн-список показывает название, даже если tracks переписали
);
CREATE INDEX offline_tracks_file ON offline_tracks(file);

-- только клиент (Windows, миграция № 17): сведение (BLEND.md §5). В синк не идёт.
CREATE TABLE blend_analysis (                   -- анализ трека: темп, сетка, такты, фразы, тональность, громкость
  ref           TEXT PRIMARY KEY,
  version       INTEGER NOT NULL,               -- ANALYSIS_VERSION; другая — пересчёт при следующем проигрывании
  data_json     TEXT NOT NULL,                  -- BlendAnalysis (player/blend/analysis.ts)
  analyzed_at   INTEGER NOT NULL                -- мс
);
CREATE TABLE blend_ratings (                    -- 👍/👎 прошлому переходу (BLEND.md §8.6)
  id            INTEGER PRIMARY KEY,
  from_ref      TEXT NOT NULL,
  to_ref        TEXT NOT NULL,
  kind          TEXT NOT NULL,                  -- bass | filter | echo | smooth | drop
  score         INTEGER NOT NULL,               -- +1 / −1
  at            INTEGER NOT NULL                -- мс
);
CREATE INDEX blend_ratings_kind ON blend_ratings(kind, at);

-- только клиент (Windows, миграция № 18): хаб синка по Wi‑Fi, пока нет сервера (API.md §10 «Синк по Wi‑Fi»).
-- ПК отвечает привязанным телефонам как сервер; сам меняется с хабом через sync_once. На сервер не едет.
CREATE TABLE hub_rows (                         -- копия строк синка хаба: как server-side sync_rows
  kind          TEXT NOT NULL,                  -- like | playlist | playlist_item | setting | dislike | track_pref | wave_event
  key           TEXT NOT NULL,
  value_json    TEXT,                           -- NULL — удалено
  rev           INTEGER NOT NULL,               -- глобальный rev хаба
  client_ts     INTEGER NOT NULL,               -- для «побеждает позднее» у настроек
  PRIMARY KEY (kind, key)
);
CREATE INDEX hub_rows_rev ON hub_rows(rev);
CREATE TABLE hub_ops (op_id TEXT PRIMARY KEY);  -- виденные op_id: повтор не применяется
CREATE TABLE hub_peers (                        -- когда телефон последний раз синкался («Система → Пульт»)
  device_id     TEXT PRIMARY KEY,
  last_sync     INTEGER NOT NULL                -- секунды
);
-- sync_state.sync_target — с кем синкались: lan | server; сменилась сторона — pushed_rev и pulled_rev с нуля.

-- Быстрые ссылки входа и репорты — схема в BOT.md §6 (auth_links, reports)

-- Статус (SPEC §3.11), только на сервере
CREATE TABLE status_checks (                    -- сырые проверки раз в 5 мин, хранятся 7 дней
  at            INTEGER NOT NULL,               -- мс
  item          TEXT NOT NULL,                  -- api | bot | storage | site | soundcloud | yandex | lrclib | genius | telegram
  ok            INTEGER NOT NULL,
  ms            INTEGER,
  note          TEXT,                           -- текст ошибки
  PRIMARY KEY (item, at)
);
CREATE TABLE status_daily (                     -- свёртка по дням, хранится 90 дней
  day           TEXT NOT NULL,                  -- YYYY-MM-DD (UTC)
  item          TEXT NOT NULL,
  ok_count      INTEGER NOT NULL,
  total         INTEGER NOT NULL,
  PRIMARY KEY (item, day)
);
```

Объёмы: `plays` ≈ 100 строк × 10 пользователей × 365 дней ≈ 365 тыс. строк ≈ 40 МБ в год.
Старше 2 лет можно сворачивать в помесячные агрегаты — пока не нужно.

## Медиатека iPhone (клиент, 2026-12-03, `ios/Sonar/Core/Storage/LibraryDB.swift`)

`Application Support/Sonar/library.sqlite` — те же имена таблиц и столбцов, что выше, без `user_id` и `rev` (на телефоне
один пользователь, ревизии ведёт журнал синка). Схема — `PRAGMA user_version = 2` (2 — столбец `track_prefs.moods`, 2026-12-03; версия 1 получает его `ALTER TABLE`), WAL. Пишется снимком в одной транзакции.

```sql
CREATE TABLE likes (ref TEXT PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'track', added_at INTEGER,
                    pos INTEGER NOT NULL);           -- pos — свой порядок Любимых
CREATE TABLE tracks (ref TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, duration_ms INTEGER NOT NULL,
                     cover_url TEXT, json TEXT NOT NULL);  -- json — Track целиком (Codable)
CREATE TABLE track_prefs (ref TEXT PRIMARY KEY, speed REAL, sound_json TEXT, source TEXT, moods TEXT);
                                                     -- sound_json — TrackSound, source — «Играть из», moods — свои теги
CREATE TABLE dislikes (ref TEXT PRIMARY KEY, added_at INTEGER);
```

Переезд: при запуске `library.json` (если есть и читается) пишется в базу и переименовывается в `library.json.migrated`;
битый JSON не трогаем. JSON, оставленный откатом на старую сборку, при следующем обновлении переезжает снова.
База не открылась — `LibraryStore` живёт на JSON, как раньше.

**Android** (A3, 2026-12-08, `android/.../core/storage/LibraryDB.kt`): та же схема и `user_version = 2`, WAL, файл
`library.sqlite` в `filesDir`. Лайки из старого `LikeStore` (SharedPreferences, A2) переезжают один раз (`LegacyLikes`).
Плейлисты — `collections.json`, как на iPhone.

## Снимок очереди плеера (клиенты, RELIABILITY_7 п.7, 2026-12-17)

Только на устройстве, на сервер не уходит. По аккаунту (`id` пользователя, без входа — `local`) две ячейки: `cur` —
последняя запись, `prev` — предыдущая; у каждой SHA-256 тела и `seq` (растёт, запись с `seq` ≤ текущей отвергается).
Счётчик `attempts` — сколько запусков подряд начали восстановление и не дошли до конца: 0 → `cur`, 1 → `prev`, ≥ 2 →
снимки аккаунта стираются, запуск без восстановления. Тело — JSON `v:2`: треки (без временных адресов потока и токенов),
порядок игры, текущий, позиция, шаффл, повтор, контекст и его заголовок. Выход из аккаунта стирает всё.

**Windows** (`store/mod.rs`, миграция 22, `windows/src-tauri/src/store/snapshot.rs`):

```sql
CREATE TABLE player_snapshots (
  account TEXT NOT NULL, slot TEXT NOT NULL CHECK (slot IN ('cur', 'prev')), seq INTEGER NOT NULL,
  body TEXT NOT NULL, sha256 TEXT NOT NULL, saved_at INTEGER NOT NULL, PRIMARY KEY (account, slot)
);
CREATE TABLE player_snapshot_meta (account TEXT PRIMARY KEY, attempts INTEGER NOT NULL DEFAULT 0);
```

**iPhone** — `Application Support/Sonar/player/<sha256(account)>/{cur,prev,attempts}` (`PlaybackSnapshotStore.swift`);
старый `player-state.json` переезжает один раз. **Android** — `filesDir/player/<sha256(account)>/{cur.json,prev.json,attempts}`
(`PlaybackSnapshotStore.kt`). Запись атомарная (временный файл → rename).

## releases — проверенные версии (бот, BOT.md §2.6г, 2026-11-17)

| Поле | Тип | Что |
|---|---|---|
| `id` | INTEGER PK | |
| `platform` | TEXT | `windows` / `ios` |
| `version` | TEXT | подпись: `0.1.42`, `ios-build-229` |
| `url` | TEXT | https-ссылка на сборку или страницу релиза |
| `notes` | TEXT | «Что нового» |
| `audience` | TEXT | `all` / `only` / `except` |
| `targets` | TEXT (JSON) | ключи аккаунтов: `u:<username>`, `l:<логин>`, `n:<номер>`, `tg:<id>` |
| `active` | INTEGER | 1 — закреплена, 0 — снята |
| `created_at` | INTEGER | мс |
| `alerted_at` | INTEGER NULL | когда разослан алерт |

## builds — выпущенные сборки (сервер, админка «Сборки», 2026-11-26)

`update_artifacts` хранит неизменяемые метаданные подписанного тега (SHA-256, размер, дата UTC в мс и JWS CI). Запись сохраняется после очистки файла, чтобы тег нельзя было использовать повторно с другим содержимым. `update_decisions` хранит цель и номер ревизии для хеша области аккаунта, платформы и канала. Срок и временные ссылки в БД не записываются. [Подписанная лента](UPDATE_SIGNING.md)

Файлы лежат в `data/builds/<канал>/<платформа>/<тег>/` (имя файла своё — `Sonar-setup.exe` / `Sonar.app.tar.gz` / `Sonar.ipa` / `Sonar.apk`).
Для каждой платформы и канала `builds.prune` оставляет файлы трёх последних публикаций,
старшей общедоступной версии и общедоступных сборок, закреплённых на сайте.
Только что перевыпущенный тег сохраняется до следующей очистки с исходной датой.
Для остальных сборок остаются строки истории с `file = ''` и `size = 0`.
Явное удаление через `builds.remove` стирает и строку.

| Поле | Тип | Что |
|---|---|---|
| `id` | INTEGER PK | |
| `platform` | TEXT | `windows` / `macos` / `ios` / `android` |
| `channel` | TEXT | `release` / `beta` / `dev` (2026-12-07, Э9): CI кладёт только в `dev`, дальше — руками владельца (`builds.promote`); старые строки `beta` остались бетой |
| `tag` | TEXT | теги `windows-v0.3.12`, `macos-v1.2.0+42`, `ios-build-751`, `android-build-751` |
| `version` | TEXT | `0.3.12` |
| `build` | INTEGER NULL | CFBundleVersion iPhone, versionCode Android или номер новой Windows CI. У архивных Windows NULL. |
| `notes_json` | TEXT | «Что нового» по языкам: `{"ru": "…", "en": "…"}` (ru и en обязательны) |
| `signature` | TEXT NULL | содержимое `.sig` для `tauri-plugin-updater` (Windows) |
| `file` | TEXT | путь от `data/builds` |
| `size` | INTEGER | байты, сверены с релизом |
| `sha256` | TEXT | хэш скачанного файла |
| `published_at` | INTEGER | мс. Для новых Windows берётся исходная дата выпуска на GitHub, включая перенос между каналами. |
| `published_by` | TEXT | логин админа |
| `revoked` | INTEGER | 1 — отозвана (не отдаётся, `/downloads/…/<тег>/…` → 404) |
| `audience_json` | TEXT NULL | кому видна: JSON-список id пользователей или словарь `{"ids": [...], "percent": 1…99, "deep": true}` — эти люди, процент людей канала (2026-12-02) и/или подписчики Sonar Deep (2026-12-12; флаг динамический — Deep проверяется по `subs.effective` в момент запроса, а не списком на день выпуска; `percent` и `ids` необязательны, выпуск «только Deep» — `{"ids": [], "deep": true}`). Битые данные — закрыто, а не «всем»: нечитаемый процент у словаря — 0 %, словарь без людей, процента и `deep: true` — тоже 0 % (видят только люди из списка, если они есть). NULL — всем (2026-11-30) |
| `minimum` | TEXT NULL | «обязательно ниже»: ПК — версия `0.3.0`, iPhone — номер сборки; NULL — не обязательное |
| `on_site` | INTEGER | 1 — версия видна на сайте в «Скачать» (админка «Показывать на сайте», 2026-12-06); текущая релизная видна всегда, без флага. Только у `release`; повторный выпуск флаг не трогает. Миграция: `db.COLUMNS`, `NOT NULL DEFAULT 0` |

`UNIQUE (platform, channel, tag)`: повторный выпуск той же сборки обновляет тексты и снимает отзыв.

## build_pauses, rollout_alerts — пауза распространения сборки (сервер, RELIABILITY_7 п.4, 2026-12-17)

`build_pauses` — строка на каждую паузу; действующая — `resumed_at IS NULL`, не больше одной на сборку (частичный уникальный индекс `build_pauses_active`). Ставит сторож выпуска (`rollout_guard.py`, `paused_by = auto`) или владелец в админке (`paused_by` — id администратора); снимает только владелец (`resumed_at`, `resumed_by`, запись в `admin_audit`). Сборка на паузе не предлагается ни лентами обновлений, ни сайтом, ни загрузками, закрепление на неё не действует, охват и перенос в канал запрещены; файл не удаляется, `prune` его не трогает. Повторный выпуск того же тега паузу не снимает.

| Поле | Тип | Что |
|---|---|---|
| `id` | INTEGER PK | |
| `build_id` | INTEGER | `builds.id` |
| `paused_at` | INTEGER | мс |
| `paused_by` | TEXT | `auto` или id администратора |
| `reason_json` | TEXT | авто: `{"rule": "crash_rate_growth", "since", "until", "sample", "baseline", "thresholds"}`; вручную: `{"rule": "manual"}` |
| `resumed_at` | INTEGER | мс; NULL — пауза действует |
| `resumed_by` | TEXT | id администратора |

`rollout_alerts` — какие уведомления сторожа уже доставлены: первичный ключ (`build_id`, `kind`), `kind` — `pause` (поставлена автопауза), `would_pause` (правило сработало, но режим «только предупреждать» или сборку уже возобновляли вручную), `low_data` (рост сбоев при малой выборке или без достаточной базы), `created_at` — мс. Повторный расчёт не шлёт уведомление второй раз; недоставленное повторяется на следующем проходе.

## feature_flag_revisions — дистанционное отключение функций (сервер, RELIABILITY_7 п.6, 2026-12-17)

Журнал ревизий флагов (`feature_flags.py`): действует ревизия с наибольшим `revision`; правка, снятие и откат пишут новую строку, старые не меняются. Флаг только выключает функцию из реестра `REGISTRY` на платформы до `until`; подписанный документ отдаёт `GET /config` ([API.md](API.md) «Флаги функций»).

| Поле | Тип | Что |
|---|---|---|
| `revision` | INTEGER PK | max(прошлая + 1, мс записи): растёт и после восстановления БД из копии |
| `flags_json` | TEXT | `{"<имя>": {"platforms": ["ios", …], "until": мс}}` — полное состояние после ревизии |
| `reason` | TEXT | причина, 1…500 символов |
| `created_by` | TEXT | id администратора |
| `created_at` | INTEGER | мс |
| `rollback_of` | INTEGER | `revision`, который откатили; NULL — обычная правка |

## Короткие ссылки (сервер, PACK_1 §2, 2026-11-29)

```sql
CREATE TABLE shares (
  code        TEXT PRIMARY KEY,                -- 7 знаков base62
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  track_key   TEXT NOT NULL,                   -- сервис + id: тот же трек от того же человека — тот же код
  data_json   TEXT NOT NULL,                   -- данные как в хэше длинной ссылки, by — из сессии
  created_at  INTEGER NOT NULL,
  UNIQUE (user_id, track_key)
);
CREATE INDEX sync_rows_type_key ON sync_rows(type, key);   -- названия треков в админке (track_meta.py)
```

## Снимки плейлистов и альбомов (сервер, PACK_2 §7, 2026-11-30)

```sql
CREATE TABLE list_shares (                     -- страница /p/<код> (list_shares.py)
  code        TEXT PRIMARY KEY,                -- 7 знаков base62, общий алфавит с shares
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  snap_key    TEXT NOT NULL,                   -- без source: sha256 нормализованного снимка (тот же снимок — тот же код); с source: sha256("src:"+source), постоянный
  kind        TEXT NOT NULL,                   -- playlist | album
  data_json   TEXT NOT NULL,                   -- {kind, name, artist?, cover?, total?, tracks}; by — при выдаче, из users
  created_at  INTEGER NOT NULL,
  UNIQUE (user_id, snap_key)
);
CREATE INDEX list_shares_user_at ON list_shares(user_id, created_at);   -- лимит 20 новых в сутки

-- «Вместе» (community.py, API.md §5а-1): колонки добавляются миграцией `db.COLUMNS` (ALTER TABLE, если нет)
ALTER TABLE list_shares ADD COLUMN opens INTEGER NOT NULL DEFAULT 0;   -- открытия GET /share/p/<код> не владельцем, раз в сутки на пару
ALTER TABLE list_shares ADD COLUMN saves INTEGER NOT NULL DEFAULT 0;   -- «Сохранить к себе», раз на пользователя
-- живая ссылка (2026-12-07): id плейлиста на клиенте (`pl:<id>`, 1–80 знаков [A-Za-z0-9:_-]); NULL — обычный снимок.
-- С source повторная отправка обновляет data_json и kind той же строки (тот же код, created_at не трогаем, в лимит не идёт)
ALTER TABLE list_shares ADD COLUMN source TEXT;
CREATE UNIQUE INDEX list_shares_source ON list_shares(user_id, source) WHERE source IS NOT NULL;   -- создаётся в db._migrate после ALTER
CREATE TABLE list_share_opens (                -- кто открывал: нужна для «раз в сутки» и счёта за неделю; строки старше 7 суток стираются
  code TEXT NOT NULL REFERENCES list_shares(code) ON DELETE CASCADE,
  who  TEXT NOT NULL,                          -- u:<user_id> или ip:<адрес>
  day  INTEGER NOT NULL,                       -- дни с 1970-01-01 (UTC)
  PRIMARY KEY (code, who, day)
) WITHOUT ROWID;
CREATE INDEX list_share_opens_day ON list_share_opens(day);
CREATE TABLE list_share_saves (
  code TEXT NOT NULL REFERENCES list_shares(code) ON DELETE CASCADE,
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  at INTEGER NOT NULL,
  PRIMARY KEY (code, user_id)
) WITHOUT ROWID;
CREATE INDEX list_share_saves_at ON list_share_saves(at);
```

## Снимки эквалайзера сообщества (сервер)

`community_eq_presets`: ID пресета, `author_id` (FK на `users`, CASCADE), `name`, `gains_json`, `version`, `created_at`.
Лента читает индекс по `(created_at, id)`, лимит автора — индекс по `author_id`. Только явно опубликованные кривые;
личные пресеты не копируются. См. [COMMUNITY_EQ.md](COMMUNITY_EQ.md).

## Вебхуки (сервер, PACK_2 §8, 2026-12-01)

```sql
CREATE TABLE webhooks (                        -- webhooks.py; не больше 3 на пользователя
  id          TEXT PRIMARY KEY,                -- 16 hex
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  url         TEXT NOT NULL DEFAULT '',        -- устарела, всегда '' (раньше — открытый адрес; старые строки шифрует Webhooks.__init__, идемпотентно)
  url_enc     TEXT,                            -- адрес — https, проверен check_url; Fernet тем же ключом, что secret_enc (в адресе токен Discord); в API — только маска
  secret_enc  TEXT NOT NULL,                   -- секрет подписи, Fernet ключом сервера (не хэш: HMAC нужен сам секрет)
  events      TEXT NOT NULL,                   -- через запятую: track.started,track.liked
  enabled     INTEGER NOT NULL DEFAULT 1,      -- 0 — выключен после 20 неудач подряд; «Проверить» с успехом включает
  fails       INTEGER NOT NULL DEFAULT 0,      -- неудачных доставок подряд
  last_status INTEGER, last_error TEXT, last_at INTEGER,   -- последний ответ: HTTP-код (0 — не соединился) и текст ошибки
  created_at  INTEGER NOT NULL
);
CREATE INDEX webhooks_user ON webhooks(user_id);
-- player_state: + started_json — {device_id: ref}, какой трек на каждом устройстве уже дал track.started (до 5 устройств;
--   пауза и продолжение того же трека — не событие, два устройства с разными треками не перебивают друг друга)
-- player_streams — порядок снимков плеера (API.md «/player/stream»): одна запись на login-сессию,
--   generation растёт при открытии потока, nonce делает повтор открытия идемпотентным, seq — последний принятый снимок
CREATE TABLE player_streams (
  session_id    TEXT PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,
  generation    INTEGER NOT NULL,
  nonce         TEXT NOT NULL,
  seq           INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;
```

## Свои тексты и промахи (сервер, PACK_1 §5, 2026-11-29)

```sql
CREATE TABLE lyrics_translations (              -- перевод текстов (PACK_2 §3), кэш по тексту, а не по ref
  text_hash TEXT NOT NULL,                      -- sha256 нормализованного текста (строчные, пробелы схлопнуты), 32 знака
  lang      TEXT NOT NULL,                      -- ru | en | uk | es | de | pl
  json      TEXT NOT NULL,                      -- [{tr, translit|null}] по строкам запроса
  at        INTEGER NOT NULL,
  PRIMARY KEY (text_hash, lang)
);
CREATE TABLE lyrics_translate_usage (           -- новых переводов (не из кэша) в сутки на пользователя, до 30
  user_id TEXT NOT NULL,
  day     TEXT NOT NULL,                        -- YYYY-MM-DD, UTC
  n       INTEGER NOT NULL,
  PRIMARY KEY (user_id, day)
);
CREATE TABLE lyrics_overrides (                 -- свой текст на трек из админки «Тексты»
  ref     TEXT NOT NULL,
  scope   TEXT NOT NULL,                        -- 'all' — всем; user_id — только этому пользователю
  synced  INTEGER NOT NULL,                     -- есть таймкоды [мм:сс.xx]
  text    TEXT NOT NULL,                        -- LRC или обычный текст как есть, до 256 КБ
  source  TEXT NOT NULL,                        -- paste | file | lrclib:<id>
  set_by  TEXT NOT NULL,                        -- логин админа
  set_at  INTEGER NOT NULL,
  PRIMARY KEY (ref, scope)
);
CREATE TABLE lyrics_misses (                    -- «текст не нашёлся» от клиентов (POST /lyrics/misses), без пользователя
  ref      TEXT PRIMARY KEY,
  artist   TEXT,
  title    TEXT,
  count    INTEGER NOT NULL DEFAULT 1,
  first_at INTEGER NOT NULL,
  last_at  INTEGER NOT NULL,
  ignored  INTEGER NOT NULL DEFAULT 0           -- «Игнорировать» в админке: из списка вон
);
CREATE TABLE public_lyrics_cache (               -- GET /public/lyrics (PACK_3 §4): ответ страницы трека сайта
  key   TEXT PRIMARY KEY,                       -- «первый исполнитель|название», оба нормализованы (только ответы Genius)
  plain TEXT,                                   -- текст без таймкодов (30 дней); NULL — промах (сутки)
  at    INTEGER NOT NULL
);                                              -- не больше 3000 строк: при чистке старые сверх предела удаляются
```
Правила разбора перезаливов (`GET /lyrics/rules`) — kv `lyrics_rules`, формат `updates/lyrics-rules.json`.

## Админка и дашборд (сервер, 2026-11-22)

Таблицы в `server/sonar/db.py`; новые колонки старой базы добавляет `_migrate` (`COLUMNS`). Таблица `sessions` (выше)
на сервере уже создаётся — из неё карточка пользователя берёт устройства, а `POST /events` — пользователя и платформу.

```sql
CREATE TABLE events (                           -- события клиентов (API.md «POST /events»)
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  device_id     TEXT NOT NULL,                  -- из сессии
  platform      TEXT NOT NULL,                  -- windows | ios | android | other — из сессии
  kind          TEXT NOT NULL,                  -- open — открыл плеер, play — начал трек
  service       TEXT,                           -- soundcloud | yandex | youtube | vk | spotify | local — из префикса ref
  ref           TEXT, artist TEXT, title TEXT,  -- только у play
  at            INTEGER NOT NULL,               -- мс, время устройства
  day           TEXT NOT NULL,                  -- YYYY-MM-DD в поясе SONAR_ADMIN_TZ (Europe/Riga) — группировка без вычислений
  UNIQUE (device_id, kind, at)                  -- повтор пачки не удваивает
);
CREATE INDEX events_kind_day ON events(kind, day, user_id);   -- «слушали», топы
CREATE INDEX events_day_user ON events(day, user_id);         -- «открыли», DAU/WAU/MAU
CREATE INDEX events_user_at ON events(user_id, at);           -- карточка, последний заход

CREATE TABLE subscriptions (                    -- Sonar Deep: одна строка — один период
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  plan          TEXT NOT NULL,                  -- ping | echo | pod | fleet (server/sonar/subs.py, зеркало lib/subscription.ts)
  kind          TEXT NOT NULL,                  -- new — первая у человека, renew — была раньше
  source        TEXT NOT NULL,                  -- manual (админка) | platega (оплата на сайте) | balance (с баланса)
  started_at    INTEGER NOT NULL,               -- продление встаёт в конец текущего периода
  ends_at       INTEGER NOT NULL,
  amount        INTEGER NOT NULL DEFAULT 0,     -- ₽ целыми; 0 — подарок, в выручку не идёт
  currency      TEXT NOT NULL DEFAULT 'RUB',
  note          TEXT,
  created_at    INTEGER NOT NULL
);
CREATE INDEX subscriptions_user ON subscriptions(user_id, ends_at);
CREATE INDEX subscriptions_created ON subscriptions(created_at);
CREATE INDEX subscriptions_ends ON subscriptions(ends_at);

-- Оплата Sonar Deep (2026-12-02, server/sonar/payments.py, API.md §4а)
CREATE TABLE sub_seats (                        -- места в подписке: Echo — 1, Pod — 2, Fleet — 3; у человека одно
  member_id     TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  owner_id      TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  added_at      INTEGER NOT NULL                -- после понижения тарифа действуют первые по этому времени
);
CREATE INDEX sub_seats_owner ON sub_seats(owner_id, added_at);

CREATE TABLE payments (                         -- заказ до формы Platega, статус — из вебхука
  id            TEXT PRIMARY KEY,               -- p_<base64url>, у Platega — payload; секрет для GET /pay/orders/{id}
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  plan          TEXT NOT NULL,
  months        INTEGER NOT NULL,               -- 1 | 3 | 6 | 12
  amount        INTEGER NOT NULL,               -- ₽, считает сервер
  currency      TEXT NOT NULL DEFAULT 'RUB',
  method        INTEGER,                        -- код способа Platega; NULL — выбор на форме
  provider_id   TEXT UNIQUE,                    -- transactionId Platega
  status        TEXT NOT NULL,                  -- created · pending · paid · canceled · failed · refunded · chargeback · disputed
  sub_id        INTEGER,                        -- строка subscriptions после оплаты
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL,
  checked_at    INTEGER,                        -- последний запрос статуса у Platega
  paid_at       INTEGER
);
CREATE INDEX payments_user ON payments(user_id, created_at);
CREATE INDEX payments_status ON payments(status, created_at);

-- Тестовый заказ остается mismatch после сверки; событие pay_test_review в admin_audit хранит оператора и причину.
CREATE TABLE balance_ledger (                   -- внутренний баланс: сумма строк, ₽; не выводится
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  delta         INTEGER NOT NULL,
  reason        TEXT NOT NULL,                  -- referral (20 % оплаты приглашённого) · referral_back · spend · reset · admin_adjust (ручная корректировка админки, без заказа)
  payment_id    TEXT,
  from_user     TEXT,
  created_at    INTEGER NOT NULL
);
CREATE INDEX balance_user ON balance_ledger(user_id, created_at);
CREATE UNIQUE INDEX balance_once ON balance_ledger(payment_id, reason) WHERE payment_id IS NOT NULL;

CREATE TABLE deep_chat (                        -- кому бот выдал ссылку в группу подписчиков (SONAR_DEEP_CHAT_ID)
  user_id       TEXT PRIMARY KEY,               -- без каскада: удалённого всё равно выгнать
  tg_id         INTEGER NOT NULL,
  invited_at    INTEGER NOT NULL
);

CREATE TABLE deep_reminders (                   -- напоминания бота об окончании своей Deep (bot/deep.py), по одному на вид
  user_id       TEXT NOT NULL,                  -- без каскада, как deep_chat
  ends_at       INTEGER NOT NULL,               -- конец подписки, о котором напомнили: продлили — конец другой, напомним заново
  kind          TEXT NOT NULL,                  -- week (за 7 дней) · day (за сутки) · ended (после конца, не позже 3 суток)
  sent_at       INTEGER NOT NULL,               -- строка `ended` без отправки — «подписку оборвали намеренно» (возврат, «Снять подписку» в админке): subs.silence_ended
  PRIMARY KEY (user_id, ends_at, kind)
);

CREATE TABLE tg_seen (                          -- «@ник → Telegram ID» по сообщениям в группах (bot/chatmod.py, BOT.md §2.12м)
  username      TEXT PRIMARY KEY COLLATE NOCASE,-- без «@»; Bot API по нику не ищет, поэтому запоминаем сами
  tg_id         INTEGER NOT NULL,               -- сменил ник — старая строка того же tg_id удаляется; индекс tg_seen_id
  seen_at       INTEGER NOT NULL                -- мс; обновляется не чаще раза в час на человека
);

CREATE TABLE admins (                           -- свой вход админки, не аккаунт Sonar
  id            INTEGER PRIMARY KEY,
  login         TEXT UNIQUE NOT NULL COLLATE NOCASE,
  password_hash TEXT NOT NULL,                  -- argon2id; заводской folzy — случайный пароль, один раз в журнал
  must_change   INTEGER NOT NULL DEFAULT 1,     -- 1 — до смены пароля видна только форма смены
  created_at    INTEGER NOT NULL,
  changed_at    INTEGER,
  user_id       TEXT REFERENCES users(id) ON DELETE CASCADE  -- NULL — владелец; иначе вход помощника (право panel)
);
CREATE TABLE admin_sessions (
  token_hash    TEXT PRIMARY KEY,               -- sha256 cookie sonar_admin
  admin_id      INTEGER NOT NULL REFERENCES admins(id) ON DELETE CASCADE,
  csrf          TEXT NOT NULL,                  -- токен форм этой сессии
  ip TEXT, user_agent TEXT,
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL                -- 12 ч
);
-- Квитанции успешно отправленных из админки форм выдачи/снятия подписки (1.2.0).
-- Остаются до удаления пользователя, без TTL: повтор даже после перезапуска не меняет срок.
-- Не содержат текст заметки, параметры оплаты или данные сессии. Это не очередь доставки уведомлений.
CREATE TABLE admin_sub_receipts (
  operation_key TEXT PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  fingerprint   TEXT NOT NULL
) WITHOUT ROWID;
CREATE TABLE admin_audit (                      -- журнал действий админки
  id            INTEGER PRIMARY KEY,
  at            INTEGER NOT NULL,
  admin         TEXT NOT NULL,
  action        TEXT NOT NULL,                  -- login | password | ban | unban | set_login | grant_sub | revoke_sub | settings | grant_staff | revoke_staff
  target        TEXT,                           -- users.id, если про пользователя
  detail        TEXT                            -- JSON
);
-- Настройки без деплоя — в kv под ключами setting:<ключ> (admin/prefs.py), умолчания — в коде.
-- Остальные служебные ключи kv (оплата и сайт, 2026-12):
--   pay:last_check        мс — когда касса Platega последний раз ответила на сверку заказа (api/pay.py)
--   pay:last_callback     «мс:код ответа» последнего колбэка кассы (проверочные запросы админки не считаются)
--   pay:kassa_check       JSON {at, items} — итог последней проверки «Касса» в админке (admin/kassa.py)
--   paynotify:<ключ>      метка «сообщение в группу поддержки уже ушло» (pay_notify.py): значение — мс; ключ — id платежа
--                         кассы + статус, refundId возврата, «<заказ>:stuck», «<заказ>:recon-error», «kassa:<хеш>»
-- Таблица pay_notify_outbox хранит только безопасный текст ожидающего оповещения о зафиксированном расхождении оплаты, ключ дедупа,
-- группу/тему назначения, срок и аренду попытки. Статус платежа и баланс она не меняет.
-- После истечения срока или попыток также сохраняется отметка дедупа в kv, чтобы постоянное событие не ставилось снова.
--   setting:payments_on   1/0 — оплата включена (только выключает; ключи и флаг — в .env)
--   setting:pay_method_<код>  1/0 — способ оплаты Platega включён (2, 3, 11, 12, 13, 14)
--   setting:pay_fee_<код>     ставка комиссии кассы по способу, % (оценка выручки в «Оплатах»); pay_fee_none — «выбор на форме кассы»
--   indexnow:last_ping    секунды (unix) — последняя отправка адресов сайта в IndexNow, не чаще раза в час (indexnow.py)
--   indexnow:last_version версия сайта (`site/.version`) при последней удачной отправке: при старте процесса шлём, только если она сменилась

CREATE TABLE staff (                            -- помощники владельца, страница «Доступ» (staff.py, 2026-11-26)
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  perms         TEXT NOT NULL,                  -- через запятую: panel, server, moderation
  granted_at    INTEGER NOT NULL,
  granted_by    TEXT NOT NULL                   -- логин админа, выдавшего права
);
```

Объём `events`: ~30 открытий и ~1 000 треков в день на 10 человек ≈ 370 тыс. строк в год ≈ 60 МБ с индексами —
в 2 ГБ Velt помещается; когда станет тесно — сворачивать старше года в дневные агрегаты.


## Друзья (сервер, 2026-11-30, `server/sonar/friends.py`)

```sql
CREATE TABLE friend_requests (
  id            TEXT PRIMARY KEY,                -- fr_…
  from_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  to_id         TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  state         TEXT NOT NULL,                  -- pending | declined | cancelled (отозвал отправитель)
  created_at    INTEGER NOT NULL,
  answered_at   INTEGER,                        -- отказ / отзыв: повтор через 7 дней / через сутки от него
  UNIQUE (from_id, to_id)
);
CREATE INDEX friend_requests_to ON friend_requests(to_id, state);
CREATE TABLE friends (                          -- одна строка на пару, a < b
  a             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  b             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  since         INTEGER NOT NULL,
  PRIMARY KEY (a, b)
) WITHOUT ROWID;
CREATE INDEX friends_b ON friends(b);
CREATE TABLE user_blocks (                      -- кто кого заблокировал
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  blocked_id    TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (user_id, blocked_id)
) WITHOUT ROWID;
```

## Совместные плейлисты (сервер, 2026-11-30, `server/sonar/collab.py`)

```sql
CREATE TABLE playlist_collab (                  -- кто в составе; строки плейлиста — у каждого в sync_rows
  playlist_id   TEXT NOT NULL,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  role          TEXT NOT NULL,                  -- owner | member
  added_at      INTEGER NOT NULL,
  PRIMARY KEY (playlist_id, user_id)
) WITHOUT ROWID;
```

## Реакции и предложения (сервер, PACK_2 §12–§13, 2026-12-01, `server/sonar/inbox.py`)

```sql
CREATE TABLE inbox (                             -- входящие от друзей, живут 7 дней (чистка раз в час при записи)
  id          TEXT PRIMARY KEY,                  -- i_<random>
  kind        TEXT NOT NULL,                     -- reaction | suggestion
  from_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  to_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  body_json   TEXT NOT NULL,                     -- {track, emoji?}
  answer      TEXT,                              -- предложение: next | queue | no
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL                   -- курсор GET /inbox?since=
);
CREATE INDEX inbox_to ON inbox(to_id, updated_at);
CREATE INDEX inbox_from ON inbox(from_id, kind, created_at);   -- лимиты: 30 с на реакцию, 20 предложений в сутки
```

## Личные сообщения (сервер, 2026-11-30, `server/sonar/dm.py`)

Таблицы `dm_threads`, `dm_members`, `dm_messages`, `dm_attachments` — как в черновике ниже, с `ON DELETE CASCADE` от
`users` и индексом `dm_messages_time(sent_at)` для чистки старше 30 дней; `dm_threads.room_id` пока без внешнего ключа
(комнат на сервере ещё нет).

## Коды журнала (сервер, 2026-12-07, `server/sonar/log_codes.py`)

```sql
CREATE TABLE log_codes (
  code        TEXT PRIMARY KEY,                       -- SN-XXXXX, 5 знаков без 0 O 1 I L
  user_id     TEXT REFERENCES users(id) ON DELETE SET NULL,   -- кто прислал; без входа или аккаунт удалён — NULL
  device_id   TEXT,                                   -- до 64 знаков
  platform    TEXT,                                   -- до 32
  version     TEXT,                                   -- до 32
  chat_id     INTEGER,                                -- сообщение с файлом в лог-группе; NULL — ссылки нет
  message_id  INTEGER,
  created_at  INTEGER NOT NULL                        -- мс
);
CREATE INDEX log_codes_created ON log_codes(created_at);
```

Сам журнал не хранится. Строки старше 30 дней (`RETENTION_MS`) стираются при выдаче кода, не чаще раза в час.
Ссылка на сообщение — `https://t.me/c/<chat_id без -100>/<message_id>` (`log_codes.link`).

## Данные для обучения Mix и сведения (сервер, 2026-12-13, `server/sonar/telemetry.py`, RELEASE_1.0 §Д)

```sql
CREATE TABLE telemetry_daily (
  id           INTEGER PRIMARY KEY,
  day          TEXT NOT NULL,                         -- день сводки, YYYY-MM-DD (локальный у клиента)
  platform     TEXT NOT NULL,                         -- windows | ios | android
  app_version  TEXT NOT NULL,                         -- до 32 знаков
  received_at  INTEGER NOT NULL,                      -- мс, округлено до начала суток UTC
  payload      TEXT NOT NULL                          -- компактный JSON: {"v":1,"mix":{modes,tracks},"blend":[…]}
);
CREATE INDEX telemetry_daily_received ON telemetry_daily(received_at);
```

**Ни user_id, ни device_id, ни IP, ни User-Agent в таблице нет** — и не должно быть. Повтор дня с того же устройства
сервер отсекает по HMAC(случайный секрет процесса, `user_id|device_id|day`) в памяти; секрет и множество в базу не пишутся,
после перезапуска процесса забываются (повтор дня тогда запишется — приемлемо). `received_at` округлён до начала суток
UTC, чтобы строку нельзя было сопоставить с `sessions.last_seen_at` по миллисекундам. Это не полная анонимность: день,
платформа и версия остаются, а у небольшой группы друзей они могут быть почти уникальны. Пустая сводка (нет ни режимов,
ни треков, ни переходов) не пишется. Строки с `received_at` старше 30 дней (`RETENTION_DAYS`) стираются в `prune_loop`
(раз в час). IP и User-Agent запроса в журнал доступа не пишутся (`QUIET` в `web.py`).

## Наблюдения запусков (контракт v2, `server/sonar/api/telemetry.py`, `launch_stats.py`)

При открытии базы `server/sonar/db.py` создаёт `telemetry_launch_events`, `telemetry_launch_daily`, `telemetry_launch_salts` и индексы, если их ещё нет. Схема таблицы событий при переходе на v2 не менялась (колонки те же), поэтому пересоздавать её не нужно; если схема когда-нибудь разойдётся с кодом, допустимо `DROP` + `CREATE` — таблица v1 на проде не разворачивалась и переносить из неё нечего. Миграция добавляет `observation_started_at` со значением по умолчанию `0` только для самых ранних тестовых баз. Приём выключен по умолчанию (`SONAR_LAUNCH_TELEMETRY_ENABLED`).

`telemetry_launch_events` хранит идентификатор события и наблюдения, серверный HMAC-псевдоним установки (`installation_id`), тип события, округлённые до часа время события, старта и приёма, платформу, версию, сборку, канал, основную версию ОС, семейство устройства, категорию и отпечаток сбоя. **Клиент идентификатор установки не присылает; номеров аккаунта и устройства, IP, имени, путей и текста ошибки в таблицах нет.** `event_id` уникален; ограничения `observation_id, kind` и частичный уникальный индекс разрешают только один исход наблюдения. Дедупликация сохраняется при перезапуске. Индекс `(installation_id, received_at)` нужен для суточного лимита.

**Псевдоним** = `HMAC-SHA256(ключ, json[соль эпохи (hex), user_id, device_id, платформа, сборка, канал])`. Ключ — `SONAR_LAUNCH_TELEMETRY_HMAC_KEY` (не короче 32 байт), в базе его нет. Соль — 32 случайных байта на 14-дневную эпоху старта наблюдения (`observation_started_at // 14 суток`) в `telemetry_launch_salts(epoch INTEGER PRIMARY KEY, salt BLOB)`. Она создаётся при первом событии эпохи (`INSERT OR IGNORE` + `SELECT` в той же транзакции) и удаляется при сворачивании, когда конец эпохи не позже границы закрытия, то есть свёрнуты все её дни: после этого псевдонимы эпохи не восстановить даже при известном ключе. Псевдоним ограничивает связывание, но не гарантирует физически разные устройства; смена эпохи, соли или ключа разрывает сопоставление.

**Приём.** Каждое событие проверяется отдельно (схема, платформа сессии, сборка, окно времени, совместимость с уже записанным); неподошедшие уходят в `rejected` ответа, остальные пишутся в одной транзакции. Сборка (`platform`, `build_id`, `channel`) должна быть выпущенной и не отозванной строкой `builds` в канале события или в младшем (beta видит и релизные сборки, dev — beta и релизные, как `builds.current`): iOS и Android — по колонке `build`, Windows — по номеру CI-сборки `N` из колонки `build` или из версии `X.Y.Z+N`. Суточный лимит — 200 стартов и 200 исходов в UTC-сутки приёма на псевдоним (считается по базе, переживает перезапуск): событие сверх лимита считается принятым, но не записывается.

**Хранение.** День старта закрывается через 14 суток после конца его UTC-дня, поэтому сырые события живут не дольше 15 суток (плюс до часа до ближайшей чистки). При закрытии записи атомарно сворачиваются в `telemetry_launch_daily` и удаляются; одновременно удаляются осиротевшие исходы (старт не пришёл) и соли свёрнутых эпох. Суточные агрегаты содержат измерения сборки и устройства, категорию и отпечаток, количество стартов, успешных, подтверждённых и неизвестных исходов и отдельные числа установок в группах. В них нет event ID и псевдонимов; хранятся 90 суток. Чистка — по расписанию (`prune_loop`) и при приёме событий не чаще раза в час (метка в памяти процесса). Точное число разных установок за период с архивом не вычисляется суммированием дневных групп: панель показывает «н/д», а для групп отпечатков по архивным дням — нижнюю границу. Выборка для панели — `launch_stats.summary`.

Для отмены приёма выключить `SONAR_LAUNCH_TELEMETRY_ENABLED` и перезапустить сервер; таблицы и плановую очистку оставить до истечения их сроков. Ручные отчёты и `telemetry_daily` не зависят от этих таблиц.

## Коды входа с бота (сервер, 2026-12-07, `server/sonar/web_login_codes.py`)

```sql
CREATE TABLE web_login_codes (
  code_hash   TEXT PRIMARY KEY,                       -- sha256 кода (token_urlsafe(24)); сам код не хранится
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  tg_id       INTEGER NOT NULL,                       -- Telegram, которому бот выдал код; сменился или отвязан — код не годится
  created_at  INTEGER NOT NULL,                       -- мс
  expires_at  INTEGER NOT NULL                        -- created_at + 5 минут
);
CREATE INDEX web_login_codes_expires ON web_login_codes(expires_at);
```

Одна попытка: `POST /web/bot-login` стирает строку при любом исходе. Просроченные стираются при выдаче нового кода.

## Обращения в поддержку (сервер, 2026-12-07, `server/sonar/support_store.py`, `bot/support.py`)

Одно хранилище для бота и кабинета сайта (WEB_ACCOUNT Э6).

```sql
CREATE TABLE tickets (
  id          TEXT PRIMARY KEY,                -- token_hex(4), он же номер «#id» в теме
  user_id     TEXT REFERENCES users(id),       -- при удалении аккаунта обнуляется вручную (Accounts.delete)
  tg_id       INTEGER,                         -- NULL: с сайта, Telegram не привязан (раньше NOT NULL)
  kind        TEXT NOT NULL,                   -- support | bug | idea (у бота — bug | idea)
  platform    TEXT NOT NULL,                   -- windows | ios | android | web
  topic_id    INTEGER,                         -- тема форума в группе поддержки
  status      TEXT NOT NULL,                   -- open | closed
  app_version TEXT, os TEXT,
  created_at  INTEGER NOT NULL, closed_at INTEGER,
  topic       TEXT,                            -- error | payment | account | question; только у support с сайта
  source      TEXT NOT NULL DEFAULT 'bot',     -- bot | web
  log_code    TEXT                             -- SN-XXXXX из log_codes
);
CREATE TABLE support_messages (
  id INTEGER PRIMARY KEY, ticket_id TEXT NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
  author TEXT NOT NULL,                        -- user | admin
  text TEXT, file_id TEXT, file_kind TEXT,     -- file_id — вложение из Telegram (в т. ч. ответ владельца файлом)
  created_at INTEGER NOT NULL,
  files TEXT                                   -- JSON-список id из support_files (вложения с сайта) или NULL
);
CREATE TABLE support_files (
  id TEXT PRIMARY KEY,                         -- token_hex(8); на диске — <id>.<расширение>
  user_id TEXT NOT NULL,                       -- чей файл; строки стираются вместе с аккаунтом (без внешнего ключа — файлы с диска стирает код)
  ticket_id TEXT,                              -- NULL, пока загрузка не прикреплена к обращению
  name TEXT NOT NULL, mime TEXT NOT NULL, size INTEGER NOT NULL,
  path TEXT NOT NULL,                          -- абсолютный путь в data_dir/support_files
  token TEXT NOT NULL UNIQUE,                  -- секрет ссылки /api/support/files/<token>
  created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL   -- expires_at = created_at + 30 дней
);
-- индексы (создаются в _migrate, после возможной перестройки tickets): tickets(user_id, created_at), tickets(tg_id, created_at),
-- support_messages(ticket_id, created_at), support_files(ticket_id), support_files(user_id), support_files(expires_at)
```

Миграция старой базы: `tg_id` был `NOT NULL`, а SQLite не снимает это через `ALTER`, поэтому `_migrate` перестраивает
`tickets` по 12 шагам из документации SQLite (`PRAGMA foreign_keys = OFF` → `new_tickets` → копия строк → `DROP` →
`RENAME` → `foreign_key_check`), только если у `tg_id` ещё стоит `NOT NULL`; `support_messages` с `ON DELETE CASCADE`
остаётся рабочей. Бот пишет в самое свежее открытое обращение по `tg_id`. Файлы старше 30 дней и не прикреплённые
старше суток стираются (`support_store.prune`, раз в час при загрузке); общий размер папки ограничен
`SONAR_SUPPORT_FILES_MAX_GB` (10 ГБ).

## Групповые чаты (сервер, 2026-11-30, `server/sonar/groups.py`)

```sql
CREATE TABLE group_chats (id TEXT PRIMARY KEY, kind TEXT NOT NULL, created_at INTEGER NOT NULL);  -- public | deep, заводятся при старте (чат `news` убран 2026-12-15, миграция `_drop_news_chat` стирает его сообщения)
CREATE TABLE group_messages (
  id TEXT PRIMARY KEY, chat_id TEXT NOT NULL REFERENCES group_chats(id) ON DELETE CASCADE,
  from_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, text TEXT NOT NULL DEFAULT '', reply_to TEXT,
  attachments TEXT NOT NULL DEFAULT '[]',   -- JSON, только track
  sent_at INTEGER NOT NULL, edited_at INTEGER, deleted INTEGER NOT NULL DEFAULT 0
);  -- индексы (chat_id, sent_at) и (sent_at) для чистки старше 30 дней
CREATE TABLE group_mutes (user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, until INTEGER /* NULL — навсегда */,
  reason TEXT, by TEXT, created_at INTEGER NOT NULL DEFAULT 0);
CREATE TABLE group_reads (user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, chat_id TEXT NOT NULL REFERENCES group_chats(id) ON DELETE CASCADE, read_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (user_id, chat_id)) WITHOUT ROWID;
```

## Комнаты (сделаны 2026-12-11) и личные сообщения (сделаны, см. выше)

Модель — `docs/ROOMS.md` §1 и `docs/DM.md` §1, код — `server/sonar/rooms.py`, `dm.py`; ядра клиентов — `lib/rooms/`,
`lib/dm/` (ПК), `Core/Rooms/`, `Core/DM/` (iPhone). Таблицы создаются `CREATE TABLE IF NOT EXISTS` в `db.SCHEMA` —
отдельной миграции старой базе не нужно. Снимок `Room` для клиентов собирает `rooms.load()`: `host` / `leader` — ники,
`members` — по `joined_at`, `djs` — те, у кого `dj = 1`, `queue` — по `idx`, `closed = closed_at IS NOT NULL`.

```sql
CREATE TABLE rooms (
  id            TEXT PRIMARY KEY,               -- r_…
  host_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  leader_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  pos           INTEGER NOT NULL DEFAULT 0,
  playing       INTEGER NOT NULL DEFAULT 0,
  anchor_ts     INTEGER NOT NULL,               -- часы сервера, мс
  anchor_pos    INTEGER NOT NULL DEFAULT 0,     -- мс
  speed_hundredths INTEGER NOT NULL DEFAULT 100, -- общая скорость, в сотых долях
  rev           INTEGER NOT NULL DEFAULT 1,     -- +1 на каждую принятую операцию, в одной транзакции с ней
  closed_at     INTEGER,                        -- закрыта; через 7 дней строка стирается (rooms.prune)
  created_at    INTEGER NOT NULL
);              -- индекс (host_id): «одна открытая комната у хоста»
CREATE TABLE room_members (                     -- ушёл (leave) — строка удаляется; у ушедшего хоста тоже
  room_id       TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  dj            INTEGER NOT NULL DEFAULT 0,
  joined_at     INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
) WITHOUT ROWID;  -- индекс (user_id)
CREATE TABLE room_queue (                       -- до 1 000 строк; при любой правке очереди переписывается целиком
  room_id       TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  idx           INTEGER NOT NULL,
  ref           TEXT NOT NULL,                  -- до 200 символов
  added_by      TEXT REFERENCES users(id) ON DELETE SET NULL,   -- удалённый аккаунт: в снимке added_by = ''
  entry_id      TEXT,                         -- идентификатор вхождения трека в комнате
  PRIMARY KEY (room_id, idx)
) WITHOUT ROWID;
-- Части очереди скрыты от участников до успешного создания комнаты.
CREATE TABLE room_seeds (
  host_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  request_id    TEXT NOT NULL,
  total         INTEGER NOT NULL,
  created_at    INTEGER NOT NULL,
  room_id       TEXT UNIQUE REFERENCES rooms(id) ON DELETE CASCADE,
  manifest      TEXT,
  PRIMARY KEY (host_id, request_id)
) WITHOUT ROWID;
CREATE INDEX room_seeds_pending ON room_seeds(created_at) WHERE room_id IS NULL;
CREATE TABLE room_seed_parts (
  host_id       TEXT NOT NULL,
  request_id    TEXT NOT NULL,
  part          INTEGER NOT NULL,
  payload       TEXT,
  digest        TEXT NOT NULL,
  PRIMARY KEY (host_id, request_id, part),
  FOREIGN KEY (host_id, request_id) REFERENCES room_seeds(host_id, request_id) ON DELETE CASCADE
) WITHOUT ROWID;
CREATE TABLE room_invites (                     -- позвали и ещё не вошёл; войти в комнату можно только по приглашению
  room_id       TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  from_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
) WITHOUT ROWID;  -- индекс (user_id)
```

Таблицы личных сообщений:

```sql
CREATE TABLE dm_threads (
  id            TEXT PRIMARY KEY,
  room_id       TEXT REFERENCES rooms(id) ON DELETE CASCADE,  -- чат комнаты; NULL — личный
  created_at    INTEGER NOT NULL
);
CREATE TABLE dm_members (                       -- двое в личном, участники — в чате комнаты
  thread_id     TEXT NOT NULL REFERENCES dm_threads(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id),
  read_at       INTEGER NOT NULL DEFAULT 0,     -- до какого sent_at прочитал
  PRIMARY KEY (thread_id, user_id)
);
CREATE TABLE dm_messages (
  id            TEXT PRIMARY KEY,
  thread_id     TEXT NOT NULL REFERENCES dm_threads(id) ON DELETE CASCADE,
  from_id       TEXT NOT NULL REFERENCES users(id),
  text          TEXT NOT NULL DEFAULT '',       -- до 2000 символов; без сквозного шифрования
  reply_to      TEXT,
  sent_at       INTEGER NOT NULL,
  edited_at     INTEGER,
  deleted       INTEGER NOT NULL DEFAULT 0      -- удалённое: text = '', вложения стёрты
);
CREATE INDEX dm_messages_thread ON dm_messages(thread_id, sent_at);
CREATE TABLE dm_attachments (
  message_id    TEXT NOT NULL REFERENCES dm_messages(id) ON DELETE CASCADE,
  idx           INTEGER NOT NULL,               -- до 4 на сообщение
  kind          TEXT NOT NULL,                  -- track | playlist | room
  data          TEXT NOT NULL,                  -- JSON вложения (docs/DM.md §1)
  PRIMARY KEY (message_id, idx)
);
```

## monitoring_samples и monitoring_alerts

`monitoring_samples` хранит семидневную историю ресурсов и гистограмм HTTP по 30-секундным интервалам. Хранятся шаблоны маршрутов без параметров запроса и идентификаторов. `monitoring_alerts` сохраняет состояние предупреждений между перезапусками. Таблицы создаются при открытии существующей базы.
