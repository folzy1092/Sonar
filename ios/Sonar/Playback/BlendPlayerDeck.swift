import AVFoundation
import Foundation

// Дек сведения поверх элемента AVQueuePlayer (docs/BLEND.md §13): время, скорость и высота — у плеера и элемента,
// кривые перехода — в `BlendDeckDSP`, который стоит первым в тапе элемента (`AudioTap.attach(blend:)`).
// HLS тап не пропускает — у такого дека из всей программы остаётся только громкость: её шагает
// `BlendDeckAutomation` раз в 50 мс и ставит в `player.volume` (без фильтров, эха и сдвига тона).
// Один дек — один элемент: цепочка обработки живёт со своим элементом и не делится между треками.

@MainActor
final class BlendPlayerDeck: BlendDeckControl {
    static let hlsStepSec = 0.05

    let player: AVQueuePlayer
    let item: AVPlayerItem
    let hls: Bool
    let dsp = BlendDeckDSP()
    /// Громкость дека без сведения (нормализация трека) — HLS умножает на неё громкость кривых.
    var baseGain = 1.0
    /// Громкость кривых у HLS (у файла — всегда 1, громкость в тапе).
    private(set) var hlsGain = 1.0

    private var automation = BlendDeckAutomation()
    private var stepper: Task<Void, Never>?
    /// Провал перед перемоткой: номер последней и идёт ли он (HLS — громкость 0 поверх кривых).
    private var seekToken = 0
    private var dipped = false
    private var renderGate = BlendRenderGate()

    init(player: AVQueuePlayer, item: AVPlayerItem, hls: Bool) {
        self.player = player
        self.item = item
        self.hls = hls
        dsp.setSpeed(Double(player.defaultRate))
    }

    /// Элемент ещё стоит в своём плеере (дек не отпущен и не заменён).
    var isLoaded: Bool { player.items().contains { $0 === item } }

    var currentTime: Double {
        get {
            let t = item.currentTime().seconds
            return t.isFinite ? t : 0
        }
        set {
            item.seek(to: CMTime(seconds: max(0, newValue), preferredTimescale: 600),
                      toleranceBefore: .zero, toleranceAfter: .zero, completionHandler: nil)
        }
    }

    var rate: Double {
        get { Double(player.defaultRate) }
        set {
            let r = Float(newValue)
            player.defaultRate = r
            dsp.setSpeed(newValue)
            if player.rate != 0 { player.rate = r }
        }
    }

    var preservesPitch: Bool {
        get { item.audioTimePitchAlgorithm != .varispeed }
        set {
            let algorithm: AVAudioTimePitchAlgorithm = newValue ? .timeDomain : .varispeed
            if item.audioTimePitchAlgorithm != algorithm { item.audioTimePitchAlgorithm = algorithm }
        }
    }

    var isPaused: Bool { player.timeControlStatus == .paused }

    func outputConfirmed() -> Bool {
        guard !hls, player.currentItem === item, item.status == .readyToPlay,
              player.timeControlStatus == .playing else {
            renderGate.reset()
            return false
        }
        let block = dsp.latestPCMBlock
        guard block > 0 else {
            renderGate.reset()
            return false
        }
        return renderGate.accept(block: block, age: BlendClock.now() - BlendClock.seconds(ticks: block))
    }

    func play() {
        renderGate.reset()
        dsp.setSpeed(Double(player.defaultRate))
        player.playImmediately(atRate: player.defaultRate)
    }

    func pause() {
        renderGate.reset()
        player.pause()
    }

    func blendStart(_ program: BlendDeckProgram?, echoDelaySec: Double) {
        guard hls else {
            dsp.start(program, echoDelaySec: echoDelaySec)
            return
        }
        automation.start(program)
        step()
    }

    func blendRamp(_ ramp: BlendRamp) {
        guard hls else {
            dsp.ramp(ramp)
            return
        }
        automation.enqueue(ramp)
        step()
    }

    func blendShift(_ ratio: Double) {
        // у HLS сдвига тона нет: тап к потоку не подключается
        if !hls { dsp.setShift(ratio) }
    }

