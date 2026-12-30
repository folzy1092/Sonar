"""SQLite по DB.md (часть, нужная боту) + таблицы BOT.md §6. Один процесс, WAL."""
from __future__ import annotations

import sqlite3
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

SCHEMA = """
CREATE TABLE IF NOT EXISTS users (
  id            TEXT PRIMARY KEY,
  number        INTEGER UNIQUE NOT NULL,
  login         TEXT UNIQUE NOT NULL COLLATE NOCASE,
  username      TEXT UNIQUE NOT NULL COLLATE NOCASE,
  display_name  TEXT NOT NULL,
  password_hash TEXT,
  tg_id         INTEGER UNIQUE,
  tg_username   TEXT,
  is_admin      INTEGER NOT NULL DEFAULT 0,
  banned        INTEGER NOT NULL DEFAULT 0,
  referral_code TEXT UNIQUE,
  referred_by   TEXT REFERENCES users(id),
  created_at    INTEGER NOT NULL
);
-- Opaque адрес публичного аватара: отдельный случайный токен на текущую версию картинки.
-- Нет нового ENV и нет связи с открытым ником в URL; старый адрес не возвращает новую картинку.
CREATE TABLE IF NOT EXISTS public_avatar_links (
  user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  token   TEXT UNIQUE NOT NULL,
  rev     INTEGER NOT NULL,
  mark    TEXT NOT NULL
);
-- Free opt-in draws. No balance, subscription or checkout triggers.
CREATE TABLE IF NOT EXISTS giveaways (
  id INTEGER PRIMARY KEY,
  prize TEXT NOT NULL, places INTEGER NOT NULL CHECK(places BETWEEN 1 AND 25),
  days INTEGER NOT NULL CHECK(days BETWEEN 1 AND 366), ends_at INTEGER NOT NULL,
  channel_id INTEGER, channel_handle TEXT,
  state TEXT NOT NULL DEFAULT 'draft' CHECK(state IN ('draft','open','closed','drawn')),
  eligible INTEGER, drawn_at INTEGER,
  publication TEXT NOT NULL DEFAULT 'none' CHECK(publication IN ('none','sending','sent')),
  post_id INTEGER
);
CREATE TABLE IF NOT EXISTS giveaway_entries (
  draw_id INTEGER NOT NULL REFERENCES giveaways(id) ON DELETE CASCADE,
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, tg_id INTEGER NOT NULL,
  PRIMARY KEY(draw_id,user_id), UNIQUE(draw_id,tg_id)
);
CREATE TABLE IF NOT EXISTS giveaway_winners (
  draw_id INTEGER NOT NULL REFERENCES giveaways(id) ON DELETE CASCADE,
  place INTEGER NOT NULL, user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
  PRIMARY KEY(draw_id,place), UNIQUE(draw_id,user_id)
);
CREATE TABLE IF NOT EXISTS onboarding_artists (
  user_id        TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  status         TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','selected','skipped')),
  services_json  TEXT NOT NULL DEFAULT '[]',
  generations_json TEXT NOT NULL DEFAULT '{}',
  artists_json   TEXT NOT NULL DEFAULT '[]'
);
CREATE TABLE IF NOT EXISTS service_accounts (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  service       TEXT NOT NULL,
  credentials   BLOB NOT NULL,
  ext_user_id   TEXT, ext_name TEXT, ext_avatar TEXT,
  connected_at  INTEGER NOT NULL,
  PRIMARY KEY (user_id, service)
);
CREATE TABLE IF NOT EXISTS tracks (
  ref           TEXT PRIMARY KEY,
  title         TEXT NOT NULL,
  artist        TEXT NOT NULL,
  duration_ms   INTEGER,
  artwork_url   TEXT,
  updated_at    INTEGER NOT NULL DEFAULT 0
);
-- Синк (API.md §6, sonar/sync.py): строка = (тип, ключ) → JSON, NULL — удалено; rev — из общего sync_rev.
CREATE TABLE IF NOT EXISTS sync_rows (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  type          TEXT NOT NULL,
  key           TEXT NOT NULL,
  value_json    TEXT,
  rev           INTEGER NOT NULL,
  client_ts     INTEGER NOT NULL,
  PRIMARY KEY (user_id, type, key)
);
CREATE INDEX IF NOT EXISTS sync_rows_rev ON sync_rows(user_id, rev);
-- лайк по ref у всех пользователей — названия треков в админке (track_meta.py)
CREATE INDEX IF NOT EXISTS sync_rows_type_key ON sync_rows(type, key);
CREATE TABLE IF NOT EXISTS sync_ops (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  op_id         TEXT NOT NULL,
  at            INTEGER NOT NULL,
  PRIMARY KEY (user_id, op_id)
);
CREATE TABLE IF NOT EXISTS sync_rev (id INTEGER PRIMARY KEY CHECK (id = 1), value INTEGER NOT NULL);
INSERT OR IGNORE INTO sync_rev (id, value) VALUES (1, 0);
CREATE TABLE IF NOT EXISTS plays (
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  ref           TEXT NOT NULL,
  artist        TEXT NOT NULL,
  context       TEXT,
  played_at     INTEGER NOT NULL,
  listened_ms   INTEGER NOT NULL,
  scrobbled     INTEGER NOT NULL DEFAULT 0,
  UNIQUE (user_id, ref, played_at)
);
CREATE INDEX IF NOT EXISTS plays_user_time ON plays(user_id, played_at);
-- чарты (charts.py): «впервые сыграно за неделю» — есть ли прослушивание трека раньше
CREATE INDEX IF NOT EXISTS plays_ref_time ON plays(ref, played_at);
-- дашборд админки читает прослушивания всех за период (admin/dashboard.py)
CREATE INDEX IF NOT EXISTS plays_time ON plays(played_at, user_id);
-- импорт истории (plays_import.py): что уже импортировано — ключ время + исполнитель + название, повтор не дублирует
CREATE TABLE IF NOT EXISTS plays_imported (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  played_at     INTEGER NOT NULL,
  key           TEXT NOT NULL,
  PRIMARY KEY (user_id, played_at, key)
) WITHOUT ROWID;
-- друзья (friends.py, API.md «Друзья»): заявки, дружба одной строкой на пару (a < b), блокировки
CREATE TABLE IF NOT EXISTS friend_requests (
  id            TEXT PRIMARY KEY,
  from_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  to_id         TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  state         TEXT NOT NULL,                  -- pending | declined | cancelled (отозвал отправитель)
  created_at    INTEGER NOT NULL,
  answered_at   INTEGER,                        -- когда отклонили / отозвали: от него отсчёт повтора
  UNIQUE (from_id, to_id)
);
CREATE INDEX IF NOT EXISTS friend_requests_to ON friend_requests(to_id, state);
CREATE TABLE IF NOT EXISTS friends (
  a             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  b             TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  since         INTEGER NOT NULL,
  PRIMARY KEY (a, b)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS friends_b ON friends(b);
CREATE TABLE IF NOT EXISTS user_blocks (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  blocked_id    TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (user_id, blocked_id)
) WITHOUT ROWID;
-- Каталог эквалайзера: публикуются только явно выбранные снимки кривой (COMMUNITY_EQ.md).
CREATE TABLE IF NOT EXISTS community_eq_presets (
  id            TEXT PRIMARY KEY NOT NULL,
  author_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name          TEXT NOT NULL,
  gains_json    TEXT NOT NULL,
  version       INTEGER NOT NULL,
  created_at    INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS community_eq_presets_feed ON community_eq_presets(created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS community_eq_presets_author ON community_eq_presets(author_id);
-- совместные плейлисты (collab.py): кто в составе; строки плейлиста — у каждого в sync_rows
CREATE TABLE IF NOT EXISTS playlist_collab (
  playlist_id   TEXT NOT NULL,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  role          TEXT NOT NULL,                  -- owner | member
  added_at      INTEGER NOT NULL,
  PRIMARY KEY (playlist_id, user_id)
) WITHOUT ROWID;
-- комнаты совместного прослушивания (rooms.py, docs/ROOMS.md): состояние и очередь; закрытые чистятся через 7 дней
CREATE TABLE IF NOT EXISTS rooms (
  speed_hundredths INTEGER NOT NULL DEFAULT 100,
  id            TEXT PRIMARY KEY,
  host_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  leader_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  pos           INTEGER NOT NULL DEFAULT 0,
  playing       INTEGER NOT NULL DEFAULT 0,
  anchor_ts     INTEGER NOT NULL,               -- часы сервера, мс
  anchor_pos    INTEGER NOT NULL DEFAULT 0,     -- мс
  rev           INTEGER NOT NULL DEFAULT 1,
  closed_at     INTEGER,
  created_at    INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS rooms_host ON rooms(host_id);
CREATE TABLE IF NOT EXISTS room_access (
  room_id       TEXT PRIMARY KEY REFERENCES rooms(id) ON DELETE CASCADE,
  version       INTEGER NOT NULL,
  paused        INTEGER NOT NULL DEFAULT 0,
  password_hash TEXT
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS room_members (
  room_id       TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  dj            INTEGER NOT NULL DEFAULT 0,
  joined_at     INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS room_members_user ON room_members(user_id);
-- Общий план действует только в своей комнате. Ссылки на потоки сюда не попадают.
CREATE TABLE IF NOT EXISTS room_blends (
  room_id TEXT PRIMARY KEY REFERENCES rooms(id) ON DELETE CASCADE,
  plan TEXT NOT NULL
) WITHOUT ROWID;
-- Один голос и один ответ на участника, независимо от числа его подключений.
CREATE TABLE IF NOT EXISTS room_participation (
  room_id       TEXT NOT NULL,
  user_id       TEXT NOT NULL,
  queue_editor  INTEGER NOT NULL DEFAULT 0,
  vote_entry    TEXT,
  next_ready    INTEGER,
  PRIMARY KEY (room_id, user_id),
  FOREIGN KEY (room_id, user_id) REFERENCES room_members(room_id, user_id) ON DELETE CASCADE
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS room_queue (
  room_id       TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  idx           INTEGER NOT NULL,
  ref           TEXT NOT NULL,
  added_by      TEXT REFERENCES users(id) ON DELETE SET NULL,
  entry_id      TEXT,
  PRIMARY KEY (room_id, idx)
) WITHOUT ROWID;
-- Части очереди скрыты от участников до успешного создания комнаты.
CREATE TABLE IF NOT EXISTS room_seeds (
  host_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  request_id    TEXT NOT NULL,
  total         INTEGER NOT NULL,
  created_at    INTEGER NOT NULL,
  room_id       TEXT UNIQUE REFERENCES rooms(id) ON DELETE CASCADE,
  manifest      TEXT,
  PRIMARY KEY (host_id, request_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS room_seeds_pending ON room_seeds(created_at) WHERE room_id IS NULL;
CREATE TABLE IF NOT EXISTS room_seed_parts (
  host_id       TEXT NOT NULL,
  request_id    TEXT NOT NULL,
  part          INTEGER NOT NULL,
  payload       TEXT,
  digest        TEXT NOT NULL,
  PRIMARY KEY (host_id, request_id, part),
  FOREIGN KEY (host_id, request_id) REFERENCES room_seeds(host_id, request_id) ON DELETE CASCADE
) WITHOUT ROWID;
-- Явный перенос каталожных треков в уже открытую комнату.
CREATE TABLE IF NOT EXISTS room_queue_batches (
  room_id    TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  sender_id  TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  membership_at INTEGER NOT NULL,
  request_id TEXT NOT NULL,
  total      INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  state      TEXT NOT NULL DEFAULT 'draft',
  manifest   TEXT,
  proposal   TEXT UNIQUE,
  PRIMARY KEY (room_id, sender_id, request_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS room_queue_batches_room_state ON room_queue_batches(room_id, state, created_at);
CREATE TABLE IF NOT EXISTS room_queue_batch_parts (
  room_id    TEXT NOT NULL,
  sender_id  TEXT NOT NULL,
  request_id TEXT NOT NULL,
  part       INTEGER NOT NULL,
  payload    TEXT,
  digest     TEXT NOT NULL,
  PRIMARY KEY (room_id, sender_id, request_id, part),
  FOREIGN KEY (room_id, sender_id, request_id) REFERENCES room_queue_batches(room_id, sender_id, request_id) ON DELETE CASCADE
) WITHOUT ROWID;
-- кого позвали и ещё не вошёл: войти в комнату можно только по приглашению
CREATE TABLE IF NOT EXISTS room_invites (
  room_id       TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  from_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (room_id, user_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS room_invites_user ON room_invites(user_id);
-- личные сообщения (dm.py, docs/DM.md): хранение 30 дней, без сквозного шифрования
CREATE TABLE IF NOT EXISTS dm_threads (
  id            TEXT PRIMARY KEY,
  room_id       TEXT,                           -- чат комнаты; NULL — личный
  created_at    INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS dm_members (
  thread_id     TEXT NOT NULL REFERENCES dm_threads(id) ON DELETE CASCADE,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  read_at       INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (thread_id, user_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS dm_members_user ON dm_members(user_id);
CREATE TABLE IF NOT EXISTS dm_messages (
  id            TEXT PRIMARY KEY,
  thread_id     TEXT NOT NULL REFERENCES dm_threads(id) ON DELETE CASCADE,
  from_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  text          TEXT NOT NULL DEFAULT '',
  reply_to      TEXT,
  sent_at       INTEGER NOT NULL,
  edited_at     INTEGER,
  deleted       INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS dm_messages_thread ON dm_messages(thread_id, sent_at);
CREATE INDEX IF NOT EXISTS dm_messages_time ON dm_messages(sent_at);
CREATE TABLE IF NOT EXISTS dm_receipts (
  message_id TEXT PRIMARY KEY REFERENCES dm_messages(id) ON DELETE CASCADE,
  payload_digest BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS dm_attachments (
  message_id    TEXT NOT NULL REFERENCES dm_messages(id) ON DELETE CASCADE,
  idx           INTEGER NOT NULL,
  kind          TEXT NOT NULL,
  data          TEXT NOT NULL,
  PRIMARY KEY (message_id, idx)
) WITHOUT ROWID;
-- групповые чаты «Общий» / «Deep» (groups.py, docs/COMMUNITY.md Э4): хранение 30 дней
CREATE TABLE IF NOT EXISTS group_chats (
  id            TEXT PRIMARY KEY,                 -- public | deep
  kind          TEXT NOT NULL,
  created_at    INTEGER NOT NULL
);
INSERT OR IGNORE INTO group_chats (id, kind, created_at) VALUES ('public', 'public', 0), ('deep', 'deep', 0);
CREATE TABLE IF NOT EXISTS group_messages (
  id            TEXT PRIMARY KEY,
  chat_id       TEXT NOT NULL REFERENCES group_chats(id) ON DELETE CASCADE,
  from_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  text          TEXT NOT NULL DEFAULT '',
  reply_to      TEXT,
  attachments   TEXT NOT NULL DEFAULT '[]',       -- JSON: только track
  sent_at       INTEGER NOT NULL,
  edited_at     INTEGER,
  deleted       INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS group_messages_chat ON group_messages(chat_id, sent_at);
CREATE INDEX IF NOT EXISTS group_messages_time ON group_messages(sent_at);
CREATE TABLE IF NOT EXISTS group_mutes (
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  until         INTEGER,                          -- NULL — навсегда
  reason        TEXT,
  by            TEXT,
  created_at    INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS group_reads (
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  chat_id       TEXT NOT NULL REFERENCES group_chats(id) ON DELETE CASCADE,
  read_at       INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, chat_id)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS player_state (
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  is_playing    INTEGER NOT NULL DEFAULT 0,
  heartbeat_at  INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS api_keys (
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  key_hash      TEXT UNIQUE NOT NULL,
  key_enc       TEXT NOT NULL,
  created_at    INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS auth_links (
  code_hash     TEXT PRIMARY KEY,
  for_kind      TEXT NOT NULL,
  for_json      TEXT NOT NULL,
  user_id       TEXT REFERENCES users(id),
  status        TEXT NOT NULL,
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS tickets (
  id            TEXT PRIMARY KEY,
  user_id       TEXT REFERENCES users(id),
  tg_id         INTEGER,                 -- NULL: обращение с сайта от аккаунта без привязанного Telegram
  kind          TEXT NOT NULL,           -- support | bug | idea
  platform      TEXT NOT NULL,
  topic_id      INTEGER,
  status        TEXT NOT NULL,
  app_version   TEXT, os TEXT,
  created_at    INTEGER NOT NULL,
  closed_at     INTEGER,
  topic         TEXT,                    -- error | payment | account | question; NULL у бота и у баг / идея
  source        TEXT NOT NULL DEFAULT 'bot',   -- bot | web
  log_code      TEXT,                    -- код журнала SN-XXXXX, названный в обращении
  verdict       TEXT
);
CREATE TABLE IF NOT EXISTS support_messages (
  id            INTEGER PRIMARY KEY,
  ticket_id     TEXT NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
  author        TEXT NOT NULL,
  text          TEXT,
  file_id       TEXT, file_kind TEXT,
  created_at    INTEGER NOT NULL,
  files         TEXT                     -- JSON-список id из support_files (вложения с сайта)
);
-- Вложения обращений с сайта (support_store.py): сам файл — в data_dir/support_files, строка живёт до expires_at
CREATE TABLE IF NOT EXISTS support_files (
  id            TEXT PRIMARY KEY,
  user_id       TEXT NOT NULL,
  ticket_id     TEXT,                    -- NULL, пока загрузка не прикреплена к обращению
  name          TEXT NOT NULL,
  mime          TEXT NOT NULL,
  size          INTEGER NOT NULL,
  path          TEXT NOT NULL,
  token         TEXT NOT NULL UNIQUE,    -- секрет ссылки /api/support/files/<token>
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS support_blocks (tg_id INTEGER PRIMARY KEY, reason TEXT, until INTEGER);
-- @ник → Telegram ID по сообщениям в группах: Bot API по нику не ищет (bot/chatmod.py, BOT.md §2.12м)
CREATE TABLE IF NOT EXISTS tg_seen (
  username TEXT PRIMARY KEY COLLATE NOCASE,
  tg_id    INTEGER NOT NULL,
  seen_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS tg_seen_id ON tg_seen(tg_id);
-- Доступность сервиса глазами устройств (API.md §9 `POST /status/report`): последняя проверка каждого пользователя.
-- Яндекс с серверов Velt отвечает 451 и играет всё равно устройство со своего IP, поэтому судим по ним, а не по серверу.
CREATE TABLE IF NOT EXISTS client_checks (
  user_id  TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  service  TEXT NOT NULL,
  ok       INTEGER NOT NULL,
  ms       INTEGER,
  note     TEXT,
  at       INTEGER NOT NULL,
  PRIMARY KEY (user_id, service)
);
CREATE TABLE IF NOT EXISTS status_checks (
  ts            INTEGER NOT NULL,
  item          TEXT NOT NULL,
  state         TEXT NOT NULL,
  ms            INTEGER
);
CREATE INDEX IF NOT EXISTS status_checks_item ON status_checks(item, ts);
CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL);
-- Очередь безопасных уведомлений об ошибках оплаты, отдельно от статуса заказа.
CREATE TABLE IF NOT EXISTS pay_notify_outbox (
  dedup_key     TEXT PRIMARY KEY,
  message       TEXT NOT NULL,
  window_ms     INTEGER,
  target_chat   INTEGER,
  target_thread INTEGER,
  next_at       INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL,
  attempts      INTEGER NOT NULL DEFAULT 0,
  lease_until   INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS pay_notify_outbox_due ON pay_notify_outbox(next_at, expires_at);

-- Устройства (DB.md «sessions»): одна строка = одно устройство; сессия клиента — Bearer в API.
CREATE TABLE IF NOT EXISTS sessions (
  id            TEXT PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  token_hash    TEXT UNIQUE NOT NULL,
  device_id     TEXT NOT NULL,
  device_name   TEXT NOT NULL,
  platform      TEXT NOT NULL,
  os            TEXT,
  app_version   TEXT,
  build         INTEGER,
  created_at    INTEGER NOT NULL,
  last_seen_at  INTEGER NOT NULL,
  UNIQUE (user_id, device_id)
);
CREATE INDEX IF NOT EXISTS sessions_user ON sessions(user_id, last_seen_at);
-- Опциональный порядок снимков плеера: одна короткая запись на login-сессию.
CREATE TABLE IF NOT EXISTS player_streams (
  session_id    TEXT PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,
  generation    INTEGER NOT NULL,
  nonce         TEXT NOT NULL,
  seq           INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;
-- Одна передача на владельца. Новый вход отзывает согласие старой сессии.
CREATE TABLE IF NOT EXISTS playback_handoffs (
  user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  id TEXT NOT NULL,
  sender TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  receiver TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
  phase TEXT NOT NULL,
  expires INTEGER NOT NULL,
  track TEXT NOT NULL,
  position_ms INTEGER NOT NULL
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS handoff_expiry ON playback_handoffs(expires);
-- События клиентов для дашборда (API.md «POST /events», DB.md «events»): open — открыл плеер, play — включил трек.
CREATE TABLE IF NOT EXISTS events (
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  device_id     TEXT NOT NULL,
  platform      TEXT NOT NULL,
  kind          TEXT NOT NULL,
  service       TEXT,
  ref           TEXT,
  artist        TEXT,
  title         TEXT,
  at            INTEGER NOT NULL,
  day           TEXT NOT NULL,
  UNIQUE (device_id, kind, at)
);
CREATE INDEX IF NOT EXISTS events_kind_day ON events(kind, day, user_id);
CREATE INDEX IF NOT EXISTS events_day_user ON events(day, user_id);
CREATE INDEX IF NOT EXISTS events_user_at ON events(user_id, at);
-- Подписка Sonar Deep: одна строка = один оплаченный (или выданный) период.
CREATE TABLE IF NOT EXISTS subscriptions (
  id            INTEGER PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  plan          TEXT NOT NULL,
  kind          TEXT NOT NULL,
  source        TEXT NOT NULL,
  started_at    INTEGER NOT NULL,
  ends_at       INTEGER NOT NULL,
  amount        INTEGER NOT NULL DEFAULT 0,
  currency      TEXT NOT NULL DEFAULT 'RUB',
  note          TEXT,
  created_at    INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS subscriptions_user ON subscriptions(user_id, ends_at);
CREATE INDEX IF NOT EXISTS subscriptions_created ON subscriptions(created_at);
CREATE INDEX IF NOT EXISTS subscriptions_ends ON subscriptions(ends_at);
-- Free gift campaigns (not paid discount promo_campaigns). One immutable grant per campaign/account.
CREATE TABLE IF NOT EXISTS gift_campaigns (
  id INTEGER PRIMARY KEY,
  title TEXT NOT NULL, title_key TEXT NOT NULL UNIQUE,
  code TEXT UNIQUE,
  days INTEGER NOT NULL CHECK(days BETWEEN 1 AND 3660),
  starts_at INTEGER NOT NULL, ends_at INTEGER NOT NULL CHECK(ends_at > starts_at),
  audience TEXT NOT NULL CHECK(audience IN ('all','existing','new')),
  status TEXT NOT NULL DEFAULT 'draft' CHECK(status IN ('draft','active','stopped','expired')),
  created_at INTEGER NOT NULL, created_by TEXT NOT NULL,
  activated_at INTEGER, activated_by TEXT,
  stopped_at INTEGER, stopped_by TEXT,
  backfill_complete INTEGER NOT NULL DEFAULT 0 CHECK(backfill_complete IN (0,1))
);
CREATE INDEX IF NOT EXISTS gift_campaigns_window ON gift_campaigns(status,starts_at,ends_at);
CREATE TABLE IF NOT EXISTS gift_campaign_launch_users (
  campaign_id INTEGER NOT NULL REFERENCES gift_campaigns(id),
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  PRIMARY KEY(campaign_id,user_id)
);
CREATE TABLE IF NOT EXISTS gift_campaign_grants (
  id INTEGER PRIMARY KEY,
  campaign_id INTEGER NOT NULL REFERENCES gift_campaigns(id),
  user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
  subscription_id INTEGER REFERENCES subscriptions(id) ON DELETE SET NULL,
  plan TEXT NOT NULL, days INTEGER NOT NULL,
  granted_at INTEGER NOT NULL, starts_at INTEGER NOT NULL, ends_at INTEGER NOT NULL,
  UNIQUE(campaign_id,user_id)
);
CREATE INDEX IF NOT EXISTS gift_campaign_grants_history ON gift_campaign_grants(campaign_id,id DESC);
CREATE TABLE IF NOT EXISTS gift_campaign_notifications (
  id INTEGER PRIMARY KEY,
  campaign_id INTEGER NOT NULL REFERENCES gift_campaigns(id),
  user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  grant_id INTEGER NOT NULL UNIQUE REFERENCES gift_campaign_grants(id),
  telegram_id INTEGER,
  status TEXT NOT NULL CHECK(status IN ('pending','claimed','sent','unknown','skipped','failed')),
  created_at INTEGER NOT NULL, claimed_at INTEGER, attempts INTEGER NOT NULL DEFAULT 0,
  retry_at INTEGER NOT NULL DEFAULT 0, finished_at INTEGER, error TEXT
);
CREATE INDEX IF NOT EXISTS gift_campaign_notifications_due ON gift_campaign_notifications(status,retry_at,id);
-- Места в подписке (subs.py): владелец тарифа Echo/Pod/Fleet отдаёт Deep ещё 1–3 людям; у человека — одно место.
CREATE TABLE IF NOT EXISTS sub_seats (
  member_id     TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  owner_id      TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  added_at      INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS sub_seats_owner ON sub_seats(owner_id, added_at);
-- Оплата Sonar Deep через Platega (payments.py): заказ создаём до перехода на форму, статус — из вебхука.
CREATE TABLE IF NOT EXISTS payments (
  id            TEXT PRIMARY KEY,             -- наш номер заказа, у Platega — payload
  user_id       TEXT REFERENCES users(id) ON DELETE SET NULL,  -- аккаунт удалён — заказ остаётся для учёта
  plan          TEXT NOT NULL,
  months        INTEGER NOT NULL,
  amount        INTEGER NOT NULL,             -- ₽, считает сервер
  currency      TEXT NOT NULL DEFAULT 'RUB',
  method        INTEGER,                      -- код способа Platega; NULL — выбор на форме
  provider_id   TEXT UNIQUE,                  -- transactionId Platega
  status        TEXT NOT NULL,                -- created · pending · paid · canceled · refunded · chargeback · disputed · failed · mismatch
  sub_id        INTEGER,                      -- строка subscriptions после оплаты
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL,
  checked_at    INTEGER,                      -- когда последний раз спрашивали статус у Platega
  paid_at       INTEGER
);
CREATE INDEX IF NOT EXISTS payments_user ON payments(user_id, created_at);
CREATE TABLE IF NOT EXISTS payment_checkout_attempts (
  checkout_id TEXT PRIMARY KEY,
  order_id TEXT NOT NULL UNIQUE REFERENCES payments(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS payments_status ON payments(status, created_at);
-- Merchant identity only, no API credentials. Empty means legacy cashier unknown after rotation.
CREATE TABLE IF NOT EXISTS payment_merchant_bindings (
  order_id TEXT PRIMARY KEY REFERENCES payments(id) ON DELETE CASCADE,
  merchant_id TEXT NOT NULL
);
-- Immutable principal and required payer total for a new owner-selected top-up or opt-in SBP split invoice.
CREATE TABLE IF NOT EXISTS payment_sbp_quotes (
  order_id TEXT PRIMARY KEY REFERENCES payments(id),
  principal_rub INTEGER NOT NULL CHECK(principal_rub>0),
  charge_minor INTEGER NOT NULL CHECK(charge_minor>0),
  buyer_percent INTEGER NOT NULL CHECK(buyer_percent IN (0,1)),
  quoted_provider_id TEXT UNIQUE,
  quoted_merchant_id TEXT,
  CHECK(charge_minor = principal_rub*(100+buyer_percent))
);
-- Promo campaigns are immutable; reservations belong to actual orders.
CREATE TABLE IF NOT EXISTS promo_campaigns (
  id INTEGER PRIMARY KEY,
  code TEXT UNIQUE NOT NULL,
  label TEXT NOT NULL,
  status TEXT NOT NULL CHECK(status IN ('draft','active','paused','archived')),
  kind TEXT NOT NULL CHECK(kind IN ('percent','fixed')),
  value INTEGER NOT NULL CHECK(value > 0),
  min_total INTEGER NOT NULL CHECK(min_total > 0),
  min_payable INTEGER NOT NULL CHECK(min_payable > 0),
  total_limit INTEGER NOT NULL CHECK(total_limit > 0),
  per_user_limit INTEGER NOT NULL CHECK(per_user_limit > 0),
  starts_at INTEGER NOT NULL,
  ends_at INTEGER NOT NULL CHECK(ends_at > starts_at),
  plans TEXT NOT NULL, periods TEXT NOT NULL,
  methods TEXT NOT NULL, users TEXT NOT NULL,
  first_paid INTEGER NOT NULL CHECK(first_paid IN (0,1))
);
CREATE TABLE IF NOT EXISTS promo_reservations (
  order_id TEXT PRIMARY KEY REFERENCES payments(id),
  request_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  campaign_id INTEGER NOT NULL REFERENCES promo_campaigns(id),
  list_amount INTEGER NOT NULL CHECK(list_amount > 0),
  amount INTEGER NOT NULL CHECK(amount > 0 AND amount < list_amount),
  discount INTEGER NOT NULL CHECK(discount = list_amount-amount),
  state TEXT NOT NULL CHECK(state IN ('reserved','used','released','review','refunded','review_closed')),
  consumes INTEGER NOT NULL DEFAULT 1 CHECK(consumes IN (0,1)),
  expires_at INTEGER NOT NULL,
  checkout_url TEXT,
  UNIQUE(user_id, request_id)
);
CREATE INDEX IF NOT EXISTS promo_reservations_capacity ON promo_reservations(campaign_id,state,user_id);
CREATE INDEX IF NOT EXISTS promo_reservations_account ON promo_reservations(user_id,state);
CREATE TABLE IF NOT EXISTS promo_history (
  id INTEGER PRIMARY KEY,
  campaign_id INTEGER NOT NULL REFERENCES promo_campaigns(id),
  ts INTEGER NOT NULL,
  actor TEXT NOT NULL,
  action TEXT NOT NULL,
  detail TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS promo_history_campaign ON promo_history(campaign_id,id);

-- Внутренний баланс (юр-текст: 20 % от пополнений приглашённого, не выводится): сумма строк — баланс, ₽.
CREATE TABLE IF NOT EXISTS balance_ledger (
  id            INTEGER PRIMARY KEY,
  user_id       TEXT REFERENCES users(id) ON DELETE SET NULL,
  delta         INTEGER NOT NULL,
  reason        TEXT NOT NULL,                -- referral · referral_back · spend · reset
  payment_id    TEXT,
  from_user     TEXT,
  created_at    INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS balance_user ON balance_ledger(user_id, created_at);
CREATE UNIQUE INDEX IF NOT EXISTS balance_once ON balance_ledger(payment_id, reason) WHERE payment_id IS NOT NULL;
-- Закрытая группа подписчиков в Telegram (SONAR_DEEP_CHAT_ID): кому бот выдал ссылку — того и выгонит, когда Deep кончится.
CREATE TABLE IF NOT EXISTS deep_chat (
  user_id       TEXT PRIMARY KEY,             -- без каскада: удалили аккаунт — из группы всё равно выгнать
  tg_id         INTEGER NOT NULL,
  invited_at    INTEGER NOT NULL
);
-- Напоминания бота об окончании своей Deep: одно на (человек, конец подписки, вид), чтобы не слать дважды.
CREATE TABLE IF NOT EXISTS deep_reminders (
  user_id       TEXT NOT NULL,                -- без каскада, как deep_chat
  ends_at       INTEGER NOT NULL,             -- конец подписки, о котором напомнили (продлили — конец другой, напомним заново)
  kind          TEXT NOT NULL,                -- week · day · ended
  sent_at       INTEGER NOT NULL,
  PRIMARY KEY (user_id, ends_at, kind)
);
-- Админка (ADMIN.md): свой вход, отдельно от аккаунтов Sonar.
CREATE TABLE IF NOT EXISTS admins (
  id            INTEGER PRIMARY KEY,
  login         TEXT UNIQUE NOT NULL COLLATE NOCASE,
  password_hash TEXT NOT NULL,
  must_change   INTEGER NOT NULL DEFAULT 1,
  created_at    INTEGER NOT NULL,
  changed_at    INTEGER
);
CREATE TABLE IF NOT EXISTS admin_sessions (
  token_hash    TEXT PRIMARY KEY,
  admin_id      INTEGER NOT NULL REFERENCES admins(id) ON DELETE CASCADE,
  csrf          TEXT NOT NULL,
  ip            TEXT,
  user_agent    TEXT,
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL
);
-- One receipt per successful manual subscription form; retries must survive process restarts.
CREATE TABLE IF NOT EXISTS admin_sub_receipts (
  operation_key TEXT PRIMARY KEY,
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  fingerprint   TEXT NOT NULL
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS admin_audit (
  id            INTEGER PRIMARY KEY,
  at            INTEGER NOT NULL,
  admin         TEXT NOT NULL,
  action        TEXT NOT NULL,
  target        TEXT,
  detail        TEXT
);
CREATE INDEX IF NOT EXISTS admin_audit_target ON admin_audit(target, at);
-- Журнал: тот же порядок страниц с фильтром действия и без него, без сортировки всей таблицы.
CREATE INDEX IF NOT EXISTS admin_audit_recent ON admin_audit(at DESC, id DESC);
CREATE INDEX IF NOT EXISTS admin_audit_action_recent ON admin_audit(action, at DESC, id DESC);
-- Суточные обезличенные сводки Mix и сведения (telemetry.py, RELEASE_1.0 §Д): без user_id, IP и User-Agent, хранятся 30 дней.
CREATE TABLE IF NOT EXISTS telemetry_daily (
  id            INTEGER PRIMARY KEY,
  day           TEXT NOT NULL,
  platform      TEXT NOT NULL,
  app_version   TEXT NOT NULL,
  received_at   INTEGER NOT NULL,
  payload       TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS telemetry_daily_received ON telemetry_daily(received_at);

-- Обезличенные наблюдения запусков, без аккаунта, IP и текстов ошибок.
CREATE TABLE IF NOT EXISTS telemetry_launch_events (
  event_id TEXT PRIMARY KEY, observation_id TEXT NOT NULL, installation_id TEXT NOT NULL,
  kind TEXT NOT NULL, occurred_at INTEGER NOT NULL, observation_started_at INTEGER NOT NULL, platform TEXT NOT NULL,
  app_version TEXT NOT NULL, build_id TEXT NOT NULL, channel TEXT NOT NULL,
  os_major INTEGER NOT NULL, device_family TEXT NOT NULL, category TEXT, fingerprint TEXT,
  received_at INTEGER NOT NULL,
  UNIQUE (observation_id, kind)
);
CREATE UNIQUE INDEX IF NOT EXISTS telemetry_launch_one_outcome ON telemetry_launch_events(observation_id) WHERE kind != 'start';
CREATE INDEX IF NOT EXISTS telemetry_launch_time ON telemetry_launch_events(occurred_at);
CREATE INDEX IF NOT EXISTS telemetry_launch_install ON telemetry_launch_events(installation_id, received_at);

-- Случайная соль 14-дневной эпохи старта для псевдонимов установок; удаляется, когда свёрнуты все дни эпохи (launch_stats.compact).
CREATE TABLE IF NOT EXISTS telemetry_launch_salts (
  epoch INTEGER PRIMARY KEY,   -- начало наблюдения // 14 суток
  salt  BLOB NOT NULL          -- 32 случайных байта
);

-- Исторические агрегаты не содержат event_id, псевдонимы установок и время приёма.
CREATE TABLE IF NOT EXISTS telemetry_launch_daily (
  day INTEGER NOT NULL, platform TEXT NOT NULL, app_version TEXT NOT NULL,
  build_id TEXT NOT NULL, channel TEXT NOT NULL, os_major INTEGER NOT NULL,
  device_family TEXT NOT NULL, category TEXT NOT NULL, fingerprint TEXT NOT NULL,
  starts INTEGER NOT NULL, clean INTEGER NOT NULL, crashes INTEGER NOT NULL, unknown INTEGER NOT NULL,
  installations INTEGER NOT NULL, clean_installations INTEGER NOT NULL,
  crashes_installations INTEGER NOT NULL, unknown_installations INTEGER NOT NULL,
  PRIMARY KEY(day, platform, app_version, build_id, channel, os_major, device_family, category, fingerprint)
) WITHOUT ROWID;


-- Помощники владельца (staff.py, ADMIN.md «Доступ»): права через запятую — panel, server, moderation.
CREATE TABLE IF NOT EXISTS staff (
  user_id       TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  perms         TEXT NOT NULL,
  granted_at    INTEGER NOT NULL,
  granted_by    TEXT NOT NULL
);
-- Короткие ссылки «Поделиться» (shares.py, PACK_1 §2): код → данные трека как в хэше длинной ссылки.
CREATE TABLE IF NOT EXISTS shares (
  code        TEXT PRIMARY KEY,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  track_key   TEXT NOT NULL,              -- сервис и id трека: тот же трек от того же человека — тот же код
  data_json   TEXT NOT NULL,
  created_at  INTEGER NOT NULL,
  UNIQUE (user_id, track_key)
);
-- Снимки плейлистов и альбомов для страницы /p/<код> (list_shares.py, PACK_2 §7): тот же снимок — тот же код.
CREATE TABLE IF NOT EXISTS list_shares (
  code        TEXT PRIMARY KEY,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  snap_key    TEXT NOT NULL,              -- sha256 нормализованного снимка
  kind        TEXT NOT NULL,              -- playlist | album
  data_json   TEXT NOT NULL,
  created_at  INTEGER NOT NULL,
  UNIQUE (user_id, snap_key)
);
CREATE INDEX IF NOT EXISTS list_shares_user_at ON list_shares(user_id, created_at);
-- «Вместе» (community.py): кто открывал снимок — раз в сутки на пару (код, кто, день); who = u:<id> или ip:<адрес>
CREATE TABLE IF NOT EXISTS list_share_opens (
  code        TEXT NOT NULL REFERENCES list_shares(code) ON DELETE CASCADE,
  who         TEXT NOT NULL,
  day         INTEGER NOT NULL,               -- дни с 1970-01-01 (UTC)
  PRIMARY KEY (code, who, day)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS list_share_opens_day ON list_share_opens(day);
-- «Сохранить к себе»: раз на пользователя (POST /share/p/<код>/saved)
CREATE TABLE IF NOT EXISTS list_share_saves (
  code        TEXT NOT NULL REFERENCES list_shares(code) ON DELETE CASCADE,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  at          INTEGER NOT NULL,
  PRIMARY KEY (code, user_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS list_share_saves_at ON list_share_saves(at);
-- Вебхуки пользователя (webhooks.py, PACK_2 §8): не больше 3 на человека, 20 неудач подряд — enabled = 0.
CREATE TABLE IF NOT EXISTS webhooks (
  id          TEXT PRIMARY KEY,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  url         TEXT NOT NULL DEFAULT '',   -- устарела: всегда '' (адрес — в url_enc; старые строки шифрует Webhooks.__init__)
  secret_enc  TEXT NOT NULL,              -- секрет подписи, Fernet (для HMAC нужен целиком)
  events      TEXT NOT NULL,              -- через запятую: track.started,track.liked
  enabled     INTEGER NOT NULL DEFAULT 1,
  fails       INTEGER NOT NULL DEFAULT 0, -- неудачных доставок подряд
  last_status INTEGER,                    -- HTTP-код последней доставки, 0 — до ответа не дошло
  last_error  TEXT,
  last_at     INTEGER,
  created_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS webhooks_user ON webhooks(user_id);
-- Свои тексты на трек и промахи клиентов (lyrics.py, PACK_1 §5).
CREATE TABLE IF NOT EXISTS lyrics_overrides (
  ref     TEXT NOT NULL,
  scope   TEXT NOT NULL,              -- 'all' или user_id: только для этого пользователя
  synced  INTEGER NOT NULL,
  text    TEXT NOT NULL,
  source  TEXT NOT NULL,              -- paste | file | lrclib:<id>
  set_by  TEXT NOT NULL,
  set_at  INTEGER NOT NULL,
  PRIMARY KEY (ref, scope)
);
CREATE TABLE IF NOT EXISTS lyrics_misses (
  ref      TEXT PRIMARY KEY,
  artist   TEXT,
  title    TEXT,
  count    INTEGER NOT NULL DEFAULT 1,
  first_at INTEGER NOT NULL,
  last_at  INTEGER NOT NULL,
  ignored  INTEGER NOT NULL DEFAULT 0
);
-- Текст для страницы трека сайта (public_lyrics.py, PACK_3 §4): Genius найден (plain) или промах (NULL, сутки).
CREATE TABLE IF NOT EXISTS public_lyrics_cache (
  key   TEXT PRIMARY KEY,                -- norm(первый исполнитель)|norm(название)
  plain TEXT,
  at    INTEGER NOT NULL
);
-- Сборки, выпущенные из админки (builds.py, SERVER_PROMPT этап 7): файлы — data/builds/<file>.
CREATE TABLE IF NOT EXISTS builds (
  id            INTEGER PRIMARY KEY,
  platform      TEXT NOT NULL,           -- windows | macos | ios | android
  channel       TEXT NOT NULL,           -- release | beta | dev (CI кладёт только в dev; дальше — руками владельца)
  tag           TEXT NOT NULL,           -- релиз GitHub: windows-v0.3.12 / ios-build-751
  version       TEXT NOT NULL,
  build         INTEGER,                 -- CFBundleVersion iPhone
  notes_json    TEXT NOT NULL,           -- {"ru": "…", "en": "…", …}
  signature     TEXT,                    -- подпись .sig для tauri-plugin-updater
  file          TEXT NOT NULL,           -- путь от data/builds
  size          INTEGER NOT NULL,
  sha256        TEXT NOT NULL,
  published_at  INTEGER NOT NULL,
  published_by  TEXT NOT NULL,
  revoked       INTEGER NOT NULL DEFAULT 0,
  audience_json TEXT,                    -- ["<user id>", …] или {"ids": […], "percent": n} — кому видна; NULL — всем
  minimum       TEXT,                    -- ниже — обязательное: ПК — версия, iPhone — номер сборки
  on_site       INTEGER NOT NULL DEFAULT 0, -- 1 — версия видна на сайте в «Скачать» (текущая релизная — всегда)
  UNIQUE (platform, channel, tag)
);
-- Пауза распространения сборки (rollout_guard.py, build_pauses.py): строка на каждую паузу, действующая — resumed_at IS NULL.
CREATE TABLE IF NOT EXISTS build_pauses (
  id          INTEGER PRIMARY KEY,
  build_id    INTEGER NOT NULL,        -- builds.id
  paused_at   INTEGER NOT NULL,
  paused_by   TEXT NOT NULL,           -- auto | id администратора
  reason_json TEXT NOT NULL,           -- выборка и база на момент паузы
  resumed_at  INTEGER,
  resumed_by  TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS build_pauses_active ON build_pauses(build_id) WHERE resumed_at IS NULL;
-- Дистанционное отключение функций (feature_flags.py): журнал ревизий, действует последняя (наибольший revision).
CREATE TABLE IF NOT EXISTS feature_flag_revisions (
  revision    INTEGER PRIMARY KEY,     -- max(прошлая + 1, мс на момент записи): монотонна и после восстановления БД из копии
  flags_json  TEXT NOT NULL,           -- {"<имя>": {"platforms": [...], "until": мс}}
  reason      TEXT NOT NULL,
  created_by  TEXT NOT NULL,           -- id администратора
  created_at  INTEGER NOT NULL,
  rollback_of INTEGER                  -- revision, который откатили; NULL — обычная правка
);
-- Уведомления сторожа выпуска: одно на сборку и вид, повторный расчёт не дублирует.
CREATE TABLE IF NOT EXISTS rollout_alerts (
  build_id   INTEGER NOT NULL,
  kind       TEXT NOT NULL,            -- pause | would_pause | low_data
  created_at INTEGER NOT NULL,
  PRIMARY KEY (build_id, kind)
) WITHOUT ROWID;
-- Отдельная выдача проверенной беты подписчикам. Канал тестеров, сайт и релиз от неё не меняются.
CREATE TABLE IF NOT EXISTS subscriber_beta_publications (
  build_id INTEGER PRIMARY KEY REFERENCES builds(id) ON DELETE CASCADE,
  platform TEXT NOT NULL,
  tag TEXT NOT NULL,
  sha256 TEXT NOT NULL,
  reviewed_at INTEGER NOT NULL,
  reviewed_by TEXT NOT NULL
);
-- Квитанции от CI — для сверки с GitHub, не для отбора сборок в обновления.
CREATE TABLE IF NOT EXISTS build_inbox_receipts (
  platform TEXT NOT NULL,
  tag TEXT NOT NULL,
  received_at INTEGER NOT NULL,
  PRIMARY KEY(platform, tag)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS update_artifacts (
  tag TEXT PRIMARY KEY,
  sha256 TEXT NOT NULL,
  size INTEGER NOT NULL,
  published_at INTEGER NOT NULL,
  envelope TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS update_decisions (
  scope TEXT PRIMARY KEY,
  target TEXT NOT NULL,
  revision INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS monitoring_samples (
  at INTEGER PRIMARY KEY,
  resources_json TEXT NOT NULL,
  traffic_json TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS monitoring_alerts (
  kind TEXT PRIMARY KEY,
  active INTEGER NOT NULL CHECK (active IN (0, 1)),
  changed_at INTEGER NOT NULL
);
-- Перевод текстов песен (PACK_2 §3): кэш по нормализованному тексту (у ремиксов тот же текст), сутки — 30 новых на пользователя.
CREATE TABLE IF NOT EXISTS lyrics_translations (
  text_hash     TEXT NOT NULL,
  lang          TEXT NOT NULL,
  json          TEXT NOT NULL,           -- [{"tr": "…", "translit": "…" | null}, …] по строкам запроса
  at            INTEGER NOT NULL,
  PRIMARY KEY (text_hash, lang)
);
-- Входящие от друзей (inbox.py, PACK_2 §12–§13): реакции на «сейчас играет» и предложения в очередь, 7 дней.
CREATE TABLE IF NOT EXISTS inbox (
  id          TEXT PRIMARY KEY,
  kind        TEXT NOT NULL,              -- reaction | suggestion
  from_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  to_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  body_json   TEXT NOT NULL,              -- {track, emoji?}
  answer      TEXT,                       -- предложение: next | queue | no
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS inbox_to ON inbox(to_id, updated_at);
CREATE INDEX IF NOT EXISTS inbox_from ON inbox(from_id, kind, created_at);
-- коды журнала SN-XXXXX (log_codes.py, docs/WEB_ACCOUNT.md Э6): кто прислал «Отправить лог» и где сообщение в лог-группе;
-- сам журнал не храним, строки старше 30 дней чистим; при удалении аккаунта строка остаётся без владельца
CREATE TABLE IF NOT EXISTS log_codes (
  code          TEXT PRIMARY KEY,
  user_id       TEXT REFERENCES users(id) ON DELETE SET NULL,
  device_id     TEXT,
  platform      TEXT,
  version       TEXT,
  chat_id       INTEGER,                        -- сообщение с файлом в Telegram; NULL — ссылки нет
  message_id    INTEGER,
  created_at    INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS log_codes_created ON log_codes(created_at);
-- одноразовые коды входа на сайт с бота (web_login_codes.py, docs/WEB_ACCOUNT.md Э8): живёт 5 минут, одна попытка;
-- хранится sha256 кода, не сам код
CREATE TABLE IF NOT EXISTS web_login_codes (
  code_hash   TEXT PRIMARY KEY,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  tg_id       INTEGER NOT NULL,                -- Telegram, которому бот выдал код: при отвязке или смене код не годится
  created_at  INTEGER NOT NULL,
  expires_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS web_login_codes_expires ON web_login_codes(expires_at);
CREATE TABLE IF NOT EXISTS lyrics_translate_usage (
  user_id       TEXT NOT NULL,
  day           TEXT NOT NULL,           -- YYYY-MM-DD (UTC)
  n             INTEGER NOT NULL,
  PRIMARY KEY (user_id, day)
);
"""


