// Один граф модулей приложения и проверок. После обновления Vite импорт из
// браузера по голому пути может создать вторую копию модели вместо модели App.
import './screens'
import { privateSession } from '../../src/lib/private-session.svelte'
import { albumRow } from '../../src/player/continue-context'
import { playlistRows } from '../../src/player/playlist-queue'
import { watchDownloadPressure } from '../../src/lib/download-pressure.svelte'
import { settingsPanel } from '../../src/pages/settings-section.svelte'
import { hotkeys } from '../../src/lib/hotkeys.svelte'
import { api } from '../../src/lib/api'
import { library } from '../../src/lib/library.svelte'
import { router } from '../../src/app/router.svelte'
import { invalidateImportScope } from '../../src/lib/import-scope'
import { playlistMenu } from '../../src/lib/playlist-menu.svelte'
import { offline } from '../../src/lib/offline.svelte'
import { smartLists } from '../../src/lib/smart-lists.svelte'
import { blankRules } from '../../src/lib/smart'
import { eq } from '../../src/player/eq.svelte'
Object.assign(window, { listFixture: { privateSession, albumRow, playlistRows, watchDownloadPressure, eq, hotkeys, settingsPanel, api, library, router, invalidateImportScope, playlistMenu, offline, smartLists, blankRules } })
