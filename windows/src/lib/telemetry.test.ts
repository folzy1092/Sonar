import { describe, expect, it, vi } from 'vitest'
import {
  ageDays,
  bpmOrNull,
  buildBody,
  dayKey,
  daysToSend,
  flushStore,
  isEmptyDay,
  keyName,
  MAX_BLEND,
  MAX_MODES,
  MAX_TRACKS,
  outcomeOf,
  parseStore,
  pruneStore,
  rateBlend,
  recordBlend,
  recordServed,
  recordTrackEnd,
  sourceOf,
  verdictOf,
  type BlendInput,
  type DayStore,
  type SummaryBody,
  type TrackInput,
} from './telemetry'

const DAY = '2026-12-12'
const TODAY = '2026-12-13'

const track = (over: Partial<TrackInput> = {}): TrackInput => ({
  mode: 'own',
  ref: 'sc:123',
  listenedMs: 200_000,
  durationMs: 200_000,
  skipped: false,
  bpm: 120.46,
  key: 21,
  ...over,
})
const blend = (over: Partial<BlendInput> = {}): BlendInput => ({
  kind: 'bass',
  lenSec: 8,
  beatmatch: true,
  bpmA: 120,
  bpmB: 124,
  keyA: 21,
  keyB: 2,
  shift: 0,
  fallback: false,
  ...over,
})

// Поля тела строго по контракту (docs/API.md «Данные для обучения»): ничего лишнего — ни названий, ни id.
const BODY_KEYS = ['app_version', 'blend', 'day', 'mix', 'platform', 'v']
const MIX_KEYS = ['modes', 'tracks']
const TRACK_KEYS = ['bpm', 'genre', 'key', 'mode', 'outcome', 'source']
const BLEND_KEYS = ['beatmatch', 'bpm_a', 'bpm_b', 'fallback', 'key_a', 'key_b', 'kind', 'len_s', 'pitch_shift', 'rating']
const COUNT_KEYS = ['finished', 'served', 'skipped']

describe('исход трека', () => {
  it('до 30 с — пропуск, после — partial, дослушан — finish', () => {
    expect(outcomeOf({ listenedMs: 5_000, durationMs: 200_000, skipped: true })).toBe('skip')
    expect(outcomeOf({ listenedMs: 10_000, durationMs: -1, skipped: false })).toBe('partial')
    expect(outcomeOf({ listenedMs: 10_000, durationMs: 200_000, skipped: false })).toBe('partial')
    expect(outcomeOf({ listenedMs: 29_999, durationMs: 200_000, skipped: true })).toBe('skip')
    expect(outcomeOf({ listenedMs: 30_000, durationMs: 200_000, skipped: true })).toBe('partial')
    expect(outcomeOf({ listenedMs: 120_000, durationMs: 200_000, skipped: true })).toBe('partial')
    expect(outcomeOf({ listenedMs: 180_000, durationMs: 200_000, skipped: true })).toBe('finish')
    expect(outcomeOf({ listenedMs: 200_000, durationMs: 200_000, skipped: false })).toBe('finish')
  })
  it('сменился сам (сведение режет конец) — дослушан с 80 %, пропуск вручную — только с 90 %', () => {
    expect(outcomeOf({ listenedMs: 165_000, durationMs: 200_000, skipped: false })).toBe('finish')
    expect(outcomeOf({ listenedMs: 165_000, durationMs: 200_000, skipped: true })).toBe('partial')
  })
  it('длина неизвестна — по секундам', () => {
    expect(outcomeOf({ listenedMs: 10_000, durationMs: 0, skipped: true })).toBe('skip')
    expect(outcomeOf({ listenedMs: 60_000, durationMs: 0, skipped: true })).toBe('partial')
    expect(outcomeOf({ listenedMs: 150_000, durationMs: 0, skipped: false })).toBe('finish')
  })
})

