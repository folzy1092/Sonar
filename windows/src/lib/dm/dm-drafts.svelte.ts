import type { DMAttachment } from './dm-core'

/** Только в памяти. Запоздалый отказ отправки возвращает текст в исходный диалог. */
class Draft {
  private body = $state('')
  private revision = 0
  get text() { return this.body }
  set text(value: string) {
    if (value === this.body) return
    this.body = value
    this.revision++
  }
  attached = $state<DMAttachment[]>([])
  replyTo = $state<string | null>(null)
  editing = $state<string | null>(null)
  returnScroll: number | null = null
  private attempt = 0

  private retry?: { id: string; body: string }

  // Сервер мог принять сообщение до тайм-аута. Повтор того же содержимого
  // использует прежний id. После успешной отправки одинаковый текст допустим снова.
  submission(text: string, attachments: DMAttachment[], create: () => string) {
    const body = JSON.stringify([text, attachments, this.replyTo])
    return this.retry?.body === body ? this.retry : { id: create(), body }
  }

  sending(submission?: { id: string; body: string }) {
    this.retry = undefined
    const attempt = ++this.attempt
    const { text, attached, replyTo } = this
    this.text = ''
    this.attached = []
    this.replyTo = null
    const revision = this.revision
    return () => {
      if (this.revision !== revision || this.attempt !== attempt || this.text || this.attached.length || this.editing || this.replyTo) return
      this.retry = submission
      this.text = text
      this.attached = attached
      this.replyTo = replyTo
    }
  }
}

export class ChatDrafts {
  private owner = ''
  private session = -1
  private entries = new Map<string, Draft>()

  forget(thread: string) {
    this.entries.delete(thread)
  }

  forThread(owner: string, session: number, thread: string): Draft {
    if (owner !== this.owner || session !== this.session) {
      this.entries.clear()
      this.owner = owner
      this.session = session
    }
    let draft = this.entries.get(thread)
    if (!draft) {
      draft = new Draft()
      this.entries.set(thread, draft)
    }
    return draft
  }
}

export const chatDrafts = new ChatDrafts()
