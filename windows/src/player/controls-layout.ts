// Кнопки полноэкранного плеера (PACK_3 §3): одна раскладка во всех видах — транспорт по центру, слева группа
// «трек» (♥ ＋ ⋯), справа «экран и звук» (Т, сведение и скорость). Т всегда справа. «⋯» — меню трека (там же «Скачать»), на нём метка скачивания. Состав кнопок iPhone теперь свой
// (PLAYER_D4 §8, `ios/Sonar/Features/Player/ControlsLayout.swift`: ♥ ＋ Т эквалайзер «1×»); эти порядок и группы — только для ПК.

export type ControlButton =
  | 'repeat'
  | 'previous'
  | 'play'
  | 'next'
  | 'shuffle'
  | 'like'
  | 'add'
  | 'more'
  | 'lyrics'
  | 'sound'

export const transport: readonly ControlButton[] = ['repeat', 'previous', 'play', 'next', 'shuffle']
export const trackGroup: readonly ControlButton[] = ['like', 'add', 'more']
export const screenGroup: readonly ControlButton[] = ['lyrics', 'sound']
