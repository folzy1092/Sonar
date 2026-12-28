// В приложении известны только номер предложения, имена для просмотра и подтверждённые local:.
// Проводник и индекс остаются в Rust. Повторное перетаскивание отменяет предыдущий просмотр.
import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { confirm } from '../lib/confirm.svelte'
import { t } from '../lib/i18n.svelte'
import { tracksText } from '../lib/format'
import { captureLibraryScope, onLibraryScopeChange } from '../lib/library-scope'
import { settings } from '../lib/settings.svelte'
import { toast } from '../lib/toast.svelte'
import { offline } from '../lib/offline.svelte'
import { isLocalRef } from '../lib/services'
import type { Track } from '../lib/api'
import { player } from './player.svelte'

interface Preview {
  id: number
  names: string[]
  folder: string | null
  skipped: number
  truncated: boolean
}

interface Accepted { tracks: Track[]; copied: number }

interface Operation {
  id?: number
  dialog?: number
  committing?: boolean
}

export const MAX_QUEUE_FILES = 256
let current: Operation | null = null

function dialogId() { return confirm.current?.id }

function clear() {
  const op = current
  current = null
  if (!op) return
  if (op.dialog !== undefined && confirm.current?.id === op.dialog) confirm.answer(false)
  if (op.id !== undefined && !op.committing) void invoke('queue_files_cancel', { id: op.id }).catch(() => {})
}

function sameSelection(ids: readonly number[], refs: readonly string[]) {
  const selected = new Set(ids)
  const present = player.order.filter(i => selected.has(player.entryIds[i]))
  return present.length === refs.length && present.every((idx, i) => player.entryIds[idx] === ids[i] && player.tracks[idx]?.ref === refs[i])
}

export function copySelection(selected: ReadonlySet<number>) {
  const ordered = player.order.filter(i => selected.has(player.entryIds[i]))
  if (!ordered.length || ordered.length !== selected.size) return null
  const refs = ordered.map(i => player.tracks[i].ref)
  return refs.every(isLocalRef) ? { ids: ordered.map(i => player.entryIds[i]), refs } : null
}

type Selection = NonNullable<ReturnType<typeof copySelection>>

let dragging = false
export async function dragFiles(input: Selection) {
  const scopeToken = settings.verifiedProfileStamp()
  if (!scopeToken || current || dragging || confirm.current || player.sharedSessionProtected ||
      !input.refs.length || input.refs.length > MAX_QUEUE_FILES || input.ids.length !== input.refs.length ||
      !input.refs.every(isLocalRef) || !sameSelection(input.ids, input.refs)) return
  const scope = captureLibraryScope()
  dragging = true
  try {
    await invoke<boolean>('queue_drag_out', { refs: input.refs, scopeToken })
  } catch {
    if (scope()) toast.show(t('Не удалось скопировать файлы'))
  } finally {
    dragging = false
  }
}

// Клик и клавиатура оставляют выбор папки. Захват нужен только до передачи мыши Проводнику.
export function fileGrip(node: HTMLButtonElement, read: () => Selection | null) {
  if (!/Windows/.test(navigator.userAgent)) return
  let start: { id: number; x: number; y: number; input: Selection; current: () => boolean } | null = null
  let moved = false
  function down(e: PointerEvent) {
    moved = false
    start = null
    if (e.pointerType !== 'mouse' || e.button !== 0 || node.disabled) return
    const input = read()
    if (!input) return
    node.setPointerCapture(e.pointerId)
    start = { id: e.pointerId, x: e.clientX, y: e.clientY, input, current: captureLibraryScope() }
  }
  function move(e: PointerEvent) {
    if (!start || e.pointerId !== start.id || !(e.buttons & 1) || Math.hypot(e.clientX - start.x, e.clientY - start.y) < 6) return
    const hit = start
    start = null
    moved = true
    node.releasePointerCapture(e.pointerId)
    const now = read()
    if (!node.disabled && hit.current() && now && now.ids.length === hit.input.ids.length &&
        now.ids.every((id, i) => id === hit.input.ids[i])) void dragFiles(hit.input)
  }
  function click(e: MouseEvent) {
    if (moved && e.detail > 0) {
      e.preventDefault()
      e.stopImmediatePropagation()
    }
    moved = false
  }
  function end() { start = null }
  const listeners = new AbortController()
  const signal = listeners.signal
  node.addEventListener('pointerdown', down, { signal })
  node.addEventListener('pointermove', move, { signal })
  node.addEventListener('lostpointercapture', end, { signal })
  node.addEventListener('click', click, { capture: true, signal })
  return { destroy: () => listeners.abort() }
}

