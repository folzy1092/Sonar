import { describe, expect, it, vi } from 'vitest'
import type { Track } from '../lib/api'
import { queueOwner, queueLabel } from './queue-shelf'
import { albumNumber, albumRow, continueDetails } from './continue-context'
import {
  accountChange,
  accountKeyOf,
  buildSnapshot,
  MAX_SNAPSHOT_TRACKS,
  nearestAvailable,
  nextSeq,
  orderOf,
  parseSnapshot,
  pickSnapshot,
  restorableQueue,
  SnapshotWriter,
  useLegacyRestore,
  type SnapshotInput,
  type SnapshotLoad,
} from './snapshot'

const track = (ref: string, extra: Partial<Track> = {}): Track => ({
  ref,
  title: `t ${ref}`,
  artist: 'a',
  artists: [],
  album: null,
  duration_ms: 180_000,
  cover_url: null,
  url: null,
  explicit: false,
  available: true,
  ...extra,
})

const input = (tracks: Track[], over: Partial<SnapshotInput> = {}): SnapshotInput => ({
  account: 'u1',
  seq: 5,
  savedAt: 1000,
  tracks,
  order: tracks.map((_, i) => i),
  pos: 0,
  positionMs: 1234,
  shuffle: false,
  repeat: 'off',
  context: 'liked',
  contextTitle: 'Любимые',
  autoRefs: [],
  ...over,
})

const roundTrip = (i: SnapshotInput) => {
  const body = buildSnapshot(i)
  return body && parseSnapshot(JSON.stringify(body), i.account)
}

