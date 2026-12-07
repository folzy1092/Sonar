// Вложения обращения (docs/WEB_ACCOUNT.md Э6): файлы грузятся по одному сразу после выбора, у каждого свой прогресс
// и кнопка «Убрать». XMLHttpRequest, а не fetch — только он отдаёт прогресс отправки. Форма ждёт, пока `busy()`
// не станет `false`. Имена файлов и тексты — только через textContent. Правила (тип, размер, ≤ 5) — в
// `lib/account-support.ts`.
import { MAX_FILES, fileProblem, readUpload, sizeLabel, supportErrorKind, type SizeUnits, type SupportErrorKind } from '../lib/account-support'
import type { Lang } from '../i18n'

export interface UploadStrings {
  readonly units: SizeUnits
  readonly queued: string
  readonly uploading: string
  readonly uploaded: string
  readonly remove: string
  /** «Убрать файл {name}» — для скринридера. */
  readonly removeFile: string
  readonly tooManyFiles: string
  readonly errors: Readonly<Record<'too_big' | 'bad_type' | 'storage_full' | 'too_many' | 'generic' | 'network', string>>
}

export interface Uploader {
  /** Ждут или идут загрузки. */
  busy: () => boolean
  /** Сколько файлов не загрузилось (их надо убрать). */
  failed: () => number
  count: () => number
  /** `id` загруженных файлов, в порядке выбора. */
  ids: () => string[]
  clear: () => void
}

interface Hooks {
  readonly lang: Lang
  /** Что-то изменилось: состояние кнопки отправки пересчитывается снаружи. */
  readonly onChange: () => void
  readonly onSessionLost: () => void
}

type ItemState = 'queued' | 'uploading' | 'done' | 'failed'

interface Item {
  readonly file: File
  readonly li: HTMLLIElement
  readonly bar: HTMLProgressElement
  readonly status: HTMLElement
  state: ItemState
  id: string | null
  xhr: XMLHttpRequest | null
}

interface Sent {
  readonly status: number
  readonly data: unknown
}

/** Одна загрузка. Сеть упала — `status: 0`; отмена снаружи — `null`. */
function send(file: File, xhr: XMLHttpRequest, onProgress: (percent: number) => void): Promise<Sent | null> {
  return new Promise((resolve) => {
    xhr.open('POST', '/api/web/support/uploads')
    xhr.responseType = 'text'
    xhr.setRequestHeader('Accept', 'application/json')
    xhr.upload.addEventListener('progress', (e) => {
      if (e.lengthComputable && e.total > 0) onProgress(Math.min(100, Math.round((e.loaded / e.total) * 100)))
    })
    xhr.addEventListener('load', () => {
      let data: unknown = null
      try {
        data = JSON.parse(xhr.responseText)
      } catch {
        data = null
      }
      resolve({ status: xhr.status, data })
    })
    xhr.addEventListener('error', () => resolve({ status: 0, data: null }))
    xhr.addEventListener('timeout', () => resolve({ status: 0, data: null }))
    xhr.addEventListener('abort', () => resolve(null))
    const form = new FormData()
    form.append('file', file, file.name)
    xhr.send(form)
  })
}

