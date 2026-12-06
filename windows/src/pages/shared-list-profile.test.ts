// Плейлист друга на экране «по ссылке» (FIXES Э5в §2, ревью): строка про «ссылку» к нему не относится,
// «показаны первые» — по `total` с сервера (а не только по `truncated`), неполный список молча не сохраняется,
// пустой плейлист — пустое состояние, а не ошибка, скрытый — своя строка. Сторож по исходнику.
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

const src = readFileSync(fileURLToPath(new URL('./SharedListPage.svelte', import.meta.url)), 'utf8')

describe('плейлист друга', () => {
  it('«В ссылке первые…» только у ссылки, своя строка — всегда, когда показано меньше, чем в плейлисте', () => {
    expect(src).toMatch(/\{#if fromProfile\}\s*\{#if cut\}[\s\S]*?Показаны первые \{shown\} из \{total\} треков[\s\S]*?\{:else if cut\}[\s\S]*?В ссылке первые/)
    expect(src).toContain('const cut = $derived(!!snap?.total && snap.total > tracks.length)')
    expect(src).not.toContain('pl.truncated')
  })

  it('total плейлиста друга — всегда счётчик сервера (не меньше числа пришедших треков)', () => {
    expect(src).toContain('total: Math.max(pl.track_count ?? 0, pl.tracks.length)')
  })

  it('«В мои плейлисты» при неполном списке спрашивает подтверждение до сохранения', () => {
    expect(src).toContain("import { confirm } from '../lib/confirm.svelte'")
    const save = src.slice(src.indexOf('async function save()'), src.indexOf('</script>'))
    expect(save).toMatch(/if \(fromProfile && cut\) \{\s*const ok = await confirm\.ask\(\{/)
    expect(save).toContain("Сохранятся только первые {shown} из {total} треков")
    expect(save).toContain("yes: t('Сохранить')")
    expect(save.indexOf('confirm.ask')).toBeLessThan(save.indexOf('saveToMine'))
    expect(save).toMatch(/if \(!ok \|\| !snap\) return/)
  })

  it('пустой плейлист друга — пустое состояние', () => {
    expect(src).toContain('emptyProfileList(data)')
    expect(src).toMatch(/\{:else if !tracks\.length\}\s*<EmptyState[^>]*Плейлист пока пуст/)
  })

  it('скрытый или удалённый плейлист друга — своя строка, а не про удалённую ссылку', () => {
    expect(src).toMatch(/\{:else if status === 'missing' && fromProfile\}\s*<EmptyState[^>]*Плейлист скрыт или удалён[\s\S]*?\{:else if status === 'missing'\}[\s\S]*?Такой ссылки нет/)
  })
})
