<script lang="ts">
  import SourceIcon from '../components/SourceIcon.svelte'
  import Icon from '../components/Icon.svelte'
  import MusicQuery from './MusicQuery.svelte'
  import { search, type Source } from './search.svelte'
  import { IMPLEMENTED } from '../lib/services'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import { account } from '../lib/account.svelte'
  import { fly } from '../lib/motion'
  const catalogs = [{ id: 'apple', icon: 'am', title: 'Apple Music' }, { id: 'deezer', icon: 'deezer', title: 'Deezer' }] as const
  let { sourcesOnly = false }: { sourcesOnly?: boolean } = $props()
  // label / title — ключи перевода, t() — при выводе; источники — реализованные сервисы с поиском
  const sources: { id: Source; label: string; title: string }[] = IMPLEMENTED.filter((s) => s.caps.search).map((s) => ({
    id: s.id,
    label: s.short,
    title: s.name,
  }))

</script>

<div class="bar">
  {#if !sourcesOnly}<MusicQuery />{/if}
  {#if offline.on}
    <!-- офлайн: вместо сервисов — плашка; клик выключает режим (docs/OFFLINE.md §8) -->
    <button
      class="offline"
      title={t('Выключить офлайн-режим')}
      onclick={() => offline.set(false)}
      in:fly={{ y: -4, duration: 200 }}
    >
      <Icon name="wifiOff" size={15} />
      {t('Офлайн')}
    </button>
  {:else}
    <div class="sources" role="radiogroup" aria-label={t('Источник поиска')}>
      <button
        class="src all"
        class:on={!search.localOnly && !search.catalog && search.source === 'all'}
        role="radio"
        aria-checked={!search.localOnly && !search.catalog && search.source === 'all'}
        title={t('Все сервисы сразу')}
        onclick={() => search.submit('all')}
      >
        {t('поиск::Все')}
      </button>
      {#each sources as s (s.id)}
        <button
          class="src"
          class:on={!search.localOnly && !search.catalog && search.source === s.id}
          role="radio"
          aria-checked={!search.localOnly && !search.catalog && search.source === s.id}
          title={t(s.title)}
          onclick={() => search.submit(s.id)}
        >
          <SourceIcon service={s.id} size={16} plain />
        </button>
      {/each}
      {#if account.user && !search.versions}
        {#each catalogs as catalog (catalog.id)}
          <button class="src" class:on={!search.localOnly && search.catalog === catalog.id}
            role="radio" aria-checked={!search.localOnly && search.catalog === catalog.id}
            title={catalog.title + ' · ' + t('catalog::Каталог и импорт')}
            aria-label={catalog.title + ' · ' + t('catalog::Каталог и импорт')}
            onclick={() => search.submitCatalog(catalog.id)}>
            <SourceIcon service={catalog.icon} size={16} plain />
          </button>
        {/each}
      {/if}
    </div>
  {/if}


</div>
<style>
  .bar { display:flex; align-items:center; gap:8px; width:min(560px,100%); }
  .sources {
    display: flex;
    padding: 3px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--border);
  }
  .src {
    min-width: 32px;
    height: 32px;
    padding: 0 7px;
    border-radius: 999px;
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
    color: var(--text-3);
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .src:hover {
    color: var(--text);
  }
  .src.on {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .offline {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 38px;
    padding: 0 14px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--border);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
    color: var(--text-2);
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .offline:hover {
    color: var(--text);
    background: var(--surface-3);
  }
  .offline:active {
    transform: scale(0.96);
  }
</style>
