import AVFoundation
import MediaToolbox
import os

/// Эквалайзер, тон, реверб, пространство (`Space.swift`) и нормализация громкости на iPhone: `MTAudioProcessingTap` в `AVAudioMix`
/// элемента плеера. Звук трека проходит через 12 фильтров (`Equalizer`), сдвиг тона (`PitchShifter`), реверб
/// (`Reverb`) и выравниватель (`Leveler`) — числа и формулы в `PlayerDSP.swift` и `SoundFX.swift`. Тон,
/// связанный со скоростью (slowed), — не здесь: его даёт сам AVPlayer (`audioTimePitchAlgorithm = .varispeed`).
///
/// Ограничение AVFoundation: `audioMix` работает только для файлов — Яндекс (mp3 / FLAC), SoundCloud через
/// Яндекс, прогрессивный mp3 SoundCloud и скачанные треки. Поток HLS (почти весь SoundCloud) AVPlayer
/// отдаёт мимо `audioMix` — там эквалайзер и нормализация не звучат (сказано в настройках).
enum AudioTap {
    /// Текущие настройки звука — одни на все элементы плеера.
    static let params = AudioTapParams()

    /// Подключить обработку к элементу. Звуковая дорожка известна, когда элемент готов (`readyToPlay`):
    /// тогда `tracks` у файла уже есть. Уже подключено или дорожки нет — ничего.
    /// leveler — выравнивать громкость на лету; у трека с громкостью от сервиса (R128 Яндекса) — нет:
    /// его уже выровняла громкость плеера (`Loudness`), второй раз не надо.
    /// blend — дек сведения (docs/BLEND.md §13): его цепочка стоит в тапе первой, без перехода — обход.
    @MainActor
    static func attach(to item: AVPlayerItem, leveler: Bool = true, blend: BlendDeckDSP? = nil) {
        guard item.audioMix == nil,
              let track = item.tracks.compactMap(\.assetTrack).first(where: { $0.mediaType == .audio }) else { return }
        guard let tap = makeTap(TapContext(params: params, leveler: leveler, blend: blend)) else { return }
        let input = AVMutableAudioMixInputParameters(track: track)
        input.audioTapProcessor = tap
        let mix = AVMutableAudioMix()
        mix.inputParameters = [input]
        item.audioMix = mix
    }

    /// Вне главного актора: обработчики зовёт звуковой поток, замыкание с главного актора упало бы на
    /// проверке изоляции.
    nonisolated private static func makeTap(_ context: TapContext) -> MTAudioProcessingTap? {
        let info = Unmanaged.passRetained(context).toOpaque()
        var callbacks = MTAudioProcessingTapCallbacks(
            version: Int32(kMTAudioProcessingTapCallbacksVersion_0),
            clientInfo: info,
            init: { _, clientInfo, storageOut in
                // контекст уже удержан passRetained — отпускает finalize
                storageOut.pointee = clientInfo
            },
            finalize: { tap in
                Unmanaged<TapContext>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).release()
            },
            prepare: { tap, maxFrames, format in
                Unmanaged<TapContext>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).takeUnretainedValue()
                    .prepare(format: format.pointee, maxFrames: Int(maxFrames))
            },
            unprepare: { tap in
                Unmanaged<TapContext>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).takeUnretainedValue().unprepare()
            },
            process: { tap, frames, _, buffers, framesOut, flagsOut in
                // кусок файла этого блока — по нему дек сведения знает такт перехода
                var range = CMTimeRange.invalid
                let context = Unmanaged<TapContext>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).takeUnretainedValue()
                let entered = mach_absolute_time()
                context.blend?.flight.enter(entered)
                defer { context.blend?.flight.finish(entered) }
                let status = MTAudioProcessingTapGetSourceAudio(tap, frames, buffers, flagsOut, &range, framesOut)
                let sourceReady = mach_absolute_time()
                context.blend?.flight.sourceReturned(entered)
                // Output parameters are undefined on source failure; never read them there.
                let timing = BlendPCMFlightTiming(entered: entered, sourceReady: sourceReady, requested: Int(frames),
                                                  flags: status == noErr ? flagsOut.pointee : 0)
                guard status == noErr else {
                    // GetSourceAudio's out parameters need not be set on error. The process
                    // callback still owes AVFoundation a defined count and flags on return.
                    framesOut.pointee = 0
                    flagsOut.pointee = 0
                    context.sourceFailed(timing, status: status)
                    return
                }
                if !context.process(buffers, frames: Int(framesOut.pointee), range: range, timing: timing) {
                    framesOut.pointee = 0
                    // Keep the successful source read's start/end flags, including on an empty final buffer.
                }
            }
        )
        // SDK 27 импортирует retained out-параметр непосредственно под ARC.
        #if compiler(>=6.4)
        var result: MTAudioProcessingTap?
        let status = MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks,
                                                MTAudioProcessingTapCreationFlags(kMTAudioProcessingTapCreationFlag_PostEffects), &result)
        #else
        var unmanaged: Unmanaged<MTAudioProcessingTap>?
        let status = MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks,
                                                MTAudioProcessingTapCreationFlags(kMTAudioProcessingTapCreationFlag_PostEffects), &unmanaged)
        let result = unmanaged?.takeRetainedValue()
        #endif
        guard status == noErr, let tap = result else {
            // init не позвали — удержание снимаем сами
            Unmanaged<TapContext>.fromOpaque(info).release()
            return nil
        }
        return tap
    }
}

