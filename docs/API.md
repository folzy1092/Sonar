# Sonar — API сервера

База: `<API>` = `SONAR_PUBLIC_URL` + `/api` = `https://try-sonar.ru/api` (Velt, HTTPS даёт прокси хостера, SPEC §3.2; 2026-11-25).
Сайт живёт в корне того же домена, админка — `/admin`, поэтому всё API — под `/api`. Пути ниже — относительно `<API>`.
`/health`, `/config`, `/events` раньше жили в корне — там остались алиасы, пока клиенты не переедут. JSON, UTF-8. Время — миллисекунды Unix (`*_at`).
Авторизация: `Authorization: Bearer <session>` (кроме помеченных «без авторизации»).

Ошибка — всегда так:
```json
{"error": {"code": "login_taken", "message": "Логин уже занят"}}
```
Коды HTTP: 400 неверные данные, 401 нет/неверная сессия, 403 нельзя, 404 нет,
409 конфликт, 429 лимит, 502 сервис (SC/Яндекс) ответил ошибкой, 503 сервис недоступен.
Неизвестный путь под `/api` — `404 not_found`, не тот метод — `405 method_not_allowed`, неверное тело — `400 bad_request`.

Лимит запросов на IP (сделано 2026-11-25, `server/sonar/api/`): всё `/api` — 300 в минуту, `/api/auth/*` — ещё и 20 в минуту.
Сверх — `429 too_many` с `Retry-After: 60`. IP за прокси хостера — только из заголовков доверенного прокси (`SONAR_TRUSTED_PROXIES`).
`GET /api/version` (без авторизации, `no-store`, 2026-12-06, `api/misc.py`) — что стоит на сервере: `sha` (коммит кода из
`sync.py`, 12 знаков; вне хостинга `null`), `started_at` (секунды Unix, запуск процесса), `site` {`version` — хэш архива
сайта, `installed_at` — когда поставлен}, `builds` {`windows`, `ios`, `android` (с 2026-12-08): `version`, `build`, `published_at` текущего релиза или
`null`}. Агент сверяет `sha` с `git log origin/main` и сам видит, был ли `/update`.

CORS — только сайт (`https://try-sonar.ru`, `https://www.try-sonar.ru`); приложениям он не нужен.


## 1. Аккаунт

Сделано 2026-11-25 (этап 2, `server/sonar/api/auth.py`, `api/me.py`, `sessions.py`): всё из таблицы, кроме аватара,
фона, `/public/users`, `/notifications` и `/reports`. Уточнения к таблице:
- нет логина и неверный пароль — один ответ `401 bad_credentials` (не подсказываем, что логин есть); лимит входа —
  5 попыток за 15 минут на логин и 30 — на IP (`429 too_many`; IP мягче: за одним адресом сидят мобильный оператор и общий nginx), регистрация — 5 в час на IP, закрытая в админке —
  `403 registration_closed`;
- **Адрес клиента за прокси** (2026-11-26): лимиты по IP считаются по настоящему адресу из `X-Forwarded-For`, если запрос пришёл
  от доверенного прокси — из `SONAR_TRUSTED_PROXIES` или с адреса, на который указывает домен из `SONAR_PUBLIC_URL`
  (DNS, кэш 10 мин). `GET /api/whoami` отвечает `ip`, `remote`, `forwarded_for`, `real_ip`, `proto` — по нему видно, что сервер
  принимает за адрес клиента (если `ip` у всех один и тот же — прокси не доверенный и лимит общий);
- **Блокировка** (2026-11-26, `sonar/bans.py`): любой запрос заблокированного с настоящим токеном — **`403 account_banned`**,
  `{"error": {"code": "account_banned", "message": "Учётная запись заблокирована …", "until": <мс>|null, "reason": "…"|null}}`
  (`until: null` — навсегда). Сессии при бане **не удаляются**, чтобы клиент узнал причину; клиент на этот код выходит из
  аккаунта локально (без `/auth/logout`, он тоже 403), стирает токен и показывает экран «Учётная запись заблокирована» со
  сроком и причиной; после разбана тот же вход работает как обычно. Вход заблокированного верным паролем —
  `403 account_banned` с теми же полями, неверным — обычный `401 bad_credentials` (аккаунт не выдаём); регистрация нового
  аккаунта с устройства заблокированного — `403 account_banned`. Временный бан снимается сам (раз в минуту и при входе);
- `PUT /me/password` после смены **завершает все остальные сессии** (решение владельца 2026-11-25);
- `PATCH /me` — только `username` (правила логина, `409 login_taken`) и `display_name` (1–48); логин не меняется;
- `POST /auth/link` с `{telegram}` снаружи — `403`: такой запрос создаёт только бот; `GET /auth/link/{code}` и
  approve/reject по закрытой или чужой ссылке — `410 link_closed`;
- опрос (`…/poll`) отдаёт сессию **один раз**, дальше — `expired`; `POST /auth/telegram/start` с `purpose: login`
  требует `device` и возвращает ссылку `?start=link_<код>`, с `purpose: link` — `?start=tg_<код>`;
- `PUT /me/device` берёт id устройства из сессии, не из тела; `last_seen_at` пишется не чаще раза в 5 минут.

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/auth/register` (без авт.) | `{login, password, device}` → `{session, user}` |
| POST | `/auth/login` (без авт.) | `{login, password, device}` → `{session, user}` |
| POST | `/auth/logout` | — → `204` |
| POST | `/auth/telegram/start` | `{purpose: "login"\|"link", device?}` → `{request_id, link, expires_at}` (для `login` — без авт.) |
| GET | `/auth/telegram/poll/{request_id}` | → `{status: "pending"\|"approved"\|"rejected"\|"expired", session?, user?}` |
| POST | `/auth/link` (без авт.) | быстрая ссылка (5 мин): `{device}` или `{telegram}` → `{code, url, expires_at}` — BOT.md §3, §6 |
| GET | `/auth/link/{code}/poll` (без авт.) | → `{status, session?, user?}` |
| GET | `/auth/link/{code}` | (вошедший) кто просит доступ → `{for, created_at, expires_at}` |
| POST | `/auth/link/{code}/approve` · `/reject` | (вошедший) → `204` |
| POST | `/reports` | баг / идея из приложения → `{id}` (BOT.md §2.10) |
| DELETE | `/auth/telegram` | отвязать (только если есть пароль) → `204`; без пароля — `403 no_password`; своей сессии меньше **24 ч** — `403 session_too_new` «Вход был недавно — отвязать Telegram можно через 24 часа» (ревью Э11) |
| PUT | `/me/password` | `{old_password?, new_password}` → `204` (`old` не нужен, если пароля не было); `403 bad_password`, `429 too_many` — 5 неверных старых за 15 минут |
| GET | `/me` | → `User` (Windows до сервера держит профиль в настройках `profile.name / username / avatar` — `SETTINGS.md`; с сервером берёт отсюда и шлёт правки `PATCH /me`) |
| PATCH | `/me` | `{username?, display_name?, avatar?}` → `User` |
| GET | `/me/devices` | → `[Device]` (это устройство — `current: true`) |
| PUT | `/me/device` | при **каждом запуске** клиента: `{device}` → `Device` — сервер обновляет имя, ОС, `app_version`, `build`, `last_seen_at` этого устройства |
| PATCH | `/me/devices/{id}` | переименовать: `{name}` (≤ 48 символов) → `Device` |
| DELETE | `/me/devices/{id}` | завершить сессию устройства → `204`. Своя сессия моложе **24 ч** → `403 session_too_new` «Вход был недавно — завершать другие сессии можно через 24 часа» (свою можно всегда — это `POST /auth/logout`) |
| PUT | `/me/avatar` | multipart `file` (JPEG/PNG ≤ 5 МБ, сервер режет до 512×512) → `{avatar_url}` |
| DELETE | `/me/avatar` | → `204` |
| PUT | `/me/background` | multipart `file` (картинка ≤ 5 МБ или видео ≤ 10 с, ≤ 15 МБ) → `{id, kind: "image"\|"video", url}` |
| DELETE | `/me/background` | → `204` |
| GET | `/public/users/{username}` (авт. необязательна — друг видит больше; сайт на том же адресе — CORS не нужен; гостю кэш 60 с, со входом — `private, no-store`) | → `PublicProfile` (ниже), нет или забанен — `404 not_found`; шапка — 2026-11-26 утром, разделы — 2026-11-26 (`sonar/public_profile.py`) |
| GET | `/public/users/{username}/likes?after=0&limit=50` (авт. необязательна, кэш как у профиля) | → `{count, tracks: PublicTrack[], next}` — Любимые целиком страницами («и ещё N» в профиле друга, FIXES Э5в §1, 2026-12-05); `after` — сколько уже показано, `next` — следующий `after` или `null`; раздел закрыт смотрящему — `404 not_found` |
| GET | `/public/users/{username}/playlists/{id}` (авт. необязательна) | → `PublicPlaylist` + `tracks: PublicTrack[]` (до 1000, по позиции) + `truncated: bool` (`true` — треков в плейлисте больше, чем отдано; клиенту не сохранять урезанный плейлист молча) — открыть плейлист из профиля и сохранить к себе; раздел закрыт, плейлист скрыт или чужой совместный — `404 not_found` |
| GET | `/public/charts/pick` (без входа, кэш 60 с) | → `{track: PublicTrack}` — один трек из топа недели чартов Sonar (из первых 5, меняется раз в 10 мин) для страницы 404 сайта; чартов нет — `204` (2026-12-01, COMMUNITY Э5) |
| GET | `/notifications?since=` | → `[{id, title, text, created_at, read}]` |
| POST | `/notifications/read` | `{ids: [id]}` → `204` |

`PublicProfile` — страница профиля по ссылке `https://try-sonar.ru/@username` (SPEC §4.5а): сайт
(`site/src/scripts/profile-view.ts`) и предпросмотр «Как видят мой профиль» на ПК (`windows/src/lib/public-profile.ts`).
Собирает сервер из того, что устройства уже прислали: синк (`like`, `playlist`, `playlist_item`, `setting`),
`POST /plays`, `PUT /player/state`. У сервисов ничего не спрашивает.

```
{username, display_name, number, avatar_url, created_at,
 now,                                                              // часы сервера, мс — от них сайт считает позицию и «2 ч назад»
 now_playing: PublicTrack + {position_ms, updated_at} | null,     // позиция на момент снимка updated_at, досчитывает сайт
 last_played: {track: PublicTrack, at} | null,                    // не играет — последний трек плеера; прячется с now_playing
 stats: {plays, total_ms, tracks, artists, streak_days} | null,   // null — ещё ничего не прослушано
 top_artists: [{name, avatar_url, cover_url, ref, plays}],         // до 6; cover_url — обложка его самого слушаемого трека; ref — `artists[].ref` из открытых карточек (нет — null, клиент ищет по имени)
 listening_rhythm: [минуты] | null,                                // 30 дней, старые первыми, сегодня (UTC) — последний; со stats (2026-12-01)
 top_tracks: [PublicTrack без duration_ms + {plays}],              // топ за 7 дней, до 5; со stats, без импорта истории (2026-12-01)
 deep: bool,                                                       // идёт ли подписка Sonar Deep — значок в шапке (2026-12-01)
 likes: {count, tracks: [PublicTrack]},                            // треков до 8, count — все, что видно гостю (как у `/likes`); нечего показать — null
 playlists: [{id, name, track_count, duration_ms, covers}],        // свои плейлисты Sonar, до 12, обложек до 4
 playlist_count,
 showcase: [{kind, ref, title, subtitle, cover_url}],             // из настройки profile.showcase, до 6
 look: {color?, nick_font?, nick_effect?, nick_color2?,           // шапка как у хозяина (2026-12-02, sonar/profile_look.py)
        layout, status, bio, links: [{kind, url}],                 // layout: avatar · big_name · banner · center; ссылок до 5
        banner_url | null, background_url | null},                 // стиль ника — только заданное, чужое значение отбрасывается
 friends: {count, users: [Member]} | null,                        // до 8, свежие сверху; privacy.friends (2026-11-30)
 mutual: n | null,                                                 // общих друзей — вошедшему, не себе, если друзья ему открыты
 private: ["now_playing" | "stats" | "likes" | "playlists" | "friends"]}  // какие разделы скрыты от смотрящего
PublicTrack = {ref, title, artist, cover_url | null, duration_ms | null}
```

`now_playing.ref` и `likes.tracks[].ref` (2026-12-01) нужны другу: реакция на трек (§ «Реакции и предложения») и «Микс на
двоих» (PACK_2 §11) — клиент смешивает свои Любимые с `likes.tracks` и `top_artists` друга, сервер микс не собирает.

`avatar_url` — `https://try-sonar.ru/api/public/avatars/<token>`: случайный 192-битный токен, сохранённый сервером
на ревизию `profile.avatar` (не хэш ника, ID или картинки). Не требует переменных окружения. `GET /public/avatars/{token}`
отдаёт байты (`webp` / `jpeg` / `png`, до 400 КБ, публичный кэш 5 минут); незнакомый токен, старая ревизия, удалённая
картинка или забаненный/удалённый аккаунт — `404` при запросе сервера; токен готовится при записи синка (старые БД
получают его при открытии), а в списках друзья/комнаты читается вместе с существующими метаданными. Уже полученная/закэшированная картинка может быть
видна до истечения кэша. Изменение картинки меняет адрес. Нет аватара — `null`, сайт рисует
коллаж из обложек топа. Старый адрес `GET /public/users/{username}/avatar` перенаправляет на новый без кэширования,
чтобы не ломать установленные клиенты. Это совместимость известного публичного профиля, а не каталог пользователей.
Ник в публичном профиле и его страницы остаются частью функции публикации; непрозрачный адрес сам по себе не скрывает
публичную фотографию от узнавания. Публичный счётчик главной возвращает только `{users: n}`: никаких токенов, аватаров,
ников или списка пользователей.

`look` (2026-12-02) — настройки `profile.*`, которые синкают ПК и iPhone, проверенные по тем же спискам, что
`windows/src/lib/profile-look.ts` (цвета, шрифты и эффекты ника, раскладки, виды ссылок — **списки менять в обоих местах**);
ссылки — только `http(s)` с доменом, до 300 знаков. `banner_url` / `background_url` сохраняют адреса по нику:
`GET /public/users/{username}/banner` и `…/background` (до 700 КБ, с верным `v` неизменяемый кэш на год, иначе 5 минут; `404` при отсутствии/бане). Видны всем, как имя и аватар.

`GET /public/users/{username}/og.png?lang=ru|en|uk` (2026-12-02, `sonar/profile_og.py`) — превью профиля 1200×630 для
ссылок (`og:image` страницы `/@ник`): фон или баннер профиля (нет — свечение цвета профиля), аватар (нет — первая буква),
имя, `@ник` и «N ч музыки» — только если статистика открыта гостю. Коллажа обложек нет: их адреса пишет клиент, а сервер
по чужим адресам не ходит. Кэш у клиентов — час, на сервере — 100 последних картинок по входным данным.

Только публичные поля: ни `item_id`, ни токенов, ни устройств; имя и аватар — только профиля Sonar
(`PATCH /me`), не аккаунта SoundCloud / Яндекса. `now_playing` — только пока трек играет (пауза — `null`); на паузе и после — `last_played` (последний трек плеера и
когда о нём слышали), его закрывает та же настройка `privacy.now_playing`. Обложка исполнителя в `top_artists` берётся
только из открытого гостю: Любимые (если открыты), открытые плейлисты, общая таблица треков.
Гость — не друг: раздел виден только при `privacy.<раздел> = everyone` (нет настройки — `everyone`);
`friends` и `nobody` прячут раздел — он `null` (`top_artists` идёт вместе со `stats`), а его имя попадает в `private`.
Пустой раздел (ничего не прослушано, лайков нет) — тоже `null`, но без `private`: сайт прячет блок, а не рисует нули.
Плейлисты со скрытием из «Все» и из `privacy.hidden_playlists` (массив id или JSON-строка с массивом) не отдаются; плейлист в витрине прячется вместе
с плейлистами. Лайки — только треков (артисты и альбомы не считаются), свежие сверху.

### Друзья (сервер — 2026-11-30, `server/sonar/friends.py`, `api/friends.py`)

Все — с сессией (`Bearer`). `Member` = `{username, display_name, avatar_url}`.

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/friends` | → `{friends: [Member + {since}]}` (свежие сверху) |
| GET | `/friends/requests` | → `{incoming: [{id, user: Member, created_at}], outgoing: [...]}` (только ждущие) |
| GET | `/friends/now` | «Сейчас слушают друзья» → `{now, friends: [{user: Member, now_playing: PublicTrack + {position_ms, updated_at} \| null, presence: {online, seen_at} \| null, device: "windows" \| "ios" \| "android" \| null}]}` — каждое поле по приватности друга: `privacy.now_playing`, `privacy.online`, `privacy.device` (по умолчанию «друзья»); играющие первыми |
| POST | `/friends/requests` | `{username}` (с `@` или без) → `201 {relation: "pending_out", request_id}`; встречная заявка уже была — `200 {relation: "friend"}` |
| POST | `/friends/requests/{id}/accept` | только получатель → `{relation: "friend"}` |
| POST | `/friends/requests/{id}/decline` | получатель — отклонить, отправитель — отозвать → `204` |
| DELETE | `/friends/{username}` | → `204`; не друзья — `404 not_friends` |
| GET | `/users/{username}/relation` | → `{relation: none \| pending_out \| pending_in \| friend \| self \| blocked, request_id, mutual, can_request?}` |
| GET | `/users/search?q=` | от 2 знаков, по началу ника, точное первым, до 10 → `{users: [Member]}` |
| POST / DELETE | `/users/{username}/block` | заблокировать / разблокировать → `204` |
| GET | `/blocks` | → `{users: [Member]}` |

Правила (одни для API и кнопок в боте):
- заявку принимает правило получателя `privacy.friend_requests`: `everyone` / `fof` (есть общий друг) / `nobody` →
  иначе `403 requests_closed`; тот же ответ, если кто-то из двоих заблокировал другого. Блокировку можно заподозрить
  (вошедшему заблокированному профиль отвечает `404`, а гостю — `200`), прямо её не называем;
- `400 self`, `404 not_found` (нет или забанен), `409 already_friends`, `409 already_sent`;
- отклонённую заявку тот же человек повторит через 7 дней от отказа, отозванную сам — через сутки от отзыва (иначе
  «отправил → отозвал» по кругу засыпал бы получателя сообщениями бота), раньше — `429 too_soon`; антиспам — до 20 заявок
  в сутки (отозванные считаются) и до 100 ждущих (`429 too_many`), друзей — до 1000 у каждого из двоих (`409 too_many_friends`);
- забаненные не считаются друзьями и общими друзьями, их заявку принять нельзя; дружбу и блок с забаненным снять можно;
- `relation.mutual` — `null`, если хозяин закрыл от смотрящего список друзей (`privacy.friends`);
- блокировка снимает дружбу и заявки в обе стороны; заблокированному чужой профиль (`/public/users/…`, `relation`)
  отвечает `404`, в поиске его не видно;
- новая заявка — сообщение ботом `@SonarMusicApp` с кнопками «Принять» / «Отклонить» (если Telegram привязан), приняли —
  отправителю «… теперь у тебя в друзьях».

**Приватность по-настоящему.** `GET /public/users/{username}` принимает необязательную сессию: аудитория раздела
(`privacy.now_playing` / `stats` / `likes` / `playlists` / `friends`) `friends` открыта другу, `nobody` — никому, кроме
хозяина, хозяин видит всё. Со входом ответ `Cache-Control: private, no-store`. Новые поля `PublicProfile`:
`friends: {count, users: [Member]} | null` (до 8, свежие сверху; аудитория `privacy.friends`, по умолчанию все; скрыто —
`"friends"` в `private`) и `mutual: n | null` (общих друзей — только вошедшему и не себе).

### «Схожесть» вкуса — `GET /users/{username}/taste` (договор, 2026-11-22; сервер — 2026-11-30, `taste_match.py`)

Блок «Схожесть» в профиле друга (docs/NEXT_FRIEND.md §2): насколько вкус того, кто смотрит, совпадает со вкусом
владельца профиля. Только с авторизацией и **только друзьям** (друзья — с сервером): не друг → `403 not_friends`,
свой профиль → `400 self`. Учитывает `privacy.*` владельца профиля: скрыты Любимые — лайки в расчёт не идут и
`tracks` пустой; скрыта статистика — только лайки; скрыто всё — `403 private`.

| Метод | Путь | Ответ |
|---|---|---|
| GET | `/users/{username}/taste` | `TasteMatch` или `204` — сравнивать не с чем (ни топа, ни лайков у кого-то из двоих) |

```
TasteMatch = {percent: 0…100, level: "very" | "similar" | "different",
              user: {username, display_name, avatar_url},           // владелец профиля
              artists: [{name, ref?, ref_verified?, avatar_url?, cover_url?, plays}], // общие, сначала те, кого оба слушают больше, до 24
              tracks: [PublicTrack]}                                // общие лайки, до 5, в порядке Любимых смотрящего
```

Формула — одна на ПК (`windows/src/lib/taste-match.ts`, тесты рядом), iPhone (`ios/Sonar/Core/Account/TasteMatch.swift`)
и сервере; менять — везде сразу:

- исполнители — топ за всё время (как `stats.top_artists`, до 50): доля = прослушивания / все прослушивания топа,
  пересечение = Σ min(доля у меня, доля у друга) по общим; имена сравниваются без регистра, ё = е (у друга тот же
  артист может быть с другого сервиса); `ref` и аватар — смотрящего, чего нет — владельца;
- лайки — общие (по `ref` или «артист + название») / max(меньший из двух списков, 20);
- `percent` = round(√(0.7 · исполнители + 0.3 · лайки) · 100); нет лайков у кого-то — только исполнители, нет топа —
  только лайки; `level`: ≥ 85 — `very` («Очень похожие вкусы»), ≥ 60 — `similar`, ниже — `different`.

Сервер считает при запросе (кэш рейтинга на 1 ч на пару пользователей). Метаданные карточек пересчитываются отдельно с текущей видимостью: прямой однозначный кредит видимой записи либо подтвержденный кредит второго участника только для той же видимой записи с точным provider track ref. Конфликт ref не разрешается по имени. `ref_verified` подтверждает этот ID; `cover_url` — необязательная обложка разрешенной записи, не фото артиста. Отзыв доступа исключает скрытые кредиты, даже при горячем кэше. Статистика схожести и порядок списка не меняются. До сервера блок
виден только в предпросмотре «Друг» на ПК (`pages/ProfilePage.svelte`, демо-друг — `demoFriendTaste`).

`device` = `{id, name, platform, os, app_version, build}`, например
`{"id": "6f1c…-uuid", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "0.1.0", "build": 239}`:

- `id` (`device_id`) — **постоянный id устройства**, его придумывает клиент: iPhone — UUID, созданный один раз и
  сохранённый в Keychain (переживает переустановку, как в Shadow); ПК — HWID. Повторный вход с того же
  устройства заменяет его прежнюю сессию, а не добавляет строку в «Устройства». Тот же id — в `op_id` синка.
- `name` — человекочитаемо: iPhone — модель по `utsname.machine` («iPhone 15 Pro», таблица — `ios/Sonar/Core/Account/DeviceInfo.swift`);
  ПК — «Windows 10 (Folzy)» / «Windows 11 (Folzy)» (имя ПК в скобках). Пользователь может переименовать.
- `platform` — `ios` | `windows` | `android`. `os` — «iOS 18.1», «Windows 10 22H2».
- `app_version` + `build` — версия Sonar; приходят при входе и при каждом запуске (`PUT /me/device`), поэтому
  сервер знает последнюю версию каждого устройства.

```json
// Device
{"id": "6f1c…", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "0.1.0",
 "build": 239, "created_at": 1794340534779, "last_seen_at": 1794340600000, "current": true}
```

`created_at` — когда на устройстве вошли (начало сессии; по нему правило 24 ч), `last_seen_at` — последний запрос.

Быстрая ссылка (`POST /auth/link`) отвечает `{code, url, bot_url, expires_at}`: `url` = `https://try-sonar.ru/auth/<code>`
(открыть там, где уже вошли; QR на новом устройстве), `bot_url` = `https://t.me/SonarMusicApp?start=link_<code>` —
«Войти через Telegram» на новом iPhone/ПК. `GET /auth/link/{code}` → `{for: {kind, name, platform?}, created_at, expires_at}`.

Клиенты держат аккаунт за флагом, пока сервера нет: iOS — `AccountStore.serverEnabled` (адрес из Info.plist
`SonarAPIBaseURL` или настройки `server.url` **и** `server.enabled = true`, по умолчанию false); Windows — `sync.server`
и сессия в keyring. Сессия — только в Keychain / keyring.

```json
// User
{"id": "u_01J...", "login": "folzy", "username": "folzy", "display_name": "Folzy",
 "number": 104633, "avatar_url": null, "created_at": 1791590400000,
 "telegram": {"id": 123, "username": "cocainemodel"}, "has_password": true,
 "services": {"soundcloud": {"connected": true, "name": "Folzy", "premium": null},
              "yandex": {"connected": false}},
 "subscription": {"deep": true, "plan": "echo", "until": 1796000000000, "via": "own", "limits": false, "dev": false,
                  "iat": 1796000000000, "sig": "<base64url Ed25519>"},
 "build_channels": ["dev", "beta", "release"]}
// build_channels (2026-12-07, WEB_ACCOUNT Э9) — каналы сборок аккаунта от старшего к младшему: аккаунт разработчика —
// ["dev","beta","release"], с выданной бетой — ["beta","release"], остальные и забаненные — ["release"]. Клиент показывает
// переключатель канала в «Обновлениях», только если каналов больше одного (§8).
// subscription (2026-12-02) — Sonar Deep: своя (via = own) или место в чужой (seat); limits — сервер включил оплату
// (PAYMENTS_ENABLED), только тогда клиенты включают бесплатные пределы и замки Deep (ПК / iPhone `subscriptionOf`).
// subscription.sig / iat (2026-12-13, `server/sonar/subsign.py`) — подпись Ed25519 блока. Подписана строка `sonar-sub1|<user.id>|<deep 1/0>|<plan>|<until>|<via>|<limits 1/0>|<dev 1/0>|<iat>`
// (пустое поле — пустая строка). Ключ — `GET /api/sub-key` → `{"alg":"ed25519","key":"<base64url, 32 байта>"}` (публично). Клиент
// проверяет подпись; клиенты со старым кодом поля не читают. `dev` — аккаунт разработчика (`users.dev`, `SONAR_DEV_USERS`): статус «Dev» клиент берёт отсюда, а не по нику.
```

## 1а. Сайт: веб-сессии (`/api/web/*`; сервер — 2026-12-07, WEB_ACCOUNT Э1, `server/sonar/web_sessions.py`, `api/web.py`)

Вход на `try-sonar.ru` (кабинет `/account`). Тот же аккаунт, что в приложениях: **логин + пароль** или **Telegram через
одноразовую ссылку из бота**. Почты и Google в Sonar нет, Login Widget не делаем.

- **Сессия — cookie `sonar_web`**: значение — токен, `HttpOnly; Secure; SameSite=Lax; Path=/`, 180 дней. В базе, как у
  приложений, только SHA-256 токена. Это строка той же таблицы `sessions`, поэтому смена пароля (`PUT /me/password`),
  «Выйти на других устройствах» и бан действуют и на неё. Каждый вход — новая строка: `platform: "browser"`,
  `id` = `web_<12 hex>`, `name` из User-Agent («Safari · iPhone», «Chrome · Windows», «Яндекс Браузер · macOS»;
  не узнали — «Браузер»), `os` — короткая ОС или `null`. В `GET /me/devices` приложений она видна как обычное устройство.
- **Токен браузерной сессии не принимается как Bearer** (`401`) и не уходит в JSON: заявку, начатую с сайта (`/web/telegram/start`), не отдаёт и `/auth/telegram/poll`, `/auth/link/{id}/poll` (`404`). Так же Bearer браузера не годится для `/api/live`, `/api/sync/*`, `/api/public/*` (там он — как без входа) и обновлений (`sessions.app_session`).
- **Ответы `/api/web/*` — `Cache-Control: no-store`.** Страницы сайта — с `X-Frame-Options: DENY`, `Content-Security-Policy: frame-ancestors 'none'` и `X-Content-Type-Options: nosniff` (ревью Э11).
- **Cookie `sonar_who`** (Э12) — не секрет: URL-кодированный ник (`mira`), `Path=/; Secure; SameSite=Lax`, **без `HttpOnly`**, срок как у
  `sonar_web` (180 дней). Ставится рядом с `sonar_web` при любом входе (`/web/login`, `/web/bot-login`, одобренный `/web/telegram/poll`),
  перевыставляется на `GET /web/me`, стирается везде, где стирается `sonar_web` (выход, выход этой вкладки из «Устройств»,
  удаление аккаунта). Шапка сайта читает её скриптом, чтобы показать аватар без запроса; доверять ей нельзя — доступ даёт только `sonar_web`.
- **Cookie принимают только `/api/web/*`.** `/api/me/*`, `/api/auth/*` и остальное — по-прежнему только `Authorization: Bearer`.
  Cookie с токеном приложения (не `browser`) сессией не считается.
- **Приложение не может назваться браузером:** `device.platform = "browser"` в `/auth/register|login|link|telegram/start`
  и `PUT /me/device` — `400 bad_device`. Платформу `browser` ставит только сервер.
- **CSRF — по `Origin`.** На каждом `POST` / `PUT` / `PATCH` / `DELETE` под `/api/web/*` заголовок `Origin` (нет — `Referer`)
  должен быть сайтом: origin из `site_url`, с `www.` и без. Нет обоих или не совпало (в том числе `null`, `http://`) —
  `403 bad_origin`; проверка идёт до разбора тела и сессии. Если `Origin` есть, `Referer` не смотрим. `GET` не проверяется.
- **Лимиты** — как в приложении: `POST /web/login`, `POST /web/bot-login`, `POST /web/telegram/*`, `PUT /web/password` и `DELETE /web/account`
  считаются в «строгом» лимите `/api/auth/*` (20 попыток в минуту на IP), неверные пароли — в лимите входа (5 за 15 минут
  на логин, 30 на IP; пароль при удалении аккаунта считается в том же лимите на логин).

