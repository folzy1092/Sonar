<script lang="ts">
  // Плеер → Вкус (docs/TASTE_AUTO.md): оттенки из того, что ты слушал за 90 дней, с уровнем «Чаще · Средне · Реже · Нет»
  // на оттенок и на каждого артиста в нём, подсказки «Может, чаще?», выставленное руками вне оттенков и треки с 👎.
  // Уровни пишутся в `wave.artist_prefs` — Sonar Mix (Rust `wave.rs`) и Главная берут их как раньше.
  import Icon from '../../components/Icon.svelte'
  import Cover from '../../components/Cover.svelte'
  import Group from '../../components/settings/Group.svelte'
  import ArtistTasteSeg from '../../components/ArtistTasteSeg.svelte'
  import ShadeSeg from '../../components/ShadeSeg.svelte'
  import { cascade } from '../../lib/cascade'
  import { t, tn } from '../../lib/i18n.svelte'
  import { api, type Track } from '../../lib/api'
  import { artistTaste } from '../../lib/artist-prefs.svelte'
  import { prefList } from '../../lib/artist-prefs-core'
  import { shadeLevel, type Shade, type ShadeLevel, type TasteHint } from '../../lib/taste-shades'
  import { tasteAuto } from '../../lib/taste-auto.svelte'
  import { wave } from '../../player/my-wave.svelte'
  import { firstArtists } from '../../lib/first-artists.svelte'
  import { toast } from '../../lib/toast.svelte'
  import { offline } from '../../lib/offline.svelte'

  $effect(() => {
    if (!offline.on) void firstArtists.refresh()
  })

  $effect(() => {
    void tasteAuto.load()
  })

  const view = $derived(tasteAuto.view)
  /** Раскрытый оттенок (тап по названию) — один за раз. */
  let open = $state<string | null>(null)

  /** «Вручную»: выставленное руками и не попавшее в оттенки. */
  let query = $state('')
  const inShades = $derived(new Set(view.shades.flatMap((s) => s.keys)))
  const manualAll = $derived(prefList(artistTaste.prefs).filter((p) => !inShades.has(p.key)))
  const manual = $derived(prefList(artistTaste.prefs, query).filter((p) => !inShades.has(p.key)))

  function title(s: Shade): string {
    const names = s.names.join(', ')
    return s.more ? t('{names} и ещё {n}', { names, n: s.more }) : names
  }

  function hintText(h: TasteHint): string {
    if (h.kind === 'listening') return t('Слушаешь {artist}. Включать чаще?', { artist: h.name })
    if (h.kind === 'around') return t('Из окружения {artist}: {name}', { artist: h.from ?? '', name: h.name })
    return t('{artist} часто пропускаешь. Включать реже?', { artist: h.name })
  }

  function artistLevel(key: string): ShadeLevel {
    return shadeLevel([key], artistTaste.prefs) ?? 'mid'
  }


  /** Треки с 👎: из кэша метаданных; снятые пропадают из списка сразу (`wave.disliked`). */
  let loaded = $state<Track[] | null>(null)
  const disliked = $derived((loaded ?? []).filter((tr) => wave.isDisliked(tr.ref)))

  $effect(() => {
    void api
      .dislikedRefs()
      .then((refs) => (refs.length ? api.cachedTracks(refs) : []))
      .then((list) => (loaded = list))
      .catch(() => (loaded = []))
  })
</script>

