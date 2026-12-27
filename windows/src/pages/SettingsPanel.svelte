<script lang="ts">
  // Панель настроек: слева боковое меню (решение владельца 2026-11-18 — вместо вкладок и капсул): карточка
  // профиля, группы Аккаунт · Приложение · Интерфейс · Sonar (NAV), поиск внизу; справа заголовок и раздел. Вкладки окна
  // сбоку — панель выезжает с той же стороны, а окно уходит вглубь (App.svelte); сверху
  // или снизу — панель шторкой опускается (поднимается), окно стоит под вуалью (NEXT_PROMPT «Этап 0» п. 7).
  // Ширина — во всё окно с полями, содержимое в 1–2 колонки по ширине (п. 6).
  import { tick } from 'svelte'
  import '../components/settings/settings-row.css'
  import SettingsSearch from '../components/settings/SettingsSearch.svelte'
  import SearchResults from '../components/settings/SearchResults.svelte'
  import { SUB_LEADS, type CatalogEntry } from '../lib/settings-catalog'
  import { jumpToSetting } from '../lib/settings-jump'
  import { SHUTTER_MS, isShutter, openMode, placeTabs, springEasing, type Box } from '../lib/settings-open'
  import { settings } from '../lib/settings.svelte'
  import Icon from '../components/Icon.svelte'
  import Services from './settings/Services.svelte'
  import Stats from './settings/Stats.svelte'
  import Audio from './settings/Audio.svelte'
  import Look from './settings/Look.svelte'
  import Style from './settings/Style.svelte'
  import Profile from './settings/Profile.svelte'
  import Login from './settings/Login.svelte'
  import Privacy from './settings/Privacy.svelte'
  import Notifications from './settings/Notifications.svelte'
  import Subscription from './settings/Subscription.svelte'
  import PlayerView from './settings/PlayerView.svelte'
  import Integrations from './settings/Integrations.svelte'
  import General from './settings/General.svelte'
  import Hotkeys from './settings/Hotkeys.svelte'
  import Remote from './settings/Remote.svelte'
  import Storage from './settings/Storage.svelte'
  import Update from './settings/Update.svelte'
  import History from './settings/History.svelte'
  import About from './settings/About.svelte'
  import Mini from './settings/Mini.svelte'
  import Overlay from './settings/Overlay.svelte'
  import Taste from './settings/Taste.svelte'
  import CommunityEq from './settings/CommunityEq.svelte'
  import CommunityHome from './settings/CommunityHome.svelte'
  import { NAV, navSub, settingsPanel, type SettingsTab } from './settings-section.svelte'
  import { profileInitial } from '../lib/public-profile'
  import { amDev } from '../lib/my-subscription.svelte'
  import DevBadge from '../components/profile/DevBadge.svelte'
  import { cleanUsername } from '../lib/avatar'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { updater } from '../lib/updater.svelte'
  import logoMark from '../assets/logo-mark.svg'

  /** Вышла новая версия — отметка у группы «Sonar» и номер у «Обновлений». */
  const hasUpdate = $derived(['available', 'downloading', 'ready'].includes(updater.phase))

  let scroller: HTMLDivElement | undefined = $state()
  const sub = $derived(settingsPanel.sub)
  /** Страницы из строк настроек — в широкой панели раскладываются в две колонки. */
  const COLUMN_SUBS = ['look', 'audio', 'view', 'mini']

  const name = $derived(settings.get('profile.name').trim())
  const username = $derived(cleanUsername(settings.get('profile.username')))
  const avatar = $derived(settings.get('profile.avatar'))
  const dev = $derived(amDev())
  const initial = $derived(profileInitial({ display_name: name, username: username || null }))

  function go(tab: SettingsTab, s: string) {
    ++jumpEpoch
    query = ''
    settingsPanel.show(tab, s)
  }

  let query = $state('')
  const searching = $derived(query.trim().length > 0)
  let pageTitle = $state<HTMLHeadingElement>()

  let panelEl = $state<HTMLElement>()
  let opener: HTMLElement | null = null
  let focusEpoch = 0
  let wasOpen = false

  $effect.pre(() => {
    const open = settingsPanel.open
    if (open === wasOpen) return
    wasOpen = open
    const epoch = ++focusEpoch
    const active = document.activeElement
    if (open) {
      // Read before the renderer makes .shell inert. An external dialog is
      // not a settings opener and should keep its own focus.
      opener = active instanceof HTMLElement && !!active.closest('.shell') ? active : null
      const external = active instanceof HTMLElement && active !== document.body && !opener
      void tick().then(() => {
        if (epoch !== focusEpoch || !settingsPanel.open || external) return
        const current = document.activeElement
        if (current instanceof HTMLElement && current !== document.body &&
            !current.closest('.shell') && !panelEl?.contains(current)) return
        if (!panelEl?.contains(current)) (pageTitle ?? panelEl)?.focus({ preventScroll: true })
      })
    } else {
      const restore = opener
      opener = null
      const hadPanelFocus = !active || active === document.body || panelEl?.contains(active) || !!active.closest('.veil')
      void tick().then(() => {
        if (epoch !== focusEpoch || settingsPanel.open || !hadPanelFocus) return
        const current = document.activeElement
        if (current && current !== document.body && !panelEl?.contains(current) && !current.closest('.veil')) return
        const target = restore?.isConnected && !restore.closest('[inert]') ? restore
          : document.querySelector<HTMLElement>('.shell [data-onboard-tip~="settings"]')
        target?.focus({ preventScroll: true })
      })
    }
  })

  $effect(() => {
    const jump = settingsPanel.eqJump
    if (!jump) return
    query = ''
    void tick().then(() => {
      if (settingsPanel.open && settingsPanel.sub === 'community-eq' && settingsPanel.eqJump === jump) pageTitle?.focus()
    })
  })

  $effect(() => {
    settingsPanel.tab
    settingsPanel.sub
    scroller?.scrollTo({ top: 0 })
  })

  // На вложенной странице фокус остаётся в текущем разделе, а не теряется после размонтирования плитки.
  $effect(() => {
    const current = sub
    if (!settingsPanel.open || (current !== 'community-home' && current !== 'community-eq')) return
    void tick().then(() => {
      if (settingsPanel.open && sub === current && !searching) pageTitle?.focus()
    })
  })

  let jumpEpoch = 0

  /** Пункт из поиска: открыть его раздел, дождаться страницы и докрутить до самой настройки. */
  async function pick(entry: CatalogEntry) {
    const epoch = ++jumpEpoch
    const panelEpoch = focusEpoch
    query = ''
    settingsPanel.show(entry.tab, entry.sub)
    const current = () => epoch === jumpEpoch && panelEpoch === focusEpoch && settingsPanel.open &&
      settingsPanel.tab === entry.tab && sub === entry.sub && !query.trim()
    await tick()
    if (!current()) return
    if (entry.key === 'appearance.cover_strength' || entry.key === 'appearance.tint') {
      scroller?.querySelector<HTMLButtonElement>('.theme-more[aria-expanded="false"]')?.click()
      await tick()
    }
    // Never enable a setting as a side effect of search. A hidden dependency
    // leads to its controlling option (e.g. opacity when glass is off).
    const title = entry.key === 'appearance.opacity' && !settings.get('appearance.glass') ? 'Прозрачность'
      : entry.key === 'appearance.cover_strength' && !settings.get('appearance.cover_theme') ? 'Под трек'
      : entry.title
    if (current() && scroller) await jumpToSetting(scroller, t(title), current)
  }

  // Единая шторка сверху вниз, отдельно от положения вкладок.
  const mode = $derived(openMode(settings.get('tabs.position'), settings.get('tabs.style')))
  const shutter = $derived(isShutter(mode))
  const easing = springEasing()
  /** Горизонтальные вкладки остаются видны за вуалью; клик по ним закрывает настройки. */
  let rail = $state<Box | null>(null)

  $effect(() => {
    settingsPanel.open
    void mode
    settings.get('tabs.position')
    settings.get('tabs.style')
    if (!shutter) return
    const el = document.querySelector<HTMLElement>('.shell .rail')
    if (!el) { rail = null; return }
    const measure = () => {
      const r = el.getBoundingClientRect()
      rail = { left: r.left, top: r.top, right: r.right, bottom: r.bottom }
    }
    const raf = requestAnimationFrame(measure)
    const observer = new ResizeObserver(measure)
    observer.observe(el)
    window.addEventListener('resize', measure)
    return () => {
      cancelAnimationFrame(raf)
      observer.disconnect()
      window.removeEventListener('resize', measure)
    }
  })

  const edgeTop = $derived(rail && placeTabs(settings.get('tabs.position'), settings.get('tabs.style')) === 'top' ? rail.bottom : 0)
  const edgeBottom = $derived(rail && mode === 'bottom' ? window.innerHeight - rail.top : 0)
