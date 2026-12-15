// Путь и viewBox знака Sonar для поля точек: идут в `data-logo` / `data-viewbox` у canvas (см. `scripts/sonar-field.ts`).
import logoRaw from '../logo.svg?raw'

export const LOGO_PATH = logoRaw.match(/\sd="([^"]+)"/)?.[1] ?? ''
export const LOGO_VIEWBOX = logoRaw.match(/viewBox="([^"]+)"/)?.[1] ?? '0 0 100 100'
