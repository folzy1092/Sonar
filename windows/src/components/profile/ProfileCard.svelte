<script lang="ts">
  // Превью профиля «как увидят другие» (Аккаунт → Профиль, SETTINGS_NEXT «Профиль»): фон, баннер, аватар
  // с точкой «в сети» и кольцом цвета профиля, ник в своём шрифте и эффекте, @username, статус, о себе,
  // ссылки и витрина. Четыре раскладки шапки (`layout`) переключаются плавно. Только рисует — данные
  // приходят готовыми (lib/profile-look.ts). Значки (решение владельца 2026-12-06): у большого имени — подписка
  // Sonar Deep (`deep`: тариф или «Deep»), справа от строки @ника — «Dev» разработчика (`subscriptionOf`).
  import Icon from '../Icon.svelte'
  import Nick from './Nick.svelte'
  import DevBadge from './DevBadge.svelte'
  import { subscriptionOf } from '../../lib/subscription'
  import { t } from '../../lib/i18n.svelte'
  import { linkLabel, type NickEffect, type ProfileLayout, type ProfileLink, type ShowcaseItem } from '../../lib/profile-look'
  import { offline } from '../../lib/offline.svelte'

  interface Props {
    name: string
    username: string
    avatar: string | null
    banner: string
    background: string
    color: string | null
    status: string
    bio: string
    links: readonly ProfileLink[]
    layout: ProfileLayout
    nickFont: string
    nickEffect: NickEffect
    /** Второй цвет переливающегося ника (hex); null — по умолчанию. */
    nickColor2?: string | null
    showcase: readonly ShowcaseItem[]
    /** Надпись значка подписки у имени («Fleet», «Deep»); null — значка нет (`lib/profile-badges.ts`). */
    deep?: string | null
  }
  let p: Props = $props()

  const LINK_ICON = { telegram: 'telegram', discord: 'discord', site: 'world' } as const
  const KIND_ICON = { playlist: 'playlist', album: 'disc', artist: 'user', track: 'music' } as const
  const dev = $derived(subscriptionOf({ username: p.username }).tier === 'dev')
  const initial = $derived((p.name.trim() || p.username || '?').slice(0, 1).toUpperCase())
</script>

