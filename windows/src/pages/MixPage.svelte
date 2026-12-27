<script lang="ts">
  // Страница подборки «Для тебя» (параметр роутера — `MixId`): шапка как у плейлиста с мозаикой,
  // «Слушать», «Перемешать», ⊕ «В мои плейлисты»; у «Похоже на трек» — ещё «Выбрать трек».
  // Треки собирает `mixes` (локально, сетевые — с кэшем на день).
  import { onMount, untrack } from 'svelte'
  import ScrollStick from '../components/ScrollStick.svelte'
  import CollectionHeader from '../components/CollectionHeader.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import TrackPicker from '../components/TrackPicker.svelte'
  import { api, errorText, type Playlist, type Track } from '../lib/api'
  import { durationText, tracksText } from '../lib/format'
  import { router } from '../app/router.svelte'
  import { player } from '../player/player.svelte'
  import { t } from '../lib/i18n.svelte'
  import { isMixId, type MixId } from '../lib/home-mixes'
  import { PixelCollage } from '../lib/pixel-collage.svelte'
  import { home } from './home-data.svelte'
  import { mixes } from './mixes.svelte'
  import { library } from '../lib/library.svelte'
  import { copyName } from '../lib/playlist-copy'
  import { toast } from '../lib/toast.svelte'
  import { receiptText } from '../lib/playlist-receipt'
  import { confirm } from '../lib/confirm.svelte'
  import { importScopeEpoch } from '../lib/import-scope'
  import { captureLibraryScope, onLibraryScopeChange } from '../lib/library-scope'
  import { settings } from '../lib/settings.svelte'
  import { offline } from '../lib/offline.svelte'

  const id: MixId = isMixId(router.param) ? router.param : 'daypart'
  const context = `mix:${id}`

  let filter = $state('')
  let saving = $state(false)
  let picking = $state(false)
  let retryState = $state(0), failedKey = $state('')
  let scopeEpoch = $state(importScopeEpoch())
  let savedState = $state<{ key: string; scopeToken: string; playlist: Playlist | null } | null>(null)
  const shelf = id === 'new' ? 'discoveries' : id
  let tracksEl: HTMLDivElement | undefined = $state()

  const items = $derived(mixes.tracks(id))
  const pc = new PixelCollage()
  $effect(() => pc.set(items))
  const title = $derived(mixes.title(id))
  const refs = $derived([...new Set(items.map(x => x.ref))])
  const copyWord = $derived(t('копия'))
  const saveKey = $derived(JSON.stringify([scopeEpoch, shelf, refs, title, copyWord]))
  const saved = $derived(savedState?.key === saveKey ? savedState : null)
  const loading = $derived(mixes.isLoading(id) && !items.length)
  const visible = $derived.by(() => {
    const q = filter.trim().toLowerCase()
    return q ? items.filter((x) => `${x.title} ${x.artist}`.toLowerCase().includes(q)) : items
  })
  const total = $derived(items.reduce((s, x) => s + x.duration_ms, 0))

  onMount(() => onLibraryScopeChange(changed => {
    scopeEpoch = importScopeEpoch()
    savedState = null
    saving = false
    picking = false
    if (changed) filter = ''
  }))

  $effect(() => {
    scopeEpoch
    if (offline.on || !settings.loaded) return
    // Повторить чтение после подтверждения области, даже если экран уже открыт.
    settings.verifiedProfileStamp()
    let mounted = true
    const current = captureLibraryScope()
    untrack(() => {
      // При прямом переходе или смене владельца Главная могла ещё не загрузиться.
      const ready = !home.recent.length && !home.mix.length ? home.load() : Promise.resolve(true)
      void ready.then(loaded => {
        if (!loaded || !mounted || !current() || offline.on) return
        void mixes.load()
        if (id === 'like' && !mixes.seed) picking = true
      })
    })
    return () => { mounted = false }
  })

  // Re-open, recommendation refresh, language and library mutations re-read the local database.
  $effect(() => {
    library.version
    void retryState
    failedKey = ''
    const key = saveKey
    const trackRefs = $state.snapshot(refs)
    const currentTitle = title
    const word = copyWord
    let active = true
    // При повторном чтении того же снимка не сбрасываем только что подтверждённую галочку.
    // Другая подборка сразу исключена условием savedState.key === saveKey.
    if (trackRefs.length) void api.recommendationState(shelf, currentTitle, word, trackRefs).then(
      result => { if (active && key === saveKey) savedState = { key, ...result } },
      e => {
        if (!active || key !== saveKey) return
        failedKey = key
        // A failed snapshot reread cannot undo or obscure a known commit.
        if (!saved) toast.show(errorText(e))
      },
    )
    return () => { active = false }
  })

  const play = (i: number) => player.playList(visible, i, context, title)

  async function save() {
    if (!items.length || saving || !saved) return
    const state = saved
    const key = saveKey
    const currentTitle = title
    const word = copyWord
    const trackRefs = $state.snapshot(refs)
    const tracks = $state.snapshot(items) as Track[]
    const epoch = importScopeEpoch()
    const currentScope = () => epoch === importScopeEpoch()
    const current = () => currentScope() && key === saveKey
    saving = true
    let message = '', open: {label: string; run: () => void} | undefined
    try {
      if (state.playlist) {
        const p = state.playlist
        if (!await confirm.ask({ title: t('Убрать из моих плейлистов'), text: p.name, yes: t('Удалить'), no: t('Отмена'), danger: true }) || !current()) return
        await api.removeRecommendation(shelf, currentTitle, word, trackRefs, state.scopeToken, p.id)
        library.applyPlaylistReceipt({ removed: p.id }, currentScope)
        if (current()) {
          savedState = { key, scopeToken: state.scopeToken, playlist: null }
          message = t('Плейлист «{title}» удалён', { title: p.name })
        }
      } else {
        if (!library.roomForPlaylist() || !current()) return
        const p = await api.saveRecommendation(shelf, currentTitle, word, copyName(currentTitle, library.playlists.map(p => p.name), word), tracks, state.scopeToken)
        library.applyPlaylistReceipt(p, currentScope)
        if (current()) {
          savedState = { key, scopeToken: state.scopeToken, playlist: p }
          message = t('Сохранено в мои плейлисты')
          open = { label: t('Открыть'), run: () => { if (currentScope()) router.go('playlist', p.id) } }
        }
      }
      if (!currentScope()) return
      const refreshed = await library.refreshPlaylists(currentScope, false)
      if (current() && message) toast.show(receiptText(message, refreshed), 4000, open)

    } catch (e) {
      if (current()) toast.show(errorText(e))
    } finally { if (currentScope()) saving = false }
  }

  async function pick(track: Track) {
    picking = false
    filter = ''
    await mixes.choose(track)
  }