| Метод и путь | Тело | Ответ |
|---|---|---|
| `POST /web/login` | `{login, password}` | `200 {user}` + `Set-Cookie: sonar_web`; прежняя веб-сессия этого браузера (cookie) закрывается. Ошибки — как у `POST /auth/login` (`401 bad_credentials`, `429 too_many`, `403 account_banned`) |
| `POST /web/bot-login` | `{code}` | Вход по одноразовому коду из бота («Профиль» → «Открыть кабинет», `/account?t=<код>`): `200 {user, username}` + `Set-Cookie: sonar_web`, `user` — как у `POST /web/login`. Код живёт 5 минут, одна попытка (строка стирается при любом исходе, в том числе просроченная), привязан к Telegram, которому выдан. Нет такого, просрочен, использован, Telegram с тех пор отвязан или сменён — `400 code_invalid` «Ссылка устарела — открой профиль в боте ещё раз»; заблокирован — `403 account_banned`; чужой `Origin` — `403 bad_origin` (код при этом не расходуется). Если в браузере уже есть веб-сессия (в том числе другого аккаунта) — она закрывается, входим новым |
| `POST /web/logout` | — | `204`, сессия удалена, cookie `sonar_web` и `sonar_who` стёрты; без сессии — тоже `204` |
| `GET /web/me` | — | `200 {user, device_id}` (`device_id` — `web_…` текущей сессии) + перевыставляет `Set-Cookie: sonar_who` (ник мог смениться); нет или неверная cookie — `401 unauthorized`, заблокирован — `403 account_banned` |
| `GET /web/referral` | — | `200 {code, link, invited, paid, balance}` — вкладка «Профиль», блок «Приглашения» (WEB_ACCOUNT Э12). `code` — `users.referral_code` (нет — выдаётся и сохраняется); `link` — `<site_url>/?ref=<code>`; `invited` — сколько зарегистрировалось по коду; `paid` — из них с хотя бы одной оплатой (`payments.status` из `paid` / `disputed`); `balance` — реферальный баланс, ₽ (тот же, что в боте). Нет сессии — `401 unauthorized` |
| `GET /web/avatar` | — | Собственный аватар вошедшего на сайте по сессии из cookie `sonar_web`, без ника в адресе. Кэш `no-store`; без картинки — `404`, без веб-сессии — `401 unauthorized`. |
| `GET /web/profile` | — | `200 {user, banner_url, api_key, seats}` — данные вкладки «Профиль» кабинета. `user` — как в `GET /web/me`, но `avatar_url` — настоящий адрес аватара (`…/api/public/avatars/<token>`, `null` — аватара нет); `banner_url` — адрес баннера или `null`; `api_key` — `{key, created_at}` (мс) или `null`, если ключ не выпускали; `seats` — `{used, total}` (отдано действующих мест / сколько раздаёт тариф) при своей подписке с местами (Echo и выше), иначе `null`. Нет сессии — `401 unauthorized` |
| `POST /web/api-key` | — | `200 {key, created_at}` — выпустить ключ API или заменить прежний (старый сразу перестаёт работать в `/oauth/*`). Тот же ключ, что в боте и в `POST /integrations/api-key` приложений |
| `DELETE /web/api-key` | — | `204` — ключ отозван; если ключа не было — тоже `204` |
| `POST /web/telegram/start` | — | `200 {request_id, link, expires_at}`; `link` — `https://t.me/<бот>?start=link_<код>`, живёт 5 минут. Ставит cookie `sonar_tg_login` (секрет, `HttpOnly; Secure; SameSite=Strict; Path=/api/web/telegram`, 5 минут); в базе — только его SHA-256 |
| `POST /web/telegram/poll/{request_id}` | — | `{status: "pending" \| "rejected" \| "expired"}`; после «Разрешить» в боте — `200 {status: "approved", user}` + `Set-Cookie: sonar_web`, cookie `sonar_tg_login` стирается. Повторный опрос в течение двух минут отдаёт ту же сессию. Нет cookie `sonar_tg_login` или она не от этой заявки, чужой код, запрос из приложения — `404` (опрос из другого браузера сессию не получит). `GET` — `405` (ревью Э11) |

**Вкладка «Безопасность»** (WEB_ACCOUNT Э4, `server/sonar/api/web_security.py`). Все ручки — по cookie `sonar_web`, небезопасные —
с проверкой `Origin`; нет сессии — `401 unauthorized`.

| Метод и путь | Тело | Ответ |
|---|---|---|
| `PUT /web/password` | `{new_password, old_password?}` | `204`. Смена пароля закрывает остальные сессии — приложения и браузеры, текущая жива; первая установка пароля (его не было) сессии не трогает (так же `PUT /me/password`). `old_password` нужен, только если пароль уже есть. Ошибки: `403 bad_password` (старый не подошёл), `400 password_short` (меньше 8 символов), `429 too_many` (5 неверных старых за 15 минут — общий счётчик с входом по логину), `400 bad_request` |
| `POST /web/telegram/link/start` | — | `200 {request_id, link, expires_at}`; `link` — `https://t.me/<бот>?start=tg_<код>`, живёт 5 минут. Привязку завершает бот (как `POST /auth/telegram/start` с `purpose: link`) |
| `GET /web/telegram/link/poll/{request_id}` | — | `{status: "pending" \| "rejected" \| "expired"}`; после привязки — `{status: "approved", user}`. Чужой или несуществующий `request_id`, а также запрос входа — `404 not_found` |
| `DELETE /web/telegram` | — | `204`, Telegram отвязан. Без пароля — `403 no_password` («последний способ входа отвязать нельзя»); текущему входу меньше суток — `403 session_too_new` |
| `GET /web/privacy` | — | `200 {"<ключ>": значение}` — все 12 ключей `privacy.*` (`friend_requests`, `playlists`, `likes`, `now_playing`, `stats`, `messages`, `room_invites`, `room_visible`, `friends`, `online`, `device`, `queue_add`, у каждого префикс `privacy.`), значения — строки, умолчания и допустимые значения — как в `SETTINGS.md` «Приватность». Старые значения (bool, `visible`) отдаются как `everyone` / `nobody` |
| `PUT /web/privacy` | `{"privacy.<ключ>": значение, …}` (любое подмножество) | `200` — тот же объект, что у `GET`, после записи. Неизвестный ключ, не строка или недопустимое значение (`messages` / `queue_add` — только `friends` / `nobody`, `fof` — только у `friend_requests`) — `400 bad_request`, ничего не записано. Запись идёт строкой `setting` в синк: приложения получат её при следующем `GET /sync/pull` |
| `GET /web/devices` | — | `200 [...]` — то же, что `GET /me/devices`: все сессии аккаунта (в том числе `platform: "browser"`), текущая — `current: true` и первой |
| `DELETE /web/devices/{device_id}` | — | `204`. Своя сессия — это выход (cookie стирается). Чужая — правило 24 часов как у `DELETE /me/devices/{id}`: `403 session_too_new`, пока текущему входу нет суток. Нет такого устройства — `404 not_found` |
| `POST /web/devices/revoke-others` | — | `204`: все сессии, кроме текущей, закрыты. Правило 24 часов то же — `403 session_too_new` |
| `DELETE /web/account` | `{username, password?}` | `204` + cookie стёрта: аккаунт удалён целиком. `username` — ник, без учёта регистра и «@», иначе `400 confirm_mismatch`. Есть пароль — `password` обязателен (нет — `400 bad_request`, неверный — `403 bad_password`, много попыток — `429 too_many`). Пароля нет — подтверждать нечем, поэтому правило 24 часов: `403 session_too_new`, пока текущему входу нет суток. Перед удалением человек выходит из открытых комнат как по `room.leave`: остальным уходит `room.state` (ушёл хост — комната закрыта, ушёл лидер — пульт у хоста) |
| `GET /web/purchases?before=&limit=` | — | `200 {items, next_before}` — покупки аккаунта (вкладка «Покупки»), новые первыми по `created_at`. Элемент: `{id, kind: "order" \| "balance", plan, months, amount, currency, method: "sbp" \| "card" \| "erip" \| "intl_card" \| "crypto" \| "sberpay" \| "other" \| "balance" \| null, status, created_at, paid_at}`. `order` — заказ оплаты (`amount` — ₽ по заказу, `method` — как на форме, `null` — способ выбран на форме Platega, только у заказов до 2026-12-15; показаны только `pending`, `paid`, `disputed`, `refunded`, `chargeback`, брошенные формы скрыты); `balance` — покупка с внутреннего баланса (`id` вида `b_<n>`, `amount` — сколько списано с баланса, ₽, `method: "balance"`, `status: "paid"`, `paid_at` = `created_at`). Курсор — строка `next_before` (`"<created_at, мс>:<id>"`, при равных `created_at` порядок задаёт `id`), её передают в `before` как есть; `null` — последняя страница. Допустим и голый `before=<created_at>` — строго раньше этого времени. `limit` — 1–50, по умолчанию 20; мусор в `limit` или `before` — `400 bad_request`. Только свои покупки; звёзд Telegram на сервере нет — только ₽ и баланс |

Удаление аккаунта (`Accounts.delete`): строка `users` и всё, что к ней привязано каскадом, — сессии на всех устройствах, синк
(лайки, плейлисты, настройки, картинки профиля), история, друзья, ЛС, токены сервисов, подписки и места, приглашения, ключ API.
Заказы оплаты и строки баланса остаются для учёта без владельца (`user_id` → `NULL`); обращения в поддержку остаются в боте
без привязки к аккаунту; `deep_chat` не трогаем — бот по нему выгонит человека из закрытой группы.

Вход через Telegram — тот же запрос `device`, что `POST /auth/telegram/start` с `purpose: login`: бот показывает имя
браузера и «Разрешить» (активна через 3 с), разрешает тот, у кого Telegram привязан к аккаунту. Токена в теле ответов нет —
только cookie.

### Сайт: поддержка (`/api/web/support/*`, `/api/support/files/*`; сервер — 2026-12-07, WEB_ACCOUNT Э6, `server/sonar/support_store.py`, `api/web_support.py`)

Одно хранилище обращений, два входа: бот (`bot/support.py`) и кабинет. Человек видит на сайте и свои обращения из бота
(по `user_id`, а если Telegram привязан — и по его `tg_id`); ответ владельца из темы в группе поддержки уходит в Telegram
(если `tg_id` есть) и всегда попадает на сайт. Сессия — cookie `sonar_web`; небезопасные методы — только с `Origin` сайта
(иначе `403 bad_origin`). Ошибки — `{"error": {"code", "message"}}`.

| Запрос | Тело | Ответ |
|---|---|---|
| `POST /web/support/uploads` | `multipart/form-data`, одно поле `file` — **один** файл за запрос (Cloudflare режет тело на 100 МБ) | `201 {id, name, size, mime}`. Только картинки и видео: расширение из `jpg jpeg png webp gif heic mp4 mov webm m4v` и заявленный тип `image/*` / `video/*` того же рода (пустой или `application/octet-stream` — тип берётся по расширению: Windows шлёт `.heic` без типа), иначе `415 bad_file_type`. Больше 100 МБ (`MAX_FILE_BYTES`) — `413 file_too_big` (тело читается кусками и обрывается на пределе); папка вложений полна (`SONAR_SUPPORT_FILES_MAX_GB`, по умолчанию 10 ГБ) — `507 storage_full`; нет файла или он пуст — `400 bad_request`. Файл лежит как `data_dir/support_files/<id>.<расширение>`; не прикреплённый за сутки — удаляется |
| `GET /web/support/tickets?before=&limit=` | — | `200 {items, next_before}` — свои обращения, новые первыми. Элемент: `{id, kind: "support" \| "bug" \| "idea", topic: "error" \| "payment" \| "account" \| "question" \| null, platform: "windows" \| "ios" \| "android" \| "web", status: "waiting" \| "answered" \| "closed", source: "bot" \| "web", created_at, updated_at, last_message_id, preview}`. `status`: `closed` — закрыто; `answered` — последнее сообщение от владельца; иначе `waiting`. `updated_at` — время последнего сообщения, `preview` — начало первого текста человека (до 120 знаков). Курсор и `limit` — как у `GET /web/purchases` (`"<created_at>:<id>"`, 1–50, по умолчанию 20) |
| `GET /web/support/tickets/{id}` | query: `before?` | `200` — элемент списка + `log_code`, `closed_at`, `next_before` (курсор или `null`), `messages: [{id, author: "user" \| "admin", text, created_at, files: [{id, name, size, mime}], file_kind}]`. `file_kind` (`photo`, `video`, `document`…) — владелец ответил файлом в Telegram: на сайт он не скачивается, показываем текст и «вложение в Telegram». Первая страница отдаёт последние 500 сообщений, каждая страница отсортирована от ранних к поздним. Для более ранних передай полученный `next_before`. `last_message_id` в сводке различает сообщения одной миллисекунды. Чужое или нет такого — `404 not_found` |
| `POST /web/support/tickets` | `{kind: "support" \| "bug" \| "idea", topic?, platform, text, log_code?, files?: [id, ≤ 5]}` | `201 {id}`. `topic` обязателен только у `support`. `text` — 1–4000 знаков после обрезки пробелов. У `idea` только текст: `files` и `log_code` — `422 idea_text_only`. `files` — только свои неприкреплённые живые загрузки, иначе `422 files_invalid`. `log_code` (в любом написании — `sn 7k4qx`) — известный, не старше 30 дней и отправленный из приложения этим же аккаунтом (журнал без входа сюда не прикрепить), иначе `422 log_code_unknown`. Другие ошибки полей — `422 bad_kind` / `bad_topic` / `bad_platform` / `bad_text`. Блок обращений по Telegram ID аккаунта и по Telegram ID из прошлых обращений аккаунта (отвязка не снимает блок) — `403 support_blocked`. `tg_id` обращения — привязанный Telegram аккаунта или `NULL`. Обращение уходит темой в группу поддержки в фоне, ответ не ждёт Telegram; тема не создалась — карточка с `#id` в общий чат группы, к следующему сообщению тема пробуется снова |
| `POST /web/support/tickets/{id}/messages` | `{text, files?}` | `201 {ok: true}`. Закрытое — `409 ticket_closed`. Остальные проверки — как выше |
| `GET /web/support/files/{id}` | — | Своя загрузка файлом (автору, по сессии). Чужая, истёкшая, стёртая — `404` |
| `GET /support/files/{token}` | — | **Без сессии** — ссылка для владельца в теме (файлы больше 50 МБ в Telegram не уходят, вместо них строка со ссылкой на 30 дней). `Content-Type` — из белого списка по расширению, `Content-Disposition: attachment`, `X-Content-Type-Options: nosniff`. Нет токена или срок вышел — `404`. Токен (`secrets.token_urlsafe(24)`) — секрет, `id` файла по этому пути не годится |

Лимиты на аккаунт в час: 10 обращений, 60 сообщений, 30 загрузок — дальше `429 too_many`. Вложения живут 30 дней
(`expires_at`), чистка ленивая, раз в час при загрузке. Удаление аккаунта стирает его вложения с диска и из базы.

### Стартовые артисты (1.2.0)

Сессия аккаунта, префикс `/api`. Все четыре метода возвращают авторитетное состояние
`{status, pendingService, artists: [{ref, name, source}]}`. Источники: `sc|ym|sp|yt`, настоящие ссылки на артистов
`sca:…|yma:…|spa:…|yta:…`; не ссылки на треки. Только новая регистрация получает `pending`.
Для существующего аккаунта без записи ответ `legacy`: показ не нужен, запросы клиента не создают запись.

| Метод | Путь | Поведение |
|---|---|---|
| GET | `/onboarding/artists` | `pendingService: null` — ждём первого успешного входа, иначе показываем выбор этого сервиса в активном приложении. |
| PUT | `/onboarding/artists/service` | `{source, connected: true/false, expectedGeneration}`. Отправлять только после завершённого входа/отключения (также из настроек), не во время фонового опроса или отмены. Если два сервиса подключены, первым считается первый подтверждённый сервером. При отключении актуален следующий из оставшихся. |
| PUT | `/onboarding/artists` | `{artists: [{ref,name,source}], connectionGeneration}` с 1–2 различными артистами текущего сервиса; пустой список — явный пропуск, в том числе до первого входа. На `409 starter_service_changed` перечитать состояние, не переносить старый черновик. |
| DELETE | `/onboarding/artists/{source}?ref=…` | Убирает один стартовый выбор в настройках вкуса. Статус не сбрасывается, обычные лайки и настройки «Чаще» не меняются. |

Ответ также содержит `serviceGenerations` (ревизия каждого источника; отсутствующий ключ равен 0) и `connectionGeneration` (ревизия текущего `pendingService`, иначе null). Клиент фиксирует ревизию **при начале** входа или отключения, отправляет её после успеха; при явном переподключении того же сервиса его ревизия меняется. Непустой выбор отправляет ревизию, при которой открыта форма. Пропуск передаёт только `{artists:[]}`. После 409 перечитать состояние и отбросить устаревшие событие или форму, не повторять старое событие с новой ревизией.

Финальный статус `selected` либо `skipped` записывается один раз на аккаунт: при повторном подтверждении или гонке двух устройств
возвращается уже сохранённое состояние. После удаления всех артистов остаётся `selected` с пустым списком. Не посылать ни учётные
данные сервисов, ни историю поиска/прослушиваний. После потери сети перечитать GET и продолжать только для текущего аккаунта.

## 2. Сервисы

### Внешние каталоги (только метаданные)

Все три маршрута требуют обычную сессию приложения Sonar (`Authorization: Bearer …`), не принимают ключ интеграции или cookie сайта. Сервер не входит в аккаунт музыкального сервиса от лица пользователя и не сохраняет коллекцию или поисковый запрос. Авторизация Sonar не даёт прав прослушивания. Успешные ответы: `Cache-Control: no-store`.

| Метод | Путь | Контракт |
|---|---|---|
| GET | `/catalog/capabilities` | `{providers: {apple, deezer, vk}}`; у каждого `external_link, playlist_import, search, login, playback` и `reason` (строка или null). Это возможности, разрешённые конфигурацией сервера, **не** проверка доступности сети, прав на конкретный объект или статуса входа. |
| POST | `/catalog/import` | `{url}` → `{provider,source,album,title,owner,cover_url,total,complete,tracks}`. Источник — проверенная публичная HTTPS-ссылка на коллекцию. Ссылка Apple на отдельную песню (`?i=…`) не разворачивается в целый альбом. |
| POST | `/catalog/search` | `{provider,query,storefront?,limit?}` → `{provider,tracks}`; 1–200 символов, код витрины по умолчанию `us`, 1–25 результатов. Серверный контракт; отдельного поиска Apple Music в клиентском интерфейсе пока нет. |
| POST | `/catalog/itunes` | `{query,kind,storefront?}` → `{items}` (до 25). Вместо `query` можно передать числовой строковый `id` → `{item}`. Виды `track`, `album`, `artist`, витрина по умолчанию `us`. У исполнителя `albums`, у альбома `tracks,total,complete`. |
| POST | `/catalog/deezer` | `{query,kind}` → `{items}`, либо `{id,kind}` → `{item}`. Виды `track`, `album`, `artist`, `playlist`. До 25 результатов поиска. Доступ зависит от настройки одобренного каталога. |

Строка `tracks`: `{id,title,artist,duration_ms,cover_url,url}`; ссылки на обложку/страницу необязательны, аудио и preview URL не передаются. Порядок и повторы сохраняются. `complete:false` означает **неполный** результат, даже если длина списка совпала с указанным `total`. Не переписывать существующий список частичным, не показывать его как полный; сравнивать идентичность коллекции по провайдеру, витрине, типу и ID, а не по тексту ссылки.

Apple: iTunes Search API возвращает метаданные песен, альбомов и артистов. Публичный альбом можно разобрать через iTunes без токена Apple Music, отдельную песню передать как `/song/-/<id>`. Ответ не содержит превью и ссылок на звук. Доступ к плейлистам Apple Music по ссылке по-прежнему требует настроенного официального каталога и разрешения на этот сценарий. Клиент подбирает аудио через подключённые источники Sonar. Deezer открывает проверенные ссылки. Одобренная установка также читает его метаданные и импортирует публичные списки через `POST /catalog/import`. VK открывает проверенные внешние ссылки. Для VK отдельно доступен локальный импорт предоставленного пользователем JSON; сервер этот файл не получает.

Ошибки: `400 invalid_link/invalid_query`, `401 auth_required` (войти в **Sonar**), `403 account_banned`, `502 invalid_response`, `503 catalog_unavailable` (дополнительное безопасное `error.reason`, в т.ч. `catalog_not_configured`, `provider_approval_required`, `provider_rate_limit`, `vk_official_catalog_access_unverified`), `429 too_many` с `Retry-After`. Возврат 401 от самого музыкального провайдера **не** завершает Sonar-сессию. Из одного процесса: не более 10 внешних каталожных операций в минуту на аккаунт и 60 в сумме (из них к iTunes не более 20: предел Apple), одновременно одна на аккаунт и три в сумме; к ним прибавляются обычные лимиты API. Успешный импорт не выдаёт подписок.


### Префиксы ref

Реестр сервисов — одна таблица на всех клиентах: Windows `windows/src-tauri/src/providers/registry.rs` и
`windows/src/lib/services.ts`, iOS `ios/Sonar/Core/Models/ServiceRegistry.swift`. Порядок строк — порядок показа
везде. У сервиса два имени: короткий **id** (корень префиксов ref, `src` поиска) и длинный **key** (Keychain/keyring,
`service_accounts.service`, `general.platform`, поля `services` у `GET /me`). Где сервис приходит параметром
(`{svc}` в путях ниже), принимаются оба: `sc` и `soundcloud` — одно и то же.

| id | key | Название | трек | альбом | артист | плейлист | работает |
|---|---|---|---|---|---|---|---|
| `sc` | `soundcloud` | SoundCloud | `sc:<id>` | `scalb:<id>` | `sca:<id>` | `scpl:<id>` | да |
| `ym` | `yandex` | Яндекс Музыка | `ym:<id>` | `ymalb:<id>` | `yma:<id>` | `ympl:<uid>:<kind>` | да |
| `yt` | `youtube` | YouTube Music | `yt:<videoId>` | `ytalb:<browseId>` | `yta:<channelId>` | `ytpl:<playlistId>` | да |
| `vk` | `vk` | VK Музыка | `vk:<owner>_<id>` | `vkalb:<owner>_<id>[_<key>]` | `vka:<id>` | `vkpl:<owner>_<id>[_<key>]` | **нет — убран 2026-11-25** |
| `sp` | `spotify` | Spotify | `sp:<id>` | `spalb:<id>` | `spa:<id>` | `sppl:<id>` | да (медиатека; поток — ПК с Premium) |
| `local` | `local` | Локальные файлы | `local:<sha1 пути>` | — | — | — | да (только ПК, §3а) |

Сервисы с «нет» пока только описаны: интерфейс их не показывает, сервер и клиенты отвечают
«`<Название>`: пока не поддерживается». Что каждый сервис умеет (`caps`) — в `GET /services`.

Особые ref: `scpl:likes`, `ympl:likes`, `ytpl:likes`, `vkpl:likes` и `sppl:likes` — лайки аккаунта сервиса как плейлист (YouTube
Music — «Понравившаяся музыка», до 2000 треков, обычный плейлист YouTube — до 1000; VK — «Моя музыка»; Spotify — «Любимые треки», `me/tracks`);
`ympl:<uid>:<kind>` — плейлист пользователя Яндекса; `scpl:<id>` — плейлист SoundCloud. Формат ref не меняется.

**VK убран 2026-11-25** (решение владельца): префиксы остаются, чтобы старые ref разбирались и синкались; играть `vk:` —
ошибка «недоступен», дальше резерв из другого сервиса (§ «Резерв»). Ключей `vk-keys.json` больше нет, ниже — как было.
VK (2026-11-18): `<owner>` бывает отрицательным (`vk:-2001234567_456239017`), `<key>` — `access_key` VK (буквы и
цифры), без него чужой альбом или плейлист не открыть. У трека `access_key` в ref не входит: клиент запоминает
его **на диске** — `vk-keys.json` (Windows — папка данных рядом с `sonar.db`, iOS — `Application Support/Sonar/`;
`[[ref, key], …]` от давних к свежим, до 20 000, лишние — самые давние), и трек из Любимых, плейлиста, очереди или
волны после перезапуска спрашивает `audio.getById` с ключом. Ссылка на поток из ответа VK живёт в памяти 4 минуты
(Windows `Core::vk_seen`, iOS `MusicCore.vkSeen`), потом — снова `audio.getById`. Добавленный к себе чужой
плейлист ведёт на оригинал (`original`).

Разбор ref (одинаково в Rust, TS и Swift):

```
prefix = текст до ПЕРВОГО ':'   (нет ':' или пустой префикс → не сервис)
сервис, вид = единственная пара (сервис, вид), у которой префикс == prefix   (точное равенство, не «начинается с»)
иначе → не сервис
```

| ref | сервис | вид |
|---|---|---|
| `sc:123` | sc | трек |
| `scalb:9` | sc | альбом |
| `sca:7` | sc | артист |
| `scpl:likes` | sc | плейлист |
| `ympl:42:1003` | ym | плейлист |
| `ymalb:5` | ym | альбом |
| `yma:1` | ym | артист |
| `yt:abc` | yt | трек |
| `ytpl:likes` | yt | плейлист |
| `ytalb:MPREb_x` | yt | альбом |
| `local:abc` | local | трек |
| `pl_x` | — | — |
| `similar:sc:1` | — | — |
| `sc` | — | — |
| (пустая строка) | — | — |
| `:1` | — | — |

Все префиксы в таблице разные (это проверяют тесты на каждом клиенте).

Не сервисы: `pl_…`, `similar:<ref>`.

### Пути

