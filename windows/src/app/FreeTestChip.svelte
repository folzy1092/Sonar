<script lang="ts">
  // Пометка «Тест Free» у кнопок окна (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «G»): видно на любой странице, что Dev
  // сейчас смотрит Sonar глазами бесплатного; одно нажатие — выход, настоящие права возвращаются сразу.
  import Icon from '../components/Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { pop } from '../lib/motion'
  import { setTestFree, testFreeOn } from '../lib/my-subscription.svelte'
</script>

{#if testFreeOn()}
  <button
    class="chip press"
    title={t('Режим тестирования Free. Нажми, чтобы выйти')}
    aria-label={t('Выйти из режима тестирования Free')}
    onclick={() => setTestFree(false)}
    in:pop={{ y: -4 }}
    out:pop={{ y: -4 }}
  >
    <span>{t('Тест Free')}</span>
    <Icon name="x" size={12} />
  </button>
{/if}

<style>
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    height: 24px;
    margin-right: 6px;
    padding: 0 8px 0 10px;
    border-radius: 999px;
    border: 1px solid color-mix(in srgb, var(--accent) 55%, transparent);
    background: color-mix(in srgb, var(--accent) 16%, transparent);
    color: var(--text);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
    white-space: nowrap;
    transition: background var(--fast) var(--ease);
  }
  .chip:hover {
    background: color-mix(in srgb, var(--accent) 26%, transparent);
  }
  .chip :global(svg) {
    color: var(--text-2);
  }
</style>