def now_ms() -> int:
    return int(time.time() * 1000)


@contextmanager
def tx(con: sqlite3.Connection, *, immediate: bool = True) -> Iterator[sqlite3.Connection]:
    """Явная транзакция: база открыта с isolation_level=None, а при нём `with con:` ничего не начинает.

    BEGIN IMMEDIATE сразу берёт запись — шаги действия (бан + выход + журнал) либо все, либо ни одного.
    Для согласованного чтения immediate=False не резервирует запись.
    Вложенный вызов входит во внешнюю транзакцию.
    """
    if con.in_transaction:
        yield con
        return
    con.execute("BEGIN IMMEDIATE" if immediate else "BEGIN")
    try:
        yield con
        con.execute("COMMIT")
    except BaseException:
        # Отложенная проверка может сорвать сам COMMIT. INSERT OR ROLLBACK уже мог снять транзакцию.
        if con.in_transaction:
            con.execute("ROLLBACK")
        raise


def connect(path: Path | str) -> sqlite3.Connection:
    con = sqlite3.connect(str(path), isolation_level=None, check_same_thread=False)
    try:
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA foreign_keys = ON")
        if str(path) != ":memory:":
            con.execute("PRAGMA journal_mode = WAL")
        con.executescript(SCHEMA)
        _migrate(con)
        # Миграция старых аватаров не расходует запросы каждого чтения друзей/комнат.
        from .profile_look import backfill_avatar_links
        with tx(con):
            backfill_avatar_links(con)
        return con
    except BaseException:
        con.close()
        raise