`{svc}` — короткий id или key сервиса (`sc` / `soundcloud`). Ответ подключения — `{connected, name, avatar_url, premium}`:
`premium` — `true`/`false`, если сервис сообщает о подписке (Яндекс: Плюс, `plus.hasPlus`), иначе `null` (SoundCloud — всегда `null`).

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/services` | все сервисы реестра с состоянием → `[ServiceEntry]` (ПК: команда `services_list`) |
| PUT | `/services/{svc}/key` | `{fields: {…}}` → `{connected, name, avatar_url, premium}` — «Вставить ключ» (ПК: `connect_service_key {service, fields}`) |
| PUT | `/services/soundcloud` | `{client_id, oauth_token}` → `{connected, name, avatar_url, premium}` (по-прежнему работает) |
| PUT | `/services/yandex` | `{token}` → `{connected, name, avatar_url, premium}` (по-прежнему работает) |
| GET | `/services/yandex/oauth-url` | → `{url}` (для входа в один клик) |
| PUT | `/services/vk/key` | `{fields: {token: "vk1.a.…"}}` → как выше; ключ — токен Kate Mobile (ПК: `connect_service_key {service: "vk", fields}`) |
| GET | `/services/credentials` | → `{soundcloud: {client_id, oauth_token?}, yandex: {token}, youtube: {cookie}, spotify: {sp_dc}}` — входы пользователя для **его** устройств (синк аккаунтов, решение 2026-11-19, сделано 2026-11-26): клиент кладёт их в keyring / Keychain и играет сам. Только по сессии устройства; убранные (`vk`) и незнакомые сервисы не отдаются; значения не попадают ни в журнал, ни в ошибки |
| PUT | `/services/credentials` | `{сервис: {поля…, name?} \| null}` → `204` — залить свои входы (`null` — отключить). Сервисы, которых нет в теле, не трогаются; всё тело проверяется до записи (лишнее поле, нет обязательного, значение > 16 КБ — `400`, ничего не записано). `name` — имя аккаунта в сервисе, его видят «Сервисы» других устройств |
| DELETE | `/services/{svc}` | → `204` |
| GET | `/services/{svc}/playlists` | фантомные плейлисты → `[ServicePlaylist]` |
| GET | `/services/{svc}/playlists/{id}/tracks` | → `[Track]` |
| POST | `/services/{svc}/playlists/{id}/import` | `{name?}` → `Playlist` (новый плейлист Sonar) |

**Как клиенты обмениваются входами** (ПК `cred_sync.rs`, iPhone `Core/Account/CredentialSync.swift`, Android
`core/account/CredentialSync.kt` — **правила менять во всех местах**): после входа в аккаунт и на каждом синке — `GET`, трёхстороннее слияние, при надобности `PUT`. Рядом
с сессией лежит база — хэш полей каждого сервиса на сервере после прошлого обмена (стирается при входе и выходе).
Поменялось своё — едет на сервер; поменялся сервер — входим здесь; пропало на одной стороне, а другая с базы не
менялась — отключаем и там. Первый обмен (базы нет): своё побеждает, остальное берётся с сервера. Сервис не
принял ключ с сервера — тот же ключ до перезапуска не пробуем; если свой рабочий есть, следующий обмен заливает его на
сервер, если своего нет — база не двигается и чужой протухший ключ с сервера не удаляется. Проверить ключ не вышло
(нет сети, 429, 5xx) или ключ подошёл, но не записался в хранилище устройства — база прежняя, следующий обмен пробует тот же ключ снова и ничего не заливает. Запись о входе
в хранилище есть, но при запуске не прочиталась — это не «отключили здесь»: с сервера вход не убираем, база прежняя. Сервер не
смог расшифровать сохранённое (сменили `SONAR_FERNET_KEY`) — `GET` отвечает 500 `credentials_unreadable`, а не «сервиса
нет»: иначе клиенты отключили бы сервис у себя на всех устройствах. Подключилось или отключилось — ПК шлёт событие `services-changed`, iPhone —
`Notification.Name.servicesChanged`, «Сервисы» и «Медиатека» перечитывают состояние.

Поля `PUT /services/{svc}/key` (незнакомые имена полей пропускаются):

| Сервис | Поля |
|---|---|
| `sc` / `soundcloud` | `client_id` — обязательно (32 символа); `oauth_token` — необязательно, `OAuth ` в начале срезается |
| `ym` / `yandex` | `token` — обязательно |
| `yt` / `youtube` | `cookie` — заголовок Cookie с `music.youtube.com` целиком (`SID=…; SAPISID=…; …`); нужен `SAPISID` (или `__Secure-3PAPISID`), иначе «В cookie нет SAPISID — войди на music.youtube.com и скопируй cookie заново» |
| `sp` / `spotify` | `sp_dc` — обязательно: значение cookie `sp_dc` с open.spotify.com; `sp_dc=`, кавычки и соседние cookie (`a=1; sp_dc=…; b=2`) срезаются |

Ключ проверяется запросом аккаунта к сервису и сохраняется только в Keychain / keyring. Неизвестный сервис —
«Неизвестный сервис: `<svc>`», ещё не работающий — «`<Название>`: пока не поддерживается». Значения полей не
попадают ни в текст ошибки, ни в лог.

**YouTube Music** (клиенты сами, до сервера; своя реализация InnerTube — rustypipe не берём, GPL-3.0):
каталог, поиск, лайки и плейлисты — клиент `WEB_REMIX` (с cookie запросы подписываются `SAPISIDHASH`), поток —
гостевой клиент `VISIONOS` с `visitorData` (cookie не нужен, прямые ссылки без `signatureCipher`). `premium` —
YouTube Premium по `has_unlimited_entitlement` из ответа аккаунта (не сказано — `null`). Вход: ПК — `login_service {service: "youtube"}` (окно Google внутри
Sonar, после возврата на `music.youtube.com` забираются cookie `youtube.com`, нужен `SAPISID`), iPhone —
`YouTubeLoginSheet` так же; не пустил Google — вставка cookie (`cookie` выше). Ссылки `googlevideo.com` без
диапазона отдаются медленно (~35 КБ/с), поэтому ПК качает их кусками по 8 МБ с `Range: bytes=a-b` и склеивает
в один ответ локального аудио-сервера (`gvideo.rs`); iPhone играет ссылку AVPlayer'ом напрямую (он сам
запрашивает диапазоны), при ошибке — ещё раз с новым `visitorData`. Проверка с текущего IP —
`server/tools/check_yt.py`.

`ServiceEntry` — строка реестра плюс состояние; ключи именно такие (snake_case), все шесть сервисов в порядке реестра:

```json
[
  {"id": "sc", "key": "soundcloud", "name": "SoundCloud", "color": "#FF5500", "icon": "SoundCloud.svg", "icon_mono": "soundcloud-mono.svg",
   "prefixes": {"track": "sc", "album": "scalb", "artist": "sca", "playlist": "scpl"},
   "caps": {"search": true, "stream": true, "library": true, "playlists": true, "similar": true, "login": true, "key": true},
   "implemented": true, "connected": true, "account_name": "dj-anna", "avatar_url": "https://i1.sndcdn.com/…", "premium": null},
  {"id": "ym", "key": "yandex", "name": "Яндекс Музыка", "color": "#FFBC0D", "icon": "Yandex-Music.svg", "icon_mono": "yandex-music-mono.svg",
   "prefixes": {"track": "ym", "album": "ymalb", "artist": "yma", "playlist": "ympl"},
   "caps": {"search": true, "stream": true, "library": true, "playlists": true, "similar": true, "login": true, "key": true},
   "implemented": true, "connected": true, "account_name": "Анна", "avatar_url": null, "premium": true},
  {"id": "yt", "key": "youtube", "name": "YouTube Music", "color": "#FF0033", "icon": "youtube-music.svg", "icon_mono": "youtube-music-mono.svg",
   "prefixes": {"track": "yt", "album": "ytalb", "artist": "yta", "playlist": "ytpl"},
   "caps": {"search": true, "stream": true, "library": true, "playlists": true, "similar": true, "login": true, "key": true},
   "implemented": true, "connected": false, "account_name": null, "avatar_url": null, "premium": null},
  {"id": "vk", "…": "…"}, {"id": "sp", "…": "…"},
  {"id": "local", "key": "local", "name": "Локальные файлы", "color": "#8E8E93", "icon": null, "icon_mono": null,
   "prefixes": {"track": "local", "album": null, "artist": null, "playlist": null},
   "caps": {"search": false, "stream": true, "library": true, "playlists": false, "similar": false, "login": false, "key": false},
   "implemented": false, "connected": false, "account_name": null, "avatar_url": null, "premium": null}
]
```

`icon` / `icon_mono` — файлы знаков в `brand/icon/`; у неработающих сервисов `connected: false`, остальное `null`.

### Spotify

Строка реестра: `caps` — `search`, `library`, `playlists`, `login`, `key` — `true`; `stream: false`, `similar: false`
(рекомендаций Spotify не берём, «Моя волна» и «Похожие» его не трогают). `premium` — `product == "premium"` из `/me`.

- **Ключ** — cookie `sp_dc` веб-плеера. ПК: «Войти» (`login_service {service: "spotify"}` — окно accounts.spotify.com,
  cookie забирается сама) или «Вставить ключ» (`connect_service_key {service: "spotify", fields: {sp_dc}}`). iPhone —
  то же в «Сервисах» (окно WKWebView или поле). Хранится в keyring / Keychain под key `spotify` как `{"sp_dc": "…"}`;
  в ошибки, лог, журнал сбоев и всплывашки не попадает.
- **Токен** — `GET https://open.spotify.com/api/token?reason=init&productType=web-player&totp=<код>&totpServer=<код>&totpVer=<v>`
  с cookie `sp_dc`. Код — TOTP (RFC 6238: HMAC-SHA1, 6 цифр, шаг 30 с) от ключа = десятичная запись байтов
  `cipher[i] ^ ((i % 33) + 9)` подряд. Шифр и версия до сервера вшиты в клиент (ПК `providers/spotify.rs`
  `default_totp`, iPhone `Spotify.TotpSecret.default`), потом — с сервера: `GET /config` → `spotify_totp: {ver, cipher}`.
  Ответ `400` или тело с `totp` → «Spotify: ключ веб-плеера устарел — нужно обновление Sonar»; `isAnonymous: true`
  или без `accessToken` → «Spotify: ключ sp_dc не подошёл — войди заново». Токен общий на все запросы, живёт до
  `accessTokenExpirationTimestampMs` минус минута; `401` — один повтор со свежим токеном.
- **Метаданные** — внутренний GraphQL веб-плеера («Pathfinder», с 2026-11-24): `POST
  https://api-partner.spotify.com/pathfinder/v2/query` с `Bearer`, `App-Platform: WebPlayer` и телом
  `{variables, operationName, extensions: {persistedQuery: {version: 1, sha256Hash}}}`. Открытый Web API
  (`api.spotify.com/v1`) с декабря 2025 отвечает на токен веб-плеера `429` на любой запрос — им не пользуемся.
  Операции: `profileAttributes` + `accountAttributes` (аккаунт, `product == "PREMIUM"`), `searchTracks`,
  `searchDesktop` (исполнители, альбомы, плейлисты), `fetchLibraryTracks` («Любимые»), `libraryV3` (плейлисты,
  фильтр `Playlists`, папки раскрыты), `fetchPlaylist`, `queryArtistOverview` (+ популярные),
  `queryArtistDiscographyAll` (сборники мимо), `getAlbum` (с `offset` — следующие треки). Страницы — по `offset`
  до `totalCount`, по 50. Хэши вшиты (ПК `providers/spotify_gql.rs`, iPhone `SpotifyGQL.swift`); устаревший
  сервер отвергает `412 "Invalid query hash"` — клиент скачивает open.spotify.com, основной скрипт
  `web-player.*.js` и куски `xpui-routes-search` / `xpui-routes-artist` (по карте webpack в основном скрипте),
  вынимает пары `"имя","query","sha256"` и повторяет запрос (не чаще раза в 10 минут). Ответы — `fixtures/spotify/`
  (публичные сняты вживую анонимным токеном, ответы аккаунта — по коду веб-плеера). Локальные файлы, эпизоды и
  «не найдено» пропускаются.
- **Поток.** ПК с Premium — librespot за cargo-фичей `spotify-playback` (по умолчанию выключена: librespot-core 0.8
  тянет зависимости, которые надо проверить на windows-latest): провайдер отдаёт `Source::File` с меткой
  `librespot:<id>`, локальный аудио-сервер её не проксирует, а скачивает трек librespot'ом (Ogg Vorbis) и отдаёт
  из памяти как `audio/ogg` с Range (`spotify_play.rs`, `stream.rs`). Без фичи, без Premium и
  всегда на iPhone `stream` отвечает «Spotify: нужен резервный сервис» — Spotify остаётся источником медиатеки и
  ссылок, трек сыграет резервный сервис (резерв — NEXT_PROMPT, этап 4). Сервер, когда появится, Spotify тоже не
  проксирует.

## 3. Каталог и поток

| Метод | Путь | Ответ |
|---|---|---|
| GET | `/search?q=&src=all\|sc\|ym\|vk&kind=track\|album\|artist\|playlist&limit=30` | `{tracks:[], albums:[], artists:[], playlists:[]}`; `src` — короткий id работающего сервиса (§2 «Префиксы ref») |
| GET | `/tracks/{ref}` | `Track` |
| GET | `/tracks/{ref}/stream?quality=low\|medium\|high\|max` | `StreamInfo` — **клиенты не используют** (2026-11-19: поток берёт устройство само, через аккаунт пользователя); оставлен для селфбота / отладки |
| GET | `/tracks/{ref}/related` | `[Track]` |
| GET | `/albums/{ref}` · `/artists/{ref}` | альбом с треками · артист с топом |
| GET | `/home` | `{greeting, blocks: [Block]}` |
| POST | `/wave/start` | — → `{session_id, tracks: [Track]}` (своя волна, SPEC §3.7) |
| POST | `/wave/{session_id}/feedback` | `{event: "started"\|"finished"\|"skip"\|"like"\|"dislike", ref, played_ms}` → `{tracks: [Track]}` (догрузка, если пора) |

```json
// Track
{"ref": "sc:2296053116", "title": "море стало моим домом.", "artist": "одиссея",
 "artists": [{"ref": "sca:123", "name": "одиссея", "avatar_url": "..."}],
 "album": null, "duration_ms": 123000,
 "cover_url": "https://i1.sndcdn.com/artworks-...-t500x500.png",
 "url": "https://soundcloud.com/odisseya/more", "explicit": false, "available": true}
// необязательное "loudness": -8.1 — громкость EBU R128, LUFS (Яндекс `r128.i`), для нормализации; у SC нет


// StreamInfo
{"url": "https://cf-hls-media.sndcdn.com/...", "protocol": "hls", "codec": "aac",
 "bitrate": 160, "expires_at": 1794340594779, "gain_db": null}

// Album — префикс альбома сервиса (§2 «Префиксы ref»): scalb:<id плейлиста-альбома SC> | ymalb:<id>
{"ref": "ymalb:9", "title": "Come Over When You're Sober", "artist": "Lil Peep",
 "artists": [{"ref": "yma:7", "name": "Lil Peep", "avatar_url": null}],
 "cover_url": "https://avatars.yandex.net/.../400x400", "year": 2017, "track_count": 7,
 "url": "https://music.yandex.ru/album/9", "kind": null}
// kind — тип релиза: "album" | "single" | "ep" | "compilation"; null — сервис не сообщает (сейчас знает только Spotify)

// Artist — префикс артиста сервиса (§2 «Префиксы ref»): sca:<id пользователя SC> | yma:<id>
{"ref": "sca:5", "name": "extra", "avatar_url": "...", "followers": 9400, "url": "https://soundcloud.com/extra"}

// ServicePlaylist — префикс плейлиста сервиса (§2 «Префиксы ref»): scpl:<id> | ympl:<uid>:<kind>; лайки сервиса — scpl:likes, ympl:likes
{"ref": "ympl:42:1003", "title": "2016", "owner": "Folzy", "cover_url": "...", "track_count": 121}
```

Страницы: `/artists/{ref}` → `{artist: Artist, top: [Track], albums: [Album]}`,
`/albums/{ref}` → `{album: Album, tracks: [Track]}`,
`/services/{svc}/playlists/{id}/tracks` → `{playlist: ServicePlaylist, tracks: [Track]}`.

## 3а. Локальные файлы (только ПК, без сервера)

Папки из настройки `storage.music_folders` (Система → Хранилище → «Папки с музыкой», в синк не идёт)
сканирует клиент: lofty читает теги и обложку (mp3, flac, m4a, ogg, opus, wav), `notify` следит за
папками (пауза 2 с). Трек — обычный `Track` с ref `local:<sha1 пути>`, `album.ref` пустой (страницы
альбома нет), `available: false` — файла сейчас нет на диске. Сервер такие ref только хранит в лайках
и плейлистах (как любой ref), поток и метаданные — на устройстве. У сервиса нет входа и ключа; `caps`:
`stream`, `library`; нет `search` сервиса (свой локальный поиск ниже), `similar`, `playlists`.

Команды Tauri (`src-tauri/src/local/commands.rs`):

| Команда | Аргументы | Ответ |
|---|---|---|
| `local_pick_folder` | `{title}` | путь выбранной папки или `null` (системный диалог, tauri-plugin-dialog) |
| `local_rescan` | — | `{total, added, updated, removed, missing, truncated}` — скан всех папок сейчас; `missing` — строк, чьих файлов нет на диске, `truncated` — файлов больше 50 000, обход остановлен |
| `local_tracks` | — | `[Track]` — все файлы, по исполнителю и названию |
| `local_search` | `{query, limit?}` | `[Track]` — все слова запроса в названии/исполнителе/альбоме, без учёта регистра; `limit` ≤ 100 |

Событие `local-files-changed` — после каждого скана (ручного, по слежению, после того как папка из
списка появилась или пропала — опрос раз в 30 с); данные — тот же итог `{total, added, updated, removed,
missing, truncated}`.

Локальный аудио-сервер (`stream.rs`, `127.0.0.1`): `GET /file?ref=local:<sha1>&k=<ключ>` отдаёт файл с
поддержкой `Range` (206) — **только** ref из индекса `local_files`, путь в запросе не принимается. `k` —
случайный ключ сессии (новый при каждом запуске), его кладёт в адрес `stream_url`; без него — 403. CORS у
файлов и обложек `local-*` — не `*`, а только окну Sonar (`http(s)://tauri.localhost`, `tauri://localhost`,
в отладке `http://localhost:5173`): чужая страница в браузере не прочитает музыку с диска. В SMTC обложка
локального файла уходит путём `file://…` из кэша обложек.
Обложки — своя схема окна `sonarcover`: `http://sonarcover.localhost/local-<sha1>.<ext>` на Windows,
`sonarcover://localhost/…` на macOS; отдаются только имена `local-<40 hex>.<jpg|png|gif|bmp|tiff>` из кэша
обложек (тот же файл отдаёт и `/cover?u=<адрес sonarcover>` — для фона и темы под обложку). Плашка качества в плеере — `FLAC · файл`, `MP3 · файл` и т. п.

## 4. Медиатека

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/library/likes?kind=track\|album\|artist` | `{rev, items: [{item: Track\|Album\|Artist, added_at}]}` |
| PUT | `/library/likes/{ref}` | → `{rev}` (вид — по разбору ref из §2 «Префиксы ref»: трек, альбом или артист работающего сервиса, например `sc:`/`ym:` трек, `scalb:`/`ymalb:` альбом, `sca:`/`yma:` артист; плейлист сервиса — не лайк) |
| DELETE | `/library/likes/{ref}` | → `{rev}` |
| PUT | `/library/track-prefs/{ref}` | `{speed?: 0.5…2.0, lyrics_offset_ms?, sound?: TrackSound \| null}` → `{rev}` («Запомнить»; `TrackSound` — `{rate 0.5…2, pitch −12…12, linked, reverb 0…1, eq: number[12] \| null, space?: 0…16}`, «Для этого трека», 2026-11-22; `space` — пространство 1D–16D, нет поля — 0, 2026-11-25) |
| DELETE | `/library/track-prefs` | сбросить все → `{rev}` |
| GET | `/playlists` | `[Playlist]` (без треков) |
| POST | `/playlists` | `{name, tracks?: [ref]}` → `Playlist` |
| GET | `/playlists/{id}` | `Playlist` с `tracks` |
| PATCH | `/playlists/{id}` | `{name?, hidden?, cover?}` → `Playlist` |
| DELETE | `/playlists/{id}` | → `{rev}` |
| POST | `/playlists/{id}/tracks` | `{refs: [ref], position: "start"\|"end"\|int}` → `{rev}` |
| DELETE | `/playlists/{id}/tracks` | `{item_ids: [id]}` → `{rev}` |
| PUT | `/playlists/{id}/order` | `{item_ids: [id]}` (полный порядок) → `{rev}` |
| POST | `/playlists/{id}/collaborators` | `{username}` → `Playlist` — пригласить друга в совместный плейлист (§4 «Совместные плейлисты») |
| DELETE | `/playlists/{id}/collaborators/{username}` | → `Playlist` — убрать участника (владелец) или выйти самому (участник) |

```json
// Playlist (в списке tracks = null; covers — до 4 обложек первых треков для коллажа)
{"id": "pl_01JD3...", "name": "Микс", "hidden": false, "source_ref": "scpl:77",
 "created_at": 1794340594779, "updated_at": 1794340594779, "track_count": 2, "duration_ms": 312000,
 "covers": ["https://..."], "tracks": [{"item_id": "pi_01JD3...", "added_at": 1794340594779, "ref": "sc:1", "...": "поля Track"}]}
```

### Совместные плейлисты (сервер и клиенты — 2026-11-30, `server/sonar/collab.py`, `api/playlists.py`)

Плейлист Sonar, в который пишут 2+ человек. Владелец (`owner`) — тот, кто создал; участники (`collaborators`) — друзья,
которых он позвал (без подтверждения с их стороны: позвать можно только друга). Участник видит плейлист у себя в
медиатеке, добавляет, убирает и переставляет треки; переименовать, скрыть, удалить плейлист и звать — только владелец.

- `POST /playlists/{id}/collaborators {username}` — только владелец; `403 not_owner`, `403 not_friends`, `404` — нет
  плейлиста (у владельца на сервере — клиенты перед этим синкаются) или пользователя, `409 already` — уже участник,
  `409 too_many` — участников больше 20, `409 conflict` — строка с таким id уже есть у другого пользователя (id плейлистов
  видны в профиле и во вложениях ЛС — «стать владельцем» чужого плейлиста по id нельзя).
- `DELETE /playlists/{id}/collaborators/{username}` — владелец убирает кого угодно, участник — только себя (`400 owner` —
  владелец выйти не может); треки, которые он добавил, остаются (`added_by` не меняется). Удаление плейлиста участником
  (`playlist: null` в синке) — тоже выход. Блокировка одного другим выводит участника из общих плейлистов.
- Ответ — `{id, name, hidden, source_ref, created_at, updated_at, owner, collaborators}` (без треков и обложек: клиенты
  берут их из синка).
- Состав (`owner: Member | null`, `collaborators: [Member]`) — только на сервере: приходит в строке `playlist` синка
  каждому участнику, клиент его не пушит. Правка строки плейлиста участником сервер откатывает (возвращает каноническую
  с новым `rev`). Трек плейлиста получает `added_by` (ник того, кто добавил; при перестановке не меняется, при смене
  трека — ник того, кто сменил) и раздаётся остальным; подделанный `added_by` в пуше сервер перезаписывает. Ник — строкой:
  после смены `@username` у старых треков остаётся старый.
- В публичном профиле участника чужой совместный плейлист не показывается — его приватность ведёт владелец.
- ПК: «Пригласить друга» в меню плейлиста (список друзей), «Выйти из совместного плейлиста» у участника, значок
  «Совместный» и аватар добавившего в строке трека (`lib/collab.ts`, `PlaylistMenu`, `PlaylistPage`); iPhone — те же пункты в
  меню своего плейлиста (`PlaylistScreen`, `InviteFriendSheet`, `CollabClient`).

Импорт плейлиста сервиса повторно не создаёт копию: уже перенесённый (`source_ref`) дополняется
треками, которых в нём ещё нет. Windows-клиент сейчас делает всё это локально (команды
`src-tauri/src/commands.rs`, те же формы).

### Личные сообщения (сервер — 2026-11-30, `server/sonar/dm.py`, `api/dm.py`)

**Сообщения не шифруются сквозным шифрованием** — сервер видит текст (нужно, чтобы доставлять и хранить); так и написано
на сайте `/privacy` и под полем ввода в приложениях. Хранятся **30 дней**, потом сервер стирает их сам (`dm.prune`, раз в
час при работе). Писать можно **только другу**, если он не закрыл `privacy.messages` (`friends` / `nobody`) и никто никого
не заблокировал — проверяется при каждой отправке.

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/dm/threads` | → `{threads: [{id, room_id, peer: Member \| null, last: Message \| null, unread, my_read_at, peer_read_at}]}` (свежие сверху) |
| POST | `/dm/threads` | `{username}` → `{id}` — личный тред с другом (есть — тот же); не друг / закрыл — `403 not_allowed` |
| GET | `/dm/threads/{id}/messages?before=&before_id=&limit=` | → `{messages: [Message], has_older, unread_before}` (старые первыми, до 50). Курсор — `sent_at` и `id` первого сообщения прошлой страницы. `unread_before` показывает, есть ли до страницы ещё непрочитанные входящие |
| POST | `/dm/threads/{id}/messages` | `{id?, text, attachments, reply_to}` → `201 Message`; тот же клиентский `id` (`m_[A-Za-z0-9_-]{6,40}`) повторно — `200` и то же сообщение |
| PATCH | `/dm/messages/{id}` | `{text}` → `Message` — только своё, не удалённое, до 48 ч (`409 too_old`) |
| DELETE | `/dm/messages/{id}` | → `Message` с `deleted: true`, текст и вложения стёрты |
| POST | `/dm/threads/{id}/read` | `{at}` → `{at}` — прочитано до `sent_at` последнего загруженного сообщения. Новые отправки одного треда получают строго возрастающий `sent_at` даже в одну миллисекунду; при чтении старых страниц с одинаковым временем по-прежнему нужен `before_id`. |

Пока действует блокировка, личного диалога нет в списке у обеих сторон. Чтение, отметка прочитанного, отправка и
правка возвращают `403 not_allowed`. Сама блокировка не стирает историю. Сохраняются обычный срок хранения и право
автора удалить своё сообщение. Уведомления, реакции и старые предложения треков скрываются в обоих направлениях.
После снятия блокировки для переписки заново нужна дружба.

`Message` = `{id, thread_id, from, text, attachments, reply_to, sent_at, edited_at, deleted}`, вложения — до 4:
`track {ref, title, artist, cover_url}` · `playlist {id, title, count, cover_url}` · `room {room_id, host, title}`. Текст —
до 2000 символов (кодовых точек), пустое без вложений — `400 empty`. Пуш: у кого Sonar закрыт (нет живого соединения) —
сообщение ботом `@SonarMusicApp` не чаще раза в 10 минут на тред (выключается настройкой `notify.messages`, сервер читает её
из синка), с кнопками «Пожаловаться» (уходит в группу поддержки) и «Заблокировать» (по id сообщения: блокируется его
автор, даже если сменил ник). Правка старого сообщения проходит те же проверки, что отправка: заблокировали или убрали из
друзей — `403 not_allowed`.

### Групповые чаты «Общий» и «Deep» (сервер — 2026-11-30, `server/sonar/groups.py`, `api/groups.py`, COMMUNITY.md Э4)

Два чата с фиксированными id: `public` («Общий» — все вошедшие), `deep` (только с действующей подпиской Sonar Deep, а также
владелец и любые помощники). Чат «Новости» (`news`) убран 2026-12-15: запрос к нему — `404`. **Без сквозного
шифрования**, хранение 30 дней (чистка при отправке, не чаще раза в час). Подписка кончилась — `deep` пропадает из списка, история — `403 deep_required`.

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/groups` | → `{chats: [{id, title, last: Message \| null, unread, my_read_at, can_write}], muted, muted_until}` — только доступные; `can_write` всегда `true` (оставлен для старых клиентов); первый заход в чат ставит «прочитано» (старое не считается непрочитанным) |
| GET | `/groups/{chat}/messages?before=&before_id=&limit=` | → `{messages: [Message]}` (старые первыми, до 50; курсор как у ЛС) |
| POST | `/groups/{chat}/messages` | `{id?, text, attachments, reply_to}` → `201 Message` (повтор того же `id` — `200`) |
| PATCH | `/groups/{chat}/messages/{id}` | `{text}` → `Message` — своё, до 48 ч (`409 too_old`), правки идут через тот же лимит |
| DELETE | `/groups/{chat}/messages/{id}` | → `Message` с `deleted: true` — своё или модератором (`403 not_allowed`) |
| POST | `/groups/{chat}/read` | `{at?}` → `{at}` |
| POST | `/groups/mute` | `{username, minutes (1…527040), reason?}` → `{username, until, reason}` — только модераторы; себя и владельца нельзя (`400 bad_target`) |
| DELETE | `/groups/mute/{username}` | → `{ok: true}` — снять мут; не в муте — `404` |

`Message` = `{id, chat_id, from (username), author: {username, display_name, avatar_url, deep}, text, attachments, reply_to,
sent_at, edited_at, deleted}`; вложения — только `track {ref, title, artist, cover_url}` (до 4, остальные виды отбрасываются).
Ошибки: `404` нет чата; `403 deep_required` · `403 muted` (`error.until` — мс или `null` навсегда,
`error.reason`); `429 too_fast` (`error.retry_after` секунд, заголовок `Retry-After`) — не чаще 1 сообщения в 2 с и 20 в минуту
на человека; `400 link_not_allowed` — ссылки в тексте только на `try-sonar.ru`, `soundcloud.com`, `music.yandex.ru/.com`,
`open.spotify.com`, `music.youtube.com`, `youtube.com`, `youtu.be`, `music.apple.com` (и поддомены); проверяется любой токен «хост.зона» и любой IP, схема не нужна; `cover_url` вложения — только CDN сервисов, иначе `null`; `400 empty` · `too_long` (2000) ·
`too_many_attachments`; `409 id_taken`. Автора, которого получатель заблокировал, получатель не видит (лента, `last`,
`unread`, живые события).

Клиенты (2026-12-01): ПК — `lib/groups/groups-core.ts` (сообщение → вид ЛС, тред `g:<чат>`, «только чтение» и мут) +
`groups-live.svelte.ts`, чаты сверху списка в «Сообщениях» (`SocialPage` → тот же `ChatView`, вместо поля ввода — строка
«только чтение» / «в муте до …») и в «Чатах» страницы «Вместе»; iPhone — `Core/Community/GroupsCore.swift` + `GroupsStore`.
Модерация (мут, удаление чужих) в клиентах пока не показывается — только сервер и бот.

Живые события (`WS /api/live`): `group.message` · `group.edit` · `group.delete` с `{message}` — только подключённым, у кого
есть доступ к чату и кто не заблокировал автора. Пуш ботом (Sonar закрыт, не чаще раза в 10 минут на чат и человека):
упомянутому `@ник`, если у него не выключен `notify.messages`; остальным — только с `notify.group_chats = true`.

### Живые события — `WS /api/live` (2026-11-30, `server/sonar/live.py`)

Одно соединение на устройство — общее для ЛС и комнат. Сессия — заголовком `Authorization: Bearer` (или первым сообщением
`{"type": "auth", "token"}`); нет — закрытие `4401`, больше 5 соединений на аккаунт или 300 всего (вместе с ещё не
вошедшими) — `4429`. Сервер шлёт `hello {server_ts}`, потом события: `dm.message` / `dm.edit` / `dm.delete` `{message}`,
`dm.read {thread_id, user, at}`. Событие `social.changed {peer}` сообщает об изменении доступа к контакту по нику.
Событие получают все сеансы инициатора и, если есть общая комната, заявка, дружба или личный диалог, сеансы второй
стороны. Оно не содержит причины. Клиент отменяет действия по старым сообщениям и приглашениям, перечитывает
список друзей, диалогов, комнат и входящих. В результатах `users/search` поле `blocked` указывает на собственную
блокировку найденного профиля. Перейти в профиль для снятия блокировки можно, предлагать дружбу нельзя.

Клиент шлёт `ping {t0}` → `pong {t0, server_ts}` (часы комнат) раз в 15–25 с. Сессия
сверяется на каждом `ping` и раз в минуту: отозвали («выйти со всех устройств») или бан — `4401`. Кадр клиента — только
текст (бинарный — `1003`), до 8 КБ (больше uvicorn не примет: `ws_max_size`), не чаще 20 в секунду (`1008`). Клиенты:
4401 — не переподключаться с той же сессией, 4429 / 1008 / 1003 — пауза растёт (2…60 с); два интервала пинга без
ответа — соединение мёртвое, переподключиться. ПК — `src-tauri/src/live.rs` (событие `live-event` во фронт, подписка
всё время работы — тост и счётчик непрочитанных, `lib/dm/dm-live.svelte.ts`), iPhone — `Core/DM/DMLive.swift`; офлайн и
выход закрывают соединение сразу; нет соединения — опрос раз в 15 с (список тредов + лента открытого).

### Реакции и предложения в очередь (сервер — 2026-12-01, PACK_2 §12–§13, `server/sonar/inbox.py`, `api/inbox.py`)

Только между друзьями, без блокировок в любую сторону (иначе `403 not_friends`, нет ника — `400 bad_request`). Всё живёт 7
дней. Элемент входящих: `InboxItem = {id, kind: "reaction" | "suggestion", from: {username, display_name}, track:
{ref, title, artist, cover_url, duration_ms?}, emoji | null, answer: "next" | "queue" | "no" | null, created_at, updated_at}`.

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/reactions` | `{to, ref, emoji, track?}` → `201 InboxItem`. `emoji` — 🔥 ❤️ 😂 😮 😢 👀 (иначе `400 bad_emoji`); `ref` — трек, который у друга играет сейчас или играл ≤ 10 мин назад, и его «сейчас играет» мне видно (`privacy.now_playing`), иначе `409 not_playing`; `track` — карточка на случай, если друг успел переключить (тогда трек ищется в его `plays`); одному другу не чаще раза в 30 с — `429 too_often` |
| POST | `/suggestions` | `{to, track: {ref, title, artist, cover_url?, duration_ms?}}` → `201 InboxItem`. Плохая карточка — `400 bad_track`; у друга `privacy.queue_add = nobody` — `403 closed`; больше 20 за сутки от одного — `429 daily_limit` |
| POST | `/suggestions/{id}/answer` | `{action: "next" \| "queue" \| "no"}` → `InboxItem`. Только получатель; нет — `404 not_found`, другой ответ уже стоит — `409 answered` (тот же — без изменений, в ответе `repeat: true`: клиент не ставит трек в очередь второй раз), плохой — `400 bad_action` |
| GET | `/inbox?since=` | → `{items: [InboxItem], now}` — мне, изменённые после `since` (`updated_at`, по возрастанию, до 200), от заблокированных — нет; `since` вне `0…2^62` — `400 bad_request` |

