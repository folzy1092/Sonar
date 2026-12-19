import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import {
  MEDIA_ACCEPT,
  MEDIA_EXTENSIONS,
  MAX_FILES,
  MAX_FILE_BYTES,
  MAX_TEXT,
  SEEN_LIMIT,
  defaultPlatform,
  fileProblem,
  filterTickets,
  formProblem,
  hasNewReply,
  markSeen,
  mediaKind,
  mergeTickets,
  packSeenStore,
  parseSeen,
  parseSeenStore,
  parseLogCode,
  parseSupportHash,
  readCreatedId,
  readTicketDetail,
  readTicketPage,
  readUpload,
  sizeLabel,
  statusLabel,
  supportErrorKind,
  supportHash,
  ticketBody,
  ticketDate,
  ticketsQuery,
} from './account-support'
import { parseTabHash } from './account'

const NOW = Date.UTC(2026, 11, 7, 11, 5)

const ticket = (over: Record<string, unknown> = {}) => ({
  id: 7,
  kind: 'support',
  topic: 'payment',
  platform: 'ios',
  status: 'answered',
  created_at: NOW - 1000,
  updated_at: NOW,
  preview: ' Не пришёл Deep ',
  ...over,
})

describe('подпись статуса', () => {
  const labels = { waiting: 'Ждёт ответа', answered: 'Отвечено', closed: 'Закрыто' }
  it('берёт подпись из словаря', () => {
    expect(statusLabel('waiting', labels)).toBe('Ждёт ответа')
    expect(statusLabel('answered', labels)).toBe('Отвечено')
    expect(statusLabel('closed', labels)).toBe('Закрыто')
  })
})

describe('разбор списка', () => {
  it('читает обращение и подрезает превью', () => {
    const page = readTicketPage({ items: [ticket()], next_before: 'abc' })
    expect(page?.nextBefore).toBe('abc')
    expect(page?.items[0]).toEqual({
      id: '7',
      kind: 'support',
      topic: 'payment',
      platform: 'ios',
      status: 'answered',
      createdAt: NOW - 1000,
      updatedAt: NOW,
      preview: 'Не пришёл Deep',
    })
  })

  it('пустой или отсутствующий курсор — страниц больше нет', () => {
    expect(readTicketPage({ items: [], next_before: null })?.nextBefore).toBeNull()
    expect(readTicketPage({ items: [], next_before: '' })?.nextBefore).toBeNull()
  })

  it('не тот вид ответа — null, мусорные строки пропускаются', () => {
    expect(readTicketPage(null)).toBeNull()
    expect(readTicketPage({ nope: 1 })).toBeNull()
    const page = readTicketPage({
      items: [ticket(), ticket({ id: '' }), ticket({ kind: 'spam' }), ticket({ created_at: 'вчера' }), ticket({ id: 'a/b' }), 5],
    })
    expect(page?.items.map((t) => t.id)).toEqual(['7'])
  })

  it('незнакомые тема, платформа и статус не ломают строку', () => {
    const t = readTicketPage({ items: [ticket({ topic: 'x', platform: 'tv', status: '??' })] })?.items[0]
    expect(t).toMatchObject({ topic: null, platform: null, status: 'waiting' })
  })

  it('секунды приводятся к миллисекундам', () => {
    const t = readTicketPage({ items: [ticket({ created_at: 1_780_000_000, updated_at: undefined })] })?.items[0]
    expect(t?.createdAt).toBe(1_780_000_000_000)
    expect(t?.updatedAt).toBe(1_780_000_000_000)
  })
})

describe('фильтр списка', () => {
  const list = readTicketPage({
    items: [
      ticket({ id: 1, status: 'waiting' }),
      ticket({ id: 2, status: 'answered' }),
      ticket({ id: 3, status: 'closed' }),
      ticket({ id: 4, status: 'waiting', kind: 'bug' }),
    ],
  })!.items

  it('«Все» оставляет всё и не трогает исходный массив', () => {
    const all = filterTickets(list, 'all')
    expect(all.map((t) => t.id)).toEqual(['1', '2', '3', '4'])
    expect(all).not.toBe(list)
  })

  it('остальные чипы — по статусу, вид (проблема, баг, идея) не важен', () => {
    expect(filterTickets(list, 'waiting').map((t) => t.id)).toEqual(['1', '4'])
    expect(filterTickets(list, 'answered').map((t) => t.id)).toEqual(['2'])
    expect(filterTickets(list, 'closed').map((t) => t.id)).toEqual(['3'])
  })

  it('пустой список — пустой результат', () => {
    expect(filterTickets([], 'waiting')).toEqual([])
  })
})

