// Текст текущего трека: загрузка (Rust: кэш → lrclib → Genius), память на ~100 треков,
// предзагрузка следующего в очереди, сдвиг на трек, настройки вида (LYRICS.md §5–7).
import { mapAnnotations, type Annotation } from './core/annotations'
import { untrack } from 'svelte'
import { listen } from '@tauri-apps/api/event'
import { api, type Track } from '../lib/api'
import { moveCover } from '../lib/cover-journey'
import { player } from '../player/player.svelte'
import { vocalTimingOf } from '../player/blend/vocal-cues'
import type { BlendVocalSnapshot } from '../player/blend/controller.svelte'
import { lang, t } from '../lib/i18n.svelte'
import { toast } from '../lib/toast.svelte'
import { isTauri } from '../lib/tauri'
import { offline } from '../lib/offline.svelte'
import { clampOffset, fromMs, toMs } from './core/offset'
import type { Lyrics, LyricsRefreshOutcome, LyricsSnapshot } from './core/types'
import { LyricsLookup, sameTexts } from './core/lookup'
import { compact, expand, hasTranslit, type ServerTranslation } from './core/translate'
import { account } from '../lib/account.svelte'
import { accountKeyOf } from '../player/snapshot'
import { readEdition, saveEdition, type Edition } from './core/edition'
import { align, alignmentKey, fit, readAlignment, writeAlignment, type Alignment } from './core/drift'
import { settings } from '../lib/settings.svelte'

export const lyricsSizes = ['S', 'M', 'L', 'XL'] as const
export type LyricsSize = (typeof lyricsSizes)[number]
export const sizeRem: Record<LyricsSize, number> = { S: 1.25, M: 1.6, L: 2, XL: 2.5 }

export const lyricsStyles = {
  normal: 'Без эффектов',
  scale: 'Текущая крупнее',
  blur: 'Размытие вокруг',
  cinema: 'Разреженные буквы',
  shift: 'Текущая со сдвигом',
} as const
export type LyricsStyle = keyof typeof lyricsStyles

/** Все анимации (LYRICS.md §6): смена строки и проявление слов в караоке. */
export const lyricsAnimations = {
  normal: 'Простая',
  fade: 'Затухание',
  blur: 'Размытие',
  flip3d: 'Поворот в 3D',
  bounce: 'С отскоком',
  wave: 'Волна',
  float: 'Всплытие',
  drift: 'Наклон',
  zoom: 'Приближение',
  /** Строки подтягиваются вверх лесенкой — каждая следующая чуть позже («магнит», как в Liner). */
  ladder: 'Лесенка',
} as const
export type LyricsAnimation = keyof typeof lyricsAnimations

export type LyricsMode = 'words' | 'lines'
export type LyricsViewMode = 'both' | 'cover' | 'lyrics'

class LyricsStore {
  /** Для какого трека `data` и `status`. */
  ref = $state<string | null>(null)
  private original = $state.raw<Lyrics | null>(null)
  private owner = $derived(accountKeyOf(account))
  private loadedOwner: string | null = null
  manual = $state.raw<Edition | null>(null)
  editionOwner = $derived(this.owner && this.ref === player.current?.ref ? this.owner : null)
  private driftRevision = $state(0)
  driftKey = $derived(alignmentKey(this.owner, this.ref, this.original))
  private pair = $derived.by(() => {
    void this.driftRevision
    return readAlignment(this.driftKey)
  })
  private adjusted = $derived(this.original && align(this.original, this.pair))
  calibrated = $derived(this.original !== this.adjusted)
  get data() { return this.adjusted }
  set data(text: Lyrics | null) { this.original = text }

  calibrate(pair: Alignment | null) {
    if (!this.original || this.ref !== player.current?.ref || (pair && !fit(this.original, pair))) return false
    if (!writeAlignment(this.driftKey, pair)) return false
    this.driftRevision++
    this.setOffset(0)
    return true
  }
  /** Аннотации Genius: номер строки → пояснение (core/annotations.ts). */
  notes = $state<Map<number, Annotation>>(new Map())
  private notesCache = new Map<string, Annotation[]>()
  status = $state<'idle' | 'loading' | 'ready' | 'none'>('idle')
  lookupFailed = $state(false)
  /** Сдвиг текущего трека, секунды. */
  offset = $state(0)