Доставка — событие `inbox.item {item}` по `WS /api/live` получателю (и ему же после ответа — карточка гаснет на других его
устройствах). Опрос `GET /inbox` возвращает до 200 записей в порядке `(updated_at, id)`. Следующая
страница передаёт `since` и `since_id` из последней записи HTTP-ответа. Без `since_id` сохраняется прежний фильтр по
времени. `updated_at` новых записей и ответов строго возрастает для одного получателя, в том числе при одинаковом времени сервера; `created_at` остается фактическим временем создания. Живые события пополняют список и не сдвигают позицию опроса. Реакцию,
когда у получателя нет живого соединения и он не опрашивал `GET /inbox` последние 90 с, бот присылает в Telegram (не чаще раза в 10 минут на пару, выключается
`notify.reactions`); предложения бот не шлёт. Клиенты: ПК `lib/inbox-core.ts` + `lib/inbox.svelte.ts`, карточка
`app/InboxCard.svelte`, ряд эмодзи `components/ReactRow.svelte`; iPhone `Core/Account/Inbox.swift` (`InboxCore` —
**правила в обоих местах**, тесты `inbox-core.test.ts` / `InboxCoreTests.swift`), `Features/Friends/SuggestionCard.swift`,
`FriendSocial.swift`. «Играть следом» / «В очередь» ставит трек в очередь получателя на его устройстве — сервер очередь не
трогает.

### Комнаты (`docs/ROOMS.md`; сервер — `server/sonar/rooms.py`, `api/rooms.py`, сделано 2026-12-11)

Совместное прослушивание: сервер хранит **состояние** комнаты (очередь, роли, якорь времени), не звук. Создание и
приглашения — REST ниже, сама игра — тот же сокет `WS /api/live`, что у личных сообщений, события `room.*`. Правила ядра
(роли, права, `rev`, якорь, `prev` дальше 3 с, играющий трек не убрать, `movedPos`) — порт `lib/rooms/room-core.ts` и
`Core/Rooms/RoomCore.swift`, Android `core/rooms/RoomCore.kt`: **менять во всех четырёх местах** (+ `rooms.py`, `test_rooms.py`).

**Снимок** `Room` — те же поля, что в `room-core.ts` (клиенты принимают его через `acceptSnapshot`: только с бо́льшим `rev`):

```json
{"id": "r_…", "host": "mira", "leader": "mira", "djs": ["kostya"],
 "members": [{"username": "mira", "display_name": "Мира", "avatar_url": "https://…"}],
 "queue": [{"ref": "sc:123", "added_by": "mira", "entry_id": "q0"}], "pos": 0, "playing": false, "speed": 1,
 "anchor": {"server_ts_ms": 1765432100000, "position_ms": 0}, "rev": 1, "closed": false}
```

Сервер задаёт точку отсчёта `anchor`. Во время игры позиция равна `position_ms + round(max(0, server_now − server_ts_ms) × speed)`. На паузе остаётся `position_ms`. Новый трек получает старт через 1 500 мс на нуле. [Права участников и расчёт времени](ROOMS.md).

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/rooms` | `{invite?: [username]}` → `201 Room` (хост — я, лидер — я, на паузе, `rev: 1`). Приглашённым уходит `room.invite`. Хоста уже ждёт открытая комната — `409 already_open` (прошлую молча не закрываем: в ней могут слушать). Приглашённые проверяются **все до создания** — один отказ, и комнаты нет. Больше 7 (`room_limit.deep − 1`) — `400 too_many` |
| POST | `/rooms/queue/part` | `{request_id, total, part, refs}` → `{part, total}`. Ключ из 16–80 латинских букв, цифр, дефисов и подчёркиваний уникален для хоста. До 1 000 треков, части с нуля, по 100 ссылок (последняя может быть короче). До четырёх незаконченных очередей на хоста, срок 15 минут. |
| POST | `/rooms/queue/create` | `{request_id, total, pos, position_ms, playing, invite?}` → `201 Room`. Индекс с нуля. При total=0 части не нужны, pos=0, position_ms=0 и playing=false. Повтор возвращает текущий снимок без повторной рассылки. Неполный набор даёт `409 queue_incomplete`, изменение содержимого под тем же ключом даёт `409 queue_changed`. |
| GET | `/rooms/{id}/access` | Хост открытой комнаты получает `{version, paused, password_required, can_remove}`. При отсутствии `can_remove: true` исключение участника не показывается. До первой правки версия 0. |
| POST | `/rooms/{id}/access` | Хост отправляет `{version, paused?, password?}`. Нужна хотя бы одна настройка. Строка меняет пароль, `null` убирает, пропущенное поле сохраняет прежний выбор. Результат как у GET. При конфликте версий `409 stale`. |
| POST | `/rooms/{id}/remove` | Только хост. Тело `{username, rev}`, ответ Room. При изменении снимка 409 stale. Участник покидает комнату на всех подключениях, пульт ведущего возвращается хосту. Для возврата требуется новое приглашение. |
| POST | `/rooms/{id}/enter` | Принятие приглашения с `{password, transport_version: 2}` после ответа `password_required`. После успеха клиент получает Room и отправляет обычный `room.join`. Ошибки `wrong_password`, `entry_paused`, `too_many`, `full`, `closed`, `incompatible` не расходуют приглашение. |
| POST | `/rooms/{id}/invite` | `{username}` → `{username, sent}`. Звать может любой участник своих друзей. `sent: false` — уже в комнате (событие не шлём). Не участник комнаты или её нет — `404 not_found`, закрыта — `409 closed`, мест нет — `409 full` |
| GET | `/rooms/{id}` | → `Room`. Только участнику (в том числе закрытая); иначе `404 not_found` — комнату не выдаём. Приглашённый, но не вошедший, ещё не участник |
| GET | `/rooms` | → `{rooms: [Room], invites: [{room_id, from}]}` — мои открытые комнаты и приглашения, на которые я ещё не ответил (офлайн-приглашения читают отсюда: событие `room.invite` приходит только на живое соединение) |

Приглашение: звать можно **только друга**, без блокировок в любую сторону — и между зовущим и гостем, и между гостем и
**любым участником комнаты** (минимум хостом) — и с учётом `privacy.room_invites` приглашённого
(`everyone` / `friends` — можно, `nobody` — нельзя). Всё это сверяется заново и **при входе** по приглашению: удалили из друзей,
поставили блок или закрыли приглашения после того, как позвали, — `room.join` вернёт `not_member`. Причину не раскрываем: не друг, блок и закрытые приглашения —
один `403 not_allowed`; нет такого ника — `404 not_found`, себя — `400 self`. Приглашение действительно до 24 часов после последней отправки, пока открыта комната и отправитель в ней. После входа оно израсходовано.

`GET /config` → `room_limit: {free: 4, deep: 8}` — участников в комнате; решает подписка **хоста** (Sonar Deep у хоста —
до 8), а не того, кто заходит. Ошибка `full` — при входе и при приглашении в полную комнату.

**События по `WS /api/live`.** Клиент → сервер (`room` — id комнаты; сообщение с битым `room`, `op` или длинным `ref`
молча игнорируется; лимит частоты — хаба на соединение и ещё `room.op` / `room.suggest` не чаще **5 в секунду** от одного
человека в одной комнате, лишнее молча — без ошибки и без рассылки):

| Сообщение | Что делает |
|---|---|
| `room.join {room, transport_version?, pause_check?}` | Войти: участнику — снимок (`rev` не растёт), приглашённому при приостановке входа — `entry_paused`, при включённом пароле — `password_required`, иначе он становится участником (`rev + 1`, `room.state` всем). Чужому — `room.error not_member`; закрытая комната: участнику — снимок с `closed`, приглашённому — `closed`; полная — `full`. Соединение подписывается на комнату. **После обрыва клиент шлёт `room.join` заново** — это и есть «вернуться» |
| `room.leave {room}` | Выйти (операция `leave`): ушёл лидер — лидер хост с той же секунды и той же позиции; ушёл хост — комната закрыта. Вышедший получает последний `room.state` и отписывается |
| `room.op {room, op: {type, …}, client_rev}` | Операция. `type`: `play {position_ms?}`, `pause {position_ms}`, `speed.set {speed}`, `seek {position_ms}`, `next`, `prev`, `jump {index}`, `queue.add {ref}`, `queue.remove {index}`, `queue.move {from, to}`, `queue.clear`, `leader.set {username}`, `dj.set {username, on}`, `close`, `leave`, `suggest {ref}`. `client_rev` — версия, которую видел участник. Для `queue.clear`, `queue.remove`, `queue.move` и `speed.set` она обязательна и проверяется в транзакции. Окончательный результат определяет серверный `room.state` |
| `room.suggest {room, ref}` | Предложить трек (то же, что `op suggest`) — состояние не меняет |

Сервер → клиент:

| Событие | Когда |
|---|---|
| `room.state {room: Room, pause_check?}` | Каждая принятая операция — всем подписанным на комнату (`rev + 1`); ответ на `room.join`; закрытая комната — всем, после чего они отписываются |
| `room.error {room, code}` | Отказ — только тому, кто прислал; `rev` прежний. `closed` · `forbidden` · `full` · `not_member` · `bad_index` · `no_user` · `stale` · `bad_speed` · `incompatible` |
| `room.suggested {room, by, ref}` | Предложение — хосту, лидеру и диджеям (кроме самого предложившего). Не участник — `room.error not_member` |
| `room.invite {room_id, from}` | Приглашённому (по REST) — на все его живые соединения |

**Пульт версии 2.** При каждом подключении клиент отправляет `transport_version: 2`. Без поля `speed` в снимке клиент использует 1× и не предлагает менять скорость. При подключённом клиенте прежней версии скорость, отличная от 1×, отклоняется с `incompatible`. Вход такого клиента при другой скорости отклоняется без расходования приглашения. Значение `speed` от 0,5 до 2 с шагом 0,01, иначе `bad_speed`. Менять его могут хост и назначенные диджеи.

Хост отправляет `play` и `pause`. Сервер вычисляет позицию паузы сам. Для переключения трека, перемотки и общей паузы или запуска сверяется переданная ревизия. Отсутствие версии или целый ноль допускаются для прежних пультов. При `stale` или несовместимой смене скорости за ошибкой следует актуальный снимок участника.

Если подтверждение паузы потеряно, участник повторяет `room.join` с новым `pause_check` из 1–64 латинских букв, цифр и дефисов. Поле возвращается только этому устройству в прямом ответе на повторный вход. При совпадении идентификатора клиент принимает даже равную ревизию. Если музыка у остальных продолжает играть, хост видит сообщение и может повторить паузу.

`noop` («ничего не поменялось»: `play` на играющей, `pause` на паузе, `queue.move` на то же место, роль уже такая) — молча:
ни рассылки, ни ошибки, `rev` прежний. `bad_index` — `next` на последнем треке, `jump` / `queue.remove` / `queue.move` мимо
очереди и попытка убрать играющий трек. Команда `queue.clear` доступна только хосту. Если показанная версия очереди устарела, отсутствует или имеет неверный тип, отправителю возвращаются `room.error stale` и новый `room.state`. Состав не меняется. Подтверждение нужно запросить заново. Она очищает очередь и ставит комнату на паузу с нулевой позиции. Очередь не длиннее **1 000** (дальше — `full`), `ref` — строка до 200 символов,
`position_ms` — 0…24 ч.

**Жизнь комнаты.** Оборвавшееся соединение — не выход: участник остаётся в комнате и по `room.join` получает свежий снимок.
Но если у **хоста** нет ни одного соединения, подписанного на комнату, дольше **2 минут** (`HOST_GRACE_S`; отсчёт начинается
при создании комнаты, при обрыве последнего соединения хоста и **при старте сервера — для каждой открытой комнаты**
(таймеры живут в памяти); снимается `room.join` хоста), комната закрывается — всем
`room.state` с `closed`. Закрытые комнаты стираются через **7 дней** (`rooms.prune`, раз в час при создании комнат).
Открытая комната хоста — одна (`409 already_open`); в скольких чужих комнатах я участник, не ограничено.

### Импорт плейлиста по ссылке (пока только клиент)

Ссылка на плейлист или альбом любого сервиса → смешанный плейлист Sonar (NEXT_PROMPT этап 5). Источники:
SoundCloud, Яндекс Музыка, Spotify (`open.spotify.com/playlist|album/…`, `spotify:playlist:…`), YouTube /
YouTube Music (`list=…`, в том числе `watch?v=…&list=…` — кроме миксов `RD…`, `browse/MPREb_…`), VK (`vk.com/music/playlist|album/<owner>_<id>[_<key>]`,
`z=audio_playlist…`) и Apple Music (`music.apple.com/<страна>/playlist|album/…`). Apple в Sonar — не сервис,
а только источник: публичная страница отдаёт JSON в `<script id="serialized-server-data">` (не больше ~100
треков; сколько всего — `trackCount`), треки получают псевдо-ref `am:<id>` — в реестр он не входит и в
плейлист не попадает. Ссылка на отдельный трек Spotify / YouTube / VK пока не открывается.

Каждому треку ищется пара той же сверкой, что у резервного сервиса (§3, `search_twin`, `audio.fallback_order`):
трек сервиса, который сам играет, остаётся как есть (`kept`), Spotify и Apple Music — ищутся (`found` / `missing`).
По 4 трека сразу. Сервер для этого не нужен; когда появится, форма та же.

ПК (Tauri, `src-tauri/src/import_link.rs`, логика — `services/import.rs`, Apple — `providers/apple.rs`):

| Команда | Аргументы → ответ |
|---|---|
| `import_link` | `{link, job}` (ссылка или ref плейлиста/альбома сервиса; `job` — id задачи) → `{head, tracks, steps}` |
| `import_cancel` | `{job}` — остальные треки не ищутся (ушли на другой импорт) |
| `import_create` | `{name, source: head.source, tracks: [Track]}` → `Playlist` (`source_ref = source`: повторный импорт дописывает недостающее, как «Перенести в Sonar»; кнопка сохранения передает `saveOnly: true` и возвращает уже связанную копию без дописывания) |
| `create_playlist` / `delete_playlist` | Windows: обязательный `scopeToken` для записи из UI; удаление своей строки дополнительно сверяет `id, source, revision, updatedAt`, а для совместной — подтвержденного владельца. |
| `remove_saved_playlist` | Windows: `{scopeToken, id, source, revision, updatedAt}` → удалить подтвержденную обычную копию источника. `revision` — строка из локального ответа `Playlist`, а не номер серверной версии; при смене аккаунта, версии или совместного доступа изменений нет. |

Событие `import:progress` (по мере готовности, шаги — в любом порядке):

```json
{"kind": "head", "job": "imp-…", "head": {"service": "sp"|"yt"|"vk"|"ym"|"sc"|"am", "album": false,
 "title": "Hits", "owner": "Spotify", "cover_url": "https://…", "total": 52, "source": "sppl:37i9…"},
 "tracks": [Track]}
{"kind": "step", "job": "imp-…", "step": {"index": 3, "status": "kept"|"found"|"missing", "track": Track|null}}
```

Разбор ссылки в поиске (`resolve_link`) для плейлиста или альбома Apple Music отвечает `{kind: "import", head}` —
экран предлагает «Перенести с подбором». Ошибки: «Это не ссылка на плейлист или альбом», «Перенести можно только
плейлист или альбом», «Сервис не ответил за минуту — попробуй ещё раз», «Назови плейлист», «Переносить нечего: ни
один трек не нашёлся», «Apple Music: на странице нет данных плейлиста» и др.

### Экспорт плейлиста в файл (только клиент)

Сервер не участвует: файл собирает клиент из уже загруженных треков. Меню плейлиста и Любимых →
«Экспорт» → M3U8, CSV или JSON. Имя файла — название списка: запрещённые в Windows знаки
(`<>:"/\|?*`) и управляющие символы → пробел, пробелы схлопнуты, точки и пробелы по краям убраны,
до 100 символов, имена устройств (`CON`, `NUL`, `COM1`…) — с `_` в начале, пусто — `Sonar`.
Ссылка на трек — его `url` (только http/https), иначе по ref из реестра (§2 «Префиксы ref»):
`ym:` → `music.yandex.ru/track/<id>`, `yt:` → `music.youtube.com/watch?v=<id>`, `sp:` →
`open.spotify.com/track/<id>`, `vk:` → `vk.com/audio<id>`; у `sc:` без `url` и `local:` ссылки нет.

| Формат | Содержимое |
|---|---|
| M3U8 | UTF-8, `\n`: `#EXTM3U`, `#PLAYLIST:<имя>`, на трек — `#EXTINF:<сек>,<артист> - <название>` (длительность неизвестна — `-1`, без артиста — только название) и строка со ссылкой (нет — ref) |
| CSV | UTF-8 с BOM, CRLF, RFC 4180 (кавычки, если есть `,` `"` или перенос; `"` удваивается). Колонки `title,artist,album,duration,service,link,added`: `duration` — секунды, `service` — название сервиса на языке интерфейса, `added` — ISO 8601 UTC или пусто. Текст, начинающийся с `= + - @`, табуляции или `\r`, — с `'` в начале (не формула в Excel) |
| JSON | массив `Track` (§3, ровно поля API — без `plays`, `tags`, `loudness`) + `added_at` (мс или `null`), отступ 2 пробела |

ПК (Tauri): текст файла — `windows/src/lib/export.ts`, имя файла (`sanitize_file_name`) и запись — команда
`export_playlist {name, format: "m3u8"|"csv"|"json", title, contents}` → имя сохранённого файла или
`null` (окно «Сохранить как» закрыто без выбора). Окно сохранения (tauri-plugin-dialog) открывает и файл
пишет Rust (`src-tauri/src/export.rs`), поэтому у страницы нет прав `dialog:*` / `fs:*` в
`capabilities`. Ошибки: «Неизвестный формат экспорта», «Плейлист слишком большой для экспорта»
(больше 64 МБ), «Окно сохранения закрылось», «Не удалось сохранить файл» (путь в журнал не пишется),
«Файл с таким именем уже есть» (окно отдало путь без нужного расширения — Rust дописывает его и чужой
файл с получившимся именем не заменяет, ведь такого имени пользователь в окне не подтверждал).
iPhone: `Core/Export/PlaylistExport.swift` (те же правила; ключи JSON по алфавиту) → три файла во
временной папке → лист «Поделиться» (`Features/Library/ExportSheet.swift`); `added_at` там пока `null`.

### Поиск дублей (только клиент)

Сервер не участвует: сверка идёт без сети по сохранённым метаданным. Меню Любимых и своего плейлиста
(и кнопка в шапке списка) → «Найти дубли». Дубли: тот же `ref` ещё раз; тот же трек из другого сервиса
или почти то же название того же исполнителя — правила `providers/matching.rs` (название без пометок
вроде «Remastered», «prod.», общий исполнитель, длительность ±3 с; одна длительность неизвестна —
нужно то же название). Разные числа в названии («Intro» / «Intro 2», «Part 1» / «Part 2») — не дубли.
Кого оставить по умолчанию — лучший звук по реестру `registry::QUALITY_ORDER`
(Яндекс > локальный файл > Spotify > VK > YouTube > SoundCloud), недоступный трек — в последнюю
очередь, при равенстве — добавленный раньше.

ПК (Tauri), `src-tauri/src/dupes/`:

| Команда | Аргументы | Ответ |
|---|---|---|
| `find_duplicates` | `list`: `"favorites"` или id своего плейлиста `pl_…` | `[{keep: item_id, items: [ListTrack]}]` — группы по порядку списка, в `items` первым тот, кого оставить |
| `remove_duplicates` | `list`, `item_ids: [string]` (в Любимых `item_id` — это ref) | `Removed {list, items: [{item_id, added_at}]}` — что реально убрано (уже убранное и чужие id пропускаются) |
| `restore_duplicates` | `removed: Removed` | сколько строк вернулось («Отменить» во всплывашке, 8 с) |

Убирание — одна правка: одна транзакция и один `rev` синка (§6), строки только помечаются
`deleted = 1`. «Отменить» снимает пометку: в Любимых с прежним `added_at`, в плейлисте — на прежнем
месте; снова добавленное за это время не трогается. Ошибки: «Дубли ищутся только в Любимых и своих
плейлистах», «Плейлист не найден». Отметки на экране (последний трек группы не отмечается,
«Только этот») — `windows/src/lib/dupes.ts`, экран — `pages/DupesPage.svelte`.

## 5. Плеер, прослушивания, статистика

| Метод | Путь | Тело → ответ |
|---|---|---|
| PUT | `/player/state` | `PlayerState` → `204` |
| GET | `/player/state` | `PlayerState` (для восстановления на другом устройстве) |
| GET | `/player/stream` | `{generation}` — текущее поколение потока снимков этой login-сессии (`0`, пока не открывали); `Cache-Control: no-store` |
| POST | `/player/stream` | `{expected_generation, nonce}` (JSON до 512 байт, `nonce` — 32 hex) → `{generation}`: открывает следующее поколение (`expected_generation + 1`), номер снимка обнуляется; повтор с тем же `nonce` после потерянного ответа возвращает то же поколение; другой владелец потока — `409 player_stream_conflict` |
| PUT | `/player/stream/state` | то же тело, что `PUT /player/state`, плюс заголовки `X-Sonar-Player-Generation` и `X-Sonar-Player-Seq` (оба обязательны, целые > 0) → `204`. Снимок с номером не больше уже принятого в этом поколении игнорируется, старое поколение — `409 player_stream_conflict`; нет заголовков — `400 bad_player_order`. Клиент, не знающий порядка, по-прежнему шлёт `PUT /player/state` |
| GET | `/player/elsewhere` | «Продолжить с …»: `{state: PlayerState, updated_at, device: {id, name, platform}, tracks: [{ref, title, artist, cover_url?, duration_ms?, album?}]}` (`tracks` — с 2026-12-02: карточки треков окна очереди из кэша сервера, до 200; каких нет — клиент дотягивает у сервиса) — если последним **играло** (не просто прислало состояние на паузе) **другое** устройство, не раньше 7 дней назад и не прямо сейчас (пульс свежее 90 с); иначе `204` |
| POST | `/plays` | `{plays: [{ref, played_at, listened_ms, context}], ack_version?: 2}` → `{accepted: n, ack?: PlaysAck}` |
| POST | `/plays/import` (сессия или ключ API) | тело — JSON Lines выгрузки ListenBrainz / Last.fm → `{read, added, matched, skipped, bad}` |
| GET | `/stats?period=day\|week\|month\|half_year\|year\|all&metric=time\|tracks` | `Stats` |
| GET | `/stats/recap?kind=month\|year&year=2026&month=11` | `Recap` — итоги месяца (`month` 1–12) или года (без `month`) |
| GET | `/stats/recap/periods` | `RecapPeriods` — месяцы и годы, за которые есть прослушивания |

**Подтверждение прослушиваний** (`POST /plays`, P04). Число `accepted` всегда равно числу новых записей.
Без целочисленного `ack_version: 2` ответ по-прежнему содержит только `accepted`. Клиент, запросивший версию 2,
получает также `ack`. Например, для новой записи, её повтора и некорректной строки сервер вернёт

```json
{"accepted":1,"ack":{"version":2,"inserted":[0],"duplicates":[1],"rejected":[2]}}
```

- Индексы считаются с нуля внутри одной пачки из 0–500 строк. Три массива идут по возрастанию и вместе
  покрывают все позиции ровно по одному разу. В ответе нет значений полей прослушиваний.
- `inserted` — записано впервые. `duplicates` — сочетание пользователя, `ref` и `played_at` уже записано,
  в том числе ранее в этой же пачке. Эти два результата подтверждают доставку. Повтор не меняет первую запись.
- `rejected` — строка пропущена. Требуются строковый `ref` длиной 1–200 символов и целые времена в миллисекундах.
  `played_at` лежит от 1 января 2020 г. UTC до серверного времени плюс 24 ч включительно, `listened_ms` — от 0 до 6 ч включительно.
- Перед подтверждением клиент проверяет версию, разбиение индексов и равенство `accepted` длине `inserted`.
  Старый сервер может прислать только `accepted`. Если оно меньше размера пачки, по нему невозможно отличить
  повтор от отказа. При ошибке запроса, в том числе смене сессии до записи, подтверждения нет.

**Импорт истории** (`POST /plays/import`, `server/sonar/plays_import.py`, LASTFM_EXIT §3, 2026-11-30): тело — файл
`server/data/listenbrainz-export.jsonl` / `lastfm-export.jsonl` как есть (строки `{"ts", "artist", "title", "album", "mbid"}`,
до 64 МБ, `Authorization: Bearer <сессия или ключ API>`), например
`curl -X POST --data-binary @listenbrainz-export.jsonl -H "Authorization: Bearer $KEY" https://try-sonar.ru/api/plays/import`.
Трек ищется по исполнителю и названию: сначала Любимые и плейлисты пользователя из синка, потом общий кэш `tracks`;
из нескольких сервисов — `ym → sc → yt → sp`. Не нашлось — `ext:<16 hex>` (карточка с названием и исполнителем — в `tracks`,
играть её нечем, только статистика). `listened_ms` — длина найденного трека, иначе 210 000 (оценка). `context` = `import`.
Повтор не дублирует: ключ — время + исполнитель + название (`plays_imported`), а прослушивание, уже записанное самим Sonar
в пределах ± 5 мин с тем же исполнителем и названием, пропускается. Пишется пачками по 2000; второй импорт того же
пользователя, пока идёт первый, — `409 busy`; больше 64 МБ — `413 too_large`. Клиенты эти прослушивания не скачивают —
их видят статистика сервера (бот, профиль на сайте, админка).

```json
// PlayerState
{"device_id": "d_...", "ref": "sc:2296053116", "context": "favorites",
 "is_playing": true, "position_ms": 41000, "queue": ["sc:1", "ym:2"], "queue_index": 0,
 "shuffle": false, "repeat": "off", "client_ts": 1794340534779,
 "track": {"title": "zombie", "artist": "cowboyclicker", "cover_url": "https://…", "duration_ms": 180000,
           "album": {"ref": "ymalb:9", "title": "Come Over"},
           "url": "https://soundcloud.com/cowboyclicker/zombie"},
 "played": {"source": "sc", "url": "https://soundcloud.com/cowboyclicker/zombie"}}
// track.url (необязательно) — каноническая ссылка выбранного трека на его сервисе; played (необязательно, на верхнем
// уровне) — только когда звук идёт с другого сервиса (фолбэк): source — `sc|ym|yt|sp|vk|local`, url — https. Для `/oauth/now`.
// track — необязательно: метаданные текущего трека для `/oauth/now` (§7). Неизвестных `cover_url`, `duration_ms` и
// `album` в нём нет вовсе (не `null` и не `0`); `album` (с 2026-12-02) — для чарта альбомов (§5а), ref — только
// `<сервис>alb:`; клиент дозаполняет карточку (ПК `services/backfill.rs`, iPhone `TrackBackfill.swift`)
// и сразу шлёт новый снимок. Длину, пока карточки нет, ПК и iPhone берут из самого плеера. Очередь клиенты режут окном
// вокруг текущего: до 50 треков до него, всего до 200, queue_index пересчитан (ПК now_push.rs, iPhone NowPush.swift);
// `queue_total` (с 2026-12-02, необязательно) — полная длина очереди до обрезки: «и ещё N треков остались там».
// Порядок `queue` при перемешивании: ПК шлёт очередь в исходном порядке, а `queue_index` = позиция текущего в нём
// (`order[pos]`); iPhone — уже в порядке игры. «Продолжить с …» берёт `queue` как есть, поэтому с ПК перемешанная
// очередь переезжает в исходном порядке.
// Клиент шлёт состояние при смене трека / паузе и раз в 30 с, пока играет; в офлайне и без входа — не шлёт.

// Stats (Windows-клиент считает так же из локальной plays — store/stats.rs)
{"period": "week", "total_ms": 140520000, "delta_pct": 20,
 "buckets": [{"label": "пт", "value_ms": 21000000}],
 "top_artist": {"name": "ONDA ANDAR", "avatar_url": "...", "ref": "sca:1", "ms": 184320000, "plays": 1753},
 "top_context": {"title": "park music", "owner": "type_0", "tracks": 71},
 "more_artists": [{"name": "cowboyclicker", "avatar_url": null, "ref": null, "ms": 71520000, "plays": 863}],
 "top_tracks": [{"ref": "sc:1", "title": "zombie", "artist": "cowboyclicker", "cover_url": "...", "plays": 52, "ms": 9360000}],
 "plays": 6701, "tracks": 450, "artists": 10, "streak_days": 36, "peak_hour": 14, "per_day": 192,
 "fav_weekday": 5}
// buckets: day — 24 часа, week — 7 дней, month — 30 дней, half_year/year — месяцы, all — до 24 месяцев.
// peak_hour и fav_weekday (0 = пн) — в часовом поясе клиента.

// RecapPeriods (новые сверху; Windows — store/recap.rs, iOS — Core/Stats/Recap.swift)
{"months": [{"kind": "month", "year": 2026, "month": 11, "total_ms": 52320000}],
 "years": [{"kind": "year", "year": 2026, "month": null, "total_ms": 412800000}]}

// Recap — карточки «Итогов»
{"kind": "month", "year": 2026, "month": 11, "total_ms": 52320000, "plays": 812, "tracks": 233,
 "artists": 61, "active_days": 27, "delta_pct": 14,
 "top_tracks": [{"ref": "sc:1", "title": "zombie", "artist": "cowboyclicker", "cover_url": "...", "plays": 41, "ms": 7380000}],
 "top_artists": [{"name": "ONDA ANDAR", "avatar_url": "...", "ref": "sca:1", "ms": 9360000, "plays": 52}],
 "new_artist": {"artist": {"name": "kyle", "avatar_url": null, "ref": null, "ms": 1200000, "plays": 9},
                "first_played": "2026-11-04"},
 "hours": [0, 0, 120000, "… 24 значения, мс"], "peak_hour": 22,
 "longest_day": {"date": "2026-11-15", "ms": 14400000, "plays": 71},
 "repeat": {"track": {"ref": "sc:1", "title": "zombie", "artist": "cowboyclicker", "cover_url": "...", "plays": 41, "ms": 7380000},
            "count": 12, "date": "2026-11-15"},
 "services": [{"service": "sc", "ms": 40320000, "pct": 77}, {"service": "ym", "ms": 12000000, "pct": 23}]}
// Топы — по 5; в топ треков и «на повторе» идут только треки с метаданными. new_artist — артист, которого
// до периода не слушали (нужна история раньше периода), с наибольшим временем. delta_pct — к прошлому
// месяцу / году (null — тогда не слушал). pct — целые, в сумме ровно 100. Даты и часы — по местному
// времени клиента.
```

