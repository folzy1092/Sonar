// Запускается из windows/. Собирает контрольный сценарий из модулей самого плеера.
import { randomUUID } from 'node:crypto'
import { build } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'
import { execFile, execFileSync } from 'node:child_process'
import { createServer } from 'node:http'
import { promisify } from 'node:util'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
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
    '-framework', 'Cocoa', '-framework', 'WebKit', '-framework', 'ServiceManagement', '-framework', 'UserNotifications',
    '-framework', 'Carbon', 'scripts/macos/SystemCheck.m', 'src-tauri/macos/System.m',
    'src-tauri/macos/Shortcuts.m', '-o', system], { stdio: 'inherit' })
  execFileSync(system, [], { stdio: 'inherit', timeout: 30000 })
  // Для mainAppService нужен настоящий .app. Случайный идентификатор исключает
  // ранее одобренный вход, тест не регистрирует приложение в системе.
  const login = join(out, 'SonarLoginTest.app')
  const loginTest = join(login, 'Contents', 'MacOS', 'system')
  mkdirSync(join(login, 'Contents', 'MacOS'), { recursive: true })
  copyFileSync(system, loginTest)
  writeFileSync(join(login, 'Contents', 'Info.plist'), `<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>com.folzy.sonar.tests.login.x${randomUUID()}</string>
  <key>CFBundleExecutable</key><string>system</string>
  <key>CFBundleName</key><string>SonarLoginTest</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>LSUIElement</key><true/>
</dict></plist>`)
  execFileSync('codesign', ['--force', '--sign', '-', '--timestamp=none', login])
  execFileSync(loginTest, ['--check-login'], { stdio: 'inherit', timeout: 30000 })
  const bundle = join(out, 'SonarProfileTest.app', 'Contents')
  const profiles = join(bundle, 'MacOS', 'profiles')
  mkdirSync(join(bundle, 'MacOS'), { recursive: true })
  writeFileSync(join(bundle, 'Info.plist'), `<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>com.folzy.sonar.tests.webkit</string>
  <key>CFBundleExecutable</key><string>profiles</string>
  <key>CFBundleName</key><string>SonarProfileTest</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSUIElement</key><true/>
</dict></plist>`)
  execFileSync('xcrun', ['clang', '-fobjc-arc', '-fblocks', '-mmacosx-version-min=14.0',
    '-framework', 'Cocoa', '-framework', 'WebKit', 'scripts/macos/ProfileCheck.m', '-o', profiles], { stdio: 'inherit' })
  const ids = Array.from({ length: 4 }, () => randomUUID())
  const fixture = createServer((req, res) => {
    const route = req.url.match(/^\/(save|load)\/([0-3])$/)
    if (!route) { res.writeHead(404).end(); return }
    const marker = 'synthetic=fixture-' + route[2]
    if (route[1] === 'save') res.setHeader('Set-Cookie', marker + '; Path=/; Max-Age=600; HttpOnly; SameSite=Lax')
    const ok = route[1] === 'save' ? !req.headers.cookie : req.headers.cookie === marker
    res.setHeader('Content-Type', 'text/html')
    res.setHeader('Cache-Control', 'no-store')
    res.end(ok ? '<title>ok</title>' : '<title>missing</title>')
  })
  await new Promise(resolve => fixture.listen(0, '127.0.0.1', resolve))
  async function run(step) {
    const result = await promisify(execFile)(profiles, [step, ...ids, String(fixture.address().port)], {
      timeout: 65000, env: { ...process.env, HOME: out, CFFIXED_USER_HOME: out },
    })
    process.stdout.write(result.stdout)
  }
  try {
    await run('save')
    await run('load')
  } finally {
    try { await run('clean') } finally { fixture.close() }
  }
  const exe = join(out, 'check')
  execFileSync('xcrun', ['clang', '-fobjc-arc', '-fblocks', '-mmacosx-version-min=14.0',
    '-framework', 'Cocoa', '-framework', 'WebKit', '-framework', 'CoreAudio', '-framework', 'AudioToolbox',
    'scripts/macos/Check.m', 'src-tauri/macos/Audio.m', '-o', exe], { stdio: 'inherit' })
  execFileSync(exe, [join(out, 'check.js')], { stdio: 'inherit', timeout: 65000 })
} finally {
  rmSync(out, { recursive: true, force: true })
}
