// Строки интерфейса для скриптов страницы лежат в `<script type="application/json">`. Голый JSON.stringify там
// небезопасен: строка с `</script>` закрыла бы тег раньше времени и дальше пошла бы разметка. Поэтому `<`, `>` и `&`
// пишем \u-кодами (для JSON.parse это те же символы), а разделители строк U+2028 и U+2029 — так же, чтобы текст
// остался одной строкой.
const LINE_SEPARATOR = String.fromCharCode(0x2028)
const PARAGRAPH_SEPARATOR = String.fromCharCode(0x2029)
const UNSAFE = new RegExp(`[<>&${LINE_SEPARATOR}${PARAGRAPH_SEPARATOR}]`, 'g')

const hex4 = (ch: string): string => `\\u${ch.charCodeAt(0).toString(16).padStart(4, '0')}`

/** JSON для вставки внутрь `<script type="application/json">` через `set:html`. `JSON.parse` вернёт исходное значение. */
export function jsonForScript(value: unknown): string {
  return JSON.stringify(value).replace(UNSAFE, hex4)
}
