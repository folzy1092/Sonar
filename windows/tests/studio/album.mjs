// Все кадры встроены. Для просмотра с телефона достаточно одного HTML.
import { readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
const path = process.argv[2]
const sections = ['home', 'queue', 'player']
const names = ['Главная', 'Очередь', 'Плеер']
const labels = ['Классика', 'Крупный шрифт', 'Цвет обложки']
const variants = ['classic', 'type', 'color']
const data = []
for (const section of sections) {
  const set = []
  for (const style of variants) {
    const buf = await readFile(join(path, section + '-' + style + '.png'))
    if (buf.readUInt32BE(16) !== 1280 || buf.readUInt32BE(20) !== 720) throw Error('Разный размер кадров')
    set.push('data:image/png;base64,' + buf.toString('base64'))
  }
  data.push(set)
}
const html = `<!DOCTYPE html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Sonar · Сравнение экранов</title>
<style>
body{font:16px/1.45 system-ui;background:#141414;color:#eee;margin:0}main{max-width:1280px;margin:auto;padding:18px}h1{letter-spacing:-.04em;line-height:1.1;margin:10px 0}p{color:#c3c3c3;max-width:60ch}figure{margin:24px 0 0}figcaption{font-weight:650;margin-bottom:7px}
button{font:inherit;color:inherit;background:none;border:0;border-radius:8px;min-height:44px;cursor:pointer;padding:8px 14px}button[aria-pressed=true]{color:#171717;background:#eee}nav{display:flex;flex-wrap:wrap;gap:4px;position:sticky;top:0;background:#141414;padding:8px 0}img{display:block;width:100%;height:auto;aspect-ratio:16/9}small{color:#aaa}a{color:inherit}
@media(max-width:500px){main{padding:12px}nav button{flex:auto;font-size:14px;padding:8px}h1{font-size:26px}}
</style><main><small>Sonar · dev · 1280 × 720</small><h1>Один экран, три варианта</h1>
<p>Снимки из приложения на ПК. Данные тестовые. Увеличивай кадры двумя пальцами.</p>
<nav aria-label="Экран">${names.map(name=>'<button>'+name+'</button>').join('')}</nav>
<p id="note" aria-live="polite"></p>
${labels.map(label=>'<figure><figcaption>'+label+'</figcaption><img width="1280" height="720" alt=""></figure>').join('')}
<p>Оба варианта доступны только на стенде. Выбор оформления в приложении сохранён.</p>
</main><script>
const frames=${JSON.stringify(data)}
const names=${JSON.stringify(names)},labels=${JSON.stringify(labels)}
const notes=[
'В первом варианте названия подборок помещаются над плеером. Во втором фон подхватывает обложку, а у краёв остаётся больше места.',
'Сравни число видимых записей и читаемость исполнителя в правой панели. В первом варианте строки плотнее.',
'В первом варианте название и шкала времени справа от обложки. Во втором обложка по центру, размер меньше.']
function show(index){
 document.querySelectorAll("button").forEach((b,i)=>b.setAttribute('aria-pressed',String(i===index)))
 document.querySelectorAll("img").forEach((img,i)=>{img.src=frames[index][i];img.alt=names[index]+' · '+labels[i]})
 document.querySelector('#note').textContent=notes[index]
}
document.querySelectorAll('button').forEach((b,i)=>b.onclick=()=>show(i))
show(0)
</script></html>`
await writeFile(join(path, 'index.html'), html)
