/// <reference types="vitest/config" />
import { svelte } from '@sveltejs/vite-plugin-svelte'
import { defineConfig } from 'vite'

// Vite под Tauri: фиксированный порт (его ждёт devUrl), логи Rust не затираются.
export default defineConfig({
  plugins: [svelte()],
  clearScreen: false,
  server: {
    port: 5173,
    strictPort: true,
    watch: { ignored: ['**/src-tauri/**'] },
  },
  envPrefix: ['VITE_', 'TAURI_ENV_'],
  build: {
    target: (process.env.TAURI_ENV_PLATFORM ?? process.platform) === 'darwin' ? 'safari17' : 'chrome120',
    sourcemap: !!process.env.TAURI_ENV_DEBUG,
  },
  // тесты пишутся под русский интерфейс: «язык системы» в них — русский (lib/system-lang.ts)
  test: { setupFiles: ['src/test-setup.ts'] },
})