<article class="card lay-{p.layout}" style:--pc={p.color ?? 'var(--accent)'}>
  {#if p.background}<div class="bg" style:background-image="url({offline.src(p.background)})"></div>{/if}
  <div class="banner" class:empty={!p.banner}>
    {#if p.banner}<img src={offline.src(p.banner)} alt="" draggable="false" />{/if}
  </div>
  <header class="head">
    <span class="ava">
      {#if p.avatar}<img src={offline.src(p.avatar)} alt="" draggable="false" />{:else}<b>{initial}</b>{/if}
      <i class="online" title={t('В сети')}></i>
    </span>
    <div class="who">
      <span class="nick-line">
        <Nick text={p.name.trim() || t('Без имени')} font={p.nickFont} effect={p.nickEffect} color={p.color} color2={p.nickColor2 ?? null} fit size={p.layout === 'big_name' ? 34 : p.layout === 'center' ? 28 : 22} />
        {#if p.deep}<DevBadge label={p.deep} hint={t('Подписка Sonar Deep')} color={p.color} size={p.layout === 'big_name' ? 12 : 10.5} />{/if}
      </span>
      <span class="handle-line">
        <small>{p.username ? `@${p.username}` : t('без @username')}</small>
        {#if dev}<DevBadge color={p.color} size={9} />{/if}
      </span>
    </div>
  </header>
  {#if p.status.trim()}<p class="status">{p.status}</p>{/if}
  {#if p.bio.trim()}<p class="bio">{p.bio}</p>{/if}
  {#if p.links.length}
    <div class="links">
      {#each p.links as l (l.url)}<span class="chip"><Icon name={LINK_ICON[l.kind]} size={14} />{linkLabel(l)}</span>{/each}
    </div>
  {/if}
  {#if p.showcase.length}
    <div class="show" style:--n={Math.min(p.showcase.length, 6)}>
      {#each p.showcase as s (s.kind + s.ref)}
        <span class="tile" title={s.subtitle ? `${s.title} — ${s.subtitle}` : s.title}>
          <span class="art" class:round={s.kind === 'artist'}>
            {#if s.cover_url}<img src={offline.src(s.cover_url)} alt="" loading="lazy" draggable="false" />{:else}<Icon name={KIND_ICON[s.kind]} size={18} />{/if}
          </span>
          <b>{s.title}</b>
        </span>
      {/each}
    </div>
  {/if}
</article>

<style>
  .card {
    position: relative;
    overflow: hidden;
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding: 0 16px 16px;
    border-radius: var(--radius-l, 16px);
    background: var(--surface-1);
    border: 1px solid var(--border);
    isolation: isolate;
  }
  .bg {
    position: absolute;
    inset: 0;
    z-index: -1;
    background: center / cover no-repeat;
    opacity: 0.32;
    filter: blur(2px);
    transform: scale(1.04);
    animation: fade var(--normal) var(--ease);
  }
  .banner {
    height: 104px;
    margin: 0 -16px;
    overflow: hidden;
    background: linear-gradient(135deg, color-mix(in srgb, var(--pc) 70%, #000), color-mix(in srgb, var(--pc) 25%, var(--surface-3)));
    transition:
      height var(--normal) var(--ease),
      background var(--normal) var(--ease);
  }
  .banner img {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
    animation: fade var(--normal) var(--ease);
  }
  .head {
    display: flex;
    align-items: flex-end;
    gap: 12px;
    margin-top: -34px;
    min-width: 0;
    transition: margin var(--normal) var(--ease);
  }
  .ava {
    position: relative;
    flex-shrink: 0;
    display: grid;
    place-items: center;
    width: 76px;
    height: 76px;
    border-radius: 50%;
    background: var(--surface-3);
    box-shadow:
      0 0 0 3px var(--surface-1),
      0 0 0 5px var(--pc);
    transition:
      width var(--normal) var(--ease),
      height var(--normal) var(--ease),
      box-shadow var(--normal) var(--ease);
  }
  .ava img {
    width: 100%;
    height: 100%;
    border-radius: 50%;
    object-fit: cover;
  }
  .ava b {
    font-size: calc(26px * var(--fs, 1));
    color: var(--text-2);
  }
  .online {
    position: absolute;
    right: 2px;
    bottom: 2px;
    width: 14px;
    height: 14px;
    border-radius: 50%;
    background: #2ecc71;
    border: 3px solid var(--surface-1);
  }
  .who {
    display: flex;
    flex-direction: column;
    min-width: 0;
    padding-bottom: 4px;
  }
  .nick-line {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
    max-width: 100%;
  }
  .handle-line {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
    max-width: 100%;
  }
  .who small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .status {
    align-self: flex-start;
    max-width: 100%;
    margin: 2px 0 0;
    padding: 5px 10px;
    border-radius: 10px;
    background: var(--surface-3);
    font-size: calc(12px * var(--fs, 1));
    overflow-wrap: anywhere;
  }
  .bio {
    margin: 0;
    font-size: calc(13px * var(--fs, 1));
    line-height: 1.45;
    color: var(--text-2);
    white-space: pre-line;
    overflow-wrap: anywhere;
  }
  .links {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    max-width: 100%;
    height: 28px;
    padding: 0 10px;
    border-radius: 999px;
    background: color-mix(in srgb, var(--pc) 16%, var(--surface-3));
    font-size: calc(12px * var(--fs, 1));
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  /* Витрина: колонок ровно столько, сколько вещей (до 6), плитка до 170 px — две вещи не жмутся в углу
     узкими колонками из шести (владелец 2026-11-22: «много незаполненного места») */
  .show {
    display: grid;
    grid-template-columns: repeat(var(--n, 1), minmax(0, 170px));
    justify-content: start;
    gap: 12px;
    margin-top: 6px;
  }
  .tile {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
    animation: fade var(--normal) var(--ease);
  }
  .art {
    display: grid;
    place-items: center;
    aspect-ratio: 1;
    border-radius: 8px;
    overflow: hidden;
    background: var(--surface-3);
    color: var(--text-3);
  }
  .art.round {
    border-radius: 50%;
  }
  .art img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .tile b {
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  /* Большой ник: аватар маленький, ник крупно */
  .lay-big_name .banner {
    height: 76px;
  }
  .lay-big_name .head {
    align-items: center;
    margin-top: 10px;
  }
  .lay-big_name .ava {
    width: 44px;
    height: 44px;
  }
  .lay-big_name .ava b {
    font-size: calc(16px * var(--fs, 1));
  }
  .lay-big_name .online {
    width: 11px;
    height: 11px;
    border-width: 2px;
    right: 0;
    bottom: 0;
  }
  /* Баннер-обложка: высокий баннер, шапка поверх его низа */
  .lay-banner .banner {
    height: 168px;
    mask-image: linear-gradient(#000 55%, transparent);
  }
  .lay-banner .head {
    margin-top: -70px;
  }
  /* По центру: баннер выше, аватар и ник крупнее, ссылки и витрина — по центру */
  .lay-center .banner {
    height: 132px;
  }
  .lay-center .head {
    flex-direction: column;
    align-items: center;
    text-align: center;
    gap: 8px;
    margin-top: -52px;
  }
  .lay-center .ava {
    width: 104px;
    height: 104px;
  }
  .lay-center .ava b {
    font-size: calc(36px * var(--fs, 1));
  }
  .lay-center .show {
    justify-content: center;
    margin-top: 10px;
  }
  .lay-center .who small {
    font-size: calc(13px * var(--fs, 1));
  }
  .lay-center .who {
    align-items: center;
  }
  .lay-center .status {
    align-self: center;
  }
  .lay-center .bio {
    text-align: center;
  }
  .lay-center .links {
    justify-content: center;
  }
  @keyframes fade {
    from {
      opacity: 0;
    }
  }
</style>
