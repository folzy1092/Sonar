import AVFoundation
import XCTest
@testable import Sonar

final class AudioTapSourceContractTests: XCTestCase {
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
