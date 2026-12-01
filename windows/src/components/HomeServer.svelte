<script lang="ts">
  // Главная с сервером (этап 8): плашка «Продолжить с iPhone» (только предлагает — сама ничего не включает) и ряд
  // «Топ недели» (полные чарты — на странице «Вместе», SonarCharts). Без входа и в офлайне блока нет.
  import Cover from './Cover.svelte'
  import SonarCharts from './SonarCharts.svelte'
  import Icon from './Icon.svelte'
  import { asTrack, homeServer, shouldOffer } from '../lib/home-server.svelte'
  import { player } from '../player/player.svelte'
  import { t } from '../lib/i18n.svelte'

  $effect(() => {
    void homeServer.load()
    // окно вернули из трея / развернули — Главная смонтирована давно, «Продолжить с …» могло устареть
    const again = () => {
      if (document.visibilityState === 'visible') void homeServer.load(true)
    }
    document.addEventListener('visibilitychange', again)
    window.addEventListener('focus', again)
    return () => {
      document.removeEventListener('visibilitychange', again)
      window.removeEventListener('focus', again)
    }
  })

  const offer = $derived(
    homeServer.elsewhere && homeServer.elsewhere.updated_at > homeServer.dismissedAt && shouldOffer(homeServer.elsewhere, player.current?.ref ?? null, Date.now())
      ? homeServer.elsewhere
      : null,
  )
  const deviceName = $derived(
    offer?.device.platform === 'ios' ? 'iPhone' : offer?.device.platform === 'android' ? 'Android' : (offer?.device.name ?? t('другого устройства')),
  )

  async function resume() {
    if (!offer) return
    const st = offer.state
    await player.playList([asTrack({ ref: st.ref, ...st.track })], 0, null, t('Продолжено с {device}', { device: deviceName }), st.position_ms ?? 0)
    homeServer.dismissedAt = offer.updated_at
  }

</script>

{#if offer}
  <div class="resume">
    <Cover url={offer.state.track?.cover_url ?? null} size={44} />
    <span class="text">
      <b>{t('Продолжить с {device}', { device: deviceName })}</b>
      <small>{offer.state.track?.title} · {offer.state.track?.artist}</small>
    </span>
    <button class="pill primary" onclick={resume}><Icon name="play" size={14} />{t('Продолжить')}</button>
    <button class="x" title={t('Скрыть')} aria-label={t('Скрыть')} onclick={() => offer && (homeServer.dismissedAt = offer.updated_at)}><Icon name="x" size={15} /></button>
  </div>
{/if}

<!-- на Главной — компактный ряд «Топ недели», три колонки чартов живут на странице «Вместе» (COMMUNITY Э3) -->
<SonarCharts compact />

<style>
  .resume {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2) var(--sp-3);
    margin-bottom: var(--section-gap, var(--sp-6));
    border-radius: var(--radius-l);
    background: var(--plate);
  }
  .text {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .text small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    font-weight: 600;
  }
  .pill.primary {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .x {
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 999px;
    color: var(--text-3);
  }
  .x:hover {
    background: var(--hover);
    color: var(--text);
  }
</style>