describe('«новый ответ»', () => {
  const t = (over: Partial<{ id: string; status: 'waiting' | 'answered' | 'closed'; updatedAt: number }> = {}) => ({
    id: '7',
    status: 'answered' as const,
    updatedAt: NOW,
    ...over,
  })

  it('отвечено и открывали раньше ответа — точка есть', () => {
    expect(hasNewReply(t(), { '7': NOW - 1 })).toBe(true)
  })

  it('открывали после ответа или в тот же момент — точки нет', () => {
    expect(hasNewReply(t(), { '7': NOW })).toBe(false)
    expect(hasNewReply(t(), { '7': NOW + 5 })).toBe(false)
  })

  it('не открывали ни разу — точка есть', () => {
    expect(hasNewReply(t(), {})).toBe(true)
    expect(hasNewReply(t(), { '8': NOW + 5 })).toBe(true)
  })

  it('ждёт ответа и закрыто — точки нет, как бы давно ни открывали', () => {
    expect(hasNewReply(t({ status: 'waiting' }), {})).toBe(false)
    expect(hasNewReply(t({ status: 'closed' }), {})).toBe(false)
  })

  it('карта просмотров: чтение из строки хранилища выбрасывает мусор', () => {
    expect(parseSeen(null)).toEqual({})
    expect(parseSeen('')).toEqual({})
    expect(parseSeen('не json')).toEqual({})
    expect(parseSeen('[1,2]')).toEqual({})
    expect(parseSeen('{"7": 1000, "a/b": 5, "9": "вчера", "10": -1, "11": null}')).toEqual({ '7': 1000 })
  })

  it('отметка просмотра пишет время и не откатывает его назад', () => {
    const a = markSeen({}, '7', 1000)
    expect(a).toEqual({ '7': 1000 })
    expect(markSeen(a, '7', 500)).toEqual({ '7': 1000 })
    expect(markSeen(a, '7', 2000)).toEqual({ '7': 2000 })
    expect(markSeen(a, '8', 3000)).toEqual({ '7': 1000, '8': 3000 })
    expect(a).toEqual({ '7': 1000 })
  })

  it('кривой id и время не попадают в карту', () => {
    expect(markSeen({}, 'a/b', 1000)).toEqual({})
    expect(markSeen({}, '7', Number.NaN)).toEqual({})
    expect(markSeen({}, '7', 0)).toEqual({})
  })

  it('карта не растёт: старые просмотры отбрасываются', () => {
    let seen = {}
    for (let i = 1; i <= 5; i++) seen = markSeen(seen, String(i), i * 1000, 3)
    expect(seen).toEqual({ '3': 3000, '4': 4000, '5': 5000 })
    expect(SEEN_LIMIT).toBeGreaterThan(50)
  })

  it('since: ответ, пришедший до первого захода, новым не считается; после — считается', () => {
    const since = NOW
    expect(hasNewReply(t({ updatedAt: since - 1 }), {}, since)).toBe(false)
    expect(hasNewReply(t({ updatedAt: since }), {}, since)).toBe(false)
    expect(hasNewReply(t({ updatedAt: since + 1 }), {}, since)).toBe(true)
    // открытое обращение сравнивается со своей отметкой, а не с since
    expect(hasNewReply(t({ updatedAt: since + 10 }), { '7': since + 10 }, since)).toBe(false)
    expect(hasNewReply(t({ updatedAt: since + 20 }), { '7': since + 10 }, since)).toBe(true)
  })

  it('хранилище: нет ключа или мусор — since = сейчас и пометка «сохранить»', () => {
    for (const raw of [null, '', 'не json', '[1]', '{"since": "x"}']) {
      expect(parseSeenStore(raw, NOW)).toMatchObject({ since: NOW, fresh: true })
    }
    expect(parseSeenStore(null, NOW).seen).toEqual({})
  })

  it('хранилище: since и карта читаются как записаны', () => {
    const raw = packSeenStore({ since: 5000, seen: { '7': 9000 } })
    expect(parseSeenStore(raw, NOW)).toEqual({ since: 5000, seen: { '7': 9000 }, fresh: false })
    expect(parseSeenStore(raw, NOW + 1).since).toBe(5000)
  })

  it('хранилище: прежняя плоская карта не теряется, since = сейчас', () => {
    expect(parseSeenStore('{"7": 1000}', NOW)).toEqual({ since: NOW, seen: { '7': 1000 }, fresh: true })
  })

  it('отметка просмотра по серверному времени (updatedAt), без часов устройства', () => {
    const serverTime = NOW + 60_000
    const seen = markSeen({}, '7', serverTime)
    expect(seen).toEqual({ '7': serverTime })
    expect(hasNewReply(t({ updatedAt: serverTime }), seen, NOW)).toBe(false)
  })

  it('открыл — точка гаснет, пришёл новый ответ — загорается снова', () => {
    const seen = markSeen({}, '7', NOW)
    expect(hasNewReply(t(), seen)).toBe(false)
    expect(hasNewReply(t({ updatedAt: NOW + 60_000 }), seen)).toBe(true)
  })
})

