import { build } from 'vite'
import { readFile, writeFile } from 'node:fs/promises'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
const local = name => fileURLToPath(new URL(name, import.meta.url))
const result = await build({ configFile: false, build: { write: false, lib: { entry: local('compare.ts'), name: 'SonarTest', formats: ['iife'] } } })
const code = (Array.isArray(result) ? result[0] : result).output.find(f => f.type === 'chunk').code
const sha = execFileSync('git', ['rev-parse','--short=12','HEAD'], {encoding:'utf8'}).trim()
const page = await readFile(local('compare.html'), 'utf8')
await writeFile(process.argv[2], page.replace('BUILD_SHA', sha).replace('/* bundle */', () => code))