/// Настройки звука для звукового потока: пишет главный поток, читает обработчик (замок, без ожидания —
/// занят, значит берём прежние).
final class AudioTapParams: Sendable {
    struct Values: Sendable {
        var gains: [Double] = Equalizer.flat
        var eqEnabled = true
        var preamp = EqualizerPreamp()
        var audition: EqualizerAudition?
        var normalize = false
        /// Множитель частоты своего тона (1 — без сдвига).
        var pitchRatio = 1.0
        /// Реверб 0…1 (0 — выключен).
        var reverb = 0.0
        /// Пространство 0…16 (0 — выключено, `Space.swift`).
        var space = 0
        /// Коррекция наушников AutoEq (`HeadphoneEQ`), до своего эквалайзера; nil или выключена — без неё.
        var headphone: HeadphoneProfile?
        var headphoneOn = false
        var version = 0
    }

    private let lock = OSAllocatedUnfairLock(initialState: Values())

    func update(gains: [Double], eqEnabled: Bool, normalize: Bool, compensate: Bool = false,
                rate: Double = 48_000, audition: EqualizerAudition? = nil) {
        let preamp = EqualizerPreamp(gains, enabled: eqEnabled && compensate, normalized: normalize, rate: rate)
        lock.withLock { values in
            values.preamp = preamp
            values.audition = eqEnabled ? audition : nil
            values.gains = gains
            values.eqEnabled = eqEnabled
            values.normalize = normalize
            values.version &+= 1
        }
    }

    /// Тон, реверб и пространство листа скорости (`PlaybackEngine.applyTempo`).
    func updateEffects(pitchRatio: Double, reverb: Double, space: Int = 0) {
        lock.withLock { values in
            guard values.pitchRatio != pitchRatio || values.reverb != reverb || values.space != space else { return }
            values.pitchRatio = pitchRatio
            values.reverb = reverb
            values.space = space
            values.version &+= 1
        }
    }

    /// Коррекция наушников: профиль из настройки и включена ли (удержание «без коррекции» — выключена).
    func updateHeadphones(_ profile: HeadphoneProfile?, on: Bool) {
        lock.withLock { values in
            guard values.headphone != profile || values.headphoneOn != on else { return }
            values.headphone = profile
            values.headphoneOn = on
            values.version &+= 1
        }
    }

    /// Новые значения, если поменялись с версии `seen`.
    func values(newerThan seen: Int) -> Values? {
        lock.withLockIfAvailable { values in values.version == seen ? nil : values } ?? nil
    }
}

/// Состояние одного элемента плеера. Всё, кроме init, — на звуковом потоке AVFoundation.
// Internal so regression tests can drive the actual tap callback path with owned buffers.
final class TapContext: @unchecked Sendable {
    private static let bands = Equalizer.frequencies.count
    private static let maxChannels = 8

