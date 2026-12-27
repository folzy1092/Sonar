<script lang="ts">
  // Аккаунт → Приватность (решение владельца 2026-11-18): что гость видит по ссылке на профиль.
  // Скрытое не попадает в `PublicProfile` вовсе (lib/public-profile.ts); сервер потом — по тем же ключам.
  import Group from '../../components/settings/Group.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import Icon from '../../components/Icon.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { privateSession } from '../../lib/private-session.svelte'
  import { t, tn } from '../../lib/i18n.svelte'
  import { audienceOf } from '../../lib/public-profile'
  import { router } from '../../app/router.svelte'
  import { settingsPanel } from '../settings-section.svelte'

  const audiences = $derived([
    { id: 'everyone' as const, label: t('Все') },
    { id: 'friends' as const, label: t('Друзья') },
    { id: 'nobody' as const, label: t('Никто') },
  ])
  const rows = [
    { key: 'privacy.playlists', title: 'Плейлисты', hint: 'Все плейлисты разом; один — «Скрыть от других» в его меню' },
    { key: 'privacy.likes', title: 'Любимые', hint: 'Треки с лайком' },
    { key: 'privacy.now_playing', title: 'Что играет сейчас', hint: 'Трек, который звучит сейчас, а на паузе — последний' },
    { key: 'privacy.stats', title: 'Статистика', hint: 'Прослушивания, часы и любимые артисты' },
    { key: 'privacy.friends', title: 'Друзья', hint: 'Список друзей и сколько их' },
  ] as const
  const presence = [
    { key: 'privacy.online', title: 'В сети', hint: 'Онлайн ли я и когда был в Sonar' },
    { key: 'privacy.device', title: 'Устройство', hint: 'С компьютера или телефона играю' },
  ] as const
  const social = [
    // писать — только друзьям (антиспам, ROADMAP «Личные сообщения»): «Все» здесь нет
    { key: 'privacy.messages', title: 'Кто может писать мне', hint: 'Личные сообщения и треки от других', friendsOnly: true },
    { key: 'privacy.room_invites', title: 'Кто может звать в комнату', hint: 'Приглашения слушать вместе', friendsOnly: false },
    { key: 'privacy.room_visible', title: 'Кто видит мою комнату', hint: 'Можно зайти без приглашения', friendsOnly: false },
  ] as const
  const hiddenCount = $derived((settings.get('privacy.hidden_playlists') ?? []).length)

  function preview() {
    settingsPanel.close()
    router.go('profile')
  }
</script>

<Group title={t('Приватный сеанс')} hint={t('Только на этом ПК, до выключения режима или выхода из аккаунта. При закрытии приложения режим выключится.')}>
  <Switch
    title={t('Скрывать прослушивание')}
    hint={t('Sonar не считает прослушивания и не сохраняет очередь. Новые треки не видны в профиле, Discord, OBS и на пульте. В профиле может остаться прошлый трек.')}
    on={privateSession.active}
    onchange={(on) => privateSession.set(on)}
  />
  <p class="note">{t('Комнаты, лайки, музыкальные сервисы и системный плеер работают как обычно. После выключения учёт возобновится со следующего трека.')}</p>
</Group>