  /** Перевод включён (меню текста → «Перевести»): держится и для следующих треков. */
  translateOn = $state(false)
  /** Перевод строк текущего текста (та же длина, что `data.lines`), `null` — ещё нет. */
  translation = $state<string[] | null>(null)
  translating = $state(false)
  private trCache = new Map<string, string[]>()
  /** Транслитерация строк (CJK, хангыль, арабский, кириллица для не-русских) — только с сервера Sonar (PACK_2 §3). */
  transliteration = $state<(string | null)[] | null>(null)
  /** Показывать транслитерацию под строкой (меню текста → «Транслитерация»). */
  translitOn = $state(false)
  readonly hasTranslit = $derived(hasTranslit(this.transliteration ? { tr: [], translit: this.transliteration } : null))
  private tlCache = new Map<string, (string | null)[]>()
  /** Сервер ответил «перевод выключен» (нет ключа Groq) — до перезапуска переводит Google, как раньше. */
  private serverOff = false

  mode = $state<LyricsMode>('words')
  size = $state<LyricsSize>('L')
  style = $state<LyricsStyle>('blur')
  animation = $state<LyricsAnimation>('normal')

  /** Полноэкранный плеер открыт. `view` — «глаза» в меню: обложка и текст / только обложка /
   *  только текст (`lyrics.view`). */
  fullscreen = $state(false)
  /** Текущая строка синхронного текста (−1 — вступление): по ней сдвигается фокус фона. */
  line = $state(-1)
  view = $state<LyricsViewMode>('both')

  /** Есть ли у текста пословный тайминг — без него «По словам» неактивно. */
  hasWords = $derived(!!this.data?.lines.some((l) => l.words?.length))
  /** Есть что показать справа в полноэкранном плеере. */
  hasText = $derived(this.ref !== null && this.ref === player.current?.ref && this.status === 'ready'
    && !!this.data?.lines.some(line => line.text.trim()))
  shown = $derived(this.view !== 'cover' && this.hasText)
  /** Колонка с обложкой: нет её только в режиме «только текст», когда текст есть. */
  coverShown = $derived(this.view !== 'lyrics' || !this.shown)

  private lookup = new LyricsLookup()
  private presented: Lyrics | null = null
  private offsetEpoch = 0
  private loadEpoch = 0
  private checkEpoch = 0
  private clearCheck: ReturnType<typeof setTimeout> | undefined
  checking = $state(false)
  checkResult = $state<LyricsRefreshOutcome | null>(null)
  readonly canCheck = $derived(!!player.current && !offline.on)
  private contentEpoch = 0
  private translationEpoch = 0
  private started = false
  private vocalSnapshot?: { ref: string; data: Lyrics; offset: number; durationMs: number; result?: BlendVocalSnapshot }
  private vocalRevision = 0
  private nextVocals?: { ref: string; snapshot: BlendVocalSnapshot }

  private blendVocals(ref: string): BlendVocalSnapshot | undefined {
    if (this.ref !== ref) return this.nextVocals?.ref === ref ? this.nextVocals.snapshot : undefined
    const { data, offset, status } = this
    const track = player.current
    if (status !== 'ready' || !data?.isSynced || this.ref !== ref || track?.ref !== ref) return
    const durationMs = player.durationMs || track.duration_ms
    const saved = this.vocalSnapshot
    if (saved?.ref === ref && saved.data === data && saved.offset === offset && saved.durationMs === durationMs) {
      return saved.result
    }
    const timing = vocalTimingOf(data, offset, durationMs)
    const result = timing ? { revision: ++this.vocalRevision, timing } : undefined
    this.vocalSnapshot = { ref, data, offset, durationMs, result }
    return result
  }

  private readonly profileKeys = new Set<string>()

  /** Only reflect presentation preferences; a profile never changes the current track or fetches its lyrics. */
  private syncProfileSettings() {
    const use = (key: string, set: (value: unknown) => void) => {
      const overriding = settings.hasProfileOverride(key)
      const wasOverridden = this.profileKeys.has(key)
      if (overriding) this.profileKeys.add(key)
      else this.profileKeys.delete(key)
      if (overriding || wasOverridden) set(settings.effectiveValue(key))
    }
    use('lyrics.mode', value => { this.mode = value === 'lines' ? 'lines' : 'words' })
    use('lyrics.size', value => { this.size = lyricsSizes.includes(value as LyricsSize) ? value as LyricsSize : 'L' })
    use('lyrics.style', value => { this.style = typeof value === 'string' && Object.hasOwn(lyricsStyles, value) ? value as LyricsStyle : 'blur' })
    use('lyrics.animation', value => { this.animation = typeof value === 'string' && Object.hasOwn(lyricsAnimations, value) ? value as LyricsAnimation : 'normal' })
    use('lyrics.view', value => { this.view = value === 'cover' || value === 'lyrics' ? value : 'both' })
  }

