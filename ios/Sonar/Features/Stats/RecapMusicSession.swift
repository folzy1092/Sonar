import Foundation

// Android — `android/app/src/main/java/com/folzy/sonar/features/stats/RecapMusicSession.kt` (очередь и возврат прежнего —
// `playback/RecapSession.kt`): менять в обоих местах.

/// Музыка итогов: включает трек №1 периода через обычный плеер, плавно набирает громкость и при закрытии
/// гасит и возвращает то, что играло до итогов (docs/COMMUNITY.md Э7). Листание карточек её не трогает.
@MainActor
final class RecapMusicSession {
    /// Одна на приложение: закрыли и сразу открыли итоги — второе открытие не гасит свою музыку.
    static let shared = RecapMusicSession()

    private(set) var active = false
    private var generation = 0
    /// Последний выставленный множитель громкости — затухание начинается с него, без скачка.
    private var gain = 0.0
    private static let stepNs: UInt64 = 30_000_000
    /// Сколько ждём, пока трек запустится, прежде чем считать, что он не играет.
    private static let startTimeout = 10.0

    private var settings: SettingsStore { SettingsStore.shared }
    var enabled: Bool { settings.bool("stats.recap_music") }

    func toggle(top: [TrackStat]) {
        let on = !enabled
        settings.set("stats.recap_music", on)
        if on { start(top: top) } else { Task { await stop() } }
    }

    /// Включить трек №1; повторный вызов (листание, перерисовка) ничего не делает.
    func start(top: [TrackStat]) {
        guard !active, enabled, !top.isEmpty else { return }
        active = true
        generation += 1
        let run = generation
        let engine = PlaybackEngine.shared
        engine.beginRecap()
        gain = 0
        engine.setRecapGain(0)
        Task {
            var tried = Set<String>()
            let offline = OfflineMode.shared.filter
            while let track = RecapMusic.pick(top, allowed: { offline.isAvailable($0.ref) }, skip: tried) {
                tried.insert(track.ref)
                guard run == generation else { return }
                guard engine.playRecap(track, title: t("Итоги")) else { break }
                if await waitStarted(track.ref, run: run) {
                    await ramp(rising: true, seconds: RecapMusic.fadeInSeconds, run: run)
                    return
                }
                if run != generation { return }
                // пока грузилось, включили своё — не перебиваем
                if !engine.isRecapQueue {
                    active = false
                    engine.endRecap()
                    return
                }
            }
            // играть нечем — итоги без музыки, прежнее состояние на месте
            if run == generation { await stop(instant: true) }
        }
    }

    /// Закрыли итоги или выключили звук: гасим и возвращаем прежнюю очередь на паузе.
    func stop(instant: Bool = false) async {
        guard active else { return }
        active = false
        generation += 1
        let run = generation
        let engine = PlaybackEngine.shared
        if engine.isRecapQueue, !instant {
            await ramp(rising: false, seconds: RecapMusic.fadeOutSeconds, run: run)
        }
        // перезапустили — снимок остаётся следующему start
        guard run == generation else { return }
        engine.endRecap()
    }

    /// Ждём, пока трек пойдёт; false — не открылся, его заменил чужой или вышло время.
    private func waitStarted(_ ref: String, run: Int) async -> Bool {
        let engine = PlaybackEngine.shared
        let deadline = Date().addingTimeInterval(Self.startTimeout)
        while Date() < deadline, run == generation {
            if engine.current?.ref != ref { return false }
            if engine.lastFailedRef == ref { return false }
            if engine.isPlaying { return true }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return false
    }

    /// Плавное изменение множителя громкости; прервётся, если сессию перезапустили.
    private func ramp(rising: Bool, seconds: Double, run: Int) async {
        let start = Date()
        let from = rising ? 1 : gain
        while run == generation {
            let t = Date().timeIntervalSince(start) / seconds
            gain = RecapMusic.fade(t, rising: rising) * from
            PlaybackEngine.shared.setRecapGain(gain)
            if t >= 1 { return }
            try? await Task.sleep(nanoseconds: Self.stepNs)
        }
    }
}