<Group title={t('Друзья')} hint={t('Кто может звать в друзья, что видят друзья в «Сейчас слушают друзья»')}>
  <Choice
    title={t('Кто может добавить в друзья')}
    hint={t('Остальные не смогут отправить заявку')}
    value={settings.get('privacy.friend_requests')}
    options={[
      { id: 'everyone' as const, label: t('Все') },
      { id: 'fof' as const, label: t('Друзья друзей') },
      { id: 'nobody' as const, label: t('Никто') },
    ]}
    onchange={(v) => settings.set('privacy.friend_requests', v)}
  />
  {#each presence as r (r.key)}
    <!-- видят только друзья (`/friends/now` отдаётся друзьям), поэтому «Все» = «Друзья» — его нет -->
    <Choice
      title={t(r.title)}
      hint={t(r.hint)}
      value={audienceOf(settings.get(r.key)) === 'nobody' ? 'nobody' : 'friends'}
      options={audiences.filter((a) => a.id !== 'everyone')}
      onchange={(v) => settings.set(r.key, v)}
    />
  {/each}
  <Choice
    title={t('Кто может кинуть трек в очередь')}
    hint={t('В комнате и из сообщений')}
    value={settings.get('privacy.queue_add') === 'nobody' ? 'nobody' : 'friends'}
    options={audiences.filter((a) => a.id !== 'everyone')}
    onchange={(v) => settings.set('privacy.queue_add', v)}
  />
  <button class="link-row" onclick={() => (settingsPanel.close(), router.go('friends'))}>{t('Открыть друзей')}</button>
</Group>

<Group title={t('Комнаты и сообщения')} hint={t('Кто может писать, звать в комнату и видит её')}>
  {#each social as r (r.key)}
    <Choice
      title={t(r.title)}
      hint={t(r.hint)}
      value={r.friendsOnly && audienceOf(settings.get(r.key)) === 'everyone' ? 'friends' : audienceOf(settings.get(r.key))}
      options={r.friendsOnly ? audiences.filter((a) => a.id !== 'everyone') : audiences}
      onchange={(v) => settings.set(r.key, v)}
    />
  {/each}
  <button class="link-row" onclick={() => (settingsPanel.close(), router.go('social'))}>{t('Как это будет выглядеть')}</button>
</Group>

<Group title={t('Профиль')} hint={t('Кто что видит по ссылке на твой профиль')}>
  {#each rows as r (r.key)}
    <Choice
      title={t(r.title)}
      hint={t(r.hint)}
      value={audienceOf(settings.get(r.key))}
      options={audiences}
      onchange={(v) => settings.set(r.key, v)}
    />
  {/each}
  {#if hiddenCount}
    <p class="note">
      {tn(hiddenCount, ['{n} плейлист скрыт ото всех', '{n} плейлиста скрыты ото всех', '{n} плейлистов скрыты ото всех']).replace('{n}', String(hiddenCount))}
      <button class="link" onclick={() => settings.set('privacy.hidden_playlists', [])}>{t('Открыть все')}</button>
    </p>
  {/if}
</Group>

<Group title={t('Данные для улучшения')}>
  <Switch
    title={t('Помогать улучшать Sonar Mix и сведение')}
    hint={t('Раз в сутки — обезличенная сводка: без названий треков, логина и IP')}
    on={settings.get('privacy.improve_mix')}
    onchange={(v) => settings.set('privacy.improve_mix', v)}
  />
  <Switch
    title={t('Статистика запусков и сбоев')}
    hint={t('Уходят версия и сборка Sonar, платформа, версия ОС, исход запуска и отпечаток сбоя. Сообщения, пути и треки не уходят. По умолчанию выключено')}
    on={settings.get('system.reliability_consent')}
    onchange={(v) => settings.set('system.reliability_consent', v)}
  />
</Group>

<button class="see press" onclick={preview}>
  <Icon name="eye" size={16} />{t('Как видят мой профиль')}
</button>

<style>
  .note {
    margin: 4px 0 0;
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
  }
  .link {
    margin-left: 6px;
    color: var(--accent);
    font-weight: 600;
  }
  .link:hover {
    text-decoration: underline;
  }
  .link-row {
    align-self: flex-start;
    margin-top: 4px;
    color: var(--accent);
    font-weight: 600;
    font-size: calc(13px * var(--fs, 1));
  }
  .link-row:hover {
    text-decoration: underline;
  }
  .see {
    display: inline-flex;
    align-items: center;
    align-self: flex-start;
    gap: 8px;
    height: 36px;
    margin-top: 8px;
    padding: 0 16px;
    border-radius: 10px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    transition:
      filter var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .see:hover {
    filter: brightness(1.08);
  }
  .see:active {
    transform: scale(0.97);
  }
</style>