<Group title={t('Оттенки')} hint={t('Из того, что ты слушал за 90 дней. «Чаще» и «Реже» двигают артистов в Sonar Mix, «Нет» убирает их')}>
  {#if tasteAuto.loaded === null}
    <div class="sk-list" aria-busy="true" aria-label={t('Загружаю…')}>
      {#each { length: 3 } as _, i (i)}<div class="sk skel"></div>{/each}
    </div>
  {:else if tasteAuto.loaded === false}
    <p class="none">{t('Не получилось посчитать оттенки. Открой экран ещё раз')}</p>
  {:else if tasteAuto.empty}
    <div class="empty">
      <p>{t('Послушай немного, тут появятся твои оттенки')}</p>
      <button class="pill" onclick={() => wave.start()}><Icon name="bolt" size={15} />Sonar Mix</button>
    </div>
  {:else}
    {#if tasteAuto.hints.length}
      <div class="hints" use:cascade>
        <p class="hints-title">{t('Может, чаще?')}</p>
        {#each tasteAuto.hints as h (h.id)}
          <div class="hint">
            <span class="hint-text">{hintText(h)}</span>
            <button class="pill" onclick={() => tasteAuto.answer(h)}>{h.level === 'more' ? t('вкус::Чаще') : t('вкус::Реже')}</button>
            <button class="x" title={t('Скрыть')} aria-label={t('Скрыть')} onclick={() => tasteAuto.dismiss(h)}><Icon name="x" size={15} /></button>
          </div>
        {/each}
      </div>
    {/if}
    <ul class="shades" use:cascade>
      {#each view.shades as s (s.id)}
        <li class="shade">
          <div class="collage" class:one={s.covers.length < 4}>
            {#if s.covers.length >= 4}
              {#each s.covers as c (c)}<Cover url={c} size={48} radius="0" />{/each}
            {:else}
              <Cover url={s.covers[0] ?? null} size={96} radius="0" />
            {/if}
          </div>
          <div class="body">
            <div class="head">
              <span class="share">{s.share}%</span>
              <button class="names" aria-expanded={open === s.id} onclick={() => (open = open === s.id ? null : s.id)}>
                <span>{title(s)}</span>
                <span class="chev" class:up={open === s.id}><Icon name="chevronDown" size={14} /></span>
              </button>
            </div>
            <ShadeSeg value={s.level} label={t('Оттенок в Sonar Mix')} onpick={(l) => tasteAuto.setShade(s, l)} />
          </div>
          {#if open === s.id}
            <ul class="members" use:cascade>
              {#each tasteAuto.members(s) as a (a.key)}
                <li class="set-row">
                  <span class="set-text"><b>{a.name}</b><small>{a.plays} {tn(a.plays, ['прослушивание', 'прослушивания', 'прослушиваний'])}</small></span>
                  <div class="set-ctl"><ShadeSeg value={artistLevel(a.key)} label={t('Артист в Sonar Mix')} onpick={(l) => tasteAuto.setArtist(a.name, l)} /></div>
                </li>
              {/each}
            </ul>
          {/if}
        </li>
      {/each}
    </ul>
    {#if view.rest}
      <p class="rest">{t('Остальное')} · {view.rest.share}% · {view.rest.count} {tn(view.rest.count, ['артист', 'артиста', 'артистов'])}</p>
    {/if}
  {/if}
</Group>

{#if firstArtists.decision?.artists.length}
  <Group title={t('Для первых рекомендаций')}>
    <ul>
      {#each firstArtists.decision.artists as artist (artist.ref)}
        <li class="set-row">
          <span class="set-text"><b>{artist.name}</b></span>
          <button class="x" title={t('Убрать')} aria-label={t('Убрать')} disabled={firstArtists.saving || offline.on}
            onclick={async () => { if (!await firstArtists.remove(artist)) toast.show(t('Не удалось убрать исполнителя. Попробуй ещё раз.')) }}>
            <Icon name="x" size={15} />
          </button>
        </li>
      {/each}
    </ul>
  </Group>
{/if}

<Group title={t('Вручную')} hint={t('Кого ты отметил сам и кого нет в оттенках')}>
  {#if manualAll.length > 6}
    <label class="find">
      <Icon name="search" size={15} />
      <input placeholder={t('Найти артиста')} bind:value={query} spellcheck="false" />
    </label>
  {/if}
  {#if !manualAll.length}
    <p class="none">{t('Пусто. Отметить артиста можно в меню трека или на его странице.')}</p>
  {:else if !manual.length}
    <p class="none">{t('Никого не нашлось')}</p>
  {:else}
    <ul use:cascade={query}>
      {#each manual as a (a.key)}
        <li class="set-row">
          <span class="set-text"><b>{a.name}</b></span>
          <div class="set-ctl">
            <ArtistTasteSeg name={a.name} quiet />
            <button class="x" title={t('Убрать')} aria-label={t('Убрать')} onclick={() => artistTaste.set(a.name, null, true)}>
              <Icon name="x" size={15} />
            </button>
          </div>
        </li>
      {/each}
    </ul>
  {/if}
</Group>

<Group title={t('Не нравится')} hint={t('Треки с 👎 не попадают в Sonar Mix и похожие')}>
  {#if loaded === null}
    <div class="sk-list" aria-busy="true" aria-label={t('Загружаю…')}>
      {#each { length: 3 } as _, i (i)}<div class="sk skel small"></div>{/each}
    </div>
  {:else if !disliked.length}
    <p class="none">{t('Таких треков нет')}</p>
  {:else}
    <p class="count">{disliked.length} {tn(disliked.length, ['трек', 'трека', 'треков'])}</p>
    <ul use:cascade>
      {#each disliked as tr (tr.ref)}
        <li class="track">
          <Cover url={tr.cover_url} size={36} source={tr.ref} />
          <span class="meta"><b>{tr.title}</b><small>{tr.artist}</small></span>
          <button class="back" onclick={() => wave.dislike(tr)}>{t('Вернуть')}</button>
        </li>
      {/each}
    </ul>
  {/if}
</Group>

<style>
  ul {
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .set-ctl {
    align-items: center;
    gap: var(--sp-2);
    justify-content: flex-end;
  }
  .set-text small {
    display: block;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }

  /* ——— оттенки ——— */
  .shades {
    display: grid;
    gap: var(--sp-3);
    margin-top: var(--sp-2);
  }
  .shade {
    display: grid;
    grid-template-columns: 96px minmax(0, 1fr);
    gap: var(--sp-2) var(--sp-4);
    align-items: center;
  }
  .collage {
    width: 96px;
    height: 96px;
    display: grid;
    grid-template-columns: 1fr 1fr;
    border-radius: var(--radius-s);
    overflow: hidden;
    background: var(--plate);
  }
  .collage.one {
    grid-template-columns: 1fr;
  }
  .body {
    display: grid;
    gap: var(--sp-2);
    justify-items: start;
    min-width: 0;
  }
  .head {
    display: grid;
    gap: 2px;
    min-width: 0;
    max-width: 100%;
  }
  .share {
    font-size: calc(var(--fs-h2) * var(--fs, 1));
    font-weight: 700;
    line-height: 1.05;
    font-variant-numeric: tabular-nums;
  }
  .names {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    min-width: 0;
    max-width: 100%;
    color: var(--text-2);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    text-align: left;
    transition: color var(--fast) var(--ease);
  }
  .names span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .names:hover {
    color: var(--text);
  }
  .chev {
    display: inline-flex;
    transition: transform var(--fast) var(--ease);
  }
  .chev.up {
    transform: rotate(180deg);
  }
  .members {
    grid-column: 1 / -1;
    padding-left: calc(96px + var(--sp-4));
  }
  .rest {
    margin: var(--sp-3) 0 0;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }

  /* ——— подсказки ——— */
  .hints {
    display: grid;
    gap: var(--sp-2);
    margin: var(--sp-2) 0 var(--sp-4);
  }
  .hints-title {
    margin: 0;
    font-weight: 600;
  }
  .hint {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    padding: var(--sp-2) var(--sp-2) var(--sp-2) var(--sp-3);
    border-radius: var(--radius-s);
    background: var(--plate);
  }
  .hint-text {
    flex: 1;
    min-width: 0;
    color: var(--text-2);
  }
  .empty {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: var(--sp-3);
    margin: var(--sp-2) 0;
    color: var(--text-2);
  }
  .empty p {
    margin: 0;
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text);
    font-weight: 600;
    white-space: nowrap;
    transition: background var(--fast) var(--ease);
  }
  .pill:hover {
    background: var(--hover);
  }

  .find {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    height: 34px;
    margin: 6px 0 var(--sp-1);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text-3);
  }
  .find:focus-within {
    border-color: var(--accent);
  }
  .find input {
    flex: 1;
    min-width: 0;
    border: 0;
    outline: 0;
    background: none;
    color: var(--text);
    font: inherit;
  }
  .sk-list {
    display: grid;
    gap: var(--sp-3);
    margin-top: var(--sp-2);
  }
  .sk {
    height: 96px;
    border-radius: var(--radius-s);
  }
  .sk.small {
    height: 36px;
  }
  .none,
  .count {
    margin: var(--sp-2) 0;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .count {
    margin-bottom: 2px;
  }
  .x {
    display: grid;
    place-items: center;
    flex: none;
    width: 30px;
    height: 30px;
    border-radius: 999px;
    color: var(--text-3);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .x:hover {
    background: var(--hover);
    color: var(--text);
  }
  .track {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: 6px 0;
  }
  .meta {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .meta b,
  .meta small {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .meta small {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .back {
    height: 30px;
    padding: 0 14px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text-2);
    font-weight: 600;
    transition: background var(--fast) var(--ease);
  }
  .back:hover {
    background: var(--hover);
    color: var(--text);
  }
  @media (max-width: 640px) {
    .members {
      padding-left: 0;
    }
  }
</style>