describe('очистка значений', () => {
  it('темп: неизвестный — null, а не 0', () => {
    expect(bpmOrNull(null)).toBeNull()
    expect(bpmOrNull(undefined)).toBeNull()
    expect(bpmOrNull(0)).toBeNull()
    expect(bpmOrNull(-3)).toBeNull()
    expect(bpmOrNull(Number.NaN)).toBeNull()
    expect(bpmOrNull(401)).toBeNull()
    expect(bpmOrNull(0.04)).toBeNull() // округляется до 0.0 — это уже «неизвестно»
    expect(bpmOrNull(120.46)).toBe(120.5)
  })
  it('тон — Camelot 1A…12B, иначе null', () => {
    expect(keyName(0)).toBe('8B') // до мажор
    expect(keyName(21)).toBe('8A') // ля минор
    expect(keyName(null)).toBeNull()
    expect(keyName(24)).toBeNull()
    expect(keyName(1.5)).toBeNull()
    for (let k = 0; k < 24; k++) expect(keyName(k)).toMatch(/^(?:[1-9]|1[0-2])[AB]$/)
  })
  it('источник — по префиксу ref, незнакомое — other', () => {
    expect(['sc:1', 'ym:2', 'yt:3', 'sp:4', 'local:5', 'vk:6', 'xx:7', ''].map(sourceOf)).toEqual(['sc', 'ym', 'yt', 'sp', 'local', 'other', 'other', 'other'])
  })
})

describe('накопитель Sonar Mix', () => {
  it('выдано / пропущено до 30 с / дослушано по режимам; partial в счётчики не идёт', () => {
    const s: DayStore = {}
    recordServed(s, DAY, 'own', 4)
    recordServed(s, DAY, 'calm', 1)
    recordTrackEnd(s, DAY, track({ listenedMs: 4_000, skipped: true }))
    recordTrackEnd(s, DAY, track())
    recordTrackEnd(s, DAY, track({ listenedMs: 90_000, skipped: true }))
    recordTrackEnd(s, DAY, track({ mode: 'calm', listenedMs: 1_000, skipped: true }))
    expect(s[DAY].modes).toEqual({ own: { served: 4, skipped: 1, finished: 1 }, calm: { served: 1, skipped: 1, finished: 0 } })
    expect(s[DAY].tracks.map((t) => [t.mode, t.outcome])).toEqual([
      ['own', 'skip'],
      ['own', 'finish'],
      ['own', 'partial'],
      ['calm', 'skip'],
    ])
  })
  it('запись трека: темп, тон, источник; без анализа — null; жанра нет — null', () => {
    const s: DayStore = {}
    recordTrackEnd(s, DAY, track())
    recordTrackEnd(s, DAY, track({ ref: 'ym:9', bpm: null, key: null, genre: ' Hip-Hop ' }))
    expect(s[DAY].tracks[0]).toEqual({ mode: 'own', outcome: 'finish', bpm: 120.5, key: '8A', genre: null, source: 'sc' })
    expect(s[DAY].tracks[1]).toEqual({ mode: 'own', outcome: 'finish', bpm: null, key: null, genre: 'hip-hop', source: 'ym' })
  })
  it('в записи нет ни ref, ни названий', () => {
    const s: DayStore = {}
    recordTrackEnd(s, DAY, track({ ref: 'sc:SECRET-ID-777' }))
    expect(JSON.stringify(s)).not.toContain('SECRET')
    expect(JSON.stringify(s)).not.toContain('777')
  })
  it('выдача отменена — счётчик уменьшается, но не уходит в минус', () => {
    const s: DayStore = {}
    recordServed(s, DAY, 'own', 2)
    recordServed(s, DAY, 'own', -1)
    recordServed(s, DAY, 'own', -5)
    expect(s[DAY].modes.own.served).toBe(0)
  })
  it('режим приводится к [a-z0-9_-], не длиннее 32; сверх 16 режимов новые не заводятся', () => {
    const s: DayStore = {}
    recordServed(s, DAY, 'Волна по ТРЕКУ!')
    expect(Object.keys(s[DAY].modes)[0]).toMatch(/^[a-z0-9_-]{1,32}$/)
    recordServed(s, DAY, 'x'.repeat(50))
    expect(Object.keys(s[DAY].modes).every((k) => k.length <= 32)).toBe(true)
    for (let i = 0; i < 40; i++) recordServed(s, DAY, `m${i}`)
    expect(Object.keys(s[DAY].modes)).toHaveLength(MAX_MODES)
    expect(recordTrackEnd(s, DAY, track({ mode: 'new-mode-over-limit' }))).toBeNull()
  })
  it('треков до 500 в день: сверх — только счётчик режима', () => {
    const s: DayStore = {}
    for (let i = 0; i < MAX_TRACKS + 25; i++) recordTrackEnd(s, DAY, track())
    expect(s[DAY].tracks).toHaveLength(MAX_TRACKS)
    expect(s[DAY].modes.own.finished).toBe(MAX_TRACKS + 25)
  })
})

