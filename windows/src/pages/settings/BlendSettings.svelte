<script lang="ts">
  import Choice from '../../components/settings/Choice.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { amDev } from '../../lib/my-subscription.svelte'
  import { BLEND_TYPES, blendType } from '../../player/blend/settings'
  import { KIND_TEXT } from '../../player/blend/view'

  let { showDebug = true }: { showDebug?: boolean } = $props()

  const type = $derived(blendType(settings.get('audio.blend_type')))
  const dev = $derived(amDev())
</script>

<Choice
  title={t('Вид сведения')}
  hint={t(KIND_TEXT[type].about)}
  value={type}
  options={BLEND_TYPES.map((k) => ({ id: k, label: t(KIND_TEXT[k].name) }))}
  onchange={(v) => settings.set('audio.blend_type', v)}
  wide
  fill
/>
{#if dev && showDebug}
  <Switch
    title={t('Отладочная панель')}
    hint={t('Карточка у плеера: анализ треков, план перехода и его фазы. Только для Dev')}
    on={settings.get('audio.blend_debug')}
    onchange={(v) => settings.set('audio.blend_debug', v)}
  />
{/if}