### События для дашборда админки (сервер — 2026-11-22; ПК и iPhone шлют `open` с 2026-11-29)

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/events` | `{events: [Event]}` (до 200 за раз) → `{accepted: n}` — сколько записано новых |

```json
// Event
{"kind": "open", "at": 1795294859621}
{"kind": "play", "at": 1795294861000, "ref": "sc:2296053116", "artist": "cowboyclicker", "title": "zombie"}
```
- `open` — плеер открыт (запуск или возврат из фона спустя ≥ 30 мин), `play` — трек **начал играть** (не каждые
  N секунд; длительность — по-прежнему `POST /plays`). Клиент копит события и шлёт пачкой при запуске и раз в 5 мин;
  офлайн — пусть копит, старше 7 дней сервер отбросит.
- Сейчас клиенты шлют только `open` (PACK_1 §5а): при запуске и при возврате на экран, не чаще раза в час (день
  считает сервер в поясе админки — так он не теряется); копят локально (ПК `app_open.rs` → `sync_state.app_open_pending`,
  iPhone `Core/Account/AppOpen.swift` → `UserDefaults`), отправляют после удачного обмена §6, при выходе из аккаунта
  очередь стирается. `play` не шлют — прослушивания дашборд берёт из `POST /plays` (событие `play` сервер принимает,
  но в счёт треков не берёт). Отключать отметки в настройках нечем: в событии только время, без трека и места.
- Пользователь, устройство (`device_id`) и платформа берутся **из сессии**, а не из тела; сервис — из префикса `ref`
  (`sc`, `ym`, `yt`, `vk`, `sp`, `local`). Время в будущем больше чем на 5 мин — отбрасывается.
- Повтор той же пачки не удваивает счёт (уникальность — устройство + тип + `at`). Неверные события молча пропускаются.
- Ошибки: `401 unauthorized`, `400 bad_json` / `bad_events` / `too_many`.

## 4а. Оплата и Sonar Deep (сервер — 2026-12-02, `server/sonar/payments.py`, `platega.py`, `api/pay.py`)

Оплата — только на сайте (`/pay`), через Platega; включается `PAYMENTS_ENABLED=1` + `PLATEGA_MERCHANT_ID` /
`PLATEGA_SECRET` (иначе заказ — `503 payments_off`). Владелец может снять оплату или отдельные способы в админке («Настройки → Оплата»,
ADMIN.md): переключатель только выключает; выключено — `503 payments_off` на новый заказ, `payments.enabled: false` в `GET /config` и
`payments_enabled: false` в `GET /me/subscription`, отключённый способ — `400 bad_method`,
в `payments.methods` его нет. Колбэк и сверка уже созданных заказов работают и при выключенной оплате. Сумму считает сервер по тарифу и сроку (зеркало
`windows/src/lib/subscription.ts` и `site/data/plans.json`, тест сверяет), сумма от клиента игнорируется.

| Метод | Путь | Что |
|---|---|---|
| POST | `/pay/orders` (без авт.) | `{username, plan, period, method: int, agree: true, lang?, checkout_id?}` → 201 `{order_id, url, amount}`; `url` — форма Platega (домен берём из её ответа). `method` обязателен: только СБП (`2`) и крипта (`13`) по умолчанию; `null`, не число или способ вне `PLATEGA_METHODS` / отключённый в админке — `400 bad_method` (2026-12-15: «выбрать на форме кассы» убрано). Ошибки: `400 agree_required` · `bad_plan` · `bad_method`, `404 user_not_found`, `409 plan_lower` (у получателя идёт своя подписка с большим числом мест — тариф меньше откроется, когда она кончится; место в чужой подписке не считается), `429 too_many_orders` (5 неоплаченных на аккаунт за час или 10 заказов с одного IP за час, `Retry-After`), `502 provider_error`, `503 payments_off` |
| GET | `/pay/orders/{id}` (без авт., id — секрет `p_…`) | → `{id, status, plan, period, amount, username, deep_until}`; `status`: created · pending · paid · canceled · failed · refunded · chargeback · disputed · mismatch (деньги пришли, но сумма или валюта не те, или аккаунт удалён — подписка не выдана, разбирается поддержка). Пока `pending` — не чаще раза в 10 с сервер сам спрашивает Platega (вебхук мог потеряться); кроме того, раз в 5 минут сервер сам сверяет заказы, висящие в `pending` дольше 5 минут (до двух суток) |
| GET / POST | `/web/profile/test-topup` | Проверочное пополнение в профиле владельца. GET возвращает баланс, последний заказ, его статус и `can_start`. POST создает отдельный заказ только при `can_start`; см. [сценарий и сверку](TEST_TOPUP.md). |
| POST | `/pay/platega/callback` | вебхук Platega (адрес в кабинете: `https://try-sonar.ru/api/pay/platega/callback`). Пустой POST (так Platega проверяет адрес при сохранении), не-JSON и запрос без `id` — `200 {ok: true}` без действий, даже при выключенной оплате. Заголовки `X-MerchantId` / `X-Secret` не условие приёма (несовпавшие только пишутся в журнал). Тело `{id, amount, currency, status, paymentMethod, payload}`, у возвратов ещё `refundId`, `refundStatus` (`Succeeded` · `Declined`): статусу из тела не верим — каждый раз `GET /transaction/{id}` своими ключами, результат через `payments.apply`. Платёж Platega не знает или заказ не наш — `200` без действий (в журнал). Platega недоступна или статус у неё не совпал с вебхуком (`CONFIRMED`, а `GET` — `PENDING`/`CANCELED`; `CHARGEBACKED`/`PARTIALLY_REFUNDED`, а `GET` — `PENDING`/`CONFIRMED`) — `503`, она повторит, заказ не меняется; не повторит — подберёт фоновая сверка (для `CONFIRMED`). `DISPUTED` и `PARTIALLY_REFUNDED` принимаются только с верными `X-MerchantId` / `X-Secret` (в `GET` этих статусов нет), без них — `200` без действий. `DISPUTED` — заказ `disputed` (срок не обрывается), повторный `CONFIRMED` из колбэка возвращает `paid` без второй выдачи (сверка по `GET` спор не снимает); `CHARGEBACKED` — срок обрывается, `chargeback`; если по заказу был возврат из админки — `refunded`; `PARTIALLY_REFUNDED` с `refundStatus: Succeeded` — срок обрывается, `refunded`; отклонённый возврат (`Declined`) ничего не меняет. Сумма не та — `mismatch`, подписка не выдаётся. Идемпотентен по заказу (повтор того же `id + status` и того же `refundId` второго зачисления или списания не даёт). Ответ 200 `{ok: true}` |
| GET | `/me/subscription` | → `{deep, plan, ends_at, plan_ends_at, subscription_ends_at, next_plan, next_plan_starts_at, via: own \| seat, owner: Member \| null, seats: {total, members: [Member + {active}], candidates: [Member]} \| null, balance, payments_enabled}`. `seats` — только у владельца своей подписки. `candidates` — «Пригласить в подписку»: друзья без Sonar Deep (ни своей подписки, ни действующего места), ещё без моего места и не в блокировке; по нику, не больше 100; свободных мест нет — `[]` |
| POST | `/me/subscription/seats` | `{username}` — отдать место (Echo 1 · Pod 2 · Fleet 3) — **только взаимному другу**. Ошибки: `403 no_subscription` · `not_friends`, `400 self`, `409 already` · `seat_taken` (место в чужой подписке сейчас действует; недействующее переходит ко мне) · `no_free_seats` → новое состояние (с обновлёнными `members` и `candidates`) |
| DELETE | `/me/subscription/seats/{username}` | владелец забирает место; свой ник — уйти с чужого места → новое состояние; `404` — места нет |
| POST | `/me/subscription/balance` | `{plan, period}` — оплатить Deep с внутреннего баланса целиком; `402 low_balance`; `409 plan_lower` — тариф меньше живой своей подписки (как у `POST /pay/orders`) |

Дополнительные поля срока в `GET /me/subscription` и блоке `/me.subscription` предназначены только для отображения: `plan_ends_at` — конец текущего непрерывного тарифа, `subscription_ends_at` — конец непрерывного доступа, `next_plan` и `next_plan_starts_at` — следующий отличающийся тариф и момент перехода, только если он действительно примыкает и сохраняет право пользователя на доступ. Для места друга отражается только срок текущего места без будущего расписания владельца. Даты в мс или null. Старые `ends_at`/`until` и формат подписи sonar-sub1 без изменений; новые поля не являются доказательством доступа.


Обычная форма передаёт `checkout_id` (UUID v4 в нижнем регистре) и повторяет его при обрыве ответа.
После записи заказа повтор получает `409 checkout_exists` без второго обращения к кассе и без выдачи ссылки.
Старый клиент без этого поля сохраняет прежнее поведение. У промокода отдельный `request_id`.

Правила: `CONFIRMED` → строка `subscriptions` (`source = platega`, срок = месяцы × 30 дней, продление того же или меньшего тарифа — с конца текущего; тариф больше начинается сразу, а уже оплаченные периоды сдвигаются за него — дни не пропадают);
пригласившему (`users.referred_by`, не забанен) — 20 % суммы на баланс (`balance_ledger`, раз на заказ). `CHARGEBACKED` /
`PARTIALLY_REFUNDED` / `REFUNDED` после оплаты — оплаченный период обрывается сейчас, начисление пригласившему списывается.
`DISPUTED` — только отметка, владельцу в бота. Места действуют, пока идёт подписка владельца; после понижения тарифа —
первые по времени выдачи. Баланс не выводится, тратится только на Deep; `/zerobal` в боте обнуляет (накрутка).

## 5а. Главная: тренды, плейлисты пользователей, чарты (SPEC §4.7)

Всё считается на сервере по `plays` и сохранениям **всех пользователей Sonar**. Клиент Windows до
появления сервера показывает на главной заготовку этих рядов; подборка «под время суток» и «Релизы
недели» считаются на устройстве (`daypart_mix`, `home_releases` в `src-tauri/src/commands.rs`).

| Метод | Путь | Ответ |
|---|---|---|
| GET | `/home/trends?limit=24` | `{tracks: [Track & {plays, delta_pct}]}` — что слушают в приложении за 7 дней, `delta_pct` к прошлой неделе |
| GET | `/home/playlists?sort=popular\|saved\|new&period=week\|month\|all&limit=24` | `{playlists: [PublicPlaylist]}` |
| GET | `/charts?kind=tracks\|artists\|albums\|playlists&period=week\|month\|all&limit=50` | `{kind, period, updated_at, items: [ChartItem]}` |

```json
// PublicPlaylist — чужой открытый плейлист Sonar
{"id": "pl_...", "name": "ночной вайб", "owner": {"username": "type_0", "display_name": "type_0", "avatar_url": "..."},
 "track_count": 71, "duration_ms": 14520000, "covers": ["...", "...", "...", "..."], "plays": 340, "saves": 12}

// ChartItem: место, сдвиг к прошлому периоду (null — новый), прослушивания и сам объект по kind
{"pos": 1, "prev_pos": 3, "plays": 1753, "listeners": 9,
 "track": {"ref": "sc:1", "title": "zombie", "artist": "cowboyclicker", "cover_url": "..."}}
// для kind=artists — "artist": Artist, albums — "album": Album, playlists — "playlist": PublicPlaylist
```

**Сделано 2026-11-30 (этап 8)** — пока простая форма: `GET /charts` (сессия) → `{week, rising, fresh, updated_at}`,
в каждом — до 10 `{ref, title, artist, cover_url, duration_ms, listeners, plays}`: `week` — больше
всего слушателей за 7 дней, `rising` — прирост прослушиваний к прошлой неделе (от 3), `fresh` — впервые сыграно в Sonar за
7 дней. Только треки сервисов (без `local:` / `ext:`), **порог — один слушатель** (`MIN_LISTENERS = 1`, с 2026-11-30: при пороге 2 чарты были пустыми, а раскрывать нечего — их топ виден в публичном профиле), и только прослушивания тех, у кого
`privacy.stats` = всем и кто не забанен. Карточка — из кэша `tracks` (его пополняет `PUT /player/state`) или лайка по ключу.
С 2026-12-02 там же `artists` и `albums` (до 10, старые клиенты их просто не читают):
`artists` — `{name, plays, listeners, cover_url, track_ref}` (исполнители недели по слушателям; аватаров у сервера нет —
обложка самого слушаемого трека исполнителя или `null`, `track_ref` — этот трек, через него клиент открывает исполнителя;
исполнителя без единой карточки трека сервер не отдаёт, так что `track_ref` есть всегда),
`albums` — `{ref, title, artist, cover_url, plays, listeners}` (прослушивания треков, чей альбом известен из карточки
`PUT /player/state` → колонки `tracks.album_ref` / `album_title`, из любого контекста). Плейлисты недели — `GET /community/playlists?period=week` (§5а-1).
Кэш 10 минут (`server/sonar/charts.py`). Клиенты: ПК `lib/home-server.svelte.ts` + `components/HomeServer.svelte` (Главная,
ниже героя), iPhone `Core/Home/HomeServer.swift` + `Features/Home/HomeServerViews.swift`. Там же «Продолжить с …»
(`GET /player/elsewhere`): кнопка возобновляет трек с позиции **на этом** устройстве и ничего не шлёт другому — пауза на
одном не запускает другое. С 2026-12-02 переносится и очередь — окно до 200 треков с тем же текущим (правила — ПК
`lib/queue-handoff.ts` = iPhone `Core/Account/QueueHandoff.swift`); окно битое — играет один текущий трек. Через мост ПК `account_api` — только `charts` и `player/elsewhere`.

## 5а-1. Вместе: слушатели и популярные плейлисты (сделано 2026-11-30, COMMUNITY.md Э3)

| Метод | Путь | Ответ |
|---|---|---|
| GET | `/community/listeners?period=week\|month\|all&scope=friends\|all&limit=10..50` | `{period, scope, updated_at, items: [{pos, user: {username, display_name, avatar_url, deep}, hours, plays}], me: {pos, hours, plays} \| null}` |
| GET | `/community/playlists?period=week\|all&limit=1..48` | `{period, items: [{code, kind, title, owner: {username, display_name, avatar_url}, track_count, covers: [≤4], opens, saves}]}` |
| POST | `/share/p/{code}/saved` | сессия; «сохранил к себе» → `{ok: true, counted}`; `404 not_found` |

- Обе — по сессии (`401`), по умолчанию `week` / `all` / 10 (слушатели) и `week` / 24 (плейлисты); `limit` вне границ
  подтягивается к ним; неверный `period` / `scope` — `400 bad_request`.
- **Слушатели.** `hours` — сумма `listened_ms` из `plays` (до 0.1 ч), `plays` — число прослушиваний; импорт истории
  (`context = 'import'`) не считается. `week` = 7 дней, `month` = 30, `all` — вся история. В таблице — не забаненные с
  `privacy.stats` = всем (нет значения — тоже всем); `scope=friends` — друзья (без забаненных) с `everyone` или `friends`
  и сам пользователь. Себя пользователь видит всегда (и в `items`, если попал в топ, и в `me`), другим при закрытой
  статистике — не виден. `me` — `null`, если за период нет прослушиваний. `deep` — действующая подписка. Равные часы —
  по прослушиваниям, потом по id. Рейтинг кэшируется на 10 минут (`all` — по периоду, `friends` — по пользователю и периоду);
  `updated_at` — когда посчитан. Закрыл статистику — пропадёшь из чужих таблиц не позже чем через 10 минут. Тех, кто
  заблокировал смотрящего, не показываем (после кэша, места пересчитываются).
- **Плейлисты.** Снимки `/p/<код>` (`list_shares`, виды `playlist` и `album`). Счёт — `opens + 3 × saves`. `period=all` —
  счётчики за всё время; `week` — открытия (по `list_share_opens`) и сохранения за 7 дней плюс снимки, созданные за 7 дней
  (без счёта — в конце, по свежести); окна открытий и сохранений одинаковые — 7 суток UTC, считая сегодняшние, и при
  `week` в `opens` / `saves` отдаются недельные числа. Один снимок на пару (автор, название): с лучшим счётом, при равенстве
  свежий. Не показываем плейлисты забаненных авторов, авторов с `privacy.playlists` ≠ всем (нет значения — открыто) и тех,
  кто заблокировал смотрящего. Плейлисты из `privacy.hidden_playlists` (а также скрытые из «Все» и чужие совместные)
  не показываются: живая ссылка хранит `source` (`pl:<id>`), по нему сервер сверяет id. Снимок без `source` отсеять нечем.
  Сама ссылка `/p/<код>` открывается у того, кто её получил, — как и прежде. `covers` — обложка снимка и обложки первых треков, без повторов.
- **Клиенты** (2026-12-01): ПК — страница «Вместе» (`pages/CommunityPage.svelte`, `lib/community.ts` + `community.svelte.ts`),
  запросы через мост `account_api` (Rust пускает `community/*`, `groups/*` и из `share` — только `share/p/<код>/saved`);
  iPhone — `Core/Community/`, `Features/Community/`. У слушателя со стилем ника в `user` есть
  `nick: {color?, nick_font?, nick_effect?, nick_color2?}` (2026-12-02, `profile_look.nick_styles`); ПК рисует ник в
  таблице своим `Nick.svelte`, iPhone пока — обычным текстом.
- **Счётчики.** `opens` растёт при `GET /share/p/{code}` не от владельца, не чаще раза в сутки (UTC) на пару (код, вошедший
  пользователь или IP гостя; ответ `GET /share/p/{code}` — `Cache-Control: private`, чтобы прокси не съедал открытия). `saves` — `POST /share/p/{code}/saved` (клиент зовёт после «Сохранить к себе»): раз на
  пользователя, свой снимок не считается (`counted: false`).

## 5а-2. Пресеты эквалайзера сообщества

[Контракт `/community/eq-presets`](COMMUNITY_EQ.md): каталог, публикация и снятие по клиентской сессии.
Эти методы не меняют настройки эквалайзера, профиль устройства или подписку.

## 6. Синхронизация и настройки

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/sync/pull?since=<rev>[&max_bytes=<n>][&blobs=1]` | `{rev, changes: [{type, key, value\|null, rev}]}` |
| POST | `/sync/push` | `{ops: [{op_id, type, key, value\|null, client_ts}]}` → `{rev, applied: [op_id]}` |
| — | тип `wave_event` | события журнала волны едут в `sync/push` / `sync/pull` без `features_json` (WAVE.md §3а); профили тегов не синхронизируются — считаются из событий |
| GET | `/sync/snapshot[?after=<rev>&max_bytes=<n>&blobs=1]` | полный снимок: лайки, плейлисты, настройки, состояние плеера; с `after` / `max_bytes` — страница `{rev, changes, next, more}` |
| GET | `/sync/blob/<sha256>` | крупная картинка профиля (`value_json` как есть), `Range: bytes=a-b` → `206` |
| POST | `/sync/replace` | полный снимок с клиента → `{rev}` |

При перестановке уже синхронизированной строки `playlist_item` ПК передаёт в операции `move_only: true`.
Если это вхождение уже удалено, сервер и локальный хаб подтверждают операцию и возвращают удаление
со свежей ревизией. Вставка и явная отмена удаления передаются без этого флага.
Порядок при равных позициях определяется сначала по `added_at`, затем по ключу вхождения.

`type`: `like`, `playlist`, `playlist_item`, `setting`, `player_state`, `track_pref`, `dislike`, `wave_event`.

**Сервер сделан 2026-11-25** (`server/sonar/sync.py`, `api/sync.py`; этап 3): правила как у хаба ПК. Уточнения:
- `GET /sync/pull` отдаёт до ~1 МБ изменений (с `max_bytes` — до `max_bytes`, не меньше 8 КБ; ПК и iPhone просят 32 КБ из-за
  обрывов на российских сетях, SERVER_DIAG §6) и `more: true`, если есть ещё — клиент просит с полученного `rev`
  (ПК `Http::pull`, iPhone `HTTPSyncTransport.pull` забирают до 200 страниц за обмен); `rev` — общий счётчик сервера: каждая правка
  получает max(прошлый `rev` + 1, текущее время в мс), поэтому он растёт и после восстановления базы из копии, но не подряд.
- **Картинки профиля заглушкой** (2026-12-05, обрывы после ~16 КБ): с `blobs=1` в `pull` и в `snapshot` строка `setting`
  с ключом `profile.avatar` / `profile.banner` / `profile.background` и значением больше 12 КБ приходит как
  `{"$blob": "<sha256 hex от value_json в utf-8>", "bytes": <длина в байтах>}`; бюджет страницы считается по заглушке.
  Без `blobs=1` — полное значение, как раньше. Саму картинку отдаёт `GET /sync/blob/<sha>` (Bearer): тело — `value_json`
  (`application/json`, без gzip), `ETag: "<sha>"`, `Cache-Control: private, max-age=31536000, immutable`,
  `Accept-Ranges: bytes`; `Range: bytes=a-b` или `bytes=a-` → `206` + `Content-Range`, кривой диапазон → `416`;
  чужой или неизвестный sha → `404`. Клиент качает частями по 8–16 КБ и склеивает.
- **Snapshot страницами**: `GET /sync/snapshot?after=<rev>&max_bytes=<n>&blobs=1` (хотя бы один из `after` / `max_bytes`) →
  `{rev, changes, next, more}`: живые строки с `rev > after` по возрастанию, пока влезают в бюджет (как у `pull`, не меньше
  8 КБ, одна строка отдаётся всегда). `next` — `rev` последней строки страницы (подставить в `after`), `more` — есть ли
  ещё, `rev` — текущий счётчик сервера (курсор `pull` после сборки снимка). Без параметров — прежний ответ `{rev, changes}`.
- `POST /sync/push`: до 500 операций, значение — до 64 КБ (картинки профиля `profile.avatar` / `profile.banner` /
  `profile.background` — до ~540 / ~940 / ~940 КБ: data URL с запасом), тело — до 4 МБ (`413 too_large`); неизвестный `type` — `400`.
  Сервер помнит `op_id` отдельно для каждого аккаунта в течение 30 дней. Длина `op_id` от 1 до 300 символов,
  `key` от 1 до 200. Время `client_ts` задаётся целым числом миллисекунд в диапазоне Int64.
  При неверном формате операции сервер возвращает `400` до применения пакета.
  **Защита от массового удаления лайков (2026-12-07, после потери 248 лайков владельца).** Удаления живых лайков
  (`type: "like"`, `value: null`) в push плюс применённые за последние 10 минут (kv `massdel:<user_id>`): больше 50 и больше
  20% живых — удаления этого push не применяются. Их `op_id` подтверждаются, а строкам поднимается `rev`: клиент следующим
  `pull` получает живое значение обратно (`sync.MASS_DELETE_*`). Обход — `"allow_mass_delete": true` в теле (iPhone
  «Отправить на сервер», явное действие человека). Тот же порог на iPhone не даёт `scan` записать такие удаления
  (`SyncJournal.massDelete*`, **менять в обоих местах**). Вернуть лайки из бэкапа — бот, `/restore_likes <ник>` в подписи
  к zip бэкапа (`bot/restore.py`, `sync.restore_likes`: только дописывает, живые не трогает).
- `/sync/replace` — тело как у push (`{ops}`): чего в снимке нет — удаляется; `/sync/snapshot` — `{rev, changes}` без удалённых.
- iPhone «Отправить всё / Получить всё» (2026-12-03, «Система → Основные», только с сервером; `SyncEngine.sendAll` / `takeAll`):
  `/sync/replace` клиенты **не зовут** — он стёр бы строки чужих типов и чужих устройств и упирается в 500 операций.
  «Отправить»: `GET /sync/snapshot` → свои строки заново обычным `push` (новые `op_id`), строкам, которые телефон у себя
  удалил (в журнале `null`), — `null`; строки, которых телефон ещё не видел (после последнего `pull`), не трогаются. «Получить»: `GET /sync/snapshot` → значения сервера поверх своих, неотправленное
  выбрасывается, своих строк без пары на сервере больше нет; курсор `pull` — `rev` снимка.
- `wave_event` с iPhone (2026-12-03, `Core/Sync/WaveEvents.swift`): значение как у ПК, без `features_json`; телефон держит
  60 дней (старое уходит из журнала синка без `null` — на сервере и ПК живёт своё), удалений у событий нет.
- `POST /plays` принимает до 500 записей. Повторы для пары `ref` и `played_at` у одного пользователя не дублируются.
  Границы времени и подтверждения отдельных строк описаны в §5. Исполнитель для статистики бота берётся из карточки
  трека (`tracks` или `like` / `playlist_item`), можно прислать `artist`.
- `PUT /player/state` хранит `PlayerState` как прислали (до 64 КБ), `GET` — 404, если ничего не играло.
- ПК идёт на сервер, когда вошёл в аккаунт (сессия в keyring): синк сразу после входа (`account_sync`), через 10 с
  после запуска и раз в 2 минуты; не вошёл — как раньше (Wi‑Fi с телефоном). iPhone — `SyncTarget.server` при входе.
Настройки: `type: "setting"`, `key: "appearance.cover_theme"`, `value: true`.

**Что шлёт клиент** (Windows, `store/sync.rs`, готово 2026-11-16; `value: null` — удалено):

| `type` | `key` | `value` |
|---|---|---|
| `like` | ref (`sc:1`, `ymalb:9`, `sca:3`) | `{kind, added_at, track?, album?, artist?}` — `track` (Track) у треков, `album` (Album) у альбомов, `artist` (Artist) у исполнителей, чтобы на другом устройстве была карточка |
| `playlist` | `pl_…` | `{name, hidden, source_ref, created_at, updated_at, owner?, collaborators?}` — `owner` / `collaborators` (§4 «Совместные плейлисты») присылает только сервер |
| `playlist_item` | id элемента | `{playlist_id, ref, position, added_at, track?, added_by?}` — `added_by` (username) только в совместном плейлисте, ставит сервер |
| `setting` | ключ | значение; только `sync: да` из SETTINGS.md — громкость, масштаб, качество, `system.*`, `update.*`, `storage.*` остаются на устройстве |
| `dislike` | ref | `{artist, added_at}` |
| `track_pref` | ref | `{speed, lyrics_offset_ms, sound, source, moods}` — `moods` — свои теги настроения (2026-12-03): массив ключей `run` `work` `night` `sleep` `chill` `sad` `party` или `null`, чужие ключи пропускаются (ПК `store/track_moods.rs`, iPhone `TrackMoods.swift`; клиент без поля при правке строки теги стирает); `source` — «Играть из» (ключ сервиса `sc` / `ym` / `yt`, `null` — «Авто», неизвестное читается как «Авто»; ПК `store/track_source.rs`, iPhone `TrackSource.swift`); `sound` = `TrackSound` (§4) или `null`; `speed` = `sound.rate` для старых клиентов, а значение без `sound` клиенты читают как «скорость, тон сохраняется» (ПК `store/track_sound.rs`, iPhone `TrackSound.swift`). Сверять хэши не нужно: изменённая строка получает новый `rev` и приходит остальным устройствам в `pull` |
| `wave_event` | `we_…` | `{device_id, session_id, ref, artist, mode, source, seed_ref, served_at, reward, listened_ms, ended_at}` — без `features_json` |

`op_id` = `<device_id>:<type>:<key>:<локальный rev>` — повтор после сбоя сети сервер узнаёт по нему и
не применяет дважды, но в `applied` возвращает. Настройки — «побеждает позднее» по `client_ts` (время из будущего
сервер считает своим «сейчас»: у устройства спешат часы),
остальное — последняя запись. Проигравшую по `client_ts` настройку сервер тоже подтверждает в `applied`, но
поднимает `rev` строки-победителя — она придёт отправившему в следующем `pull` (иначе у него осталось бы своё).
Изменения типа, который клиент не хранит (у iPhone пока нет плейлистов; настройки-объекты ПК), клиент не
применяет, держит в журнале и **не** шлёт обратно удалением. `wave_event`: строка с исходом (`reward`) важнее строки без него.
Образец логики сервера — `MemoryServer` в `windows/src-tauri/src/sync.rs` и `MemorySyncServer` в
`ios/Sonar/Core/Sync/SyncEngine.swift` (тесты двух устройств).
`player_state` клиент пока не шлёт (продолжение на другом устройстве — отдельной задачей).

**iOS** (`ios/Sonar/Core/Sync/`, готово 2026-11-17, за флагом `AccountStore.serverEnabled`): тот же протокол.
Данные телефона лежат в JSON хранилищ, поэтому рядом журнал `sync.json` — последнее значение и `rev` каждой
строки; правка в хранилище → сверка снимка → новый `rev`. Едут: `like` (Любимые; порядок перетаскиванием —
через `added_at` перенесённого трека, как сортирует ПК), `dislike`, `track_pref` (скорость «Запомнить» и
сдвиг текста), `setting` (по SETTINGS.md, плюс `server.*` / `account.*` — только устройство), `POST /plays`
из журнала «Статистики». Офлайн-файлы (`DownloadStore`) не синхронизируются. Плейлисты и `wave_event` —
когда они появятся на iPhone.

## 7. Интеграции

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/integrations/api-key` | создать/перевыпустить → `{key: "snr_…", created_at}`; старый ключ сразу перестаёт работать |
| DELETE | `/integrations/api-key` | → `204` |
| GET | `/me/integration` | → `{key: "snr_…" \| null, created_at \| null}` — тот же ключ, что в боте (BOT.md §2.6а), один на аккаунт; клиенты перечитывают его при открытии «Интеграций» и подставляют в ссылку плашки OBS. Сделано 2026-11-26 (`server/sonar/api/integrations.py`; ПК — Интеграции → «Ключ API», `account.rs`) |
| GET | `/obs?token=snr_…` (без авт., токен в адресе) | страница плашки OBS с сервера — та же, что локальная в Windows (`obs.html`) |
| GET | `/config` (без авт.) | → `Config` (ниже) — общие настройки клиентов: ID приложения Discord для RPC пользователь не вводит, клиент берёт отсюда (до сервера — вшит в сборку); флаги и ссылки правятся в админке без деплоя (`server/sonar/admin/prefs.py`). Сделано 2026-11-22 |
| GET | `/oauth/profile` (ключ API) | → `{username, display_name, avatar_url}` — для selfbot и «Интеграции» в боте (BOT.md §2.6а) |
| POST | `/oauth/share` (ключ API) | тело — как у `POST /share` → `{code, url}`: короткая ссылка `try-sonar.ru/t/<код>` на трек для selfbot (тот же трек — тот же код) |