/** Оживляет блок вложений, склонированный из `<template data-sup-attach>`. */
export function createUploader(mount: HTMLElement, s: UploadStrings, hooks: Hooks): Uploader {
  const input = mount.querySelector<HTMLInputElement>('[data-up-input]')
  const addBtn = mount.querySelector<HTMLButtonElement>('[data-up-add]')
  const list = mount.querySelector<HTMLElement>('[data-up-list]')
  const note = mount.querySelector<HTMLElement>('[data-up-note]')
  const items: Item[] = []

  const showNote = (text: string) => {
    if (!note) return
    note.textContent = text
    note.hidden = text === ''
  }

  function paint(item: Item, errorText = ''): void {
    const { state } = item
    item.li.dataset.state = state
    item.bar.hidden = state !== 'uploading'
    if (state === 'queued') item.status.textContent = s.queued
    else if (state === 'uploading') item.status.textContent = s.uploading.replace('{n}', String(item.bar.value))
    else if (state === 'done') item.status.textContent = s.uploaded
    else item.status.textContent = errorText
    item.status.classList.toggle('is-error', state === 'failed')
  }

  function refresh(): void {
    if (addBtn) addBtn.disabled = items.length >= MAX_FILES
    hooks.onChange()
  }

  function row(file: File): Item {
    const name = document.createElement('span')
    name.className = 'up__name'
    name.textContent = file.name
    const size = document.createElement('span')
    size.className = 'up__size'
    size.textContent = sizeLabel(file.size, s.units, hooks.lang)
    const head = document.createElement('span')
    head.className = 'up__head'
    head.append(name, size)

    const bar = document.createElement('progress')
    bar.className = 'up__bar'
    bar.max = 100
    bar.value = 0
    bar.setAttribute('aria-label', file.name)
    bar.hidden = true

    const status = document.createElement('span')
    status.className = 'up__status'

    const text = document.createElement('span')
    text.className = 'up__text'
    text.append(head, bar, status)

    const remove = document.createElement('button')
    remove.type = 'button'
    remove.className = 'btn btn--ghost up__remove'
    remove.textContent = s.remove
    remove.setAttribute('aria-label', s.removeFile.replace('{name}', file.name))

    const li = document.createElement('li')
    li.className = 'up__item'
    li.append(text, remove)
    const item: Item = { file, li, bar, status, state: 'queued', id: null, xhr: null }
    remove.addEventListener('click', () => drop(item))
    return item
  }

  function drop(item: Item): void {
    const at = items.indexOf(item)
    if (at < 0) return
    items.splice(at, 1)
    item.xhr?.abort()
    item.li.remove()
    showNote('')
    refresh()
    pump()
  }

  function failWith(item: Item, kind: SupportErrorKind | 'network'): void {
    item.state = 'failed'
    const key = kind === 'network' ? 'network' : kind === 'too_big' || kind === 'bad_type' || kind === 'storage_full' || kind === 'too_many' ? kind : 'generic'
    paint(item, s.errors[key])
  }

  async function upload(item: Item): Promise<void> {
    item.state = 'uploading'
    paint(item)
    const xhr = new XMLHttpRequest()
    item.xhr = xhr
    const sent = await send(item.file, xhr, (percent) => {
      item.bar.value = percent
      paint(item)
    })
    item.xhr = null
    if (sent === null || !items.includes(item)) return
    const file = sent.status >= 200 && sent.status < 300 ? readUpload(sent.data) : null
    if (file) {
      item.state = 'done'
      item.id = file.id
      paint(item)
    } else if (sent.status === 0) {
      failWith(item, 'network')
    } else {
      const kind = supportErrorKind(sent.status, sent.data, true)
      if (kind === 'unauthorized') return hooks.onSessionLost()
      failWith(item, kind)
    }
    refresh()
    pump()
  }

  /** По одному: следующий файл стартует, когда предыдущий закончил. */
  function pump(): void {
    if (items.some((i) => i.state === 'uploading')) return
    const next = items.find((i) => i.state === 'queued')
    if (next) void upload(next)
  }

  function add(files: readonly File[]): void {
    showNote('')
    for (const file of files) {
      if (items.length >= MAX_FILES) {
        showNote(s.tooManyFiles)
        break
      }
      const item = row(file)
      items.push(item)
      list?.append(item.li)
      const problem = fileProblem(file)
      if (problem) failWith(item, problem)
      else paint(item)
    }
    refresh()
    pump()
  }

  addBtn?.addEventListener('click', () => input?.click())
  input?.addEventListener('change', () => {
    const files = [...(input.files ?? [])]
    input.value = ''
    add(files)
  })

  return {
    busy: () => items.some((i) => i.state === 'queued' || i.state === 'uploading'),
    failed: () => items.filter((i) => i.state === 'failed').length,
    count: () => items.length,
    ids: () => items.flatMap((i) => (i.id ? [i.id] : [])),
    clear: () => {
      for (const item of items.splice(0)) {
        item.xhr?.abort()
        item.li.remove()
      }
      showNote('')
      refresh()
    },
  }
}
