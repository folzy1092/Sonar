// Личный слепой прогон. Нет хранилища, запросов, учётной записи или экспорта медиа.
import { plan as previous } from 'sonar-430/planner'
import { curvesFor as oldCurves } from 'sonar-430/curves'
import { analyze as oldAnalyze } from 'sonar-430/analysis'
import { plan, type PlanOpts } from '../../src/player/blend/planner'
import { curvesFor } from '../../src/player/blend/curves'
import { analyze } from '../../src/player/blend/analysis'
import { loudnessOf, SILENT_LUFS } from '../../src/player/blend/loudness'
import { RATE, renderPreview } from '../../src/player/blend/preview'
import { SAMPLE_RATE } from '../../src/player/blend/features'

const categories = ['Плотный вокал','Разные темпы','Мощный бас при близком темпе','Тихое вступление']
const issues = ['Обрезано слово','Двойной удар','Провал баса','Скачок темпа','Пропал звук']
const versions = ['1.1.1+430','dev']
const el = (id:string) => document.getElementById(id)!
const button = (id:string) => el(id) as HTMLButtonElement
const input = (id:string) => el(id) as HTMLInputElement
const files = ['left','right','a-cues','b-cues'].map(input)
const play = [button('p0'),button('p1')]
const prefer = [button('v0'),button('v1'),button('same')]
const heard = [false,false]
const answers: {category:string, cues:boolean, order:string[], preference:string, issues:string[][], plans:object[]}[] = []
const used = new Set<string>()
let context: AudioContext | undefined
let source: AudioBufferSourceNode | undefined
let output: GainNode | undefined
let pair: Awaited<ReturnType<typeof prepare>> | undefined
let processing = false, generation = 0
const timingFree = () => answers.length%3 === 2
const group = () => categories[Math.floor(answers.length/3)]
const label = (v:number) => v===0?'A':'B'
const fault = (message:string): never => { throw new Error(message) }

async function samples(buffer:AudioBuffer, channels:number) {
  const ctx = new OfflineAudioContext(channels,Math.ceil(SAMPLE_RATE*buffer.duration),SAMPLE_RATE)
  const source = ctx.createBufferSource()
  source.buffer = buffer
  source.connect(ctx.destination)
  source.start()
  return ctx.startRendering()
}

async function read(file:File) {
  if (!file.size || file.size > 48*1024*1024) fault('Выбери непустую запись до 48 МиБ.')
  const raw = await file.arrayBuffer()
  // Отпечаток остаётся в памяти до закрытия страницы, в отчёт он не попадает.
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256',raw))
  const decoded = await new OfflineAudioContext(2,1,RATE).decodeAudioData(raw)
    .catch(()=>fault('Браузер не прочитал аудио. Попробуй WAV, MP3 или AAC.'))
  if (decoded.numberOfChannels>2 || decoded.duration>600 || decoded.duration<46)
    fault('Нужны моно или стерео от 46 секунд до 10 минут.')
  const mono = (await samples(decoded,1)).getChannelData(0)
  if (loudnessOf(mono)<=SILENT_LUFS) fault('В одной из записей нет различимого сигнала.')
  return { decoded, mono, key:digest.join('.') }
}

async function timing(file:File|undefined,duration:number) {
  if (!file || timingFree()) return
  const invalid = 'Проверь интервалы вокала. Нужны начало и конец в миллисекундах внутри записи.'
  if (file.size>256*1024) fault(invalid)
  let rows
  try { rows=JSON.parse(await file.text()) } catch { fault(invalid) }
  if (!Array.isArray(rows) || !rows.length || rows.length>2000) fault(invalid)
  const spans = rows.map((row:{startMs:number,endMs:number})=>{
    if (!row || !Number.isSafeInteger(row.startMs) || !Number.isSafeInteger(row.endMs)
      || row.startMs<0 || row.endMs<=row.startMs || row.endMs>duration*1000) fault(invalid)
    return {startMs:row.startMs,endMs:row.endMs,role:'main' as const}
  }).sort((x:{startMs:number},y:{startMs:number})=>x.startMs-y.startMs)
  return {confidence:1,spans}
}

async function measure(buf:AudioBuffer) {
  const reduced=await samples(buf,2)
  let power=0,peak=0
  for (let ch=0;ch<2;ch++) {
    const level=loudnessOf(reduced.getChannelData(ch))
    if (level>SILENT_LUFS) power+=10**(level/10)
    const values=buf.getChannelData(ch)
    for (let i=0;i<values.length;i++) peak=Math.max(peak,Math.abs(values[i]))
  }
  if (!(power>0 && peak>0 && Number.isFinite(peak))) fault('Нет сигнала на выходе перехода.')
  return {peak,level:10*Math.log10(power)}
}