describe('вложения: чем показать', () => {
  it('картинка, видео, остальное', () => {
    expect(mediaKind({ mime: 'image/png', name: 'a.png' })).toBe('image')
    expect(mediaKind({ mime: 'video/mp4', name: 'a.mp4' })).toBe('video')
    expect(mediaKind({ mime: 'application/pdf', name: 'a.pdf' })).toBe('file')
    expect(mediaKind({ mime: '', name: 'a' })).toBe('file')
  })

  it('HEIC браузеры не рисуют — только ссылка', () => {
    expect(mediaKind({ mime: 'image/heic', name: 'IMG.HEIC' })).toBe('file')
    expect(mediaKind({ mime: 'image/jpeg', name: 'IMG.heic' })).toBe('file')
  })
})

describe('курсор страниц', () => {
  it('первая страница — без before, следующая — с курсором как есть', () => {
    expect(ticketsQuery(null)).toBe('?limit=20')
    expect(ticketsQuery('a b&c', 5)).toBe('?limit=5&before=a+b%26c')
  })

  it('повтор по id при слиянии выбрасывается', () => {
    const a = readTicketPage({ items: [ticket({ id: 1 }), ticket({ id: 2 })] })!.items
    const b = readTicketPage({ items: [ticket({ id: 2 }), ticket({ id: 3 })] })!.items
    expect(mergeTickets(a, b).map((t) => t.id)).toEqual(['1', '2', '3'])
  })
})

