type Link = EventTarget & { downlink?: number; effectiveType?: string; saveData?: boolean }

/** WebView может не сообщить скорость. Ожидание буфера учитывается отдельно в плеере. */
export function observeDownloadLink(host: object, publish: (limited: boolean) => void) {
  const link = (host as { connection?: Link }).connection
  const measure = () => {
    const speed = link?.downlink ?? 0
    publish(!!link?.saveData || ['slow-2g', '2g', '3g'].includes(link?.effectiveType ?? '') ||
      (speed > 0 && speed <= 1.5))
  }
  measure()
  link?.addEventListener('change', measure)
  return () => link?.removeEventListener('change', measure)
}