</script>

{#if shutter}
  <!-- вуаль над окном: оно не двигается, только темнеет и чуть размывается; клик — закрыть -->
  <button
    class="veil"
    class:open={settingsPanel.open}
    tabindex="-1"
    aria-label={t('Закрыть настройки')}
    onclick={() => settingsPanel.close()}
  ></button>
{/if}

<aside
  bind:this={panelEl}
  tabindex="-1"
  class="panel"
  class:open={settingsPanel.open}
  class:shutter
  class:from-top={shutter}
  style:--edge-top="{edgeTop}px"
  style:--edge-bottom="{edgeBottom}px"
  style:--shutter-t="{SHUTTER_MS}ms"
  style:--shutter-ease={easing}
  inert={!settingsPanel.open}
  data-fx-skip={settingsPanel.open ? undefined : ''}
  data-fx-panel
  data-local-menu="settings"
  aria-label={t('Настройки')}
>
  <div class="layout">
  <nav class="side" aria-label={t('Разделы настроек')} data-tauri-drag-region>
    <button
      class="me press"
      class:on={!searching && settingsPanel.tab === 'account' && sub === 'profile'}
      onclick={() => go('account', 'profile')}
      aria-label={t('Профиль')}
      title={t('Профиль')}
    >
      <span class="ava">
        {#if avatar}<img src={offline.src(avatar)} alt="" />{:else}{initial}{/if}
      </span>
      <span class="who">
        <b>{name || t('Без имени')}</b>
        <span class="handle">
          <small>{username ? `@${username}` : t('Задать @username')}</small>
          {#if dev}<DevBadge size={9.5} />{/if}
        </span>
      </span>
    </button>

    <div class="groups">
      {#each NAV as g (g.title)}
        <div class="group">
          {#if g.title === 'Sonar'}
            <!-- сама программа: знак, установленная версия и отметка, если вышла новая -->
            <b class="gtitle app">
              <img src={offline.src(logoMark)} alt="" />
              <span>Sonar</span>
              <small>{updater.current}</small>
              {#if hasUpdate}<i class="fresh" title={t('Доступна версия {version}', { version: updater.version })}></i>{/if}
            </b>
          {:else}
            <b class="gtitle">{t(g.title)}</b>
          {/if}
          <div class="items">
            {#each g.items as it (it.tab + it.sub)}
              {@const info = navSub(it.tab, it.sub)}
              {#if info}
                <button
                  class="item"
                  class:on={!searching && settingsPanel.tab === it.tab && (sub === it.sub || (it.sub === 'community-home' && sub === 'community-eq'))}
                  class:off={info.soon || info.lock}
                  disabled={info.soon || info.lock}
                  aria-label={t(info.title)}
                  title={info.soon ? t('{label}: скоро', { label: t(info.title) }) : t(info.title)}
                  onclick={() => go(it.tab, it.sub)}
                >
                  <Icon name={info.icon} size={17} />
                  <span>{t(info.title)}</span>
                  {#if it.sub === 'update' && hasUpdate}<em class="new">{updater.version}</em>{/if}
                </button>
              {/if}
            {/each}
          </div>
        </div>
      {/each}
    </div>

  </nav>
  <div class="find-row">
    <SettingsSearch bind:query />
  </div>

  <div class="main">
  <div class="scroll" bind:this={scroller}>
    {#if searching}
      <SearchResults query={query.trim()} onpick={pick} />
    {:else}
      {#key `${settingsPanel.tab}:${sub}`}
        <div class="tab-in page">
          <h1 class="title" tabindex="-1" bind:this={pageTitle}>{t(navSub(settingsPanel.tab, sub)?.title ?? '')}</h1>
          {#if SUB_LEADS[sub]}<p class="lead">{t(SUB_LEADS[sub])}</p>{/if}
          <div class="body" class:cols={COLUMN_SUBS.includes(sub)}>
            {#if sub === 'stats'}
              <Stats />
            {:else if sub === 'profile'}
              <Profile />
            {:else if sub === 'login'}
              <Login />
            {:else if sub === 'privacy'}
              <Privacy />
            {:else if sub === 'plans'}
              <Subscription />
            {:else if sub === 'style'}
              <Style />
            {:else if sub === 'look'}
              <Look />
            {:else if sub === 'mini'}
              <Mini />
            {:else if sub === 'overlay'}
              <Overlay />
            {:else if sub === 'audio'}
              <Audio />
            {:else if sub === 'community-home'}
              <CommunityHome />
            {:else if sub === 'community-eq'}
              <CommunityEq />
            {:else if sub === 'taste'}
              <Taste />
            {:else if sub === 'view'}
              <PlayerView />
            {:else if sub === 'services'}
              <Services />
            {:else if sub === 'apps'}
              <Integrations />
            {:else if sub === 'general'}
              <General />
            {:else if sub === 'hotkeys'}
              <Hotkeys />
            {:else if sub === 'remote'}
              <Remote />
            {:else if sub === 'storage'}
              <Storage />
            {:else if sub === 'update'}
              <Update />
            {:else if sub === 'history'}
              <History />
            {:else if sub === 'notifications'}
              <Notifications />
            {:else if sub === 'about'}
              <About />
            {/if}
          </div>
        </div>
      {/key}
    {/if}
  </div>
  </div>
  </div>
</aside>

<style>
  .panel {
    position: fixed;
    inset: 0 auto 0 0;
    z-index: 30;
    display: flex;
    flex-direction: column;
    width: var(--settings-w);
    container-type: inline-size;
    /* непрозрачный фон: при включённой «Прозрачности» --surface-0 с альфой, и сквозь панель виден экран */
    background: var(--surface-0-solid);
    border-right: 1px solid var(--border);
    /* панель выезжает слева одновременно с уходом окна вглубь и так же уезжает */
    transform: translateX(-100%);
    transition: transform var(--settings-t) var(--settings-ease);
    will-change: transform;
  }
  .panel.open {
    transform: none;
  }
  /* Шторка во всю ширину: сверху вниз, пружиной ~350 мс. Основное окно за единой вуалью. */
  .panel.shutter {
    --shutter-r: var(--radius-xl);
    z-index: 40;
    inset: calc(var(--edge-top) + var(--gap)) var(--gap) calc(var(--edge-bottom) + var(--gap));
    width: auto;
    border: 1px solid var(--card-line);
    border-radius: var(--shutter-r);
    box-shadow: 0 24px 70px rgba(0, 0, 0, 0.5);
    clip-path: inset(0 round var(--shutter-r));
    transform: none;
    opacity: 1;
    transition:
      clip-path var(--shutter-t) var(--shutter-ease),
      transform var(--shutter-t) var(--shutter-ease),
      opacity calc(var(--shutter-t) * 0.6) var(--ease);
    will-change: clip-path, transform;
  }
  .panel.shutter:not(.open) {
    opacity: 0;
    pointer-events: none;
  }
  .panel.from-top:not(.open) {
    clip-path: inset(0 0 100% 0 round var(--shutter-r));
    transform: translateY(-16px);
  }
  /* «Меньше движения» — шторка только проявляется, без сдвига и раскрытия */
  @media (prefers-reduced-motion: reduce) {
    .panel.shutter:not(.open) {
      clip-path: inset(0 round var(--shutter-r));
      transform: none;
    }
    .veil {
      backdrop-filter: none;
    }
  }
  :global(:root.no-motion) .panel.shutter:not(.open) {
    clip-path: inset(0 round var(--shutter-r));
    transform: none;
  }
  :global(:root.no-motion) .veil {
    backdrop-filter: none;
  }
  .veil {
    position: fixed;
    inset: 0;
    z-index: 35;
    background: rgba(0, 0, 0, 0.45);
    backdrop-filter: blur(3px) saturate(0.9);
    opacity: 0;
    pointer-events: none;
    cursor: pointer;
    transition: opacity var(--shutter-t, 350ms) var(--ease);
  }
  .veil.open {
    opacity: 1;
    pointer-events: auto;
  }
  /* панель вкладок справа — настройки зеркально выезжают справа (App.svelte, :root.side-right) */
  :global(:root.side-right) .panel:not(.shutter) {
    inset: 0 0 0 auto;
    border-right: 0;
    border-left: 1px solid var(--border);
    transform: translateX(100%);
  }
  :global(:root.side-right) .panel.open:not(.shutter) {
    transform: none;
  }
  .layout {
    flex: 1;
    min-height: 0;
    display: grid;
    grid-template: "side main" minmax(0, 1fr) "find main" auto / 236px minmax(0, 1fr);
  }
  .side {
    grid-area: side;
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-height: 0;
    padding: 14px 10px 12px 14px;
    border-right: 1px solid var(--border);
  }
  /* без «колодцев» (PC_POLISH 2.2а): профиль и пункты лежат прямо на фоне, подложка — у выбранного и под мышью */
  .me {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 10px;
    border-radius: 14px;
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .me:hover {
    background: var(--hover);
  }
  .me.on {
    background: var(--press);
  }
  .ava {
    display: grid;
    place-items: center;
    flex: none;
    width: 40px;
    height: 40px;
    overflow: hidden;
    border-radius: 50%;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 800;
  }
  .ava img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .who {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .who b,
  .who small {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .who small {
    color: var(--text-3);
  }
  .handle {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
  }
  .groups {
    --fade: 24px;
    flex: 1;
    min-height: 0;
    display: flex;
    flex-direction: column;
    gap: 14px;
    overflow-y: auto;
    scrollbar-width: none;
  }
  .gtitle {
    display: block;
    margin: 0 4px 6px;
    font-size: calc(14px * var(--fs, 1));
  }
  .gtitle.app {
    display: flex;
    align-items: center;
    gap: 7px;
  }
  .gtitle.app img {
    width: 16px;
    height: 16px;
  }
  .gtitle.app small {
    font-size: calc(11.5px * var(--fs, 1));
    font-weight: 500;
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .gtitle.app .fresh {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--accent);
    animation: fresh-in var(--normal) var(--ease) both;
  }
  .item .new {
    margin-left: auto;
    padding: 1px 7px;
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: calc(10.5px * var(--fs, 1));
    font-style: normal;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    animation: fresh-in var(--normal) var(--ease) both;
  }
  @keyframes fresh-in {
    from {
      opacity: 0;
      transform: scale(0.6);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .gtitle.app .fresh,
    .item .new {
      animation-name: none;
    }
  }
  .items {
    display: flex;
    flex-direction: column;
  }
  .item {
    display: flex;
    align-items: center;
    gap: 10px;
    height: 36px;
    padding: 0 10px;
    border-radius: 10px;
    color: var(--text-2);
    font-size: calc(13.5px * var(--fs, 1));
    text-align: left;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .item span {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .item:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .item.on,
  .item.on:hover:not(:disabled) {
    background: var(--press);
    color: var(--text);
    font-weight: 700;
  }
  .item.off {
    opacity: 0.45;
    cursor: default;
  }
  .find-row {
    grid-area: find;
    min-width: 0;
    padding: 0 10px 12px 14px;
    border-right: 1px solid var(--border);
    display: flex;
  }
  .find-row :global(.find) {
    flex: 1;
    max-width: none;
  }
  .main {
    grid-area: main;
    display: flex;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
  }
  .title {
    margin: 0 0 12px;
    font-size: calc(var(--fs-h1) * var(--fs, 1));
    font-weight: 800;
    letter-spacing: -0.02em;
  }
  /* Заголовок вложенной страницы получает фокус программно для читателя экрана, но не является контролом. */
  /* The heading is a programmatic focus target, not an interactive control. */
  .title[tabindex="-1"]:focus { outline: none; }
  /* узкая панель — меню одними значками */
  @container (max-width: 640px) {
    .layout {
      grid-template: "side find" auto "side main" minmax(0, 1fr) / 64px minmax(0, 1fr);
    }
    .find-row {
      padding: 8px 16px 0;
      border-right: 0;
    }
    .who,
    .item span,
    .gtitle {
      display: none;
    }
    .me,
    .item {
      justify-content: center;
      padding: 8px 0;
    }
  }
  .scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    /* поля растут с шириной окна; колонки считаются от ширины самой панели (container), а не окна */
    padding: 16px clamp(16px, 3vw, 48px) 32px;
    container-type: inline-size;
  }
  .page {
    max-width: 1240px;
    margin: 0 auto;
  }
  .lead {
    margin: 0 0 10px;
    color: var(--text-3);
    font-size: calc(13px * var(--fs, 1));
  }
  /* две колонки в широкой панели; блок целиком в одной колонке, «Ещё настройки» — на всю ширину */
  @container (min-width: 860px) {
    .cols,
    .cols :global([data-more] .inner) {
      column-count: 2;
      column-gap: 48px;
    }
  }
  .cols > :global(*),
  .cols :global([data-more] .inner > *) {
    break-inside: avoid;
  }
  /* найденный поиском пункт коротко подсвечен (lib/settings-jump.ts) */
  .scroll :global(.flash) {
    border-radius: 12px;
    transition: background-color 0.6s var(--ease) !important;
  }
  .scroll :global(.flash.found) {
    background-color: color-mix(in srgb, var(--accent) 16%, transparent);
  }
</style>
