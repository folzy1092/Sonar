<script lang="ts">
  import { untrack } from 'svelte'
  // Экран клипа на месте обложки (SONAR_1_2_0 §3): видимый плеер YouTube со своим звуком, поиск, выбор и честная
  // причина, если клипа нет. Ничего Sonar не лежит поверх iframe: подписи и кнопки — под видео, а когда открыто меню,
  // видео на паузе и спрятано («временно выходить из просмотра»). Удалённой странице — песочница без доступа к Tauri.
  import { clips } from '../lib/clips/session.svelte'
  import type { ClipNone, ClipOption } from '../lib/clips/controller'
  import { commandMessage, embedUrl, listeningMessage, parseYtMessage, YT_ORIGIN, type ClipFailure } from '../lib/clips/yt-embed'
  import { watchUrl } from '../lib/clips/manual-url'
  import { t } from '../lib/i18n.svelte'
  import { api } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  import ManualClipLink from './ManualClipLink.svelte'

  let { covered = false }: { covered?: boolean } = $props()
  const view = $derived(clips.view)
  const ctl = clips.ctl
  const BRIDGE = 1
  const READY_TIMEOUT_MS = 15_000
  let frame = $state<HTMLIFrameElement>()
  let ready = $state(false)
  let showManual = $state(false)

  const video = $derived(view.kind === 'video' ? view : null)
  // плеер пересоздаётся только при смене записи или видео, а не при смене фазы (иначе сбивался бы просмотр)
  const playKey = $derived(video ? `${video.ref}|${video.video.id}` : null)
  const src = $derived.by(() => {
    if (!playKey) return undefined
    return untrack(() => video ? embedUrl(video.video.id, location.origin, video.video.startSec) : undefined)
  })

  function noneText(reason: ClipNone): string {
    switch (reason) {
      case 'offline': return t('Нет сети — клип не ищу, играет Sonar')
      case 'unconfigured': return t('Поиск клипов не настроен')
      case 'quota': return t('Поиск клипов на сегодня исчерпан')
      case 'limit': return t('Слишком много поисков клипов, попробуй позже')
      case 'unavailable': return t('YouTube сейчас не отвечает')
      case 'signed_out': return t('Войди в Sonar, чтобы искать клипы')
      case 'not_found': return t('Клип не найден')
      case 'weak': return t('Точного совпадения нет — клип не включён')
      default: return t('Не удалось найти клип')
    }
  }
  function failureText(f: ClipFailure): string {
    switch (f) {
      case 'bad_request': return t('YouTube не принял ссылку на это видео')
      case 'unavailable': return t('Видео удалено или скрыто')
      case 'not_embeddable': return t('Автор запретил показывать это видео в приложениях')
      case 'identity': return t('YouTube не пустил встроенный плеер в этом приложении')
      case 'timeout': return t('Плеер YouTube не ответил')
      default: return t('Встроенный плеер YouTube не смог показать видео')
    }
  }
  const retryable = (r: ClipNone) => r === 'unavailable' || r === 'error' || r === 'limit'
  const duration = (sec?: number) => sec ? `${Math.floor(sec / 60)}:${String(Math.round(sec % 60)).padStart(2, '0')}` : ''
  function external(id: string) { const url = watchUrl(id); if (url && !offline.on) void api.openUrl(url).catch(() => undefined) }

  function post(message: string) { frame?.contentWindow?.postMessage(message, YT_ORIGIN) }

  // мост IFrame API по postMessage: только наш iframe и только с источника youtube-nocookie
  $effect(() => {
    const key = playKey, node = frame
    if (!key || !node) return
    const cut = key.lastIndexOf('|')
    const ref = key.slice(0, cut), id = key.slice(cut + 1)
    ready = false
    let heard = false
    const onMessage = (e: MessageEvent) => {
      if (e.source !== node.contentWindow || e.origin !== YT_ORIGIN) return
      heard = true
      for (const ev of parseYtMessage(e.data)) {
        if (ev.type === 'ready') {
          if (ready) continue
          ready = true
          post(commandMessage(BRIDGE, 'addEventListener', ['onStateChange']))
          post(commandMessage(BRIDGE, 'addEventListener', ['onError']))
          ctl.videoReady(ref, id)
        } else if (ev.type === 'state') ctl.videoState(ref, id, ev.state)
        else if (ev.type === 'error') ctl.videoError(ref, id, ev.code)
        else ctl.videoTime(ref, id, ev.sec)
      }
    }
    window.addEventListener('message', onMessage)
    const knock = setInterval(() => { if (!heard) post(listeningMessage(BRIDGE)) }, 250)
    const giveUp = setTimeout(() => { if (!ready) ctl.videoError(ref, id, 'timeout') }, READY_TIMEOUT_MS)
    return () => {
      window.removeEventListener('message', onMessage)
      clearInterval(knock)
      clearTimeout(giveUp)
      post(commandMessage(BRIDGE, 'stopVideo'))
    }
  })
  // одна дорожка за раз: видео играет только в фазе `playing` и когда его ничто не закрывает
  $effect(() => {
    const phase = video?.phase
    if (!ready || !phase) return
    post(commandMessage(BRIDGE, phase === 'playing' && !covered ? 'playVideo' : 'pauseVideo'))
  })
