<script lang="ts">
  // Один выбор режимов и характера для экрана Аудио и быстрой панели плеера.
  import type { Snippet } from 'svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import Slider from '../../components/settings/Slider.svelte'
  import { slide } from '../../lib/motion'
  import BlendSettings from './BlendSettings.svelte'
  import { applyMode, transitionMode, type TransitionMode } from '../../player/blend/settings'
  import { settings } from '../../lib/settings.svelte'
  import { remoteFlags } from '../../lib/remote-flags.svelte'
  import { party } from '../../player/blend/party.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { deepReason, mySubscription, testFreeOn } from '../../lib/my-subscription.svelte'
  import { deepLocked } from '../../lib/subscription'
  import { toast } from '../../lib/toast.svelte'

  let { compact = false, details }: { compact?: boolean; details?: Snippet } = $props()

  const mode = $derived(transitionMode(settings.get('audio.blend'), settings.get('audio.crossfade')))

  /** Сведение отключено дистанционно (lib/remote-flags.svelte.ts): режим не выбрать, сохранённая настройка не меняется. */
  const blendOff = $derived(remoteFlags.off('blend'))

  /** Сведение — Sonar Deep: без подписки при включённых пределах и в режиме тестирования Free не выбрать. */
  const blendLocked = $derived(deepLocked(mySubscription()))

  function setMode(m: TransitionMode) {
    if (m === 'blend' && blendOff) return
    if (m === 'blend' && blendLocked) return toast.show(deepReason())
    const next = applyMode(m, settings.get('audio.crossfade'))
    if (!next.blend) party.end()
    settings.set('audio.blend', next.blend)
    settings.set('audio.crossfade', next.crossfade)
  }
</script>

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
  wide={compact}
  fill={compact}
/>
{#if mode === 'crossfade'}
  <div transition:slide={{ duration: 220 }}>
    <Slider
      title={t(compact ? 'Длительность' : 'Кроссфейд')}
      hint={t('Сколько секунд один трек затухает, а следующий нарастает')}
      value={settings.get('audio.crossfade')}
      min={1}
      max={12}
      unit=" {t('с')}"
      onchange={(v) => settings.set('audio.crossfade', v)}
    />
  </div>
{/if}
{#if details}{@render details()}{/if}
{#if mode === 'blend' && (!compact || (!blendOff && !blendLocked))}
  <div transition:slide={{ duration: 220 }}>
    <BlendSettings showDebug={!compact} />
  </div>
{/if}
