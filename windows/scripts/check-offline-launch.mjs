// Одноразовая гостевая медиатека для проверки собранных приложений. Никаких личных профилей.
import { execFileSync } from 'node:child_process'
import { constants, copyFileSync, existsSync, mkdirSync, mkdtempSync } from 'node:fs'
import { homedir, tmpdir } from 'node:os'
import { join, resolve } from 'node:path'

const env = process.env
const mac = process.platform === 'darwin'
if (env.RUNNER_ENVIRONMENT !== 'github-hosted' || env.GITHUB_ACTIONS !== 'true'
    || env.GITHUB_REF !== 'refs/heads/task/macos-local' || (!mac && process.platform !== 'win32')) {
  throw new Error('Проверка доступна только на одноразовой машине GitHub для этой ветки')
}
const parent = mac ? join(homedir(), 'Library', 'Application Support') : env.APPDATA
const profile = join(parent, 'com.folzy.sonar')
if (existsSync(profile)) throw new Error('Нужен пустой компьютер без профиля Sonar')

// Общая с испытанием установщика база. general.offline включён до первого запуска.
const stage = mkdtempSync(join(tmpdir(), 'sonar-launch-'))
execFileSync('cargo', ['test', '--locked', '--lib', 'store::tests::startup_fixture_t08', '--', '--exact', '--ignored'], {
  cwd: 'src-tauri', stdio: 'inherit', timeout: 150000, env: { ...env, SONAR_T08_FIXTURE: stage },
})
mkdirSync(profile)
copyFileSync(join(stage, 't08-guest.db'), join(profile, 'sonar.db'), constants.COPYFILE_EXCL)

if (mac) {
  const app = resolve('src-tauri/target-check/universal-apple-darwin/release/bundle/macos/Sonar.app')
  const check = join(stage, 'launch')
  execFileSync('xcrun', ['clang', '-fobjc-arc', '-fblocks', '-mmacosx-version-min=14.0',
    '-framework', 'Cocoa', 'scripts/macos/LaunchCheck.m', '-o', check], { stdio: 'inherit' })
  execFileSync(check, [app], { stdio: 'inherit', timeout: 90000 })
} else {
  // Повторяем навигацию, скрытие и возврат из трея из проверки установленного клиента.
  const exe = resolve('src-tauri/target/release/sonar.exe')
  const webview = join(stage, 'WebView2')
  mkdirSync(webview)
  try {
    execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-File', 'scripts/startup-uia.ps1'], {
      stdio: 'inherit', timeout: 144000,
      env: { ...env, SONAR_CHECK_EXE: exe, WEBVIEW2_USER_DATA_FOLDER: webview,
        WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS: '--force-renderer-accessibility=complete' },
    })
  } finally {
    // Независимый результат через клавиатуру и фактическую страницу приложения.
    // Ошибка первого способа не теряется при успешной второй проверке.
    execFileSync('python', ['-X', 'utf8', 'scripts/installed-smoke.py', '--offline-desktop', stage], {
      stdio: 'inherit', timeout: 165000,
    })
  }
}