    private let params: AudioTapParams
    /// Выравниватель для этого трека (нет — громкость уже выровнена по R128).
    private let useLeveler: Bool
    fileprivate let blend: BlendDeckDSP?
    private var version = -1
    private var sampleRate: Double = 44100
    private var ready = false
    private var channels = 0
    private var channelsPerBuffer = 0
    private var eqOn = false
    private var fadeFrames = 0
    private var fading = 0
    private var curve: [Double] = []
    private let priorCoefficients = UnsafeMutablePointer<FloatBiquad>.allocate(capacity: TapContext.bands)
    private let priorActive = UnsafeMutablePointer<Bool>.allocate(capacity: TapContext.bands)
    private let priorStates = UnsafeMutablePointer<BiquadState>.allocate(capacity: TapContext.bands * TapContext.maxChannels)
    private var monitor = EqualizerMonitor()
    private var normalize = false
    private var leveler = Leveler.State()
    private var pitchRatio = 1.0
    private var pitchOn = false
    private var reverbAmount: Float = 0
    private var reverbOn = false
    /// По каналу — создаются в `prepare`, в звуковом потоке только используются.
    private var shifters: [PitchShifter] = []
    private var reverbs: [Reverb] = []
    /// Пространство — на пару каналов 0 и 1 (моно — без него).
    private var spatializer: Spatializer?
    /// Коррекция наушников: предусиление и до `HeadphoneEQ.maxFilters` полос (свои память и коэффициенты).
    private static let hpBands = HeadphoneEQ.maxFilters
    private var hpOn = false
    private var hpCount = 0
    private var hpGain: Float = 1
    private let hpCoefficients = UnsafeMutablePointer<FloatBiquad>.allocate(capacity: TapContext.hpBands)
    private let hpStates = UnsafeMutablePointer<BiquadState>.allocate(capacity: TapContext.hpBands * TapContext.maxChannels)
    private let coefficients = UnsafeMutablePointer<FloatBiquad>.allocate(capacity: TapContext.bands)
    private let active = UnsafeMutablePointer<Bool>.allocate(capacity: TapContext.bands)
    private let states = UnsafeMutablePointer<BiquadState>.allocate(capacity: TapContext.bands * TapContext.maxChannels)

    init(params: AudioTapParams, leveler: Bool, blend: BlendDeckDSP?) {
        self.params = params
        self.useLeveler = leveler
        self.blend = blend
        priorCoefficients.initialize(repeating: FloatBiquad(.identity), count: Self.bands)
        priorActive.initialize(repeating: false, count: Self.bands)
        priorStates.initialize(repeating: BiquadState(), count: Self.bands * Self.maxChannels)
        coefficients.initialize(repeating: FloatBiquad(.identity), count: Self.bands)
        active.initialize(repeating: false, count: Self.bands)
        states.initialize(repeating: BiquadState(), count: Self.bands * Self.maxChannels)
        hpCoefficients.initialize(repeating: FloatBiquad(.identity), count: Self.hpBands)
        hpStates.initialize(repeating: BiquadState(), count: Self.hpBands * Self.maxChannels)
    }

    deinit {
        hpCoefficients.deallocate()
        hpStates.deallocate()
        priorCoefficients.deallocate()
        priorActive.deallocate()
        priorStates.deallocate()
        coefficients.deallocate()
        active.deallocate()
        states.deallocate()
    }

