<script lang="ts">
  import Cover from './Cover.svelte'
  import Icon from './Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  const uid = $props.id()
  let { cover, title, detail, resume, busy, dismiss, kind }: {
    cover: string | null; title: string; detail: string; resume: () => void
    busy: boolean; dismiss?: () => void; kind: 'handoff' | 'continue'
  } = $props()
</script>

  <!-- Пробел на этих кнопках выполняет выбранное действие, а не общую паузу приложения. -->
  <div class="resume" data-local-menu={kind}>
    <button class="resume-main press" aria-labelledby="{uid}-title" aria-describedby="{uid}-detail" onclick={resume} disabled={busy} aria-busy={busy}>
      <Cover url={cover} size={36} />
      <span class="text">
        <b id="{uid}-title">{title}</b>
        <small id="{uid}-detail" title={detail}>{detail}</small>
      </span>
      {#if !dismiss}<span class="x"><Icon name="play" size={15} /></span>{/if}
    </button>
    {#if dismiss}<button class="x" title={t('Скрыть')} aria-label={t('Скрыть')} onclick={dismiss}><Icon name="x" size={15} /></button>{/if}
  </div>

<style>
  .resume {
    display: flex;
    align-items: center;
    border-radius: var(--radius-m);
    background: var(--plate);
    box-shadow: inset 0 0 0 1px var(--card-line);
  }
  .text {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .text b {
    font-size: calc(13px * var(--fs, 1));
    overflow-wrap: anywhere;
  }
  .text small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .resume-main {
    min-width: 0;
    min-height: calc(var(--ctl-l) + 2 * var(--sp-2));
    flex: 1;
    display: flex;
    align-items: center;
    gap: var(--sp-1);
    padding: var(--sp-1) var(--sp-1) var(--sp-1) var(--sp-2);
    border-radius: var(--radius-m);
    text-align: left;
  }
  [data-local-menu='continue'] .resume-main { gap: var(--sp-3); }
  .resume-main:hover { background: var(--hover); }
  .resume-main:disabled { opacity: 0.6; }
  .x {
    flex: none;
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 999px;
    color: var(--text-3);
  }
  .x:hover {
    background: var(--hover);
    color: var(--text);
  }
</style>