describe('накопитель сведения', () => {
  it('запись перехода по контракту', () => {
    const s: DayStore = {}
    recordBlend(s, DAY, blend())
    expect(s[DAY].blend).toEqual([
      { kind: 'bass', len_s: 8, beatmatch: true, bpm_a: 120, bpm_b: 124, key_a: '8A', key_b: '10B', pitch_shift: 0, rating: null, fallback: false },
    ])
  })
  it('неизвестный темп — null, длина и сдвиг обрезаются до границ контракта', () => {
    const s: DayStore = {}
    recordBlend(s, DAY, blend({ bpmA: 0, bpmB: Number.NaN, keyA: null, lenSec: 500, shift: -40, kind: 'none' }))
    expect(s[DAY].blend[0]).toMatchObject({ bpm_a: null, bpm_b: null, key_a: null, len_s: 120, pitch_shift: -12, kind: 'none' })
  })
  it('сброс в кроссфейд помечается', () => {
    const s: DayStore = {}
    recordBlend(s, DAY, blend({ fallback: true }))
    expect(s[DAY].blend[0].fallback).toBe(true)
  })
  it('оценка 👍/👎 дописывается в запись перехода', () => {
    const s: DayStore = {}
    const e = recordBlend(s, DAY, blend())!
    expect(rateBlend(s, DAY, e, -1)).toBe(true)
    expect(s[DAY].blend[0].rating).toBe(-1)
  })
  it('оценка записи, которой уже нет (накопитель стёрт), — не пишется', () => {
    const s: DayStore = {}
    const e = recordBlend(s, DAY, blend())!
    delete s[DAY]
    expect(rateBlend(s, DAY, e, 1)).toBe(false)
  })
  it('переходов до 300 в день', () => {
    const s: DayStore = {}
    for (let i = 0; i < MAX_BLEND + 10; i++) recordBlend(s, DAY, blend())
    expect(s[DAY].blend).toHaveLength(MAX_BLEND)
    expect(recordBlend(s, DAY, blend())).toBeNull()
  })
})

describe('даты', () => {
  it('локальная дата и возраст дня', () => {
    expect(dayKey(new Date(2026, 0, 5, 23, 59))).toBe('2026-01-05')
    expect(ageDays('2026-12-12', '2026-12-13')).toBe(1)
    expect(ageDays('2026-12-13', '2026-12-13')).toBe(0)
    expect(ageDays('2026-12-06', '2026-12-13')).toBe(7)
    expect(ageDays('2026-11-30', '2026-12-02')).toBe(2)
    expect(ageDays('мусор', '2026-12-02')).toBeNaN()
  })
})

describe('выбор дней для отправки', () => {
  const withOne = (): DayStore => {
    const s: DayStore = {}
    recordTrackEnd(s, 'x', track())
    return s
  }
  it('сегодняшний день не шлём — он не завершён', () => {
    const s: DayStore = {}
    recordTrackEnd(s, TODAY, track())
    expect(daysToSend(s, TODAY)).toEqual([])
  })
  it('вчера и раньше, до 6 суток назад, старые первыми; старше и будущие — нет (сервер режет по UTC 7)', () => {
    const s: DayStore = {}
    for (const d of ['2026-12-12', '2026-12-07', '2026-12-06', '2026-12-10', '2026-12-05', '2026-12-14']) recordTrackEnd(s, d, track())
    expect(daysToSend(s, TODAY)).toEqual(['2026-12-07', '2026-12-10', '2026-12-12'])
  })
  it('пустой день не шлём', () => {
    const s: DayStore = {}
    recordServed(s, DAY, 'own', 0)
    expect(daysToSend(s, TODAY)).toEqual([])
    expect(daysToSend(withOne(), TODAY)).toEqual([])
  })
  it('дни старше 7 стираются', () => {
    const s: DayStore = {}
    for (const d of ['2026-12-05', '2026-12-06', '2026-12-12']) recordTrackEnd(s, d, track())
    expect(pruneStore(s, TODAY)).toBe(true)
    expect(Object.keys(s).sort()).toEqual(['2026-12-06', '2026-12-12'])
    expect(pruneStore(s, TODAY)).toBe(false)
  })
})