    /// Работаем только с float32 PCM (так AVPlayer отдаёт почти всегда); иное — пропускаем как есть.
    func prepare(format: AudioStreamBasicDescription, maxFrames: Int) {
        blend?.noteFormat(rate: format.mSampleRate, channels: Int(format.mChannelsPerFrame), maxFrames: maxFrames,
                          id: Int(format.mFormatID), flags: Int(format.mFormatFlags),
                          bits: Int(format.mBitsPerChannel), stride: Int(format.mBytesPerFrame))
        let isFloat = format.mFormatID == AudioFormatID(kAudioFormatLinearPCM)
            && format.mFormatFlags & AudioFormatFlags(kAudioFormatFlagIsFloat) != 0
            && format.mBitsPerChannel == 32
        sampleRate = format.mSampleRate > 0 ? format.mSampleRate : 44100
        channels = Int(format.mChannelsPerFrame)
        // Strides below index native Float samples; padded and big-endian LPCM need
        // a converter. Pass such formats through unchanged, never mutate padding as audio.
        let planar = format.mFormatFlags & AudioFormatFlags(kAudioFormatFlagIsNonInterleaved) != 0
        let isNative = format.mFormatFlags & AudioFormatFlags(kAudioFormatFlagIsBigEndian) == 0 // iOS is little-endian
        channelsPerBuffer = planar ? 1 : channels
        ready = isFloat && isNative && channels > 0 && channels <= Self.maxChannels
            && Int(format.mBytesPerFrame) == MemoryLayout<Float>.stride * channelsPerBuffer
        version = -1
        states.update(repeating: BiquadState(), count: Self.bands * Self.maxChannels)
        hpStates.update(repeating: BiquadState(), count: Self.hpBands * Self.maxChannels)
        let count = ready ? channels : 0
        fading = 0
        fadeFrames = max(1, Int(0.012 * EqualizerCurve.validRate(sampleRate)))
        curve = []
        monitor.prepare(rate: EqualizerCurve.validRate(sampleRate), count: count)
        shifters = (0 ..< count).map { _ in PitchShifter() }
        reverbs = (0 ..< count).map { Reverb(sampleRate: sampleRate, channel: $0) }
        spatializer = count >= 2 ? Spatializer(sampleRate: sampleRate) : nil
        if ready { blend?.prepare(sampleRate: sampleRate, channels: channels, maxFrames: maxFrames) }
    }

    func unprepare() {
        ready = false
        blend?.unprepare()
    }

    private func refresh() {
        // При быстром движении ползунка берём последний запрос после окончания
        // текущего перехода, не перескакивая посередине на новую цепочку.
        guard fading == 0, let values = params.values(newerThan: version) else { return }
        version = values.version
        normalize = values.normalize && useLeveler
        // эффект только что включился — с чистой памятью, без хвоста прошлого раза
        let wantPitch = abs(values.pitchRatio - 1) > 0.0005
        if wantPitch, !pitchOn { shifters.forEach { $0.reset() } }
        pitchOn = wantPitch
        pitchRatio = values.pitchRatio
        let wantReverb = values.reverb > 0.001
        if wantReverb, !reverbOn { reverbs.forEach { $0.reset() } }
        reverbOn = wantReverb
        reverbAmount = Float(min(1, values.reverb))
        spatializer?.set(on: values.space > 0, params: SpaceParams.of(values.space))
        // коррекция наушников: только что включилась или сменилась модель — память полос с нуля
        let hp = values.headphoneOn ? values.headphone : nil
        let hpFilters = hp.map { HeadphoneEQ.biquads($0, sampleRate: sampleRate) } ?? []
        let wasHp = hpOn
        hpOn = !hpFilters.isEmpty
        hpCount = min(hpFilters.count, Self.hpBands)
        hpGain = hp.map { Float(HeadphoneEQ.preampGain($0)) } ?? 1
        for i in 0 ..< hpCount { hpCoefficients[i] = FloatBiquad(hpFilters[i]) }
        if hpOn, !wasHp { hpStates.update(repeating: BiquadState(), count: Self.hpBands * Self.maxChannels) }
        let next = values.eqEnabled && !Equalizer.isFlat(values.gains)
        if !curve.isEmpty, next != eqOn || (next && curve != values.gains) {
            priorActive.update(from: active, count: Self.bands)
            priorCoefficients.update(from: coefficients, count: Self.bands)
            priorStates.update(from: states, count: Self.bands * Self.maxChannels)
            fading = fadeFrames
        }
        curve = values.gains
        eqOn = next
        monitor.update(eqOn ? values.audition : nil, gain: eqOn ? values.preamp.gain(at: sampleRate) : 1)
        let filters = Equalizer.filters(values.gains, sampleRate: sampleRate)
        for band in 0 ..< Self.bands {
            let filter = band < filters.count ? filters[band] : .identity
            let wasActive = active[band]
            active[band] = eqOn && !filter.isIdentity
            coefficients[band] = FloatBiquad(filter)
            // полоса только что включилась — с чистой памятью, без щелчка от старых значений
            if active[band], !wasActive {
                for channel in 0 ..< Self.maxChannels { states[channel * Self.bands + band] = BiquadState() }
            }
        }
    }