export async function reviewFiles(input: number | NonNullable<ReturnType<typeof copySelection>>) {
  // WebView тоже может получить drop, если пользователь вернул захват в наше окно.
  if (dragging) {
    if (typeof input === 'number') await invoke('queue_files_cancel', { id: input }).catch(() => {})
    return
  }
  const copy = typeof input !== 'number'
  const scopeToken = settings.verifiedProfileStamp()
  if (current?.committing || (confirm.current && dialogId() !== current?.dialog)) return
  clear()
  if (!scopeToken) return
  if (player.sharedSessionProtected) return toast.show(t('Сначала выйди из общей сессии'))
  if (copy && input.refs.length > MAX_QUEUE_FILES) return toast.show(t('Выбери не больше {n} файлов', { n: MAX_QUEUE_FILES }))
  const op: Operation = { id: copy ? undefined : input }
  current = op
  const scope = captureLibraryScope()
  const valid = () => current === op && scope() && scopeToken === settings.verifiedProfileStamp()
  const empty = !player.current
  const intent = player.intentGeneration
  const context = player.context
  const first = player.entryIds[0]
  const sameQueue = () => !player.sharedSessionProtected && (copy
    ? sameSelection(input.ids, input.refs)
    : empty === !player.current && context === player.context && first === player.entryIds[0] && (!empty || intent === player.intentGeneration))
  const pending = t('Проверяю файлы…')
  const changed = () => toast.show(t('Очередь изменилась. Повтори выбор.'))
  const failed = () => toast.show(copy ? t('Не удалось скопировать файлы') : t('Файлы изменились. Перетащи их ещё раз.'))
  try {
    if (!copy) toast.show(pending)
    const preview = copy
      ? await invoke<Preview | null>('queue_copy_preview', { refs: input.refs, title: t('Выбрать папку для копий'), scopeToken })
      : await invoke<Preview>('queue_drop_preview', { id: input, scopeToken })
    if (!valid() || !preview) return
    op.id = preview.id
    if (!copy && toast.text === pending) toast.hide()
    if (!preview.names.length) return toast.show(preview.truncated
      ? t('Показана только часть папки. Выбери меньше файлов.') : t('Подходящих файлов нет'))
    if (!sameQueue() || dialogId() !== undefined) return changed()
    const notes = [
      !copy && t('Файлы вне медиатеки доступны до выхода из аккаунта или закрытия Sonar.'),
      preview.truncated && t('Показана только часть папки. Выбери меньше файлов.'),
      preview.skipped && t('Пропущено: {n}', { n: preview.skipped }),
    ].filter(Boolean)
    const question = confirm.ask({
      title: copy ? t('Скопировать в папку «{name}»', { name: preview.folder ?? '' }) : t('Файлы для очереди'),
      text: notes.join(' '),
      preview: { title: tracksText(preview.names.length), lines: preview.names, scroll: true },
      yes: copy ? t('Скопировать файлы') : empty ? t('Добавить и начать воспроизведение') : t('В очередь'),
      no: t('Отмена'),
    })
    op.dialog = dialogId()
    if (!await question || !valid()) return
    if (!sameQueue()) return changed()
    op.committing = true
    const { tracks, copied } = await invoke<Accepted>('queue_files_accept', { id: preview.id, scopeToken })
    if (!valid()) return
    if (copy) {
      const skipped = preview.names.length - copied + preview.skipped
      return toast.show([t('Скопировано: {n}', { n: copied }), skipped && t('Пропущено: {n}', { n: skipped })].filter(Boolean).join(' · '))
    }
    if (!sameQueue()) return changed()
    if (tracks.length !== preview.names.length || !tracks.every(row => isLocalRef(row.ref))) return failed()
    offline.includeQueueFiles(tracks)
    await player.addToQueue(tracks, false)
    if (valid()) toast.show(t('Треки добавлены в очередь'))
  } catch {
    if (valid()) failed()
  } finally {
    if (current === op) clear()
  }
}

export function watchQueueFiles() {
  let live = true
  const unlisten = listen<number>('queue-files-dropped', e => {
    if (live && Number.isSafeInteger(e.payload)) void reviewFiles(e.payload)
  }).catch(() => undefined)
  const reset = onLibraryScopeChange(clear)
  return () => {
    live = false
    reset()
    clear()
    void unlisten.then(stop => stop?.())
  }
}
