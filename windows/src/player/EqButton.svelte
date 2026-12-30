<script lang="ts">
  // Кнопка эквалайзера в плеере и всплывашка (референс владельца 2026-11-16): сверху переключатель
  // «Эквалайзер», вкладки Улучшение / Жанры / Акценты / Мои с сеткой пресетов, ниже 12 вертикальных
  // ползунков со значением в дБ сверху и частотой снизу (тянуть мышью, колесо — ±0.5 дБ, двойной клик —
  // 0). Правки звучат сразу (пресет можно только послушать — удержать), «Сохранить» делает кривую общей для всех треков; закрыл без сохранения —
  // вернулась сохранённая. Включён и не ровный — кнопка подсвечена. Открывается и закрывается только кликом.
  import { headphones } from './headphones.svelte'
  import { tempo } from './tempo.svelte'
  import { spaceLabel, withSpaceReverb } from './space'
  import { gatedSpace, gatedReverb } from '../lib/subscription'
  import { mySubscription } from '../lib/my-subscription.svelte'
  import { settings } from '../lib/settings.svelte'
  import { player } from './player.svelte'
  import { onMount, tick } from 'svelte'
  import { boundsFor, watchMenuAnchor } from './anchored-menu'
  import Slider from '../components/settings/Slider.svelte'
  import { mixGains, startMix, type EqMix, type MixSide } from './eq-mix'
  import Icon from '../components/Icon.svelte'
  import { pop } from '../lib/motion'
  import { indicator } from '../lib/indicator'
  import { cascadeAll } from '../lib/cascade'
  import { holdPreview } from '../lib/hold-preview'
  import { t } from '../lib/i18n.svelte'
  import { communityEqLibrary } from '../lib/community-eq.svelte'
  import { settingsPanel } from '../pages/settings-section.svelte'
  import { toast } from '../lib/toast.svelte'
  import { DEVICE_PROFILES, type DeviceProfile } from './eq-devices.svelte'
  import { EQ_FREQS, EQ_GROUPS, EQ_MAX_DB, PRESET_GROUPS, eq, freqLabel, type EqGroup } from './eq.svelte'

  const devices = eq.devices
  let profiles = $state(false)
  let profile = $state<DeviceProfile>('phones')
  let replacing = $state(false)
  let forget = $state(false)
  const deviceName = (id: DeviceProfile) => id === 'phones' ? t('Наушники') : id === 'speaker' ? t('Колонка') : t('Машина')
  const writeError = () => toast.show(t('Не удалось сохранить профиль на этом ПК'))
  function toggleProfiles() {
    unpeek()
    cancelMix()
    profiles = !profiles
    profile = devices.active ?? devices.bound ?? 'phones'
    replacing = forget = false
  }
  function storeDevice() {
    if (devices.has(profile) && !replacing) { replacing = true; return }
    if (!devices.save(profile, eq.gains)) writeError()
    replacing = false
  }
  function bindDevice() {
    if (!devices.link(devices.bound === profile ? null : profile)) writeError()
  }
  function clearLinks() {
    if (!forget) { forget = true; return }
    if (!devices.unlinkAll()) writeError()
    forget = false
  }
  $effect(() => {
    void eq.revision
    void player.output.revision
    replacing = forget = false
  })

  let measured = $state(false)
  let side = $state<'dry' | 'wet' | null>(null)
  const normalizing = $derived(settings.get('audio.normalize'))
  const compensate = $derived(settings.get('audio.eq_headroom'))
  const source = $derived(eq.trackActive ? t('Для этого трека') : eq.session ? t('Сессия') :
    devices.active ? deviceName(devices.active) : t('Общий'))
  const presetLabel = $derived.by(() => {
    const preset = eq.presets.find(p => p.name === eq.activePreset)
    return preset ? (preset.builtin ? t(preset.name) : preset.name) : t('Свой')
  })
  const effects = $derived.by(() => {
    const sub = mySubscription()
    const space = gatedSpace(tempo.space, sub)
    const reverb = withSpaceReverb(gatedReverb(tempo.reverbOn, sub) ? tempo.reverb : 0, space)
    const pitch = player.roomSpeedLabel !== null ? 0 : tempo.semitones
    return [t('Скорость') + ' ' + player.speedTarget + '×', t('Питч') + ' ' + fmt(pitch),
      space ? spaceLabel(space) : '', reverb ? t('Реверберация') + ' ' + Math.round(reverb * 100) + '%' : '',
      headphones.active ? t('Коррекция наушников') : '',
      normalizing ? t('Нормализация громкости') : compensate && eq.enabled && side !== 'dry' && response?.peak ? t('Компенсация усиления') : '',
    ].filter(Boolean).join(' · ')
  })
  const response = $derived(eq.response)
  // АЧХ реальных фильтров: сохраняем логарифмическую шкалу частот и весь диапазон суммарного усиления.
  const chart = $derived.by(() => {
    if (!response?.hz.length || response.hz.length < 2) return null
    const lo = response.hz[0], hi = response.hz[response.hz.length - 1]
    if (!(lo > 0 && hi > lo)) return null
    const limit = Math.max(12, Math.ceil(Math.max(...Array.from(response.db, Math.abs)) / 6) * 6)
    const x = (f: number) => 28 + 264 * Math.log(f / lo) / Math.log(hi / lo)
    const y = (db: number) => 45 - 36 * db / limit
    const curve = Array.from(response.db, (db, i) => x(response.hz[i]).toFixed(1) + ',' + y(db).toFixed(1)).join(' ')
    const ticks = [32, 125, 500, 2000, 8000, 20000].filter(f => f >= lo && f <= hi)
    return { limit, x, y, curve, ticks }
  })
  $effect(() => {
    const meter = eq.monitor
    const revision = response
    const entry = player.entryIds[player.order[player.pos]] ?? player.current?.ref
    measured = false
    side = null
    if (!open || catalogAway || !eq.enabled || !meter || !revision || !player.playing || entry == null) return
    const timer = setTimeout(() => meter.read(value => measured = value), 160)
    return () => { clearTimeout(timer); meter.end() }
  })

  function compare(value: 'dry' | 'wet') {
    if (!measured || !eq.monitor) return
    if (side === value) return
    side = value
    eq.monitor.select(value)
  }

  let open = $state(false)
  let root: HTMLDivElement | undefined = $state()
  let group = $state<EqGroup>('enhance')
  let naming = $state(false)
  let newName = $state('')
  let justSaved = $state(false)
  let savedTimer: ReturnType<typeof setTimeout> | undefined
  let drag = $state<number | null>(null)
  let catalogAway = $state(false)
  let catalogButton = $state<HTMLButtonElement>()
  let opener = $state<HTMLButtonElement>()
  const shared = $derived(communityEqLibrary.saved)

  /** Подсветка кнопки: эквалайзер включён и кривая не ровная. */
  const active = $derived(eq.enabled && eq.gains.some((g) => Math.abs(g) >= 0.05))
  const list = $derived(group === 'mine' ? eq.userPresets : PRESET_GROUPS[group])
  const fmt = (v: number) => (v > 0 ? `+${v}` : String(v))

  /** Удержание пресета: пока держишь — звучит он, отпустил — вернулась прежняя кривая (не сохраняя). */
  let before: { gains: number[]; revision: number } | null = null
  function peek(gains: number[]) {
    before = { gains: $state.snapshot(eq.gains), revision: eq.revision }
    eq.set(gains)
  }
  function unpeek() {
    if (before?.revision === eq.revision) eq.set(before.gains)
    before = null
  }

  const mixSides = ['A', 'B'] as const
  const entry = $derived(player.entryIds[player.order[player.pos]] ?? player.current?.ref)
  let mix = $state<EqMix | null>(null)
  let mixButton = $state<HTMLButtonElement>()
  function toggleMix() {
    unpeek()
    if (mix) return cancelMix()
    profiles = naming = justSaved = false
    const preset = eq.presets.find(p => p.name === eq.activePreset)
    mix = startMix(eq.gains, preset ? (preset.builtin ? t(preset.name) : preset.name) : t('Текущая кривая'), eq.revision, entry)
  }
  function cancelMix() {
    if (!mix) return
    before = null
    if (mix.revision === eq.revision) eq.set(mix.original)
    mix = null
    mixButton?.focus({ preventScroll: true })
  }
  $effect(() => {
    if (mix && (mix.revision !== eq.revision || mix.entry !== entry)) cancelMix()
  })
  function balance(value: number, changed = false) {
    if (!mix || mix.revision !== eq.revision || mix.entry !== entry || (!changed && mix.amount === value)) return
    before = null
    mix.amount = value
    eq.set(mixGains(mix, value))
  }
  function listen(which: MixSide) {
    if (!mix) return
    mix.side = which
    balance(which === 'A' ? 0 : 100)
  }
  function pick(name: string, gains: number[]) {
    if (!mix) return eq.set(gains)
    mix[mix.side] = { name, gains: gains.slice() }
    balance(mix.side === 'A' ? 0 : 100, true)
  }

  let bounds = $state({ down: false, room: 0, width: 340, inset: -8, gap: 10 })
  // На узкой панели или с крупным шрифтом не сжимаем 12 подписей друг на друга.
  const bandColumns = $derived(bounds.width - 30 >= 12 * Math.max(24, 25 * (settings.get('appearance.font_size') / 16)) ? 12 : 6)
  function place() {
    if (root) bounds = boundsFor(root, 340)
  }
  $effect(() => {
    if (!open || catalogAway || !root) return
    return watchMenuAnchor(root, place)
  })

  function toggle() {
    if (open) return close()
    place()
    open = true
  }

  function close() {
    unpeek()
    cancelMix()
    open = false
    naming = profiles = false
    eq.discard()
  }

  function browseCommunity() {
    unpeek()
    catalogAway = true
    settingsPanel.showCommunityEq()
  }

  $effect(() => {
    if (!catalogAway || settingsPanel.open) return
    catalogAway = false
    place()
    void tick().then(() => catalogButton?.focus({ preventScroll: true }))
  })

  async function removeCommunity(id: string) {
    if (!communityEqLibrary.remove(id)) {
      toast.show(t('Не получилось удалить копию с этого ПК'))
      return
    }
    await tick()
    catalogButton?.focus({ preventScroll: true })
  }

  function onKey(e: KeyboardEvent) {
    if (e.key !== 'Escape' || !open || catalogAway) return
    e.stopPropagation()
    if (mix) return cancelMix()
    close()
    opener?.focus({ preventScroll: true })
  }

  function save() {
    if (mix && (mix.revision !== eq.revision || mix.entry !== entry)) return cancelMix()
    if (!eq.save()) return writeError()
    if (mix) {
      mix = null
      mixButton?.focus({ preventScroll: true })
    }
    justSaved = true
    clearTimeout(savedTimer)
    savedTimer = setTimeout(() => (justSaved = false), 1600)
  }

  function savePreset(e: SubmitEvent) {
    e.preventDefault()
    eq.addPreset(newName)
    newName = ''
    naming = false
  }

  /** Значение полосы по вертикали курсора над её дорожкой. */
  function dbAt(track: HTMLElement, clientY: number) {
    const r = track.getBoundingClientRect()
    const t = 1 - (clientY - r.top) / r.height
    return Math.round((t * 2 - 1) * EQ_MAX_DB * 2) / 2
  }

  function down_(e: PointerEvent, i: number) {
    const track = e.currentTarget as HTMLElement
    track.setPointerCapture(e.pointerId)
    drag = i
    eq.setBand(i, dbAt(track, e.clientY))
  }

  function move(e: PointerEvent, i: number) {
    if (drag === i) eq.setBand(i, dbAt(e.currentTarget as HTMLElement, e.clientY))
  }

  onMount(() => {
    const outside = (e: MouseEvent) => {
      if (open && !catalogAway && root && !root.contains(e.target as Node)) close()
    }
    const panel = root
    panel?.addEventListener('keydown', onKey)
    window.addEventListener('mousedown', outside, true)
    return () => {
      panel?.removeEventListener('keydown', onKey)
      window.removeEventListener('mousedown', outside, true)
      clearTimeout(savedTimer)
      if (catalogAway || open) close()
    }
  })
