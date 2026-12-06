<script lang="ts">
  // Главная с сервером (этап 8): плашка «Продолжить с iPhone» (только предлагает — сама ничего не включает). Чарты —
  // внизу Главной (`SonarCharts home`). Без входа и в офлайне блока нет.
  import Cover from './Cover.svelte'
  import Icon from './Icon.svelte'
  import { handoffQueue, homeServer, shouldOffer } from '../lib/home-server.svelte'
  import { handoffPlan } from '../lib/queue-handoff'
  import { player } from '../player/player.svelte'
  import { toast } from '../lib/toast.svelte'
  import { t, tn } from '../lib/i18n.svelte'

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

  /** Сколько треков в окне очереди там — подпись плашки; выпавшие при сборке не вычитаем, их ещё не знаем. */
  const queueLen = $derived(offer ? handoffPlan(offer.state).refs.length : 0)
  let busy = $state(false)

  async function resume() {
    if (!offer || busy) return
    const e = offer
    const device = deviceName
    const playing = player.current?.ref ?? null
    busy = true
    try {
      const q = await handoffQueue(e)
      // пока ждали сервисы, включили своё или скрыли плашку — чужая очередь его не перебивает
      if ((player.current?.ref ?? null) !== playing || homeServer.dismissedAt >= e.updated_at) return
      await player.playList(q.tracks, q.index, null, t('Продолжено с {device}', { device }), e.state.position_ms ?? 0)
      homeServer.dismissedAt = e.updated_at
      if (q.more > 0) {
        toast.show(t('Перенесена часть очереди: ещё {n} {word} на {device}', { device, n: q.more, word: tn(q.more, ['трек', 'трека', 'треков']) }))
      }
    } finally {
      busy = false
    }
  }

</script>

{#if offer}
  <div class="resume">
    <Cover url={offer.state.track?.cover_url ?? null} size={44} />
    <span class="text">
      <b>{t('Продолжить с {device}', { device: deviceName })}</b>
      <small>
        {offer.state.track?.title} · {offer.state.track?.artist}{#if queueLen > 1}
          · {t('{n} {word} в очереди', { n: queueLen, word: tn(queueLen, ['трек', 'трека', 'треков']) })}{/if}
      </small>
    </span>
    <button class="pill primary" onclick={resume} disabled={busy} aria-busy={busy}><Icon name="play" size={14} />{t('Продолжить')}</button>
    <button class="x" title={t('Скрыть')} aria-label={t('Скрыть')} onclick={() => offer && (homeServer.dismissedAt = offer.updated_at)}><Icon name="x" size={15} /></button>
  </div>
{/if}


<style>
  .resume {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2) var(--sp-3);
    margin-top: var(--section-gap, var(--sp-6)); /* как .block на Главной: отступ сверху, иначе прилипает к закрепам */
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
    transition: opacity 0.15s;
  }
  .pill.primary:disabled {
    opacity: 0.6;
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
