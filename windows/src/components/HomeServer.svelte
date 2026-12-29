<script lang="ts">
  // Главная с сервером (этап 8): плашка «Продолжить с iPhone» (только предлагает — сама ничего не включает). Чарты —
  // внизу Главной (`SonarCharts home`). Без входа и в офлайне блока нет.
  import { tick } from 'svelte'
  import ResumeCard from './ResumeCard.svelte'
  import { handoffQueue, homeServer, shouldOffer } from '../lib/home-server.svelte'
  import { ownList } from '../player/playlist-queue'
  import { captureLibraryScope } from '../lib/library-scope'
  import { myQuotasOn } from '../lib/my-subscription.svelte'
  import { handoffPlan } from '../lib/queue-handoff'
  import { player } from '../player/player.svelte'
  import { toast } from '../lib/toast.svelte'
  import { t, tn } from '../lib/i18n.svelte'

  let { onRestoreFocus }: { onRestoreFocus?: () => void } = $props()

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
  const deviceName = $derived.by(() => {
    const device = offer?.device
    if (device?.platform === 'ios') return 'iPhone'
    if (device?.platform === 'android') return 'Android'
    if (device?.name?.trim()) return device.name
    if (device?.platform === 'macos') return 'Mac'
    if (device?.platform === 'windows') return t('ПК')
    return t('другого устройства')
  })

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
  <ResumeCard kind="handoff" cover={offer.state.track?.cover_url ?? null}
    title={t('Продолжить с {device}', { device: deviceName })} {detail} {busy} {resume} {dismiss} />
{/if}
