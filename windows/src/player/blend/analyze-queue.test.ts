// Очередь анализа (docs/BLEND.md §4.1): два одновременно, «сейчас» раньше сета, без двойного счёта,
// база раньше расчёта, упавшие не долбим, очистка хранилища сбрасывает память.

import { describe, expect, it, vi } from 'vitest'
import { ANALYSIS_VERSION, type BlendAnalysis } from './analysis'
import { AnalyzeQueue, type AnalyzeDeps } from './analyze-queue'

const result = (ref: string, version = ANALYSIS_VERSION) => ({ version, ref }) as BlendAnalysis

/** Расчёт, который завершается вручную: видно, сколько идёт одновременно и в каком порядке. */
function manual(stored: Record<string, BlendAnalysis> = {}) {
  const started: string[] = []
  const finish = new Map<string, { ok: () => void; fail: (msg: string) => void }>()
  const deps: AnalyzeDeps = {
    load: vi.fn(async (refs: string[]) => Object.fromEntries(refs.filter((r) => stored[r]).map((r) => [r, stored[r]]))),
    compute: vi.fn(
      (ref: string) =>
        new Promise<BlendAnalysis>((ok, fail) => {
          started.push(ref)
          finish.set(ref, { ok: () => ok(result(ref)), fail: (msg) => fail(new Error(msg)) })
        }),
    ),
    save: vi.fn(async () => {}),
  }
  return { deps, started, finish }
}

const tick = () => new Promise((r) => setTimeout(r, 0))

describe('очередь анализа', () => {
  it('cancel снимает только ждущие фоновые задачи этих треков', async () => {
    const { deps, started } = manual()
    const q = new AnalyzeQueue(deps)
    q.request('p1', 'party')
    q.request('p2', 'party')
    const dropped = q.request('p3', 'party')
    q.request('p4', 'party')
    const kept = q.request('n1', 'now')
    await tick()
    q.cancel(['p1', 'p3', 'n1'])
    expect(await dropped).toBeNull()
    expect(q.pending('p1')).toBe(true) // уже идёт — доработает
    expect(q.pending('p3')).toBe(false)
    expect(q.pending('p4')).toBe(true) // не просили снять
    expect(q.pending('n1')).toBe(true) // «сейчас» не снимается
    expect(started).toEqual(['p1', 'p2'])
    void kept
  })

  it('не больше двух одновременно, «сейчас» раньше сета', async () => {
    const { deps, started, finish } = manual()
    const q = new AnalyzeQueue(deps)
    q.request('p1', 'party')
    q.request('p2', 'party')
    q.request('p3', 'party')
    q.request('n1', 'now')
    await tick()
    expect(started).toEqual(['p1', 'p2'])
    finish.get('p1')?.ok()
    await tick()
    await tick()
    expect(started).toEqual(['p1', 'p2', 'n1'])
    expect(q.stats()).toEqual({ ready: 1, waiting: 1, running: 2, failed: 0, computed: 1 })
  })

  it('тот же трек не считается дважды, сет поднимается до «сейчас»', async () => {
    const { deps, started, finish } = manual()
    const q = new AnalyzeQueue(deps, () => {}, 1)
    q.request('a', 'now')
    q.request('p', 'party')
    q.request('b', 'party')
    const twice = [q.request('b', 'now'), q.request('b', 'party')]
    await tick()
    finish.get('a')?.ok()
    await tick()
    await tick()
    expect(started).toEqual(['a', 'b'])
    finish.get('b')?.ok()
    const [x, y] = await Promise.all(twice)
    expect(x).toBe(y)
    await tick()
    expect(started.filter((r) => r === 'b')).toHaveLength(1)
    expect(started).toEqual(['a', 'b', 'p'])
  })

  it('готовый анализ той же версии — из базы, старой версии — пересчёт', async () => {
    const { deps, finish } = manual({ a: result('a'), old: result('old', ANALYSIS_VERSION - 1) })
    const q = new AnalyzeQueue(deps)
    expect((await q.request('a'))?.ref).toBe('a')
    expect(deps.compute).not.toHaveBeenCalled()
    const pending = q.request('old')
    await tick()
    finish.get('old')?.ok()
    expect((await pending)?.version).toBe(ANALYSIS_VERSION)
    expect(deps.save).toHaveBeenCalledWith(result('old'))
    expect(q.peek('old')).toEqual(result('old'))
  })

  it('упавший трек помним до forgetFailures', async () => {
    const { deps, finish } = manual()
    const changes = vi.fn()
    const q = new AnalyzeQueue(deps, changes)
    const first = q.request('x')
    await tick()
    finish.get('x')?.fail('offline')
    expect(await first).toBeNull()
    expect(q.failure('x')).toBe('offline')
    expect(await q.request('x')).toBeNull()
    expect(deps.compute).toHaveBeenCalledTimes(1)
    q.forgetFailures()
    expect(q.failure('x')).toBeUndefined()
    q.request('x')
    await tick()
    expect(deps.compute).toHaveBeenCalledTimes(2)
    expect(changes).toHaveBeenCalled()
  })

  it('warm принимает только совместимые версии без запуска анализа', async () => {
    const { deps } = manual({ a: result('a'), old: result('old', 1), newer: result('newer', ANALYSIS_VERSION + 1) })
    const q = new AnalyzeQueue(deps)
    await q.warm(['a', 'old', 'none', 'newer'])
    expect(q.peek('a')).toBeDefined()
    expect(q.peek('old')?.version).toBe(1)
    expect(q.peek('newer')).toBeUndefined()
    expect(deps.compute).not.toHaveBeenCalled()
  })

  it('reset: ждущие получают null, идущий не пишет в базу и память', async () => {
    const { deps, finish } = manual()
    const q = new AnalyzeQueue(deps, () => {}, 1)
    const running = q.request('a')
    const waiting = q.request('b')
    await tick()
    q.reset()
    expect(await waiting).toBeNull()
    finish.get('a')?.ok()
    expect(await running).toBeNull()
    expect(q.peek('a')).toBeUndefined()
    expect(deps.save).not.toHaveBeenCalled()
    expect(q.pending('a')).toBe(false)
  })
})

