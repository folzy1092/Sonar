// Быстрый лайк в строке трека (решение владельца 2026-12-08). Компонентов в тестах не монтируем —
// сторож по исходнику: ❤ есть во всех вариантах строки (альбом тоже), стоит вплотную к длительности,
// клик не запускает трек.
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

// CRLF → LF: на Windows-раннере git отдаёт исходник с CRLF, а поиск ниже ждёт «\n».
const src = readFileSync(fileURLToPath(new URL('./TrackRow.svelte', import.meta.url)), 'utf8').replace(/\r\n/g, '\n')
const markup = src.slice(0, src.indexOf('<style>'))
const css = src.slice(src.indexOf('<style>'))
const at = markup.indexOf('class="like"')
const like = markup.slice(markup.lastIndexOf('<button', at), markup.indexOf('</button>', at))

describe('❤ в строке трека', () => {
  it('кнопка не спрятана ни в одном варианте строки', () => {
    expect(at).toBeGreaterThan(0)
    // каждый {#if} правой части строки до ❤ закрыт — кнопка не внутри условия
    const end = markup.slice(markup.indexOf('<span class="end">'), at)
    expect(end.split('{#if').length).toBe(end.split('{/if}').length)
    expect(css).not.toMatch(/\.like[^{]*\{[^}]*display:\s*none/)
  })

  it('стоит вплотную к длительности: значки статуса — левее', () => {
    const dur = markup.indexOf("{#if variant === 'list'}\n      <span class=\"dur\">")
    expect(dur).toBeGreaterThan(at)
    for (const icon of ['class="src"', 'class="dl ', 'class="own"']) expect(markup.indexOf(icon)).toBeLessThan(at)
  })

  it('клик гасит всплытие и зовёт общий toggleLike, плеер не трогает', () => {
    expect(like).toMatch(/stopPropagation\(\)/)
    expect(like).toMatch(/library\.toggleLike\(track\)/)
    expect(like).not.toMatch(/player\.|onplay|activate/)
  })

  it('подпись и подсказка — через t()', () => {
    expect(like).toMatch(/aria-label=\{[^}]*t\('/)
    expect(like).toMatch(/title=\{[^}]*t\('/)
  })

  it('лайкнутое — акцентом, как в нижнем плеере; место под ❤ не схлопывается', () => {
    expect(css).toMatch(/\.like\.on \{\s*color: var\(--accent\);/)
    expect(css).toMatch(/\.like:not\(\.on\),\s*\.dots \{\s*opacity: 0;/)
  })
})
