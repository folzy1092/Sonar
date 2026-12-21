<script lang="ts">
  import { untrack } from 'svelte'
  // Кадр клипа в полноэкранном плеере (docs/WINDOWS_CLIP_LYRICS_UI.md): видимый плеер YouTube со своим звуком, поиск,
  // выбор и честная причина, если клипа нет. Размер задаёт родитель (player/clip-layout.ts), кадр заполняет его.
  // Ничего Sonar не лежит поверх iframe: подписи, источник и меню видео — под кадром и на кнопке видео; когда открыто
  // меню, видео на паузе и спрятано. Удалённой странице — песочница без доступа к Tauri, сообщения — только от нашего
  // iframe и только с youtube-nocookie. Команды плееру (играть, пауза, перемотка, громкость) шлёт `clips.video`.
  import { clips } from '../lib/clips/session.svelte'
  import type { ClipNone, ClipOption } from '../lib/clips/controller'
  import { commandMessage, embedUrl, listeningMessage, parseYtMessage, YT_ORIGIN, YT_PLAYING, type ClipFailure } from '../lib/clips/yt-embed'
  import { watchUrl } from '../lib/clips/manual-url'
  import { t } from '../lib/i18n.svelte'
  import { windowsClipText } from '../lib/clips/windows-copy'
  import { api } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  import { player } from '../player/player.svelte'
  import ManualClipLink from './ManualClipLink.svelte'

  let { covered = false }: { covered?: boolean } = $props()
  const view = $derived(clips.view)
  const ctl = clips.ctl
  const BRIDGE = 1
  const READY_TIMEOUT_MS = 15_000
  let frame = $state<HTMLIFrameElement>()
  let ready = $state(false)
  let entryMode = $state<'search' | 'link'>('search')
  let failedLink = $state(false)
  let selectedId = $state<string>()
  let query = $state('')
  let searchOpenError = $state(false)
  let queriedRef = ''
  $effect(() => {
    const ref = 'ref' in view ? view.ref : ''
    if (queriedRef === ref) return
    queriedRef = ref
    query = [player.current?.artist, player.current?.title].filter(Boolean).join(' ').slice(0,200)
    entryMode = 'search'
    failedLink = false
    selectedId = undefined
    searchOpenError = false
  })

  const video = $derived(view.kind === 'video' ? view : null)
  // Кадр живёт всю попытку, независимо от фазы и раскладки. Повтор после ошибки монтирует новый кадр.
  const playKey = $derived(video ? `${video.ref}|${video.video.id}` : null)
  const attempt = $derived(video?.instance)
  const src = $derived(video ? embedUrl(video.video.id, location.origin, video.video.startSec) : undefined)

  function noneText(reason: ClipNone): string {
    switch (reason) {
      case 'offline': return t('Нет сети')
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
  const options = $derived(view.kind === 'choose' || view.kind === 'none' ? view.options : [])
  const selected = $derived(options.find(o => o.id === selectedId))
  const searching = $derived(view.kind === 'searching')
  const externalFallback = $derived(view.kind === 'none' || (view.kind === 'choose' && !options.length))
  const canSearch = $derived(!searching && !offline.on && !!query.trim() &&
    !(view.kind === 'none' && (view.reason === 'quota' || view.reason === 'signed_out')))
  function find(ref: string) {
    if (!canSearch) return
    selectedId = undefined
    searchOpenError = false
    ctl.searchFor(ref, query)
  }
  function pick() {
    if (selected && !offline.on) ctl.pick(selected.id)
  }
  const duration = (sec?: number) => sec ? `${Math.floor(sec / 60)}:${String(Math.round(sec % 60)).padStart(2, '0')}` : ''
  async function openSearch(ref: string) {
    const term = query.trim()
    if (clips.remotelyDisabled || offline.on || !term || ref !== player.current?.ref) return
    searchOpenError = false
    try { await api.openUrl('https://www.youtube.com/results?search_query=' + encodeURIComponent(term)) }
    catch { if (queriedRef === ref && query.trim() === term) searchOpenError = true }
  }
  function external(id: string) { const url = watchUrl(id); if (url && !clips.remotelyDisabled && !offline.on) void api.openUrl(url).catch(() => undefined) }

  // мост IFrame API по postMessage: только наш iframe и только с источника youtube-nocookie;
  // события прошлого ролика не доходят — у каждого ролика свой обработчик и свой ключ в `clips.video`
  $effect(() => {
    const key = playKey, node = frame, instance = attempt
    const target = node?.contentWindow
    if (!key || !target) return
    const cut = key.lastIndexOf('|')
    const ref = key.slice(0, cut), id = key.slice(cut + 1)
    const tv = clips.video
    ready = false
    // Прослушиваем и останавливаем именно этот iframe, даже если bind:this уже указывает на следующий.
    const post = (message: string) => target.postMessage(message, YT_ORIGIN)
    clips.connect((func, args) => post(commandMessage(BRIDGE, func, args)))
    const onMessage = (e: MessageEvent) => {
      if (e.source !== target || e.origin !== YT_ORIGIN || clips.remotelyDisabled) return
      for (const ev of parseYtMessage(e.data)) {
        if (ctl.view.kind !== 'video' || ctl.view.instance !== instance) break
        if (ev.type === 'ready') {
          if (ready) continue
          ready = true
          clearInterval(knock)
          clearTimeout(giveUp)
          post(commandMessage(BRIDGE, 'addEventListener', ['onStateChange']))
          post(commandMessage(BRIDGE, 'addEventListener', ['onError']))
          post(commandMessage(BRIDGE, 'addEventListener', ['onAutoplayBlocked']))
          tv.onReady(key)
          ctl.videoReady(ref, id)
        } else if (ev.type === 'blocked') { if (!tv.playing) ctl.videoBlocked(ref, id) }
        else if (ev.type === 'state') {
          if (ev.state === YT_PLAYING && (covered || document.visibilityState !== 'visible' || player.current?.ref !== ref)) {
            post(commandMessage(BRIDGE, 'pauseVideo'))
            continue
          }
          tv.onState(key, ev.state)
          ctl.videoState(ref, id, ev.state)
          if (ev.state === YT_PLAYING && !ctl.driving) post(commandMessage(BRIDGE, 'pauseVideo'))
        } else if (ev.type === 'error') ctl.videoError(ref, id, ev.code)
        else if (ev.type === 'buffered') tv.onBuffered(key, ev.fraction)
        else if (ev.type === 'duration') tv.onDuration(key, ev.sec)
        else if (tv.onTime(key, ev.sec)) ctl.videoTime(ref, id, ev.sec)
      }
    }
    window.addEventListener('message', onMessage)
    const knock = setInterval(() => { if (!ready) post(listeningMessage(BRIDGE)) }, 250)
    const giveUp = setTimeout(() => { if (!ready) ctl.videoError(ref, id, 'timeout') }, READY_TIMEOUT_MS)
    return () => {
      window.removeEventListener('message', onMessage)
      clearInterval(knock)
      clearTimeout(giveUp)
      post(commandMessage(BRIDGE, 'stopVideo'))
      clips.connect(null)
    }
  })
  // одна дорожка за раз: видео играет, только когда оно источник, его ничто не закрывает и пользователь не на паузе
  $effect(() => { const hidden = covered; untrack(() => { clips.video.setCovered(hidden); if (hidden) ctl.cancelStarting(); else ctl.frameUncovered() }) })
  // громкость Sonar — и для видео (та же кривая, что у музыки)
  $effect(() => {
    const v = player.volume
    if (ready) untrack(() => clips.video.setVolume(v))
  })
</script>

{#snippet option(o: ClipOption)}
  <li><button type="button" class="option" aria-pressed={selectedId === o.id} onclick={() => selectedId = o.id}
    onkeydown={e => { if (e.key === 'Enter' && selected?.id === o.id) { e.preventDefault(); pick() } }}>
    {#if !offline.on}<img alt="" width="64" height="36" loading="lazy"
      src={offline.src('https://i.ytimg.com/vi/' + o.id + '/mqdefault.jpg')} referrerpolicy="no-referrer"
      onerror={e => e.currentTarget.setAttribute('hidden', '')} />{/if}
    <b>{o.title}</b>
    <small>{[o.official && windowsClipText('Официальный клип'), o.channel, o.durationSec && duration(o.durationSec)].filter(Boolean).join(' · ')}</small>
  </button></li>
{/snippet}

{#snippet search(ref: string)}
  <form class="find" aria-busy={searching} onsubmit={e => { e.preventDefault(); if (selected) pick(); else find(ref) }}>
    <div class="search-fields">
      <label>{windowsClipText('Артист и название трека')}
        <input type="search" bind:value={query} maxlength="200" autocomplete="off"
          oninput={() => { selectedId = undefined; searchOpenError = false }} />
      </label>
      <button type={selected ? 'button' : 'submit'} disabled={!canSearch} onclick={() => { if (selected) find(ref) }}>{t('Поиск')}</button>
    </div>
    {#if options.length}
      <span class="source-label" id="clip-result-source">{windowsClipText('Результаты YouTube')}</span>
      <ul aria-labelledby="clip-result-source">{#each options as o (o.id)}{@render option(o)}{/each}</ul>
      <button class="primary" type="submit" disabled={!selected || offline.on}>{windowsClipText('Включить в плеере')}</button>
    {/if}
  </form>
  {#if externalFallback}
    <button class="secondary" type="button" disabled={offline.on || !query.trim()}
      onclick={() => void openSearch(ref)}>{t('Открыть поиск на YouTube')}</button>
  {/if}
  {#if searchOpenError}<small role="status">{t('Не удалось открыть ссылку')}</small>{/if}
{/snippet}

{#snippet back()}
  <button type="button" onclick={() => ctl.skip()}>{t('Вернуться к треку')}</button>
{/snippet}

<div class="stage" role="region" aria-label={t('Клип')}>
  {#if view.kind === 'video' && src}
    <div class="screen" class:hidden={covered}>
      {#key video?.instance}
        <iframe bind:this={frame} {src} title={t('Клип на YouTube')}
          sandbox="allow-scripts allow-same-origin allow-presentation"
          allow="autoplay; encrypted-media; picture-in-picture; fullscreen" allowfullscreen
          referrerpolicy="strict-origin-when-cross-origin"></iframe>
      {/key}
      {#if covered}<p class="cover-note">{t('Видео на паузе, пока открыто меню')}</p>{/if}
    </div>
  {:else if view.kind === 'confirm'}
    <div class="screen note">
      <p role="status">{t('Сейчас играет сведение. Клип YouTube звучит сам — сведение для этого трека остановится.')}</p>
      <div class="actions">
        <button type="button" class="main" onclick={() => ctl.confirm()}>{t('Смотреть клип вместо сведения')}</button>
        <button type="button" onclick={() => ctl.skip()}>{t('Остаться со сведением')}</button>
      </div>
    </div>
  {:else if view.kind === 'searching' || view.kind === 'choose' || view.kind === 'none'}
    <div class="screen note list">
      <div class="entry-modes" role="group" aria-label={t('Клип')}>
        <button type="button" aria-pressed={entryMode === 'search'} onclick={() => entryMode = 'search'}>{windowsClipText('Поиск клипа')}</button>
        <button type="button" aria-pressed={entryMode === 'link'} onclick={() => entryMode = 'link'}>{windowsClipText('Прямая ссылка')}</button>
      </div>
      {#if entryMode === 'search'}
        <p role="status">{view.kind === 'searching' ? t('Ищу клип…') : view.kind === 'none' ? noneText(view.reason)
          : view.close ? t('Два похожих клипа — выбери нужный') : options.length ? t('Выбери клип') : t('Других клипов не нашлось')}</p>
        {@render search(view.ref)}
      {:else}
        <div class="manual"><ManualClipLink trackRef={view.ref} /></div>
      {/if}
      <div class="actions">
        {@render back()}
      </div>
    </div>
  {:else if view.kind === 'failed'}
    <div class="screen note list">
      <p role="status">{failureText(view.failure)}</p>
      {#if failedLink}<div class="manual"><ManualClipLink trackRef={view.ref} /></div>{/if}
      <div class="actions">
        <button type="button" onclick={() => ctl.chooseOther()}>{t('Выбрать другой')}</button>
        <button type="button" onclick={() => ctl.reject()}>{t('Это не тот клип')}</button>
        <button type="button" aria-expanded={failedLink} onclick={() => failedLink = !failedLink}>{windowsClipText('Прямая ссылка')}</button>
        {@render back()}
        <button class="secondary" type="button" disabled={offline.on} onclick={() => external(view.video.id)}>{t('Открыть на YouTube')}</button>
      </div>
    </div>
  {/if}
</div>

<style>
  .stage { width: 100%; height: 100%; min-width: 0; }
  .screen {
    position: relative; width: 100%; height: 100%; border-radius: 14px; overflow: hidden;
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
  .option:hover, .option:focus-visible, .option[aria-pressed='true'] { background: rgba(255, 255, 255, 0.14); }
  .option[aria-pressed='true'] { outline: 1px solid currentColor; outline-offset: -1px; }
  .option:has(img:not([hidden])) { grid-template-columns: 64px minmax(0, 1fr); column-gap: 10px; align-items: center; }
  .option img { grid-row: span 2; border-radius: 4px; object-fit: cover; }
  .option b { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .option small { overflow-wrap: anywhere; color: rgba(255, 255, 255, 0.65); }
  .actions { display: flex; flex-wrap: wrap; justify-content: center; gap: var(--sp-2); }
  .actions button { height: var(--ctl-s); padding: 0 var(--sp-4); border-radius: 999px; font-weight: 600; color: #fff;
    background: rgba(255, 255, 255, 0.1); }
  .actions button:hover:not(:disabled) { background: rgba(255, 255, 255, 0.18); }
  .actions button.main { background: #fff; color: #000; }
  .actions button:disabled { opacity: 0.45; cursor: default; }
  .find { display: grid; gap: 8px; }
  .source-label { font-size: var(--fs-2); color: #fff; font-weight: 650; }
  .search-fields { display: flex; flex-wrap: wrap; align-items: end; gap: 8px; }
  .find button { padding: 0 12px; }
  .find .primary { justify-self: start; color: #171717; background: #fff; font-weight: 650; }
  .entry-modes { display: flex; flex-wrap: wrap; gap: 6px; }
  .entry-modes button { min-height: 36px; padding: 0 12px; border-radius: var(--radius-s); color: #fff; background: rgba(255, 255, 255, 0.08); }
  .entry-modes button[aria-pressed='true'] { background: #fff; color: #171717; font-weight: 650; }
  .list .secondary { justify-self: start; min-height: 32px; padding: 0 6px; color: #fff; background: none; text-decoration: underline; text-underline-offset: 3px; }
  .list .secondary:disabled { opacity: .48; }
  .find label { display: grid; flex: 1; min-width: min(150px, 100%); gap: 4px; font-size: var(--fs-2); }
  .find input, .find button { min-height: 36px; border: 1px solid rgba(255,255,255,.32); border-radius: var(--radius-s); color: #fff; padding: 4px 10px; }
  .find input { width: 100%; background: #141417; }
  .find button:disabled { opacity: .48; }
  .manual { display: grid; gap: var(--sp-2); padding: var(--sp-3); border-radius: var(--radius-s); background: rgba(255, 255, 255, 0.06); }

</style>
