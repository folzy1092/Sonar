import { t } from '../lib/i18n.svelte'
import { byId, serviceOf } from '../lib/services'
import type { player } from './player.svelte'

type Snapshot = NonNullable<ReturnType<typeof player.signalSnapshot>>
export function signalRows(s: Snapshot): [string, string][] {
  const missing = t('Нет данных')
  const hz = (value: number | null | undefined) => value && value > 0 && Number.isFinite(value)
    ? t('{f} Гц', { f: Math.round(value) }) : missing
  const origin = serviceOf(s.ref)
  const cached = s.signal?.cached === true
  const service = s.signal?.service ?? s.via?.service ?? s.source ?? (cached ? null : origin)
  const provider = byId(service)
  const title = provider ? t(provider.name) : missing
  const local = service === 'local'
  const from = local ? t('Файл на устройстве') : cached
    ? provider ? [t('Из кэша'), title].join(' · ') : t('Из кэша')
    : title
  const limit = s.signal?.requestedKbps
  const quality = s.signal?.youtubeHigh != null
    ? s.signal.youtubeHigh ? t('Высокое') : t('YouTube::Обычное')
    : limit && limit > 0 ? limit === 1411 ? t('Максимальное') : limit + ' kbps' : null
  const effects = s.effects
  const active = effects && [
    effects.headphones && t('Коррекция наушников'),
    effects.eq && t('Эквалайзер'),
    effects.leveler && t('Нормализация громкости'),
    effects.space && t('Пространство'),
    effects.reverb && t('Реверберация'),
    effects.pitch && t('Тональность'),
    effects.blend && 'Blend',
  ].filter(Boolean)
  const rows: [string, string][] = [[t('Источник звука'), from]]
  if (service && origin && service !== origin) {
    const own = byId(origin)
    if (own) rows.push([s.via?.reason === 'pinned' || s.source ? t('Играть из') : t('Резервный сервис'), t(own.name) + ' → ' + title])
  }
  if (quality && !local && !cached) rows.push([t('Запрошенное качество'), quality])
  const format = [s.quality.replace(/\s*·\s*(кэш|файл)$/i, ''), s.kind === 'hls' && 'HLS', s.preview && t('Короткий фрагмент')]
  rows.push(
    [t('Формат потока'), format.filter(Boolean).join(' · ')],
    [t('Контейнер'), s.header?.container ?? s.signal?.container ?? missing],
    [t('Частота источника'), hz(s.header?.sampleRate)],
    [t('Частота обработки'), hz(s.graphRate)],
    [t('Скорость'), Number.isFinite(s.rate) && s.rate > 0 ? Math.round(s.rate * 1000) / 1000 + '×' : missing],
    [t('Обработка звука'), active ? active.join(' · ') || t('Без эффектов') : missing],
    [t('Устройство вывода'), s.systemDefault ? t('Системный выход') : missing],
  )
  return rows
}
