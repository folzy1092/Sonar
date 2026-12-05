import { describe, expect, it } from 'vitest'
import { artistAction, attachmentAction, isAttachmentClickable, trackFromStat } from './attachment-action'
import type { DMAttachment } from './dm/dm-core'

describe('attachmentAction', () => {
  it('трек — играет по ref', () => {
    const a: DMAttachment = { kind: 'track', ref: 'sc:1', title: 'Т', artist: 'А', cover_url: null }
    expect(attachmentAction(a)).toEqual({ do: 'play-track', ref: 'sc:1' })
    expect(isAttachmentClickable(a)).toBe(true)
  })

  it('плейлист — страница по коду', () => {
    const a: DMAttachment = { kind: 'playlist', id: 'abc123', title: 'П', count: 3, cover_url: null }
    expect(attachmentAction(a)).toEqual({ do: 'open-shared', code: 'abc123' })
  })

  it('комната — вход во вкладку комнаты', () => {
    const a: DMAttachment = { kind: 'room', room_id: 'r1', host: 'ivan', title: 'Вечер' }
    expect(attachmentAction(a)).toEqual({ do: 'open-room' })
  })

  it('без ref / кода клика нет — и вид не кликабельный', () => {
    const t: DMAttachment = { kind: 'track', ref: '', title: 'Т', artist: 'А', cover_url: null }
    const p: DMAttachment = { kind: 'playlist', id: '', title: 'П', count: 0, cover_url: null }
    expect(attachmentAction(t)).toEqual({ do: 'none' })
    expect(isAttachmentClickable(p)).toBe(false)
  })
})

describe('итоги', () => {
  it('исполнитель с ref открывается, без ref — нет', () => {
    expect(artistAction('sca:5')).toEqual({ do: 'open-artist', ref: 'sca:5' })
    expect(artistAction(null)).toEqual({ do: 'none' })
  })

  it('строка топа превращается в трек для плеера', () => {
    const tr = trackFromStat({ ref: 'yt:9', title: 'Т', artist: 'А', cover_url: 'c.jpg' })
    expect(tr).toMatchObject({ ref: 'yt:9', title: 'Т', artist: 'А', cover_url: 'c.jpg', available: true })
  })
})