async function prepare(selected: (File|undefined)[]) {
  const a=await read(selected[0]!)
  const b=await read(selected[1]!)
  const key=a.key+'/'+b.key
  if (a.key===b.key) fault('Дважды выбран один файл. Выбери другую запись для входа.')
  if (used.has(key)) fault('Ты уже оценил эту пару. Выбери другую.')
  const vocalsA=await timing(selected[2],a.decoded.duration)
  const vocalsB=await timing(selected[3],b.decoded.duration)
  const opts:PlanOpts={type:'auto',timing:{mode:'auto'},lengthSec:10,cutSec:8,tempoTolPct:6,keyShift:false,
    linkedA:false,linkedB:false,rateA:1,rateB:1,vocalsA,vocalsB}
  const clips=[]
  for (const [inspect,choose,curves] of [[oldAnalyze,previous,oldCurves],[analyze,plan,curvesFor]] as const) {
    await new Promise(resolve=>setTimeout(resolve,0))
    const left=inspect(a.mono,'a'), right=inspect(b.mono,'b')
    const picked=choose(left,right,opts)[0]
    if (!picked) fault('Один из планировщиков не нашёл стык. Попробуй более длинную пару.')
    const audio=await renderPreview({plan:picked,bpmA:left.bpm,bpmB:right.bpm},a.decoded,b.decoded,
      {before:15,after:30,curves})
    const {peak,level}=await measure(audio)
    clips.push({audio,peak,level,detail:{kind:picked.kind,bars:picked.bars,sync:picked.sync,
      stable:left.gridStable && right.gridStable,seconds:Number(audio.duration.toFixed(3))}})
  }
  const target=Math.min(...clips.map(c=>c.level+20*Math.log10(Math.min(1,.89/c.peak))))
  const order=crypto.getRandomValues(new Uint8Array(1))[0]%2 ? [1,0] : [0,1]
  return {key,cues:!!(vocalsA || vocalsB),order,clips:order.map(i=>({
    audio:clips[i].audio,gain:10**((target-clips[i].level)/20),detail:clips[i].detail
  }))}
}

function refresh() {
  files.forEach((f,i)=>{
    f.nextElementSibling!.textContent=f.files?.[0]?.name || (i<2?'Выбрать аудио':'Выбрать интервалы')
  })
  const done=answers.length===12
  el('count').textContent=answers.length+' из 12'
  ;(el('meter') as HTMLProgressElement).value=answers.length
  el('group').hidden=done
  el('intro').hidden=!!pair || answers.length>0
  el('choose').hidden=done || !!pair
  el('trial').hidden=!pair
  el('result').hidden=!done
  if (done) return
  el('group').textContent=group()+' · '+(answers.length%3+1)+' из 3'
  el('cues').hidden=timingFree()
  ;(el('inputs') as HTMLFieldSetElement).disabled=processing
  button('prepare').disabled=!files[0].files?.length || !files[1].files?.length
  el('status').textContent=processing ? 'Анализирую и выравниваю две версии…' :
    pair ? 'Начни с небольшой громкости. В каждой версии 15 с до перехода и 30 с после. При остановке проба начнётся заново.' :
    timingFree() ? 'Контрольная пара без разметки вокала. Выбери два других трека.' :
    'Выбери пару из этой группы. Сначала звучит исходящий трек, затем вступает следующий.'
  button('stop').disabled=!source
  for (const b of prefer) b.disabled=!heard.every(Boolean) || !!source
  if (pair) {
    const missing=heard.flatMap((h,i)=>h?[]:[label(i)])
    el('heard').textContent=missing.length?'Для оценки дослушай '+missing.join(' и ')+' до конца.':'Обе версии прослушаны. Можно выбрать лучший стык.'
  }
}

function stop() {
  generation++
  if (source) {
    source.onended=null
    try { source.stop() } catch { /* Ошибка до старта источника. */ }
    output?.disconnect()
    output=undefined
    source.disconnect()
    source=undefined
  }
  play.forEach(b=>b.setAttribute('aria-pressed','false'))
  refresh()
}