    /// Перемотка в фазу: провал громкости 10 мс → перемотка точно (без допуска) → громкость обратно за 10 мс.
    /// Провал — не рампа кривых: у файла отдельный множитель в `BlendDeckDSP`, у HLS — флаг поверх `player.volume`.
    /// `done` зовётся всегда (если дек жив): задержка от запроса до конца перемотки, с; nil — не вышла или отменена.
    func blendSeek(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        seekToken &+= 1
        let token = seekToken
        renderGate.reset()
        setDip(true)
        let target = CMTime(seconds: max(0, sec), preferredTimescale: 600)
        let asked = ProcessInfo.processInfo.systemUptime
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(BlendController.dipSec * 1_000_000_000))
            guard let self else { return }
            guard token == self.seekToken else {
                done(nil)
                return
            }
            // seek у элемента не в `.readyToPlay` бросает NSException — тогда просто возвращаем громкость
            guard self.item.status == .readyToPlay else {
                self.endDip(token)
                done(nil)
                return
            }
            self.item.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
                // обработчик AVPlayerItem — не на главном потоке: время берём тут, всё остальное — на главном акторе
                let ready = ProcessInfo.processInfo.systemUptime
                Task { @MainActor in
                    if let self, self.seekToken == token {
                        self.renderGate.reset()
                        self.endDip(token)
                    }
                    done(finished ? ready - asked : nil)
                }
            }
        }
    }

    /// Поставить молчащий B на место заранее (дек на паузе): точная перемотка без провала громкости, потом прогрев
    /// (`preroll`) — к `play()` буфер уже полный. Не `.readyToPlay` — `done(nil)`, старт поставит B перемоткой сам.
    func blendCue(toSec sec: Double, done: @escaping @MainActor @Sendable (Double?) -> Void) {
        guard item.status == .readyToPlay else {
            done(nil)
            return
        }
        seekToken &+= 1
        let token = seekToken
        renderGate.reset()
        // `load` уже поставил элемент на эту секунду: перемотка не нужна, только прогрев
        if abs(currentTime - sec) < 0.001 {
            prerollIfPossible()
            done(0)
            return
        }
        let target = CMTime(seconds: max(0, sec), preferredTimescale: 600)
        let asked = ProcessInfo.processInfo.systemUptime
        item.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
            let ready = ProcessInfo.processInfo.systemUptime
            Task { @MainActor in
                guard let self, self.seekToken == token else {
                    done(nil)
                    return
                }
                if finished { self.prerollIfPossible() }
                done(finished ? ready - asked : nil)
            }
        }
    }

    /// `preroll` бросает исключение, если игрок не `.readyToPlay`, уже играет или элемент уже не его текущий.
    private func prerollIfPossible() {
        guard player.status == .readyToPlay, player.rate == 0, player.currentItem === item else { return }
        player.preroll(atRate: player.defaultRate, completionHandler: nil)
    }

    private func setDip(_ down: Bool) {
        if hls {
            dipped = down
            if down { player.volume = 0 }
        } else {
            dsp.setDip(down)
        }
    }

    /// Перемотка кончилась (или её отменила другая): громкость назад, если за это время не началась новая.
    private func endDip(_ token: Int) {
        guard token == seekToken else { return }
        setDip(false)
        if hls { player.volume = Float(baseGain * hlsGain) }
    }

    /// Дек отпущен: обычный звук и никаких шагов громкости.
    func stop() {
        renderGate.reset()
        seekToken &+= 1
        let wasDipped = dipped
        dipped = false
        stepper?.cancel()
        stepper = nil
        if hls {
            // отпустили посреди провала: громкость была в нуле, а `endDip` уже не вызовется
            if wasDipped { player.volume = Float(baseGain) }
            automation.start(nil)
            hlsGain = 1
        } else {
            dsp.start(nil, echoDelaySec: 0)
        }
    }

    // MARK: - HLS: громкость по кривым

    private func step() {
        guard stepper == nil else { return }
        stepper = Task { [weak self] in
            var last = Date()
            while !Task.isCancelled {
                guard let self else { return }
                let now = Date()
                let values = self.automation.step(ms: self.currentTime * 1000, dt: now.timeIntervalSince(last))
                last = now
                self.hlsGain = values.gain
                // идёт провал перед перемоткой — громкость держим в нуле, вернёт её `endDip`
                self.player.volume = self.dipped ? 0 : Float(self.baseGain * values.gain)
                if self.automation.isIdle {
                    self.stepper = nil
                    return
                }
                try? await Task.sleep(nanoseconds: UInt64(Self.hlsStepSec * 1_000_000_000))
            }
        }
    }
}
