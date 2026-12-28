import { render } from 'svelte/server'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ImportPage from '../pages/ImportPage.svelte'
import { api, type Track } from './api'
import { saveImportReport } from './export-save'
import { toast } from './toast.svelte'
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

it('10 000 позиций, два списка по 50 строк, повтор отдельно от оригинала, в отчёте только разрешённые значения', async () => {
  const { importPage, importReport, importSelection } = await import('./import')
  const tracks = Array.from({length:10000}, (_, i) => track('sp:' + i, '=PRIVATE-' + i))
  const target = track('ym:96','secret')
  importJob.state = fromResult({head:{...head,total:10000}, tracks, steps:tracks.map((_,index) =>
    index%3 === 0 ? {index, status:'found', track:target} : {index, status:'missing', track:null})})
  importJob.choose(1,track('sc:77','private alias'),importJob.revision)
  const report = importReport(importJob.state).trim().split('\r\n')
  expect(report).toHaveLength(10001)
  expect(report[1]).toBe('1,found,0,')
  expect(report[2]).toBe('2,missing,1,')
  expect(report[4]).toBe('4,found,0,1')
  expect(report.slice(1).every(row => /^\d+,(found|missing),[01],\d*$/.test(row))).toBe(true)
  expect(importSelection(importJob.state).repeats.get(9999)).toBe(0)
  expect(importSelection(importJob.state, true).ambiguous.size).toBe(3333)
  expect(importSelection(importJob.state, true).indices).toEqual([0,1])
  expect(importPage(10000,10000)).toEqual({start:9950,end:10000,total:10000})
  expect(importPage(10001,10000)).toEqual({start:10000,end:10001,total:10001})
  const page = render(ImportPage).body
  expect(page).toContain('1–50 из 10000')
  expect(page).toContain('1–50 из 6665')
  expect(page).not.toContain('PRIVATE-9999')
  expect(page).toContain('Повтор строки 1')
  expect(page).toContain('Выбрано вручную')
})

it('разделяет повтор источника и одинаковую замену для двух разных треков', async () => {
  const { importSelection } = await import('./import')
  const tracks = ['a','b','a','c'].map(ref => track('sc:'+ref,ref))
  const state = fromResult({head,tracks,steps:tracks.map((_,index) => ({
    index, status:'found', track:tracks[index===3 ? 0 : index],
  }))})
  expect(importSelection(state).indices).toEqual([0,1])
  const kept = importSelection(state,true)
  expect(kept.indices).toEqual([0,1,2])
  expect([...kept.ambiguous]).toEqual([3])
})

it('отчёт уходит в системное окно как CSV, отмена без сообщения, результат только после записи', async () => {
  settings.mirror('general.language', 'ru')
  const song = track('sc:12', 'Личное название')
  const state = fromResult({ head, tracks: [song], steps: [{ index: 0, status: 'kept', track: song }] })
  const save = vi.spyOn(api, 'exportPlaylist').mockResolvedValueOnce(null)
    .mockResolvedValueOnce('sonar-import.csv').mockRejectedValueOnce('Не удалось сохранить файл')
  const show = vi.spyOn(toast, 'show').mockImplementation(() => {})
  await saveImportReport(state)
  expect(save).toHaveBeenCalledWith('sonar-import', 'csv', 'Отчёт без личных данных (CSV)',
    'row,automatic,manual,repeat_of\r\n1,kept,0,\r\n')
  expect(show).not.toHaveBeenCalled()
  await saveImportReport(state)
  expect(show).toHaveBeenCalledWith('Сохранено: sonar-import.csv')
  await saveImportReport(state)
  expect(show).toHaveBeenLastCalledWith('Не удалось сохранить файл')
})
