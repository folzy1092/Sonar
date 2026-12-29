import { render } from 'svelte/server'
import { afterEach, expect, it } from 'vitest'
import PlayerView from './settings/PlayerView.svelte'
import Home from './Home.svelte'
import HomeServer from '../components/HomeServer.svelte'
import { homeServer, type Elsewhere } from '../lib/home-server.svelte'
import { LANGS, t } from '../lib/i18n.svelte'
import PlaylistPage from './PlaylistPage.svelte'
import { DEFAULTS, settings } from '../lib/settings.svelte'
import { offline } from '../lib/offline.svelte'
import { wave } from '../player/my-wave.svelte'

afterEach(() => {
  offline.on = false
  wave.shortage = null
  wave.loading = false
  settings.mirror('player.surface_material', DEFAULTS['player.surface_material'])
  settings.mirror('player.surface_opacity', DEFAULTS['player.surface_opacity'])
})

it('материал плеера доступен в настройках, ползунок появляется только в режиме стекла', () => {
  const matte = render(PlayerView).body
  expect(matte).toContain('Материал плеера')
  expect(matte).toContain('aria-label="Стеклянный"')
  expect(matte).not.toContain('Непрозрачность фона плеера')
  settings.mirror('player.surface_material', 'glass')
  for (const opacity of [5, 35, 100]) {
    settings.mirror('player.surface_opacity', opacity)
    const glass = render(PlayerView).body
    expect(glass).toMatch(new RegExp('aria-label="Непрозрачность фона плеера"[^>]+min="5" max="100" step="5"[^>]+value="' + opacity + '"'))
  }
})

it('Sonar Mix различает ожидание, отказ источника и недоступность сети', () => {
  wave.loading = true
  expect(render(Home).body).toContain('подбираю…')
  wave.loading = false
  wave.shortage = 'provider'
  const failure = render(Home).body
  expect(failure).toContain('role="status"')
  expect(failure).toContain('Повторить')
  offline.on = true
  const local = render(Home).body
  expect(local).toContain('Офлайн-режим')
  expect(local).not.toContain('Повторить')
})

it('загрузка Любимых не показывает подсказку о пустом списке', () => {
  const liked = render(PlaylistPage).body
  expect(liked).toContain('Любимые')
  expect(liked).toContain('skeleton')
  expect(liked).not.toContain('Пока пусто')
})

it.each(['dark', 'light'] as const)('реальные настройки и пустая Главная в теме %s', (mode) => {
  const keys = ['appearance.mode', 'appearance.style', 'appearance.surface', 'appearance.font_size'] as const
  try {
    settings.mirror('appearance.mode', mode)
    settings.mirror('player.surface_material', 'glass')
    for (const style of ['classic', 'sonar'] as const) {
      settings.mirror('appearance.style', style)
      settings.mirror('appearance.surface', style === 'classic' ? 'classic' : 'echo')
      for (const size of [12, 16, 20]) {
        settings.mirror('appearance.font_size', size)
        const panel = render(PlayerView).body
        const slider = panel.match(/<input[^>]+aria-label="Непрозрачность фона плеера"[^>]*>/)?.[0]
        expect(slider).toContain('type="range"')
        expect(slider).not.toMatch(/disabled|tabindex="-1"/)
        offline.on = true
        const empty = render(Home).body
        expect(empty).toContain('Пока ничего нет')
        expect(empty).toMatch(/<svg[^>]+i-wifiOff[^>]+aria-hidden="true"/)
        expect(empty).toMatch(/<button[^>]*>Выключить офлайн-режим/)
        expect(empty).not.toContain('Повторить')
      }
    }
  } finally {
    for (const key of keys) settings.mirror(key, DEFAULTS[key])
  }
})

it.each(LANGS)('«Продолжить» показывает имя компьютера или его платформу (%s)', (lang) => {
  const title = (platform: Elsewhere['device']['platform'], name: string | null) => {
    homeServer.elsewhere = {
      state: { ref: 'sc:1', track: { title: 'Трек' } }, updated_at: Date.now(), device: { platform, name },
    }
    return render(HomeServer).body
  }
  const label = (device: string) => t('Продолжить с {device}', { device })
  const pc = lang === 'ru' || lang === 'uk' ? 'ПК' : 'PC'
  try {
    settings.mirror('general.language', lang)
    for (const platform of ['macos', 'windows'] as const) {
      for (const name of [null, '', '  \t\n', '\u00a0']) {
        expect(title(platform, name)).toContain(label(platform === 'macos' ? 'Mac' : pc))
      }
      expect(title(platform, '  Студия А & Б  ')).toContain(label('  Студия А &amp; Б  '))
    }
    expect(title('ios', null)).toContain(label('iPhone'))
    expect(title('android', null)).toContain(label('Android'))
    expect(title(null, null)).toContain(label(t('другого устройства')))
  } finally {
    homeServer.elsewhere = null
    settings.mirror('general.language', DEFAULTS['general.language'])
  }
})