describe('карточка обращения', () => {
  const detail = {
    ...ticket(),
    messages: [
      { author: 'user', text: 'Привет', created_at: NOW - 500, files: [{ id: 'f1', name: 'shot.png', size: 2048, mime: 'image/png' }], file_kind: null },
      { author: 'admin', text: '', created_at: NOW, files: [], file_kind: 'video' },
      { author: 'bot', text: 'чужой', created_at: NOW },
    ],
  }

  it('читает переписку: файлы и «вложение в Telegram»', () => {
    const d = readTicketDetail(detail)
    expect(d?.messages).toHaveLength(2)
    expect(d?.messages[0]).toMatchObject({ author: 'user', text: 'Привет', telegramAttachment: false })
    expect(d?.messages[0].files).toEqual([{ id: 'f1', name: 'shot.png', size: 2048, mime: 'image/png' }])
    expect(d?.messages[1]).toMatchObject({ author: 'admin', files: [], telegramAttachment: true })
  })

  it('file_kind при наличии файлов — не вложение в Telegram', () => {
    const d = readTicketDetail({ ...detail, messages: [{ ...detail.messages[0], file_kind: 'photo' }] })
    expect(d?.messages[0].telegramAttachment).toBe(false)
  })

  it('код журнала: нормализуется, кривой и пустой — null', () => {
    expect(readTicketDetail({ ...detail, log_code: 'sn7k4qx' })?.logCode).toBe('SN-7K4QX')
    expect(readTicketDetail({ ...detail, log_code: 'DX-1' })?.logCode).toBeNull()
    expect(readTicketDetail({ ...detail, log_code: null })?.logCode).toBeNull()
    expect(readTicketDetail(detail)?.logCode).toBeNull()
  })

  it('без messages — null', () => {
    expect(readTicketDetail(ticket())).toBeNull()
    expect(readTicketDetail(null)).toBeNull()
  })

  it('ответ загрузки и id нового обращения', () => {
    expect(readUpload({ id: 'u1', name: 'a.mp4', size: 5, mime: 'video/mp4' })).toEqual({ id: 'u1', name: 'a.mp4', size: 5, mime: 'video/mp4' })
    expect(readUpload({ name: 'a.mp4' })).toBeNull()
    expect(readCreatedId({ id: 12 })).toBe('12')
    expect(readCreatedId({ id: '../x' })).toBeNull()
    expect(readCreatedId(null)).toBeNull()
  })
})

describe('хэш #support/<id>', () => {
  it('читает id открытого обращения', () => {
    expect(parseSupportHash('#support/12')).toBe('12')
    expect(parseSupportHash('#Support%2Fab-1_x')).toBe('ab-1_x')
  })

  it('вкладка без id, чужая вкладка, кривой id — null', () => {
    expect(parseSupportHash('#support')).toBeNull()
    expect(parseSupportHash('#support/')).toBeNull()
    expect(parseSupportHash('#security/12')).toBeNull()
    expect(parseSupportHash('#support/12/34')).toBeNull()
    expect(parseSupportHash('#support/<b>')).toBeNull()
    expect(parseSupportHash('#support/%E0%A4%A')).toBeNull()
    expect(parseSupportHash('')).toBeNull()
  })

  it('пишется и читается обратно; вкладка по такому хэшу — «Поддержка»', () => {
    expect(supportHash('12')).toBe('#support/12')
    expect(supportHash(null)).toBe('#support')
    expect(parseSupportHash(supportHash('9'))).toBe('9')
    expect(parseTabHash(supportHash('9'))).toBe('support')
  })
})

describe('размер и дата', () => {
  const units = { b: '{n} Б', kb: '{n} КБ', mb: '{n} МБ' }
  it('байты, килобайты, мегабайты', () => {
    expect(sizeLabel(512, units)).toBe('512 Б')
    expect(sizeLabel(320 * 1024, units)).toBe('320 КБ')
    expect(sizeLabel(4.5 * 1024 * 1024, units, 'en')).toBe('4.5 МБ')
    expect(sizeLabel(87 * 1024 * 1024, units)).toBe('87 МБ')
    expect(sizeLabel(-1, units)).toBe('0 Б')
    expect(sizeLabel(Number.NaN, units)).toBe('0 Б')
  })

  it('дата по языку страницы', () => {
    expect(ticketDate(NOW, 'en', 'UTC')).toMatch(/Dec 7.*11:05/)
    expect(ticketDate(NOW, 'ru', 'UTC')).toMatch(/7 дек.*11:05/)
  })
})

describe('платформа по умолчанию', () => {
  it('iPhone и iPad — ios, Android — android, остальное — ПК', () => {
    expect(defaultPlatform('Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)')).toBe('ios')
    expect(defaultPlatform('Mozilla/5.0 (iPad; CPU OS 17_0 like Mac OS X)')).toBe('ios')
    expect(defaultPlatform('Mozilla/5.0 (Linux; Android 14; Pixel 8)')).toBe('android')
    expect(defaultPlatform('Mozilla/5.0 (Windows NT 10.0; Win64; x64)')).toBe('windows')
    expect(defaultPlatform('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)')).toBe('windows')
    expect(defaultPlatform('')).toBe('windows')
  })

  it('iPad в режиме «как Mac» узнаётся по касаниям', () => {
    expect(defaultPlatform('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)', 5)).toBe('ios')
  })
})

