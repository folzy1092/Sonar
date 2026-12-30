---
name: sonar-audio-regression
description: Investigate Sonar playback regressions such as disappearing audio, track-transition silence, rate jumps, handoff stalls or audible glitches. Use for Blend, AVPlayer and Bluetooth P0 diagnosis; not for unrelated interface changes or adding speculative effects.
---

# Sonar audio regression

Read the relevant scope in `AGENTS.md`. Establish current SHA, exact app build and working comparison build; user hearing, digital PCM and tests are separate evidence. Never infer AirPods output from a valid PCM block alone.

## Find the right layer

- For iPhone missing sound: `docs/SONAR_IOS_BLUETOOTH_AUDIO_P0.md`, its progress ledger, and the newest relevant regression document. For rate changes: `docs/SONAR_BLEND_SPEED_BOUNDARY.md`. For general transitions use `docs/BLEND.md`. Historical docs and known-good builds are evidence, not today's source.
- In `ios/Sonar/Playback/` trace `PlaybackEngine.swift`, `BlendPlayerDeck.swift`, `BlendRateReturn.swift`, `PlaybackRoute.swift`, `PlaybackRouteTrace.swift`, `RenderDeck.swift`, `RenderOutput.swift` and `AudioTap.swift` according to the active path. Follow the actual route, item/deck, operation epoch and callback ownership before changing transport.
- Use current `ios/scripts/analyze_playback.py`, `ios/scripts/playback_report.py` and the relevant existing test script after checking its help/source and inputs. For other platforms locate the corresponding engine via `docs/MAP.md`.

## Controlled reproduction

1. Mark exact silence/speed-change time and build without exposing raw log identities. Compare HLS→local and local→local on the identical device, route, settings and queue with the established working build. Change one condition at a time; a new synthetic PCM test is not a physical experiment.
2. Correlate transport clocks, route/session interruption, active item/ownership, both deck volumes, speed, buffer, PCM before/after effects and output observation. Distinguish cancellation, stale callback and system route change. If Siri, spatial stereo or seek restores sound, log that observation without claiming a proven system bug.
3. Pick one evidence-backed correction with a regression test that fails before and passes after. Preserve EQ/Blend and user options unless specifically asked to change them. Avoid repeated blind rate commands, blanket disablement or reset as a claimed root fix.
4. For this P0, follow the current physical acceptance criteria in the ledger: separate digital tests/CI from audible natural transitions on the same iPhone, without seek-based recovery. If logs cannot identify the cause, report what missing observable data would discriminate it. Keep the issue open until the required device series passes.
