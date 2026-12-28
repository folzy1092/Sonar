// Запускается из windows/. Собирает контрольный сценарий из модулей самого плеера.
import { build } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const out = mkdtempSync(join(tmpdir(), 'sonar-wk-'))
try {
  await build({
    configFile: false, plugins: [svelte()], publicDir: false, logLevel: 'warn',
    build: {
      outDir: out, emptyOutDir: false, target: 'safari17', minify: false,
      lib: { entry: 'scripts/macos/audio-check.ts', name: 'SonarCheck', formats: ['iife'], fileName: () => 'check.js' },
    },
  })
  const system = join(out, 'system')
  execFileSync('xcrun', ['clang', '-fobjc-arc', '-fblocks', '-mmacosx-version-min=14.0',
    '-framework', 'Cocoa', '-framework', 'ServiceManagement', '-framework', 'UserNotifications',
    'scripts/macos/SystemCheck.m', 'src-tauri/macos/System.m', '-o', system], { stdio: 'inherit' })
  execFileSync(system, [], { stdio: 'inherit', timeout: 10000 })
  const exe = join(out, 'check')
  execFileSync('xcrun', ['clang', '-fobjc-arc', '-fblocks', '-mmacosx-version-min=14.0',
    '-framework', 'Cocoa', '-framework', 'WebKit', '-framework', 'CoreAudio', '-framework', 'AudioToolbox',
    'scripts/macos/Check.m', 'src-tauri/macos/Audio.m', '-o', exe], { stdio: 'inherit' })
  execFileSync(exe, [join(out, 'check.js')], { stdio: 'inherit', timeout: 65000 })
} finally {
  rmSync(out, { recursive: true, force: true })
}
