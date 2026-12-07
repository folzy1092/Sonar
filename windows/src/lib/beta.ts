// Каналы обновлений ПК. Правило каналов — менять в обоих местах: ПК lib/beta.ts, iPhone Update/UpdateManifest.swift UpdateFeed.
// Какие каналы доступны, решает сервер: `build_channels` в ответе /me — от старшего к младшему, ровно один из вариантов
// ["dev","beta","release"] | ["beta","release"] | ["release"]. Клиент берёт выбранный в настройках канал и, как сервер,
// понижает его до самого высокого разрешённого. Релиз всем доступен всегда (берётся только с сайта).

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
