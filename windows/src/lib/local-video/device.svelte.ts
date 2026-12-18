import { SvelteMap } from 'svelte/reactivity'
import { clampOffset } from './timeline'
import { saveVideo, savedVideo, validRef, videoFile, type VideoHandle } from './storage'

interface Entry {
  file?: File
  handle?: VideoHandle
  offset: number
  state: 'available' | 'permission' | 'missing' | 'invalid' | 'empty'
  persistent: boolean
}
interface FilePicker { (options: { multiple: false; types: { description: string; accept: Record<string, string[]> }[] }): Promise<VideoHandle[]> }
const blank = (): Entry => ({ offset: 0, state: 'empty', persistent: false })
const options = { multiple: false as const, types: [{ description: 'Video', accept: { 'video/mp4': ['.mp4', '.m4v'], 'video/webm': ['.webm'], 'video/quicktime': ['.mov'], 'video/ogg': ['.ogv'] } }] }
const pref = 'sonar.local-video.enabled.v1'
class DeviceVideo {
  entries = new SvelteMap<string, Entry>()
  private reads = new Map<string, Promise<void>>()
  private generation = new Map<string, number>()
  private writes = new Map<string, Promise<void>>()
  enabled = $state(false)

  constructor() { try { this.enabled = localStorage.getItem(pref) === '1' } catch { /* private browsing */ } }
  toggle(value: boolean) {
    this.enabled = value
    try { localStorage.setItem(pref, value ? '1' : '0') } catch { /* device memory still works */ }
  }
  entry(ref: string) { return this.entries.get(ref) ?? blank() }
  private next(ref: string) { const seq = (this.generation.get(ref) ?? 0) + 1; this.generation.set(ref, seq); return seq }
  private current(ref: string, seq: number) { return seq === this.generation.get(ref) }
  private write(ref: string, operation: () => Promise<void>) {
    const prev = this.writes.get(ref)
    const work = (prev ?? Promise.resolve()).catch(() => undefined).then(operation)
    this.writes.set(ref, work)
    const clean = () => { if (this.writes.get(ref) === work) this.writes.delete(ref) }
    void work.then(clean, clean)
    return work
  }
  async load(ref: string) {
    if (!validRef(ref) || this.entries.has(ref)) return
    const old = this.reads.get(ref)
    if (old) return old
    const seq = this.next(ref)
    const work = (async () => {
      try {
        const value = await savedVideo(ref)
        if (!this.current(ref, seq)) return
        if (!value) return
        const base: Entry = { ...value, persistent: true, state: 'permission' }
        if (!value.handle.queryPermission || (await value.handle.queryPermission({ mode: 'read' })) !== 'granted') {
          if (this.current(ref, seq)) this.entries.set(ref, base)
        } else await this.readFile(ref, seq, base)
      } catch { /* no permission/database; keep default backdrop */ }
      finally { this.reads.delete(ref) }
    })()
    this.reads.set(ref, work)
    return work
  }
  private async readFile(ref: string, seq: number, entry: Entry) {
    try {
      const file = await entry.handle!.getFile()
      if (this.current(ref, seq)) this.entries.set(ref, videoFile(file) ? { ...entry, file, state: 'available' } : { ...entry, file: undefined, state: 'invalid' })
    } catch { if (this.current(ref, seq)) this.entries.set(ref, { ...entry, file: undefined, state: 'missing' }) }
  }
  async grant(ref: string) {
    const e = this.entry(ref)
    if (!e.handle?.requestPermission) return
    const seq = this.next(ref)
    try { if (await e.handle.requestPermission({ mode: 'read' }) === 'granted') await this.readFile(ref, seq, e) }
    catch { /* cancelled or denied by the user; no automatic prompt */ }
  }
  async choose(ref: string, fallback: HTMLInputElement) {
    if (!validRef(ref)) return
    const picker = (window as Window & { showOpenFilePicker?: FilePicker }).showOpenFilePicker
    if (!picker) { fallback.click(); return }
    // Call the chooser directly in the click gesture; never prompt on track or window change.
    const seq = this.next(ref)
    try {
      const [handle] = await picker.call(window, options)
      if (!handle || !this.current(ref, seq)) return
      const file = await handle.getFile()
      if (!this.current(ref, seq)) return
      await this.useFile(ref, seq, file, handle)
    } catch (e) {
      // A host may expose the method without granting the capability; standard file input remains usable.
      if ((e as DOMException)?.name !== 'AbortError' && this.current(ref, seq)) fallback.click()
    }
  }
  async sessionFile(ref: string, file?: File) {
    if (file && validRef(ref)) await this.useFile(ref, this.next(ref), file)
  }
  private async useFile(ref: string, seq: number, file: File, handle?: VideoHandle) {
    if (!videoFile(file)) { if (!this.entry(ref).file) this.entries.set(ref, { ...blank(), state: 'invalid' }); return }
    const e: Entry = { file, handle, offset: 0, persistent: !!handle, state: 'available' }
    this.entries.set(ref, e); this.toggle(true)
    try { await this.write(ref, () => saveVideo(ref, handle ? { handle, offset: 0 } : null)) }
    catch { if (this.current(ref, seq)) this.entries.set(ref, { ...this.entry(ref), persistent: false }) }
  }
  async offset(ref: string, offset: number) {
    const e = this.entries.get(ref)
    if (!e) return
    const next = { ...e, offset: clampOffset(offset) }
    this.entries.set(ref, next)
    if (e.handle) { try { await this.write(ref, () => saveVideo(ref, { handle: e.handle!, offset: next.offset })) } catch { /* current session still works */ } }
  }
  async forget(ref: string) {
    if (!validRef(ref)) return
    this.next(ref); this.entries.set(ref, blank())
    await this.write(ref, () => saveVideo(ref, null))
  }
}
export const deviceVideo = new DeviceVideo()
