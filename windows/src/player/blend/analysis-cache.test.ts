import { describe, expect, it } from 'vitest'
import { analyze } from './analysis'
import { decodeAnalysis } from './analysis-cache'
import { SAMPLE_RATE } from './features'

const current = analyze(new Float32Array(SAMPLE_RATE * 20), 'local:1')
const load = (value: unknown, version = current.version) => decodeAnalysis('local:1', version, JSON.stringify(value))
describe('Формат карты трека', () => {
  it('старые и новые версии делят основные признаки и проверяют соответствие идентификатора', () => {
    expect(load(current)).toEqual(current)
    const old = {...current,version:1,bars:{...current.bars, kicks:undefined}}
    expect(load(old,1)?.bpm).toBe(current.bpm)
    expect(load(old)).toBeUndefined()
    expect(load({...current,ref:'local:2'})).toBeUndefined()
    expect(load({...current,version:4},4)).toBeUndefined()
    expect(load({...current,version:2},2)?.localLufs).toBeUndefined()
    expect(load({...current,version:2},2)?.bars.kicks).toEqual(current.bars.kicks)
    expect(load({...current,localLufs:[]})).toBeUndefined()
    expect(load({...current,bars:{...current.bars,highAttack:[2]}})).toBeUndefined()
  })
  it('читает раннюю v2, отклоняет частичные данные о надёжности и акцентах', () => {
    const { pulse, accents, ...bars } = current.bars
    expect(load({...current,bars})?.bars).toEqual(bars)
    expect(load({...current,version:1},1)?.bars.pulse).toBeUndefined()
    for (const partial of [{ pulse }, { accents }, { pulse, accents: [] },
      { pulse: pulse!.map(() => -2), accents }, { pulse, accents: accents!.map(() => 16) }])
      expect(load({...current,bars:{...bars,...partial}})).toBeUndefined()
  })
  it('не принимает неполный локальный ключ', () => {
    const {localKey, localKeyConf, ...bars} = current.bars
    for (const partial of [{ localKey }, { localKeyConf }, { localKey, localKeyConf: [] },
      { localKey: localKey!.map(() => 24), localKeyConf }, { localKey, localKeyConf: localKeyConf!.map(() => 101) }])
      expect(load({...current,bars:{...bars,...partial}})).toBeUndefined()
  })
  it('не принимает сдвинутые границы и подмену роли', () => {
    const sections = current.sections!
    for (const partial of [sections.slice(1), ...[{bar:1}, {confidence:1.1}, {role:'foo'}].map(x =>
      [{...sections[0], ...x}, ...sections.slice(1)])])
      expect(load({...current, sections:partial})).toBeUndefined()
  })
  it('не восстанавливает оборванную карту и не принимает выход за пределы такта', () => {
    const masks = current.bars.kicks!
    expect(masks.length).toBeGreaterThan(0)
    for (const kicks of [null,undefined,{},masks.slice(1),...[65536, -1, .5, null, '1'].map(first=>[first,...masks.slice(1)])])
      expect(load({...current,bars:{...current.bars,kicks}})).toBeUndefined()
    for (const change of [{bpm:0},{phrases:[{}]},{beatMs:-1},{endMs:current.durationMs+100},{bars:{...current.bars,mid:[]}}])
      expect(load({...current,...change})).toBeUndefined()
    expect(decodeAnalysis('local:1',2,JSON.stringify(current).slice(0,-1))).toBeUndefined()
  })
})

it('старый JSON со слабой оценкой может опустить неизвестный key', () => {
  const {key: _, ...old} = current
  expect(load({...old,keyConf:.05})?.key).toBeNull()
  expect(load({...old,keyConf:.9})).toBeUndefined()
  expect(load({...old,keyConf:.05,key:'null'})).toBeUndefined()
})