describe('buildSnapshot / parseSnapshot', () => {
  it('J04 · ручная запись не теряет длинный хвост, позицию, повторы и ручные вхождения', () => {
    const rows = Array.from({ length: MAX_SNAPSHOT_TRACKS + 8 }, (_, i) => track('sc:' + (i % 100)))
    const order = rows.map((_, i) => rows.length - i - 1)
    const state = input(rows, { order, pos: 75, positionMs: 46000, shuffle: true,
      context: 'playlist:pl_1', contextTitle: 'Лето', manualIndices: new Set([101]) })
    expect(buildSnapshot(state)?.tracks).toHaveLength(MAX_SNAPSHOT_TRACKS)
    const saved = JSON.stringify(buildSnapshot(state, true))
    expect(parseSnapshot(saved, 'u2')).toBeNull()
    const snap = parseSnapshot(saved, 'u1')!
    expect(orderOf(snap)).toEqual({ order, pos: 75 })
    expect(snap.manual_indices).toEqual([101])
    expect(snap.context_title).toBe('Лето')
    expect(queueLabel('Море', snap)).toEqual({ name:'Море', title:rows[order[75]].title, positionMs:46000, count:rows.length, shuffle:true, date:1000 })
    expect(queueOwner('https://one.invalid', 'u1')).not.toBe(queueOwner('https://two.invalid', 'u1'))
    expect(queueOwner('https://one.invalid', 'u1')).not.toBe(queueOwner('https://one.invalid', 'u2'))
    expect(queueOwner('https://one.invalid', null)).toBeNull()
  })
  it('K02 · офлайн и shuffle сохраняют реальное место второго повтора в альбоме', () => {
    const context = 'album:ymalb:17'
    const rows = [albumRow(track('ym:1'), context, 1), albumRow(track('ym:1'), context, 3)]
    const back = roundTrip(input(rows, { order:[1,0], context, positionMs:42000, shuffle:true }))!
    expect(back.index).toBe(1)
    expect(continueDetails(back.tracks[back.index], context, 'Album', null, false)).toEqual({title:'Album', number:3})
    expect(albumNumber(back.tracks[1], 'album:ymalb:11')).toBe(0)
    const malformed = parseSnapshot(JSON.stringify({...back, album_rows:[1,-2]}), 'u1')!
    expect(albumNumber(malformed.tracks[1], context)).toBe(0)
  })
  it('сохраняет повторы треков и порядок', () => {
    const tracks = [track('a'), track('b'), track('a'), track('a')]
    const back = roundTrip(input(tracks, { pos: 2 }))!
    expect(back.tracks.map((t) => t.ref)).toEqual(['a', 'b', 'a', 'a'])
    expect(back.index).toBe(2)
    expect(back.position_ms).toBe(1234)
    expect(back.context_title).toBe('Любимые')
  })

  it('позиция длиннее трека из метаданных обрезается до его длительности, снимок не отбрасывается', () => {
    const back = roundTrip(input([track('a', { duration_ms: 100_000 })], { positionMs: 250_000 }))!
    expect(back).not.toBeNull()
    expect(back.position_ms).toBe(100_000)
  })

  it('длительность неизвестна (0) — позиция как есть, отрицательная — ноль', () => {
    expect(roundTrip(input([track('a', { duration_ms: 0 })], { positionMs: 250_000 }))!.position_ms).toBe(250_000)
    expect(roundTrip(input([track('a')], { positionMs: -5 }))!.position_ms).toBe(0)
  })

  it('порядок игры (шаффл или «играть следующим») возвращается как был', () => {
    const tracks = [track('a'), track('b'), track('c')]
    const back = roundTrip(input(tracks, { order: [2, 0, 1], pos: 0, shuffle: true }))!
    expect(back.shuffle).toBe(true)
    expect(back.shuffle_order).toEqual([2, 0, 1])
    expect(back.index).toBe(2)
    expect(orderOf(back)).toEqual({ order: [2, 0, 1], pos: 0 })
  })

  it('обычный порядок не раздувает тело полем shuffle_order', () => {
    const body = buildSnapshot(input([track('a'), track('b')]))!
    expect(body.shuffle_order).toBeUndefined()
    expect(orderOf(body)).toEqual({ order: [0, 1], pos: 0 })
  })

  it('отметки автоплея сохраняются только для оставшихся треков', () => {
    const back = roundTrip(input([track('a'), track('b')], { autoRefs: ['b', 'gone'] }))!
    expect(back.auto).toEqual(['b'])
  })

  it('пустая очередь и битый порядок — нечего писать', () => {
    expect(buildSnapshot(input([]))).toBeNull()
    expect(buildSnapshot(input([track('a')], { order: [] }))).toBeNull()
    expect(buildSnapshot(input([track('a')], { pos: 3 }))).toBeNull()
  })

  it('в теле нет адреса потока и секретов в адресах картинок', () => {
    const t = track('a', {
      url: 'https://cdn.example/stream.mp3?token=SECRET',
      cover_url: 'https://img.example/c.jpg?size=300&access_token=SECRET&X-Amz-Signature=SIG',
      artists: [{ ref: 'ar', name: 'x', avatar_url: 'https://img.example/p.jpg?key=SECRET' }],
    })
    const json = JSON.stringify(buildSnapshot(input([t])))
    expect(json).not.toContain('SECRET')
    expect(json).not.toContain('SIG')
    expect(json).not.toContain('stream.mp3')
    expect(json).toContain('size=300')
  })

  it('чужой url в разбираемом теле тоже отбрасывается', () => {
    const body = JSON.parse(JSON.stringify(buildSnapshot(input([track('a')]))))
    body.tracks[0].url = 'https://x/y?token=Z'
    expect(parseSnapshot(JSON.stringify(body), 'u1')!.tracks[0].url).toBeNull()
  })

  it('длинная очередь: окно вокруг текущего, 50 прошлых, индекс пересчитан', () => {
    const n = MAX_SNAPSHOT_TRACKS + 500
    const tracks = Array.from({ length: n }, (_, i) => track(`t${i}`))
    const body = buildSnapshot(input(tracks, { pos: 300 }))!
    expect(body.tracks).toHaveLength(MAX_SNAPSHOT_TRACKS)
    expect(body.tracks[body.index].ref).toBe('t300')
    expect(body.index).toBe(50)
    expect(body.tracks[0].ref).toBe('t250')
  })

  it('длинная очередь в конце: окно прижимается к концу', () => {
    const n = MAX_SNAPSHOT_TRACKS + 100
    const tracks = Array.from({ length: n }, (_, i) => track(`t${i}`))
    const body = buildSnapshot(input(tracks, { pos: n - 1 }))!
    expect(body.tracks).toHaveLength(MAX_SNAPSHOT_TRACKS)
    expect(body.tracks[body.index].ref).toBe(`t${n - 1}`)
  })

  it('длинная очередь с шаффлом: порядок остаётся перестановкой', () => {
    const n = MAX_SNAPSHOT_TRACKS + 10
    const tracks = Array.from({ length: n }, (_, i) => track(`t${i}`))
    const order = Array.from({ length: n }, (_, i) => (i * 7 + 3) % n)
    const back = roundTrip(input(tracks, { order, pos: 100, shuffle: true }))!
    expect(back.tracks).toHaveLength(MAX_SNAPSHOT_TRACKS)
    expect(back.tracks[back.index].ref).toBe(`t${order[100]}`)
    expect(new Set(back.shuffle_order).size).toBe(MAX_SNAPSHOT_TRACKS)
  })

  describe('parse отвергает плохое', () => {
    const good = () => JSON.parse(JSON.stringify(buildSnapshot(input([track('a'), track('b')], { pos: 1 }))))
    const bad = (mutate: (b: Record<string, unknown>) => void, account = 'u1') => {
      const b = good()
      mutate(b)
      return parseSnapshot(JSON.stringify(b), account)
    }

    it('валидное проходит', () => expect(bad(() => {})).not.toBeNull())
    it('битый JSON и пустое', () => {
      expect(parseSnapshot('{"v":2,', 'u1')).toBeNull()
      expect(parseSnapshot('', 'u1')).toBeNull()
      expect(parseSnapshot(null, 'u1')).toBeNull()
      expect(parseSnapshot('[]', 'u1')).toBeNull()
    })
    it('другая версия', () => {
      expect(bad((b) => (b.v = 1))).toBeNull()
      expect(bad((b) => (b.v = 3))).toBeNull()
    })
    it('чужой аккаунт', () => expect(bad(() => {}, 'u2')).toBeNull())
    it('индекс за границами', () => {
      expect(bad((b) => (b.index = 2))).toBeNull()
      expect(bad((b) => (b.index = -1))).toBeNull()
      expect(bad((b) => (b.index = 0.5))).toBeNull()
    })
    it('позиция отрицательная или длиннее трека', () => {
      expect(bad((b) => (b.position_ms = -1))).toBeNull()
      expect(bad((b) => (b.position_ms = 180_001))).toBeNull()
      expect(bad((b) => (b.position_ms = 'x'))).toBeNull()
    })
    it('порядок не перестановка', () => {
      expect(bad((b) => (b.shuffle_order = [0, 0]))).toBeNull()
      expect(bad((b) => (b.shuffle_order = [0, 2]))).toBeNull()
      expect(bad((b) => (b.shuffle_order = [0]))).toBeNull()
    })
    it('типы полей', () => {
      expect(bad((b) => (b.repeat = 'twice'))).toBeNull()
      expect(bad((b) => (b.shuffle = 1))).toBeNull()
      expect(bad((b) => (b.context = 5))).toBeNull()
      expect(bad((b) => (b.tracks = []))).toBeNull()
      expect(bad((b) => ((b.tracks as unknown[])[0] = { ref: 1 }))).toBeNull()
      expect(bad((b) => (b.seq = 'x'))).toBeNull()
    })
  })
})