</script>

<CollectionHeader
  {title}
  titleIcon="playlist"
  covers={pc.covers}
  icon="playlist"
  meta={loading ? '' : `${tracksText(items.length)}${items.length ? `, ${durationText(total)}` : ''}`}
  {context}
  disabled={!visible.length}
  onplay={() => play(0)}
  onshuffle={() => player.playShuffled(visible, context, title)}
  onqueue={() => player.addToQueue(visible, false)}
>
  {#snippet subtitle()}
    {t('Подборка Sonar')} · {mixes.about(id)}
  {/snippet}
  {#snippet actions()}
    {#if id === 'like'}
      <span class="anchor">
        <button class="tool" class:on={picking} data-picker-toggle aria-expanded={picking} onclick={() => (picking = !picking)}>
          <Icon name="music" size={16} /> {mixes.chosenSeed ? t('Сменить трек') : t('Выбрать трек')}
        </button>
        {#if picking}
          <TrackPicker current={mixes.seed?.ref ?? null} onpick={pick} onclose={() => (picking = false)} />
        {/if}
      </span>
    {/if}
    {#if !saved && failedKey === saveKey}
      <button class="tool" onclick={() => retryState++}><Icon name="refresh" size={16} /> {t('Повторить')}</button>
    {:else}
    <button class="tool" disabled={saving || !items.length || !saved} onclick={save}>
      <Icon name={saved?.playlist ? "check" : "addCircle"} size={16} /> {t(saved?.playlist ? 'Убрать из моих плейлистов' : 'В мои плейлисты')}
    </button>
    {/if}
  {/snippet}
  {#snippet tools()}
    <label class="find">
      <Icon name="search" size={15} />
      <input placeholder={t('Найти')} bind:value={filter} spellcheck="false" />
    </label>
  {/snippet}
</CollectionHeader>

<ScrollStick target={tracksEl} />
<div data-library-rows class="tracks" bind:this={tracksEl}>
  {#if loading}
    <div class="skeleton">{#each { length: 8 } as _, i (i)}<div class="sk"></div>{/each}</div>
  {:else if !items.length}
    {#if id === 'like' && !mixes.seed}
      <EmptyState icon="music" title={t('Выбери трек')} text={t('Нажми «Выбрать трек» — соберу похожее на него.')} />
    {:else if id === 'fresh'}
      <EmptyState icon="music" title={t('Пока никого не нашлось')} text={t('Свежих артистов ищу по счётчику прослушиваний SoundCloud. Слушай и лайкай больше — подборка обновится завтра.')} />
    {:else}
      <EmptyState icon="music" title={t('Подборка пока пустая')} text={t('Слушай и лайкай дальше — здесь соберутся треки под твой вкус.')} />
    {/if}
  {:else if !visible.length}
    <EmptyState icon="search" title={t('Ничего не нашлось')} text={t('В «{title}» нет «{query}».', { title, query: filter.trim() })} />
  {:else}
    <div class="list track-table">
      {#each visible as x, i (x.ref)}
        <TrackRow track={x} note={mixes.why(id, x.ref)} onplay={() => play(i)} />
      {/each}
    </div>
  {/if}
</div>

<style>
  .anchor {
    position: relative;
    display: inline-flex;
  }
  .tool.on {
    color: var(--text);
  }
  .find {
    display: flex;
    align-items: center;
    gap: 8px;
    width: 200px;
    height: 34px;
    padding: 0 12px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    color: var(--text-3);
  }
  .find:focus-within {
    border-color: var(--border-strong);
  }
  .find input {
    flex: 1;
    min-width: 0;
    background: none;
    border: 0;
    outline: none;
    user-select: text;
  }
  .tracks {
    flex: 1;
    min-height: 0;
    margin: 4px 0 0;
    padding: 0 0 24px;
    overflow-y: auto;
    scrollbar-width: none;
  }
  .tracks::-webkit-scrollbar {
    display: none;
  }
  .list {
    display: flex;
    flex-direction: column;
  }
  .skeleton {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .sk {
    height: 56px;
    border-radius: var(--radius-m);
    background: linear-gradient(90deg, var(--plate), var(--hover), var(--plate));
    background-size: 200% 100%;
    animation: shimmer 1.2s linear infinite;
  }
  @keyframes shimmer {
    to {
      background-position: -200% 0;
    }
  }
</style>
