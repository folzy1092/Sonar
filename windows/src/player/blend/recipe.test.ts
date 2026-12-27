import { describe, expect, it, vi } from 'vitest'
import { editor, type LaneChoice } from './lanes'
import type { PreviewBinding } from './saved-preview'
import type { TransitionPlan } from './planner'
import { shareRecipe, openRecipe } from './recipe'

import vectors from '../../../../shared/studio/recipes.json'

function pair() {
  const source = { stable: true, durationMs: 120000 }
  const choice: LaneChoice = {
    sourceA: { ...source }, sourceB: { ...source }, bpmA: 120, bpmB: 120,
    plan: { kind: 'bass', bars: 8, inAtBar: 0, outMs: 84000, endAMs: 100000, cutOutMs: 0,
      inMs: 0, tempoA: 120, tempoB: 120, beatRatio: 1, gainDb: 0, sync: true } as TransitionPlan,
  }
  const binding: PreviewBinding = {
    address:{owner:'private-user',context:'https://never.example',refs:['local:one','local:two'],indices:[8,9],entries:[71,72]},
    current: () => true,
    read: vi.fn(async ref => new TextEncoder().encode(ref.endsWith('one') ? 'first-private-file' : 'second-private-file').buffer),
  }
  return { choice, binding, markers:{start:1, end:31, swap:17 + 1/64}, signal: new AbortController().signal }
}
describe('Перенос правки перехода между локальными парами', () => {
  it.each(vectors)('F08 общий пример для $plan.kind сохраняет точные доли', async v => {
    const {binding,signal,choice} = pair()
    binding.read = async ref => new TextEncoder().encode(ref === binding.address.refs[0] ? v.first : v.second).buffer
    const {vocalPickup, bassSwapBar, ...fields} = v.plan
    choice.plan = {...choice.plan,...fields,kind:fields.kind as TransitionPlan['kind'],
      bassSwapBar:bassSwapBar ?? undefined, vocalPickup:vocalPickup ?? undefined}
    await expect(openRecipe(v.code,binding,choice,signal)).resolves.toEqual(v.markers)
  })

  it('при другой библиотеке и путях переносит только метки и не связывает два экспорта постоянным номером', async () => {
    const {binding, choice, markers, signal} = pair()
    const code = await shareRecipe(binding, choice, markers, signal)
    expect(code).not.toMatch(/private|never|https|local:|owner|context|title|url|indices|entries/i)
    expect(code).not.toEqual(await shareRecipe(binding, choice, markers, signal))
    binding.address = {owner:'other',context:null,refs:['local:new-one','local:new-two'],indices:[5,2],entries:[15,13]}
    expect(await openRecipe(code,binding,choice,signal)).toEqual(markers)
    expect(editor(choice)?.original).toEqual({start:0,end:32,swap:16})
  })

  it('отклоняет неизвестную версию, поля и недопустимые границы до чтения записи', async () => {
    const {binding, choice, markers, signal} = pair()
    const code = await shareRecipe(binding, choice, markers, signal)
    const row = JSON.parse(code)
    vi.mocked(binding.read).mockClear()
    for (const extra of [{version:2},{url:'https://never.example'},{owner:'x'},{swap:31},{end:0},
      {start:-9},{swap:16.001},{start:null},{end:'31'},{pair:''},{salt:'00'},{kind:'filter'}]) {
      await expect(openRecipe(JSON.stringify({...row,...extra}),binding,choice,signal)).rejects.toThrow()
    }
    for (const bad of ['[]','{','null','x'.repeat(10000),code.replace('{','{"version":0,')]) {
      await expect(openRecipe(bad,binding,choice,signal)).rejects.toThrow()
    }
    expect(binding.read).not.toHaveBeenCalled()
  })

  it('не ищет недостающую песню в сети и не заменяет другую версию', async () => {
    const {binding, choice, markers, signal} = pair()
    const code = await shareRecipe(binding, choice, markers, signal)
    binding.address.refs.reverse()
    await expect(openRecipe(code,binding,choice,signal)).rejects.toThrow('pair')
    binding.address.refs.reverse()
    choice.plan.outMs++
    await expect(openRecipe(code,binding,choice,signal)).rejects.toThrow('pair')
    choice.plan.outMs--
    binding.read = async () => new ArrayBuffer(0)
    await expect(openRecipe(code,binding,choice,signal)).rejects.toThrow('missing')
    binding.read = vi.fn(async () => { throw new Error('private path') })
    await expect(openRecipe(code,binding,choice,signal)).rejects.toThrow('missing')
    binding.address.refs[1] = 'sc:10'
    vi.mocked(binding.read).mockClear()
    await expect(openRecipe(code,binding,choice,signal)).rejects.toThrow('missing')
    expect(binding.read).not.toHaveBeenCalled()
  })

  it.each([0,1])('TRIAL24 замена файла %i той же длины по тому же адресу отменяет рецепт до отката', async side => {
    const {binding, choice, markers, signal} = pair()
    const code = await shareRecipe(binding,choice,markers,signal)
    const read = binding.read
    binding.read = async (...args) => {
      const bytes = await read(...args)
      if (args[0] === binding.address.refs[side]) {
        const data = new Uint8Array(bytes)
        data[Math.floor(data.length / 2)] ^= 1
      }
      return bytes
    }
    await expect(openRecipe(code,binding,choice,signal)).rejects.toThrow('pair')
    binding.read = read
    await expect(openRecipe(code,binding,choice,signal)).resolves.toEqual(markers)
  })

  it('устаревшая пара и отмена между A и B прерывают чтение', async () => {
    const {binding, choice, markers, signal} = pair()
    const code = await shareRecipe(binding,choice,markers,signal)
    const stop = new AbortController()
    binding.read = vi.fn(async () => { stop.abort(); return new ArrayBuffer(1) })
    await expect(openRecipe(code,binding,choice,stop.signal)).rejects.toThrow()
    expect(binding.read).toHaveBeenCalledTimes(1)
    binding.current = () => false
    await expect(shareRecipe(binding,choice,markers,signal)).rejects.toThrow()
    expect(binding.read).toHaveBeenCalledTimes(1)
  })

  it.each(['smooth','filter'] as const)('для %s не допускает скрытой правки баса', async kind => {
    const {binding, choice, signal} = pair()
    choice.plan.kind = kind
    const original = editor(choice)!.original
    const code = await shareRecipe(binding,choice,original,signal)
    expect(await openRecipe(code,binding,choice,signal)).toEqual(original)
    await expect(openRecipe(JSON.stringify({...JSON.parse(code),swap:3}),binding,choice,signal)).rejects.toThrow()
  })
})
