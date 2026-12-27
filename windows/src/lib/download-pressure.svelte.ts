/** При коротком seek не сбрасываем уже переданные данные. После паузы отдаём полосу обратно. */
export function watchDownloadPressure(player: { loading: boolean; playing: boolean }, publish: (hold: boolean) => void) {
  return $effect.root(() => {
    $effect(() => {
      if (!player.loading || !player.playing) {
        publish(false)
        return
      }
      const timer = setTimeout(() => publish(true), 750)
      return () => clearTimeout(timer)
    })
  })
}