# Колонки, добавленные после первого запуска: CREATE TABLE IF NOT EXISTS их в старую базу не добавит.
COLUMNS = [
    ("rooms", "speed_hundredths", "INTEGER NOT NULL DEFAULT 100"),
    ("room_queue", "entry_id", "TEXT"),
    ("payment_sbp_quotes", "quoted_merchant_id", "TEXT"),
    ("onboarding_artists", "generations_json", "TEXT NOT NULL DEFAULT '{}'"),
    ("telemetry_launch_events", "observation_started_at", "INTEGER NOT NULL DEFAULT 0"),
    ("users", "ban_reason", "TEXT"),
    ("users", "banned_at", "INTEGER"),
    ("users", "ban_until", "INTEGER"),   # NULL при banned = 1 — навсегда (bans.py)
    # каналы сборок (build_access.py): dev — аккаунт разработчика, beta — бета, выданная владельцем по логину
    ("users", "dev", "INTEGER NOT NULL DEFAULT 0"),
    ("users", "beta", "INTEGER NOT NULL DEFAULT 0"),
    # метаданные трека для лайков и синка (DB.md `tracks`)
    ("tracks", "artists_json", "TEXT"),
    ("tracks", "url", "TEXT"),
    # альбом трека из карточки PUT /player/state — чарт альбомов (charts.py)
    ("tracks", "album_ref", "TEXT"),
    ("tracks", "album_title", "TEXT"),
    # PUT /player/state: какое устройство играет и весь PlayerState (API.md §5)
    ("player_state", "device_id", "TEXT"),
    ("player_state", "state_json", "TEXT"),
    # «Продолжить с …» (этап 8): последнее, что правда играло, — не перетирается паузой с другого устройства
    ("player_state", "play_device", "TEXT"),
    ("player_state", "play_at", "INTEGER"),
    ("player_state", "play_json", "TEXT"),
    # вебхук track.started: какой трек уже «начался» — пауза и продолжение того же трека события не дают
    ("player_state", "started_json", "TEXT"),
    # вход в админку помощника (право panel): NULL — владелец, у помощника — его аккаунт Sonar (staff.py)
    ("admins", "user_id", "TEXT REFERENCES users(id) ON DELETE CASCADE"),
    # «Сборки» (ADMIN.md §2): кому видна (JSON-список id, NULL — всем) и ниже какой версии обновление обязательное
    ("builds", "audience_json", "TEXT"),
    ("builds", "minimum", "TEXT"),
    # какие версии видны на сайте в «Скачать» (решение владельца 2026-12-06); текущая релизная — всегда
    ("builds", "on_site", "INTEGER NOT NULL DEFAULT 0"),
    # «Вместе»: счётчики снимков плейлистов за всё время (list_shares.record_open / record_save)
    ("list_shares", "opens", "INTEGER NOT NULL DEFAULT 0"),
    ("list_shares", "saves", "INTEGER NOT NULL DEFAULT 0"),
    # живая ссылка на плейлист: id плейлиста на клиенте (`pl:<id>`), NULL — обычный снимок (list_shares.create)
    ("list_shares", "source", "TEXT"),
    ("list_shares", "retired", "TEXT"),
    ("list_shares", "expires_at", "INTEGER"),
    # адрес вебхука (в нём токен Discord) — Fernet, как secret_enc; открытый `url` обнуляется в Webhooks.encrypt_old_urls
    ("webhooks", "url_enc", "TEXT"),
    # обращения с сайта (support_store.py): тема, откуда пришло, код журнала; вложения сообщений
    ("tickets", "topic", "TEXT"),
    ("tickets", "source", "TEXT NOT NULL DEFAULT 'bot'"),
    ("tickets", "log_code", "TEXT"),
    ("tickets", "verdict", "TEXT"),
    ("support_messages", "files", "TEXT"),
]