describe('pickSnapshot', () => {
  const body = (seq: number) => JSON.stringify(buildSnapshot(input([track('a')], { seq })))
  const load = (over: Partial<SnapshotLoad>): SnapshotLoad => ({ cur: body(2), prev: body(1), cur_seq: 2, attempts: 0, existed: true, ...over })
  const seqOf = (l: SnapshotLoad | null) => pickSnapshot(l, 'u1').snapshot?.seq

  it('нет записей — нечего поднимать, чистить не надо', () => {
    expect(pickSnapshot(null, 'u1')).toEqual({ snapshot: null, clear: false })
  })
  it('попыток 0 — свежий', () => expect(seqOf(load({}))).toBe(2))
  it('попыток 0, свежий битый — предыдущий', () => {
    expect(seqOf(load({ cur: '{oops' }))).toBe(1)
    expect(seqOf(load({ cur: null }))).toBe(1)
    expect(seqOf(load({ cur: body(2).replace('"u1"', '"u2"') }))).toBe(1)
  })
  it('попыток 0, оба битые — ничего, без очистки', () => {
    expect(pickSnapshot(load({ cur: 'x', prev: 'y' }), 'u1')).toEqual({ snapshot: null, clear: false })
  })
  it('попытка 1 — предыдущий, даже если свежий целый', () => {
    expect(seqOf(load({ attempts: 1 }))).toBe(1)
    expect(pickSnapshot(load({ attempts: 1, prev: null }), 'u1')).toEqual({ snapshot: null, clear: false })
  })
  it('два сбоя — ничего и очистка', () => {
    expect(pickSnapshot(load({ attempts: 2 }), 'u1')).toEqual({ snapshot: null, clear: true })
    expect(pickSnapshot(load({ attempts: 5 }), 'u1')).toEqual({ snapshot: null, clear: true })
  })
})

