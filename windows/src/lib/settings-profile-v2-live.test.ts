import { describe, expect, it, vi } from 'vitest'
import { MAX_PROFILE_V2_BYTES, profileImportGate, profileMayApply, profileRestoreMode, publishProfileV2Overlay, readProfileFile, watchProfileV2Scope, type ProfileV2Overlay } from './settings-profile-v2-live'
import { importScopeEpoch, invalidateImportScope } from './import-scope'
import { parseProfile, shareURL } from '../../../shared/settings-profile'

describe('Windows profile V2: separate from old links', () => {
  it('keeps V1 files and links on the original codec, never promoting them to full profiles', async () => {
    const raw = 'v1.windows.mode=focus~language=en'
    expect(await readProfileFile(new Blob([raw, '\r\n']))).toEqual({ kind: 'preset', raw })
    expect(shareURL(parseProfile(raw, 'windows')!)).toBe(`https://try-sonar.ru/settings-share/#${raw}`)
    const full = '["sonarprefs",2,"windows",[["appearance.mode","dark"]]]'
    expect(parseProfile(full, 'windows')).toBeNull()
    expect(parseProfile(encodeURIComponent(full), 'windows')).toBeNull()
    expect(await readProfileFile(new Blob([full]))).toEqual({ kind: 'full', bytes: new TextEncoder().encode(full) })
  })

  it('сохраняет «Вечер, ]» в пресете эквалайзера на границе 65 536 байт UTF-8', async () => {
    const presets = [['Вечер, ]', Array(12).fill(0)]]
    const json = JSON.stringify(['sonarprefs', 2, 'windows', [['audio.eq_presets', presets]]])
    const padding = ' '.repeat(MAX_PROFILE_V2_BYTES - new Blob([json]).size)
    const file = new Blob([json, padding])
    expect(file.size).toBe(65_536)
    const result = await readProfileFile(file)
    if (result.kind !== 'full') throw new Error(result.kind)
    expect(new TextDecoder('utf-8', { fatal: true }).decode(result.bytes)).toBe(json + padding)
    expect(await readProfileFile(new Blob([file, ' ']))).toEqual({ kind: 'too-large' })
  })

  it('rejects overlong or incomplete reads and passes original UTF-8 and BOM through for strict native validation', async () => {
    const neverRead = vi.fn()
    expect(await readProfileFile({ size: MAX_PROFILE_V2_BYTES + 1, slice: neverRead })).toEqual({ kind: 'too-large' })
    expect(neverRead).not.toHaveBeenCalled()
    const bytes = new Uint8Array([0xef, 0xbb, 0xbf, 0xc3, 0x28])
    expect(await readProfileFile(new Blob([bytes]))).toEqual({ kind: 'full', bytes })
    expect(await readProfileFile(new Blob(['v1.windows.mode=ñ']))).toEqual({ kind: 'invalid' })
    expect(await readProfileFile({ size: bytes.length + 1, slice: () => new Blob([bytes]) })).toEqual({ kind: 'invalid' })
  })

  it('never applies after dismissal, stale chooser, or same-account relogin', async () => {
    let epoch = 5
    const gate = profileImportGate(() => epoch, () => 'scope-A')
    const apply = vi.fn(async () => null)
    const cancelled = gate.begin(); gate.cancel()
    expect(await gate.confirm(cancelled, apply)).toEqual({ applied: false })
    const replaced = gate.begin(); gate.begin()
    expect(await gate.confirm(replaced, apply)).toEqual({ applied: false })
    const stale = gate.begin(); epoch += 2
    expect(await gate.confirm(stale, apply)).toEqual({ applied: false })
    expect(apply).not.toHaveBeenCalled()
  })

  it('до уведомления A → B → A старая сессия не открывает превью и не даёт применить файл', async () => {
    let stamp: string | undefined = 'scope-A-1'
    const gate = profileImportGate(() => 1, () => stamp)
    const selection = gate.begin()
    stamp = 'scope-A-3'
    const apply = vi.fn(async () => null)
    expect(gate.current(selection)).toBe(false)
    expect(await gate.confirm(selection, apply)).toEqual({ applied: false })
    stamp = undefined
    const unknown = gate.begin()
    expect(await gate.confirm(unknown, apply)).toEqual({ applied: false })
    expect(apply).not.toHaveBeenCalled()
  })

  it('пропускает ровно 65 536 байт, чтение ограничено при неверном размере', async () => {
    const full = new Blob([new Uint8Array(MAX_PROFILE_V2_BYTES)])
    expect((await readProfileFile(full)).kind).toBe('full')
    const slice = vi.fn(() => new Blob([new Uint8Array(MAX_PROFILE_V2_BYTES + 1)]))
    expect(await readProfileFile({ size: 1, slice })).toEqual({ kind: 'too-large' })
    expect(slice).toHaveBeenCalledWith(0, MAX_PROFILE_V2_BYTES + 1)
  })

  it('после A → B → A за один тик отбрасывает старый ответ даже при совпадении метки аккаунта', async () => {
    let account = 'A'
    const gate = profileImportGate(importScopeEpoch, () => account)
    const pending = gate.confirm(gate.begin(), async () => 'old')
    account = 'B'
    invalidateImportScope()
    account = 'A'
    invalidateImportScope()
    expect(await pending).toEqual({ applied: false })
    const fresh = gate.begin()
    expect(await gate.confirm(fresh, async () => 'new')).toEqual({ applied: true, value: 'new' })
  })

  it('only invokes Apply once and ignores an old completion after the session changes', async () => {
    let epoch = 1
    const gate = profileImportGate(() => epoch, () => 'scope-A')
    const ticket = gate.begin()
    let completed!: (value: string) => void
    const apply = vi.fn(() => new Promise<string>(resolve => { completed = resolve }))
    const first = gate.confirm(ticket, apply)
    expect(await gate.confirm(ticket, apply)).toEqual({ applied: false })
    epoch++
    completed('ok')
    expect(await first).toEqual({ applied: false })
    expect(apply).toHaveBeenCalledTimes(1)
    const another = gate.begin()
    expect(await gate.confirm(another, async () => 'ok')).toEqual({ applied: true, value: 'ok' })
  })
})


