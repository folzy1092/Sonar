# VK Music: scope and documented access

As checked 2026-12-30 on Sonar main `5c5707c160edfdc6e1918de797acfa291fa832ae`.

- **Historical ownership decision:** `docs/CONTEXT.md` records VK removal on 2026-11-25 after the Kate Mobile sign-in path hit VK limits. The registry retained legacy refs for fallback, not native playback. Existing `windows/src-tauri/src/providers/links.rs` tests explicitly reject the retired VK import syntax. These are not grounds to restore that path.
- **Official VK API evidence:** the [VKCOM/vk-api-schema public repository](https://github.com/VKCOM/vk-api-schema) describes API schema 5.199. [The official audio folder contents](https://api.github.com/repos/VKCOM/vk-api-schema/contents/audio) returned HTTP 200 and only `objects.json`; [the recursive repository tree](https://api.github.com/repos/VKCOM/vk-api-schema/git/trees/master?recursive=1) returned 44 method schema files and none under audio/catalog. The raw `audio/methods.json` returned HTTP 404. [Audio object schema](https://github.com/VKCOM/vk-api-schema/blob/master/audio/objects.json) describes data structures, not authorization or callable methods. Attempts to open developer pages for audio.search/audio.get/audio.getPlaylists were inaccessible through web search. **No official production permission for Sonar to query the VK music catalog, search or read playlists was verified.**
- The absence of publicly documented methods is not a categorical claim that VK never authorizes partners. Real authorization or a documented licensed partner contract must be obtained and verified before enabling network access.

## Implemented offline metadata contract

`server/sonar/catalog_vk.py`:

| Operation | Availability |
|---|---|
| `parse_link(url)` | Recognizes unkeyed HTTPS URLs for VK playlist, album or individual track, including exact `z=audio_playlist...` overlay links. Returns canonical `Link(kind, owner_id, item_id, url)`. No network access or proof of visibility. |
| Open externally | Caller may navigate to the returned canonical `https://vk.com/...` URL. VK handles access rights. |
| `import_metadata(source, data)` | Normalizes user's authorized export/supplied list into common metadata contract. Identity, title, artist, duration in ms; no streams, no embedded authorization or arbitrary image/audio URLs. |
| `capabilities()` | Explicit metadata-only status. `catalog_search`, `catalog_import_by_link`, `authorization`, `playback` are false. |
| Remote search, live playlist fetch, account linking, audio playback | Not implemented, access unverified. |

Input source example is synthetic: `https://vk.com/music/playlist/-12_345`. A playlist metadata object has `title`, optional `owner`, `total`, `complete`, `tracks`. Each track has the canonical pair `id: "-12_67"` (or integer `owner_id` and integer `id`), `title`, `artist`, optional integer `duration_ms`. List order/duplicates preserved, up to 2,000 entries, unknown duration is zero. `complete` defaults to false and will never be inferred from input length alone; if explicitly true, `total` must equal the supplied length.

Result is `{provider,source,album,title,owner,cover_url,total,complete,tracks:[{id,title,artist,duration_ms,cover_url,url}]}`. Only known canonical external links appear. Arbitrary cover/media fields, cookies, tokens, access keys, and unrecognized URL parameters are discarded or rejected. Invalid input returns stable error codes, not the submitted URL.

This module does not claim that external links are public, that all items exist, or that a user supplied list is an authoritative catalog. It does not configure OAuth, use old third-party application credentials, scrape pages, fetch protected music, retry CAPTCHA/rate limits, download files or modify the playback registry. Synthetic tests in `server/tests/test_catalog_vk.py`; no live VK API credentials, real accounts or production deployment were used.

## Проверка 31 декабря

- Документация переехала на `dev.vk.ru`. Страницы методов `audio`, `audio.search`, `audio.getPlaylists` и `audio.getPlaylistById` показывают «404, страница не найдена». Для сравнения, `users.get` открывается.
- [Объект «Аудиозапись»](https://dev.vk.ru/ru/reference/objects/audio) описан, но это структура данных, а не разрешение на вызов.
- `api.vk.com/method/audio.search` без токена отвечает ошибкой 15 `token required`. Метод существует, но это не подтверждает доступ для сторонних приложений. Токены чужих клиентов не использовались.
- Официального пути к поиску и импорту по ссылке не найдено. Нужен письменный ответ VK о партнёрском доступе. До него остаются ссылки и локальный JSON.
