<script lang="ts">
  import { tick, untrack } from 'svelte'
  import { fade } from 'svelte/transition'
  import IconButton from '../components/IconButton.svelte'
  import { api } from '../lib/api'
  import { confirm } from '../lib/confirm.svelte'
  import { focusLayer } from '../lib/focus-layer'
  import { t } from '../lib/i18n.svelte'
  import { pop } from '../lib/motion'
  import { offline } from '../lib/offline.svelte'
  import { removedTracks } from '../lib/removed-tracks.svelte'
  import { formatTime, player } from '../player/player.svelte'
  import { ListeningSession } from '../player/blend/listen.svelte'
  import { KIND_TEXT } from '../player/blend/view'
  import { pairTracks, validPair, type PlayedPair } from '../player/blend/set-map.svelte'

  const map = player.setMap
  const listen = new ListeningSession()
  let saved = $state(false)
  let current = $state.raw<PlayedPair>()
  let cached = $state.raw<Map<string,boolean>>(new Map())
  let error = $state('')
  let limit = $state(25)
  let epoch = 0
  let rows = $state<HTMLOListElement>()
  const archived = $derived(new Set(map.saved.map(row => row.id)))
  const source = $derived(saved ? map.saved : map.played)
  const visible = $derived(source.slice(0,limit))
  const hint = $derived(player.playing || player.loading ? t('Поставь музыку на паузу, чтобы повторить переход.')
    : !player.setPreviewBus ? t('Сравнение сейчас недоступно.') : '')

  $effect(() => player.syncSetMap())

  // Проверяем лишь местную копию видимых треков. Запрос потока и запуск дек здесь не нужны.
  $effect(() => {
    if (!map.open || !player.setOwner || hint) return
    const refs = new Set(visible.flatMap(row => row.tracks.map(t => t.ref)).filter(ref => !ref.startsWith('local:')))
    cached = new Map()
    let live = true
    void Promise.all([...refs].map(async ref => {
      const file = await api.blendPreviewSource(ref).catch(() => null)
      return [ref, !!file && !file.temp] as const
    })).then(results => { if (live) cached = new Map(results) })
    return () => { live = false }
  })
  $effect(() => {
    if (!map.open || !player.setOwner) {
      saved = !map.played.length
      limit = 25
      error = ''
      untrack(stop)
    }
  })
  $effect(() => {
    if (current && listen.index === -1 && !listen.failed) current = undefined
    if (current && (hint || !player.canRepeatPair(pairTracks(current)))) untrack(stop)
  })

  function stop() {
    epoch++
    listen.stop()
    current = undefined
  }

  function close() {
    stop()
    map.open = false
  }

  function show(archive: boolean) {
    stop()
    saved = archive
    limit = 25
    error = ''
    rows?.scrollTo({top:0})
  }

  async function save(row: PlayedPair) {
    stop()
    if (archived.has(row.id) && !await confirm.ask({title:t('Убрать из сохранённых пар?'),
        yes:t('Удалить'), no:t('Отмена'), danger:true})) return
    if (!map.open || !player.setOwner) return
    if (!map.toggle(row)) error = t('Не удалось сохранить изменения на этом устройстве')
    else {
      error = ''
      if (saved && !map.saved.length) {
        if (!map.played.length) return close()
        show(false)
      }
      if (saved) void tick().then(() => rows?.focus())
    }
  }

  async function replay(row: PlayedPair) {
    const cancel = current === row && !listen.failed
    stop()
    error = ''
    if (cancel || hint || !validPair(row)) return
    const generation = epoch
    const tracks = pairTracks(row)
    const active = () => generation === epoch && map.open && !!player.setOwner && source.includes(row)
    const ok = await player.checkPair(tracks)
    if (!active()) return
    if (!ok) {
      error = t('Объект больше недоступен')
      return
    }
    current = row
    await listen.select(0,[row.choice],{ from:tracks[0], to:tracks[1], current:active })
    if (active() && listen.failed) error = t('Для повтора нужны два доступных файла до 10 минут каждый.')
  }
</script>

