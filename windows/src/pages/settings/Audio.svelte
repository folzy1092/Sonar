<script lang="ts">
  // Приложение → Аудио (SETTINGS_NEXT «Аудио»): «Куда выводить звук?» и «Какое качество?» — строками,
  // у качества справа крупно число и мелко kbps; YouTube Music — тем же видом; «Громкость и переходы» вместе
  // с «Тише во время звонков»; «Переход между треками» — обычный, кроссфейд или сведение (docs/BLEND.md §10.2); плюс своё — «Резервный сервис» (порядок перетаскиванием) и «SoundCloud
  // в качестве Яндекса» (тот же механизм резерва, services/fallback.rs). «Наушники» — коррекция AutoEq (Headphones.svelte).
  import { onMount } from 'svelte'
  import { macOutputs, nativeMacAudio } from '../../player/mac-output'
  import { listen } from '@tauri-apps/api/event'
  import { settingsPanel } from '../settings-section.svelte'
  import Rows from '../../components/settings/Rows.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Slider from '../../components/settings/Slider.svelte'
  import { slide } from '../../lib/motion'
  import Group from '../../components/settings/Group.svelte'
  import More from '../../components/settings/More.svelte'
  import FallbackOrder from '../../components/settings/FallbackOrder.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import BlendSettings from './BlendSettings.svelte'
  import StereoCheck from './StereoCheck.svelte'
  import Headphones from './Headphones.svelte'
  import { applyMode, transitionMode, type TransitionMode } from '../../player/blend/settings'
  import { settings } from '../../lib/settings.svelte'
  import { remoteFlags } from '../../lib/remote-flags.svelte'
  import { player } from '../../player/player.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { deepReason, mySubscription, testFreeOn } from '../../lib/my-subscription.svelte'
  import { deepLocked } from '../../lib/subscription'
  import { toast } from '../../lib/toast.svelte'

  type Quality = 'low' | 'medium' | 'high' | 'max'
  const quality = $derived(settings.get('audio.quality'))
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

  onMount(() => {
    // устройства подключили или отключили — список обновляется сам
    const onChange = () => settingsPanel.open && void outputDevices().then((outs) => (devices = [devices[0], ...outs])).catch(() => {})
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
    void outputDevices()
      .then((outs) => (devices = [devices[0], ...outs]))
      .catch(() => {})
  })

  function setQuality(q: Quality) {
    settings.set('audio.quality', q)
  }

  function setVia(on: boolean) {
    settings.set('audio.sc_via_yandex', on)
  }

  const mode = $derived(transitionMode(settings.get('audio.blend'), settings.get('audio.crossfade')))

  /** Сведение отключено дистанционно (lib/remote-flags.svelte.ts): режим не выбрать, сохранённая настройка не меняется. */
  const blendOff = $derived(remoteFlags.off('blend'))

  /** Сведение — Sonar Deep: без подписки при включённых пределах и в режиме тестирования Free не выбрать. */
  const blendLocked = $derived(deepLocked(mySubscription()))

  function setMode(m: TransitionMode) {
    if (m === 'blend' && blendOff) return
    if (m === 'blend' && blendLocked) return toast.show(deepReason())
    const next = applyMode(m, settings.get('audio.crossfade'))
    settings.set('audio.blend', next.blend)
    settings.set('audio.crossfade', next.crossfade)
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

<Rows
  title={t('Какое качество?')}
  hint={t('Потолок для Яндекса. SoundCloud отдаёт свой максимум сам')}
  value={quality}
  options={[
    { id: 'low', label: t('Низкое'), sub: t('Бережёт трафик'), icon: 'music', value: '192', unit: 'kbps' },
    { id: 'medium', label: t('Среднее'), icon: 'headphones', value: '256', unit: 'kbps' },
    { id: 'high', label: t('Высокое'), icon: 'equalizer', value: '320', unit: 'kbps' },
    { id: 'max', label: t('Максимальное'), sub: t('FLAC без потерь'), icon: 'disc', value: '1411', unit: 'kbps' },
  ]}
  onchange={setQuality}
/>

<Rows
  title="YouTube Music"
  hint={t('Качество треков YouTube Music: обычное бережёт трафик, высокое звучит лучше')}
  value={settings.get('audio.yt_quality')}
  options={[
    { id: 'normal', label: t('YouTube::Обычное'), sub: 'AAC', icon: 'headphones', value: '128', unit: 'kbps' },
    { id: 'high', label: t('Высокое'), sub: 'Opus', icon: 'equalizer', value: '160', unit: 'kbps' },
  ]}
  onchange={(v) => settings.set('audio.yt_quality', v as 'normal' | 'high')}
/>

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
  <Choice
    title={t('Переход между треками')}
    hint={blendOff
      ? t('Сведение временно отключено. Ваша настройка сохранится.')
      : blendLocked
      ? testFreeOn() ? t('Режим тестирования Free: сведение не звучит, настройка сохранится') : t('Сведение — только с Sonar Deep. Настройка сохранится')
      : t('Обычный: трек за треком. Кроссфейд: затухание. Сведение: переход по долям, как у диджея')}
    value={mode}
    options={[
      { id: 'normal', label: t('Обычный') },
      { id: 'crossfade', label: t('Кроссфейд') },
      { id: 'blend', label: t('Сведение'), icon: 'vinyl', disabled: blendOff || blendLocked },
    ]}
    onchange={setMode}
  />
  {#if mode === 'crossfade'}
    <div transition:slide={{ duration: 220 }}>
      <Slider
        title={t('Кроссфейд')}
        hint={t('Сколько секунд один трек затухает, а следующий нарастает')}
        value={settings.get('audio.crossfade')}
        min={1}
        max={12}
        unit=" {t('с')}"
        onchange={(v) => settings.set('audio.crossfade', v)}
      />
    </div>
  {:else if mode === 'blend'}
    <div transition:slide={{ duration: 220 }}>
      <BlendSettings />
    </div>
  {/if}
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
