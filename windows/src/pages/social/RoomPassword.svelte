<script lang="ts">
  import { onMount, tick, type Snippet } from 'svelte'

  let { label, busy, send, cancel, actions }: {
    label: string
    busy: boolean
    send: (password: string) => Promise<void>
    cancel: () => void
    actions: Snippet<[boolean]>
  } = $props()

  let field: HTMLInputElement
  let valid = $state(false)
  onMount(() => {
    const input = field
    input.focus()
    return () => { input.value = '' }
  })

  async function submit(event: SubmitEvent) {
    event.preventDefault()
    if (busy || !field.value.trim()) return
    const request = send(field.value)
    field.value = ''
    valid = false
    await request
    await tick()
    if (field?.isConnected && document.activeElement === document.body) field.focus()
  }

  function escape(event: KeyboardEvent) {
    if (event.key !== 'Escape' || event.isComposing) return
    event.stopImmediatePropagation()
    event.preventDefault()
    if (!busy) cancel()
  }
</script>

<svelte:window onkeydowncapture={escape} />

<form autocomplete="off" aria-busy={busy} onsubmit={submit}>
  <label>
    {label}
    <input bind:this={field} type="password" autocomplete="off" required maxlength="128"
      disabled={busy} oninput={() => valid = !!field.value.trim()} />
  </label>
  {@render actions(busy || !valid)}
</form>

<style>
  form {
    display: flex;
    flex-wrap: wrap;
    align-items: end;
    gap: 8px;
    min-width: 0;
    width: 100%;
    max-width: 32rem;
    align-self: center;
  }
  label {
    display: grid;
    gap: 6px;
    min-width: 0;
    flex: 1 1 12rem;
    font-size: var(--fs-meta);
    color: var(--text-2);
  }
  input {
    min-width: 0;
    height: var(--ctl-m);
    padding: 0 12px;
    border-radius: var(--radius-m);
    border: 1px solid var(--border);
    background: var(--surface-1);
    color: var(--text);
  }
</style>