</script>

<div class="eq" bind:this={root}>
  <button class="icon-btn" class:active class:open bind:this={opener} aria-label={t('Эквалайзер')} title={t('Эквалайзер')} aria-haspopup="dialog" aria-expanded={open && !catalogAway} onclick={toggle}>
    <Icon name="adjustments" size={18} />
  </button>

  {#if open && !catalogAway}
    <div class="pop" class:down={bounds.down} style:max-height="{bounds.room}px" style:width="{bounds.width}px" style:right="{bounds.inset}px" style:--menu-gap="{bounds.gap}px" data-local-menu="eq" role="dialog" aria-label={t('Эквалайзер')} tabindex="0" in:pop={{ y: bounds.down ? -8 : 8 }} out:pop={{ y: bounds.down ? -8 : 8 }}>
      <div class="top">
      <button class="head" role="switch" aria-checked={eq.enabled} onclick={() => eq.setEnabled(!eq.enabled)}>
        <span class="ht"><b>{t('Эквалайзер')}</b><small>{eq.enabled && side !== 'dry' ? source : t('Без эквалайзера')}</small></span>
        <i class="switch" class:on={eq.enabled} aria-hidden="true"></i>
      </button>

        <button class="chip" aria-expanded={!!mix} class:on={!!mix} onclick={toggleMix} bind:this={mixButton}
          aria-label={t('Сравнить пресеты')} title={t('Сравнить пресеты')}>{t('Сравнить')}</button>
        <button class="chip shortcut" aria-expanded={profiles} class:on={profiles} onclick={toggleProfiles}>{t('Профили звука')}</button>
      </div>

      <div class="body" class:off={!eq.enabled}>
        {#if profiles}
          <div class="response profiles">
            <b>{t('Сейчас')} · {eq.enabled && side !== 'dry' ? source + ' · ' + presetLabel : t('Без эквалайзера')}</b>
            <small>{effects}</small>
            <div class="actions">
              {#if eq.trackMode}
                <button class="chip" onclick={() => eq.useTrackEq(!eq.trackActive)}>
                  {eq.trackActive ? t('Снять EQ трека') : t('Использовать EQ трека')}
                </button>
              {/if}
              <button class="chip" onclick={() => eq.useSession(!eq.session)}>
                {eq.session ? t('Снять EQ сессии') : t('Использовать до выхода')}
              </button>
            </div>
            {#if eq.trackMode || eq.session}
              <small>{t('Сначала действует EQ трека, затем сессии, затем устройства.')}</small>
            {/if}
            <b>{t('Устройство')} · {devices.active ? deviceName(devices.active) : t('Выключено')}</b>
          </div>
          <div class="devices">
            {#each DEVICE_PROFILES as id}
              <button class="chip" class:on={profile === id} aria-pressed={profile === id}
                onclick={() => { profile = id; replacing = forget = false }}>{deviceName(id)}</button>
            {/each}
          </div>
          <div class="response profiles">
            {#if !devices.ready}
              <small>{t('Профиль пока недоступен')}</small>
            {:else}
              <div class="actions">
                {#if devices.has(profile)}
                  <button class="chip" onclick={() => devices.select(devices.active === profile ? null : profile)}>
                    {devices.active === profile ? t('Выключить') : t('Включить')}
                  </button>
                {/if}
                <button class="chip" onclick={storeDevice}>{replacing ? t('Заменить профиль?') : t('Сохранить текущую кривую')}</button>
              </div>
              {#if devices.has(profile)}
                {#if devices.canLink}
                  <button class="chip" disabled={player.output.pending} onclick={bindDevice}>
                    {devices.bound === profile ? t('Отвязать от этого выхода') : t('Привязать к этому выходу')}
                  </button>
                  <small>{t('При выборе этого выхода профиль включится автоматически. Привязка хранится на этом ПК.')}</small>
                {:else}
                  <small>{t('Для привязки выбери конкретный выход в настройках звука.')}</small>
                {/if}
              {/if}
              {#if devices.linkedCount}
                <button class="chip" onclick={clearLinks}>{forget ? t('Удалить все привязки?') : t('Отвязать все выходы ({n})', { n: devices.linkedCount })}</button>
              {/if}
            {/if}
          </div>
        {:else}
        <div class="tabs" use:indicator={{ key: group, kind: 'pill' }}>
          {#each EQ_GROUPS as g (g.id)}
            <button class:on={group === g.id} aria-pressed={group === g.id} onclick={() => (group = g.id)}>{t(g.label)}</button>
          {/each}
        </div>

        {#if group === 'mine'}
          <div class="community-line">
            <h4>{t('Из сообщества')}</h4>
            {#if !mix}<button type="button" class="chip community-add" bind:this={catalogButton} onclick={browseCommunity}
              aria-label={t('Открыть пресеты сообщества')} title={t('Открыть пресеты сообщества')}>
              <Icon name="plus" size={16} />
            </button>{/if}
          </div>
          {#if shared.length}
            <div class="grid shared" use:cascadeAll>
              {#each shared as p (p.id)}
                <span class="chip" class:on={p.gains.every((g, i) => Math.abs(g - eq.gains[i]) < 0.05)}>
                  <button class="pick" title={p.author_display_name ? `${p.name} · ${p.author_display_name}` : p.name}
                    use:holdPreview={{ onhold: () => peek(p.gains), onrelease: unpeek }}
                    onclick={() => pick(p.name, p.gains)}>{p.name}</button>
                  <button class="del" type="button" aria-label={t('Удалить копию «{name}»', { name: p.name })}
                    title={t('Удалить')} onclick={() => removeCommunity(p.id)}><Icon name="x" size={11} /></button>
                </span>
              {/each}
            </div>
          {/if}
          <h4 class="personal-label">{t('Мои')}</h4>
        {/if}

        {#key group}
          <div class="grid" use:cascadeAll>
            {#each list as p (p.name)}
              <span class="chip" class:on={eq.activePreset === p.name}>
                <button
                  class="pick"
                  aria-pressed={eq.activePreset === p.name}
                  title={t('Удерживай, чтобы послушать, не применяя')}
                  use:holdPreview={{ onhold: () => peek(p.gains), onrelease: unpeek }}
                  onclick={() => pick(p.builtin ? t(p.name) : p.name, p.gains)}>{p.builtin ? t(p.name) : p.name}</button>
                {#if group === 'mine'}
                  <button class="del" aria-label={t('Удалить пресет «{name}»', { name: p.name })} title={t('Удалить')} onclick={() => eq.removePreset(p.name)}><Icon name="x" size={11} /></button>
                {/if}
              </span>
            {/each}
            {#if group === 'mine'}
              {#if naming}
                <form class="name" onsubmit={savePreset}>
                  <!-- svelte-ignore a11y_autofocus -->
                  <input bind:value={newName} placeholder={t('Название')} maxlength="24" autofocus />
                  <button type="submit" aria-label={t('Сохранить пресет')} disabled={!newName.trim()}><Icon name="check" size={14} /></button>
                </form>
              {:else}
                <button class="chip add" onclick={() => (naming = true)}><Icon name="plus" size={14} /> {t('Сохранить текущий')}</button>
              {/if}
              {#if !eq.userPresets.length && !naming}
                <p class="mine-hint">{t('Подвигай полосы и сохрани кривую, она появится здесь')}</p>
              {/if}
            {/if}
          </div>
        {/key}
        {/if}

        {#if mix}
          <div class="response">
            <small>{t('Выбери A или B, затем пресет')}</small>
            <div class="actions">
              {#each mixSides as which}
                <button class="chip" aria-pressed={mix.side === which} class:on={mix.side === which}
                  onclick={() => listen(which)}>{mix[which].name}</button>
              {/each}
            </div>
            <Slider title={t('Баланс')} value={mix.amount} min={0} max={100} unit="%" oninput={balance} onchange={balance} />
            <div class="actions">
              <button class="chip" onclick={cancelMix}>{t('Отмена')}</button>
              <button class="chip on" onclick={save}>{t('Сохранить смесь')}</button>
            </div>
          </div>
        {:else}
        <div class="bands" style:grid-template-columns="repeat({bandColumns}, minmax(0, 1fr))">
          {#each EQ_FREQS as f, i (f)}
            {@const g = eq.gains[i]}
            {@const unavailable = !!response && f >= response.rate / 2}
            <div class="band" class:unavailable>
              <span class="db" class:zero={Math.abs(g) < 0.05}>{fmt(g)}</span>
              <div
                class="track"
                class:drag={drag === i}
                aria-disabled={unavailable}
                role="slider"
                tabindex={unavailable ? -1 : 0}
                onkeydown={e => {
                  if (unavailable) return
                  const step = e.shiftKey ? 1 : 0.5
                  const keys: Record<string, number> = {ArrowUp:g+step,ArrowDown:g-step,ArrowRight:g+step,ArrowLeft:g-step,
                    Home:-EQ_MAX_DB,End:EQ_MAX_DB,Delete:0}
                  if (Object.hasOwn(keys,e.key)) { e.preventDefault(); e.stopPropagation(); eq.setBand(i,keys[e.key]) }
                }}
                aria-label={t('{f} Гц', { f: freqLabel(f) })}
                aria-valuenow={g}
                aria-valuemin={-EQ_MAX_DB}
                aria-valuemax={EQ_MAX_DB}
                onpointerdown={(e) => down_(e, i)}
                onpointermove={(e) => move(e, i)}
                onpointerup={() => (drag = null)}
                ondblclick={() => eq.setBand(i, 0)}
                onwheel={(e) => {
                  e.preventDefault()
                  eq.setBand(i, g + (e.deltaY < 0 ? 0.5 : -0.5))
                }}
              >
                <i class="mid"></i>
                <i class="fill" style:--from="{50}%" style:--to="{50 - (g / EQ_MAX_DB) * 50}%"></i>
                <span class="thumb" style:top="{50 - (g / EQ_MAX_DB) * 50}%"></span>
              </div>
              <span class="hz">{freqLabel(f)}</span>
            </div>
          {/each}
        </div>

        {/if}

        {#if eq.enabled && response}
          <div class="response">
            {#if chart}
              <svg class="curve" viewBox="0 0 300 102" role="img" aria-label={t('Суммарная кривая эквалайзера')}>
                {#each [chart.limit, 0, -chart.limit] as db}
                  <path d="M28 {chart.y(db)}H292" stroke="currentColor" opacity={db === 0 ? '.35' : '.17'}
                    stroke-dasharray={db === 0 ? undefined : '3 3'} />
                  <text x="2" y={chart.y(db) + 3} fill="currentColor" opacity=".65" font-size="9">{fmt(db)}</text>
                {/each}
                <polyline points={chart.curve} stroke="currentColor" stroke-width="1.8" fill="none" stroke-linecap="round" stroke-linejoin="round" />
                {#each chart.ticks as f (f)}
                  <text x={chart.x(f)} y="97" text-anchor="middle" fill="currentColor" opacity=".65" font-size="9">{freqLabel(f)}</text>
                {/each}
              </svg>
            {/if}
            <small>{t('Нужный запас')} {(Math.ceil(response.peak * 10) / 10).toFixed(1)} {t('дБ')} · {t('Расчёт для {rate} Гц', { rate: response.rate })}</small>
            {#if EQ_FREQS.some(f => f >= response!.rate / 2)}
              <small>{t('Недоступные полосы')} · {EQ_FREQS.filter(f => f >= response!.rate / 2).map(freqLabel).join(', ')} {t('Гц')}</small>
            {/if}
            <button class="head" role="switch" aria-checked={compensate} disabled={normalizing}
              onclick={() => settings.set('audio.eq_headroom', !compensate)}>
              <span class="ht">{t('Компенсация усиления')}
                {#if normalizing}<small>{t('Включена нормализация громкости')}</small>{/if}
              </span>
              <i class="switch" class:on={compensate && !normalizing} aria-hidden="true"></i>
            </button>
            <div class="tabs compare" role="group" aria-label={t('Сравнение при равной громкости')}>
              <button disabled={!measured} class:on={side==='dry'} aria-pressed={side==='dry'} onclick={() => compare('dry')}>{t('Без эквалайзера')}</button>
              <button disabled={!measured} class:on={side==='wet'} aria-pressed={side==='wet'} onclick={() => compare('wet')}>{t('С эквалайзером')}</button>
            </div>
            <small>{measured ? t('Сравнение при равной громкости') : t('Для сравнения нужен звук')}</small>
          </div>
        {/if}

        {#if !mix}
        <button class="save" class:on={justSaved && !eq.dirty} disabled={!eq.dirty && !justSaved} onclick={save}>
          {#key justSaved && !eq.dirty}
            <span class="lbl">{#if justSaved && !eq.dirty}<Icon name="check" size={15} /> {t('Сохранено')}{:else}{eq.trackActive ? t('Сохранить для этого трека') : eq.session ? t('Сохранить до выхода') : devices.active ? t('Сохранить в профиль «{name}»', {name: deviceName(devices.active)}) : t('Сохранить для всех треков')}{/if}</span>
          {/key}
        </button>
        {/if}
      </div>
    </div>
  {/if}
</div>

<style>
  .band.unavailable { opacity:.45; pointer-events:none }
  .response { display:grid; gap:6px; margin:10px 0; font-size:var(--fs-meta) }
  .profiles { overflow-wrap:anywhere; }
  .devices { display:flex; flex-wrap:wrap; gap:6px; }
  .devices button { flex:1 0 auto; max-width:100%; }
  .response .curve { width:100%; max-height:108px; display:block; }
  .response small { font-size:calc(12px * var(--fs, 1)); color:var(--text-2) }
  .response .compare { margin-top:0 }
  .response .compare button { white-space:normal; height:auto; min-height:32px; padding:4px }
  .response .compare button.on { background:var(--text); color:var(--on-text); border-radius:9px }
  .response button:disabled { opacity:.6 }
  .top, .actions { display:flex; gap:var(--sp-2); align-items:center; }
  .top { flex-wrap:wrap; }
  .top .head { flex:1 0 min-content; }
  .top .head b { white-space:nowrap; }
  button.chip { overflow-wrap:anywhere; }
  button.chip { padding:4px 6px; }
  .actions button { flex:1; }
  .shortcut { max-width:42%; }
  .eq {
    position: relative;
  }
  .icon-btn {
    display: grid;
    place-items: center;
    width: 32px;
    height: 32px;
    border-radius: 10px;
    color: var(--text-2);
    transition:
      color var(--normal) var(--ease),
      background var(--normal) var(--ease),
      box-shadow var(--normal) var(--ease);
  }
  .icon-btn:hover,
  .icon-btn.open {
    color: var(--text);
  }
  /* что-то настроено — кнопка мягко подсвечена (как у Liner) */
  .icon-btn.active {
    color: var(--text);
    background: color-mix(in srgb, var(--text) 14%, transparent);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--text) 10%, transparent);
  }
  .pop {
    position: absolute;
    bottom: calc(100% + var(--menu-gap));
    z-index: 20;
    padding: 14px;
    border-radius: 20px;
    background: color-mix(in srgb, var(--surface-1) 92%, var(--tint));
    border: 1px solid var(--border-strong);
    box-shadow: 0 22px 50px -12px rgba(0, 0, 0, 0.7);
    transform-origin: bottom right;
    overflow-y: auto;
    scrollbar-width: none;
  }
  .pop::-webkit-scrollbar { display: none; }
  .pop.down {
    top: calc(100% + var(--menu-gap));
    bottom: auto;
    transform-origin: top right;
  }
  .head {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
    text-align: left;
  }
  .ht {
    flex: 1;
    display: grid;
  }
  .ht b {
    font-size: calc(15px * var(--fs, 1));
  }
  .ht small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .switch {
    position: relative;
    flex: none;
    width: 40px;
    height: 24px;
    border-radius: 999px;
    background: var(--surface-3);
    transition: background var(--normal) var(--ease);
  }
  .switch::after {
    content: '';
    position: absolute;
    top: 3px;
    left: 3px;
    width: 18px;
    height: 18px;
    border-radius: 50%;
    background: var(--text-2);
    transition:
      transform var(--normal) var(--ease),
      background var(--normal) var(--ease);
  }
  .switch.on {
    background: color-mix(in srgb, var(--text) 45%, transparent);
  }
  .switch.on::after {
    transform: translateX(16px);
    background: var(--text);
  }
  .body {
    transition:
      opacity var(--normal) var(--ease),
      filter var(--normal) var(--ease);
  }
  .body.off {
    opacity: 0.4;
    filter: saturate(0.4);
  }
  .tabs {
    display: flex;
    gap: 4px;
    margin-top: 12px;
    padding: 3px;
    border-radius: 12px;
    border: 1px solid var(--card-line);
  }
  .tabs :global(.tab-ind.pill) {
    border-radius: 9px;
    background: var(--text);
  }
  .tabs button {
    flex: 1 1 auto;
    min-width: 0;
    min-height: 34px;
    padding: 4px 5px;
    border-radius: 9px;
    background: var(--plate);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    line-height: 1.2;
    overflow-wrap: anywhere;
    color: var(--text-2);
    transition: color var(--fast) var(--ease), background var(--fast) var(--ease);
  }
  .tabs button:hover:not(.on) {
    background: var(--hover);
    color: var(--text);
  }
  .tabs button.on {
    background: transparent;
    color: var(--on-text);
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 6px;
    margin-top: 10px;
  }
  .chip {
    position: relative;
    display: flex;
    align-items: center;
    justify-content: center;
    min-width: 0;
    height: 32px;
    border-radius: 10px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
    transition:
      background var(--normal) var(--ease),
      color var(--normal) var(--ease),
      border-color var(--normal) var(--ease);
  }
  .chip:hover {
    color: var(--text);
    background: var(--hover);
  }
  .chip.on {
    background: var(--text);
    border-color: var(--text);
    color: var(--on-text);
  }
  .chip:not(.add) {
    height: auto;
    min-height: 34px;
    box-shadow: none;
  }
  .pick {
    width: 100%;
    align-self: stretch;
    padding: 4px 6px;
    border-radius: inherit;
    line-height: 1.2;
    overflow-wrap: anywhere;
  }
  .del {
    position: absolute;
    top: -5px;
    right: -5px;
    display: grid;
    place-items: center;
    width: 17px;
    height: 17px;
    border-radius: 50%;
    background: var(--surface-3);
    color: var(--text-2);
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .chip:hover .del,
  .chip:focus-within .del {
    opacity: 1;
  }
  .community-line { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 12px; }
  .community-line h4, .personal-label { margin: 0; font-size: calc(12px * var(--fs, 1)); font-weight: 650; color: var(--text-2); }
  .personal-label { margin-top: 12px; }
  .shared { margin-top: 7px; }
  .community-add { width: 32px; }
  .community-add:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
  .chip.add {
    grid-column: 1 / -1;
    gap: 6px;
    border-style: dashed;
  }
  .mine-hint {
    grid-column: 1 / -1;
    margin: 2px 2px 0;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .name {
    display: flex;
    grid-column: 1 / -1;
    gap: 4px;
  }
  .name input {
    flex: 1;
    min-width: 0;
    height: 32px;
    padding: 0 10px;
    border-radius: 10px;
    border: 1px solid var(--border-strong);
    background: var(--surface-2);
    font-size: calc(12px * var(--fs, 1));
    outline: none;
  }
  .name button {
    display: grid;
    place-items: center;
    width: 32px;
    border-radius: 10px;
    background: var(--text);
    color: var(--on-text);
  }
  .name button:disabled {
    opacity: 0.4;
  }
  .bands {
    display: grid;
    gap: 12px 0;
    margin-top: 14px;
  }
  .band {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
  }
  .db {
    font-size: calc(10px * var(--fs, 1));
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    color: var(--text);
    transition: color var(--normal) var(--ease);
  }
  .db.zero {
    color: var(--text-3);
  }
  .track {
    position: relative;
    width: 20px;
    height: 120px;
    cursor: ns-resize;
    touch-action: none;
  }
  .track::before {
    content: '';
    position: absolute;
    left: 50%;
    top: 0;
    bottom: 0;
    width: 3px;
    translate: -50% 0;
    border-radius: 3px;
    background: var(--surface-3);
  }
  .mid {
    position: absolute;
    left: 50%;
    top: 50%;
    width: 9px;
    height: 1px;
    translate: -50% 0;
    background: var(--text-3);
  }
  .fill {
    position: absolute;
    left: 50%;
    width: 3px;
    translate: -50% 0;
    top: min(var(--from), var(--to));
    bottom: calc(100% - max(var(--from), var(--to)));
    border-radius: 3px;
    background: color-mix(in srgb, var(--text) 70%, transparent);
    transition:
      top 0.18s var(--ease),
      bottom 0.18s var(--ease);
  }
  .thumb {
    position: absolute;
    left: 50%;
    width: 16px;
    height: 10px;
    translate: -50% -50%;
    border-radius: 4px;
    background: var(--text);
    box-shadow: 0 2px 6px rgba(0, 0, 0, 0.45);
    transition:
      top 0.18s var(--ease),
      scale var(--fast) var(--ease);
  }
  .track:hover .thumb,
  .track.drag .thumb {
    scale: 1.15;
  }
  .track.drag .thumb,
  .track.drag .fill {
    transition: none;
  }
  .hz {
    font-size: calc(10px * var(--fs, 1));
    color: var(--text-3);
  }
  .save {
    display: grid;
    place-items: center;
    width: 100%;
    height: 36px;
    margin-top: 14px;
    border-radius: 12px;
    background: var(--text);
    color: var(--on-text);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    transition:
      background var(--normal) var(--ease),
      color var(--normal) var(--ease),
      opacity var(--normal) var(--ease),
      transform var(--fast) var(--ease);
  }
  .save:active:not(:disabled) {
    transform: scale(0.97);
  }
  .save.on {
    background: var(--surface-3);
    color: var(--text);
    opacity: 1;
  }
  .save:disabled {
    opacity: 0.4;
    cursor: default;
  }
  .lbl {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    animation: tab-in var(--normal) var(--ease);
  }
</style>
