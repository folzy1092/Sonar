import type { Track } from './api'
import type { ImportHead } from './import'

export const APPLE_XML_MAX_BYTES = 2 * 1024 * 1024
export const APPLE_XML_MAX_ROWS = 2000
export const appleFileSource = (s: string) => /^local-import:(?:apple-xml|vk-json|deezer-json):[a-f0-9]{64}$/.test(s)
export interface FileList { title: string; rows: (Track | null)[]; provider?: "vk" | "deezer" }
export type FileSource = { head: ImportHead; tracks: Track[] }
const INVALID = 'Нужен XML плейлиста из Apple Music или iTunes.'
const LIMIT = 'Файл превышает лимит: 2 МБ или 2000 треков.'
const fail = (): never => { throw Error(INVALID) }
const limit = (): never => { throw Error(LIMIT) }
const idPattern = /^[1-9][0-9]{0,18}$/

function entries(el:Element|undefined): Map<string,Element> {
  if (!el || el.tagName !== 'dict') return fail()
  const result=new Map<string,Element>(), children=el.children
  if(children.length%2) return fail()
  for(let i=0;i<children.length;i+=2){
    const key=children[i]
    if(key.tagName !== 'key' || key.childElementCount || !key.textContent || key.textContent.length>1024 || result.has(key.textContent)) return fail()
    result.set(key.textContent,children[i+1])
  }
  return result
}
function field(fields:Map<string,Element>,name:string,type:string): string {
  const node=fields.get(name)
  if(!node) return ''
  if(node.tagName!==type || node.childElementCount) return fail()
  const value=node.textContent.trim()
  if(value.length>1024 || /[\u0000-\u0008\u000b\u000c\u000e-\u001f]/.test(value)) return fail()
  return value
}
function array(el:Element|undefined){if(el?.tagName!=='array')return fail();return el.children}

/** Only an explicitly picked file, never a path or a URL. Ignore unrelated plist fields, links and artwork.
 * No document, external identifier or raw XML survives the call. */
export function parseApplePlaylistXml(bytes:Uint8Array):FileList[] {
  if(!bytes.length) return fail()
  if(bytes.length>APPLE_XML_MAX_BYTES) return limit()
  let text:string
  try { text=new TextDecoder('utf-8',{fatal:true}).decode(bytes) } catch {return fail()}
  text=text.trimStart()
    .replace(/^<\?xml\s+version=(?:"1\.0"|'1\.0')(?:\s+encoding=(?:"UTF-8"|'UTF-8'))?\s*\?>\s*/i,'')
    .replace(/^<!DOCTYPE\s+plist\s+PUBLIC\s+"-\/\/Apple(?: Computer)?\/\/DTD PLIST 1\.0\/\/EN"\s+"https?:\/\/www\.apple\.com\/DTDs\/PropertyList-1\.0\.dtd"\s*>\s*/,'')
  // DOMParser must never see a DTD, internal subset, entity declaration, stylesheet or XInclude.
  if(/<\?|<!|xmlns\s*=|xmlns:/.test(text)) return fail()
  // Reject active/XML-extension markup *before* DOMParser. Integral iTunes fields
  // such as dates and data may occur in skipped dictionaries, never in the output.
  let depth=0, nodes=0
  for(const entry of text.matchAll(/<([^<>]+)>/g)){
    const tag=entry[1]
    if(++nodes>260000) return limit()
    if(!/^(?:plist(?:\s+version=(?:"1\.0"|'1\.0'))?|\/plist|\/?(?:dict|array|key|string|integer|real|date|true|false|data)\s*\/?)$/.test(tag))return fail()
    if(tag.startsWith('/'))depth--
    else if(!tag.endsWith('/'))depth++
    if(depth<0)return fail()
    if(depth>32)return limit()
  }
  if(depth!==0)return fail()
  const doc=new DOMParser().parseFromString(text,'application/xml'),root=doc.documentElement
  if(root.tagName!=='plist' || root.childElementCount!==1) return fail()
  const top=entries(root.firstElementChild!), tracks=entries(top.get('Tracks'))
  if(tracks.size>APPLE_XML_MAX_ROWS) return limit()
  const metadata=new Map<string,Track|null>()
  for(const [id,el] of tracks){
    if(!idPattern.test(id)) return fail()
    const f=entries(el), internal=field(f,'Track ID','integer')
    if(internal && internal!==id) return fail()
    const name=field(f,'Name','string'),artist=field(f,'Artist','string'),pid=field(f,'Persistent ID','string')
    const duration=field(f,'Total Time','integer'), ms=/^\d{1,10}$/.test(duration) && Number(duration)<=2147483647 ? Number(duration) : 0
    const ref='catalog:apple-file:'+(/^[a-fA-F0-9]{16}$/.test(pid)?pid.toUpperCase():id)
    metadata.set(id,!name || !artist ? null : {ref,title:name,artist,artists:[],album:null,cover_url:null,url:null,
      duration_ms:ms,explicit:false,available:false})
  }
  const playlists=array(top.get('Playlists'))
  if(!playlists.length) return fail()
  let rowsRead=0
  const result:FileList[]=[]
  for(const pl of playlists){
    const f=entries(pl), master=f.get('Master')
    if(master && !['true','false'].includes(master.tagName))return fail()
    if(master?.tagName==='true' || f.get('Folder')?.tagName==='true' || !f.has('Playlist Items'))continue
    const items=array(f.get('Playlist Items'))
    if(!items.length)continue
    const title=field(f,'Name','string')
    if(!title)return fail()
    if(result.length>=100)throw Error('Можно выбрать файл максимум со 100 плейлистами.')
    if((rowsRead+=items.length)>APPLE_XML_MAX_ROWS)return limit()
    const rows=Array.from(items,item=>{const id=field(entries(item),'Track ID','integer');return metadata.get(id)??null})
    result.push({title,rows})
  }
  if(!result.length)throw Error('В файле нет пользовательских плейлистов с треками.')
  return result
}