  /** Один раз из App: следит за текущим треком и грузит его текст. */
  init() {
    if (this.started) return
    this.started = true
    player.blendVocalsOf = (ref) => this.blendVocals(ref)
    void this.loadSettings()
    if (isTauri) {
      // фоновая перепроверка в Rust нашла синхронный текст вместо текста без времени (аудит п. 9)
      void listen<{ ref: string; snapshot: LyricsSnapshot }>('lyrics:upgraded', (e) =>
        this.upgrade(e.payload.ref, e.payload.snapshot),
      ).catch(() => {})
    }
    $effect.root(() => {
      $effect(() => { this.syncProfileSettings() })
      $effect(() => {
        const t = player.current
        void this.owner
        untrack(() => void this.loadFor(t))
      })
      $effect(() => {
        // предзагрузка следующего: текст готов к моменту переключения
        const next = player.upNext[0]
        const owner = this.owner
        void this.driftRevision
        this.nextVocals = undefined
        if (!next || !player.current) return
        let current = true
        const chosen = readEdition(owner, next.ref)
        untrack(() => void Promise.all([chosen?.lyrics ?? this.fetch(next), api.lyricsOffset(next.ref).catch(() => 0)])
          .then(([data, offset]) => {
            if (!current) return
            const corrected = data && align(data, readAlignment(alignmentKey(owner, next.ref, data)))
            const timing = vocalTimingOf(corrected, fromMs(offset), next.duration_ms)
            if (timing) this.nextVocals = { ref: next.ref, snapshot: { revision: ++this.vocalRevision, timing } }
          }).catch(() => {}))
        return () => { current = false }
      })
    })
  }

  private async loadSettings() {
    try {
      const [mode, size, style, animation, visible] = await Promise.all([
        api.getSetting<LyricsMode>('lyrics.mode'),
        api.getSetting<LyricsSize>('lyrics.size'),
        api.getSetting<LyricsStyle>('lyrics.style'),
        api.getSetting<LyricsAnimation>('lyrics.animation'),
        api.getSetting<LyricsViewMode>('lyrics.view'),
      ])
      if (!settings.hasProfileOverride('lyrics.mode') && (mode === 'words' || mode === 'lines')) this.mode = mode
      if (!settings.hasProfileOverride('lyrics.size') && size && lyricsSizes.includes(size)) this.size = size
      if (!settings.hasProfileOverride('lyrics.style') && style && style in lyricsStyles) this.style = style
      if (!settings.hasProfileOverride('lyrics.animation') && animation && animation in lyricsAnimations) this.animation = animation
      if (!settings.hasProfileOverride('lyrics.view') && (visible === 'both' || visible === 'cover' || visible === 'lyrics')) this.view = visible
    } catch {
      // вне приложения — значения по умолчанию
    }
  }

  private fetch(track: Track, refresh = false): Promise<Lyrics | null> {
    return this.lookup.get(track.ref, refresh, () => api.lyrics(track, refresh))
  }

  /** Фоновый поиск обновил SQLite. Запоздавший снимок не заменяет более свежий. */
  private upgrade(ref: string, snapshot: LyricsSnapshot) {
    const l = this.lookup.accept(ref, snapshot)
    const track = player.current
    if (l && !this.manual && this.ref === ref && track?.ref === ref) this.present(track, l)
  }

  private clearAttachments() {
    this.contentEpoch += 1
    this.notes = new Map()
    this.translation = null
    this.transliteration = null
    this.translating = false
  }

  private present(track: Track, l: Lyrics) {
    if (this.presented === l) return
    const same = sameTexts(this.presented, l)
    this.presented = l
    this.data = l
    this.lookupFailed = false
    this.status = 'ready'
    if (same) return
    this.clearAttachments()
    void this.loadNotes(track, l)
    // Транслитерация приходит тем же запросом, что и перевод.
    if (this.translateOn || this.translitOn) void this.translate(true)
  }

  chooseEdition(edition: Edition | null, ref: string, owner: string) {
    const track = player.current
    if (!track || track.ref !== ref || this.ref !== ref || this.owner !== owner) return false
    if (!saveEdition(owner, ref, edition)) {
      toast.show(t('Не удалось сохранить'))
      return false
    }
    this.loadEpoch++
    this.resetCheck()
    this.manual = edition
    this.loadedOwner = owner
    this.presented = null
    if (edition) this.present(track, edition.lyrics)
    else {
      this.data = null
      this.clearAttachments()
      this.status = 'idle'
      void this.loadFor(track)
    }
    return true
  }

