import { render } from 'svelte/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ImportPage from '../pages/ImportPage.svelte'
import type { Track } from './api'
import { fromResult, importTracks, type ImportHead } from './import'
import { importJob } from './import.svelte'
import { DEFAULTS, settings } from './settings.svelte'

const head: ImportHead = {
  service: 'sc', album: false, title: 'Коллекция', owner: '', cover_url: null, total: 5, source: 'scpl:42',
}

function track(ref: string, title: string): Track {
  return { ref, title, artist: 'Автор', artists: [], album: null, duration_ms: 100000,
    cover_url: null, url: null, explicit: false, available: true }
}

beforeEach(() => {
  vi.spyOn(importJob, 'start').mockResolvedValue(undefined)
})
afterEach(() => {
  vi.restoreAllMocks()
  importJob.reset()
  settings.mirror('general.language', DEFAULTS['general.language'])
})

it('неполный список отличает число прочитанных строк от числа разных треков для переноса', () => {
  const tracks = [track('sc:1', 'Первый'), track('sc:2', 'Второй'), track('sc:1', 'Повтор')]
  importJob.state = fromResult({ head, tracks, steps: [2, 1, 0].map(index => ({ index, status: 'kept', track: tracks[index] })) })
  const page = render(ImportPage).body
  expect(page).toContain('Нашлось 3 из 5')
  expect(page).toContain('width: 60%')
  expect(page).toContain('Удалось прочитать 3 из 5 (SoundCloud).')
  expect(page).toContain('Уникальных треков — 2.')
  expect(page).not.toContain('Apple Music')
  expect(importTracks(importJob.state).map(t => t.title)).toEqual(['Первый', 'Второй'])
})

it('пустая страница с известным размером не выглядит как пустой альбом', () => {
  importJob.state = fromResult({ head: { ...head, album: true }, tracks: [], steps: [] })
  const page = render(ImportPage).body
  expect(page).toContain('Нашлось 0 из 5')
  expect(page).toContain('width: 0%')
  expect(page).toContain('Удалось прочитать 0 из 5 (SoundCloud).')
  expect(page).toMatch(/<button[^>]*type="submit"[^>]*disabled/)
})

it('при совпавших счётчиках нет предупреждения и заявления о полноте', () => {
  const item = track('sc:1', 'Один')
  importJob.state = fromResult({ head: { ...head, total: 1 }, tracks: [item], steps: [{ index: 0, status: 'kept', track: item }] })
  const page = render(ImportPage).body
  expect(page).toContain('Нашёлся 1 из 1')
  expect(page).not.toContain('Удалось прочитать')
  expect(page).not.toContain('Уникальных треков')
})

it('после остановки различает непроверенные строки и готовые совпадения', () => {
  const tracks = [track('sc:1', 'Первый'), track('sc:2', 'Второй')]
  importJob.state = fromResult({ head: { ...head, total: 2 }, tracks, steps: [{ index: 1, status: 'kept', track: tracks[1] }] })
  const page = render(ImportPage).body
  expect(page).toContain('Поиск остановлен. Проверено 1 из 2.')
  expect(page).toContain('Не проверено')
  expect(page).not.toContain('Ищу…')
  expect(importTracks(importJob.state).map(t => t.ref)).toEqual(['sc:2'])
})

it.each(['en', 'uk', 'es', 'de', 'pl'] as const)('при неполном ответе сохраняет подстановки для %s', lang => {
  settings.mirror('general.language', lang)
  const tracks = [track('sc:1', 'One'), track('sc:1', 'One'), track('sc:2', 'Two')]
  importJob.state = fromResult({ head, tracks, steps: [0, 1].map(index => ({ index, status: 'kept', track: tracks[index] })) })
  const page = render(ImportPage).body
  expect(page).toMatch(/<p[^>]*>[^<]*3[^<]*5[^<]*SoundCloud[^<]*<\/p>/)
  expect(page).not.toMatch(/\{(?:read|total|service|checked|n)\}|Поиск остановлен|Не проверено|Уникальных треков/)
})