/** Interoperable with Android and iOS: UTF-8 fields separated by NUL, blanks included, no path or filename. */
export async function materializeFileList(list:FileList):Promise<FileSource>{
  const fields=[list.title]
  for(const row of list.rows) fields.push(row?.ref??'',row?.title??'',row?.artist??'',row ? String(row.duration_ms):'null')
  const bytes=new TextEncoder().encode(fields.join('\0')+'\0')
  const hash=Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',bytes)),b=>b.toString(16).padStart(2,'0')).join('')
  const tracks=list.rows.filter((row):row is Track=>row!==null)
  return {head:{service:list.provider ?? 'am',album:false,title:list.title,owner:'',cover_url:null,total:list.rows.length,
    partial:tracks.length!==list.rows.length, source:'local-import:'+(list.provider ? list.provider + '-json' : 'apple-xml')+':'+hash},tracks}
}

/** Catalog list supplied by the listener. URLs and other file fields are ignored. */
export function parseCatalogPlaylistJson(bytes: Uint8Array): FileList[] {
  const invalid = () => { throw Error('Не удалось прочитать JSON плейлиста.') }
  if (bytes.length > APPLE_XML_MAX_BYTES) return limit()
  let file
  try { file = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes)) }
  catch { return invalid() }
  const valid = (value: unknown) => typeof value === 'string' && value.trim().length > 0 &&
    value.length <= 300 && !/[\u0000-\u001f\u007f]/.test(value)
  const provider: unknown = file?.provider
  if ((provider !== 'vk' && provider !== 'deezer') || !valid(file.title) || !Array.isArray(file.tracks) || !file.tracks.length) return invalid()
  if (file.tracks.length > APPLE_XML_MAX_ROWS) return limit()
  const id = provider === 'vk' ? /^-?[1-9][0-9]{0,18}_[1-9][0-9]{0,18}$/ : /^[1-9][0-9]{0,18}$/
  const rows: Track[] = file.tracks.map((row: Record<string, unknown> | null) => {
    if (!row || typeof row.id !== 'string' || !id.test(row.id)
      || !valid(row.title) || !valid(row.artist)) return invalid()
    const duration = row.duration_ms ?? 0
    if (typeof duration !== 'number' || !Number.isInteger(duration) || duration < 0 || duration > 86400000) return invalid()
    return { ref: 'catalog:' + provider + '-file:' + row.id, title: String(row.title).trim(), artist: String(row.artist).trim(),
      duration_ms: duration, artists: [], album: null, cover_url: null, url: null, explicit: false, available: false }
  })
  return [{ title: file.title.trim(), rows, provider }]
}
