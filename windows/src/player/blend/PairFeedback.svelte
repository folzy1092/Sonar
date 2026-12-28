<script lang="ts">
  import SonarSelect from '../../components/SonarSelect.svelte'
  import IconButton from '../../components/IconButton.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { pairNotes } from './pair-notes.svelte'
  import { ISSUES, type PairFeedback, type Issue } from './pair-feedback'

  let { feedback }: { feedback: PairFeedback } = $props()
  let failed = $state(false)
  const note = $derived(pairNotes.note(feedback.binding))
  const labels = $derived({
    entry: t('Неудачный вход'),
    voice: t('Голоса перекрылись'),
    bass: t('Бас мешает'),
    tempo: t('Скачок темпа'),
    length: t('Долгое наложение'),
  })
  const hints = $derived({
    entry: t('Авто поищет другую точку входа.'),
    voice: t('Авто поищет меньше пересечений вокала.'),
    bass: t('Авто поищет меньше одновременного баса.'),
    tempo: t('Авто постарается меньше менять скорость.'),
    length: t('Авто поищет более короткое наложение.'),
  })
  const options = $derived(ISSUES.map(id => ({ id, label: labels[id], hint: hints[id] })))
  function save(reason: Issue | null) {
    failed = !pairNotes.save(feedback.binding, feedback.plan, reason)
  }
</script>

{#if feedback.binding.current()}
  <div class="feedback">
    <SonarSelect label={t('Что помешало?')} name="blend-feedback" value={note?.reason ?? ''}
        {options} display={note ? labels[note.reason] : t('Уточнить')} onchange={v => { if (v) save(v) }} />
    <div class="result">
      <span role="status">
        {#if failed}
          {t('Не удалось записать уточнение на этом ПК.')}
        {:else}
          {t('Только для этой пары на этом ПК.')}
          {#if note}{hints[note.reason]}{/if}
        {/if}
      </span>
      {#if note}
        <IconButton icon="x" label={t('Снять уточнение для пары')} onclick={() => save(null)} />
      {/if}
    </div>
  </div>
{/if}

<style>
  .feedback, .result { min-width: 0; display: grid; gap: 4px; }
  .result {
    grid-template-columns: minmax(0, 1fr) auto;
    align-items: center;
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.4;
    overflow-wrap: anywhere;
  }
  .result b { display: block; color: var(--text); }
</style>
