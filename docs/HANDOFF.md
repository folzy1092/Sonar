# Передача 2026-12-14 (ссылка на трек Spotify, Ctrl+K, страница артиста) → `main`

## Сделано
- **Ссылка на отдельный трек Spotify** (`open.spotify.com/track/ID`, `spotify:track:ID`) открывается карточкой трека на ПК, iPhone и Android:
  новая операция GraphQL `getTrack` (хэш `e7b1bf4e…`, из `web-player.630c22ed.js`), `trackUnion` — исполнители в `firstArtist` + `otherArtists`.
  ПК `providers/spotify_gql.rs` `track_union`, `spotify.rs` `track`, `services.rs` `resolve_link`; iPhone `SpotifyGQL.swift`; Android `SpotifyGQL.kt`
  (**менять в обоих местах**). Образец ответа снят вживую — `fixtures/spotify/track.json` (копии у iPhone и Android). YouTube Music по-прежнему «пока не открываются».
- **Ctrl+K, «Открыть ссылку»** (`lib/quick.svelte.ts`, `lib/import.ts` `isCollectionLink`): плейлист и альбом — на экран переноса, всё остальное — в Поиск
  (карточка `SearchLink`). Раньше любая ссылка уходила на перенос и трек падал с «Перенести можно только плейлист или альбом».
- **Страница артиста, ПК:** у `Album` новое поле `kind` (album / single / ep / compilation; приходит у Spotify), «Синглы и EP» отдельным разделом, дубли
  explicit / clean склеены (`lib/artist-albums.ts`, только когда `kind` известен); при сортировке «Дата выхода» / «Лайки» значение видно в строке трека
  (`TrackRow` `stat`); «Прослушивания» скрыты, если у сервиса нет чисел (Spotify), по умолчанию тогда «Дата выхода».
- **Синглы и EP на iPhone и Android** (`Album.kind`, `ArtistAlbums.swift` / `ArtistAlbums.kt`, две полки «Альбомы» и «Синглы и EP», склейка дублей; без синглов — одна полка «Альбомы и синглы»). Менять в обоих местах вместе с ПК `artist-albums.ts`.

## Открыто
- Ссылки на треки YouTube Music не открываются (на всех платформах).
- Значение сортировки в строке трека (дата, лайки) — только на ПК.
- У Spotify нет чисел прослушиваний в наших запросах (`getAlbum` их не отдаёт).
- Android: Gradle здесь не запускался (нет Java) — смотреть CI. iPhone — только лог CI.
- Не проверено живьём: путь `resolve_link` для трека Spotify с подключённым аккаунтом; вид даты в строке трека в узком окне.
- Уведомление в Telegram (`tools/notify.py`) недоступно: скрипта в репо нет.
- Чужие незакоммиченные правки в рабочей копии (не мои): `docs/ADMIN.md`, `server/sonar/builds.py`; неотслеживаемые `.agents/`, `.codex/`, `AGENTS.md`.
