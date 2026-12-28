/** Сохранить плейлист в файл: текст собирает `export.ts`, окно «Сохранить как» и запись —
 *  Rust (`export_playlist`), итог — всплывашка. */
import { api, errorText } from './api'
import { exportText, serviceName, type ExportFormat, type ExportTrack } from './export'
import { t } from './i18n.svelte'
import { importReport, type ImportState } from './import'
import { toast } from './toast.svelte'

export async function saveExport(format: ExportFormat, name: string, tracks: readonly ExportTrack[]): Promise<void> {
  if (!tracks.length) {
    toast.show(t('В плейлисте нет треков'))
    return
  }
  await saveText(name, format, t('Экспорт плейлиста'), () =>
    exportText(format, name, tracks, (ref) => {
      const service = serviceName(ref)
      return service ? t(service) : ''
    }))
}

/** Отчёт сохраняется через то же окно, что и плейлист. В WKWebView ссылка download не сообщает результат. */
export async function saveImportReport(state: ImportState): Promise<void> {
  await saveText('sonar-import', 'csv', t('Отчёт без личных данных (CSV)'), () => importReport(state))
}

async function saveText(name: string, format: ExportFormat, title: string, contents: () => string) {
  try {
    const saved = await api.exportPlaylist(name, format, title, contents())
    if (saved) toast.show(t('Сохранено: {file}', { file: saved }))
  } catch (e) {
    toast.show(errorText(e))
  }
}
