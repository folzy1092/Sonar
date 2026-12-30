import { strict as assert } from 'node:assert'
import test from 'node:test'
import { readFileSync } from 'node:fs'

const main = new URL('../app/src/main/java/com/folzy/sonar/', import.meta.url)
const read = path => readFileSync(new URL(path, main), 'utf8')

test('track menu opens the ordinary search from the player or list, with an explicit choice', () => {
  const sheet = read('features/menus/TrackSheet.kt')
  const host = read('features/menus/TrackMenuHost.kt')
  const root = read('app/root/RootScreen.kt')
  const search = read('features/search/SearchScreen.kt')
  const row = read('ui/components/TrackRow.kt')
  assert.match(sheet, /TrackMenuAction.FindVersions -> SheetMenuRow\([\s\S]*?actions.onFindVersions/)
  assert.match(host, /onFindVersions = \{[\s\S]*?request === open[\s\S]*?open.valid\(\)[\s\S]*?ownerGeneration.value == owner && onFindVersions\(track\)/)
  assert.match(root, /onFindVersions = \{ track ->[\s\S]*?search.findVersions\(track\)[\s\S]*?playerOpen = false[\s\S]*?nav.popToRoot\(Tab.search\)[\s\S]*?chrome.select\(Tab.search\)/)
  assert.match(search, /following && !state.versionLookup/)
  assert.match(search, /!state.versionLookup && CatalogLink.onCatalogHost\(state.query\)/)
  const controller = read('features/search/SearchController.kt')
  assert.ok(controller.indexOf('if (s.versionLookup && (!hasVersionService(s)') < controller.indexOf('if (com.folzy.sonar.core.providers.CatalogLink.onCatalogHost(text))'))
  assert.match(search, /controller.openTrackResult\(state, list, index, \{ SonarApp.removedTracks.isMarked\(it\) \}\)/)
  assert.match(row, /openMenu: \(\(\) -> Unit\)\? = if \(locked\) null/)
  assert.match(row, /if \(track.explicit\) ExplicitBadge\(secondary\)/)
})

test('version search action and honest E explanation are localized', () => {
  const label = 'Найти другие версии'
  const hint = 'E — метка сервиса о нецензурной лексике. Без неё версия может быть как оригинальной, так и отредактированной.'
  for (const lang of ['en','uk','es','de','pl']) {
    const dict = JSON.parse(readFileSync(new URL(`../app/src/main/assets/i18n/${lang}.json`, import.meta.url), 'utf8'))
    assert.ok(dict[label] && dict[label] !== label)
    assert.ok(dict[hint] && dict[hint] !== hint)
  }
})
