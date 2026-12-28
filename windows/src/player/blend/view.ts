import type { BlendType } from './planner'

export const KIND_TEXT: Record<BlendType, { short: string; name: string; about: string }> = {
  auto: { short: 'Авто', name: 'Авто', about: 'Сам выбирает вид под пару треков' },
  bass: { short: 'Бас', name: 'Бас-свап', about: 'Басы меняются местами на сильную долю' },
  filter: { short: 'Фильтр', name: 'Фильтр', about: 'Трек уходит в фильтр, следующий раскрывается из глухого' },
  echo: { short: 'Эхо', name: 'Эхо', about: 'Трек тонет в эхо, следующий входит на «раз»' },
  smooth: { short: 'Сведение::Плавно', name: 'Плавный', about: 'Длинное наложение без резких мест' },
  drop: { short: 'Дроп', name: 'На дроп', about: 'Короткий разгон и сразу дроп следующего' },
}

export function buttonLabel(on: boolean, type: BlendType): string {
  return on ? KIND_TEXT[type].short : ''
}