    func noteInvalidBlock() { blend?.noteInvalidBlock() }

    func sourceFailed(_ timing: BlendPCMFlightTiming, status: OSStatus) {
        noteInvalidBlock()
        blend?.recordFlight(timing, ended: timing.sourceReady, frames: 0, rate: sampleRate, mask: 1, error: status)
    }

    /// False only when the decoded count cannot safely be returned to the sink.
    @discardableResult
    func process(_ list: UnsafeMutablePointer<AudioBufferList>, frames: Int, range: CMTimeRange,
                 timing: BlendPCMFlightTiming? = nil) -> Bool {
        guard ready, frames > 0 else {
            noteInvalidBlock()
            if let timing {
                blend?.recordFlight(timing, ended: mach_absolute_time(), frames: frames, rate: sampleRate, mask: !ready ? 2 : 4)
            }
            return frames >= 0 // zero frames or an unsupported, untouched format
        }
        let buffers = UnsafeMutableAudioBufferListPointer(list)
        // framesOut alone is not evidence that the callback delivered readable PCM for this deck.
        let arrival = mach_absolute_time()
        var layout = BlendPCMLayout(frames: frames, channels: channels)
        var valid = true
        for b in buffers {
            if Int(b.mNumberChannels) != channelsPerBuffer ||
                !layout.add(channels: Int(b.mNumberChannels), bytes: Int(b.mDataByteSize), hasData: b.mData != nil) {
                valid = false
                break
            }
        }
        var inputSignal: Bool?, outputSignal: Bool?
        var inputPeak: Float?, outputPeak: Float?
        var effectsMask = 0
        // Probe only when the existing flight recorder is present. This does not affect DSP/admission.
        let measureStereo = timing != nil && blend != nil && channels == 2 && valid && layout.complete
        let beforeStereo = measureStereo ? Self.stereoProbe(buffers, frames: frames) : nil

        let sourceStart = Self.ms(range.start)
        defer {
            if valid && layout.complete {
                blend?.noteBlock(frames: frames, at: arrival, inputSignal: inputSignal, outputSignal: outputSignal,
                                 inputPeak: inputPeak, outputPeak: outputPeak, effectsMask: effectsMask, mediaStartMs: sourceStart)
            } else { noteInvalidBlock() }
            if let timing {
                let afterStereo = measureStereo ? Self.stereoProbe(buffers, frames: frames) : nil
                blend?.recordFlight(timing, ended: mach_absolute_time(), frames: frames, rate: sampleRate,
                                    mask: valid && layout.complete ? 0 : 8, mediaMs: sourceStart,
                                    input: inputPeak, output: outputPeak,
                                    tapChannels: valid && layout.complete ? channels : 0,
                                    tapLayout: channels == 1 ? 0 : channelsPerBuffer == 1 ? 2 : 1,
                                    beforeStereo: beforeStereo, afterStereo: afterStereo)
            }
        }
        // A short plane cannot back framesOut frames. Reject the entire block before
        // changing channel samples, filter histories, blend timeline or the leveler.
        guard valid && layout.complete else { return false }
        refresh()
        let blending = blend?.begin(startMs: sourceStart, durationMs: Self.ms(range.duration) ?? 0,
                                    frames: frames) == true
        if let edge = blend?.takeReturnEdge(), edge != 0, channels == 2, !pitchOn {
            let length = min(frames, Int(sampleRate * 0.08))
            for buffer in buffers {
                guard let data = buffer.mData?.assumingMemoryBound(to: Float.self) else { continue }
                for c in 0..<channelsPerBuffer {
                    BlendDeckDSP.smooth(data + c, stride: channelsPerBuffer, frames: length, delta: edge)
                }
            }
        }
        let levelerBusy = normalize || abs(leveler.gain - 1) > 0.001
        let space = spatializer.flatMap { $0.idle ? nil : $0 }
        if monitor.active { monitor.begin() }
        let effectsOn = fading > 0 || pitchOn || reverbOn || blending || space != nil || hpOn || monitor.active
        effectsMask = (eqOn ? 1 : 0) | (pitchOn ? 2 : 0) | (reverbOn ? 4 : 0) | (blending ? 8 : 0)
        effectsMask |= (space != nil ? 16 : 0) | (hpOn ? 32 : 0) | (levelerBusy ? 64 : 0)
        guard eqOn || effectsOn || levelerBusy else { return true }
        // Peak only, within the two already-existing passes. No new scan, logarithms, heap use or locks per sample.
        var inMax: Float = 0, outMax: Float = 0
        var inFinite = true, outFinite = true
        var sum: Double = 0
        var count = 0

        // 1. эквалайзер, тон и реверб на месте + сумма квадратов для оценки громкости (после них, как на ПК)
        var channelBase = 0
        for buffer in buffers {
            guard let data = buffer.mData?.assumingMemoryBound(to: Float.self) else { continue }
            let stride = max(1, Int(buffer.mNumberChannels))
            let length = min(frames, Int(buffer.mDataByteSize) / (MemoryLayout<Float>.size * stride))
            for c in 0 ..< stride where channelBase + c < Self.maxChannels {
                let state = states + (channelBase + c) * Self.bands
                let prior = priorStates + (channelBase + c) * Self.bands
                let hpState = hpStates + (channelBase + c) * Self.hpBands
                let hpN = hpOn ? hpCount : 0
                let hpPre = hpGain
                let channel = channelBase + c
                let shifter = pitchOn && channel < shifters.count ? shifters[channel] : nil
                let reverb = reverbOn && channel < reverbs.count ? reverbs[channel] : nil
                let ratio = pitchRatio
                let amount = reverbAmount
                let deck = blending ? blend : nil
                var i = c
                for frame in 0 ..< length {
                    var x = data[i]
                    if x.isFinite { inMax = max(inMax, abs(x)) } else { inFinite = false }
                    if let deck { x = deck.process(x, channel: channel, frame: frame) }
                    // 0. коррекция наушников — до своего эквалайзера (PACK_2 §2)
                    if hpN > 0 {
                        x *= hpPre
                        for band in 0 ..< hpN { x = hpState[band].process(x, hpCoefficients[band]) }
                    }
                    let dry = x
                    if eqOn {
                        for band in 0 ..< Self.bands where active[band] {
                            x = state[band].process(x, coefficients[band])
                        }
                    }
                    if frame < fading {
                        var before = dry
                        for band in 0 ..< Self.bands where priorActive[band] {
                            before = prior[band].process(before, priorCoefficients[band])
                        }
                        x += (before - x) * (Float(fading - frame) / Float(fadeFrames))
                    }
                    if monitor.active { x = monitor.process(dry, x, channel: channel) }
                    if let shifter { x = shifter.process(x, ratio: ratio) }
                    if let reverb { x = Reverb.mix(dry: x, wet: reverb.process(x), amount: amount) }
                    if eqOn || effectsOn { data[i] = x }
                    sum += Double(x) * Double(x)
                    i += stride
                }
                count += length
            }
            channelBase += stride
        }

        fading = max(0, fading - frames)
        monitor.end()
        inputPeak = inFinite ? inMax : nil
        inputSignal = inputPeak.map(BlendPCMObservation.signal)

        // 1б. пространство — по кадру сразу на оба канала: один буфер «через один» или два буфера по каналу
        if let space { Self.spatialize(space, buffers, frames: frames) }

        // 2. выравниватель: усиление плавно от прошлого к новому за блок; громче 0 дБ — мягкий предел
        let before = Float(leveler.gain)
        let after = Float(leveler.step(blockDb: Leveler.rmsDb(sumOfSquares: sum, count: count),
                                       dt: Double(frames) / sampleRate, enabled: normalize,
                                       held: blending))
        let boosting = eqOn || effectsOn || after > 1 || before > 1
        guard levelerBusy || boosting else { return true }
        if channels == 2 {
            // Геометрия уже проверена целиком выше: либо один плотный interleaved буфер,
            // либо две полные planar плоскости. Один коэффициент на L/R сохраняет ширину.
            let left = buffers[0].mData!.assumingMemoryBound(to: Float.self)
            let stride = channelsPerBuffer
            let right = stride == 2 ? left.advanced(by: 1) : buffers[1].mData!.assumingMemoryBound(to: Float.self)
            let step = (after - before) / Float(frames)
            var gain = before
            var i = 0
            for _ in 0 ..< frames {
                let (l, r) = StereoPeakLimiter.frame(left[i] * gain, right[i] * gain)
                left[i] = l; right[i] = r
                if l.isFinite, r.isFinite { outMax = max(outMax, abs(l), abs(r)) } else { outFinite = false }
                gain += step
                i += stride
            }
        } else {
            for buffer in buffers {
                guard let data = buffer.mData?.assumingMemoryBound(to: Float.self) else { continue }
                let stride = max(1, Int(buffer.mNumberChannels))
                let length = min(frames, Int(buffer.mDataByteSize) / (MemoryLayout<Float>.size * stride))
                guard length > 0 else { continue }
                let step = (after - before) / Float(length)
                var gain = before
                var i = 0
                for _ in 0 ..< length {
                    for c in 0 ..< stride {
                        let sample = StereoPeakLimiter.soft(data[i + c] * gain)
                        data[i + c] = sample
                        if sample.isFinite { outMax = max(outMax, abs(sample)) } else { outFinite = false }
                    }
                    gain += step
                    i += stride
                }
            }
        }
        outputPeak = outFinite ? outMax : nil
        outputSignal = outputPeak.map(BlendPCMObservation.signal)
        return true
    }