describe('Смена версии и области анализа', () => {
  it('отдаёт v1 во время чтения, не теряет при ошибке и заменяет только после успеха', async () => {
    const previous = result('old', 1)
    const { deps, finish } = manual({ old:previous })
    const q = new AnalyzeQueue(deps)
    const job = q.request('old')
    await tick()
    expect(q.peek('old')).toBe(previous)
    finish.get('old')!.fail('offline')
    expect(await job).toBe(previous)
    expect(await q.request('old')).toBe(previous)
    expect(deps.save).not.toHaveBeenCalled()
    q.forgetFailures()
    const retry = q.request('old')
    await tick()
    finish.get('old')!.ok()
    expect((await retry)?.version).toBe(ANALYSIS_VERSION)
    expect(q.peek('old')?.version).toBe(ANALYSIS_VERSION)
  })

  it('после сброса повтор того же ref не присоединяется к старому расчёту', async () => {
    const { deps, finish } = manual()
    const q = new AnalyzeQueue(deps, () => {}, 1)
    const old = q.request('same')
    await tick()
    const previous = finish.get('same')!
    q.reset()
    const current = q.request('same')
    expect(current).not.toBe(old)
    previous.ok()
    await tick()
    expect(await old).toBeNull()
    expect(finish.get('same')).not.toBe(previous)
    finish.get('same')!.ok()
    expect((await current)?.ref).toBe('same')
    expect(deps.save).toHaveBeenCalledTimes(1)
  })

  it('задержавшийся прогрев не затирает уже готовую новую версию', async () => {
    const { deps, finish } = manual()
    const q = new AnalyzeQueue(deps)
    let answer!: (value: Record<string, BlendAnalysis>) => void
    vi.mocked(deps.load).mockReturnValueOnce(new Promise(resolve => { answer = resolve }))
    const pending = q.warm(['same'])
    const job = q.request('same')
    await tick()
    finish.get('same')!.ok()
    await job
    answer({same: result('same',1)})
    await pending
    expect(q.peek('same')?.version).toBe(ANALYSIS_VERSION)
  })
})

describe('Следить только за нужными треками', () => {
  it('за 100 замен оставляет текущую пару, освобождает просроченные до декодирования', async () => {
    const { deps, started, finish } = manual()
    const q = new AnalyzeQueue(deps)
    q.follow('a','b')
    await tick()
    const [, a] = vi.mocked(deps.compute).mock.calls[0]
    const [, b] = vi.mocked(deps.compute).mock.calls[1]
    for (let i = 1; i <= 100; i++) q.follow('b', String(i))
    expect(a.aborted).toBe(true)
    expect(b.aborted).toBe(false)
    expect(q.stats().waiting).toBe(1)
    finish.get('a')!.ok()
    await tick()
    expect(started).toEqual(['a','b','100'])
    expect(q.peek('a')).toBeUndefined()
    expect(q.failure('a')).toBeUndefined()
    finish.get('b')!.ok()
    finish.get('100')!.ok()
    await tick()
    expect(deps.save).toHaveBeenCalledTimes(2)
    expect(q.stats().running).toBe(0)
  })
  it('A → B → A не запускает две загрузки одного временного файла', async () => {
    const {deps,started,finish} = manual()
    const q = new AnalyzeQueue(deps)
    q.follow('a')
    await tick()
    const old = finish.get('a')!
    q.follow('b')
    q.follow('a')
    await tick()
    expect(started).toEqual(['a'])
    old.ok()
    await tick()
    expect(started).toEqual(['a','a'])
    expect(deps.save).not.toHaveBeenCalled()
    finish.get('a')!.ok()
    await tick()
    expect(q.peek('a')).toBeDefined()
  })
  it('совместный заказ редактора переживает отключение автосведения', async () => {
    const {deps,finish} = manual()
    const q = new AnalyzeQueue(deps)
    q.follow('a')
    const pinned = q.request('a','party')
    q.follow()
    await tick()
    finish.get('a')!.ok()
    expect((await pinned)?.ref).toBe('a')
    expect(deps.save).toHaveBeenCalledOnce()
  })
  it('сброс до позднего ответа SQLite не начинает чтение файла', async () => {
    const {deps} = manual()
    const q = new AnalyzeQueue(deps)
    q.follow('a','b')
    q.reset()
    await tick()
    expect(deps.compute).not.toHaveBeenCalled()
    expect(q.stats().ready).toBe(0)
  })
})
