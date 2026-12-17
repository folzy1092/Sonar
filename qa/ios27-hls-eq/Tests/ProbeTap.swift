import AVFoundation
import MediaToolbox
import os

#if compiler(>=6.4)
/// Изолированный измеритель для QA; ничего не подключает в приложении Sonar.
@available(iOS 27, *)
final class ProbeTap: Sendable {
    private static let tones = [250.0, 4000.0]
    private static let preferredSampleRate = 48_000.0
    // Средние части четырёх сегментов, потом короткие окна на трёх границах.
    // Длительность сегментов проверяет генератор фикстуры (около двух секунд).
    private static let windows = [0.50..<1.50, 2.50..<3.50, 4.50..<5.50, 6.50..<7.50,
                                  1.94..<2.10, 3.94..<4.10, 5.94..<6.10]

    struct Bucket: Sendable {
        var count = 0
        var energyIn = 0.0, energyOut = 0.0
        var in250Cos = 0.0, in250Sin = 0.0, out250Cos = 0.0, out250Sin = 0.0
        var in4kCos = 0.0, in4kSin = 0.0, out4kCos = 0.0, out4kSin = 0.0

        mutating func add(input: Float, output: Float, at time: Double) {
            let a = 2 * Double.pi * ProbeTap.tones[0] * time
            let b = 2 * Double.pi * ProbeTap.tones[1] * time
            let ca = cos(a), sa = sin(a), cb = cos(b), sb = sin(b)
            let x = Double(input), y = Double(output)
            count += 1
            energyIn += x * x
            energyOut += y * y
            in250Cos += x * ca; in250Sin += x * sa; out250Cos += y * ca; out250Sin += y * sa
            in4kCos += x * cb; in4kSin += x * sb; out4kCos += y * cb; out4kSin += y * sb
        }

        var rmsIn: Double { (energyIn / Double(max(1, count))).squareRoot() }
        var rmsOut: Double { (energyOut / Double(max(1, count))).squareRoot() }
        var amplitude250: Double { 2 * hypot(in250Cos, in250Sin) / Double(max(1, count)) }
        var amplitude4k: Double { 2 * hypot(in4kCos, in4kSin) / Double(max(1, count)) }
        var gain250: Double { 20 * log10(hypot(out250Cos, out250Sin) / hypot(in250Cos, in250Sin)) }
        var gain4k: Double { 20 * log10(hypot(out4kCos, out4kSin) / hypot(in4kCos, in4kSin)) }
    }

    struct ShortWindow: Sendable {
        var count = 0
        var energyIn = 0.0, energyOut = 0.0

        mutating func add(input: Float, output: Float) {
            let x = Double(input), y = Double(output)
            count += 1
            energyIn += x * x
            energyOut += y * y
        }

        var rmsIn: Double { (energyIn / Double(max(1, count))).squareRoot() }
        var rmsOut: Double { (energyOut / Double(max(1, count))).squareRoot() }
    }

    struct Stats: Sendable {
        var prepares = 0
        var frames = 0
        var callbacks = 0
        var sampleRate = 0.0
        var format = "not called"
        var buckets = Array(repeating: Bucket(), count: ProbeTap.windows.count)
        // 16 фиксированных окон по 10 мс на каждую границу. Не даём среднему RMS скрыть тишину.
        var shortWindows = Array(repeating: ShortWindow(), count: 48)
    }

    private struct Slot: Sendable {
        var filter250 = BiquadState()
        var filter4k = BiquadState()
    }

    private struct Data: Sendable {
        var stats = Stats()
        var channels = Array(repeating: Slot(), count: 8)
        var supportedFormat = false
        var low = FloatBiquad(.identity), high = FloatBiquad(.identity)
    }

    private let state = OSAllocatedUnfairLock(initialState: Data())
    func snapshot() -> Stats { state.withLock { $0.stats } }

    private func prepare(_ format: AudioStreamBasicDescription) {
        let flags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked
        let byteSwap = format.mFormatFlags & kAudioFormatFlagIsBigEndian != 0
        let supported = format.mFormatID == kAudioFormatLinearPCM && format.mFormatFlags & flags == flags
            && !byteSwap && (32_000...192_000).contains(format.mSampleRate) && format.mBitsPerChannel == 32
            && (1...8).contains(format.mChannelsPerFrame)
        var gains = Equalizer.flat
        gains[3] = 9    // 250 Hz
        gains[7] = -9   // 4000 Hz
        let filters = Equalizer.filters(gains, sampleRate: supported ? format.mSampleRate : Self.preferredSampleRate)
        state.withLock {
            $0.low = FloatBiquad(filters[3])
            $0.high = FloatBiquad(filters[7])
            $0.stats.sampleRate = format.mSampleRate
            $0.stats.prepares += 1
            $0.stats.format = "\(format.mSampleRate) Hz, \(format.mChannelsPerFrame) channels, flags \(format.mFormatFlags), \(format.mBitsPerChannel) bits"
            $0.supportedFormat = supported
            for i in $0.channels.indices { $0.channels[i] = Slot() }
        }
    }

