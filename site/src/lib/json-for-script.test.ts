import { describe, expect, it } from 'vitest'
import { jsonForScript } from './json-for-script'

const LS = String.fromCharCode(0x2028)
const PS = String.fromCharCode(0x2029)

describe('jsonForScript', () => {
  it('строка с </script> не закрывает тег, а parse возвращает её как была', () => {
    const value = { text: 'до </script><script>alert(1)</script> после', tail: '<!-- x -->' }
    const out = jsonForScript(value)
    expect(out).not.toContain('<')
    expect(out).not.toContain('>')
    expect(out).toContain('\\u003c/script\\u003e')
    expect(JSON.parse(out)).toEqual(value)
  })

  it('амперсанд и разделители строк U+2028 / U+2029 пишутся кодами', () => {
    const value = ['Tom & Jerry', `a${LS}b`, `c${PS}d`]
    const out = jsonForScript(value)
    expect(out).not.toContain('&')
    expect(out).not.toContain(LS)
    expect(out).not.toContain(PS)
    expect(out).toContain('\\u0026')
    expect(out).toContain('\\u2028')
    expect(out).toContain('\\u2029')
    expect(JSON.parse(out)).toEqual(value)
  })

  it('обычный текст, кавычки и кириллица не меняются', () => {
    const value = { a: 'Войти «сейчас»', n: 3, ok: true, none: null }
    expect(jsonForScript(value)).toBe(JSON.stringify(value))
  })
})