describe('nearestAvailable', () => {
  const list = ['a', 'b', 'c', 'd', 'e']
  const only = (...ok: string[]) => (t: string) => ok.includes(t)
  it('сам, если доступен', () => expect(nearestAvailable(list, 2, only('a', 'c', 'e'))).toBe(2))
  it('иначе вперёд', () => expect(nearestAvailable(list, 2, only('a', 'd'))).toBe(3))
  it('впереди никого — назад', () => expect(nearestAvailable(list, 3, only('a', 'b'))).toBe(1))
  it('никого — null', () => expect(nearestAvailable(list, 2, only())).toBeNull())
  it('не меняет список', () => {
    const copy = [...list]
    nearestAvailable(list, 2, only('a'))
    expect(list).toEqual(copy)
  })
  it('позиция за краем не падает', () => {
    expect(nearestAvailable(list, 9, only('b'))).toBe(1)
    expect(nearestAvailable([], 0, () => true)).toBeNull()
  })
})

describe('nextSeq', () => {
  it('растёт всегда, даже если часы откатились', () => {
    expect(nextSeq(100, 50)).toBe(101)
    expect(nextSeq(100, 500)).toBe(500)
    let s = 0
    for (let i = 0; i < 20; i++) {
      const n = nextSeq(s, 1000)
      expect(n).toBeGreaterThan(s)
      s = n
    }
  })
})

