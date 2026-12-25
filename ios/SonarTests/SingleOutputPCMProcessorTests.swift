import AVFoundation
import AudioToolbox
import XCTest
@testable import Sonar

final class SingleOutputPCMProcessorTests: XCTestCase {
    private func format(rate: Double = 48_000, stereo: Bool = true,
                        interleaved: Bool = false) throws -> AVAudioFormat {
        try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: rate,
                                    channels: stereo ? 2 : 1, interleaved: interleaved))
    }

    private func buffer(_ format: AVAudioFormat, count: AVAudioFrameCount = 512,
                        start: Int = 0) throws -> AVAudioPCMBuffer {
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: count))
        pcm.frameLength = count
        let p = try XCTUnwrap(pcm.floatChannelData)
        for i in 0..<Int(count) {
            let t = Double(i + start) / format.sampleRate
            p[0][i] = Float(0.91 * sin(2 * .pi * 384 * t))
            if format.channelCount == 2 { p[1][i] = Float(-0.49 * cos(2 * .pi * 713 * t)) }
        }
        return pcm
    }

    private func params(_ settings: AudioTapParams.Values) -> AudioTapParams {
        let p = AudioTapParams()
        p.update(gains: settings.gains, eqEnabled: settings.eqEnabled, normalize: settings.normalize)
        p.updateEffects(pitchRatio: settings.pitchRatio, reverb: settings.reverb, space: settings.space)
        p.updateHeadphones(settings.headphone, on: settings.headphoneOn)
        return p
    }

    private func equal(_ a: AVAudioPCMBuffer, _ b: AVAudioPCMBuffer,
                       file: StaticString = #filePath, line: UInt = #line) throws {
        XCTAssertEqual(a.frameLength, b.frameLength, file: file, line: line)
        let lhs = try XCTUnwrap(a.floatChannelData), rhs = try XCTUnwrap(b.floatChannelData)
        for c in 0..<2 {
            for i in 0..<Int(a.frameLength) {
                XCTAssertEqual(lhs[c][i], rhs[c][i], accuracy: 1e-6, file: file, line: line)
            }
        }
    }

    func testSnapshotUsesActualTapEQPitchReverbHeadphonesAndLimiterAcrossChunks() throws {
        var settings = AudioTapParams.Values()
        settings.gains[3] = 8; settings.gains[8] = -3; settings.normalize = true
        settings.pitchRatio = 1.12; settings.reverb = 0.21; settings.space = 3
        settings.headphone = HeadphoneProfile(id: "synthetic", name: "synthetic", source: "test", form: nil,
            preampDb: -1, filters: [HeadphoneFilter(type: .pk, fc: 750, q: 1, gainDb: 2)])
        settings.headphoneOn = true
        for rate in [44_100.0, 48_000.0] {
            let f = try format(rate: rate)
            let processor = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: settings, leveler: true)
            let reference = TapContext(params: params(settings), leveler: true, blend: BlendDeckDSP())
            reference.prepare(format: f.streamDescription.pointee, maxFrames: Int(SingleOutputPCMProcessor.maxChunkFrames))
            defer { reference.unprepare() }
            for i in 0..<16 {
                let a = try buffer(f, count: 512, start: i * 512), b = try buffer(f, count: 512, start: i * 512)
                let at = Int64(i * 512)
                try processor.process(a, startingFrame: at)
                XCTAssertTrue(reference.process(b.mutableAudioBufferList, frames: 512,
                    range: CMTimeRange(start: CMTime(value: at, timescale: Int32(rate)), duration: CMTime(value: 512, timescale: Int32(rate)))))
                try equal(a, b)
            }
            XCTAssertEqual(processor.nextFrame, 8192)
        }
    }

    func testHotStereoRetainsItsAsymmetricRatioAcrossBoundedChunks() throws {
        let f = try format()
        var settings = AudioTapParams.Values(); settings.gains[0] = 6
        let processor = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: settings, leveler: false)
        // Same 8192-frame DC gain test as the production limiter test, but with two worker-sized chunks.
        for chunk in 0..<2 {
            let pcm = try buffer(f, count: 4096)
            let channels = try XCTUnwrap(pcm.floatChannelData)
            for i in 0..<4096 { channels[0][i] = 0.85; channels[1][i] = 0.75 }
            try processor.process(pcm, startingFrame: Int64(chunk * 4096))
            if chunk == 1 {
                let left = channels[0][4095], right = channels[1][4095]
                XCTAssertGreaterThan(left, 0.9)
                XCTAssertLessThanOrEqual(left, 1)
                XCTAssertLessThan(right, left - 0.08)
                XCTAssertEqual(right / left, 0.75 / 0.85, accuracy: 0.008)
            }
        }
        XCTAssertEqual(processor.nextFrame, 8192)
    }

    func testStereoAndPerSourceHistoryIsolation() throws {
        let f = try format()
        var s = AudioTapParams.Values(); s.gains[4] = 6
        let a = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: s, leveler: false)
        let b = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: s, leveler: false)
        let first = try buffer(f); try a.process(first, startingFrame: 0)
        // A's warm filter state must not leak into B; B matches a newly created third source.
        let fresh = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: s, leveler: false)
        let newB = try buffer(f), newC = try buffer(f)
        try b.process(newB, startingFrame: 0); try fresh.process(newC, startingFrame: 0)
        try equal(newB, newC)
        let channels = try XCTUnwrap(newB.floatChannelData)
        XCTAssertTrue((0..<Int(newB.frameLength)).contains { abs(channels[0][$0] - channels[1][$0]) > 0.1 })
        XCTAssertEqual(a.nextFrame, 512)
        var changed = s; changed.gains[2] = 1
        XCTAssertFalse(b.matches(changed)); XCTAssertTrue(a.matches(s))
        // Seek creates new state only for selected source, from an exact nonzero frame.
        let seek = try SingleOutputPCMProcessor(format: f, startFrame: 12345, parameters: s, leveler: false)
        try seek.process(try buffer(f), startingFrame: 12345)
        XCTAssertEqual(seek.nextFrame, 12857); XCTAssertEqual(b.nextFrame, 512)
    }

    func testRejectsStaleGapWrongFormatAndNonFiniteBeforeMutation() throws {
        let f = try format()
        var s = AudioTapParams.Values(); s.gains[2] = 5
        let p = try SingleOutputPCMProcessor(format: f, startFrame: 100, parameters: s, leveler: false)
        let a = try buffer(f), original = try buffer(f)
        for at in [Int64(99), 101] {
            XCTAssertThrowsError(try p.process(a, startingFrame: at)) { XCTAssertEqual($0 as? SingleOutputPCMProcessor.Failure, .invalidPosition) }
        }
        try equal(a, original)
        XCTAssertThrowsError(try p.process(try buffer(try format(rate: 44_100)), startingFrame: 100))
        XCTAssertThrowsError(try p.process(try buffer(f, count: 4097), startingFrame: 100))
        let channels = try XCTUnwrap(a.floatChannelData)
        channels[1][4] = .nan
        XCTAssertThrowsError(try p.process(a, startingFrame: 100)) { XCTAssertEqual($0 as? SingleOutputPCMProcessor.Failure, .nonFiniteInput) }
        XCTAssertTrue(channels[1][4].isNaN)
        channels[1][4] = try XCTUnwrap(original.floatChannelData)[1][4]
        try equal(a, original)
        // AVAudioBuffer.mutableAudioBufferList describes capacity, not valid length, and
        // re-reading it can replace the mutated metadata. Construct an independent two-plane
        // list referencing the *same* owned samples, with a truly truncated right plane.
        let list = AudioBufferList.allocate(maximumBuffers: 2)
        defer { list.unsafeMutablePointer.deallocate() }
        list.unsafeMutablePointer.pointee.mNumberBuffers = 2
        let count = a.frameLength
        let bytes = UInt32(Int(count) * MemoryLayout<Float>.stride)
        list[0] = AudioBuffer(mNumberChannels: 1, mDataByteSize: bytes,
                              mData: UnsafeMutableRawPointer(channels[0]))
        list[1] = AudioBuffer(mNumberChannels: 1, mDataByteSize: bytes / 2,
                              mData: UnsafeMutableRawPointer(channels[1]))
        XCTAssertEqual(list[1].mDataByteSize, bytes / 2)
        XCTAssertThrowsError(try p.processOwnedList(list.unsafeMutablePointer, frameCount: count, startingFrame: 100)) {
            XCTAssertEqual($0 as? SingleOutputPCMProcessor.Failure, .invalidBuffer)
        }
        try equal(a, original); XCTAssertEqual(p.nextFrame, 100)
        let reference = try SingleOutputPCMProcessor(format: f, startFrame: 100, parameters: s, leveler: false)
        try p.process(a, startingFrame: 100); try reference.process(original, startingFrame: 100)
        try equal(a, original); XCTAssertEqual(p.nextFrame, 612)
    }

    func testCapacityIsNotValidSampleLength() throws {
        let f = try format()
        var settings = AudioTapParams.Values(); settings.gains[2] = 5
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: f, frameCapacity: 1024))
        pcm.frameLength = 512
        let channels = try XCTUnwrap(pcm.floatChannelData)
        let referencePCM = try buffer(f)
        let referenceChannels = try XCTUnwrap(referencePCM.floatChannelData)
        for c in 0..<2 {
            for i in 0..<512 { channels[c][i] = referenceChannels[c][i] }
            // Valid storage but not part of this block. A capacity-sized render would
            // process these values or reject the NaN, neither is allowed.
            for i in 512..<1024 { channels[c][i] = .nan }
        }
        let validView = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: pcm.audioBufferList))
        XCTAssertEqual(validView[0].mDataByteSize, 512 * 4)
        XCTAssertEqual(validView[1].mDataByteSize, 512 * 4)
        let p = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: settings, leveler: false)
        let reference = try SingleOutputPCMProcessor(format: f, startFrame: 0, parameters: settings, leveler: false)
        try p.process(pcm, startingFrame: 0)
        try reference.process(referencePCM, startingFrame: 0)
        try equal(pcm, referencePCM)
        XCTAssertEqual(p.nextFrame, 512)
        XCTAssertEqual(pcm.frameLength, 512)
        for c in 0..<2 {
            for i in 512..<1024 { XCTAssertTrue(channels[c][i].isNaN) }
        }
    }

    func testRejectsUnsupportedSetupAndChecksPositionOverflow() throws {
        var s = AudioTapParams.Values()
        XCTAssertThrowsError(try SingleOutputPCMProcessor(format: format(stereo: false), startFrame: 0, parameters: s, leveler: false))
        XCTAssertThrowsError(try SingleOutputPCMProcessor(format: format(interleaved: true), startFrame: 0, parameters: s, leveler: false))
        XCTAssertThrowsError(try SingleOutputPCMProcessor(format: format(), startFrame: -1, parameters: s, leveler: false))
        s.pitchRatio = .infinity
        XCTAssertThrowsError(try SingleOutputPCMProcessor(format: format(), startFrame: 0, parameters: s, leveler: false))
        s.pitchRatio = 1
        let p = try SingleOutputPCMProcessor(format: format(), startFrame: Int64.max - 10, parameters: s, leveler: false)
        XCTAssertThrowsError(try p.process(try buffer(try format()), startingFrame: Int64.max - 10)) { XCTAssertEqual($0 as? SingleOutputPCMProcessor.Failure, .invalidPosition) }
    }
}
