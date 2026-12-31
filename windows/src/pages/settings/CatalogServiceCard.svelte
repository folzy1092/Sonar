<script lang="ts">
  import SourceIcon from '../../components/SourceIcon.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { catalogStatus, type CatalogCapability, type CatalogProvider } from '../../lib/catalog-capabilities'
  let { provider, capabilities, pending }: { provider: CatalogProvider; capabilities?: CatalogCapability; pending: string | null } = $props()
  const name = $derived(provider === 'apple' ? 'Apple Music' : provider === 'deezer' ? 'Deezer' : 'VK Музыка')
  const icon = $derived(provider === 'apple' ? 'am' : provider === 'vk' ? 'vk-music' : 'deezer')
</script>
<section class="svc" aria-label={t(name)}>
  <header>
    <span class="logo"><SourceIcon service={icon} size={24} plain /></span>
    <div>
      <div class="identity"><h2>{t(name)}</h2><span class="pill">{t('catalog::Каталог')}</span></div>
      <p>{t('catalog::Без прямого воспроизведения')}</p>
    </div>
  </header>
  {#if pending}<p class="status" role="status">{pending}</p>{/if}
  {#each catalogStatus(provider, capabilities) as line (line)}
    <p class="status">{t(line)}</p>
  {/each}
</section>
<style>
  /* Match the existing ServiceCard surface, identity, logo and typography. */
  .svc { display:flex; flex-direction:column; min-width:0; padding:18px 20px 20px; border-radius:var(--radius-l); background:var(--plate); border:1px solid var(--card-line); box-shadow:var(--sheen); }
  header { display:flex; align-items:center; gap:14px; }
  header > div { flex:1; min-width:0; }
  .identity { display:flex; align-items:center; flex-wrap:wrap; gap:6px; }
  h2 { overflow-wrap:anywhere; font-size:calc(17px * var(--fs, 1)); font-weight:700; }
  .pill { padding:2px 8px; border-radius:999px; background:var(--surface-3); color:var(--text-2); font-size:calc(11px * var(--fs, 1)); font-weight:700; }
  header p,.status { margin:2px 0 0; font-size:calc(13px * var(--fs, 1)); color:var(--text-2); overflow-wrap:anywhere; }
  .status:first-of-type { margin-top:10px; }
  .logo { display:grid; place-items:center; flex:none; width:40px; height:40px; border-radius:var(--radius-m); background:var(--surface-3); }
</style>