  private async loadFor(track: Track | null, refresh = false) {
    const ref = track?.ref ?? null
    const changed = this.ref !== ref || this.owner !== this.loadedOwner
    if (!changed && !refresh && this.status !== 'idle') return
    const token = ++this.loadEpoch
    this.lookupFailed = false
    if (changed) {
      this.loadedOwner = this.owner
      this.manual = ref ? readEdition(this.owner, ref) : null
      this.offsetEpoch += 1
      if (!refresh) this.resetCheck()
      this.ref = ref
      this.presented = null
      this.data = null
      this.clearAttachments()
      this.offset = 0
      this.status = 'idle'
      if (ref !== null) {
        const revision = this.offsetEpoch
        void api.lyricsOffset(ref).then((ms) => {
          if (this.offsetEpoch === revision) this.offset = fromMs(ms)
        }).catch(() => {})
      }
    }
    if (!track || ref === null) return

    if (this.manual) {
      this.present(track, this.manual.lyrics)
      return
    }
    const retained = this.lookup.cached(ref)
    if (retained) this.present(track, retained)
    else if (!this.data) this.status = 'loading'

    let outcome: LyricsRefreshOutcome = 'error'
    try {
      const updated = refresh ? await this.lookup.get(ref, true, async () => {
        const snapshot = await api.lyrics(track, true)
        outcome = snapshot.refresh_outcome ?? 'error'
        return snapshot
      }) : await this.fetch(track)
      if (this.loadEpoch !== token || player.current?.ref !== ref) return
      if (updated) this.present(track, updated)
      else if (!this.data) {
        this.lookupFailed = refresh && outcome === 'error'
        this.status = 'none'
      }
    } catch {
      // Ошибка поиска не убирает текст с экрана.
      if (this.loadEpoch === token && player.current?.ref === ref && !this.data) {
        this.lookupFailed = true
        this.status = 'none'
      }
    }
    return this.loadEpoch === token && player.current?.ref === ref ? outcome : 'superseded'
  }

  /** Аннотации Genius к строкам — в фоне, после текста; нет на Genius — без кавычек. */
  private async loadNotes(t: Track, l: Lyrics) {
    const content = this.contentEpoch
    let anns = this.notesCache.get(t.ref)
    if (!anns) {
      try {
        anns = await api.lyricsAnnotations(t)
      } catch {
        return
      }
      // Поздний ответ не должен заменить свежие аннотации в кеше при возврате к треку.
      if (this.ref !== t.ref || this.contentEpoch !== content) return
      this.notesCache.set(t.ref, anns)
      if (this.notesCache.size > 30) this.notesCache.delete(this.notesCache.keys().next().value!)
    }
    this.notes = mapAnnotations(
      l.lines.map((x) => x.text),
      anns,
    )
  }

  /** Включить / выключить перевод текста на язык интерфейса. */
  toggleTranslate() {
    this.translateOn = !this.translateOn
    if (this.translateOn) void this.translate(false)
  }

  /** `quiet` — для следующего трека: без тоста «уже на этом языке». */
  private async translate(quiet: boolean) {
    const ref = this.ref
    const lines = this.data?.lines
    if (!ref || !lines?.length) return
    const to = lang()
    const texts = lines.map((x) => x.text)
    // Слова, а не только ref и язык: у трека может появиться другой текст той же длины.
    const key = JSON.stringify([ref, to, texts])
    const content = this.contentEpoch
    const request = ++this.translationEpoch
    const active = () => this.contentEpoch === content && this.translationEpoch === request && lang() === to
    const hit = this.trCache.get(key)
    if (hit) {
      this.translating = false
      this.translation = hit
      this.transliteration = this.tlCache.get(key) ?? null
      return
    }
    this.translating = true
    try {
      const own = await this.fromServer(ref, to, texts)
      if (!active()) return
      if (own) {
        if (own === 'same') {
          this.translation = null
          if (!quiet) toast.show(t('Текст уже на этом языке'))
          return
        }
        this.rememberTranslation(key, own.tr, own.translit)
        this.translation = own.tr
        this.transliteration = own.translit
        return
      }
      if (offline.on) {
        if (!quiet) toast.show(t('Нет доступа к сети: включён офлайн-режим'))
        return
      }
      const result = await api.lyricsTranslate(texts, to)
      if (!active()) return
      if (result.source === to) {
        this.translation = null
        if (!quiet) toast.show(t('Текст уже на этом языке'))
        return
      }
      this.rememberTranslation(key, result.lines)
      this.translation = result.lines
    } catch {
      if (active() && !quiet) toast.show(t('Перевод не удался, попробуй позже'))
    } finally {
      if (this.contentEpoch === content && this.translationEpoch === request) this.translating = false
    }
  }