describe('SnapshotWriter', () => {
  const make = (over: { save?: (a: string, s: number, b: string) => Promise<boolean>; acc?: () => string | null } = {}) => {
    const saved: Array<{ account: string; seq: number }> = []
    const clear = vi.fn(async (_a: string) => {})
    const warn = vi.fn()
    let acc: string | null = 'u1'
    const writer = new SnapshotWriter({
      save: over.save ?? (async (account, seq) => (saved.push({ account, seq }), true)),
      clear,
      account: over.acc ?? (() => acc),
      build: (account, seq) => buildSnapshot(input([track('a')], { account, seq })),
      warn,
    })
    return { writer, saved, clear, warn, setAccount: (a: string | null) => (acc = a) }
  }

  it('до start ничего не пишет', async () => {
    const { writer, saved } = make()
    writer.schedule()
    await writer.idle()
    expect(saved).toEqual([])
  })

  it('записи идут по порядку, номера растут', async () => {
    const { writer, saved } = make()
    writer.start(10 ** 15)
    for (let i = 0; i < 3; i++) {
      writer.schedule()
      await writer.idle()
    }
    expect(saved.map((s) => s.seq)).toEqual([10 ** 15 + 1, 10 ** 15 + 2, 10 ** 15 + 3])
  })

  it('пока запись ждёт очереди, новые просьбы схлопываются', async () => {
    const { writer, saved } = make()
    writer.start(null)
    writer.schedule()
    writer.schedule()
    writer.schedule()
    await writer.idle()
    expect(saved).toHaveLength(1)
  })

  it('запоздалая запись (false) не пишется в журнал', async () => {
    const { writer, warn } = make({ save: async () => false })
    writer.start(null)
    writer.schedule()
    await writer.idle()
    expect(writer.lateRejected).toBe(true)
    expect(warn).not.toHaveBeenCalled()
  })

  it('сбой записи — одно предупреждение, а не на каждую запись', async () => {
    const { writer, warn } = make({ save: async () => Promise.reject(new Error('disk')) })
    writer.start(null)
    for (let i = 0; i < 3; i++) {
      writer.schedule()
      await writer.idle()
    }
    expect(warn).toHaveBeenCalledTimes(1)
  })

  it('выход: ожидающая запись отброшена, ничего не пишется до нового start', async () => {
    const { writer, saved } = make()
    writer.start(null)
    writer.schedule()
    await writer.stop()
    writer.schedule()
    await writer.idle()
    expect(saved).toEqual([])
  })

  it('выход во время записи: когда она вернётся, снимок старого аккаунта стирается', async () => {
    let release: (ok: boolean) => void = () => {}
    const gate = new Promise<boolean>((r) => (release = r))
    const { writer, clear } = make({ save: () => gate })
    writer.start(null)
    writer.schedule()
    await Promise.resolve()
    await Promise.resolve()
    const stopped = writer.stop()
    release(true)
    await stopped
    expect(clear).toHaveBeenCalledWith('u1')
  })

  it.each(['rejected', 'error', 'saved'])('A → B → A: поздняя запись %s не трогает новый снимок A', async outcome => {
    let release!: () => void
    const gate = new Promise<void>(resolve => { release = resolve })
    const { writer, clear, setAccount, warn } = make({ save: async () => {
      await gate
      if (outcome === 'error') throw new Error('old')
      return outcome === 'saved'
    } })
    writer.start(null)
    writer.schedule()
    await Promise.resolve()
    void writer.stop()
    setAccount('u2')
    writer.start(20)
    void writer.stop()
    setAccount('u1')
    writer.start(30)
    release()
    await writer.idle()
    expect(clear).not.toHaveBeenCalled()
    expect(warn).not.toHaveBeenCalled()
    expect(writer.lateRejected).toBe(false)
  })

  it('свежая очередь не наследует отложенный запрос на сохранение', async () => {
    const { writer, setAccount, saved } = make()
    writer.start(null)
    writer.schedule()
    void writer.stop()
    setAccount('u2')
    writer.start(20)
    await writer.idle()
    expect(saved).toEqual([])
  })

  it('без выхода запись снимок не стирает', async () => {
    const { writer, clear } = make()
    writer.start(null)
    writer.schedule()
    await writer.idle()
    expect(clear).not.toHaveBeenCalled()
  })

  it('после смены аккаунта запись идёт уже под новым', async () => {
    const { writer, saved, setAccount } = make()
    writer.start(null)
    await writer.stop()
    setAccount('u2')
    writer.start(null)
    writer.schedule()
    await writer.idle()
    expect(saved.map((s) => s.account)).toEqual(['u2'])
  })

  it('нет аккаунта или очереди — ничего не пишет', async () => {
    const { writer, saved } = make({ acc: () => null })
    writer.start(null)
    writer.schedule()
    await writer.idle()
    expect(saved).toEqual([])
  })
})

describe('useLegacyRestore', () => {
  const load = (existed: boolean): SnapshotLoad => ({ cur: null, prev: null, cur_seq: null, attempts: 0, existed })
  it('Rust всегда отдаёт структуру: у аккаунта без строк снимков и без флага — старый путь', () => {
    expect(useLegacyRestore(load(false), false)).toBe(true)
  })
  it('ответа нет (вне Tauri) и флага нет — разрешён', () => expect(useLegacyRestore(null, false)).toBe(true))
  it('флаг стоит — никогда', () => {
    expect(useLegacyRestore(load(false), true)).toBe(false)
    expect(useLegacyRestore(null, true)).toBe(false)
  })
  it('снимки уже были (даже битые) — не нужен', () => {
    expect(useLegacyRestore(load(true), false)).toBe(false)
    expect(useLegacyRestore(load(true), true)).toBe(false)
  })
})