describe('тело запроса', () => {
  const full = (): DayStore => {
    const s: DayStore = {}
    recordServed(s, DAY, 'own', 3)
    recordTrackEnd(s, DAY, track({ ref: 'sc:SECRET-1', listenedMs: 3_000, skipped: true }))
    recordTrackEnd(s, DAY, track())
    const e = recordBlend(s, DAY, blend())!
    rateBlend(s, DAY, e, 1)
    recordBlend(s, DAY, blend({ fallback: true, kind: 'none', bpmA: 0 }))
    return s
  }
  it('по контракту: ни одного поля сверх, без названий и id', () => {
    const body = buildBody(DAY, full()[DAY], '0.6.387')!
    expect(body).toMatchObject({ v: 1, platform: 'windows', app_version: '0.6.387', day: DAY })
    expect(Object.keys(body).sort()).toEqual(BODY_KEYS)
    expect(Object.keys(body.mix!).sort()).toEqual(MIX_KEYS)
    for (const c of Object.values(body.mix!.modes)) expect(Object.keys(c).sort()).toEqual(COUNT_KEYS)
    for (const t of body.mix!.tracks) expect(Object.keys(t).sort()).toEqual(TRACK_KEYS)
    for (const b of body.blend!) expect(Object.keys(b).sort()).toEqual(BLEND_KEYS)
    expect(JSON.stringify(body)).not.toContain('SECRET')
  })
  it('значения проходят формат контракта', () => {
    const body = buildBody(DAY, full()[DAY], '0.6.387') as SummaryBody
    expect(body.day).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    for (const k of Object.keys(body.mix!.modes)) expect(k).toMatch(/^[a-z0-9_-]{1,32}$/)
    for (const t of body.mix!.tracks) {
      expect(['skip', 'finish', 'partial']).toContain(t.outcome)
      expect(['sc', 'ym', 'yt', 'sp', 'local', 'other']).toContain(t.source)
      if (t.key !== null) expect(t.key).toMatch(/^(?:[1-9]|1[0-2])[AB]$/)
      if (t.bpm !== null) expect(t.bpm).toBeGreaterThan(0)
    }
    for (const b of body.blend!) {
      expect(b.kind).toMatch(/^[a-z0-9_-]{1,32}$/)
      expect(b.len_s).toBeGreaterThanOrEqual(0)
      expect(b.len_s).toBeLessThanOrEqual(120)
      expect(Math.abs(b.pitch_shift)).toBeLessThanOrEqual(12)
      expect([1, -1, null]).toContain(b.rating)
      if (b.bpm_a !== null) expect(b.bpm_a).toBeGreaterThan(0)
    }
    expect(body.blend![0].rating).toBe(1)
    expect(body.blend![1]).toMatchObject({ fallback: true, bpm_a: null })
  })
  it('версия приложения — не длиннее 32 знаков', () => {
    expect(buildBody(DAY, full()[DAY], 'v'.repeat(80))!.app_version).toHaveLength(32)
  })
  it('только сведение или только Mix — другого блока в теле нет', () => {
    const s: DayStore = {}
    recordBlend(s, DAY, blend())
    const only = buildBody(DAY, s[DAY], '1')!
    expect(only.mix).toBeUndefined()
    expect(only.blend).toHaveLength(1)
    const m: DayStore = {}
    recordServed(m, DAY, 'own')
    const mix = buildBody(DAY, m[DAY], '1')!
    expect(mix.blend).toBeUndefined()
    expect(mix.mix!.tracks).toEqual([])
  })
  it('пустая сводка — тела нет', () => {
    expect(buildBody(DAY, { modes: {}, tracks: [], blend: [] }, '1')).toBeNull()
    expect(buildBody(DAY, { modes: { own: { served: 0, skipped: 0, finished: 0 } }, tracks: [], blend: [] }, '1')).toBeNull()
    expect(isEmptyDay(undefined)).toBe(true)
  })
  it('больше 500 треков и 300 переходов в тело не попадут, даже если лежат в накопителе', () => {
    const day = {
      modes: {},
      tracks: Array.from({ length: 700 }, () => ({ mode: 'own', outcome: 'skip' as const, bpm: null, key: null, genre: null, source: 'sc' as const })),
      blend: Array.from({ length: 400 }, () => recordBlend({}, DAY, blend())!),
    }
    const body = buildBody(DAY, day, '1')!
    expect(body.mix!.tracks).toHaveLength(MAX_TRACKS)
    expect(body.blend).toHaveLength(MAX_BLEND)
  })
})

