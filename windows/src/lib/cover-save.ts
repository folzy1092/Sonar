// Скачать обложку трека, плейлиста, альбома или аватар исполнителя (решение владельца 2026-11-29, docs/COVER_SAVE.md):
// сначала просим у сервиса крупную копию, не вышло — исходную ссылку. Качает и сохраняет Rust (`save_cover`):
// интерфейс в сеть мимо сторожа офлайна не ходит. Правила крупной копии — `coverCandidates`, **на iPhone то же —
// `Core/Share/CoverSave.swift`, на Android — `core/share/CoverSave.kt`, менять везде**.
import { api, errorText, type Track } from './api'
import { t } from './i18n.svelte'
import { toast } from './toast.svelte'

/** Ссылки по порядку: крупная копия (если сервис её даёт) → исходная. Пусто — картинки нет. */
export function coverCandidates(url: string | null | undefined): string[] {
  if (!url) return []
  const src = url.trim()
  if (!/^https:\/\//.test(src)) return []
  const big = biggest(src)
  return big && big !== src ? [big, src] : [src]
}

function biggest(url: string): string | null {
  // SoundCloud: …-t500x500.jpg / -large.jpg / -crop.jpg → -original (оригинал может быть png — формат определит Rust)
  if (/\.sndcdn\.com\//.test(url)) return url.replace(/-(?:t\d+x\d+|large|crop|small|badge|tiny|mini|original)(\.\w+)(\?.*)?$/, '-original$1')
  // Яндекс: …/200x200 или шаблон %% → 1000x1000
  if (/avatars\.yandex\.net\//.test(url)) return url.replace(/\/(?:%%|\d+x\d+)$/, '/1000x1000')
  // YouTube Music (Google): …=w120-h120-l90-rj → =w1200-h1200-l90-rj
  if (/googleusercontent\.com\/|ggpht\.com\//.test(url)) return url.replace(/=w\d+-h\d+/, '=w1200-h1200').replace(/=s\d+(-|$)/, '=s1200$1')
  // YouTube: превью ролика — maxres
  if (/i\.ytimg\.com\/vi\//.test(url)) return url.replace(/\/(?:default|mqdefault|hqdefault|sddefault)\.jpg/, '/maxresdefault.jpg')
  // Spotify: 64 / 300 → 640 (обложка), 160 / 320 → 640 (исполнитель)
  if (/i\.scdn\.co\/image\//.test(url)) return url.replace(/ab67616d0000(?:4851|1e02)/, 'ab67616d0000b273').replace(/ab676161(?:0000f178|00005174)/, 'ab6761610000e5eb')
  return null
}

/** Имя файла обложки трека: «Артист — Название». */
export function trackCoverName(track: Pick<Track, 'artist' | 'title'>): string {
  return track.artist ? `${track.artist} — ${track.title}` : track.title
}

/** Уже качаем — второй клик не открывает второе окно «Сохранить как». */
let busy = false

/** Скачать картинку: окно «Сохранить как», итог — всплывашкой. */
export async function saveCover(url: string | null | undefined, name: string, title = t('Сохранить обложку')): Promise<void> {
  const urls = coverCandidates(url)
  if (!urls.length) {
    toast.show(t('У этого нет картинки'))
    return
  }
  if (busy) return
  busy = true
  toast.show(t('Качаю картинку…'))
  try {
    const saved = await api.saveCover(urls, name, title)
    if (saved) toast.show(t('Сохранено: {file}', { file: saved }))
  } catch (e) {
    toast.show(errorText(e))
  } finally {
    busy = false
  }
}

/** Аватар исполнителя: ссылка известна — сразу, иначе её знает страница исполнителя. */
export async function saveArtistAvatar(artistRef: string, fallbackName: string, known?: string | null): Promise<void> {
  if (known) return saveCover(known, fallbackName, t('Сохранить аватар'))
  try {
    const page = await api.artistPage(artistRef)
    await saveCover(page.artist.avatar_url, page.artist.name || fallbackName, t('Сохранить аватар'))
  } catch (e) {
    toast.show(errorText(e))
  }
}
