import { expect, it } from 'vitest'
import { plannedWallMs } from './controller.svelte'
import type { BlendKind, TransitionPlan } from './planner'
import fixture from './wall-time.fixture.json'

// Общие векторы с iOS и Android (`BlendWallTimeTests` / `BlendWallTimeTest`): сколько длится отрезок перехода
// в секундах на часах. `smoothMs` — плавный ход темпа A → B (ПК), `heldMs` — темп A держится (телефоны, «Ровный темп»).
for (const v of fixture.cases) {
  it(v.name, () => {
    const plan = {
      kind: v.kind as BlendKind, sync: v.sync, bars: v.bars, outMs: 60_000, endAMs: 90_000, inMs: 0, inAtBar: 0,
      tempoA: v.tempoA, tempoB: v.tempoB, beatRatio: v.beatRatio, shift: 0, gainDb: 0, cutOutMs: 0, cutInMs: 0,
      score: 1, parts: { tempo: 1, key: 1, energy: 1, phrases: 1, cut: 1, vocal: 1, fit: 1, rating: 1 },
    } satisfies TransitionPlan
    expect(plannedWallMs(plan, v.fromBar, v.toBar, false)).toBeCloseTo(v.smoothMs, 6)
    expect(plannedWallMs(plan, v.fromBar, v.toBar, true)).toBeCloseTo(v.heldMs, 6)
  })
}
