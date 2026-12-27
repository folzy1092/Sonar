import { expect, it, vi } from 'vitest'
vi.mock('../lib/settings.svelte', () => ({ settings: { get: () => 'ru' } }))
const { signalRows } = await import('./signal-info')
const base: Parameters<typeof signalRows>[0] = {
  kind: 'file', ref: 'sc:1', source: null, via: null, quality: 'FLAC',
  header: {container: 'FLAC', sampleRate: 44100}, graphRate: 48000, rate: 1.3, systemDefault: true,
  effects: {headphones:false, eq:true, leveler:true, reverb:false, space:false, pitch:false, blend:false},
}

it('I05 · частоты файла и графа, запрос, замена и обработка независимы', () => {
  const values = Object.fromEntries(signalRows({...base, via:{service:'ym',from:'sc',ref:'ym:22',reason:'failed'},
    signal:{service:'ym',cached:false,container:null,requestedKbps:320,youtubeHigh:null}}))
  expect(values).toMatchObject({
    'Источник звука':'Яндекс Музыка', 'Частота источника':'44100 Гц', 'Частота обработки':'48000 Гц',
    'Резервный сервис':'SoundCloud → Яндекс Музыка', 'Формат потока':'FLAC', 'Запрошенное качество':'320 kbps',
    'Контейнер':'FLAC', 'Обработка звука':'Эквалайзер · Нормализация громкости', 'Скорость':'1.3×',
  })
})

it('I05 · кэш без привязки к сервису и поток без измерений не получают выдуманные свойства', () => {
  const data = Object.fromEntries(signalRows({...base, header:null, graphRate:null, effects:null, quality:'AAC · кэш',
    signal:{service:null,cached:true,container:'MP4',requestedKbps:320,youtubeHigh:null}}))
  expect(data).toMatchObject({'Источник звука':'Из кэша','Формат потока':'AAC','Частота источника':'Нет данных','Контейнер':'MP4'})
  expect(data['Запрошенное качество']).toBeUndefined()
  expect(Object.values(data)).not.toContain('SoundCloud')
  const hls = Object.fromEntries(signalRows({...base, kind:'hls', header:null, quality:'AAC 128', preview:true}))
  expect(hls['Контейнер']).toBe('Нет данных')
  expect(hls['Формат потока']).toContain('HLS · Короткий фрагмент')
})
