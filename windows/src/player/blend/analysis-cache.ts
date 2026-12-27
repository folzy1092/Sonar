import { ANALYSIS_VERSION, type BlendAnalysis } from './analysis'
import { KEY_CONF_MIN } from './key'
import { sectionRoles } from './sections'
import { BPM_NORM_MIN, BPM_NORM_MAX } from './tempo'

const unit = (x: number) => Number.isFinite(x) && x >= 0 && x <= 1
const index = (x: number, max: number) => Number.isInteger(x) && x >= 0 && x <= max
const kinds = new Set(['intro', 'body', 'build', 'drop', 'outro'])

/** Одинаковая проверка записи воркера и чтения из SQLite, включая согласованность всех версий. */
export function validAnalysis(a: BlendAnalysis, ref: string, version: number): boolean {
  if (!a || a.ref !== ref || a.version !== version || (version !== 1 && version !== 2 && version !== ANALYSIS_VERSION)) return false
  if (!Number.isSafeInteger(a.durationMs) || a.durationMs < 1 ||
    !index(a.startMs, a.durationMs) || !index(a.endMs, a.durationMs) || a.startMs > a.endMs ||
    !Number.isFinite(a.bpm) || a.bpm < BPM_NORM_MIN || a.bpm > BPM_NORM_MAX ||
    !Number.isFinite(a.beatMs) || Math.abs(a.beatMs - 60000 / a.bpm) > 0.1 ||
    !Number.isFinite(a.firstBeatMs) || !index(a.downbeat, 3) || typeof a.gridStable !== 'boolean' ||
    !unit(a.bpmConf) || !unit(a.keyConf) || !(a.key === null || index(a.key, 23)) || !Number.isFinite(a.loudness))
    return false
  const bars = a.bars
  if (!Array.isArray(bars?.energy)) return false
  const n = bars.energy.length
  if (version >= 3 && (!Array.isArray(a.localLufs) || !a.localLufs.length ||
      Math.abs(a.localLufs.length - Math.ceil(a.durationMs / 1000)) > 1 ||
      !a.localLufs.every(v => Number.isFinite(v) && v >= -70 && v <= 60) ||
      !Array.isArray(bars.highAttack) || bars.highAttack.length !== n || !bars.highAttack.every(unit))) return false
  if (![bars.energy, bars.low, bars.mid, bars.onsets].every(xs =>
    Array.isArray(xs) && xs.length === n && xs.every(unit))) return false
  if (version >= 2 && !(Array.isArray(bars.kicks) && bars.kicks.length === n &&
    bars.kicks.every(mask => index(mask, 0xffff)))) return false
  if (version >= 2 && (bars.pulse !== undefined || bars.accents !== undefined)) {
    if (!Array.isArray(bars.pulse) || bars.pulse.length !== n || !bars.pulse.every(v => v === -1 || index(v, 100)) ||
      !Array.isArray(bars.accents) || bars.accents.length !== n || !bars.accents.every(v => index(v, 15))) return false
  }
  if (version >= 2 && (bars.localKey !== undefined || bars.localKeyConf !== undefined)) {
    if (!Array.isArray(bars.localKey) || bars.localKey.length !== n || !bars.localKey.every(v => v === -1 || index(v, 23)) ||
      !Array.isArray(bars.localKeyConf) || bars.localKeyConf.length !== n || !bars.localKeyConf.every(v => index(v, 100))) return false
  }
  if (version >= 2 && a.sections !== undefined) {
    if (!Array.isArray(a.sections) || a.sections.length !== a.phrases?.length ||
      !a.sections.every((s,i) => s && sectionRoles.includes(s.role) && unit(s.confidence) &&
        s.bar === a.phrases[i]?.bar)) return false
  }
  return Array.isArray(a.phrases) && (n === 0 ? a.phrases.length === 0 : a.phrases[0]?.bar === 0) &&
    a.phrases.every((p, i) => p && kinds.has(p.kind) && index(p.bar, n - 1) &&
      (i === 0 || p.bar > a.phrases[i - 1].bar))
}

export function decodeAnalysis(ref: string, version: number, data: string): BlendAnalysis | undefined {
  if (typeof data !== 'string' || data.length > 512 * 1024) return
  try {
    const a = JSON.parse(data) as BlendAnalysis
    // Старый Codable пропускал неизвестную тональность. При уверенной оценке отсутствие поля — ошибка.
    if (a && a.key === undefined && unit(a.keyConf) && a.keyConf <= KEY_CONF_MIN) a.key = null
    if (!validAnalysis(a, ref, version)) return
    if (version < 3) {
      delete a.localLufs
      delete a.bars.highAttack
    }
    if (version === 1) {
      delete a.sections
      delete a.bars.kicks
      delete a.bars.pulse
      delete a.bars.accents
      delete a.bars.localKey
      delete a.bars.localKeyConf
    }
    return a
  } catch {
    return
  }
}
