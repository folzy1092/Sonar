import Observation

/// Превью перемотки разделено между полосой и временем. Весь плеер наблюдает
/// только начало и конец жеста для защиты от скрытия управления, а не каждый отсчёт под пальцем.
@MainActor
@Observable
final class PlayerScrubReadout {
    private(set) var position: Double?
    private(set) var active = false

    func update(_ next: Double?) {
        if position != next { position = next }
        let nextActive = next != nil
        if active != nextActive { active = nextActive }
    }
}
