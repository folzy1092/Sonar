// Обложка нужного размера. Сервисы отдают одну и ту же картинку в разных размерах, а Sonar везде просил самую крупную
// (500×500): строке списка 40 px и мини-плееру 46 px движок качал и держал в памяти декодированный мегабайт на картинку.
// Здесь ссылка переписывается на ближайший размер не меньше нужного; крупнее исходной не делаем, незнакомые адреса — как есть.
// Обратное правило (самая крупная копия для «Скачать обложку») — `cover-save.ts`.
// Зеркало на iPhone — `ios/Sonar/Core/Images/CoverSize.swift` (загрузчик `ImageLoader`): **правила размеров менять в обоих местах**.

/** Плотность экрана для выбора размера: выше 2 глаз на миниатюре не видит, а память растёт вчетверо. */
const MAX_DPR = 2

/** Сколько пикселей картинки нужно блоку `cssPx` на этом экране. */
export function neededPx(cssPx: number, dpr: number = globalThis.devicePixelRatio || 1): number {
  return Math.ceil(cssPx * Math.min(MAX_DPR, Math.max(1, dpr)))
}

const pick = (sizes: readonly number[], need: number) => sizes.find((s) => s >= need) ?? null

// SoundCloud: имя размера в конце файла. `large` — это 100×100.
const SC_SIZES: ReadonlyArray<readonly [number, string]> = [
  [100, 'large'],
  [200, 't200x200'],
  [300, 't300x300'],
]
const YANDEX_SIZES = [50, 100, 200, 300] as const
const GOOGLE_SIZES = [60, 120, 226] as const
// Spotify: размер зашит в id картинки — обложки 640 → 300 → 64, исполнители 640 → 320 → 160
const SPOTIFY: ReadonlyArray<readonly [RegExp, ReadonlyArray<readonly [number, string]>]> = [
  [/ab67616d0000b273/, [[64, 'ab67616d00004851'], [300, 'ab67616d00001e02']]],
  [/ab6761610000e5eb/, [[160, 'ab6761610000f178'], [320, 'ab67616100005174']]],
]

/**
 * Ссылка на обложку для блока в `px` пикселей картинки (уже с плотностью экрана — `neededPx`).
 * Переписываем только самую крупную, которую отдают провайдеры Sonar (500 / 400 / 640): меньшую не трогаем.
 */
export function sizedCover(url: string, px: number): string {
  if (!url.startsWith('https://') || !(px > 0)) return url
  if (/^https:\/\/i\d?\.sndcdn\.com\//.test(url)) {
    const name = SC_SIZES.find(([s]) => s >= px)?.[1]
    return name ? url.replace(/-t500x500(\.\w+)(\?.*)?$/, `-${name}$1$2`) : url
  }
  if (/^https:\/\/avatars\.yandex\.net\//.test(url)) {
    const s = pick(YANDEX_SIZES, px)
    return s ? url.replace(/\/400x400$/, `/${s}x${s}`) : url
  }
  if (/^https:\/\/(?:lh\d|yt\d)\.googleusercontent\.com\//.test(url)) {
    const s = pick(GOOGLE_SIZES, px)
    // только уменьшаем: w544 → w120, но не w60 → w120
    return s ? url.replace(/=w(\d+)-h(\d+)/, (m, w: string) => (Number(w) > s ? `=w${s}-h${s}` : m)) : url
  }
  if (/^https:\/\/i\.scdn\.co\/image\//.test(url)) {
    for (const [big, sizes] of SPOTIFY) {
      if (!big.test(url)) continue
      const id = sizes.find(([s]) => s >= px)?.[1]
      return id ? url.replace(big, id) : url
    }
  }
  return url
}

/**
 * Уменьшенной копии у сервиса не оказалось (404) — один раз пробуем исходную ссылку. `full` — адрес исходной
 * (через `offline.src(url)`). Возвращает `true`, если подменили: тогда заглушку показывать рано.
 */
export function retryFullCover(target: EventTarget | null, full: string | undefined): boolean {
  const img = target as HTMLImageElement | null
  if (!img || !full || img.dataset.fullCover || img.getAttribute('src') === full) return false
  img.dataset.fullCover = '1'
  img.src = full
  return true
}
