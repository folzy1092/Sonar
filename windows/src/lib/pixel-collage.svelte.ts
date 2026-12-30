// Реактивный коллаж для карточек и шапок: сразу — по адресам (`collage`), через миг — по самим
// картинкам (`collageByPixels`), когда отпечатки обложек посчитаны. Устаревший ответ не перетирает новый.
import { collage, distinctCovers, type CoverSource } from './covers'
import { collageByPixels, hashCover, LOOKAHEAD } from './cover-hash'
import { proxied } from '../theme/theme.svelte'

export class PixelCollage {
  covers = $state<string[]>([])
  private run = 0

  /** Новый список треков; `initial` — готовые обложки (например, с сервера), пока считаем свои. */
  set(tracks: readonly CoverSource[], initial?: string[]) {
    const id = ++this.run
    this.covers = initial ?? collage(tracks)
    if (!tracks.length) return
    void collageByPixels(tracks, proxied).then((c) => {
      if (id === this.run && c.length) this.covers = c
    })
  }
}

/** The same bounded candidate lookahead as independent cards, with one shared art decision. */
export class ShelfPixelHashes {
  hashes = $state<Record<string, string | null>>({})
  private run = 0

  set(rows: readonly (readonly CoverSource[])[]) {
    const id = ++this.run
    const urls = [...new Set(rows.flatMap(tracks => distinctCovers(tracks, LOOKAHEAD)))]
    if (!urls.length) { this.hashes = {}; return }
    void Promise.all(urls.map(async url => [url, await hashCover(url, proxied)] as const)).then(values => {
      if (id === this.run) this.hashes = Object.fromEntries(values)
    })
  }
  cancel() { this.run++ }
}
