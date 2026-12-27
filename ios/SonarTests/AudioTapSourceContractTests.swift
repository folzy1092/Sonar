import AVFoundation
import XCTest
@testable import Sonar

final class AudioTapSourceContractTests: XCTestCase {
    /// TRIAL07. Сравниваем один и тот же поток в обеих раскладках, включая
    /// последний неполный блок. Свободная часть каждого буфера заполнена маркером.
    func testPCMLayoutAndShortFinalBlockAtThreeRates() throws {
        let capacity = 1024
        let marker: Float = -7.125
        for hz in [44_100, 48_000, 96_000] {
            for count in [1, 2] {
                var reference: [[Float]]?
                for packed in [false, true] {
                    let format = try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32,
                        sampleRate: Double(hz), channels: AVAudioChannelCount(count), interleaved: packed))
                    let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 1024))
                    let params = AudioTapParams(), dsp = BlendDeckDSP()
                    var gains = Equalizer.flat
                    gains[4] = 3
                    params.update(gains: gains, eqEnabled: true, normalize: false)
                    let tap = TapContext(params: params, leveler: false, blend: dsp)
                    tap.prepare(format: format.streamDescription.pointee, maxFrames: capacity)
                    var measured = Array(repeating: [Float](), count: count)
                    let scale = CMTimeScale(hz)
                    var start = 0
                    for n in [capacity, capacity, 17] {
                        pcm.frameLength = AVAudioFrameCount(capacity)
                        let planes = UnsafeMutableAudioBufferListPointer(pcm.mutableAudioBufferList)
                        XCTAssertEqual(planes.count, packed ? 1 : count)
                        let samples = try planes.map { try XCTUnwrap($0.mData).assumingMemoryBound(to: Float.self) }
                        let stride = packed ? count : 1
                        for ch in 0..<count {
                            let data = samples[packed ? 0 : ch].advanced(by: packed ? ch : 0)
                            for i in 0..<capacity {
                                let t = 2 * Double.pi * Double(start + i) / Double(hz)
                                let tone = ch == 0 ? 0.23 * cos(410 * t) : 0.11 * sin(730 * t)
                                data[i * stride] = i < n ? Float(tone) : marker
                            }
                        }
                        pcm.frameLength = AVAudioFrameCount(n)
                        let range = CMTimeRange(start: CMTime(value: Int64(start), timescale: scale),
                                                duration: CMTime(value: Int64(n), timescale: scale))
                        XCTAssertTrue(tap.process(pcm.mutableAudioBufferList, frames: n, range: range))
                        XCTAssertEqual(Int(pcm.frameLength), n)
                        for plane in planes {
                            XCTAssertEqual(Int(plane.mDataByteSize), n * stride * MemoryLayout<Float>.stride)
                        }
                        for ch in 0..<count {
                            let data = samples[packed ? 0 : ch].advanced(by: packed ? ch : 0)
                            measured[ch].append(contentsOf: (0..<n).map { data[$0 * stride] })
                            XCTAssertTrue((n..<capacity).allSatisfy { data[$0 * stride] == marker })
                        }
                        start += n
                    }
                    XCTAssertEqual(dsp.pcmObservation.validBlocks, 3)
                    XCTAssertEqual(dsp.pcmObservation.badBlocks, 0)
                    let peaks = measured.map { $0.map { abs($0) }.max() ?? 0 }
                    XCTAssertTrue(measured.allSatisfy { $0.count == 2065 && $0.allSatisfy(\.isFinite) })
                    XCTAssertTrue(peaks.allSatisfy { $0 > 0.05 && $0 < 1 })
                    if count == 2 {
                        let diff = zip(measured[0], measured[1]).map { abs($0 - $1) }.max() ?? 0
                        XCTAssertGreaterThan(diff, 0.15)
                        print("TRIAL07 L/R maxDelta=\(diff)")
                    }
                    print("TRIAL07 hz=\(hz) channels=\(count) packed=\(packed) frames=\(start) peaks=\(peaks)")
                    if let reference { XCTAssertTrue(measured == reference) } else { reference = measured }
                    tap.unprepare()
                }
            }
        }
    }

    // Actual Apple noninterleaved buffers and tap DSP. Never submits audio to an output device.
    func testTruncatedRightPlaneRejectsWholeBlockWithoutChangingLeftSamples() throws {
        let format = try XCTUnwrap(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48_000,
                                                 channels: 2, interleaved: false))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 8))
        pcm.frameLength = 8
        let channels = try XCTUnwrap(pcm.floatChannelData)
        for i in 0..<8 { channels[0][i] = 0.99; channels[1][i] = -0.5 }
        let dsp = BlendDeckDSP()
        let params = AudioTapParams()
        params.update(gains: Equalizer.flat, eqEnabled: false, normalize: true)
        let tap = TapContext(params: params, leveler: true, blend: dsp)
        tap.prepare(format: format.streamDescription.pointee, maxFrames: 8)
        let range = CMTimeRange(start: CMTime(value: 2, timescale: 1), duration: CMTime(value: 8, timescale: 48_000))
        let list = pcm.mutableAudioBufferList
        let planes = UnsafeMutableAudioBufferListPointer(list)
        XCTAssertEqual(planes.count, 2)
        guard planes.count == 2 else { return }
        let full = planes[1].mDataByteSize
        defer { planes[1].mDataByteSize = full }
        planes[1].mDataByteSize = full / 2
        XCTAssertFalse(tap.process(list, frames: 8, range: range))
        XCTAssertEqual(dsp.latestPCMBlock, 0)
        XCTAssertEqual(channels[0][0], Float(0.99))
        XCTAssertEqual(channels[1][0], Float(-0.5))
        planes[1].mDataByteSize = full
        XCTAssertTrue(tap.process(list, frames: 8, range: range))
        XCTAssertNotEqual(dsp.latestPCMBlock, 0)
        XCTAssertEqual(dsp.pcmObservation.mediaStartMs, 2000)
        XCTAssertLessThan(channels[0][0], Float(0.99))
        XCTAssertLessThan(channels[1][0], 0)
    }
}