async function start(i:number) {
  if (!pair) return
  stop()
  const active=generation
  el('error').textContent=''
  try {
    context??=new AudioContext()
    await context.resume()
    if (generation!==active || !pair) return
    const clip=pair.clips[i]
    const gain=context.createGain()
    output=gain
    const level=clip.gain*.65, now=context.currentTime
    gain.gain.setValueAtTime(0,now)
    gain.gain.linearRampToValueAtTime(level,now+.012)
    gain.gain.setValueAtTime(level,now+clip.audio.duration-.02)
    gain.gain.linearRampToValueAtTime(0,now+clip.audio.duration)
    source=context.createBufferSource()
    source.buffer=clip.audio
    source.connect(gain).connect(context.destination)
    source.onended=()=>{
      if (active!==generation) return
      heard[i]=true
      gain.disconnect()
      output=undefined
      source?.disconnect()
      source=undefined
      play[i].setAttribute('aria-pressed','false')
      refresh()
    }
    source.start(now)
    play[i].setAttribute('aria-pressed','true')
    refresh()
  } catch {
    if (generation!==active) return
    stop()
    el('error').textContent='Браузер не запустил звук. Проверь доступ к аудио и попробуй снова.'
  }
}

function reset() {
  stop()
  heard.fill(false)
  pair=undefined
  for (const file of files) file.value=''
  for (const issue of document.querySelectorAll<HTMLInputElement>('input[type=checkbox]')) issue.checked=false
  el('error').textContent=''
  refresh()
}

function vote(i:number) {
  if (!pair || source || !heard.every(Boolean)) return
  used.add(pair.key)
  const order=pair.order.map(v=>versions[v])
  answers.push({category:group(),cues:pair.cues,order,preference:order[i]??'Одинаково',
    plans:pair.clips.map(c=>c.detail),
    issues:[0,1].map(j=>issues.filter((_,k)=>input('fault-'+j+'-'+k).checked))})
  reset()
  if (answers.length<12) {
    files[0].focus()
    return
  }
  const count=(name:string)=>answers.filter(a=>a.preference===name).length
  const cuts=(name:string)=>answers.filter(a=>a.issues[a.order.indexOf(name)].includes('Пропал звук')).length
  el('status').textContent='Проверены 12 пар. Оценки относятся только к этому прослушиванию.'
  el('tally').textContent='dev выбрана '+count('dev')+' раз, 1.1.1 — '+count('1.1.1+430')+
    ', одинаково — '+count('Одинаково')+'. Пропадание звука отмечено в dev на '+cuts('dev')+
    ' парах, в 1.1.1 на '+cuts('1.1.1+430')+'.'
  for (const answer of answers) {
    const row=document.createElement('li')
    row.textContent=answer.category+' · '+answer.preference+' (A — '+answer.order[0]+', B — '+answer.order[1]+')'
    el('rows').append(row)
  }
  button('save').focus()
}

for (const [k,title] of issues.entries()) {
  const row=document.createElement('div')
  row.textContent=title
  const choices=document.createElement('div')
  choices.className='pair'
  for (let j=0;j<2;j++) {
    const check=document.createElement('input'), caption=document.createElement('label')
    check.type='checkbox'
    check.id='fault-'+j+'-'+k
    check.setAttribute('aria-label',title+', вариант '+label(j))
    caption.append(check,label(j))
    choices.append(caption)
  }
  row.append(choices)
  el('issues').append(row)
}
files.forEach(f=>f.onchange=()=>{el('error').textContent='';refresh()})
button('prepare').onclick=async()=>{
  if (processing || pair || answers.length===12) return
  const selection=files.map(f=>f.files?.[0])
  if (!selection[0] || !selection[1]) return
  processing=true
  const active=++generation
  el('error').textContent=''
  refresh()
  try {
    const ready=await prepare(selection)
    if (active===generation) pair=ready
  } catch(e) {
    if (active===generation) el('error').textContent=e instanceof Error ? e.message : 'Не удалось подготовить пару.'
  } finally {
    processing=false
    refresh()
    if (pair) play[0].focus()
  }
}
button('save').onclick=()=>{
  const data={baseline:'71d0dec9',dev:el('sha').textContent,answers}
  const link=document.createElement('a')
  const url=URL.createObjectURL(new Blob([JSON.stringify(data,null,2)],{type:'application/json'}))
  link.href=url
  link.download='sonar-12.json'
  link.click()
  setTimeout(()=>URL.revokeObjectURL(url),30000)
}
play.forEach((b,i)=>b.onclick=()=>start(i))
prefer.forEach((b,i)=>b.onclick=()=>vote(i))
button('stop').onclick=stop
button('replace').onclick=()=>{reset();files[0].focus()}
window.addEventListener('pagehide',()=>{stop();void context?.close();context=undefined})
refresh()
