# Sonar для Windows

ПК-клиент Sonar. Версия исходников — **1.2.0**; публичный релиз — 1.1.1. Актуальный статус трёх платформ — в [общем README](../README.md).

**Стек:** Tauri 2 (Rust, окно на WebView2) · Svelte 5 + TypeScript · Vite · свой CSS · общая система иконок и токенов интерфейса.

## Запуск

Без команд — двойной клик в корне репо: **«Собрать и запустить.bat»** (свежая версия, пересобирает
только изменённое) или **«Запустить.bat»** (последняя собранная, мгновенно).

Нужны Node.js 24 и Rust (stable).

```bash
npm ci
npm run tauri dev      # окно приложения с горячей перезагрузкой
npm run dev            # только интерфейс в браузере (кнопки окна — заглушки)
npm run check          # проверка типов
npm test               # тесты интерфейса (vitest): очередь
cd src-tauri && cargo test   # тесты Rust: провайдеры, база, аудио-сервер
# живые проверки SoundCloud (сеть): SC_CLIENT_ID=… cargo test -- --ignored --nocapture
npm run tauri build    # локальный установщик NSIS (не штатный кандидат для бота)
```

## Устройство

| Где | Что |
|---|---|
| `src/App.svelte` | оболочка: колонка иконок, карточка-страница, мини-плеер |
| `src/app/` | левая панель, кнопки окна, строка поиска, мини-плеер, роутер |
| `src/pages/` | Главная, Медиатека, Поиск, Плеер, Настройки |
| `src/components/` | иконки, кнопки, плитки, пустые состояния, обложка, строка трека |
| `src/player/` | движок на `<audio>` + hls.js, очередь, кнопка скорости, громкость, ползунок |
| `src/lib/api.ts` | вызовы Rust (`invoke`) и типы из `docs/API.md` |
| `src/theme/tokens.css` | цвета, радиусы, шрифты, анимации — CSS-переменные |
| `src-tauri/src/providers/` | Музыкальные провайдеры: поиск, трек, ссылка на поток |
| `src-tauri/src/stream.rs` | локальный аудио-сервер `127.0.0.1`: `/file`, `/hls`, `/seg` |
| `src-tauri/src/store/` | локальный SQLite по схеме `docs/DB.md` |
| `src-tauri/src/secrets.rs` | токены в Диспетчере учётных данных Windows |
| `src-tauri/src/media.rs` | медиа-клавиши и плашка Windows (souvlaki) |
| `src-tauri/` | Rust: конфиг окна, права, иконки |

Полная карта — [docs/MAP.md](../docs/MAP.md), текущий план — [docs/HANDOFF.md](../docs/HANDOFF.md).
CI: [windows.yml](../.github/workflows/windows.yml) проверяет и собирает клиент. Штатный кандидат готовится только из main согласно [порядку выпуска](../docs/RELEASE_CANDIDATES.md). Локальный установщик и архив Actions не заменяют кандидата.