### Вебхуки (сервер — 2026-12-01, PACK_2 §8, `server/sonar/webhooks.py`, `api/webhooks.py`)

Пользователь вписывает адрес — сервер шлёт `POST` при событии (Home Assistant, Discord, свои скрипты).

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/webhooks` | → `{items: [Webhook], max: 3, events: ["track.started", "track.liked"]}` — без секрета |
| POST | `/webhooks` | `{url, events: [...]}` → `Webhook` + `secret: "whsec_…"` — **секрет только в этом ответе**; `400 bad_webhook` (адрес или события), `409 webhooks_limit` (уже 3) |
| DELETE | `/webhooks/{id}` | → `204`; чужой или нет — `404 not_found` |
| POST | `/webhooks/{id}/test` | разовая отправка события `test` → `{ok, status, error, webhook}`; удачная включает выключенный вебхук и обнуляет `fails`; не чаще раза в 10 с на вебхук и 6 раз в минуту на человека — иначе `429 too_many` |

```json
// Webhook
{"id": "a1b2c3d4e5f60718", "url": "https://ha.example/.../onar", "events": ["track.started"], "enabled": true,
 "fails": 0, "last_status": 200, "last_error": null, "last_at": 1795000000000, "created_at": 1795000000000, "discord": false}
```

- **Адрес в ответах — маска** (в адресе Discord — токен, в Home Assistant — ключ): `https://<хост[:порт]>/.../<последние 4
  символа пути и запроса>`, хвоста нет, если путь с запросом короче 16 символов (`https://hooks.example/...`). Полный адрес
  отдаётся только серверу при отправке; на клиенте его не вернуть — править адрес = удалить вебхук и создать заново. Маска
  начинается с `https://`, три точки — ASCII (чтобы `new URL` на клиентах её разбирал).
- **События.** `track.started` — `PUT /player/state` с `is_playing` и `state.ref`, отличным от последнего «начавшегося» на
  этом устройстве (`player_state.started_json`, по устройствам): пауза и продолжение того же трека, позиция, повтор одного —
  не события. `track.ref` в теле — это `state.ref` (клиенты кладут его в корень состояния, не в карточку). `track.liked` —
  `sync/push` строки `like` с `kind: "track"` и карточкой `track`, если до этого лайка не было (повтор и синк того же — нет)
  и `added_at` не старше 10 мин (первый синк нового устройства с историей Любимых — не событие); не больше 5 за пуш;
  `ref` — ключ строки.
  `test` — только из «Проверить».
- **Тело** (≤ 4 КБ; не влезает — сначала без `cover_url` и `url`, потом без `track`):
  `{"event": "track.started", "at": <мс>, "user": {"username": "…"}, "track": {"ref", "title", "artist", "cover_url", "duration_ms", "url"}}`.
  `url` — страница трека в сервисе (SoundCloud — из карточки, Яндекс / YouTube / Spotify — по id), только `https`.
- **Заголовки:** `Content-Type: application/json`, `User-Agent: Sonar-Webhook/1`, `X-Sonar-Event`, `X-Sonar-Signature:
  sha256=<hex HMAC-SHA256 тела секретом>` — получатель считает HMAC от сырого тела и сравнивает за постоянное время.
- **Discord** (`https://discord.com/api/webhooks/…`, также `discordapp.com`, `ptb.` / `canary.`): тело в формате Discord —
  `{username: "Sonar", embeds: [{title, description, url, thumbnail, footer}]}`, `test` — `{content}`.
- **Безопасность.** Только `https://`, без логина в адресе, не длиннее 500; хост — не `localhost`, не `.local` / `.internal` /
  `.lan` / `.home.arpa`, с точкой. Запрещены адреса: loopback, частные, link-local (в т. ч. metadata `169.254.169.254`,
  `fd00:ec2::254`), CGNAT `100.64/10`, multicast, зарезервированные, `0.0.0.0`; IPv6-обёртки IPv4 (mapped, 6to4, NAT64,
  совместимые) проверяются по вложенному IPv4, Teredo — запрещён. DNS проверяется при создании и **заново при каждом
  соединении** (свой резолвер aiohttp: хоть один внутренний адрес — отказ; соединяемся только с проверенными адресами —
  DNS rebinding не проходит). Хосты-числа (`127.1`, `2130706433`, `0x7f.0.0.1`, `0177.0.0.1`) — отказ. Редиректы не
  следуем (3xx — неудача). Таймаут 5 с, ответ читаем не больше 1 КБ и не распаковываем (`Accept-Encoding: identity`),
  прокси из окружения не используем. Порт — любой; адрес Discord хранится открытым текстом (в нём токен Discord).
- **Доставка:** фоном (очередь в памяти, до 200 одновременно и до 5 на один вебхук — лишнее пропускается), 3 повтора через
  1 с, 10 с, 60 с; удаление или выключение вебхука обрывает повторы, повтор `track.started` бросается, если уже заиграл
  следующий трек. Успех — `fails = 0`; 20 неудачных доставок подряд — `enabled = false`, клиент показывает плашку.
- Перезапуск сервера теряет недоставленное (очередь в памяти) — для «сейчас играет» это неважно.

### `GET /oauth/now` — формат для внешних виджетов

Все пути — под `/api` (`https://try-sonar.ru/api/oauth/now`). Авторизация: ключ API — `Authorization: Bearer snr_…`
или `?token=snr_…`; нет ключа или неверный — `401 unauthorized`. Ответ собирается из последнего
`PUT /player/state` (§5, метаданные — `state.track`). Ответ — с `Cache-Control: no-store` (прокси не держит старое).
JSON, который читают selfbot и внешние виджеты:

```json
{
  "is_playing": false,
  "position_ms": 0,
  "state": "paused",
  "track": {
    "album": {"title": "Come Over"},
    "artist": "одиссея",
    "context": "favorites",
    "cover_art": "https://i1.sndcdn.com/artworks-m48chaKIzyvbEVpS-V42PYA-t500x500.png",
    "duration": 123,
    "duration_ms": 123000,
    "id": "2296053116",
    "is_playing": false,
    "played_source": null,
    "played_url": null,
    "position_ms": 0,
    "source": "soundcloud",
    "title": "море стало моим домом.",
    "track_id": "2296053116",
    "updated_at": 1794340534779,
    "url": "https://soundcloud.com/odissea/more"
  },
  "updated_at": 1794340534779
}
```

- `state`: `playing` / `paused` / `stopped` (`track: null`, если ничего ещё не играло).
- Клиент молчит дольше 90 с (закрыли приложение, пропала сеть) — `paused`, позиция — последняя присланная.
- `position_ms` — позиция на момент `updated_at` (когда пришёл последний снимок плеера): досчитывает читатель (`+ (сейчас − updated_at)`, пока `is_playing`); не больше `duration_ms`. Сервер сам не досчитывает (до 2026-11-26 досчитывал — читатель прибавлял второй раз и спешил).
- `source`: key сервиса из §2 «Префиксы ref» (`soundcloud` / `yandex` / `vk` / `spotify`; позже `youtube`). `id` и `track_id` — id без префикса трека (`sc:`/`ym:`/`vk:`/`sp:`).
- `duration` — секунды (целое), `duration_ms` — миллисекунды.
- `track.url` (с 2026-12-10) — ссылка на **выбранный** трек на сервисе `source` (тот, что в `id` / `track_id`). Её присылает
  клиент (`PUT /player/state`, `track.url`), сервер её не строит из id, поэтому она **может быть `null`** (старый клиент,
  `local`, ссылка не прошла проверку). Проверка: только `https`, без логина / пароля / порта, без пробелов, кавычек, `<`, `>`, бэктика и обратной косой, длина ≤ 400, хост из списка
  своего сервиса — SoundCloud `soundcloud.com`, `www.`, `m.` и `on.soundcloud.com`; Яндекс `music.yandex.ru` / `.com` / `.by` / `.kz`;
  Spotify `open.spotify.com`; YouTube `music.youtube.com`, `www.youtube.com`, `youtube.com`, `m.youtube.com`, `youtu.be`; VK `vk.com`. Не прошла — `null`, не ошибка.
- `track.played_source` / `track.played_url` — сервис, **откуда реально играет звук**, когда выбранный трек играет с другого
  сервиса (фолбэк, клиент шлёт `played: {source, url}`). `played_source` — key в том же формате, что `source`; `played_url` —
  ссылка на этом сервисе (проверка та же, хост — своего сервиса, может быть `null`). Фолбэка нет или он совпадает с `source` —
  оба `null`. `id`, `track_id`, `source` всегда про выбранный трек, не про тот, что звучит.
- `track.album` — `{title}` или `null` (из `track.album` снимка плеера; `ref` альбома наружу не отдаётся).

```json
// Config — GET /config
{"discord_app_id": "1571615944449466510", "site_url": "https://try-sonar.ru", "telegram_url": "https://t.me/SonarUpdates",
 "registration_open": true, "maintenance": {"on": false, "text": "Sonar обновляется, вернёмся через несколько минут"},
 "services": {"yandex": true},
 "links": {"site": "https://try-sonar.ru", "channel": "@SonarUpdates", "windows": "https://…", "ios": "https://…", "android": "https://…"},
 "legal": {"seller": "", "country": "", "reg_id": "", "contact": "@SonarMusicApp", "refund_contact": "@SonarMusicApp", "updated": ""},
 "payments": {"enabled": true, "methods": [{"id": 2, "key": "sbp"}, {"id": 13, "key": "crypto"}], "any": false},
 "room_limit": {"free": 4, "deep": 8},
 "feature_flags": "<JWS>"}
// feature_flags (RELIABILITY_7 п. 6, 2026-12-17) — дистанционное отключение функций, подробности ниже («Флаги функций»).
// room_limit (2026-12-11) — участников в комнате: бесплатно / с Sonar Deep у хоста (docs/ROOMS.md); клиенты до сети держат те же числа в ядре.
// payments (2026-12-02) — оплата Sonar Deep на сайте: enabled = PAYMENTS_ENABLED=1, ключи Platega и не выключено в админке; methods — коды
// способов Platega (PLATEGA_METHODS) без отключённых в админке и ключ для подписи на сайте: sbp · card · intl_card · sberpay · erip · crypto.
// any — всегда false (с 2026-12-15 «выбрать на форме кассы» убрано), оставлен для старых клиентов. По умолчанию способы — sbp и crypto (PLATEGA_METHODS=2,13).
// maintenance.on — клиент показывает text вместо ошибок; services.yandex = false — «Яндекс временно недоступен».
// links.android — заданная в админке ссылка или /downloads/release/Sonar.apk на site_url; наличие ссылки не означает выпуск сборки.
// legal — продавец и контакты для юр-страниц сайта (админка «Настройки → Юр-данные сайта», 2026-12-02): contact и
// refund_contact — «@ник», почта или https://; пустой refund_contact = contact. Сайт (`lib/legal-live.ts`) подменяет
// текст по умолчанию только при заполненном продавце или контакте, отличном от бота; подстановки — только текстом.
// updated — ISO-день последней правки юр-полей в админке («» — не правились); новее даты текста — сайт показывает её.
```

**Флаги функций** (`feature_flags`, RELIABILITY_7 п. 6; `server/sonar/feature_flags.py`, `update_signing.py`). Строка Compact JWS
(`alg` = EdDSA, `kid`, `typ` = `sonar-flags+jws`), подпись — ключом решений сервера (его же открытый ключ уже доверенный у клиентов для
решений об обновлении; отдельный от ключа CI). Поле есть только если на сервере задан ключ решений и есть хотя бы одна ревизия;
старые клиенты его не читают. Флаг может только ВЫКЛЮЧИТЬ функцию из реестра (`REGISTRY`): `blend` — «Сведение треков» на всех трёх
платформах, `clips` — «Клипы в плеере» только на Windows. Максимальный срок каждого — 14 дней; адресов, команд и значений настроек
в документе нет.

`clips` временно перекрывает поиск, выбор и воспроизведение клипов в поддерживающей флаг сборке Windows. Клиент возвращается к
обычному плееру, не меняет очередь и не удаляет ссылки на клипы или настройки. Общий `POST /clips/search` дополнительно возвращает
`403 clip_search_disabled` для авторизованных сессий Windows, пока активен флаг; мобильные клиенты этот отказ не получают.
Прямые сторонние запросы, ручные ссылки и сохранённые клипы в старых сборках Windows, не распознающих флаг, сервер отключить не может.

Данные (ровно эти четыре поля, иначе документ отвергается):
`{"revision", "issued_at", "expires_at", "flags"}` — три целых 1…2^53−1 мс, `expires_at > issued_at` (сервер ставит `issued_at` = момент
подписи, срок 72 часа); `flags` — объект не больше 32 записей, имя `^[a-z][a-z0-9_]{0,31}$`, значение ровно
`{"platforms": [...], "until": мс}`: `platforms` — непустой список без повторов, отсортированный по алфавиту, из `android` · `ios` ·
`windows`. Неизвестные клиенту имена формат не отвергает — клиент их пропускает. Флаги с `until` в прошлом сервер при подписи
не включает. Новая ревизия сервера = max(прошлая + 1, текущее время в мс): не убывает и после восстановления БД ([DB.md](DB.md)
`feature_flag_revisions`).

**Правила клиента** (их фиксируют общие векторы `updates/flags-vectors.json` — тестовый ключ, генератор `server/tools/gen_flags_vectors.py`):
1. Принять документ, если подпись и формат верны (`verify_flags`: доверенный ключ решений, `typ`, поля, значения) и
   (`revision` > сохранённой, либо `revision` == сохранённой и `issued_at` ≥ сохранённого). Младшую ревизию не принимать никогда:
   клиент хранит отдельно отметку наибольшей принятой пары (`revision`, `issued_at`), и она переживает порчу или удаление файла токена и
   перезапуск (файл токена — только последний проверенный документ, а не источник планки). Срок документа на приём не влияет.
   Принятый документ сохранить как последний проверенный.
2. Функция выключена, если `now < expires_at` и флаг есть в сохранённом документе, платформа клиента в `platforms` и `now < until`.
   Иначе — функция работает как обычно (безопасное поведение при истечении — «включена»). Пользовательскую настройку флаг не меняет и не
   стирает: он только временно перекрывает её.
3. Обновлять при запуске, затем с ограниченной частотой; в офлайне запросов не добавлять, держать последний проверенный документ.
   Нет сохранённого документа или нет поля `feature_flags` в ответе — ничего не выключено.

Векторы: `now_ms`, `known_flags`, `keys` (`kid` → открытый ключ base64url), `cases` — `{name, token, valid, revision?, disabled_at_now:
{windows, ios, android}}` (`valid` — прошёл `verify_flags`; `disabled_at_now` — какие флаги выключены на платформе при `now_ms`),
`sequences` — `{name, tokens, accepted_revision_after, accepted_issued_at_after}`: документы по очереди, итог — какая ревизия и какой
`issued_at` остались сохранёнными (невалидные пропускаются).
Недопустимые случаи (`valid: false`, подписаны тестовым доверенным ключом — отвергает именно формат): имя флага не по правилу, 33 флага, `revision` 0 и
> 2^53−1, дробные `revision` / `until` / `expires_at`, неизвестная платформа, повтор платформы, повтор имени флага и повтор поля в
подписанном JSON (документ собран строкой, а не через `json.dumps`), ведущий ноль. Допустимые граничные: 32 флага, имя из 32 знаков, `revision` = 2^53−1.

## 9. Статус (SPEC §3.11)

Без авторизации, кэш 30 с (`Cache-Control: public, max-age=30`). Сделано 2026-11-25 (`server/sonar/api/status.py`).
`checked_at` — время последней публичной пробы в миллисекундах UTC, не время запроса; до первой пробы — `null`.
Если свежей сводки нет (проба старше 15 минут), состояние `unknown`, а не «всё работает». Время старой пробы при этом сохраняется.
Состояние пункта: `ok` · `degraded` · `down`; ещё `unset` — наш пункт ни разу не работал (сайт до переезда, шапку не портит)
и `unknown` — проверок ещё не было. Платформы — SoundCloud и Яндекс всегда, остальные — если сервер их проверяет; шапку
портят только наши пункты и SoundCloud / Яндекс. «Медиа», «Прокси» и «Хранилище» — только владельцу в боте, сюда не идут.
`GET /status/history?days=1..90` — сделан 2026-11-26, пересчитан 2026-12-15: история сбоев по дням (UTC), пункты как в `/status`, кэш 5 мин.
**Сбой** — это ≥3 проверки `down` подряд (≈ 15 минут: проверки идут раз в 5 минут). Серию рвёт `ok` / `partial` и пауза между
проверками больше 20 минут (сервер стоял). Медленные ответы (`partial`, >2 с) и отказы чужих сервисов для серверов (403 / 429)
сбоем не считаются, одиночные и двойные `down` — тоже. Процент дня = доля проверок дня вне сбоев.
Если серия пересекает начало запрошенного периода, `from` сохраняет время первой известной проверки серии.
В `days` попадают только запрошенные дни UTC и только измерения не позднее текущего момента.

| Метод | Путь | Ответ |
|---|---|---|
| GET | `/status` | текущее состояние (ниже) |
| GET | `/status/history?days=90` | `{days: [{date: "2026-11-15", items: {api: 100.0, bot: 99.3, …}}], incidents: [{id: "api", from: 1765800000000, to: 1765800900000, minutes: 15, ongoing: false}]}` — % проверок вне сбоев по дням; `incidents` — сбои, новые сверху, не больше 50: `from` — первая проверка серии (мс UTC), `to` — последняя проверка + 5 минут, `ongoing` — сбой идёт сейчас (серия дошла до свежей проверки не старше 10 минут). Меньше 15 минут сбой не бывает |
| POST | `/status/report` (сессия) | `{service: "yandex", ok: true, ms: 180, note: "HTTP 451"}` → `204`; устройство сообщает, дошёл ли запрос до сервиса |

**Яндекс судят по устройствам** (2026-11-26): с серверов Velt (Германия) он отвечает `451`, а музыку играет само устройство со
своего IP, поэтому сервер Яндекс **не проверяет**. ПК раз в ~6 минут стучится в `api.music.yandex.net/search` и шлёт
`POST /status/report` (`account.rs` `report_yandex`, цикл `sync.rs`); iPhone — `Core/Account/YandexReport.swift` после удачного обмена, тоже раз в ~6 мин. В `client_checks` одна запись на
(пользователь, сервис); в статусе — отчёты за 20 минут: ✅ — у большинства работает, ⚠️ — есть и плохие, и хорошие или плох
единственный, ❌ — ни у кого и плохих двое и больше (`Status.from_devices`). Отчётов нет — `unknown` («нет данных»), шапку и
«Медиа» это не портит (медиа тогда по SoundCloud).

```json
{
  "state": "degraded",                 // ok | degraded | down | unknown
  "title": "Некоторые сервисы работают с перебоями",
  "uptime_30d": 99.99,
  "listening_now": 3,                  // играют сейчас (heartbeat < 90 с)
  "listeners_24h": 7,                  // разных аккаунтов за последние 24 часа
  "users": 12,                         // аккаунтов всего (без забаненных), без ников и аватарок
  "checked_at": 1794700000000,
  "rss_mb": 142.3,                     // float | null — память процесса сервера в МБ (null — не Linux); не кэшируется
  "infra": [
    {"id": "api", "name": "Основной", "icon": "🗄", "state": "ok", "ms": 42},
    {"id": "bot", "name": "Бот", "icon": "🤖", "state": "ok", "ms": null},
    {"id": "site", "name": "Сайт", "icon": "🌐", "state": "ok", "ms": 210}
  ],
  "platforms": [
    {"id": "soundcloud", "name": "SoundCloud", "icon": "🌐", "state": "ok", "ms": 340},
    {"id": "yandex", "name": "Яндекс Музыка", "icon": "🌐", "state": "degraded", "ms": 2900},
    {"id": "youtube", "name": "YouTube Music", "icon": "🌐", "state": "ok", "ms": 760},
    {"id": "vk", "name": "VK Музыка", "icon": "🌐", "state": "ok", "ms": 370},
    {"id": "spotify", "name": "Spotify", "icon": "🌐", "state": "ok", "ms": 710},
    {"id": "apple", "name": "Apple Music", "icon": "🌐", "state": "ok", "ms": 630},
    {"id": "lrclib", "name": "lrclib", "icon": "📝", "state": "ok", "ms": 410},
    {"id": "genius", "name": "Genius", "icon": "📝", "state": "ok", "ms": 520},
    {"id": "telegram", "name": "Telegram", "icon": "✈️", "state": "ok", "ms": 95}
  ]
}
```

## 8. Обновления (сделано на сервере 2026-11-26, SERVER_PROMPT этап 7)

Сборки выпускает владелец в админке («Сборки», ADMIN.md §2): CI только собирает релиз на GitHub, сервер по кнопке
скачивает его файлы к себе (`data/builds/<канал>/<платформа>/<тег>/`) и отдаёт сам. Каналы (WEB_ACCOUNT Э9, 2026-12-07) —
`dev` → `beta` → `release`: **CI кладёт сборку только в `dev`**, в `beta` и `release` её двигает руками владелец
(`builds.promote`: dev → beta, dev → release, beta → release; понижение и тот же канал — `bad_target`). Канал видит и все
младшие: dev — dev + beta + release, beta — beta + release, release — только release; при равных сборках предпочтителен старший канал.
Для всех платформ автоматический выбор идёт по времени выпуска GitHub. Старые строки без исходной даты используют сохранённую дату сервера.
При переносе между каналами дата сохраняется. Владелец может закрепить сборку в её канале вручную, включая более старую. Права и аудитория сохраняются.
Телефоны передают `?installed=N` и получают `published_at`, `installed_at` (мс UTC или null для неизвестной установленной сборки) и `pinned`.
ПК передаёт `X-Sonar-Installed` с полной версией. Если автоматическая цель не новее известной установки, ответ 204.
ПК проверяет `pub_date` относительно времени CI. При ручном выборе сервер добавляет `pinned: true` и `sonar_selected=1` в URL файла для Tauri.
Детали в [RELEASE_DATES.md](RELEASE_DATES.md).
**Пауза распространения** (RELIABILITY_7 п.4, 2026-12-17): сборку на паузе не отдаёт ни одна лента, история, сайт и загрузка (`/downloads/...` — 404), закрепление на неё не действует — выбирается предыдущая доступная сборка, `minimum` берётся у реально предложенной; если предложить нечего — 204/404, никто не остаётся с обязательным обновлением без замены. Отката на устройствах нет. Запасная ссылка dev на GitHub и лента GitHub не отдаются, если там может лежать сборка на паузе; сами файлы релиза на GitHub пауза не скрывает. Ставит паузу сторож выпуска (`SONAR_ROLLOUT_GUARD` = `off` | `warn` по умолчанию | `auto`) или владелец в админке, снимает только владелец; схема — [DB.md](DB.md) `build_pauses`.
Версия Windows в подписи и ленте совпадает с версией Tauri, включая метаданные `+N`, если они есть.
**Права на канал** (`build_access.channels_for`, по `Authorization: Bearer` сессии приложения, без него — по cookie `sonar_web`): `dev` — флаг `users.dev` или логин из
`SONAR_DEV_USERS` (через запятую, по умолчанию `folzy`; `SONAR_BETA_USERS` больше не читается). Флаг `users.dev` сервер
сверяет со списком на каждом старте (`db._sync_dev`): из списка — 1, остальным — 0;
`beta` — флаг `users.beta`, его выдаёт владелец по логину (`build_access.grant_beta`, журнал админки `beta_grant` /
`beta_revoke`); остальные, без сессии и забаненные — `release`. Список каналов человека — `build_channels` в `GET /me`.
Запрошенный канал без права **понижается** до самого высокого разрешённого (dev → beta → release), а не 404.

| Метод | Путь | Ответ |
|---|---|---|
| GET | `/updates/windows/{release\|beta\|dev}.json` (без авт.) | формат `tauri-plugin-updater`, 404 — сборок нет |
| GET | `/updates/ios/{release\|beta\|dev}.json` (без авт.) | формат прежнего `ios-update.json`, 404 — сборок нет |
| GET | `/updates/android/{release\|beta\|dev}.json` (без авт.) | лента Android (A8, 2026-12-08): поля как у iPhone, но `apk_url` вместо `ipa_url` и `size` (байты файла); 404 — сборок нет |
| GET | `/updates/manifest.plist?fetchurl=&bundleid=&name=&version=` (без авт.) | `manifest.plist` для `itms-services` |
| GET, HEAD | `/downloads/{канал}/{Sonar-setup.exe\|Sonar.ipa\|Sonar.apk}` (без `/api`; `.apk` отдаётся как `application/vnd.android.package-archive`) | текущая сборка; нет — для dev 302 на релизы GitHub, для release и beta 404 |
| GET, HEAD | `/downloads/{канал}/{тег}/{файл}` (без `/api`) | конкретная сборка (её адрес — в манифестах), отозвана — 404 |

Канал «Только мне» в клиентах 1.2.0+ сервер не использует: проверка и файл идут прямо с GitHub Releases ([UPDATE_CHANNELS.md](UPDATE_CHANNELS.md)). Ленты и файлы `dev` здесь остаются для старых версий.
| GET | `/builds/site` (авт. необязательна — cookie `sonar_web`; гостю и вошедшему без беты `Cache-Control: public, max-age=300`, иначе `private, no-store`) | версии для «Скачать» на сайте (2026-12-06), формат ниже |
| GET | `/updates/signed/{platform}/{channel}.json?installed={version}` (необязательная Bearer-сессия приложения) | Подписанные метаданные и решение. 204 без подходящей сборки. Верхний уровень ответа расширяемый (например, `sections` у Windows): клиенты строго проверяют только `artifact` и `decision`. [Формат и настройки](UPDATE_SIGNING.md) |
| GET | `/updates/access/{platform}/{build}?tag=` (Bearer-сессия приложения для закрытой сборки) | Допуск установленной сборки; не меняет выбранный канал. Точный тег обязателен для Windows; для iOS и Android восстанавливается из номера. `Cache-Control: private, no-store`. |
| GET | `/updates/{windows\|ios\|android}/history?since=&channel=&lang=` (без авт.) | история «Что нового»: сборки новее `since`, новые сверху, ≤ 50 (2026-12-06), формат ниже |
| POST | `/updates/ci` (`Authorization: Bearer $SONAR_CI_TOKEN`) | `{tag}` (`windows-v…`, `ios-build-…`, `android-build-…`) → `202 {queued, tag, channel: "dev"}`: CI объявляет сборку, сервер в фоне качает её в **dev** (без аудитории — канал сам закрыт; объявления в канал / пост нет — только когда владелец выпускает выше); без `SONAR_CI_TOKEN` (≥ 32 символов) в окружении — 404, чужой токен — 401, две загрузки уже идут — 429 |

**Допуск установленной сборки.** Ответ содержит `platform`, `build`, `tag`, `allowed`, `reason`, `channel`, `valid_until_ms`,
`offline_until_ms` и `fallback_channel` (`release`). Публичный допуск (`public`) и отказ не содержат временного допуска (оба срока `null`).
Для `entitled` срок онлайн-проверки — до пяти минут, автономный срок — до часа с проверки; ни один не позже известного конца подписки или места,
если именно оно дало доступ. Право назначенного владельцем тестера не требует подписки. Только недоступность сети позволяет использовать
последнее положительное решение той же сессии для точной сборки. Отказ сервера прекращает допуск сразу, даже пока автономный срок не прошёл.
Отсутствующее в ответе старого сервера поле `offline_until_ms` не продлевает прежний срок.