</script>

{#snippet option(o: ClipOption)}
  <li><button type="button" class="option" onclick={() => ctl.pick(o.id)}>
    <b>{o.title}</b><small>{o.channel}{#if o.durationSec} · {duration(o.durationSec)}{/if}</small>
  </button></li>
{/snippet}

{#snippet actions(withOther: boolean, withReject: boolean, id?: string)}
  <div class="actions">
    {#if withOther}<button type="button" onclick={() => ctl.chooseOther()}>{t('Выбрать другой')}</button>{/if}
    {#if withReject}<button type="button" onclick={() => ctl.reject()}>{t('Это не тот клип')}</button>{/if}
    {#if id}<button type="button" disabled={offline.on} onclick={() => external(id)}>{t('Открыть на YouTube')}</button>{/if}
    <button type="button" class="main" onclick={() => ctl.skip()}>{t('Вернуться к треку')}</button>
  </div>
{/snippet}

<div class="stage" role="region" aria-label={t('Клип')}>
  {#if view.kind === 'video' && src}
    <div class="screen" class:hidden={covered}>
      {#key src}
        <iframe bind:this={frame} {src} title={t('Клип на YouTube')}
          sandbox="allow-scripts allow-same-origin allow-presentation"
          allow="autoplay; encrypted-media; picture-in-picture; fullscreen" allowfullscreen
          referrerpolicy="strict-origin-when-cross-origin"></iframe>
      {/key}
      {#if covered}<p class="cover-note">{t('Видео на паузе, пока открыто меню')}</p>{/if}
    </div>
    <p class="source">
      <b>{t('YouTube · свой звук клипа')}</b>
      {#if view.phase === 'loading'}<span>{t('Загружаю видео… Sonar пока играет')}</span>
      {:else if view.phase === 'held'}<span>{t('Жду конца перехода')}</span>
      {:else if view.phase === 'yielded'}<span>{t('Играет Sonar — видео на паузе')}</span>
      {:else if view.video.channel}<span>{view.video.channel}</span>{/if}
    </p>
    {@render actions(true, true, view.video.id)}
  {:else if view.kind === 'searching'}
    <div class="screen note"><p role="status" class="busy">{t('Ищу клип…')}</p></div>
    <p class="source"><span>{t('Пока играет Sonar')}</span></p>
    <div class="actions"><button type="button" onclick={() => ctl.skip()}>{t('Пропустить клип')}</button></div>
  {:else if view.kind === 'confirm'}
    <div class="screen note">
      <p role="status">{t('Сейчас играет сведение. Клип YouTube звучит сам — сведение для этого трека остановится.')}</p>
      <div class="actions">
        <button type="button" class="main" onclick={() => ctl.confirm()}>{t('Смотреть клип вместо сведения')}</button>
        <button type="button" onclick={() => ctl.skip()}>{t('Остаться со сведением')}</button>
      </div>
    </div>
  {:else if view.kind === 'choose'}
    <div class="screen note list">
      <p role="status">{view.close ? t('Два похожих клипа — выбери нужный') : view.options.length ? t('Выбери клип') : t('Других клипов не нашлось')}</p>
      {#if view.options.length}<ul>{#each view.options as o (o.id)}{@render option(o)}{/each}</ul>{/if}
    </div>
    {#if showManual}<div class="manual"><ManualClipLink trackRef={view.ref} /></div>{/if}
    <div class="actions">
      <button type="button" aria-expanded={showManual} onclick={() => showManual = !showManual}>{t('Вставить ссылку')}</button>
      <button type="button" class="main" onclick={() => ctl.skip()}>{t('Вернуться к треку')}</button>
    </div>
  {:else if view.kind === 'none'}
    <div class="screen note">
      <p role="status">{noneText(view.reason)}</p>
      {#if view.reason === 'unconfigured'}<small>{t('Автоматический поиск не проверен — можно вставить ссылку YouTube вручную.')}</small>{/if}
      {#if view.reason === 'weak' || view.reason === 'not_found'}<small>{t('Sonar играет дальше и попробует на следующем треке.')}</small>{/if}
    </div>
    {#if showManual || view.reason === 'unconfigured'}<div class="manual"><ManualClipLink trackRef={view.ref} /></div>{/if}
    <div class="actions">
      {#if retryable(view.reason) && !offline.on}<button type="button" onclick={() => ctl.retry()}>{t('Повторить')}</button>{/if}
      {#if view.options.length}<button type="button" onclick={() => ctl.chooseOther()}>{t('Выбрать другой')}</button>{/if}
      {#if view.reason !== 'unconfigured'}<button type="button" aria-expanded={showManual} onclick={() => showManual = !showManual}>{t('Вставить ссылку')}</button>{/if}
      <button type="button" class="main" onclick={() => ctl.skip()}>{t('Вернуться к треку')}</button>
    </div>
  {:else if view.kind === 'failed'}
    <div class="screen note">
      <p role="status">{failureText(view.failure)}</p>
      <small>{t('Sonar продолжает играть. Видео можно открыть на YouTube.')}</small>
    </div>
    {@render actions(true, true, view.video.id)}
  {/if}
</div>

<style>
  .stage { display: grid; gap: var(--sp-3); width: 100%; min-width: 0; }
  .screen {
    position: relative; width: 100%; aspect-ratio: 16 / 9; border-radius: 14px; overflow: hidden;
    background: #000; box-shadow: 0 24px 60px -20px rgba(0, 0, 0, 0.8);
  }
  /* видео не обрезается и не растягивается: плеер YouTube сам вписывает кадр в 16:9 */
  iframe { display: block; width: 100%; height: 100%; border: 0; }
  .screen.hidden iframe { visibility: hidden; }
  .cover-note { position: absolute; inset: 0; display: grid; place-items: center; margin: 0; padding: var(--sp-4);
    color: rgba(255, 255, 255, 0.7); text-align: center; }
  .note { display: grid; align-content: center; justify-items: center; gap: var(--sp-3); padding: var(--sp-5);
    background: rgba(255, 255, 255, 0.06); text-align: center; box-sizing: border-box; }
  .note p { margin: 0; font-weight: 650; }
  .note small { color: rgba(255, 255, 255, 0.65); }
  .list { align-content: start; justify-items: stretch; overflow-y: auto; text-align: left; }
  ul { display: grid; gap: 4px; margin: 0; padding: 0; list-style: none; }
  .option { display: grid; width: 100%; gap: 2px; padding: 8px 10px; border-radius: var(--radius-s); text-align: left;
    background: rgba(255, 255, 255, 0.06); color: #fff; }
  .option:hover, .option:focus-visible { background: rgba(255, 255, 255, 0.14); }
  .option b { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .option small { color: rgba(255, 255, 255, 0.65); }
  .source { display: flex; flex-wrap: wrap; gap: 0 var(--sp-2); margin: 0; font-size: var(--fs-2); color: rgba(255, 255, 255, 0.65); }
  .source b { color: #fff; font-weight: 650; }
  .actions { display: flex; flex-wrap: wrap; gap: var(--sp-2); }
  .actions button { height: var(--ctl-s); padding: 0 var(--sp-4); border-radius: 999px; font-weight: 600; color: #fff;
    background: rgba(255, 255, 255, 0.1); }
  .actions button:hover:not(:disabled) { background: rgba(255, 255, 255, 0.18); }
  .actions button.main { background: #fff; color: #000; }
  .actions button:disabled { opacity: 0.45; cursor: default; }
  .manual { display: grid; gap: var(--sp-2); padding: var(--sp-3); border-radius: var(--radius-s); background: rgba(255, 255, 255, 0.06); }
  .busy { animation: breathe 1.4s ease-in-out infinite; }
  @keyframes breathe { 50% { opacity: 0.55; } }
  @media (prefers-reduced-motion: reduce) { .busy { animation: none; } }
  :global(.no-motion) .busy { animation: none; }
</style>
