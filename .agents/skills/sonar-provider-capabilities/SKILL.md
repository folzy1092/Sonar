---
name: sonar-provider-capabilities
description: Audit Sonar music provider capabilities or implement authorized catalog/search/import/link/playback changes. Use for Apple Music, Deezer, VK Music, Yandex original/clean versions, SoundCloud and platform source-parity requests.
---

# Sonar provider capabilities

Read relevant root `AGENTS.md` constraints. Establish the exact requested capability and current source/platform contract before editing code or marketing.

## Separate capabilities

For each platform and provider, record separately: recognize link, sign in, catalog/search, import, metadata matching, preview, authorized full playback, offline availability and current product visibility. A successful search or imported list is not proof of playback; matching an imported recording to another provider does not change the actual playback source. Check eligibility/subscriptions and licensing separately.

- Start with `docs/MAP.md` to locate provider adapters; read the current source plus `docs/SONAR_NEW_SERVICES_2026-12-30.md`, `docs/SONAR_ORIGINAL_VERSION_EXACT_PLAYBACK.md`, `docs/DEEZER_ACCESS_2026-12-30.md`, or `docs/VK_CATALOG_LIMITS.md` if relevant. Dated docs describe earlier evidence; recheck source and current official provider terms when necessary.
- For server catalog paths inspect `server/sonar/catalog_apple.py`, `catalog_deezer.py`, `catalog_vk.py` as applicable. Follow route, client state, actual provider request, error handling and source badge through all intended platforms.
- Use accepted official APIs/SDKs, permitted user-provided data and user-owned local files. Do not recover private tokens, bypass restrictions, scrape protected music or claim availability from an unverified extractor. Unknown explicit/clean metadata is unknown, not guaranteed uncensored. Preserve users' explicit alternate-version choice and exact playback source.

## Evidence and handoff

Run relevant catalog tests and client/platform contract cases on synthetic or authorized fixtures; include malformed links, capability flags, denial/network errors, alternate versions, missing metadata and source identity. Do not report untested real authentication or listening as a passed suite.

Output one compact capability matrix with supported, guarded, unavailable or unverified cells and a source/test link. List differences between code, current build and live availability; do not count unsupported services in public marketing just because icons or external links exist.
