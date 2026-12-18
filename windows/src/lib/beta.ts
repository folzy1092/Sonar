// Каналы обновлений ПК. Правило каналов — менять в обоих местах: ПК lib/beta.ts, iPhone Update/UpdateManifest.swift UpdateFeed.
// Какие каналы доступны, решает сервер: `build_channels` в ответе /me — от старшего к младшему, ровно один из вариантов
// ["dev","beta","release"] | ["beta","release"] | ["release"]. Клиент берёт выбранный в настройках канал и, как сервер,
// понижает его до самого высокого разрешённого. Источники (docs/UPDATE_CHANNELS.md): «Для всех» и «Бета» — сервер Sonar,
// «Только мне» (`dev`) — прямо GitHub Releases, сервер не нужен; список каналов хранится на устройстве до выхода.

export type Channel = 'dev' | 'beta' | 'release'

/** От старшего канала к младшему. */
const ORDER: readonly Channel[] = ['dev', 'beta', 'release']

const isChannel = (v: unknown): v is Channel => typeof v === 'string' && (ORDER as readonly string[]).includes(v)

/** Каналы, доступные аккаунту (dev → beta → release, без повторов). Нет поля, мусор, не вошёл — только релиз. */
export function allowedChannels(user: { build_channels?: unknown } | null | undefined): Channel[] {
  const raw = user?.build_channels
  if (!Array.isArray(raw)) return ['release']
  const known = ORDER.filter((c) => raw.includes(c))
  return known.length ? known : ['release']
}

/** Права на каналы: из `/me` (у вошедшего `user` — последний ответ сервера), а нет их там — из сохранённого на устройстве
 *  списка (`update.known_channels`, docs/UPDATE_CHANNELS.md), чтобы «Только мне» не пропадало, пока сервер Sonar лежит. */
export function knownRights(
  user: { build_channels?: unknown } | null | undefined,
  cached: unknown,
): { build_channels?: unknown } | null {
  if (Array.isArray(user?.build_channels)) return user
  if (Array.isArray(cached) && cached.length) return { build_channels: cached }
  return user ?? null
}

/** Что сохранить на устройстве из ответа `/me`: нормализованный список или `null`, если поля в ответе нет. */
export function channelsToRemember(user: { build_channels?: unknown } | null | undefined): Channel[] | null {
  return Array.isArray(user?.build_channels) ? allowedChannels(user) : null
}

/** Откуда сборка в канале: «Только мне» — прямо с GitHub, остальные — через сервер Sonar. */
export const channelSource = (c: Channel): 'github' | 'server' => (c === 'dev' ? 'github' : 'server')

/** Канал, по которому ходить за обновлением: выбранный в настройках, но не выше доступного. */
export function updateChannel(setting: unknown, user: { build_channels?: unknown } | null | undefined): Channel {
  const wanted: Channel = setting === 'dev' ? 'dev' : setting === 'beta' ? 'beta' : 'release'
  const allowed = allowedChannels(user)
  // первый из доступных, что не выше выбранного (доступные идут от старшего к младшему)
  return allowed.find((c) => ORDER.indexOf(c) >= ORDER.indexOf(wanted)) ?? 'release'
}

/** Переключатель канала в «О приложении» — только тем, у кого есть из чего выбирать. */
export const showChannelPicker = (user: { build_channels?: unknown } | null | undefined): boolean => allowedChannels(user).length > 1

/** Значение настройки `update.channel` для канала. */
export const channelSetting = (c: Channel): 'stable' | 'beta' | 'dev' => (c === 'release' ? 'stable' : c)
