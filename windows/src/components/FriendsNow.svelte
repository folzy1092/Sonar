<script lang="ts">
  // «Сейчас слушают друзья» на Главной (этап 4): кто что играет — по приватности каждого друга (`privacy.now_playing`).
  // Тап по карточке — включить тот же трек с той же секунды. Нет друзей или никто не играет — полоски нет вовсе.
  // Под карточкой — реакции на этот трек (PACK_2 §12, `ReactRow`).
  import Cover from './Cover.svelte'
  import ReactRow from './ReactRow.svelte'
  import { friends, NOW_EVERY_MS } from '../lib/friends.svelte'
  import { livePosition, type NowFriend } from '../lib/friends-core'
  import { player } from '../player/player.svelte'
  import { account } from '../lib/account.svelte'
  import { offline } from '../lib/offline.svelte'
  import { router } from '../app/router.svelte'
  import { cascade } from '../lib/cascade'
  import { t } from '../lib/i18n.svelte'
  import type { Track } from '../lib/api'

  $effect(() => {
    void friends.loadNow()
    const id = setInterval(() => document.visibilityState === 'visible' && void friends.loadNow(), NOW_EVERY_MS)
    return () => clearInterval(id)
  })

  // без входа и в офлайне полоски нет вовсе (и старых карточек прошлого аккаунта тоже)
  const playing = $derived(account.signedIn && !offline.on ? friends.now.filter((f) => f.now_playing) : [])

  async function join(f: NowFriend) {
    const np = f.now_playing
    if (!np) return
    const track: Track = {
      ref: np.ref,
      title: np.title,
      artist: np.artist,
      artists: [],
      album: null,
      duration_ms: np.duration_ms ?? 0,
      cover_url: np.cover_url,
      url: null,
      explicit: false,
      available: true,
    }
    await player.playList([track], 0, `friend:${f.user.username}`, f.user.display_name)
    // секунда — на момент, когда трек загрузился (поток грузится 1–3 с), как на iPhone
    player.seek(livePosition(np, friends.serverNow, Date.now() - friends.receivedAt))
  }
</script>

{#if playing.length}
  <section class="block friends-now">
    <div class="head">
      <h2>{t('Сейчас слушают друзья')}</h2>
      <button class="all" onclick={() => router.go('friends')}>{t('Все друзья')}</button>
    </div>
    <div class="row" use:cascade={playing.map((f) => f.user.username).join('|')}>
      {#each playing as f (f.user.username)}
        <div class="card">
          <button class="join press" onclick={() => join(f)} title={t('Слушать вместе с {name} с той же секунды', { name: f.user.display_name })}>
            <Cover url={f.now_playing?.cover_url ?? null} size={56} />
            <span class="meta">
              <b>{f.user.display_name}</b>
              <span>{f.now_playing?.title}</span>
              <small>{f.now_playing?.artist}</small>
            </span>
          </button>
          {#if f.now_playing}
            <ReactRow username={f.user.username} track={f.now_playing} />
          {/if}
        </div>
      {/each}
    </div>
  </section>
{/if}

<style>
  .head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: var(--sp-3);
    margin-bottom: var(--head-gap, var(--sp-3));
  }
  h2 {
    margin: 0;
    font-size: calc(var(--fs-sub) * var(--fs, 1));
  }
  .all {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
    transition: color var(--fast) var(--ease);
  }
  .all:hover {
    color: var(--text);
  }
  .row {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
    gap: var(--sp-3);
  }
  .card {
    display: grid;
    gap: var(--sp-1);
    padding: var(--sp-2);
    border-radius: var(--radius-m, 12px);
    background: var(--plate);
  }
  .join {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    min-width: 0;
    padding: var(--sp-1);
    margin: calc(-1 * var(--sp-1));
    border-radius: var(--radius-s);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .join:hover {
    background: var(--hover);
  }
  .meta {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .meta b,
  .meta span,
  .meta small {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .meta b {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--accent);
  }
  .meta small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
</style>
