import Foundation

// Зеркало — Android `core/stats/RecapMusic.kt` (сессия — `features/stats/RecapMusicSession.kt`, `playback/RecapSession.kt`): менять в обоих местах.
/// Музыка итогов (docs/COMMUNITY.md Э7): с первого слайда играет трек №1 периода. Чистые правила —
/// порт `windows/src/lib/recap-music.ts` (менять в обоих местах); сам плеер — `RecapMusicSession`.
enum RecapMusic {
    /// Сколько секунд трек плавно набирает громкость.
    static let fadeInSeconds = 1.5
    /// Затухание при закрытии короче входа: итоги уже ушли с экрана.
    static let fadeOutSeconds = 0.8

    /// Первый трек топа, который можно играть (`allowed`) и который ещё не пробовали (`skip`); нет — nil.
    static func pick(_ top: [TrackStat], allowed: (Track) -> Bool, skip: Set<String> = []) -> Track? {
        top.lazy.map(\.track).first { !$0.ref.isEmpty && !skip.contains($0.ref) && allowed($0) }
    }

    /// Множитель громкости на доле `t` (0…1) плавного входа или выхода: кубическое замедление.
    static func fade(_ t: Double, rising: Bool) -> Double {
        let k = max(0, min(1, t))
        let eased = 1 - pow(1 - k, 3)
        return rising ? eased : 1 - eased
    }
}