**Аудитория и обязательность (2026-11-30, ADMIN.md §2).** Клиенты шлют сессию (`Authorization: Bearer`) в запрос обновлений
всегда, когда вошли (только нашему серверу). Сборка с аудиторией (`builds.audience_json`) видна только своим людям; с процентом (2026-12-02) — ещё и доле людей канала:
человек попадает в долю, если `sha256("<платформа>:<id>")[:8] % 100 < процент` — доля одна на платформу, поэтому следующая
сборка с бо́льшим процентом достаётся тем же людям плюс новым (`builds.in_rollout`); без
сессии и кнопкам «Скачать» (`/downloads/{канал}/{файл}`) — только сборки для всех. «Обязательно ниже»: в ответе iPhone —
`minimum_build` (число), Windows — лишнее для `tauri-plugin-updater` поле `minimum_version` (ПК читает его из `rawJson`):
ниже — всплывашка «Нужно обновиться» без «Позже», файл качается сам (`update-core.ts` `isMandatory`). Dev: ответ — то, что
новее, из ленты GitHub и сборок на сервере (CI объявляет в dev сам — `POST /updates/ci`; повтор того же тега — пропуск,
правки владельца не затираются).
**Сборка для Deep (2026-12-12).** Релизная сборка с `deep: true` в `audience_json` видна только тому, у кого Sonar Deep действует прямо сейчас (своя подписка или место, `subs.effective`; кончился Deep — сборка пропадает): остальные получают прежнюю релизную. Без сессии её нет, на сайте «Скачать» для всех — тоже (`/builds/site`). Владелец выпускает её из бота («Выпустить Deep»), потом «Открыть всем» — аудитория сбрасывается, «обязательно ниже» остаётся.
**Закрытые файлы.** Сборки `dev` и `beta` и любая с аудиторией, процентом или для Deep — «закрытые»: `/downloads/{канал}/{тег}/{файл}` отдаёт их только по подписи
из ответа обновлений (`?u=<id>&e=<до, мс>&s=<HMAC>`, 30 минут с 1.2.0, раньше сутки; iPhone качает ipa без сессии; ответ `Cache-Control: private, no-store`, без редиректов) или по сессии того, кому сборка
видна и её канал разрешён человеку (`channels_for`); иначе 404. У сборки для Deep Deep перепроверяется при каждом скачивании, в том числе по подписанной ссылке. `/downloads/{dev\|beta}/{файл}` без права на канал — сборка самого высокого разрешённого канала. `manifest.plist` принимает такую ссылку (query —
только `u`, `e`, `s`).

- Канал из пути перекрывает заголовок `X-Sonar-Channel: release|beta|dev` (адрес в `tauri.conf.json` один, канал —
  настройка `update.channel`). Язык «Что нового» — `?lang=` или `X-Sonar-Lang` (`ru en uk es de pl`), нет текста
  на языке — английский, потом русский.
- **Каналы (решение владельца 2026-11-26).** *Релиз* — всем и **только с сайта**: то, что владелец выпустил в админке «Сборки»
  (`/api/updates/<платформа>/release.json`, файлы с `/downloads`); GitHub у клиентов (`tauri.conf.json` endpoints,
  `UpdateChecker`) больше не опрашивается. *Dev* — у Windows лента CI прямо с GitHub (`windows-latest/latest.json`; сервер читает и
  отдаёт её как есть, кэш 5 минут, при сбое GitHub — прежний ответ, потом сборки из админки) — **только для канала dev**; у iPhone —
  только сборка, которую CI объявил через `POST /api/updates/ci` (ленты с GitHub нет, с 2026-12-02). *Бета* — сборки,
  которые владелец перенёс из dev (или выпустил в бету в админке), видят аккаунты с выданной бетой и разработчики. Права — по
  `Authorization: Bearer <сессия>`; запрос канала без права — не ошибка, а ответ самого высокого разрешённого (старые клиенты с
  включённым «Бета» продолжают получать обычные обновления). Клиенты показывают переключатель канала по `build_channels` из
  `GET /me` (больше одного — показать) и шлют сессию только в запросе обновлений (ПК — `account_session_header`).
- 404 у релиза — «выпущенных сборок пока нет» (ПК: «Релиз ещё не опубликован»); запасного адреса на GitHub нет ни у ПК,
  ни у iPhone (с 2026-12-02). CI `ios.yml` больше не пишет `updates/ios-update.json` и не делает Windows-сборки Latest:
  обе платформы объявляют бету только через `POST /api/updates/ci` (без секрета `SONAR_CI_TOKEN` — предупреждение в логе
  CI, сборку выпускает владелец в админке). Лента Windows с GitHub для беты берётся, только если она новее сборки на сервере.
  Пока в админке ничего не выпущено, `/downloads/dev/<файл>` (у кого есть dev) ведёт 302 на постоянные `windows-latest` / `ios-latest` / `android-latest` (туда CI кладёт каждую сборку); `/downloads/release/<файл>` и `/downloads/beta/<файл>` — 404.
- Установка на iPhone: манифест — свой `manifest.plist` (ниже), запасные — `api.palera.in/genPlist`, потом plist из репо
  для фиксированных портов (`InstallLinks.swift`).
- Файлы — с Range и ETag (`FileResponse`). `Cache-Control: no-cache` у JSON.
- `manifest.plist`: `fetchurl` — только `http://127.0.0.1:<порт>/…` (установка с телефона) или
  `https://try-sonar.ru/downloads/…` без query, кроме подписи закрытого файла (`u`, `e`, `s`); `bundleid`
  (`A-Za-z0-9.-`), `name`, `version` проверяются и экранируются.

```json
// GET /api/updates/windows/release.json
{"version": "0.3.12", "notes": "Добавлено:
• Друзья
Исправлено:
• Крэш при выходе",
 "sections": {"added": ["Друзья"], "fixed": ["Крэш при выходе"]}, "pub_date": "2026-11-26T10:00:00Z",
 "platforms": {"windows-x86_64": {"signature": "<.sig из релиза>",
   "url": "https://try-sonar.ru/downloads/release/windows-v0.3.12/Sonar-setup.exe"}}}

// GET /api/updates/android/release.json?lang=en  (A8: как у iPhone, файл — apk_url, плюс size в байтах)
{"enabled": true, "build": 12, "version": "0.1.0", "minimum_build": 0, "title": "Sonar 0.1.0",
 "notes": "What’s new", "apk_url": "https://try-sonar.ru/downloads/release/android-build-12/Sonar.apk",
 "size": 48234496, "url": "https://try-sonar.ru/#download"}

// GET /api/updates/ios/beta.json?lang=en
{"enabled": true, "build": 760, "version": "0.2.1", "minimum_build": 0, "title": "Sonar 0.2.1",
 "notes": "What’s new", "ipa_url": "https://try-sonar.ru/downloads/beta/ios-build-760/Sonar.ipa",
 "url": "https://try-sonar.ru/#download"}
```

**«Что нового» по разделам (`sections`).** `notes` — по-прежнему одна строка текста. Если в тексте есть заголовки разделов
(«Добавлено:», «Изменено:», «Исправлено:», «Удалено:»; англ. Added / Changed / Fixed / Removed, без учёта регистра, двоеточие необязательно),
сервер добавляет рядом поле `sections` — `{"added": [...], "changed": [...], "fixed": [...], "removed": [...]}`
(`builds.split_notes`; «Удалено» / «Удалённое» / «Убрано» / «Убраны» / Removed / Removals — с 2026-12-12).
Пункты — строки списка без маркера (`•`, `-`, `—`, `*`, `1.`); тематические блоки поста до первого раздела идут в `changed`
по строке на блок («Заголовок: описание»); HTML Telegram и `<tg-emoji>` срезаются; пустые разделы не возвращаются. Нет заголовков
(список коммитов CI, одна строка) — поля `sections` нет, клиент разбирает `notes` сам. У `windows/<канал>.json` и
`ios/<канал>.json` — на языке запроса; у `/api/builds/site` — `sections: {"<язык>": {...}}` только для языков с заголовками.

**Версии на сайте (решение владельца 2026-12-06).** На сайте можно выбрать версию для скачивания (0.3.0, 0.3.2, 0.4.0 …);
какие видны — решает владелец в админке «Сборки» (кнопка «Показывать на сайте» / «Скрыть с сайта», колонка `builds.on_site`).
Текущая релизная сборка каждой платформы видна всегда, без флага. Отдаются только `channel = release`, не отозванные и
**для всех** (сборки с аудиторией, процентом людей или для Deep на сайт не попадают); `beta` и `dev` — никогда. Сверху новые (по дате выпуска у ПК, по номеру
сборки у iPhone). `published_at` — мс Unix; `notes` — «Что нового» как хранится (`ru` и `en` есть всегда, остальные языки — если
владелец их заполнил); `url` — тот же адрес файла, что в ответах обновлений (`/downloads/release/<тег>/<файл>`); `current` — это
текущая релизная сборка платформы (она же `/downloads/release/<файл>`); `channel` — канал сборки. Нечего показывать — пустой список платформы. Платформ три — `windows`, `ios`, `android` (A8; Android —
файл `Sonar.apk`).
`channels` — каналы зрителя от старшего к младшему (гость — `["release"]`). Вошедшему на сайте с бетой или dev в начало
списка платформы добавлена текущая сборка каждого его закрытого канала (`channel: "dev"`/`"beta"`, `current: true`; так же,
как её отдаёт лента обновлений этому человеку). Главная сайта показывает только `channel: "release"`, вкладка «Скачать»
кабинета — переключатель канала (ревью Э11).

```json
// GET /api/builds/site
{"windows": [
   {"tag": "windows-v0.4.0", "version": "0.4.0", "published_at": 1765000000000, "size": 18874368,
    "notes": {"ru": "Что нового", "en": "What’s new", "uk": "Що нового"},
    "url": "https://try-sonar.ru/downloads/release/windows-v0.4.0/Sonar-setup.exe", "current": true, "channel": "release"},
   {"tag": "windows-v0.3.2", "version": "0.3.2", "published_at": 1764000000000, "size": 18700000,
    "notes": {"ru": "…", "en": "…"},
    "url": "https://try-sonar.ru/downloads/release/windows-v0.3.2/Sonar-setup.exe", "current": false, "channel": "release"}],
 "ios": [
   {"tag": "ios-build-751", "version": "0.2.0", "published_at": 1765000000000, "size": 9000000,
    "notes": {"ru": "…", "en": "…"},
    "url": "https://try-sonar.ru/downloads/release/ios-build-751/Sonar.ipa", "current": true, "channel": "release"}],
 "android": [],
 "channels": ["release"]}
```

**История для «Что нового» и «Архива версий» (2026-12-06).** `GET /api/updates/<windows|ios|android>/history` — сборки платформы
новее `since` и не новее текущей для канала, без отозванных и без закрытых от этого человека (аудитория, процент, Deep — сборка для Deep видна только тому, у кого Deep сейчас действует, бета не из
`SONAR_BETA_USERS`). Без авторизации, как соседние ответы; сессия (`Authorization: Bearer`) нужна только для беты и закрытых
сборок. Новые сверху, не больше 50. Параметры:

- `since` — установленная версия клиента: ПК `0.3.12`, iPhone и Android — номер сборки (`760`); нет — всё, что хранится. Неверный — 400.
- `channel` — `release` (по умолчанию) или `beta` (чужому — как релиз; бета видит и релизы, а версия, выпущенная и в бете, и в
  релизе, идёт одной записью). Заголовок `X-Sonar-Channel` перекрывает, как у `<канал>.json`. Нет такого канала или платформы — 404.
- `lang` / `X-Sonar-Lang` — язык `notes` и `sections` (нет текста на языке — английский, потом русский).

Запись: `version`, `build` (iPhone и Android — номер сборки, ПК — `null`), `published_at` (мс Unix), `notes` (текст) и, если в тексте
есть заголовки разделов, `sections` (`added` / `changed` / `fixed` / `removed`, как в ответах обновлений). Нет заголовков, но
в тексте сырые коммиты CI («- feat(ios): …», решение владельца 2026-12-12) — сервер собирает `sections` из них при ответе
(`builds.commit_sections`; хранимые `notes` не переписываются, так чинятся и старые сборки): `feat` → `added`; `fix` → `fixed`;
`perf` / `ui` / `change` и строка без типа → `changed`; `remove` / `revert` и строки, начинающиеся с «убрал… / убран(о|ы) / удалил… / удален(о|ы) / удалён» (кроме `fix`; не «удалось», не «удалённые треки»)
→ `removed`. Выкидываются: служебные (`docs`, `test`, `chore`, `ci`, `build`, `refactor`, `style`, `[skip ci]`, слияния, «правки ревью»),
вступление «Ставится через ESign…» (не строки «- …»), коммиты чужой платформы или сервера по scope (`windows` / `pc` / `desktop`,
`ios` / `iphone`, `android`; `server`, `bot`, `site`, `admin`, `ci`, `api` — свои scope платформы остаются), повторы; первая
буква заглавная, не больше 8 пунктов в разделе, пустых разделов нет. Нечего показывать (или описание без типов коммитов,
как `changelog.json`) — поля `sections` нет, клиент показывает `notes`. Это только `history` и `/api/builds/site`
(`sections` по языкам); `<канал>.json` отдаёт `sections` только по заголовкам. Сборки, объявленные CI с этой даты (`builds.ci_notes`), хранят
описание уже с заголовками «Добавлено: / Исправлено: / Изменено: / Удалено:» (по `commit_sections` своей платформы из `tag_name`),
поэтому `sections` есть и у `<канал>.json`. Все коммиты чужие по scope — в `notes` название релиза; тег не распознан — плоский
список «- …». Релиз из бота (`bot/publishing.py`) хранит описание тем же `ci_notes`. Текст длиннее 4000 символов режется по строке. Нет сборок —
`{"items": []}`. `Cache-Control: no-cache`.

История возвращает до 50 доступных по аудитории версий, включая описания после автоматической очистки файлов.
Явно удалённые и отозванные версии в неё не входят.
Клиенты (ПК `update-core.ts` `parseServerHistory` + Rust-команда `update_history`, iPhone `ChangelogEntry.parseServerHistory` +
`UpdateChecker.loadServerHistory`) берут историю отсюда, а `changelog.json` и релизы GitHub — только если сервер не ответил или
записей нет. Общий пример для обоих тестов — `windows/src/lib/update-history.fixture.json`.

```json
// GET /api/updates/ios/history?since=751&lang=ru
{"items": [
  {"version": "0.4.2", "build": 753, "published_at": 1796515200000,
   "notes": "Добавлено:
- Друзья
Исправлено:
- Крэш", "sections": {"added": ["Друзья"], "fixed": ["Крэш"]}},
  {"version": "0.4.1", "build": 752, "published_at": 1796428800000, "notes": "- Вкладки
- Плеер"}]}
```

`changelog.json` («Архив версий») клиенты читают с `raw.githubusercontent.com/folzy1092/Sonar/main/updates/` только как запасной путь.

## 10. Пульт: iPhone управляет Sonar на ПК (локальная сеть, этап 13 NEXT_PROMPT)

Телефон — только пульт: звук играет на ПК и **не передаётся**. Сейчас — напрямую по Wi-Fi, без сервера.
ПК: `windows/src-tauri/src/remote/` (`protocol.rs` — разбор и сборка, `server.rs` — WebSocket, `mdns.rs`,
`pairing.rs`, `devices.rs`), интерфейс — `lib/remote.svelte.ts` + `lib/remote-core.ts`, «Система → Пульт»
(`remote.enabled`, по умолч. выключен). iPhone: `ios/Sonar/Core/Remote/` (`RemoteProtocol.swift`,
`RemoteBrowser.swift`, `RemoteConnection.swift`), `Playback/RemoteControl.swift`, лист «Где играть»
(`Features/Player/DevicePickerSheet.swift`).

**Где найти ПК.** WebSocket (`ws://`, текстовые кадры, до 64 КБ) на `0.0.0.0:53120`; порт занят — любой
свободный (его объявляет mDNS и пишет QR). Bonjour/mDNS: служба `_sonar._tcp`, TXT — `id` (id ПК, постоянный),
`v` (версия протокола), `name` (имя ПК). Другая `v` или нет `id` — телефон ПК не показывает. iPhone: в
Info.plist `NSLocalNetworkUsageDescription` и `NSBonjourServices: [_sonar._tcp]`.

**Привязка.** На ПК «Привязать iPhone» — 6-значный код (живёт 5 мин, 5 попыток) и QR со ссылкой
`sonar://remote/pair?pc=<id ПК>&name=<имя>&host=<IP ПК>&port=<порт>&code=<код>` (системная камера открывает
Sonar). Телефон шлёт `pair` с кодом → ПК отвечает `paired` с ключом устройства (base64url, 43 символа,
показывается **один раз**): телефон кладёт его в Связку ключей (`sonar.remote` / `key.<id ПК>`), ПК — только
хэш в keyring. Дальше вход — `hello` с ключом. Устройств — до 16; «Отвязать» на ПК шлёт телефону `bye`
`unpaired` и закрывает связь. Ключи и коды не пишутся в журнал.

**Конверт** — каждое сообщение в обе стороны:

```json
{"v": 1, "type": "seek", "id": "i7", "re": "pc12", "body": {"ms": 61000}}
```

`v` — версия протокола (несовместимая правка → новая), `type` — что это, `id` — номер у отправителя (до 64
символов), `re` — на какое сообщение ответ (необязательно), `body` — объект (пустое тело можно не слать).
Неизвестные поля пропускаются — новые поля можно добавлять без новой `v`.

**Телефон → ПК**

| `type` | `body` | Ответ ПК |
|---|---|---|
| `hello` | `{device: {id, name}, key}` — `id` 1–64 `[A-Za-z0-9-_.]` (UUID телефона), `name` до 64 знаков | `welcome {pc: {id, name}, features?}`, следом последний `state` |
| `pair` | `{device: {id, name}, code: "123456"}` | `paired {pc: {id, name}, key, features?}`, следом `state` |
| `ping` | — | `pong` (связь без сообщений 60 с ПК закрывает; телефон пингует раз в 20 с) |
| `toggle` / `next` / `prev` | — | — (новый `state`) |
| `seek` | `{ms}` — от начала трека, ≥ 0 | — |
| `volume` | `{value}` — 0…1 | — |
| `like` | `{ref?, value?}` — нет `ref` — текущий трек ПК; нет `value` — переключить | — |
| `play` | `{wave: true}` — «Моя волна» ПК, или `{wave: false, ref, track?}` — сыграть трек | — |
| `queue_add` | `{ref, track?, next}` — `next: true` — следующим, иначе в конец | — |
| `queue_play_index` | `{index}` — номер в `queue` последнего `state` (0 — ближайший, < 50) | — |
| `queue_cycle_repeat` / `queue_toggle_shuffle` | без тела (допустим пустой объект) | обычный `state` с действительными режимами ПК |

`ref` — только трек (`sc:` / `ym:` / … из реестра «Префиксы ref»). `track` (Track из §3) телефон прикладывает,
чтобы ПК сыграл трек, которого нет в его кэше; `track.ref` должен совпадать с `ref`. Список треков (альбом,
плейлист) телефон отправляет как `play` первого и до 49 `queue_add` следом — ПК выполняет команды строго
по очереди. До входа (`hello` / `pair`) ПК принимает только `hello`, `pair`, `ping`; на остальное —
`error not_paired`. Без входа за 90 с связь закрывается.

**Совместимость режимов очереди.** Только успешно привязанный телефон и только при активном пульте.
Новые ПК объявляют `features: ["queue_controls_v1"]` в `welcome` и `paired`; со старым ПК iPhone оставляет два значка индикаторами. Переподключение сбрасывает объявленную поддержку до нового ответа; старая версия iPhone/Android игнорирует новое поле. Версия конверта, права, формат снимка и остальные команды не меняются. ПК применяет те же действия, что экранные кнопки, iPhone не подменяет снимок предполагаемым результатом.

**Приёмка на устройствах.** На одной тестовой Wi-Fi сети: старый ПК + новый iPhone оставляют оба значка только для чтения, play/пауза работают; новый ПК + старый телефон продолжает обычное управление; новый ПК + новый iPhone дают цикл выкл./все/один и переключение перемешивания, сохраняют текущий трек, очередь и паузу, показывают ответ ПК. Проверить локальный клик на ПК, повторную привязку/отвязку и выключение пульта; после отключения команды режимов не принимаются. Проверить также VoiceOver и компактный экран. Это отдельная приёмка, не выполненная юнит-тестами.

**ПК → телефон**

| `type` | `body` |
|---|---|
| `welcome` | `{pc: {id, name}, features?}` — ключ подошёл |
| `paired` | `{pc: {id, name}, key, features?}` |
| `state` | что играет (ниже); приходит при каждом изменении и раз в 5 с, пока играет |
| `error` | `{code}` — в `re` id сообщения, которое не принято |
| `pong` | — |
| `bye` | `{reason}` — `unpaired` (телефон отвязали, ключ больше не подходит) или `disabled` (пульт на ПК выключили); связь закрывается |

`state.body`:

```json
{"track": {"ref": "sc:1", "title": "…", "artist": "…", "artists": [], "duration_ms": 180000, "cover_url": "…"},
 "position_ms": 30000, "position_at": 1763400000000, "duration_ms": 180000, "playing": true,
 "volume": 0.8, "repeat": "off", "shuffle": false, "liked": true,
 "queue": [/* до 50 Track — «Далее» */], "context_title": "Любимые",
 "device": {"id": "pc_…", "name": "Folzy-PC", "kind": "pc"}}
```

`track: null` — на ПК ничего не играет. `repeat`: `off` / `all` / `one`. `position_at` — часы ПК (мс),
телефон их не использует: двигает позицию сам от момента получения, пока `playing`. Чего нет или что не
разобралось — по умолчанию (битый трек в `queue` пропускается, громкость зажимается в 0…1).

**Коды `error`**

| `code` | Когда |
|---|---|
| `bad_json` | не JSON, нет `v` / `type` |
| `bad_version` | другая `v` |
| `unknown_type` | неизвестный `type` |
| `bad_body` | тело не подходит к типу (нет `ms`, чужой `ref`, `track.ref` ≠ `ref`, `index` ≥ 50…) |
| `not_paired` | ключ не подошёл (телефон стирает его и просит код) или команда до входа |
| `no_code` | на ПК сейчас не открыт код привязки |
| `code_expired` | код старше 5 минут |
| `bad_code` | код не тот (попытки ещё есть) |
| `code_burned` | 5 неверных попыток — код сгорел, нужен новый |
| `already_paired` | `hello` / `pair` в уже вошедшей связи |
| `too_big` | сообщение длиннее предела своего типа |
| `offline` / `server_sync` / `sync_failed` | только синк — см. «Синк по Wi‑Fi» ниже |

**Синк по Wi‑Fi, пока нет сервера** (2026-11-25, `remote/sync_hub.rs` + `store/hub.rs`). По той же связи
пульта привязанный телефон синкается с ПК: ПК отвечает ему как сервер из §6, теми же телами. Работает, только
пока на ПК **не** вошли в аккаунт Sonar (с 2026-11-25 адрес сервера по умолчанию — `try-sonar.ru/api`): иначе ответ `error server_sync` и телефон идёт на сервер.

| телефон → ПК | `body` | ПК → телефон (тот же `type`, в `re` — id запроса) |
|---|---|---|
| `sync_push` | `{ops: [{op_id, type, key, value \| null, client_ts}]}` — до 500 | `{rev, applied: [op_id]}` — как `POST /sync/push` |
| `sync_pull` | `{since}` (нет — 0) | `{rev, changes: [{type, key, value \| null, rev}], more}` |

- `type` операции — `like`, `playlist`, `playlist_item`, `setting`, `dislike`, `track_pref`, `wave_event`; чужой — `bad_body`.
- Правила те же, что у сервера: глобальный `rev`, повторный `op_id` в `applied`, но не применяется второй раз,
  настройки — «побеждает позднее» по `client_ts` (время из будущего считается временем хаба, как на сервере),
  проигравшая настройка тоже подтверждается.
- `sync_pull` отдаёт не больше ~512 КБ изменений за раз; `more: true` — просить ещё с полученного `rev`.
- Сообщения синка — до 4 МБ (остальные типы по-прежнему до 64 КБ, больше — `too_big`).
- ПК — такой же участник: перед ответом на `sync_pull` он отдаёт хабу своё, после `sync_push` забирает
  телефонное в свою библиотеку и шлёт окну событие `sync-applied` (Медиатека и настройки перечитываются).
- Прослушиваний (`plays`) по Wi‑Fi нет — `unknown_type`: переслать их на сервер ПК не может.
- iPhone (`Core/Remote/RemoteSync.swift` + `LANSyncTransport.swift`) шлёт только `sync_push` / `sync_pull`: прослушивания копятся на телефоне и уйдут на сервер, когда он появится (иначе ПК пришлось бы
  пересылать их дальше). Синк с ПК включается сам после привязки кодом и только если нет сервера и не офлайн;
  смена стороны (ПК ⇄ сервер) отправляет всё заново, `rev` у сервера и хаба свои. Сообщение синка телефон
  принимает до 1 МБ, `sync_pull` — не больше 200 страниц за раз.
- Свои плейлисты (`playlist` + `playlist_item`) iPhone применяет с 2026-11-25 (`Core/Sync/PlaylistSync.swift` →
  `PlaylistStore`): вся пачка `pull` пересобирает плейлист из журнала разом, элемент без своего плейлиста ждёт
  его «чужим». Id элемента, добавленного на телефоне, — `pi_` + FNV-1a от `<playlist_id>|<ref>`; позиции — дробные,
  известные не меняются (перенос одного трека — одна строка). Дубль трека в плейлисте ПК телефон показывает один
  раз и не удаляет. Альбомы и исполнители из лайков (`like` с `kind = album | artist`) — пока «чужие».
- Коды ошибок синка: `not_paired` (телефон отвязали), `offline` (на ПК офлайн-режим — ни байта синка),
  `server_sync` (на ПК настроен сервер), `sync_failed` (база ПК не ответила — повторить позже), `too_big`.

**Перенос скачанного с ПК на телефон** (2026-12-03, ПК `remote/files.rs`, iPhone `Core/Remote/PCFileTransfer.swift` +
карточка `Features/Player/PCFilesCard.swift` в «Где играть»). По той же связи пульта телефон забирает то, что на ПК
скачано кнопкой «Скачать» (папка `<кэш>/pinned`; автокэш не отдаётся — он вытесняется в любой момент). Работает и
когда ПК вошёл в аккаунт Sonar: файлы через сервер не ездят. Только привязанным и не в офлайне.

| телефон → ПК | `body` | ПК → телефон (в `re` — id запроса) |
|---|---|---|
| `file_list` | `{from}` — с какого номера | `file_list` `{files: [{ref, size, mime, track, stamp?}], next}` — `next: null`, если всё |
| `file_get` | `{ref, offset}` | `file_chunk` `{ref, offset, size, mime, data, done, stamp?}` — `data` в base64, до 256 КБ сырых байт |

- `file_list` режется по ~512 КБ треков на ответ; трек без файла на диске пропускается (индекс отстал от папки).
- Телефон берёт файлы по одному, кусками, и докачивает с размера своего `.part`: оборвалось — следующий раз с того же
  места. `stamp` — время изменения файла на ПК (мс; файловая система не знает — поля нет): вместе с `size` это
  отпечаток версии, телефон хранит его рядом с `.part` (`.part.print`) и докачивает только ту же версию, иначе — с нуля.
  `size` или `stamp` в куске не совпали с ожидаемыми — файл на ПК сменился, телефон начинает его заново (один раз).
  Файл больше 2 ГБ телефон не берёт. `.part` лежат в Caches телефона (tmp система чистит слишком охотно).
- Готовый файл ложится в «Скачанное» телефона (`DownloadStore.adopt`, качество «С ПК») и играет без сети; уже
  скачанное и стоящее в очереди «Скачать» не забирается.
- Коды: `not_paired`, `offline` (на ПК офлайн-режим), `not_found` (файла больше нет — телефон его пропускает),
  `bad_body` (`offset` за концом файла), `files_failed` (база или диск ПК).

**Потом — через сервер.** Конверт не зависит от транспорта: сервер Sonar будет пересылать те же сообщения
между устройствами одного аккаунта (добавит в конверт `from` / `to` — id устройств), поэтому телефон сможет
управлять ПК и не из той же сети. Привязка тогда не нужна — устройства уже знают друг друга по аккаунту.

## 5б. Тексты (сделано 2026-11-29, PACK_1 §5)

| Метод | Путь | Тело → ответ |
|---|---|---|
| GET | `/lyrics/{ref}` | свой текст трека: `{ref, synced, text, source: "sonar", updated_at}` или `404 not_found` |
| POST | `/lyrics/misses` | `{misses: [{ref, artist, title}]}` (до 50) → `{accepted: n}` |
| GET | `/lyrics/rules` | правила разбора перезаливов, без входа: `{dash_artists, reuploaders, authors, pairs, ignore}`; `authors` — массив ников загрузивших (строки, без повторов по регистру, ≤ 100 символов), чьи заливы — оригиналы: не перезалив, показ как есть (2026-12-06); `pairs` — ref → `{artist, title, display}` (`display` — показывать трек под парой: «залил …», 2026-12-02) |
| POST | `/lyrics/translate` | `{ref, lang, lines[]}` → `{lines: [{tr, translit\|null}], same, cached}` (PACK_2 §3, 2026-11-30) |
| GET | `/public/lyrics?a=&t=&ref=` | без входа (страница трека сайта, PACK_3 §4, 2026-11-30): `{source: "sonar"\|"genius", plain}` или `404 not_found`; `a`/`t` пустые или длиннее 200 — `400 bad_request`; 30 в минуту на IP — `429 too_many`; `Cache-Control: public, max-age=3600` |

- `GET /public/lyrics` (`sonar/public_lyrics.py`): сначала свой текст «для всех» (`lyrics_overrides`, `scope = all`, LRC → без
  таймкодов) — `source: "sonar"`; потом Genius с сервера, строго по исполнителю (как `genius.rs`) — `source: "genius"`.
  Ответ и промах кэшируются в `public_lyrics_cache` (найдено — 30 дней, промах — сутки), к Genius — не больше одного запроса
  за раз (очередь — до 6 с, сам поиск — до 12 с, всё внутри 20 с ожидания сайта); промахов кэша (походов в Genius) —
  не больше 5 в минуту с одного IP, сверх — `404` без похода (весь запрос — 30 в минуту, сверх — `429`). Ответ Genius с защитой Cloudflare — `404`, строка `diag` в журнал и пауза Genius на 30 мин.
  Сайт спрашивает сервер, только если lrclib текста не дал.
