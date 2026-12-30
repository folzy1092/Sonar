import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'
const read = (file:string) => readFileSync(new URL('../src/'+file,import.meta.url),'utf8')
it('both paste surfaces use the same local-only card and skip resolver/import',()=>{
  const search=read('pages/SearchLink.svelte'), library=read('pages/ImportPage.svelte'), card=read('components/CatalogExternalCard.svelte')
  expect(search).toContain('if (!external && !blocked) api')
  expect(library).toContain('if (!external && !blocked) void importJob.start(link)')
  for(const surface of [search,library])expect(surface).toContain('<CatalogExternalCard link={external}')
  expect(card).toContain('onclick={open}')
  expect(card).toContain('api.openUrl(link.url)')
  expect(card).not.toMatch(/fetch\(|\.playList\(|\.resolveLink\(/)
})
