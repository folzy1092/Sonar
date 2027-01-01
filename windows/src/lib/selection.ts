// Клик по выделяемому тексту не должен никуда уводить, если человек только что выделял его мышью.
export function hasSelection(within?: Node) {
  const selection = window.getSelection()
  return !!selection?.toString() && (!within || selection.containsNode(within, true))
}