- Свой текст ставит владелец в админке «Тексты» — **всем** (`scope = all`) или **только себе**; для пользователя его
  собственный важнее общего. `text` — как сохранили (LRC с таймкодами или обычный), клиент разбирает своим парсером
  (`docs/LYRICS.md`). Клиенты спрашивают его **до** lrclib → Genius (ждут не больше 2 с; сетевой сбой — 5 минут сервер про
  тексты не спрашивают), кэшируют как обычный текст (`lyrics_cache`) и не подменяют потом lrclib-ом. Текст из кэша
  (любой) раз в 6 ч на трек фоном сверяют с сервером: свой появился или поменялся — подменяют, свой сняли — ищут как
  обычно. В офлайне — только кэш. Подпись в меню текста — «Текст добавлен в Sonar». `local:` сервер не принимает.
- Промах — текст не нашёлся нигде: клиент шлёт ссылку, исполнителя и название; кто прислал, сервер не хранит. Не шлют
  для инструменталов из правил (`ignore`) и локальных файлов; счётчик — число запросов, а не людей.
- Правила — тот же формат, что `updates/lyrics-rules.json` (файл у клиентов — запасной, если сервер не ответил).
- Клиенты: ПК `src-tauri/src/lyrics/server.rs` (+ `rules.rs`), iPhone `Core/Lyrics/LyricsServer.swift`
  (`ServerFirstLyrics`, `LyricsRules.use(server:)`) — **менять в обоих местах**.
- Перевод (`server/sonar/lyrics_translate.py`, модели — цепочка `llm.py` `MODELS`, 404/400 → следующая): вход обязателен,
  `lang` — ru/en/uk/es/de/pl, до 200 строк по 300 знаков. Один запрос Groq на весь текст; пустые строки, заголовки
  «[Припев]» и русские строки при `lang = ru` не уходят (у них `tr = ""`); `same: true` — переводить нечего. `translit` —
  только CJK / кана / хангыль / арабский и кириллица при `lang` ≠ ru, uk. Кэш — по хэшу нормализованного текста; новых
  (не из кэша) — 30 в сутки на пользователя, дальше `429 translate_limit`. Нет `SONAR_GROQ_KEY` — `503 translate_off`
  (клиент до перезапуска переводит прежним путём — Google с устройства), Groq не ответил — `502 translate_failed`.
  Клиенты шлют только непустые строки: ПК `lyrics/core/translate.ts` (`compact` / `expand`) + `lyrics_translate_server`
  (ответ — в `lyrics_cache.translations`), iPhone `Core/Lyrics/LyricsTranslate.swift` (+ файлы на телефоне).

## 5в. Ссылки «Поделиться» (сделано 2026-11-29, PACK_1 §2)

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/share` | тот же объект, что в хэше длинной ссылки (`site/src/lib/share-link.ts`, `shareBody`) → `{code, url}` |
| GET | `/share/{code}` | данные для страницы трека, без входа: `{v: 1, t, a, d?, c?, src, ids, sl?, play?, by?}` или `404` |
| GET | `/t/{code}`, `/<язык>/t/{code}` | не API: страница трека сайта с Open Graph этого трека (отдаёт `web.py`) |

Публичный трек из уже открытого снимка: `GET /api/share/p/{код}/track/{ref}` отдаёт карточку только если этот ref входит в публичный снимок. Страница `/[язык/]t/{код}/{ref}` показывает её превью. Чтение не создаёт новых ссылок, не обращается к приватной библиотеке; отсутствующий ref — 404. Обычные `/t/{код}` и старые `/t/#…` сохраняются.

- Код — 7 знаков base62. Один и тот же трек от того же человека — тот же код, данные освежаются. «Тот же» — это сервис `src`
  и id на нём (`ids[src]`): когда у трека позже появляются копии на других сервисах (`ids` дополняется), код не меняется.
  Нет id выбранного сервиса — ключ как раньше (без `ids` вовсе — название + исполнитель, иначе все `ids`). Повторный share
  освежает данные слиянием: `ids` объединяются, `sl` / `play` / `c` / `d` не стираются, если их нет в новом теле, `t` и `a`
  берутся из нового. Коды, выданные до 2026-12-10 (ключом были все `ids`), сохраняются: при первом повторном share строка
  с тем же `src` и id переводится на новый ключ, код тот же (инлайн бота, `refresh=False`, данные не трогает).
  Ник (`by`) сервер берёт из сессии, телу не верит; битое и лишнее выкидывает тем же правилом, что сайт (`shares.py`).
- Превью: `og:title` «Название — Артист», `og:description` «Слушать в Sonar · сервисы», `og:image` — обложка трека
  (крупный вариант SoundCloud / Яндекса) или карточка сайта `/og/<язык>/track.png`, `twitter:card` — `summary_large_image`.
- Клиенты (ПК `lib/share.ts` `shareLinkShort`, iPhone `Core/Share/ShareLinkClient.swift`) ждут код не больше 4 с; не
  вошли, офлайн, ошибка — длинная ссылка `/t/#…`, она тоже работает. Кодек — в трёх местах + `share-link.fixture.json`.

### Плейлист и альбом по ссылке (PACK_2 §7, 2026-11-30)

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/share` | `{kind: "playlist" \| "album", name, artist?, cover?, total?, source?, tracks: [{ref, title, artist, duration_ms?, cover_url?}]}` → `{code, url}` |
| GET | `/share/p/{code}` | снимок без входа: `{v: 1, kind, name, artist?, cover?, total?, by?, tracks}` или `404 not_found` |
| GET | `/p/{code}`, `/<язык>/p/{code}` | не API: страница сайта с Open Graph снимка (`list_shares.page`, отдаёт `web.py`) |

- До 200 треков, `total` — сколько было всего (больше 200). Треки — только сервисов страницы
  трека (`shares.SERVICES`), остальное сервер выкидывает. **Живая ссылка (решение владельца 2026-12-07):** с `source` —
  id плейлиста на клиенте, клиенты шлют `pl:<id>`, 1–80 знаков `[A-Za-z0-9:_-]`, кривой сервер молча игнорирует — пара
  (человек, `source`) получает один код навсегда, каждая отправка заменяет состав, имя и обложку по той же ссылке
  (`created_at` не меняется, в лимит не идёт). Без `source` — снимок, как раньше: тот же снимок от того же человека — тот
  же код (в лимит не идёт). Новых ссылок — 20 в сутки на человека (`429 share_limit`), тело — до 256 КБ (`413 too_large`), пустой снимок — `400 bad_share`.
  `by` ставит сервер из сессии; забанен автор — снимок без ника. `GET /share/p/{code}` кэшируется `private, max-age=30`,
  так что новый состав в браузере виден до 30 секунд позже.
- Превью: `og:title` — имя (у альбома «Альбом — Артист»), `og:description` — «N треков · @ник» на языке страницы,
  `og:image` — обложка снимка или первого трека, без неё — `/og/<язык>/playlist.png`; `og:type` — `music.playlist` / `music.album`.
- Клиенты: «Поделиться» в меню плейлиста и альбома (ПК `lib/list-share.ts` + `list-share-action.ts`, iPhone
  `Core/Share/ListShare.swift` + `Features/Library/ListShareButton.swift`), правила снимка — **в обоих местах**, общий пример —
  `site/src/lib/list-share.fixture.json`. Открыть — ПК `SharedListPage.svelte`, iPhone `sonar://playlist/<код>` →
  `SharedListScreen`: предпросмотр, «Слушать», «Сохранить к себе» (свой плейлист с источником `sonar:p/<код>`; повтор — дописать в него).

## 5г. Отчёты об ошибках (сделано 2026-11-29)

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/reports` | `{caption, name, log, platform?, version?, device_id?}` → `200 {code, expires_at}`; вход не нужен |

- «Отправить лог» из приложения: `log` — текст журнала (до 2 МиБ UTF-8; JSON-тело до 4 МиБ + 16 КиБ. iOS присылает трассу только по кнопке; старые клиенты по-прежнему могут присылать меньше), `caption` —
  подпись (версия, система, устройство), `name` — имя файла (`*.log`, остальное сервер заменит на `sonar.log`). Тело целиком —
  до 1 МБ; сервер читает его по кускам и бросает на пределе, заголовку длины не верит.
- `platform`, `version`, `device_id` — необязательные строки (до 32 / 32 / 64 знаков, только печатные; лишнее сервер
  обрежет, переводы строк уберёт). Без `platform` / `device_id` сервер берёт их из сессии, если вход есть.
- Сам журнал сервер не хранит: бот пересылает файл владельцу в тему «Sonar · Отчёты» лог-группы (нет группы — в личку).
  Сервер выдаёт **код журнала** `SN-XXXXX` (5 знаков A–Z и 2–9 без похожих 0 O 1 I L; `server/sonar/log_codes.py`,
  таблица `log_codes`) и пишет в подпись: первая строка «Код SN-XXXXX», вторая — «Аккаунт: @ник · имя» (сессия в
  `Authorization`) или «Без аккаунта · <device_id или IP>», третья — «платформа · версия», дальше текст приложения; всё вместе
  до 1000 знаков. Ответ — `{code, expires_at}` (мс, срок хранения кода — 30 дней); человек называет код в поддержке, по
  нему находят сообщение с файлом. Клиенты ПК (`crashlog.rs`) и iPhone (`ReportServer.swift`) читают из ответа `code` и показывают
  его человеку («Отправить журнал»). Раньше ответ был `204` без тела.
- Отправка в Telegram упала — код не выдаётся (строка удаляется), ответ `502`, как раньше.
- Ошибки: `413 too_large`, `429 too_many` (5 отчётов в час с адреса и 40 в час со всех адресов вместе), `503 no_bot`
  (API запущен без бота), `502 not_sent` (Telegram не принял или молчит дольше 10 с — клиент ждёт 15 с, так отчёт не
  приходит дважды). На любую ошибку клиент шлёт прямо в Telegram ботом отчётов, не вышло — ПК сохраняет файл в «Загрузки»
  (`crashlog.rs`), iPhone открывает «Поделиться» (`Core/Diagnostics/ReportServer.swift`, `CrashReportCenter.swift`).
- Зачем: раньше клиент слал только напрямую в `api.telegram.org`, а он у многих закрыт — лог оставался в «Загрузках».

## 5д. Наушники AutoEq (сделано 2026-11-30, PACK_2 §2)

Без входа, лимит на IP — общий для `/api` и 20 коррекций в минуту. Источник — `results/README.md` репо
`jaakkopasanen/AutoEq` (рекомендованный результат на модель, ≈ 6 тыс.), указатель обновляется раз в сутки
(`server/sonar/autoeq.py`, `data/autoeq/index.json`), разобранные коррекции — кэш `data/autoeq/cache/` ≤ 2 МБ.

- `GET /eq/headphones?q=hd 650` → `{items: [{id, name, source, form}]}` — до 30, все слова запроса в названии, без регистра;
  `form` — `over-ear` · `in-ear` · `earbud`; `q` длиннее 80 — `400 bad_query`; указателя нет и GitHub не ответил —
  `503 eq_unavailable`.
- `GET /eq/headphones/{id}` (`id` — 12 hex) → `{id, name, source, form, preamp_db, filters: [{type: PK|LSC|HSC, fc, q, gain_db}]}`
  (`Cache-Control: public, max-age=86400`); нет такой — `404`; файл не скачался или не разобрался — `502 eq_upstream`.

## 5е. Данные для обучения Mix и сведения (сделано на сервере 2026-12-13, RELEASE_1.0 §Д)

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/telemetry/daily` | сводка за день (ниже) → `204`; нужна сессия (`Authorization: Bearer`) |

Раз в сутки клиент шлёт одну обезличенную сводку (настройка `privacy.improve_mix`, по умолчанию вкл; выключили —
не собирает и не шлёт). Тело — несжатый JSON до 256 КБ (без `Content-Encoding`), схема строгая: любое лишнее поле — `422`.

```
{ "v": 1, "platform": "windows"|"ios"|"android", "app_version": "0.6.387",   // ≤ 32 знаков: буквы, цифры, . _ + -
  "day": "2026-12-12",           // YYYY-MM-DD, не в будущем (UTC+1 день запаса) и не старше 7 дней
  "mix": { "modes": { "<режим>": {"served": 0, "skipped": 0, "finished": 0} },          // ≤ 16, ключ [a-z0-9_-]{1,32}
           "tracks": [ {"mode", "outcome": "skip"|"finish"|"partial", "bpm": >0..400|null, "key": "8A"|null,
                        "genre": ≤32 знаков|null, "source": "sc"|"ym"|"yt"|"sp"|"local"|"other"} ] },   // ≤ 500
  "blend": [ {"kind": [a-z0-9_-]{1,32}, "len_s": 0..120, "beatmatch": bool, "bpm_a", "bpm_b": >0..400|null,
              "key_a", "key_b": Camelot 1A..12B|null, "pitch_shift": -12..12, "rating": 1|-1|null, "fallback": bool} ] }  // ≤ 300
```

`mix` и `blend` (и `mix.modes`, `mix.tracks`) можно не слать или слать `null` — будут пустыми. skipped — пропущено до 30 с, finished — дослушано (≥ 90 % или до конца),
partial — пропуск после 30 с. Правила клиентов (одни на все платформы, ПК — `windows/src/lib/telemetry.ts`):
finish — прослушано ≥ 90 % длины; трек сменился сам, без пропуска, — дослушан уже с 80 % (сведение и кроссфейд режут конец
раньше); длина неизвестна — finish с 150 с, иначе до 30 с skip, после — partial. Клиент шлёт дни не старше 6 суток (граница
сервера считается по UTC, на краю локальная дата может не пройти). Названий, id треков, ссылок и логина в сводке нет.

У сведения `len_s` — рассчитанная длина плана в секундах (`bars * 240 / tempoA`), не замер
слышимого наложения. При `fallback=true` строка описывает резервный сценарий: если план уже был
выбран, его `kind` и `len_s` могут сохраниться; без плана это `kind=none` и `len_s=0`.
Не включайте такие строки в выборку успешных сведений. Даже при `fallback=false` длина остаётся плановой.

- Сервер **не хранит user_id и IP** (`docs/DB.md` «Данные для обучения»): таблица `telemetry_daily` — день, платформа,
  версия, время приёма (округлено до начала суток UTC), сводка. Повтор того же дня с того же устройства (аккаунт + устройство
  сессии) — `204` без записи (HMAC в памяти процесса); ПК и iPhone одного аккаунта пишутся оба. IP и User-Agent запроса
  в журнал доступа не попадают (`QUIET` в `web.py`).
  Пустая сводка — `204` без записи. Хранение — 30 дней, чистка в `prune_loop`.
- Ошибки: `400 bad_json` (не JSON), `401 unauthorized`, `413 too_large` (больше 256 КБ), `422 invalid_summary`
  (`message` — путь и причина первого неверного поля), `429 too_many` (10 запросов в час на аккаунт, `Retry-After: 3600`).
- Выгрузка для владельца — админка, страница «Журнал»: `GET /admin/telemetry/mix.csv` (строка на трек, `row` = `track`, и
  строка на режим дня, `row` = `mode`: day, platform, app_version, row, mode, outcome, bpm, key, genre, source, served,
  skipped, finished) и `GET /admin/telemetry/blend.csv` (строка на переход: day, platform, app_version, kind, len_s,
  beatmatch, bpm_a, bpm_b, key_a, key_b, pitch_shift, rating, fallback). За 30 дней, UTF-8 с BOM, строки с «=», «+»,
  «-», «@» в начале защищены апострофом (числа — как есть).

## 5ж. Наблюдения запуска (контракт v2)

`POST /api/telemetry/launches` отделён от ручных `/reports` и прежнего `/telemetry/daily`. Приём выключен по умолчанию; без `SONAR_LAUNCH_TELEMETRY_ENABLED=1` и отдельного `SONAR_LAUNCH_TELEMETRY_HMAC_KEY` длиной не менее 32 байт возвращается `503`. Значение ключа в документации и репозитории не указывается. Метод требует действительную сессию устройства. Клиенты отправляют события только при включённой настройке «Статистика запусков и сбоев» (`system.reliability_consent`, по умолчанию выключена), при входе в аккаунт и вне офлайн-режима. Выключение согласия стирает локальную очередь. Ручной отчёт о проблеме от этой настройки не зависит.

**Тело.** `{v: 2, events: [...]}`, от 1 до 50 событий, не больше 32 КиБ (проверяется по `Content-Length` до чтения и по фактическому телу) — иначе `413`. Неверный конверт (не объект, другой `v`, пустой или длинный список) — `422`. Событие — объект только со следующими полями, лишние поля отклоняют событие:

| Поле | Значение |
|---|---|
| `event_id`, `observation_id` | случайный UUID v4 в каноническом виде; наблюдение — один запуск процесса |
| `kind` | `start`, `clean` (штатное завершение) или `crash` (подтверждённый сбой) |
| `occurred_at`, `observation_started_at` | Unix-миллисекунды; у `start` они равны |
| `platform` | `windows`, `ios`, `android` |
| `app_version` | `X.Y[.Z[.W]]` из цифр |
| `build_id` | номер сборки из цифр: iOS — `CFBundleVersion`, Android — `versionCode`, Windows — номер CI-сборки `N` из `X.Y.Z+N`. Локальная сборка без номера события не собирает |
| `channel` | `release`, `beta`, `dev` |
| `os_major` | Windows: `11` при номере сборки ОС ≥ 22000, иначе `10` (старше — фактическая основная версия); iOS: `operatingSystemVersion.majorVersion`; Android: целая часть `Build.VERSION.RELEASE`, при ошибке разбора `0` |
| `device_family` | `windows_pc`; `iphone` или `ipad`; `android_phone` или `android_tablet` (наименьшая сторона ≥ 600 dp); иначе `other`. Должно соответствовать платформе |
| `category`, `fingerprint` | только для `crash`, иначе отсутствуют или `null` |

**Категории сбоя.** `native` — сигнал или исключение ОС в нативном коде (iOS: сигнал из `crash.marker`; Android: `REASON_CRASH_NATIVE`; Windows: аварийное завершение без паники Rust); `managed` — необработанное исключение среды (Rust `panic` в главном потоке, Swift/ObjC `NSException`, Kotlin/Java `Throwable`; Android `REASON_CRASH`); `fatal` — зависание или принудительное снятие системой за нарушение (Android `REASON_ANR`, `REASON_EXCESSIVE_RESOURCE_USAGE`, `REASON_INITIALIZATION_FAILURE`; iOS watchdog из MetricKit); `other` — прочий подтверждённый сбой (iOS: `MXCrashDiagnostic` без сигнала и исключения). Сигнальные сбои и исключения из MetricKit iOS не учитывает: их уже ловит `crash.marker`, иначе один сбой попадал бы в чужое открытое наблюдение.

**Отпечаток.** `fingerprint = sha256_hex(utf8("v1|<platform>|<category>|<type>|<frame1>|…|<frameN>"))`, где `type` — имя сигнала (`SIGSEGV`), класс исключения (`java.lang.IllegalStateException`, `NSInvalidArgumentException`) или `panic`; Android без маркера — имя причины завершения (`CRASH`, `CRASH_NATIVE`, `ANR`, `EXCESSIVE_RESOURCE_USAGE`, `INITIALIZATION_FAILURE`); кадры — до пяти верхних кадров собственного кода как `модуль::функция` (для паники Rust — путь исходника внутри крейта без номера строки, например `src/player/queue.rs`). Запрещено включать текст сообщения, адреса, смещения, номера строк, абсолютные пути, имена пользователей и данные запросов. Кадров нет — строка заканчивается на `|<type>|`.

**Исходы.** Windows: `clean` — `RunEvent::Exit`, `crash` — маркер из обработчика паники главного потока (паника в фоновой задаче процесс не роняет и сбоем не считается), иначе исход неизвестен. iOS: `crash` — `crash.marker` или поздний `MXCrashDiagnostic` (сторож и прочие сбои без маркера) для последнего открытого наблюдения той же сборки; `clean` — `willTerminate` либо уход в фон без маркера сбоя до завершения процесса системой (ограничение: снятие системой в фоне считается штатным); процесс, запущенный системой в фоне, сразу помечается `clean`, возврат на передний план снимает отметку. Android (API 30+): по `getHistoricalProcessExitReasons` при следующем запуске — `REASON_CRASH`, `REASON_CRASH_NATIVE`, `REASON_ANR`, `REASON_EXCESSIVE_RESOURCE_USAGE`, `REASON_INITIALIZATION_FAILURE` → `crash`; `REASON_EXIT_SELF`, `REASON_USER_REQUESTED`, `REASON_USER_STOPPED`, `REASON_LOW_MEMORY`, `REASON_FREEZER`, `REASON_PACKAGE_UPDATED`, `REASON_PACKAGE_STATE_CHANGE`, `REASON_PERMISSION_CHANGE`, `REASON_DEPENDENCY_DIED` → `clean`; прочие → без исхода. До API 30 исходов нет вовсе: без причин завершения нельзя отличить штатный выход, а одни сбои по маркеру занизили бы долю запусков без сбоев. Такие наблюдения считаются «неизвестно». Отсутствие повторного запуска после сбоя оставляет наблюдение без исхода: панель показывает такие наблюдения как «ожидают» (до 7 суток после старта) и «неизвестно» (после).

**Сроки.** Исход допускается не позже 7 суток после старта; каждое событие — не позже 14 суток после `observation_started_at` и не позже текущего времени плюс 5 минут. Клиент хранит до 100 событий не дольше 14 суток; при переполнении удаляется самое старое наблюдение целиком, наблюдения со сбоем — последними. Незакрытые наблюдения клиент держит до 7 суток, чтобы принять поздний отчёт о сбое.

**Ответ.** `200 {"accepted": n, "rejected": ["event_id", …]}`. Каждое событие проверяется отдельно: неверная схема, сборка, которой нет среди выпущенных для этой платформы и канала, время вне окна, конфликт с уже принятым событием того же `event_id` или вторым исходом наблюдения — событие попадает в `rejected` (при нечитаемом `event_id` — его позиция в виде `"#<index>"`). Повтор с тем же содержимым считается принятым. Превышение суточного лимита установки (200 стартов и 200 исходов в UTC-сутки на псевдоним) принимается и отбрасывается без записи, чтобы зацикленный клиент не повторял отправку. `429` — лимит запросов аккаунта (60 в час), `503` — приём выключен. Клиент удаляет из очереди все отправленные события после `200`, `413` и `422`, оставляет их после `429`, `5xx` и сетевых ошибок.

Сборку другого канала (человек сменил канал обновлений, а стоит ещё старая бета) сервер отклоняет: это потеря части данных, а не их порча.

**Псевдоним установки.** Клиент никакого идентификатора установки не присылает. Сервер вычисляет HMAC от ключа, случайной соли 14-дневной эпохи старта (таблица `telemetry_launch_salts`), аккаунта и устройства проверенной сессии, платформы, сборки и канала. Соль удаляется, когда все дни эпохи свёрнуты в агрегаты; после этого псевдоним не восстанавливается даже при известном ключе. Номера аккаунта и устройства в таблицы наблюдений не записываются. Псевдоним не подтверждает физическую уникальность устройства.

**Хранение.** Сырые события — до закрытия UTC-дня старта через 14 суток (не дольше 15 суток), затем атомарное сворачивание в суточные агрегаты на 90 суток; подробности в [DB.md](DB.md). Чистка — по расписанию и не чаще раза в час при приёме. Панель владельца — страница админки `launch-stats` (`launch_stats.html`): фильтры, сбои, затронутые установки, доля запусков без сбоев с числителем и знаменателем, ожидающие и неизвестные исходы, динамика, новые группы отпечатков; группы меньше 3 установок или 5 событий объединяются в «прочее». Гость панель не видит.

Отмена — выключить `SONAR_LAUNCH_TELEMETRY_ENABLED` и перезапустить сервер: клиенты получают `503` и хранят очередь не дольше 14 суток; принятые данные удаляются плановой чисткой.

## 5з. Клипы (1.2.0, SONAR_1_2_0 §3; `server/sonar/clips.py`, `api/clips.py`)

| Метод | Путь | Тело → ответ |
|---|---|---|
| POST | `/clips/search` | `{title, artists[], duration_ms?}` → `{items: [{id, title, channel, duration_s, category\|null, embeddable: true, syndicated: true}], cached}` |

- Вход обязателен (`401`). В теле — только `title` (1–200 знаков), `artists` (до 8 по 100 знаков) и `duration_ms`
  (0…6 ч); любое другое поле — пути, история, токены, текст песни — `400 bad_request`. Клиент шлёт запрос только по
  явному включению режима «Клипы» (и на следующий трек, пока режим включён и экран открыт), в офлайне не шлёт.
- Если действует флаг `clips`, сессия Windows получает `403 clip_search_disabled`: без чтения кэша, записей в лимит
  или запроса к YouTube. Срок и снятие флага применяются к серверному поиску сразу, мобильные сессии не затронуты.
- Сервер делает один `search.list` YouTube Data API v3 (`type=video`, `videoEmbeddable=true`, `videoSyndicated=true`,
  до 8 результатов; строка — до трёх исполнителей и название) и один пакетный `videos.list`
  (`part=contentDetails,status,snippet`) на все найденные id. Наружу — только `embeddable` и `public` ролики с известной
  длительностью, без эфиров; порядок — как у поиска. Баллы и выбор клипа считает клиент (`windows/src/lib/clips/match.ts`).
- Кэш в памяти процесса по нормализованному запросу (регистр, Unicode, пробелы, кавычки, тире) — 6 ч, до 500 запросов;
  одинаковые запросы, пока первый идёт, ждут его и в лимит не считаются; ответ попадает в кэш, даже если все ждавшие
  отключились. Ответ из кэша — `cached: true`, в лимит не считается. Походов в YouTube — не больше 10 в минуту и 30 в
  сутки на пользователя (сверх — `429 clip_search_limit`) и не больше 80 в сутки на весь сервер (сверх —
  `503 clip_search_quota`). После ответа YouTube «квота кончилась» сервер до её сброса (полночь по Тихоокеанскому
  времени) в YouTube не ходит и сразу отвечает `503 clip_search_quota`.
- Ключ — `SONAR_YOUTUBE_API_KEY` в `.env` сервера. Нет ключа или YouTube его не принял — `503 clip_search_unconfigured`
  (Windows пробует гостевой каталог YouTube Music); квота кончилась (`quotaExceeded`,
  `dailyLimitExceeded`) — `503 clip_search_quota`; сеть, 5xx или кривой ответ YouTube — `502 clip_search_unavailable`.
  Ошибки не кэшируются.
- Клиент ПК: `clip_search` в `src-tauri/src/commands.rs` (код ошибки `clip_search_*` уходит во фронт как есть),
  `windows/src/lib/clips/session.svelte.ts`. [Гостевой поиск на Windows](WINDOWS_CLIP_SEARCH_WITHOUT_KEY.md).

## 11. Админка (сделано 2026-11-22, адрес скрыт 2026-12-07)

Серверные HTML-страницы (FastAPI + Jinja, без JS), не JSON API. Живут только на хосте `SONAR_ADMIN_HOST` и под путём
`/<SONAR_ADMIN_PATH>/…` (≥ 16 символов, из `.env`; нет хоста или пути — админка выключена, всё остальное — обычная 404 сайта).
Ниже пути даны от этой базы: `GET /<SONAR_ADMIN_PATH>/` — дашборд (`?p=today|7|30|90` или
`?p=custom&from=YYYY-MM-DD&to=YYYY-MM-DD`, не больше 367 дней), `GET …/users` (`?q=&f=all|active7|subscribed|no_sub|tg|no_tg|banned&sort=new|old|seen|number&page=`),
`GET …/users/{id}`, `POST …/users/{id}/{ban|unban|login|sub}`, `GET|POST …/settings`, `GET …/audit`,
`GET|POST …/login`, `POST …/logout`, `GET|POST …/password`, «Тексты» — `GET …/lyrics`
(`?tab=popular|misses|ignored|rules&days=7|30&page=`), `GET|POST …/lyrics/{ref}` (предпросмотр / сохранение:
текст, файл `.lrc`/`.txt` до 256 КБ или ID lrclib; кому — всем или себе), `POST …/lyrics/{ref}/{remove|pair|instrumental}`,
`POST …/lyrics/miss/{ignore|unignore|forget}`, `POST …/lyrics/rules`. Корень поддомена админку не показывает.
Все POST — с CSRF-токеном формы; сессия — cookie `sonar_admin` (httpOnly, SameSite=Strict, Secure за
HTTPS, 12 ч). Подробно — `docs/ADMIN.md` §0–0б.

## 12. Диагностика (2026-11-26, `docs/SERVER_DIAG.md`)

Без авторизации, оба ответа с `Cache-Control: no-store`, адресов клиентов в них нет (`sonar/api/diag.py`).

- `GET /diag` → `{ "version": "<8 знаков коммита>", "uptime_s": int, "loop_lag": { "max_ms": int, "p95_ms": int,
  "samples": int }, "rss_mb": float, "requests_per_min": int }` — отставание event loop за 5 минут (таймер раз в секунду),
  память процесса, HTTP-запросов за последнюю минуту.
- `GET /diag/payload?kb=N` (`N` — 0…2048, по умолчанию 1) → `text/plain`, ровно `N × 1024` байт, тело одно и то же при том же `N`
  и плохо сжимается (gzip прокси не превратит проверку в пустяк), честный `Content-Length`. В access-лог не пишется.
  Свой лимит — 90 запросов в минуту на IP поверх общего; ошибки — `400 bad_request` (кривой `kb`), `429 too_many` с `Retry-After: 60`.

Страница проверки — `GET /diag` **в корне сайта**, не под `/api`: один HTML без внешних ресурсов (CSP `default-src 'none'`),
гоняет `payload` 1…1024 КБ по три раза и 6 параллельных по 32 КБ, показывает таблицу и «Скопировать результат».
То же с компьютера — `python server/tools/diag_probe.py [адрес] [--json]`.

### Обновления macOS

Лента `/api/updates/macos/{channel}.json` и подписанный вариант `/api/updates/signed/macos/{channel}.json` используют отдельные теги `macos-vX.Y.Z+N`. Для darwin-aarch64 и darwin-x86_64 выдаётся один подписанный универсальный пакет Sonar.app.tar.gz. Номер и история учитываются отдельно от Windows.
