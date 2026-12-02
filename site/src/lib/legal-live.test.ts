import { describe, expect, it } from 'vitest'
import { DEFAULT_CONTACT, contactLink, editionDate, isCustomContact, liveLines, liveParts, readLegal } from './legal-live'

describe('readLegal', () => {
  it('без блока legal — null', () => {
    expect(readLegal(null)).toBeNull()
    expect(readLegal({ site_url: 'https://try-sonar.ru' })).toBeNull()
    expect(readLegal({ legal: 'x' })).toBeNull()
  })

  it('пустой контакт — бот, пустой контакт возврата — общий', () => {
    expect(readLegal({ legal: { seller: ' Иван ', contact: '', refund_contact: '' } })).toEqual({
      seller: 'Иван',
      country: '',
      regId: '',
      contact: DEFAULT_CONTACT,
      refundContact: DEFAULT_CONTACT,
      updated: '',
    })
    expect(readLegal({ legal: { contact: 'a@b.lv' } })?.refundContact).toBe('a@b.lv')
  })

  it('не строки — пусто, длинное — обрезано', () => {
    const legal = readLegal({ legal: { seller: 5, country: 'x'.repeat(500) } })
    expect(legal?.seller).toBe('')
    expect(legal?.country.length).toBe(200)
  })
})

describe('contactLink', () => {
  it('ник, почта и https', () => {
    expect(contactLink('@SonarMusicApp')).toEqual({ text: '@SonarMusicApp', href: 'https://t.me/SonarMusicApp' })
    expect(contactLink('help@try-sonar.ru')).toEqual({ text: 'help@try-sonar.ru', href: 'mailto:help@try-sonar.ru' })
    expect(contactLink('https://try-sonar.ru/help/')).toEqual({ text: 'try-sonar.ru/help', href: 'https://try-sonar.ru/help/' })
  })

  it('чужие схемы и мусор ссылкой не становятся', () => {
    for (const bad of ['javascript:alert(1)', 'http://evil', '@ab', '@abcd', 'почта', '<a>@x.ru', 'a@b.ru?x=<y>', '\ufeffa@b.lv']) {
      expect(contactLink(bad)).toBeNull()
    }
  })

  it('свой контакт — только отличный от бота и годный', () => {
    expect(isCustomContact(DEFAULT_CONTACT)).toBe(false)
    expect(isCustomContact('javascript:1')).toBe(false)
    expect(isCustomContact('help@try-sonar.ru')).toBe(true)
  })
})

const STRINGS = {
  seller: 'Продавец: {name}',
  country: 'Страна: {country}',
  regId: 'Рег. номер: {id}',
  claims: 'Контакт для претензий: {contact}',
  contact: 'Вопросы — {contact}.',
  refund: 'Возврат — {contact}.',
  date: 'Редакция от {date}',
}
const base = readLegal({ legal: {} })!

describe('liveLines', () => {
  it('по умолчанию ничего не подменяем', () => {
    expect(liveLines('seller', base, STRINGS)).toBeNull()
    expect(liveLines('contact', base, STRINGS)).toBeNull()
    expect(liveLines('refund', base, STRINGS)).toBeNull()
  })

  it('продавец: пустые страна и номер не показываются', () => {
    const lines = liveLines('seller', { ...base, seller: 'Иван' }, STRINGS)!
    expect(lines.map((l) => l.template)).toEqual([STRINGS.seller, STRINGS.claims])
    const full = liveLines('seller', { ...base, seller: 'Иван', country: 'Латвия', regId: '123' }, STRINGS)!
    expect(full).toHaveLength(4)
  })

  it('свой контакт возврата — отдельно от общего', () => {
    const legal = { ...base, refundContact: 'refund@try-sonar.ru' }
    expect(liveLines('contact', legal, STRINGS)).toBeNull()
    expect(liveLines('refund', legal, STRINGS)?.[0].vars.contact).toBe('refund@try-sonar.ru')
  })
})

describe('editionDate', () => {
  it('сдвигаем дату, только если правка в админке новее текста', () => {
    expect(editionDate('2026-12-02', { ...base, updated: '' })).toBeNull()
    expect(editionDate('2026-12-02', { ...base, updated: '2026-12-01' })).toBeNull()
    expect(editionDate('2026-12-02', { ...base, updated: '2026-12-15' })).toBe('2026-12-15')
    expect(readLegal({ legal: { updated: '15.12.2026' } })?.updated).toBe('')
  })

  it('чужой вид блока продавцом не считается', () => {
    expect(liveLines('nope' as 'seller', { ...base, seller: 'Иван' }, STRINGS)).toBeNull()
  })
})

describe('liveParts', () => {
  it('контакт — ссылкой, остальное — текстом', () => {
    expect(liveParts({ template: 'Вопросы — {contact}.', vars: { contact: 'a@b.lv' } })).toEqual([
      { text: 'Вопросы — ' },
      { link: { text: 'a@b.lv', href: 'mailto:a@b.lv' } },
      { text: '.' },
    ])
    expect(liveParts({ template: 'Продавец: {name}', vars: { name: '<b>x</b>' } })).toEqual([
      { text: 'Продавец: ' },
      { text: '<b>x</b>' },
    ])
  })
})
