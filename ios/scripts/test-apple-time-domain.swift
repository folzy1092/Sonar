// Только контрольная ветвь B04. Читаем сжатую по времени композицию офлайн тем же
// алгоритмом .timeDomain, который выбирает BlendPlayerDeck. Маршрут AVPlayer здесь не участвует.
import AVFoundation
import Foundation

enum AppleTimeDomain {
    static func render(rate: Double, sample: @Sendable (Int) -> SIMD2<Float>) async throws -> (left: [Float], right: [Float]) {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".wav")
        defer { try? FileManager.default.removeItem(at: url) }
        let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2)!
        let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 144_000)!
        buffer.frameLength = buffer.frameCapacity
        let channels = buffer.floatChannelData!
        for i in 0..<Int(buffer.frameLength) {
            let x = sample(i)
            channels[0][i] = x.x
            channels[1][i] = x.y
        }
        try AVAudioFile(forWriting: url, settings: format.settings).write(from: buffer)
        let asset = AVURLAsset(url: url)
        let composition = AVMutableComposition()
        let track = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid)!
        let range = CMTimeRange(start: .zero, duration: CMTime(value: 144_000, timescale: 48_000))
        guard let source = try await asset.loadTracks(withMediaType: .audio).first else { throw CocoaError(.fileReadCorruptFile) }
        try track.insertTimeRange(range, of: source, at: .zero)
        track.scaleTimeRange(range, toDuration: CMTime(seconds: 3 / rate, preferredTimescale: 48_000))
        let reader = try AVAssetReader(asset: composition)
        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: 2,
            AVLinearPCMBitDepthKey: 32, AVLinearPCMIsFloatKey: true, AVLinearPCMIsNonInterleaved: false,
        ]
        let output = AVAssetReaderAudioMixOutput(audioTracks: [track], audioSettings: settings)
        output.audioTimePitchAlgorithm = .timeDomain
        reader.add(output)
        guard reader.startReading() else { throw reader.error ?? CocoaError(.fileReadUnknown) }
        defer { reader.cancelReading() }
        var left = [Float](), right = [Float]()
        while left.count < 96_000, let block = output.copyNextSampleBuffer() {
            guard let data = block.dataBuffer else { throw CocoaError(.fileReadCorruptFile) }
            let frames = block.numSamples
            var interleaved = [Float](repeating: 0, count: frames * 2)
            let status = CMBlockBufferCopyDataBytes(data, atOffset: 0, dataLength: frames * 8, destination: &interleaved)
            guard status == noErr else { throw CocoaError(.fileReadCorruptFile) }
            for i in 0..<min(frames, 96_000-left.count) {
                left.append(interleaved[2 * i])
                right.append(interleaved[2 * i + 1])
            }
        }
        guard left.count == 96_000 else { throw reader.error ?? CocoaError(.fileReadUnknown) }
        return (left, right)
    }
}
