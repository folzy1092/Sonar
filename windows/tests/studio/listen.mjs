// Исходники последней Windows 1.1.1+430 берём строго из зафиксированного коммита.
// В пакете приложения старый код не нужен. HTML не обращается к сети.
import { build } from 'vite'
import { readFile, writeFile, mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
const old = '71d0dec9db6b7e374ffba530232e72de0ef5f6dd'
const local = name => fileURLToPath(new URL(name, import.meta.url))
const git = (...args) => execFileSync('git', args, {cwd:local('.'),encoding:'utf8'}).trim()
const head = git('rev-parse','--short=12','HEAD')
const tmp = await mkdtemp(join(tmpdir(),'sonar-listen-'))
try {
  for (const name of ['planner','curves','analysis','camelot','structure','features','tempo','tail','key','loudness','fft']) {
    await writeFile(join(tmp,name+'.ts'),git('show',old+':windows/src/player/blend/'+name+'.ts'))
  }
  if (git('show',old+':windows/src/player/blend/deck-chain.ts') !==
      (await readFile(local('../../src/player/blend/deck-chain.ts'),'utf8')).trim())
    throw Error('Цепь дек изменилась. Проверь константы кривых 1.1.1 перед сравнением.')
  await writeFile(join(tmp,'deck-chain.ts'), 'export { HP_REST_HZ, ISO_MIN_DB } from '+JSON.stringify(local('../../src/player/blend/deck-chain.ts')))
  const result = await build({ configFile:false, resolve:{alias:{'sonar-430':tmp}},
    build:{write:false,lib:{entry:local('listen.ts'),name:'SonarListen',formats:['iife']}} })
  const chunks = (Array.isArray(result) ? result[0] : result).output.filter(f=>f.type==='chunk')
  if (chunks.length!==1 || /<\/script/i.test(chunks[0].code)) throw Error('Не удалось собрать автономную страницу')
  const html = await readFile(local('listen.html'),'utf8')
  await writeFile(resolve(process.argv[2]),html.replaceAll('BUILD_SHA',head).replace('/* bundle */',()=>chunks[0].code))
} finally {
  await rm(tmp,{force:true,recursive:true})
}
