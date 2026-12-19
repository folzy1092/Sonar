import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

const read = (file: string) => readFileSync(new URL(file, import.meta.url), 'utf8').replace(/\r\n/g, '\n')
const installer = read('../../src-tauri/installer.nsi')
const main = read('../../src-tauri/src/lib.rs')
const tray = read('../../src-tauri/src/tray.rs')
const updateUI = read('./updater.svelte.ts')
const success = (installer.match(/^Function \.onInstSuccess\n([\s\S]*?)^FunctionEnd/m)?.[1] ?? '')
  .replace(/^\s*;.*$/gm, '')

describe('Windows: запуск после обновления', () => {
  it('обновление с перезапуском открывает EXE без старых аргументов процесса', () => {
    expect(installer).toContain('${GetOptions} $CMDLINE "/UPDATE" $UpdateMode')
    expect(success).toMatch(/\$\{GetOptions\} \$CMDLINE "\/R" \$R0\s+\$\{IfNot\} \$\{Errors\}\s+\$\{If\} \$UpdateMode = 1\s+StrCpy \$R0 ""/)
  })

  it('явный /R остаётся обязательным, а обычному установщику доступны /ARGS', () => {
    expect(success).toMatch(/\$\{If\} \$PassiveMode = 1\s+\$\{OrIf\} \$\{Silent\}\s+\$\{GetOptions\} \$CMDLINE "\/R"/)
    expect(success).toMatch(/\$\{Else\}\s+\$\{GetOptions\} \$CMDLINE "\/ARGS" \$R0\s+\$\{EndIf\}\s+nsis_tauri_utils::RunAsUser ".+" "\$R0"/)
  })

  it('без аргументов срабатывает первый показ окна; настоящий автовход в Windows остаётся скрытым', () => {
    expect(installer).toContain('--autostart')
    expect(main).toMatch(/if std::env::args\(\).+autostart::ARG[\s\S]*?START_HIDDEN.store\(true,[\s\S]*?\} else \{[\s\S]*?tray::show_first\(&handle\)/)
    expect(tray).toMatch(/fn show_first[\s\S]*?START_HIDDEN.load[\s\S]*?show_main\(app\)/)
    expect(tray).toMatch(/fn show_main[\s\S]*?\.unminimize\(\)[\s\S]*?\.show\(\)[\s\S]*?\.set_focus\(\)/)
  })

  it('фоновый таймер и автоматическое скачивание не запускают установку', () => {
    const auto = updateUI.slice(updateUI.indexOf('private async auto()'), updateUI.indexOf('async download()'))
    expect(auto).toContain('await this.check(true)')
    expect(auto).toContain('await this.download()')
    expect(auto).not.toContain('install(')
    expect(updateUI.match(/invoke\('signed_update_install'/g)).toHaveLength(1)
    expect(updateUI).toMatch(/async install\(\)[\s\S]*?invoke\('signed_update_install'/)
  })
})