  private rememberTranslation(key: string, translated: string[], translit?: (string | null)[]) {
    this.trCache.set(key, translated)
    if (translit) this.tlCache.set(key, translit)
    if (this.trCache.size > 30) {
      const old = this.trCache.keys().next().value!
      this.trCache.delete(old)
      this.tlCache.delete(old)
    }
  }

  /** Перевод с сервера Sonar; null — сервер недоступен (не вошли, выключен, сеть), `same` — переводить нечего. */
  private async fromServer(ref: string, to: string, texts: string[]) {
    if (this.manual || this.serverOff || !account.signedIn || !isTauri) return null
    const { sent, at } = compact(texts)
    if (!sent.length) return null
    try {
      const r = await api.lyricsTranslateServer(ref, to, sent)
      if (r.same) return 'same' as const
      return expand(r, at, texts.length)
    } catch (e) {
      if (String(e).includes('translate_off') || String(e).includes('Перевод на сервере выключен')) this.serverOff = true
      return null
    }
  }

  toggleTranslit() {
    this.translitOn = !this.translitOn
    if (this.translitOn && !this.transliteration) void this.translate(true)
  }

  /** Искать в источниках заново, не скрывая текущий текст. */
  private resetCheck() {
    this.checkEpoch++
    clearTimeout(this.clearCheck)
    this.checking = false
    this.checkResult = null
  }

  readonly retryDisabled = $derived(!!this.manual || !this.canCheck || this.checking ||
    (this.hasText && !!this.checkResult && this.checkResult !== 'error'))

  async reload() {
    const track = player.current
    if (!track || this.retryDisabled) return
    this.resetCheck()
    const token = this.checkEpoch
    this.checking = true
    const began = Date.now()
    const result = await this.loadFor(track, true)
    const remain = 300 - (Date.now() - began)
    if (remain > 0) await new Promise(resolve => setTimeout(resolve, remain))
    if (token !== this.checkEpoch || player.current?.ref !== track.ref) return
    this.checking = false
    if (!result || result === 'superseded') return
    this.checkResult = result
    this.clearCheck = setTimeout(() => {
      if (this.checkEpoch === token) this.checkResult = null
    }, 3000)
  }

  setOffset(sec: number) {
    const ref = this.ref
    if (!ref) return
    // Поздний ответ из базы не должен отменить ручной сдвиг или сброс на ноль.
    this.offsetEpoch += 1
    this.offset = clampOffset(sec)
    void api.setLyricsOffset(ref, toMs(this.offset)).catch(() => {})
  }

  setMode(m: LyricsMode) {
    if (settings.editProfileOverride('lyrics.mode', m)) return
    this.mode = m
    void api.setSetting('lyrics.mode', m).catch(() => {})
  }

  cycleSize() {
    this.setSize(lyricsSizes[(lyricsSizes.indexOf(this.size) + 1) % lyricsSizes.length])
  }

  setStyle(s: LyricsStyle) {
    if (settings.editProfileOverride('lyrics.style', s)) return
    this.style = s
    void api.setSetting('lyrics.style', s).catch(() => {})
  }

  setAnimation(a: LyricsAnimation) {
    if (settings.editProfileOverride('lyrics.animation', a)) return
    this.animation = a
    void api.setSetting('lyrics.animation', a).catch(() => {})
  }

  setView(v: LyricsViewMode) {
    if (settings.editProfileOverride('lyrics.view', v)) return
    this.view = v
    void api.setSetting('lyrics.view', v).catch(() => {})
  }

  cycleStyle() {
    const keys = Object.keys(lyricsStyles) as LyricsStyle[]
    this.setStyle(keys[(keys.indexOf(this.style) + 1) % keys.length])
  }

  cycleAnimation() {
    const keys = Object.keys(lyricsAnimations) as LyricsAnimation[]
    this.setAnimation(keys[(keys.indexOf(this.animation) + 1) % keys.length])
  }

  setSize(s: LyricsSize) {
    if (settings.editProfileOverride('lyrics.size', s)) return
    this.size = s
    void api.setSetting('lyrics.size', s).catch(() => {})
  }

  open() {
    const ref = player.current?.ref
    if (!ref || this.fullscreen) return
    moveCover('open',()=>this.fullscreen && player.current?.ref===ref)
    this.fullscreen = true
  }

  close() {
    const ref = player.current?.ref
    if (this.fullscreen && ref) moveCover('close',()=>!this.fullscreen && player.current?.ref===ref)
    this.fullscreen = false
  }
}

export const lyrics = new LyricsStore()
