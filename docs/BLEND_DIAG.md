# Журнал переходов сведения (1.0.1)

Один формат на ПК, iPhone и Android — **менять в трёх местах сразу**. Строки идут в обычный журнал платформы
(ПК — `crashlog`, iPhone — `CrashLog.note` → `Journal`, Android — `CrashLog`/журнал сессии) и уезжают в отчёт
«Отправить журнал» как раньше. Время с миллисекундами ставит сам журнал (`HH:mm:ss.SSS`, UTC).

## Строка события

```
BLEND <EVENT> id=<tid> +<ms> op=<ms> active=<A|B>→<A|B> decks=<n> | A: <deck> | B: <deck> [| <extra>]
```

- `tid` — ID перехода, один на все события перехода: `t<число>-<4 hex>` (счётчик процесса + случайный хвост).
- `+<ms>` — миллисекунды от `TRANSITION_STARTED` этого перехода (монотонные часы).
- `op=<ms>` — сколько длилась операция, о которой событие (у мгновенных — `0`).
- `active` — какой дек плеер считает текущим до и после операции.
- `decks` — сколько деков реально играет (не на паузе и не отпущено).
- `<deck>`: `"Название" — Исполнитель [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 vol=0.84 state=playing`
  - источник по префиксу ref: `sc` SoundCloud, `ym` Yandex Music, `sp` Spotify, `yt` YouTube Music, `vk` VK,
    `local` файл; если трек играет из резерва — `… via <сервис>`.
  - нет данных — так и пишем: `bpm=нет`, `pos=нет`, `title=нет`. Ничего не выдумываем.
  - `state`: `playing`, `paused`, `waiting(<причина>)`, `buffering`, `stopped`, `released`, `none` (дека нет).
- `extra` — поля события (`kind=bass sync=1 bars=16 tempo=128→120`, `progress=0.42`, `ms=113` …).
- Токенов, ссылок на поток, ключей — нет (только ref трека).
- Значения без пробелов: `reason=поздняя_загрузка`, `reason=ошибка_B` (разбор `key=value`). Источник `local` пишется
  как `Файл`. Необязательные поля деков (`pitch=keep|follow`, `render=нет(HLS)`, `via`) — где есть данные.
- Порядок: `TRANSITION_COMPLETED` — последним, после `PROMOTE_COMPLETED` (если A ещё не отпущен — ждёт его).
- Прервали после передачи дека (пауза или перемотка, пока снимается сдвиг тона) — `TRANSITION_COMPLETED aborted=1`;
  до передачи — `TRANSITION_FAILED reason=прервано`.
- Строки сведения — уровень INFO; журнал ограничивает их по байтам (не больше половины файла журнала), чтобы
  ошибки и сбои в него всегда влезали.

## События

Переход: `TRANSITION_STARTED` (план выбран, хозяин держит деки), `TRANSITION_PREROLL_STARTED` (грузим B),
`TRANSITION_PREROLL_COMPLETED` (B загружен и стоит на месте; `ok=0 reason=…` — не вышло),
`TRANSITION_SECOND_DECK_STARTED` (`play()` у B), `TRANSITION_CROSSFADE_STARTED` (A начал затихать / такт 0),
`TRANSITION_CROSSFADE_PROGRESS` (раз в секунду, `bar=… progress=… gainA=… gainB=… phase_ms=…`),
`TRANSITION_PROMOTING_STARTED`, `TRANSITION_COMPLETED` (B в нейтрали, удержание снято),
`TRANSITION_FAILED` (`reason=` отмена / ошибка B / поздняя загрузка / пауза в промоуте …).

Передача дека: `PROMOTE_STARTED` → `PROMOTE_NEW_DECK_ACTIVATED` (B уже звучит — `state` и `vol` B) →
`PROMOTE_PRIMARY_DECK_SWITCHED` (плеер принял B текущим) → `PROMOTE_OLD_DECK_STOPPED` (A на паузе) →
`PROMOTE_OLD_DECK_RELEASED` (A отпущен) → `PROMOTE_COMPLETED`. Каждое — со снимком обоих деков.

## Предохранитель передачи дека на iPhone

Для BeatMix новый `play()` или скачок таймлайна B сам по себе не даёт начать кривую A. Для файлов нужен
свежий непустой PCM-блок существующего тапа после первого наблюдения того же элемента в `.playing`
(блоки прогрева и предыдущего seek не учитываются). Это свидетельство обработки PCM, а не физический замер
на динамике. Перед передачей B проверяется заново. Если подтверждения нет к дедлайну или A уже доиграл,
BeatMix не ждёт дальше: используется обычный переход с подготовленным элементом, когда это возможно.
HLS без тапа идёт этим запасным путём и не выдаёт изменение позиции за звук. Обычный кроссфейд без
BeatMix не меняется. Приёмка на iPhone по-прежнему нужна.

## Реальный вывод

`AUDIO_GAP deck=<A|B|current> ms=<длительность> source=<откуда знаем>` — только по данным звукового тракта, а не
по `playing`:

- iPhone — `MTAudioProcessingTap`: дырка между вызовами `process` больше ожидаемой (длина блока + запас) или
  `prepare`/`unprepare` посреди игры (`AUDIO_GRAPH_RESET`). HLS идёт мимо тапа — там `AUDIO_GAP` нет, пишем
  `render=нет(HLS)` в снимке дека; остановки времени — `DECK_STALL`.
- Android — `AnalyticsListener.onAudioUnderrun` (`AUDIO_UNDERRUN bytes= ms_since_feed=`) и дырка между блоками
  в `AudioProcessor` дека.
- ПК — `<audio>` в WebView: реального рендер-колбэка нет без перестройки графа; пишем `DECK_STALL` по времени
  элемента и события `waiting` / `stalled`, `AUDIO_GAP` не выдумываем.

`PITCH_MISMATCH reason=pitch_mismatch speed= deck_pitch=` — только Android (тон там — параметр плеера): после
перехода тон дека не совпал со своим звуком трека, а дек играет — записывать на ходу нельзя (это дыра), тон
применится со следующим треком.

`DECK_STALL deck= ms= rate=` — время файла стояло, пока дек должен был играть (бывшая строка «дек X встал на …»).
