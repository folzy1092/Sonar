<script lang="ts">
  // «Обновить» в шапке страницы исполнителя, альбома, плейлиста (docs/COMMUNITY.md Э9) — и F5, пока страница открыта
  // (Ctrl+R не трогаем: это перезапуск интерфейса). Пока идёт — значок крутится, страница показывает старое и подменяет
  // его новым; не вышло — тихий тост. В офлайне — неактивна с подсказкой, F5 ничего не делает.
  import Icon from './Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { toast } from '../lib/toast.svelte'
  import { isRefreshKey, refreshOnce } from '../lib/page-refresh'

  let { onrefresh, plain = false }: { onrefresh: () => Promise<void>; plain?: boolean } = $props()

  const gate = $state({ busy: false, blocked: false })
  $effect(() => {
    gate.blocked = offline.on
  })
  const label = $derived(offline.on ? t('Без сети не обновить') : t('страница::Обновить'))

  function go() {
    void refreshOnce(gate, onrefresh, () => toast.show(t('Не удалось обновить')))
  }

  function onKey(e: KeyboardEvent) {
    if (!isRefreshKey(e)) return
    // F5 WebView перезагрузил бы весь интерфейс — здесь он обновляет только страницу
    e.preventDefault()
    go()
  }
</script>

<svelte:window onkeydown={onKey} />

<!-- aria-disabled, а не disabled: у неактивной кнопки подсказка «Без сети не обновить» всё равно видна -->
<button class="refresh" class:plain class:off={offline.on} aria-disabled={offline.on} aria-busy={gate.busy} aria-label={label} title={label} onclick={go}>
  <span class="ic" class:spin={gate.busy}><Icon name="refresh" size={16} /></span>
</button>

<style>
  .refresh {
    display: inline-grid;
    flex: none;
    place-items: center;
    /* сетка интерфейса (theme/tokens.css): контрол S; кнопка квадратная — круг без своего радиуса */
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 50%;
    border: 1px solid var(--border-strong);
    color: var(--text-2);
    transition:
      transform var(--fast) var(--ease),
      background var(--fast) var(--ease),
      color var(--fast) var(--ease),
      opacity var(--fast) var(--ease);
  }
  .refresh.plain {
    border-color: transparent;
  }
  .refresh:hover:not(.off) {
    background: var(--hover);
    color: var(--text);
  }
  .refresh:active:not(.off) {
    transform: scale(0.95);
  }
  .refresh.off {
    opacity: 0.4;
    cursor: default;
  }
  .ic {
    display: grid;
    place-items: center;
  }
  .ic.spin {
    animation: refresh-spin 0.8s linear infinite;
  }
  @keyframes refresh-spin {
    to {
      transform: rotate(360deg);
    }
  }
  @keyframes refresh-breathe {
    50% {
      opacity: 0.45;
    }
  }
  /* «Меньше движения» или анимации выключены — без вращения, только мерцание */
  @media (prefers-reduced-motion: reduce) {
    .ic.spin {
      animation: refresh-breathe 1.2s ease-in-out infinite;
    }
  }
  :global(.no-motion) .ic.spin {
    animation: refresh-breathe 1.2s ease-in-out infinite;
  }
</style>