    private func process(_ raw: UnsafeMutablePointer<AudioBufferList>, frames: Int) {
        guard frames > 0 else { return }
        // Callback PCM belongs to AVFoundation and never leaves this synchronous closure.
        _ = state.withLockIfAvailableUnchecked { data in
            data.stats.callbacks += 1
            guard data.supportedFormat else { return }
            var channelBase = 0
            let buffers = UnsafeMutableAudioBufferListPointer(raw)
            for buffer in buffers {
                let stride = Int(buffer.mNumberChannels)
                guard stride > 0 else { continue }
                defer { channelBase += stride }
                guard let samples = buffer.mData?.assumingMemoryBound(to: Float.self) else { continue }
                let length = min(frames, Int(buffer.mDataByteSize) / (MemoryLayout<Float>.size * stride))
                for channel in 0..<stride where channelBase + channel < data.channels.count {
                    var slot = data.channels[channelBase + channel]
                    for i in 0..<length {
                        let j = i * stride + channel
                        let input = samples[j]
                        let low = slot.filter250.process(input, data.low)
                        let output = slot.filter4k.process(low, data.high)
                        samples[j] = output
                        if channelBase == 0 && channel == 0 {
                            let absoluteFrame = data.stats.frames + i
                            let time = Double(absoluteFrame) / data.stats.sampleRate
                            for window in Self.windows.indices where Self.windows[window].contains(time) {
                                data.stats.buckets[window].add(input: input, output: output, at: time)
                                if window >= 4 {
                                    let j = min(15, max(0, Int((time - Self.windows[window].lowerBound) * 100)))
                                    data.stats.shortWindows[(window - 4) * 16 + j].add(input: input, output: output)
                                }
                            }
                        }
                    }
                    data.channels[channelBase + channel] = slot
                }
            }
            data.stats.frames += frames
        }
    }

    @MainActor
    func install(on item: AVPlayerItem, track: AVAssetTrack? = nil, preferred: Bool = false) throws {
        let tap = try makeTap(preferred: preferred)
        let input = AVMutableAudioMixInputParameters(track: track)
        if track == nil { input.trackID = AVAudioMixInputParametersTrackID.mixID.rawValue }
        input.audioTapProcessor = tap
        let mix = AVMutableAudioMix()
        mix.inputParameters = [input]
        item.audioMix = mix
    }

    // C callbacks AVFoundation приходят не на главный актор.
    nonisolated private func makeTap(preferred: Bool) throws -> MTAudioProcessingTap {
        // Только для собственного fixture. Не загружаем/не интерпретируем никакие
        // дорожки AVAssetTrack: mixID относится к звуку AVPlayerItem целиком.
        let retained = Unmanaged.passRetained(self)
        var callbacks = MTAudioProcessingTapCallbacks(
            version: Int32(kMTAudioProcessingTapCallbacksVersion_0), clientInfo: retained.toOpaque(),
            init: { _, context, storage in storage.pointee = context },
            finalize: { tap in
                Unmanaged<ProbeTap>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).release()
            },
            prepare: { tap, _, format in
                Unmanaged<ProbeTap>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).takeUnretainedValue()
                    .prepare(format.pointee)
            },
            unprepare: nil,
            process: { tap, frames, _, buffers, framesOut, flagsOut in
                framesOut.pointee = 0
                flagsOut.pointee = 0
                let result = MTAudioProcessingTapGetSourceAudio(tap, frames, buffers, flagsOut, nil, framesOut)
                guard result == noErr else { return }
                Unmanaged<ProbeTap>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).takeUnretainedValue()
                    .process(buffers, frames: Int(framesOut.pointee))
            }
        )
        let flags = MTAudioProcessingTapCreationFlags(kMTAudioProcessingTapCreationFlag_PostEffects)
        var tap: MTAudioProcessingTap?
        let status: OSStatus
        if preferred {
            guard let format = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: Self.preferredSampleRate,
                                             channels: 1, interleaved: true) else {
                retained.release()
                throw NSError(domain: "HLSEQProbe.format", code: 1)
            }
            status = MTAudioProcessingTapCreateWithPreferredFormat(
                kCFAllocatorDefault, &callbacks, flags, format.formatDescription, &tap
            )
        } else {
            status = MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks, flags, &tap)
        }
        guard status == noErr, let tap else {
            retained.release()
            throw NSError(domain: "HLSEQProbe.tap", code: Int(status))
        }
        return tap
    }
}
#endif