describe('разбор сохранённого', () => {
  it('мусор — пустой накопитель', () => {
    for (const raw of [null, undefined, '', '   ', 'не json', '[]', '"x"', 5]) expect(parseStore(raw)).toEqual({})
  })
  it('круг: сохранили — прочитали то же', () => {
    const s: DayStore = {}
    recordServed(s, DAY, 'own', 2)
    recordTrackEnd(s, DAY, track())
    const e = recordBlend(s, DAY, blend())!
    rateBlend(s, DAY, e, -1)
    expect(parseStore(JSON.stringify(s))).toEqual(s)
  })
  it('битые записи и лишние поля отбрасываются, значения приводятся к контракту', () => {
    const raw = JSON.stringify({
      [DAY]: {
        modes: { OWN: { served: 1 }, ok: { served: -4, skipped: 'x', finished: 2.7 } },
        tracks: [
          { mode: 'own', outcome: 'skip', bpm: 0, key: '99Z', genre: null, source: 'zz', title: 'Секрет', ref: 'sc:1' },
          { mode: 'own', outcome: 'взрыв' },
          'мусор',
        ],
        blend: [{ kind: 'echo', len_s: 999, pitch_shift: 40, rating: 7, name: 'Секрет' }, { kind: 'BAD KIND' }],
      },
      'не-дата': { modes: {} },
    })
    const s = parseStore(raw)
    expect(Object.keys(s)).toEqual([DAY])
    expect(s[DAY].modes).toEqual({ ok: { served: 0, skipped: 0, finished: 2 } })
    expect(s[DAY].tracks).toEqual([{ mode: 'own', outcome: 'skip', bpm: null, key: null, genre: null, source: 'other' }])
    expect(s[DAY].blend).toEqual([
      { kind: 'echo', len_s: 120, beatmatch: false, bpm_a: null, bpm_b: null, key_a: null, key_b: null, pitch_shift: 12, rating: null, fallback: false },
    ])
    expect(JSON.stringify(s)).not.toContain('Секрет')
  })
})

describe('что делать после отправки', () => {
  it('ответ пришёл — день стереть', () => {
    expect(verdictOf(null)).toBe('erase')
  })
  it('сессии нет или бан — не слать совсем', () => {
    expect(verdictOf('signed_out')).toBe('stop')
    expect(verdictOf(new Error('signed_out'))).toBe('stop')
    expect(verdictOf('banned:{"until":null,"reason":null}')).toBe('stop')
  })
  it('сеть, 5xx, 429 — оставить на потом', () => {
    expect(verdictOf('Нет связи с сервером Sonar')).toBe('keep')
    expect(verdictOf('Слишком много сводок, попробуй через час')).toBe('keep')
    expect(verdictOf(new Error('boom'))).toBe('keep')
  })
})

describe('отправка дней', () => {
  const stocked = (): DayStore => {
    const s: DayStore = {}
    for (const d of ['2026-12-10', '2026-12-11', '2026-12-12']) recordTrackEnd(s, d, track())
    recordTrackEnd(s, TODAY, track())
    return s
  }
  it('шлёт завершённые дни по одному, старые сначала; принятые стираются, сегодняшний остаётся', async () => {
    const s = stocked()
    const send = vi.fn(async (_: SummaryBody) => {})
    expect(await flushStore(s, TODAY, '1.0.0', send)).toBe(true)
    expect(send.mock.calls.map((c) => c[0].day)).toEqual(['2026-12-10', '2026-12-11', '2026-12-12'])
    expect(Object.keys(s)).toEqual([TODAY])
  })
  it('сеть упала на втором дне — остановка, второй и третий остаются', async () => {
    const s = stocked()
    let n = 0
    const send = vi.fn(async () => {
      if (++n === 2) throw 'Нет связи с сервером Sonar'
    })
    expect(await flushStore(s, TODAY, '1.0.0', send)).toBe(true)
    expect(send).toHaveBeenCalledTimes(2)
    expect(Object.keys(s).sort()).toEqual(['2026-12-11', '2026-12-12', TODAY])
  })
  it('сессии нет — ничего не стирается, дальше не идём', async () => {
    const s = stocked()
    const send = vi.fn(async () => {
      throw 'signed_out'
    })
    expect(await flushStore(s, TODAY, '1.0.0', send)).toBe(false)
    expect(send).toHaveBeenCalledTimes(1)
    expect(Object.keys(s)).toHaveLength(4)
  })
  it('нечего слать — запросов нет', async () => {
    const s: DayStore = {}
    recordTrackEnd(s, TODAY, track())
    const send = vi.fn(async () => {})
    expect(await flushStore(s, TODAY, '1.0.0', send)).toBe(false)
    expect(send).not.toHaveBeenCalled()
  })
  it('пустые прошедшие дни и дни старше недели стираются без запроса', async () => {
    const s: DayStore = {}
    recordServed(s, DAY, 'own', 0)
    recordTrackEnd(s, '2026-11-01', track())
    const send = vi.fn(async () => {})
    expect(await flushStore(s, TODAY, '1.0.0', send)).toBe(true)
    expect(send).not.toHaveBeenCalled()
    expect(s).toEqual({})
  })
  it('в запрос уходит тело по контракту', async () => {
    const s: DayStore = {}
    recordTrackEnd(s, DAY, track({ ref: 'sc:SECRET' }))
    let sent: SummaryBody | null = null
    await flushStore(s, TODAY, '0.6.387', async (b) => {
      sent = b
    })
    expect(Object.keys(sent!).sort()).toEqual(['app_version', 'day', 'mix', 'platform', 'v'])
    expect(JSON.stringify(sent)).not.toContain('SECRET')
  })
})