describe('accountKeyOf', () => {
  const u = { id: 'u1' }
  it('пользователь известен — его id', () => expect(accountKeyOf({ user: u, signedIn: true, checked: true })).toBe('u1'))
  it('статус ещё не пришёл — не определён', () => expect(accountKeyOf({ user: null, signedIn: false, checked: false })).toBeNull())
  it('вошли, но /me ещё нет — не определён, а не «local»', () => {
    expect(accountKeyOf({ user: null, signedIn: true, checked: true })).toBeNull()
  })
  it('не входили — local', () => expect(accountKeyOf({ user: null, signedIn: false, checked: true })).toBe('local'))
})

describe('accountChange', () => {
  it('не определён или тот же — ничего', () => {
    expect(accountChange('u1', null)).toBe('none')
    expect(accountChange(null, null)).toBe('none')
    expect(accountChange('u1', 'u1')).toBe('none')
    expect(accountChange('local', 'local')).toBe('none')
  })
  it('ключа раньше не было — аккаунт занимает очередь', () => expect(accountChange(null, 'u1')).toBe('adopt'))
  it('local → пользователь: очередь остаётся', () => expect(accountChange('local', 'u1')).toBe('keep'))
  it('A → B и выход — сброс', () => {
    expect(accountChange('u1', 'u2')).toBe('reset')
    expect(accountChange('u1', 'local')).toBe('reset')
  })
})

describe('restorableQueue', () => {
  const tracks = ['a', 'b', 'c', 'd'].map((r) => track(r))
  const only = (...ok: string[]) => (t: Track) => ok.includes(t.ref)
  const refs = (q: { tracks: Track[]; order: number[] }) => q.order.map((i) => q.tracks[i].ref)

  it('использует один результат доступности для выбора и фильтрации', () => {
    const seen = new Set<Track>()
    const q = restorableQueue(tracks, [2, 0, 3, 1], 1, true, row => {
      if (seen.has(row)) return false
      seen.add(row)
      return row.ref !== 'a'
    })!
    expect(refs(q)).toEqual(['c', 'd', 'b'])
    expect(q.pos).toBe(1)
    expect(q.moved).toBe(true)
    expect(restorableQueue(tracks, [0, 4], 0, true, () => true)).toBeNull()
  })

  it('в сети ничего не удаляет, текущий недоступен — ближайший вперёд', () => {
    const q = restorableQueue(tracks, [0, 1, 2, 3], 1, false, only('a', 'c', 'd'))!
    expect(q.tracks).toHaveLength(4)
    expect(q.pos).toBe(2)
    expect(q.moved).toBe(true)
  })
  it('в сети никто не доступен — остаёмся на месте', () => {
    const q = restorableQueue(tracks, [0, 1, 2, 3], 1, false, only())!
    expect(q.pos).toBe(1)
    expect(q.moved).toBe(false)
  })
  it('офлайн убирает недоступные, порядок и позиция пересчитаны', () => {
    const q = restorableQueue(tracks, [3, 1, 0, 2], 0, true, only('a', 'c', 'd'))!
    expect(q.tracks.map((t) => t.ref)).toEqual(['a', 'c', 'd'])
    expect(refs(q)).toEqual(['d', 'a', 'c'])
    expect(q.pos).toBe(0)
    expect(q.moved).toBe(false)
  })
  it('офлайн: текущий убран — ближайший доступный вперёд, затем назад', () => {
    const fwd = restorableQueue(tracks, [0, 1, 2, 3], 1, true, only('a', 'c', 'd'))!
    expect(refs(fwd)[fwd.pos]).toBe('c')
    expect(fwd.moved).toBe(true)
    const back = restorableQueue(tracks, [0, 1, 2, 3], 3, true, only('a', 'b'))!
    expect(refs(back)[back.pos]).toBe('b')
  })
  it('офлайн: ничего доступного — null', () => {
    expect(restorableQueue(tracks, [0, 1, 2, 3], 0, true, only())).toBeNull()
  })
  it('повторы треков не склеиваются', () => {
    const dup = [track('a'), track('b'), track('a')]
    const q = restorableQueue(dup, [0, 1, 2], 2, true, only('a'))!
    expect(refs(q)).toEqual(['a', 'a'])
    expect(q.pos).toBe(1)
  })
})
