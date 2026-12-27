// Run from windows/: node tests/player-scroll/build.mjs /absolute/path/to/empty/output
// A production bundle serves identical components without Vite HMR or compiler work while timing.
import { build } from 'vite'
import { isAbsolute, resolve } from 'node:path'
import { existsSync, readdirSync } from 'node:fs'
const outDir = process.argv[2]
if (!outDir || !isAbsolute(outDir) || (existsSync(outDir) && readdirSync(outDir).length))
  throw new Error('Provide an absolute path to a new or empty output directory')
await build({ base:'./', publicDir:false, build:{
  outDir, emptyOutDir:false,
  rollupOptions:{input:resolve('tests/player-scroll/probe.html')},
} })