{#if map.open && player.setOwner && (map.played.length || map.saved.length)}
  <div class="back" transition:fade={{duration:160}} onclick={close} role="presentation"></div>
  <div class="wrap" role="presentation">
    <div class="sheet" role="dialog" aria-modal="true" aria-labelledby="pairs-title"
      use:focusLayer={{kind:'sheet',back:close,first:'header button'}} in:pop={{y:12,scale:.97,duration:220}}>
      <header>
        <h2 id="pairs-title">{t('Переходы сета')}</h2>
        <IconButton icon="x" label={t('Закрыть')} onclick={close} />
      </header>
      {#if map.saved.length && map.played.length}
        <div class="choice">
          <button class="press" aria-pressed={!saved} onclick={() => show(false)}>{t('Сыгранные пары')} · {map.played.length}</button>
          <button class="press" aria-pressed={saved} onclick={() => show(true)}>{t('Сохранённые пары')} · {map.saved.length}</button>
        </div>
      {/if}
      <p role="status">{error || hint || t('12 с до перехода и 15 с после. Без коррекции высоты тона.')}</p>
      <!-- svelte-ignore a11y_no_noninteractive_tabindex (прокрутка списка с клавиатуры) -->
      <ol bind:this={rows} tabindex="0" aria-label={saved ? t('Сохранённые пары') : t('Сыгранные пары')}>
        {#each visible as row, i (row.id)}
          {@const p = row.choice.plan}
          {@const playing = current === row && listen.index === 0}
          {@const stored = archived.has(row.id)}
          {@const pending = !hint && row.tracks.some(t => !t.ref.startsWith('local:') && !cached.has(t.ref))}
          {@const blocked = !validPair(row) || row.tracks.some(track => !track.available || track.duration_ms > 600000 ||
            !offline.allows(track) || cached.get(track.ref) === false || removedTracks.refs.has(track.ref))}
          <li>
            <div class="pair">
              <strong>{i+1} · {t(KIND_TEXT[p.kind].name)}</strong>
              {#each row.tracks as song, side}
                <div class="line">
                  <span>{formatTime(side === 0 ? p.outMs : p.inMs)}</span>
                  <span>{song.title} · {song.artist}</span>
                </div>
              {/each}
              {#if blocked}<small>{t('Для повтора нужны два доступных файла до 10 минут каждый.')}</small>{/if}
            </div>
            <IconButton icon={playing ? 'pause' : 'play'} label={playing ? t('Остановить') : t('Повторить переход')}
              disabled={!playing && (!!hint || pending || blocked)} onclick={() => void replay(row)} />
            <IconButton icon="bookmark" toggle active={stored}
              label={stored ? t('Убрать из сохранённых пар?') : t('Сохранить пару')} onclick={() => void save(row)} />
          </li>
        {/each}
        {#if visible.length < source.length}
          <li><button class="press" onclick={() => limit += 25}>{t('Показать ещё')}</button></li>
        {/if}
      </ol>
    </div>
  </div>
{/if}

<style>
  .back { position:fixed; inset:0; z-index:70; background:rgba(0,0,0,.45); backdrop-filter:blur(14px) saturate(1.1); }
  .wrap { position:fixed; inset:0; z-index:71; display:grid; place-items:center; pointer-events:none; }
  .sheet {
    pointer-events:auto; display:flex; flex-direction:column; gap:var(--sp-3);
    width:min(600px, calc(100vw - 32px)); max-height:calc(100vh - 40px);
    padding:var(--sp-5); border-radius:var(--radius-l); background:var(--surface-2);
    border:1px solid var(--border-strong); box-shadow:0 24px 60px rgba(0,0,0,.55);
  }
  header, li, .choice {display:flex; align-items:center; gap:var(--sp-2);}
  h2 {flex:1; margin:0; font-size:calc(var(--fs-sub) * var(--fs,1));}
  .choice {flex-wrap:wrap;}
  .press {padding:var(--sp-2) var(--sp-3); border-radius:var(--radius-m); background:var(--plate);}
  .press[aria-pressed=true] {background:var(--accent); color:var(--accent-ink);}
  ol {padding:0 var(--sp-1) 0 0; margin:0; overflow-y:auto; min-height:0;}
  p, small, .line {margin:0; color:var(--text-2);}
  li {padding-block:var(--sp-3);}
  li + li {border-top:1px solid var(--card-line);}
  .pair {flex:1; min-width:0; overflow-wrap:anywhere;}
  .line {display:grid; grid-template-columns:auto 1fr; gap:var(--sp-3); margin-top:var(--sp-1);}
  .line span:first-child {font-variant-numeric:tabular-nums;}
</style>
