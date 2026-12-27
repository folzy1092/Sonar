<script lang="ts" module>
  import { offline } from '../../lib/offline.svelte'
  /** Вид профиля (SETTINGS_NEXT «Профиль»): с ним шапка — та же карточка, что превью в настройках. */
  export type { ProfileLook } from '../../lib/profile-look'
</script>

<script lang="ts">
  // Страница публичного профиля — то, что гость увидит по ссылке `try-sonar.ru/@username`.
  // Рисует только `PublicProfile` (lib/public-profile.ts, тот же объект, что отдаст
  // `GET /public/users/{username}`), поэтому страница сайта `site/` повторяет эту раскладку один в один:
  // шапка (аватар, имя, @username · #номер · дата, «Открыть в Sonar») → «Сейчас слушает» → цифры
  // статистики → Любимые → плейлисты → чаще всего слушает. В приложении всё, что видно, нажимается (FIXES Э5в §1):
  // трек играет (очередь — его Любимые с этого трека), меню трека — как везде (`TrackRow`), плейлист открывается
  // (`shared` с параметром `@ник/id`), «Любимые» друга — отдельный список, исполнитель — его страница.
  // Кнопки «Открыть в Sonar» в приложении нет — она для гостей на сайте.
  import CountUp from '../../components/CountUp.svelte'
  import Icon from '../../components/Icon.svelte'
  import TrackRow from '../../components/TrackRow.svelte'
  import { errorText } from '../../lib/api'
  import type { ServerProfile } from '../../lib/friends-core'
  import { friends } from '../../lib/friends.svelte'
  import { toast } from '../../lib/toast.svelte'
  import { router } from '../../app/router.svelte'
  import { player } from '../../player/player.svelte'
  import AvatarImage from '../../components/AvatarImage.svelte'
  import ProfileArtist from './ProfileArtist.svelte'
  import { LikesPager } from './likes-pager.svelte'
  import DevBadge from '../../components/profile/DevBadge.svelte'
  import ProfileCard from '../../components/profile/ProfileCard.svelte'
  import TasteMatch, { type TasteBlock } from './TasteMatch.svelte'
  import type { ProfileLook } from '../../lib/profile-look'
  import { subscriptionOf } from '../../lib/subscription'
  import { deepBadgeText } from '../../lib/profile-badges'
  import { amDev, myPaidSubscription } from '../../lib/my-subscription.svelte'
  import { cascade } from '../../lib/cascade'
  import { dateLong, tracksText } from '../../lib/format'
  import { t, tn } from '../../lib/i18n.svelte'
  import { formatHours, hoursPluralCount, profileInitial, publicTrack, type PublicProfile } from '../../lib/public-profile'

  const MS_PER_HOUR = 3_600_000

  let {
    profile,
    loading,
    look = null,
    taste = null,
    own = false,
    preview,
  }: { profile: PublicProfile & Partial<ServerProfile>; loading: boolean; look?: ProfileLook | null; taste?: TasteBlock | null; own?: boolean; preview?: 'guest' | 'friend' } = $props()

  const initial = $derived(profileInitial(profile))
  // значок «Dev» (справа от строки @ника): свой — флаг аккаунта с сервера, чужой — по нику (`subscriptionOf`)
  const dev = $derived(own ? amDev() : subscriptionOf({ username: profile.username }).tier === 'dev')
  // значок подписки Sonar Deep у имени: свой профиль — по своей подписке, чужой — по `deep` с сервера (lib/profile-badges.ts)
  const deep = $derived(own && !preview ? deepBadgeText(myPaidSubscription()) : deepBadgeText(null, profile.deep === true))
  const since = $derived(profile.created_at ? dateLong(new Date(profile.created_at).toISOString().slice(0, 10)) : null)
  // Любимые: первые с профилем, остальные — «и ещё N» страницами (`GET /public/users/{ник}/likes`)
  // другой друг — список и «идёт загрузка» сбрасываются, запоздавший ответ прошлого профиля отбрасывается
  const pager = new LikesPager()
  $effect(() => {
    void profile.username
    void preview
    pager.reset()
    return () => pager.reset()
  })
  const liked = $derived([...(profile.likes?.tracks ?? []).map(publicTrack), ...pager.extra])
  const likesCount = $derived(profile.likes?.count ?? 0)
  const moreLikes = $derived(Math.max(0, likesCount - liked.length))
  const context = $derived(`profile:${profile.username ?? ''}`)
  const likesTitle = $derived(t('Любимые {name}', { name: profile.display_name || `@${profile.username ?? ''}` }))

  const playLiked = (i: number) => player.playList(liked, i, context, likesTitle)

  async function loadMore() {
    if (!profile.username) return
    try {
      await pager.more(profile.username, () => liked, (name, after) => preview ? friends.previewLikes(preview, after) : friends.likes(name, after))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  const openPlaylist = (id: string) => profile.username && router.go('shared', `@${profile.username}/${id}`)
  const morePlaylists = $derived(profile.playlist_count - profile.playlists.length)
  const recent = $derived(profile.now_playing ?? profile.last_played)
  const week = $derived((profile.top_tracks ?? []).map(publicTrack))
  const rhythm = $derived(profile.listening_rhythm ?? [])
  const maxMinutes = $derived(Math.max(1, ...rhythm))
  const empty = $derived(!loading && !profile.stats && !likesCount && !profile.playlist_count && !recent
    && !profile.friends?.users.length && !week.length && !profile.top_artists.length && !look?.showcase?.length)

  const loaded = (e: Event) => (e.currentTarget as HTMLElement).classList.add('loaded')
</script>

{#snippet cover(url: string | null, size: number)}
  <span class="cover" style:--size="{size}px">
    {#if url}<img src={offline.src(url)} alt="" loading="lazy" draggable="false" class="fade-img" onload={loaded} />{:else}<Icon name="music" size={Math.round(size / 2.4)} />{/if}
  </span>
{/snippet}

<article class="profile">
  {#if look}
    <div class="look">
      <ProfileCard name={profile.display_name} username={profile.username ?? ''} avatar={profile.avatar_url} {...look} {deep} />
    </div>
  {:else}
  <header class="hero">
    <span class="ava">
      <AvatarImage url={profile.avatar_url} size={148} lazy={false}><span class="initial">{initial}</span></AvatarImage>
    </span>
    <div class="who">
      <span class="kind">{t('Профиль Sonar')}</span>
      <span class="name-line">
        <h1>{profile.display_name || t('Без имени')}</h1>
        {#if deep}<DevBadge label={deep} hint={t('Подписка Sonar Deep')} size={13} />{/if}
      </span>
      <p class="handle">
        {#if profile.username}<span>@{profile.username}</span>{:else}<span class="muted">{t('без @username')}</span>{/if}
        {#if dev}<DevBadge size={10.5} />{/if}
        {#if profile.number !== null}<span>#{profile.number}</span>{/if}
        {#if since}<span>{t('в Sonar с {date}', { date: since })}</span>{/if}
      </p>
    </div>
  </header>
  {/if}

  {#if loading}
    <div class="skels" aria-hidden="true">
      <div class="skel stat-skel"></div>
      {#each { length: 4 } as _, i (i)}<div class="skel row-skel"></div>{/each}
    </div>
  {:else if empty}
    <div class="empty">
      <Icon name="user2" size={28} />
      <b>{t('Профиль пока пуст')}</b>
      <small>{own ? t('Лайкни треки и собери плейлисты — они появятся здесь') : t('В этом профиле пока нет открытых разделов.')}</small>
    </div>
  {:else}
    <div class="sections" use:cascade={loading}>
      {#if recent}
        {@const now = publicTrack(recent)}
        <button class="now" title={t('Слушать')} onclick={() => player.playList([now], 0, context, now.title)}>
          {@render cover(recent.cover_url, 56)}
          <span class="meta">
            <small class="label"><Icon name="waveform" size={14} />{profile.now_playing ? t('Сейчас слушает') : t('Последний трек в профиле')}</small>
            <b>{recent.title}</b>
            <small>{recent.artist}</small>
          </span>
          <Icon name="play" size={18} filled />
        </button>
      {/if}

      {#if taste}<TasteMatch {taste} profileArtists={profile.top_artists} />{/if}

      {#if profile.stats}
        <section class="stats">
          <div><b><CountUp value={profile.stats.plays} /></b><span>{t('Прослушивания')}</span></div>
          {#if profile.stats.total_ms < MS_PER_HOUR}
            {@const seconds = Math.round(profile.stats.total_ms / 1000)}
            <div>
              <b>{seconds < 60 ? t('{n} с', { n: seconds }) : t('{n} мин', { n: Math.floor(seconds / 60) })}</b>
              <span>{t('Длительность')}</span>
            </div>
          {:else}
            <div><b><CountUp value={profile.stats.total_ms / MS_PER_HOUR} format={formatHours} /></b><span>{tn(hoursPluralCount(profile.stats.total_ms / MS_PER_HOUR), ['час музыки', 'часа музыки', 'часов музыки'])}</span></div>
          {/if}
          <div><b><CountUp value={profile.stats.tracks} /></b><span>{t('Треки')}</span></div>
          <div><b><CountUp value={profile.stats.artists} /></b><span>{t('Артисты')}</span></div>
          {#if profile.stats.streak_days > 1}
            <div><b><CountUp value={profile.stats.streak_days} /></b><span>{tn(profile.stats.streak_days, ['день подряд', 'дня подряд', 'дней подряд'])}</span></div>
          {/if}
        </section>
      {/if}

      {#if rhythm.length && profile.now}
        <section>
          <h2><Icon name="waveform" size={18} />{t('Прослушивания по дням')}<small>{t('{n} мин', { n: rhythm.reduce((a, b) => a + b, 0) })}</small></h2>
          <div class="rhythm">
            {#each rhythm as minutes, i (i)}
              {@const day = dateLong(new Date(profile.now - (rhythm.length - 1 - i) * 86400000).toISOString().slice(0,10))}
              {@const note = day + ' · ' + t('{n} мин', { n: minutes })}
              <span role="img" aria-label={note} title={note} style:height={Math.max(3, minutes / maxMinutes * 100) + '%'} class:silent={!minutes}></span>
            {/each}
          </div>
        </section>
      {/if}
      {#if week.length}
        <section>
          <h2><Icon name="music" size={18} />{t('Топ недели')}</h2>
          <div class="list" use:cascade>
            {#each week as track, i (track.ref)}<TrackRow {track} onplay={() => player.playList(week, i, context, t('Топ недели'))} />{/each}
          </div>
        </section>
      {/if}

      {#if likesCount && !own && profile.username}
        <section>
          <button class="likes-card press" onclick={() => router.go('friend-likes', profile.username)}>
            <span class="likes-icon"><Icon name="heart" size={23} filled /></span>
            <span class="meta"><b>{likesTitle}</b><small>{tracksText(likesCount)}</small></span>
            <Icon name="chevronRight" size={16} />
          </button>
        </section>
      {:else if likesCount}
        <section>
          <h2><Icon name="heart" size={18} filled />{t('Любимые')}<small>{tracksText(likesCount)}</small></h2>
          <div class="list" use:cascade>
            {#each liked as track, i (track.ref)}<TrackRow {track} onplay={() => playLiked(i)} />{/each}
          </div>
          {#if moreLikes > 0 && !pager.done && profile.username}
            <button class="more" disabled={pager.busy} onclick={loadMore}>{t('и ещё {n}', { n: tracksText(moreLikes) })}</button>
          {/if}
        </section>
      {/if}

      {#if profile.playlist_count}
        <section>
          <h2><Icon name="playlist" size={18} />{t('Плейлисты')}<small>{profile.playlist_count}</small></h2>
          <ul class="grid" use:cascade>
            {#each profile.playlists as pl (pl.id)}
              <li><button class="card" onclick={() => openPlaylist(pl.id)}>
                <span class="collage" class:four={pl.covers.length >= 4}>
                  {#if pl.covers.length >= 4}
                    {#each pl.covers as url, i (i)}<img src={offline.src(url)} alt="" loading="lazy" draggable="false" class="fade-img" onload={loaded} />{/each}
                  {:else if pl.covers[0]}
                    <img src={offline.src(pl.covers[0])} alt="" loading="lazy" draggable="false" class="fade-img" onload={loaded} />
                  {:else}
                    <Icon name="playlist" size={28} />
                  {/if}
                </span>
                <b>{pl.name}</b>
                <small>{tracksText(pl.track_count)}</small>
              </button></li>
            {/each}
          </ul>
          {#if morePlaylists > 0}<p class="more-note">{t('и ещё {n}', { n: `${morePlaylists} ${tn(morePlaylists, ['плейлист', 'плейлиста', 'плейлистов'])}` })}</p>{/if}
        </section>
      {/if}

      {#if profile.top_artists.length}
        <section>
          <h2><Icon name="user" size={18} />{t('Чаще всего слушает')}</h2>
          <ul class="artists" use:cascade>
            {#each profile.top_artists as artist (artist.name)}
              <li><ProfileArtist {artist} showPlays /></li>
            {/each}
          </ul>
        </section>
      {/if}
    </div>
  {/if}
    {#if profile.friends?.users.length}
      <section class="friends">
        <h2>{t('Друзья')} <span>{profile.friends.count}</span></h2>
        <div class="faces">
          {#each profile.friends.users as f (f.username)}
            <button class="face" title={f.display_name || f.username} aria-label={f.display_name || f.username} onclick={() => router.go('user', f.username)}>
              <AvatarImage url={f.avatar_url} size={48}><span>{[...(f.display_name.trim() || f.username)][0]?.toUpperCase()}</span></AvatarImage>
            </button>
          {/each}
        </div>
      </section>
    {/if}
</article>

<style>
  .rhythm {
    display: flex;
    height: 72px;
    gap: 3px;
    align-items: flex-end;
  }
  .rhythm span {
    flex: 1;
    background: var(--accent);
    border-radius: 3px;
  }
  .rhythm .silent { background: var(--text-3); }
  .friends h2 {
    display: flex;
    gap: var(--sp-2);
    align-items: baseline;
    margin: 0 0 var(--sp-3);
    font-size: calc(var(--fs-sub) * var(--fs, 1));
  }
  .friends h2 span {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .faces {
    display: flex;
    flex-wrap: wrap;
    gap: var(--sp-2);
  }
  .face {
    width: var(--ctl-l);
    height: var(--ctl-l);
    border-radius: 50%;
    overflow: hidden;
    background: var(--plate);
    display: grid;
    place-items: center;
    font-weight: 700;
    color: var(--text-2);
  }

  .profile {
    display: flex;
    flex-direction: column;
    gap: 26px;
  }
  .look {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .hero {
    display: flex;
    align-items: flex-end;
    gap: 24px;
  }
  .ava {
    display: grid;
    place-items: center;
    width: 148px;
    height: 148px;
    flex-shrink: 0;
    border-radius: 50%;
    overflow: hidden;
    background: var(--surface-3);
    box-shadow: 0 10px 34px rgb(0 0 0 / 0.28);
  }
  .initial {
    font-size: 60px;
    font-weight: 700;
    color: var(--text-2);
  }
  .who {
    display: flex;
    flex-direction: column;
    gap: 6px;
    min-width: 0;
  }
  .kind {
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-3);
  }
  .name-line {
    display: flex;
    align-items: center;
    gap: 12px;
    min-width: 0;
  }
  h1 {
    min-width: 0;
    margin: 0;
    font-size: calc(40px * var(--fs, 1));
    line-height: 1.1;
    /* overflow: hidden режет хвосты g, y, р при плотной строке — запас снизу под хвосты */
    padding-bottom: 0.12em;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .handle {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px 12px;
    margin: 0;
    color: var(--text-2);
    font-size: calc(14px * var(--fs, 1));
  }
  .muted {
    color: var(--text-3);
  }
  .sections {
    display: flex;
    flex-direction: column;
    gap: 26px;
  }
  section {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  h2 {
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0;
    font-size: calc(18px * var(--fs, 1));
  }
  h2 small {
    margin-left: 4px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 500;
    color: var(--text-3);
  }
  .likes-card {
    display: flex;
    align-items: center;
    width: 100%;
    gap: var(--sp-3);
    padding: var(--sp-3);
    text-align: left;
    background: var(--plate);
    border: 1px solid var(--card-line);
    border-radius: var(--radius-l);
    color: var(--text);
    box-shadow: var(--sheen);
  }
  .likes-card:hover { background: var(--hover); }
  .likes-icon {
    flex: none;
    display: grid;
    place-items: center;
    width: 48px;
    height: 48px;
    border-radius: var(--radius-m);
    background: var(--surface-3);
    color: var(--accent);
  }
  .now {
    display: flex;
    flex-direction: row;
    align-items: center;
    width: 100%;
    text-align: left;
    color: inherit;
    cursor: pointer;
    transition: background var(--fast) var(--ease);
    gap: 14px;
    padding: 12px 16px;
    border-radius: var(--radius-l);
    border: 1px solid var(--card-line);
    background: var(--plate);
    box-shadow: var(--sheen);
  }
  .label {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    color: var(--accent) !important;
    font-weight: 600;
  }
  .stats {
    flex-direction: row;
    flex-wrap: wrap;
    gap: 12px;
  }
  .stats div {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 120px;
    padding: 14px 18px;
    border-radius: var(--radius-l);
    border: 1px solid var(--card-line);
    background: var(--plate);
    box-shadow: var(--sheen);
  }
  .stats b {
    font-size: calc(24px * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }
  .stats span {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .now:hover {
    background: var(--hover);
  }
  .now :global(svg:last-child) {
    color: var(--text-3);
  }
  .list,
  .grid,
  .artists {
    margin: 0;
    padding: 0;
    list-style: none;
  }
  .cover {
    display: grid;
    place-items: center;
    width: var(--size);
    height: var(--size);
    flex-shrink: 0;
    border-radius: 8px;
    overflow: hidden;
    background: var(--surface-3);
    color: var(--text-3);
  }
  .cover img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .meta {
    display: flex;
    flex-direction: column;
    min-width: 0;
    flex: 1;
  }
  .meta b,
  .meta small,
  .card b,
  .card small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta b {
    font-size: calc(14px * var(--fs, 1));
    font-weight: 600;
  }
  .meta small,
  .card small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .more-note {
    margin: 0 8px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .more {
    align-self: flex-start;
    margin: 0 8px;
    padding: 6px 12px;
    border-radius: 999px;
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
    background: var(--plate);
    transition: background var(--fast) var(--ease);
  }
  .more:hover:not(:disabled) {
    background: var(--hover);
  }
  .more:disabled {
    opacity: 0.6;
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
    gap: 18px;
  }
  .card {
    display: flex;
    flex-direction: column;
    gap: 4px;
    width: 100%;
    min-width: 0;
    text-align: left;
    color: inherit;
    cursor: pointer;
  }
  .collage {
    display: grid;
    place-items: center;
    aspect-ratio: 1;
    border-radius: var(--radius-l);
    overflow: hidden;
    background: var(--surface-3);
    color: var(--text-3);
    margin-bottom: 6px;
    transition: transform var(--normal) var(--ease);
  }
  .card:hover .collage {
    transform: translateY(-2px);
  }
  .collage.four {
    grid-template-columns: 1fr 1fr;
    grid-template-rows: 1fr 1fr;
  }
  .collage img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .artists {
    display: flex;
    flex-wrap: wrap;
    gap: 20px;
  }
  .empty {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
    padding: 40px 0;
    color: var(--text-3);
    text-align: center;
    animation: tab-in var(--normal) var(--ease);
  }
  .empty b {
    color: var(--text);
  }
  .skels {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .stat-skel {
    height: 72px;
    margin-bottom: 14px;
    border-radius: var(--radius-l);
  }
  .row-skel {
    height: 44px;
    border-radius: var(--radius-m);
  }
</style>
