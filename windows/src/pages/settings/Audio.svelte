<script lang="ts">
  // Настройки устройства вывода, громкости, переходов и резервных сервисов.
  import { onMount } from 'svelte'
  import { macOutputs, nativeMacAudio } from '../../player/mac-output'
  import { listen } from '@tauri-apps/api/event'
  import { settingsPanel } from '../settings-section.svelte'
  import Rows from '../../components/settings/Rows.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Group from '../../components/settings/Group.svelte'
  import More from '../../components/settings/More.svelte'
  import FallbackOrder from '../../components/settings/FallbackOrder.svelte'
  import TransitionSettings from './TransitionSettings.svelte'
  import { latestDeviceRefresh } from './latest-device-refresh'
  import StereoCheck from './StereoCheck.svelte'
  import Headphones from './Headphones.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { player } from '../../player/player.svelte'
  import { t } from '../../lib/i18n.svelte'

  const scViaYandex = $derived(settings.get('audio.sc_via_yandex'))
  let devices = $state<{ id: string; label: string; sub: string; n?: number }[]>([{ id: '', label: 'По умолчанию', sub: 'Системное устройство' }])

  /** Устройства вывода. WebView2 отдаёт их id и названия только с разрешением на звук: флаг
   *  `--use-fake-ui-for-media-stream` выдаёт его без окна; если список всё равно
   *  пустой — один раз открываем и сразу закрываем доступ к звуку, чтобы Chromium показал устройства. */
  async function outputDevices() {
    // На Mac Core Audio перечисляет выходы без запроса доступа к микрофону.
    if (nativeMacAudio) return (await macOutputs()).map((d, i) => ({
      id: d.id, label: d.label, n: i + 1, sub: 'Устройство вывода',
    }))
    const read = async () => {
      const seen = new Set([''])
      return (await navigator.mediaDevices.enumerateDevices()).filter(
        (d) => d.kind === 'audiooutput' && d.deviceId !== 'default' && d.deviceId !== 'communications' && !seen.has(d.deviceId) && !!seen.add(d.deviceId),
      )
    }
    let outs = await read()
    if (!outs.length || outs.every((d) => !d.label)) {
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ audio: true })
        stream.getTracks().forEach((tr) => tr.stop())
        outs = await read()
      } catch {
        // доступа нет — остаётся системное устройство
      }
    }
    // подписи по-русски — переводятся при выводе (t), чтобы смена языка подхватывалась сразу
    return outs.map((d, i) => ({ id: d.deviceId, label: d.label, n: i + 1, sub: 'Устройство вывода' }))
  }

  const deviceRefresh = latestDeviceRefresh(outputDevices, outs => {
    if (settingsPanel.open) devices = [devices[0], ...outs]
  })

  onMount(() => {
    // устройства подключили или отключили — список обновляется сам
    const onChange = () => settingsPanel.open && void deviceRefresh.refresh()
    if (nativeMacAudio) {
      const stop = listen('mac:audio', onChange)
      return () => void stop.then(fn => fn()).catch(() => {})
    }
    navigator.mediaDevices?.addEventListener?.('devicechange', onChange)
    return () => navigator.mediaDevices?.removeEventListener?.('devicechange', onChange)
  })

  // список устройств — только когда настройки открыты (а не при запуске Sonar)
  $effect(() => {
    if (!settingsPanel.open) return
    void deviceRefresh.refresh()
    return () => deviceRefresh.invalidate()
  })

  function setVia(on: boolean) {
    settings.set('audio.sc_via_yandex', on)
  }

  const output = player.output
  const outputHint = $derived(output.pending ? t('Переключаю устройство…')
    : output.issue === 'lost' ? t('Аудиовыход изменился. Проверь громкость перед воспроизведением.')
    : output.issue === 'failed' ? t('Не удалось сменить устройство вывода')
    : !output.supported ? t('Выбери устройство в настройках системы.')
    : t('Выберите аудиоустройство для воспроизведения музыки на этом компьютере'))

  async function setDevice(id: string) {
    if (await output.choose(id)) settings.set('audio.output_device', id)
  }
</script>

{#if output.supported && devices.length > 1}
  <Rows
    title={t('Куда выводить звук?')}
    hint={outputHint}
    value={output.current}
    disabled={output.pending}
    options={devices.map((d) => ({ id: d.id, label: !d.id ? t(d.label) : d.label || t('Устройство {n}', { n: d.n ?? 1 }), sub: t(d.sub), icon: 'speaker' as const }))}
    onchange={setDevice}
  />
{:else}
  <div class="set-row">
    <span class="set-text">
      <b>{t('Куда выводить звук?')}</b>
      <small role="status">{!output.supported || output.issue || output.pending ? outputHint : t('Системное устройство')}</small>
    </span>
  </div>
{/if}

<StereoCheck />

<Headphones />

<Group title={t('Громкость и переходы')} hint={t('Как звучат треки и стыки между ними')}>
  <Switch
    title={t('Нормализация громкости')}
    hint={t('Тихие и громкие треки звучат ровно, без докручивания громкости')}
    on={settings.get('audio.normalize')}
    onchange={(v) => settings.set('audio.normalize', v)}
  />
  <Switch
    title={t('Бесшовное воспроизведение')}
    hint={t('Следующий трек начинается без паузы: заранее подгружается')}
    on={settings.get('audio.gapless')}
    onchange={(v) => settings.set('audio.gapless', v)}
  />
  <TransitionSettings />
  <Switch
    title={t('Тише во время звонков')}
    hint={t('Музыка стихает до 20 %, пока другое приложение занимает микрофон: звонок, голосовой чат Discord или Telegram')}
    on={settings.get('audio.duck_calls')}
    onchange={(v) => {
      settings.set('audio.duck_calls', v)
      player.setCall(player.inCall)
    }}
  />
  <Switch
    title={t('Звук при запуске')}
    hint={t('Короткий аккорд рояля в такт заставке, когда Sonar открывается или перезагружается')}
    on={settings.get('audio.splash_sound')}
    onchange={(v) => settings.set('audio.splash_sound', v)}
  />
  <Switch
    title={t('Экономный буфер')}
    hint={t('FLAC и MP3 держат в памяти только около минуты вокруг позиции, а не весь трек. Выключи, если трек с компьютера или из кэша играет с запинками')}
    on={settings.get('audio.mse')}
    onchange={(v) => settings.set('audio.mse', v)}
  />
</Group>

<FallbackOrder />

<More>
  <Group title="SoundCloud" hint={t('Откуда брать звук для треков SoundCloud')}>
    <Switch
      title={t('SoundCloud в качестве Яндекса')}
      hint={t('Если тот же трек есть на Яндексе (исполнитель, название и длительность совпадают), играть его оттуда, в качестве выше. Иначе SoundCloud: AAC 160 кбит/с, с Go+ 256.')}
      on={scViaYandex}
      onchange={setVia}
    />
  </Group>
</More>