describe('live overlay follows only a verified native scope', () => {
  const flush = async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() }
  it('does not load as guest before account resolution; stale A/B replies never restore another scope', async () => {
    let ready!: () => void, boundary!: () => void, epoch = 1
    const waiting: ((value: ProfileV2Overlay) => void)[] = []
    const load = vi.fn(() => new Promise<ProfileV2Overlay>(resolve => waiting.push(resolve)))
    const accept = vi.fn()
    const stop = watchProfileV2Scope({
      accountReady: new Promise<void>(resolve => { ready = resolve }), scopeEpoch: () => epoch,
      onScopeChange: fn => { boundary = fn; return () => {} }, load, accept,
    })
    try {
      await flush()
      expect(load).not.toHaveBeenCalled()
      ready(); await flush(); expect(load).toHaveBeenCalledTimes(1)
      epoch++; boundary(); await flush()
      expect(accept).toHaveBeenLastCalledWith({ values: [] })
      epoch++; boundary(); await flush()
      waiting[0]({ values: [['appearance.mode','wrong A']] })
      waiting[1]({ values: [['appearance.mode','wrong B']] })
      await flush(); expect(accept).toHaveBeenLastCalledWith({ values: [] })
      publishProfileV2Overlay({ values: [['appearance.mode','light']] })
      waiting[2]({ values: [['appearance.mode','stale A snapshot']] })
      await flush()
      expect(accept).toHaveBeenLastCalledWith({ values: [['appearance.mode','light']] })
      expect(accept.mock.calls).toEqual([[{ values: [] }], [{ values: [] }], [{ values: [['appearance.mode','light']] }]])
    } finally { stop() }
  })

  it('only enables a partial apply when native approved the specific nonblocked plan', () => {
    const safe = { key: 'appearance.mode', group: 'appearance', before: 'dark', after: 'light' }
    const blocked = { key: 'player.tempo.reverb', group: 'audio', before: false, after: true, blocked: 'Sonar Deep' }
    expect(profileMayApply({ token: '1', rows: [] })).toBe(false)
    expect(profileMayApply({ token: '1', rows: [safe] })).toBe(true)
    expect(profileMayApply({ token: '1', rows: [safe, blocked] })).toBe(false)
    expect(profileMayApply({ token: '1', rows: [blocked], allowPartial: true })).toBe(false)
    expect(profileMayApply({ token: '1', rows: [safe, blocked], allowPartial: true })).toBe(true)
  })
})


describe('restoring the existing local queue', () => {
  it('uses the verified queue override over a base none without clearing the snapshot', () => {
    expect(profileRestoreMode('none', 'queue', true)).toEqual({ mode: 'queue', clearSnapshot: false })
    expect(profileRestoreMode('none', undefined, true)).toEqual({ mode: 'none', clearSnapshot: true })
  })
  it('never clears on an unavailable scope or because of an imported none override', () => {
    expect(profileRestoreMode('none', 'queue', false)).toEqual({ mode: 'none', clearSnapshot: false })
    expect(profileRestoreMode('queue', 'none', true)).toEqual({ mode: 'none', clearSnapshot: false })
  })
})
