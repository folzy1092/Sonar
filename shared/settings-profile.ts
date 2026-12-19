// Публичные предпочтения. Только значения из перечислений, никаких произвольных строк, путей или идентификаторов.
export const fields = {
  mode: ['own','fun','calm','sad','hard','night','sleep','popular','focus','fresh'],
  discovery: ['low','medium','high'], language: ['any','en','ru'], genre: ['any','rap'],
  lyricsSize: ['S','M','L','XL'], lyricsMode: ['words','lines'],
  lyricsStyle: ['normal','scale','blur','cinema','shift'], animations: ['on','off'],
  pitchLinked: ['on','off'],
} as const
export type Field = keyof typeof fields
export type Platform = 'ios' | 'android' | 'windows'
export const fieldSet = (p: Platform): readonly Field[] => p === 'android'
  ? ['mode','discovery','language','genre','pitchLinked']
  : ['mode','discovery','language','genre','lyricsSize','lyricsMode','lyricsStyle','animations']
export type Profile = { platform: Platform; values: Partial<Record<Field,string>> }
export function parseProfile(raw: string, required?: Platform): Profile | null {
  if (!raw || raw.length > 2048 || /[^A-Za-z0-9.=~]/.test(raw)) return null
  const parts = raw.split('.')
  if (parts.length !== 3 || parts[0] !== 'v1') return null
  const p = parts[1]
  if ((p !== 'ios' && p !== 'android' && p !== 'windows') || (required && required !== p)) return null
  const values: Profile['values'] = {}
  for (const pair of parts[2].split('~')) {
    const kv = pair.split('=')
    const key = kv[0] as Field
    if (kv.length !== 2 || !fieldSet(p).includes(key) || Object.hasOwn(values,key)
      || !(fields[key] as readonly string[]).includes(kv[1])) return null
    values[key] = kv[1]
  }
  return {platform:p,values}
}
export function encodeProfile(p: Profile): string {
  const raw = 'v1.' + p.platform + '.' + Object.entries(p.values).map(([k,v])=>k+'='+v).join('~')
  if (!parseProfile(raw,p.platform)) throw new Error('Invalid settings profile')
  return raw
}
export function fileProfile(raw: string, p: Platform) { return parseProfile(raw.replace(/\r?\n$/, ''),p) }
export const shareURL = (p: Profile) => 'https://try-sonar.ru/settings-share/#' + encodeProfile(p)
