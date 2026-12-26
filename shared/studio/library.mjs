// Генератор для проверок клиентских списков. Не обращается к сервисам и не читает библиотеку.
const sizes = [100, 10_000, 100_000]
const services = ['sc', 'ym', 'sp', 'yt', 'local']
const artists = ['Поле', 'Стеклянная река', 'Norr', 'Lumen Coast', 'Контур', 'Медленные птицы', 'Azote', 'Mira Leal']
const titles = ['Линия прилива', 'Дом у воды', 'Срез света', 'К утру', 'Ноябрь', 'Faro', 'Вниз по течению', 'Отлив', 'Свет в окнах', 'Вереск', 'Короткая волна', 'Два берега', 'Тёплый ветер', 'Предместья', 'Касание', 'Недалеко']
export function* rows(size, seed = 1200) {
  if (!sizes.includes(size) || !Number.isSafeInteger(seed)) throw new RangeError('Размер или начальное значение')
  let state = seed >>> 0
  const next = () => (state = (Math.imul(1664525, state) + 1013904223) >>> 0)
  let last = null
  for (let index = 0; index < size; index++) {
    const n = next()
    const base = titles[index % titles.length]
    const service = services[(index + (seed >>> 0)) % services.length]
    if (!index || index % 17 !== 0) {
      last = {
        ref: service + ':' + (9000000 + index), title: index % 89 === 88 ? '' : index % 37 === 36 ?
          base + ' 🌊 ' + 'Die andere Seite des stillen Ozeans '.repeat(8).trim() :
          index % 23 === 22 ? base + ' 🌒' : index >= 16 ? base + ' · ' + (index + 1) : base,
        artist: index % 31 === 30 ? '' : artists[(n >>> 22) % artists.length],
        artists: [], album: null, duration_ms: 98000 + n % 325000, cover_url: null, url: null, explicit: false,
        available: index % 29 !== 28,
      }
    }
    yield { id: 'item-' + index, position: index + 1, track: { ...last, artists: [] } }
  }
}
