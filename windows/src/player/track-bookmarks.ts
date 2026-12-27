/** Локальная закладка не содержит URL, имени файла, обложки или снимка очереди. */
export interface Recording { ref:string; duration:number }
export interface Moment extends Recording {
  id:string
  work:string
  at:number
  label:string
  links:Recording[]
}

const validRecording = (value:Recording) => !!value && typeof value.ref==='string' &&
  /^[a-z][a-z0-9]*:[A-Za-z0-9:_-]{1,256}$/.test(value.ref) && Number.isSafeInteger(value.duration) && value.duration>0
const same = (a:Recording,b:Recording) => a.ref===b.ref && a.duration===b.duration
const normalized = (s:string) => s.normalize('NFKC').toLowerCase().trim().replace(/\s+/gu,' ')

export function workOf(title:string,artist:string) {
  const name = normalized(title), by = normalized(artist)
  return name && by ? JSON.stringify([by,name]) : ''
}

export function momentAction(mark:Moment, current:Recording, work:string) {
  const versions = [mark,...mark.links]
  if (versions.some(v=>same(v,current))) return 'seek'
  if ((!work || work!==mark.work) && !versions.some(v=>v.ref===current.ref)) return 'hidden'
  return mark.at>=current.duration ? 'outside' : 'ask'
}

export function bookmarkLabel(input:string) {
  return Array.from(input.replace(/[\u0000-\u001f\u007f]+/gu,' ').trim()).slice(0,80).join('')
}

function valid(mark:Moment) {
  return validRecording(mark) && typeof mark.id==='string' && !!mark.id && mark.id.length<=80 &&
    typeof mark.work==='string' && typeof mark.label==='string' && bookmarkLabel(mark.label)===mark.label &&
    Number.isSafeInteger(mark.at) && mark.at>=0 && mark.at<mark.duration && Array.isArray(mark.links) &&
    mark.links.every(link=>validRecording(link) && link.duration>mark.at)
}

/** Если снимок изменился с момента открытия, оставляем его в покое и просим перечитать. */
export class TrackBookmarks {
  private key: string
  private raw: string|null=null
  private ready=false
  rows:Moment[]=[]

  constructor(owner:string) {
    this.key='sonar.track-bookmarks.v1.'+owner
    if (!owner) return
    try {
      this.raw=localStorage.getItem(this.key)
      const rows=JSON.parse(this.raw??'[]')
      if (!Array.isArray(rows) || !rows.every(valid) || new Set(rows.map(r=>r.id)).size!==rows.length) return
      this.rows=rows
      this.ready=true
    } catch { /* Повреждённые данные не заменяем пустым списком. */ }
  }

  add(rec:Recording,work:string,at:number,input:string) {
    const mark:Moment={ref:rec.ref,duration:rec.duration,work,at,label:bookmarkLabel(input),id:crypto.randomUUID(),links:[]}
    return valid(mark) && this.save([mark,...this.rows])
  }

  bind(mark:Moment,rec:Recording,work:string) {
    if (!this.rows.includes(mark) || momentAction(mark,rec,work)!=='ask' || !validRecording(rec)) return false
    const link={ref:rec.ref,duration:rec.duration}
    return this.save(this.rows.map(row=>row===mark?{...row,links:[...row.links,link]}:row))
  }

  remove(mark:Moment) {
    return this.rows.includes(mark) && this.save(this.rows.filter(row=>row!==mark))
  }

  private save(rows:Moment[]) {
    if (!this.ready) return false
    try {
      const data=JSON.stringify(rows)
      if (localStorage.getItem(this.key)!==this.raw) return false
      localStorage.setItem(this.key,data)
      this.raw=data
      this.rows=rows
      return true
    } catch {return false}
  }
}