# Таблицы убранных интеграций: на живой базе остались от первых запусков (Last.fm убран 2026-11-18).
DROPPED = ["lastfm"]


def _migrate(con: sqlite3.Connection) -> None:
    for table in DROPPED:
        con.execute(f"DROP TABLE IF EXISTS {table}")
    for table, col, decl in COLUMNS:
        have = {r["name"] for r in con.execute(f"PRAGMA table_info({table})")}
        if col not in have:
            con.execute(f"ALTER TABLE {table} ADD COLUMN {col} {decl}")
    _public_build_history(con)
    _sync_dev(con)
    _tickets_tg_id_nullable(con)
    _drop_news_chat(con)
    # индекс по добавленной колонке — только после ALTER (в SCHEMA на старой базе колонки ещё нет)
    con.execute("CREATE UNIQUE INDEX IF NOT EXISTS list_shares_source ON list_shares(user_id, source) WHERE source IS NOT NULL")
    for name, on in SUPPORT_INDEXES:
        con.execute(f"CREATE INDEX IF NOT EXISTS {name} ON {on}")


def _public_build_history(con: sqlite3.Connection) -> None:
    """Релиз однажды открыт всем: удаление файлов и скрытие сайта не запирают установленное приложение."""
    with tx(con):
        con.execute("CREATE TABLE IF NOT EXISTS public_build_history (platform TEXT NOT NULL, tag TEXT NOT NULL, "
                    "sha256 TEXT NOT NULL, PRIMARY KEY(platform, tag, sha256)) WITHOUT ROWID")
        cols = {r["name"] for r in con.execute("PRAGMA table_info(builds)")}
        if not {"platform", "channel", "tag", "sha256", "audience_json", "published_by", "revoked"} <= cols:
            return  # Старая неполная схема: происхождение файла не установлено. Следующая миграция проверит заново.
        public = ("channel='release' AND audience_json IS NULL AND published_by NOT IN ('ci','') AND revoked=0 "
                  "AND length(sha256)=64 AND sha256 NOT GLOB '*[^0-9a-f]*'")
        con.execute("INSERT OR IGNORE INTO public_build_history SELECT platform,tag,sha256 FROM builds WHERE " + public)
        for verb in ("INSERT", "UPDATE"):
            con.execute(f"CREATE TRIGGER IF NOT EXISTS remember_public_build_{verb} AFTER {verb} ON builds "
                        f"WHEN NEW.channel='release' AND NEW.audience_json IS NULL AND NEW.published_by!='ci' "
                        "AND NEW.published_by!='' AND NEW.revoked=0 AND length(NEW.sha256)=64 "
                        "AND NEW.sha256 NOT GLOB '*[^0-9a-f]*' BEGIN INSERT INTO public_build_history(platform,tag,sha256) "
                        "VALUES(NEW.platform,NEW.tag,NEW.sha256) ON CONFLICT DO NOTHING; END")


