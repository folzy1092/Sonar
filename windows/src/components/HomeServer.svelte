<script lang="ts">
  // Главная с сервером (этап 8): плашка «Продолжить с iPhone» (только предлагает — сама ничего не включает). Чарты —
  // внизу Главной (`SonarCharts home`). Без входа и в офлайне блока нет.
  import { tick } from 'svelte'
  import Cover from './Cover.svelte'
  import Icon from './Icon.svelte'
  import { handoffQueue, homeServer, shouldOffer } from '../lib/home-server.svelte'
  import { ownList } from '../player/playlist-queue'
  import { captureLibraryScope } from '../lib/library-scope'
  import { myQuotasOn } from '../lib/my-subscription.svelte'
  import { handoffPlan } from '../lib/queue-handoff'
  import { player } from '../player/player.svelte'
  import { toast } from '../lib/toast.svelte'
  import { t, tn } from '../lib/i18n.svelte'

  let { onRestoreFocus }: { onRestoreFocus?: () => void } = $props()
  const uid = $props.id()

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
  const detail = $derived([
    offer?.state.track?.title,
    offer?.state.track?.artist,
    queueLen > 1 ? t('{n} {word} в очереди', { n: queueLen, word: tn(queueLen, ['трек', 'трека', 'треков']) }) : null,
  ].filter(Boolean).join(' · '))
  let busy = $state(false)

  // У скрытой кнопки фокус пропадает. Не перехватываем его, если пользователь уже перешёл к другому контролу.
  async function restoreFocus() {
    await tick()
    if (document.activeElement === document.body) onRestoreFocus?.()
  }

  function dismiss() {
    if (!offer) return
    homeServer.dismissedAt = offer.updated_at
    void restoreFocus()
  }

  async function resume() {
    if (!offer || busy) return
    const e = offer
    const device = deviceName
    const playing = player.current?.ref ?? null
    const session = captureLibraryScope()
    const intent = player.intentGeneration
    const playlist = ownList(e.state.context ?? null)
    const limited = !!playlist && myQuotasOn()
    busy = true
    try {
      const q = await handoffQueue(e)
      // пока ждали сервисы, включили своё или скрыли плашку — чужая очередь его не перебивает
      if (!session() || !homeServer.usable || intent !== player.intentGeneration || (player.current?.ref ?? null) !== playing ||
        offer?.updated_at !== e.updated_at || homeServer.dismissedAt >= e.updated_at) return
      if (q.blocked || (playlist && limited !== myQuotasOn())) {
        toast.show(q.blocked === 'limit' ? t('За лимитом этого плейлиста') : t('Не удалось проверить порядок плейлиста. Открой его заново.'))
        return
      }
      await player.playList(q.tracks, q.index, playlist ? `playlist:${playlist}` : null,
        t('Продолжено с {device}', { device }), e.state.position_ms ?? 0)
      if (!session() || player.current?.ref !== e.state.ref) return
      homeServer.dismissedAt = e.updated_at
      void restoreFocus()
      if (q.more > 0) {
        toast.show(t('Перенесена часть очереди: ещё {n} {word} на {device}', { device, n: q.more, word: tn(q.more, ['трек', 'трека', 'треков']) }))
      }
    } finally {
      busy = false
    }
  }

</script>

{#if offer}
  <!-- Пробел на этих кнопках выполняет выбранное действие, а не общую паузу приложения. -->
  <div class="resume" data-local-menu="handoff">
    <button class="resume-main press" aria-labelledby="{uid}-title" aria-describedby="{uid}-detail" onclick={resume} disabled={busy} aria-busy={busy}>
      <Cover url={offer.state.track?.cover_url ?? null} size={36} />
      <span class="text">
        <b id="{uid}-title">{t('Продолжить с {device}', { device: deviceName })}</b>
        <small id="{uid}-detail" title={detail}>{detail}</small>
      </span>
    </button>
    <button class="x" title={t('Скрыть')} aria-label={t('Скрыть')} onclick={dismiss}><Icon name="x" size={15} /></button>
  </div>
{/if}


<style>
  .resume {
    display: flex;
    align-items: center;
    border-radius: var(--radius-m);
    background: var(--plate);
    box-shadow: inset 0 0 0 1px var(--card-line);
  }
  .text {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .text b {
    font-size: calc(13px * var(--fs, 1));
    overflow-wrap: anywhere;
  }
  .text small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .resume-main {
    min-width: 0;
    min-height: calc(var(--ctl-l) + 2 * var(--sp-2));
    flex: 1;
    display: flex;
    align-items: center;
    gap: var(--sp-1);
    padding: var(--sp-1) var(--sp-1) var(--sp-1) var(--sp-2);
    border-radius: var(--radius-m);
    text-align: left;
  }
  .resume-main:hover { background: var(--hover); }
  .resume-main:disabled { opacity: 0.6; }
  .x {
    flex: none;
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
