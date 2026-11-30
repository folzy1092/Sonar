// Коррекция наушников в приложении (docs/PACK_2.md §2): настройка `audio.headphones` (модель и фильтры, только это
// устройство) + `audio.headphones_on`, ступень `HeadphoneStage` в цепочке плеера до своего эквалайзера, удержание —
// прослушать без коррекции. Поиск и фильтры — у сервера (`api.eqHeadphones` / `api.eqHeadphone`).
import { api } from '../lib/api'
import { t } from '../lib/i18n.svelte'
import { settings } from '../lib/settings.svelte'
import { parseProfile, type HeadphoneHit, type HeadphoneProfile, type HeadphoneStage } from './headphones'

class Headphones {
  /** Удержание «прослушать без коррекции». */
  preview = $state(false)
  private stage: HeadphoneStage | null = null
  private started = false

  readonly profile = $derived<HeadphoneProfile | null>(parseProfile(settings.get('audio.headphones')))
  readonly on = $derived(settings.get('audio.headphones_on'))
  /** Коррекция звучит прямо сейчас. */
  readonly active = $derived(!!this.profile && this.on && !this.preview)

  /** Плеер собрал цепочку звука — ступень подключена, дальше следим за настройкой. */
  attach(stage: HeadphoneStage) {
    this.stage = stage
    stage.apply(this.profile, this.active)
    if (this.started) return
    this.started = true
    $effect.root(() => {
      $effect(() => {
        const p = this.profile
        const on = this.active
        this.stage?.apply(p, on)
      })
    })
  }

  async search(q: string): Promise<HeadphoneHit[]> {
    if (!q.trim()) return []
    return (await api.eqHeadphones(q)).items
  }

  /** Выбрать модель: фильтры с сервера, коррекция включается. Ответ не разобрался — ошибка, настройка прежняя. */
  async choose(hit: HeadphoneHit): Promise<HeadphoneProfile> {
    const p = parseProfile(await api.eqHeadphone(hit.id))
    if (!p) throw new Error(t('Коррекция для этой модели не разобралась'))
    settings.set('audio.headphones', p)
    settings.set('audio.headphones_on', true)
    return p
  }

  clear() {
    settings.set('audio.headphones', null)
  }
}

export const headphones = new Headphones()