describe('проверка файла', () => {
  const f = (name: string, size: number, type: string) => ({ name, size, type })
  it('картинки и видео до 100 МБ подходят', () => {
    expect(fileProblem(f('a.png', 1000, 'image/png'))).toBeNull()
    expect(fileProblem(f('a.mp4', MAX_FILE_BYTES, 'video/mp4'))).toBeNull()
  })

  it('больше 100 МБ — слишком велик', () => {
    expect(fileProblem(f('a.mp4', MAX_FILE_BYTES + 1, 'video/mp4'))).toBe('too_big')
  })

  it('другой тип и пустой файл — не подходят', () => {
    expect(fileProblem(f('a.pdf', 1000, 'application/pdf'))).toBe('bad_type')
    expect(fileProblem(f('a.exe', 1000, ''))).toBe('bad_type')
    expect(fileProblem(f('a.png', 0, 'image/png'))).toBe('bad_type')
  })

  it('тип неизвестен браузеру — смотрим на расширение', () => {
    expect(fileProblem(f('clip.MOV', 1000, ''))).toBeNull()
    expect(fileProblem(f('photo.heic', 1000, ''))).toBeNull()
  })

  it('расширения, которых нет на сервере, не берём, даже с типом картинки или видео', () => {
    for (const name of ['clip.mkv', 'a.heif', 'a.avif', 'a.bmp', 'a.svg', 'a.3gp', 'a.avi', 'noext']) {
      expect(fileProblem(f(name, 1000, 'video/x-matroska'))).toBe('bad_type')
    }
  })

  it('список совпадает с серверным EXT_MIME', () => {
    const py = readFileSync(new URL('../../../server/sonar/support_store.py', import.meta.url), 'utf8')
    const block = py.slice(py.indexOf('EXT_MIME = {'), py.indexOf('}', py.indexOf('EXT_MIME = {')))
    const server = [...block.matchAll(/"([a-z0-9]+)":/g)].map((m) => m[1]).sort()
    expect([...MEDIA_EXTENSIONS].sort()).toEqual(server)
    expect(MEDIA_ACCEPT).toContain('.heic')
  })
})

describe('код журнала', () => {
  it('SN-7K4QX проходит как есть', () => {
    expect(parseLogCode('SN-7K4QX')).toEqual({ state: 'ok', code: 'SN-7K4QX' })
  })

  it('регистр, пробелы и пропущенный дефис прощаются', () => {
    expect(parseLogCode(' sn-7k4qx ')).toEqual({ state: 'ok', code: 'SN-7K4QX' })
    expect(parseLogCode('SN7K4QX')).toEqual({ state: 'ok', code: 'SN-7K4QX' })
    expect(parseLogCode('sn 7k4 qx')).toEqual({ state: 'ok', code: 'SN-7K4QX' })
    expect(parseLogCode('SN—7K4QX')).toEqual({ state: 'ok', code: 'SN-7K4QX' })
  })

  it('пусто — не ошибка', () => {
    expect(parseLogCode('')).toEqual({ state: 'empty' })
    expect(parseLogCode('   ')).toEqual({ state: 'empty' })
  })

  it('похожие знаки (I, L, O, 0, 1), длина и чужой префикс — ошибка', () => {
    for (const bad of ['SN-7K4Q0', 'SN-7K4QO', 'SN-7K4QI', 'SN-7K4QL', 'SN-7K4Q1', 'SN-7K4Q', 'SN-7K4QXZ', 'DX-7K4QX', '7K4QX', 'SN-7K4Q!']) {
      expect(parseLogCode(bad)).toEqual({ state: 'bad' })
    }
  })
})