def _drop_news_chat(con: sqlite3.Connection) -> None:
    """Чат «Новости» (`news`) убран 2026-12-15: сообщения, отметки прочтения и сама строка удаляются. Идемпотентно."""
    with tx(con):
        con.execute("DELETE FROM group_messages WHERE chat_id = 'news'")
        con.execute("DELETE FROM group_reads WHERE chat_id = 'news'")
        con.execute("DELETE FROM group_chats WHERE id = 'news'")


def _sync_dev(con: sqlite3.Connection) -> None:
    """`users.dev` на каждом старте приводится к `SONAR_DEV_USERS` (нет переменной — `folzy`): `dev = 1` у логинов из
    списка, `dev = 0` у остальных. Других мест, где ставят флаг (админка, бот), нет — убрали логин из переменной,
    канал dev у человека закрылся после перезапуска."""
    from .build_access import dev_logins
    names = sorted(dev_logins())
    marks = ",".join("?" * len(names))
    con.execute(f"UPDATE users SET dev = 1 WHERE dev = 0 AND lower(login) IN ({marks})", names)
    con.execute(f"UPDATE users SET dev = 0 WHERE dev = 1 AND lower(login) NOT IN ({marks})", names)


# Индексы обращений — здесь, а не в SCHEMA: перестройка tickets их роняет, и создавать их надо после неё.
SUPPORT_INDEXES = [
    ("tickets_user", "tickets(user_id, created_at)"),
    ("tickets_tg", "tickets(tg_id, created_at)"),
    ("support_messages_ticket", "support_messages(ticket_id, created_at)"),
    ("support_files_ticket", "support_files(ticket_id)"),
    ("support_files_user", "support_files(user_id)"),
    ("support_files_expires", "support_files(expires_at)"),
]
TICKET_COLUMNS = ("id, user_id, tg_id, kind, platform, topic_id, status, app_version, os, created_at, closed_at,"
                  " topic, source, log_code, verdict")


