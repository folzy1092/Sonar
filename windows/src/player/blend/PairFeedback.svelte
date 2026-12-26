<script lang="ts">
  import SonarSelect from '../../components/SonarSelect.svelte'
  import IconButton from '../../components/IconButton.svelte'
  import { t, lang } from '../../lib/i18n.svelte'
  import { pairNotes } from './pair-notes.svelte'
  import { ISSUES, type PairFeedback, type Issue } from './pair-feedback'
  import { KIND_TEXT } from './view'
  import type { TransitionPlan } from './planner'

  let { feedback, next = false }: { feedback: PairFeedback; next?: boolean } = $props()
  let failed = $state(false)
  const note = $derived(pairNotes.note(feedback.binding))
  // Только то уточнение, которое видел контроллер при выборе. Уже начатый стык не меняем.
  const applied = $derived(note && feedback.binding.note?.reason === note.reason &&
    feedback.binding.note.inMs === note.inMs && feedback.binding.note.outMs === note.outMs)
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
  const moment = (p: TransitionPlan) => {
    const seconds = (ms: number) => t('{n} с', { n: (ms / 1000).toLocaleString(lang(), { maximumFractionDigits: 2 }) })
    return [t(KIND_TEXT[p.kind].name), 'A ' + seconds(p.outMs), 'B ' + seconds(p.inMs)].join(' · ')
  }
</script>

{#if feedback.binding.current() && (!next || applied)}
  <div class="feedback">
    {#if !next}
      <SonarSelect label={t('Что помешало?')} name="blend-feedback" value={note?.reason ?? ''}
        {options} display={note ? labels[note.reason] : t('Уточнить')} onchange={v => { if (v) save(v) }} />
    {/if}
    <div class="result">
      <span role="status">
        {#if failed}
          {t('Не удалось записать уточнение на этом ПК.')}
        {:else if next && note}
          <b>{labels[note.reason]}</b>
          {#if feedback.manual}
            {t('Сохранён твой ручной выбор.')}
          {:else if feedback.baseline === feedback.plan}
            {t('Авто оставило прежний вариант. Подходящей замены нет.')}
          {:else}
            {t('Без уточнения · {plan}', {plan: moment(feedback.baseline)})}
            <br />{t('С уточнением · {plan}', {plan: moment(feedback.plan)})}
          {/if}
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