    /// Geometry is validated for the full frame count before this read-only probe.
    /// Exactly two channels only: never assume which speakers a multichannel format represents.
    private static func stereoProbe(_ buffers: UnsafeMutableAudioBufferListPointer,
                                    frames: Int) -> BlendPCMFlightBucket.Stereo? {
        guard let first = buffers.first, let a = first.mData?.assumingMemoryBound(to: Float.self) else { return nil }
        if first.mNumberChannels == 2 {
            return BlendPCMFlightBucket.Stereo.measure(frames: frames) { i in (a[i * 2], a[i * 2 + 1]) }
        }
        if first.mNumberChannels == 1, buffers.count == 2,
           let b = buffers[1].mData?.assumingMemoryBound(to: Float.self) {
            return BlendPCMFlightBucket.Stereo.measure(frames: frames) { i in (a[i], b[i]) }
        }
        return nil
    }

    private static func spatialize(_ space: Spatializer, _ buffers: UnsafeMutableAudioBufferListPointer, frames: Int) {
        guard let first = buffers.first, let a = first.mData?.assumingMemoryBound(to: Float.self) else { return }
        let size = MemoryLayout<Float>.size
        if first.mNumberChannels >= 2 {
            let stride = Int(first.mNumberChannels)
            let length = min(frames, Int(first.mDataByteSize) / (size * stride))
            var i = 0
            for _ in 0 ..< length {
                var l = a[i], r = a[i + 1]
                space.process(&l, &r)
                a[i] = l
                a[i + 1] = r
                i += stride
            }
        } else if buffers.count >= 2, let b = buffers[1].mData?.assumingMemoryBound(to: Float.self) {
            let length = min(frames, Int(first.mDataByteSize) / size, Int(buffers[1].mDataByteSize) / size)
            for i in 0 ..< length {
                var l = a[i], r = b[i]
                space.process(&l, &r)
                a[i] = l
                b[i] = r
            }
        }
    }

    /// Время в мс; неизвестное или бесконечное — nil.
    private static func ms(_ time: CMTime) -> Double? {
        guard time.isValid, time.isNumeric else { return nil }
        let sec = time.seconds
        return sec.isFinite ? sec * 1000 : nil
    }
}
