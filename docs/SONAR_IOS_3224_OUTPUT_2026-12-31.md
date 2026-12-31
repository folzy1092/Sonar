# P0 · 3224 · iPhone / Bluetooth A2DP

Реализация поручена владельцем 31.12.2026. База main `12fae676d86e1956cc460b4cc3d73c65a03d9aa3`. Договор: [SPEC_WORKFLOW](SPEC_WORKFLOW.md). Без публикации, выкладки или изменения подписок.

| ID | Состояние | Проверка |
|---|---|---|
| P0-3224-A | Код: не начинать A-кривую по существенно просроченному музыкальному времени B | XCTest regression; native CI pending |
| P0-3224-B | Код: безопасная диагностика происхождения локального файла | Native CI and device pending |
| P0-3224-C | Открыто: физическая тишина при живом tap | iPhone/AirPods A/B compared to 1.1.1; neither PCM nor timers prove acoustic output |

Evidence (sanitized): transition t6 first B PCM at bar 1.10 (B start near 0.80), A planned gain was already zero at bar 1.32. Actual audible overlap window until promotion was about 1.5 s. A late start must not jump A into a mostly elapsed attenuation curve. Gate tolerates 300 ms beyond intended B entry, then uses the existing plain-next fallback before starting A DSP. The output gate logs its decision, planned/actual bar, wait and both gains. No work on real-time audio callback.

Marker on promoted deck: local source, 116 s buffer, active AVPlayer rate 1, gain 1, system volume .45, current tap both input/output alive, no bad blocks, unchanged A2DP route. Tiny same-item seek returned audible output per owner. The log did not measure physical output, and cannot distinguish download/Wave/TrackCache/Recent/stitch. New resolve.local_origin records only source category and booleans. Disabling track caching is a temporary experiment, not established root cause; existing files and other caches can still be used. Do not delete user downloads. The acoustic issue is not closed.

Verification: existing output/late-load XCTest plus testLateFreshOutputDoesNotJumpIntoFade. Native Swift/Xcode was not available to author locally; keep change on review branch until CI, then physical device acceptance. Compare normal transition, delayed B, no PCM, seek, route changes and ordinary queue. No raw owner logs committed.

## P0-3224-D — burst telemetry

- Both physical AVPlayer lanes: fresh lane PCM in/out dB, DSP program/mask/dip, current item position and buffered-ahead duration, session actual/preferred rate and I/O buffer, output channel and port counts, other-audio flag. The lane values describe the current graph, not physical sound or a newly completed seek.
- Immediate before/after old deck retirement and before promotion; on each accepted legacy handoff capture at 50/100/250/500/1000/2000/5000 ms even if the route generation stays the same. A marked silence captures the same checkpoints; explicit marked seek captures pending and completed windows. Every burst scoped by current operation, slot, item and/or marker, stops on cancellation/stale owner and does not recreate missed samples after suspension.
- No logging on the render callback, no microphone, no PCM samples, URLs or device names. Existing marker/flight system retained. Bounded route history per second raised from 3 to 8 KiB; session export size stays 2 MiB. Test asserts retention of five same-second records after ring eviction. Real-time workload and native compile still require CI/device acceptance.
- On next candidate: reproduce on the same AirPods and configured Yandex/SoundCloud cache; mark missing sound immediately, wait 2 seconds, use the existing explicit retry and report outcome. Compare exact slot/epoch/route and both lane peaks before/after. Do not equate healthy tap with audible headphone signal. Until device result, acoustic P0 remains open.