def _tickets_tg_id_nullable(con: sqlite3.Connection) -> None:
    """tg_id обращения стал необязательным (с сайта пишет и аккаунт без Telegram). SQLite не снимает NOT NULL
    через ALTER — перестройка таблицы по 12 шагам из документации SQLite («Making Other Kinds Of Table Schema Changes»).
    Нужна только базе, где у tg_id ещё стоит NOT NULL; пустая таблица `tickets` из SCHEMA уже новая."""
    notnull = {r["name"]: r["notnull"] for r in con.execute("PRAGMA table_info(tickets)")}
    if not notnull.get("tg_id"):
        return
    con.execute("PRAGMA foreign_keys = OFF")       # вне транзакции: внутри неё PRAGMA молча ничего не делает
    try:
        with tx(con):
            start = SCHEMA.index("CREATE TABLE IF NOT EXISTS tickets (")
            ddl = SCHEMA[start:SCHEMA.index("\n);", start) + 3]
            con.execute(ddl.replace("CREATE TABLE IF NOT EXISTS tickets", "CREATE TABLE new_tickets", 1))
            con.execute(f"INSERT INTO new_tickets ({TICKET_COLUMNS}) SELECT {TICKET_COLUMNS} FROM tickets")
            con.execute("DROP TABLE tickets")
            con.execute("ALTER TABLE new_tickets RENAME TO tickets")
            # только свои таблицы: чужие нарушения, если они были, к этой перестройке не относятся
            broken = con.execute("PRAGMA foreign_key_check(tickets)").fetchall() + con.execute(
                "PRAGMA foreign_key_check(support_messages)").fetchall()
            if broken:
                raise sqlite3.IntegrityError(f"после перестройки tickets нарушены внешние ключи: {len(broken)}")
    finally:
        con.execute("PRAGMA foreign_keys = ON")


def kv_get(con: sqlite3.Connection, key: str) -> str | None:
    r = con.execute("SELECT value FROM kv WHERE key = ?", (key,)).fetchone()
    return r["value"] if r else None


def kv_set(con: sqlite3.Connection, key: str, value: str) -> None:
    con.execute("INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", (key, value))