describe('выключение настройки', () => {
  // Накопитель и стирание живут в `telemetry.svelte.ts`; настройки, аккаунт и офлайн подменены.
  it('выключили — накопленное стёрто, дальше ничего не копится', async () => {
    vi.resetModules()
    const state = { on: true, signedIn: true, saved: '' as string }
    const setSetting = vi.fn(async (_k: string, v: unknown) => {
      state.saved = String(v)
    })
    vi.doMock('./api', () => ({ api: { setSetting } }))
    vi.doMock('./settings.svelte', () => ({
      settings: {
        loaded: true,
        loadFailed: false,
        get: (k: string) => (k === 'privacy.improve_mix' ? state.on : k === 'system.telemetry' ? state.saved : null),
      },
    }))
    vi.doMock('./account.svelte', () => ({ account: { get signedIn() { return state.signedIn } } }))
    vi.doMock('./offline.svelte', () => ({ offline: { on: false } }))
    vi.doMock('./tauri', () => ({ isTauri: false }))
    vi.doMock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
    vi.doMock('@tauri-apps/api/app', () => ({ getVersion: async () => '1' }))
    const { telemetry } = await import('./telemetry.svelte')
    const input = { mode: 'own', ref: 'sc:1', listenedMs: 1000, durationMs: 200_000, skipped: true, bpm: null, key: null }

    telemetry.mixServed('own', 3)
    telemetry.mixEnded(input)
    expect(telemetry.collecting).toBe(true)

    state.on = false
    telemetry.wipe()
    expect(state.saved).toBe('')
    expect(telemetry.collecting).toBe(false)
    telemetry.mixServed('own', 3)
    telemetry.mixEnded(input)
    telemetry.blendFallback({ kind: 'none', lenSec: 0, beatmatch: false, bpmA: null, bpmB: null, keyA: null, keyB: null, shift: 0 })

    // включили снова — прежнего нет, копится с нуля
    state.on = true
    telemetry.mixEnded(input)
    await new Promise((r) => setTimeout(r, 3_100))
    const saved = JSON.parse(state.saved) as DayStore
    const days = Object.values(saved)
    expect(days).toHaveLength(1)
    expect(days[0].tracks).toHaveLength(1)
    expect(days[0].blend).toHaveLength(0)
    expect(days[0].modes.own.served).toBe(0)
  }, 10_000)

  it('без аккаунта Sonar ничего не копится', async () => {
    vi.resetModules()
    const setSetting = vi.fn(async () => {})
    vi.doMock('./api', () => ({ api: { setSetting } }))
    vi.doMock('./settings.svelte', () => ({ settings: { loaded: true, loadFailed: false, get: (k: string) => (k === 'privacy.improve_mix' ? true : '') } }))
    vi.doMock('./account.svelte', () => ({ account: { signedIn: false } }))
    vi.doMock('./offline.svelte', () => ({ offline: { on: false } }))
    vi.doMock('./tauri', () => ({ isTauri: false }))
    vi.doMock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
    vi.doMock('@tauri-apps/api/app', () => ({ getVersion: async () => '1' }))
    const { telemetry } = await import('./telemetry.svelte')
    telemetry.mixServed('own')
    telemetry.mixEnded({ mode: 'own', ref: 'sc:1', listenedMs: 1, durationMs: 1, skipped: true, bpm: null, key: null })
    await new Promise((r) => setTimeout(r, 3_100))
    expect(setSetting).not.toHaveBeenCalled()
  }, 10_000)
})