describe('проверка формы', () => {
  const ok = { text: 'Не пришёл Deep', files: 0, filesFailed: 0, logCode: '' }

  it('нормальная форма проходит', () => {
    expect(formProblem(ok)).toBeNull()
    expect(formProblem({ ...ok, files: MAX_FILES, logCode: 'sn7k4qx' })).toBeNull()
  })

  it('текст от 1 до 4000 знаков', () => {
    expect(formProblem({ ...ok, text: '' })).toBe('empty')
    expect(formProblem({ ...ok, text: '  \n ' })).toBe('empty')
    expect(formProblem({ ...ok, text: 'я' })).toBeNull()
    expect(formProblem({ ...ok, text: 'я'.repeat(MAX_TEXT) })).toBeNull()
    expect(formProblem({ ...ok, text: 'я'.repeat(MAX_TEXT + 1) })).toBe('too_long')
  })

  it('больше 5 файлов, не загрузившиеся файлы и кривой код — проблемы', () => {
    expect(formProblem({ ...ok, files: MAX_FILES + 1 })).toBe('too_many_files')
    expect(formProblem({ ...ok, files: 2, filesFailed: 1 })).toBe('files_failed')
    expect(formProblem({ ...ok, logCode: 'DX-123' })).toBe('bad_code')
  })
})

describe('тело нового обращения', () => {
  it('поддержка: тема, платформа, нормализованный код и файлы', () => {
    expect(ticketBody({ kind: 'support', topic: 'payment', platform: 'ios', text: ' Привет ', logCode: 'sn7k4qx', fileIds: ['a', 'b'] })).toEqual({
      kind: 'support',
      topic: 'payment',
      platform: 'ios',
      text: 'Привет',
      log_code: 'SN-7K4QX',
      files: ['a', 'b'],
    })
  })

  it('баг: без темы, пустые код и файлы не отправляются', () => {
    expect(ticketBody({ kind: 'bug', topic: 'error', platform: 'windows', text: 'x', logCode: '', fileIds: [] })).toEqual({
      kind: 'bug',
      platform: 'windows',
      text: 'x',
    })
  })

  it('идея: только текст', () => {
    expect(ticketBody({ kind: 'idea', topic: 'question', platform: 'ios', text: 'x', logCode: 'SN-7K4QX', fileIds: ['a'] })).toEqual({
      kind: 'idea',
      platform: 'web',
      text: 'x',
    })
  })
})

describe('ошибки сервера', () => {
  const err = (code: string) => ({ error: { code, message: '' } })

  it('блок, неизвестный код журнала, закрытое обращение', () => {
    expect(supportErrorKind(403, err('support_blocked'))).toBe('blocked')
    expect(supportErrorKind(422, err('log_code_unknown'))).toBe('log_code_unknown')
    expect(supportErrorKind(409, err('ticket_closed'))).toBe('closed')
  })

  it('файл велик, место кончилось, слишком часто, сессия кончилась', () => {
    expect(supportErrorKind(413, err('file_too_big'))).toBe('too_big')
    expect(supportErrorKind(413, null)).toBe('too_big')
    expect(supportErrorKind(507, err('storage_full'))).toBe('storage_full')
    expect(supportErrorKind(429, err('too_many'))).toBe('too_many')
    expect(supportErrorKind(401, err('unauthorized'))).toBe('unauthorized')
  })

  it('тип файла: 415 всегда, 422 — только у загрузки', () => {
    expect(supportErrorKind(415, null, true)).toBe('bad_type')
    expect(supportErrorKind(422, null, true)).toBe('bad_type')
    expect(supportErrorKind(422, null)).toBe('generic')
  })

  it('чужой 403 (bad_origin) и 500 — просто ошибка', () => {
    expect(supportErrorKind(403, err('bad_origin'))).toBe('generic')
    expect(supportErrorKind(500, null)).toBe('generic')
  })
})

it('последний показанный ответ различает сообщения одной миллисекунды', () => {
  const ticket = { id: '7', status: 'answered', updatedAt: NOW, lastMessageId: 501 } as const
  const older = markSeen({}, ticket.id, NOW, undefined, 500)
  expect(hasNewReply(ticket, older)).toBe(true)
  const latest = markSeen(older, ticket.id, NOW, undefined, 501)
  const restored = parseSeenStore(packSeenStore({ since: NOW - 1, seen: latest }), NOW)
  expect(hasNewReply(ticket, restored.seen)).toBe(false)
  expect(markSeen(restored.seen, ticket.id, NOW, undefined, 500)).toEqual(latest)
})
