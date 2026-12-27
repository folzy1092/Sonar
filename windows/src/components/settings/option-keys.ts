/** В группе один Tab-переход. Стрелки обходят только доступные варианты. */
export function optionKey(event: KeyboardEvent, options: readonly HTMLButtonElement[]) {
  if (event.altKey || event.metaKey || event.ctrlKey || !options.length) return
  const index = options.indexOf(event.currentTarget as HTMLButtonElement)
  if (index < 0) return
  let next: number
  switch (event.key) {
    case 'Home': next = 0; break
    case 'End': next = options.length - 1; break
    case 'ArrowLeft':
    case 'ArrowUp': next = (index + options.length - 1) % options.length; break
    case 'ArrowRight':
    case 'ArrowDown': next = (index + 1) % options.length; break
    default: return
  }
  event.preventDefault()
  event.stopPropagation()
  const option = options[next]
  option.focus({ preventScroll: true })
  option.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  return option
}

export function radioKey(event: KeyboardEvent) {
  const button = event.currentTarget as HTMLButtonElement
  const group = button.closest('[role="radiogroup"]')
  if (!group) return
  const option = optionKey(event, [...group.querySelectorAll<HTMLButtonElement>('button[role="radio"]:enabled')])
  if (option && option !== button) option.click()
}
