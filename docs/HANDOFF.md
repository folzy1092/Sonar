# Передача 2026-12-14 (iPhone: YouTube Music — удвоенная длина трека; разбор зависания входа) → ветка `claude/admiring-cray-xzoi51`

## Сделано
- **Баг тестера (iPhone, YouTube Music): «накидывает время на трек, дальше тишина».** Скрин: «донор» — elox1m, `AAC 128 · YouTube Music`,
  в плеере 3:35, на 1:51 уже тишина (3:35 / 2 = 1:47,5). Причина по косвенным данным (настоящую длину трека не сверяли): AVPlayer на DASH-AAC
  googlevideo (itag 140) насчитывает длину вдвое больше (известная жалоба, HysteriaPlayer #99), а движок в `.readyToPlay` затирал известную
  `durationMs` значением AVPlayer, и трек играл тишиной до «конца».
- **Теперь:** `GVideo.duration(url)` (параметр `dur` ссылки) и `GVideo.trusted(known:reported:)` (верим известной длине, если AVPlayer насчитал ≥ 1.6× и ≥ +10 с);
  `PlaybackEngine.capInflatedDuration` — у YouTube-трека с googlevideo-ссылкой или файлом ставит `forwardPlaybackEndTime` и `endCap`; страховка в
  `tick` (+1 с после `endCap`: `advanceToNextItem` или пауза старой деки, потом `itemEnded`). Тесты — `GVideoTests`. Коммиты `19eaa6d`, `8a2eddb`.
- Ревью `sonar-reviewer`: «Must» нет; «Should» (старая дека играла «тишину» при `onStandby`) и мелочи исправлены.

## Открыто
- **Не проверено:** Swift здесь не собирается, а CI `ios.yml` идёт только на `main` и `dev` — на ветке `claude/…` сборку и тесты никто не гонял. Нужен влив и лог CI.
- Допущение без проверки: что `forwardPlaybackEndTime` в очереди `AVQueuePlayer` даёт штатный `didPlayToEndTime`. Если на iPhone YouTube-трек в конце встаёт
  на паузу и не идёт дальше — смотреть `endCap` (страховка `tick` ловит «время идёт дальше», но не «встал на паузе»).
- Если длина в строке трека в списке тоже 3:35 (карточка с YouTube не расходится с AVPlayer) — тишина в самой загрузке на YouTube, это не тот баг, фикс ничего не изменит.
- Android (ExoPlayer) и ПК не трогали; `endCap` на Android не переносить, пока не проверено, что там то же самое.
- **Вопрос: зависание при вводе почты на странице Google при входе в YouTube Music (iPhone).** Причину не нашли. `YouTubeLoginSheet` — голый `WKWebView` в листе поверх
  листа (`ServicesView`); цикла раскладки на пути `SettingsScreen` → `ServicesView` не видно. Краш-лог 2026-12-10 (сборка 1211, iPhone 11, `0x8BADF00D`, цикл
  SwiftUI без кадров нашего кода) — та же подпись, что у полного плеера 12-07 (`477de13`), но чей он и связан ли — неизвестно. Нужно: версия iOS у тестера, закрывал ли
  он приложение вручную, краш-лог с его телефона, виснет ли вход в SoundCloud / Spotify (тот же `CookieLoginSheet`).
