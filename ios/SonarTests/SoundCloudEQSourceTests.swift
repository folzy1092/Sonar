import Foundation
import XCTest
@testable import Sonar

final class SoundCloudEQSourceTests: XCTestCase {
    private let ref = "sc:123"

    private func variant(
        _ label: String, transport: String = "progressive",
        snipped: JSONValue = .bool(false), duration: Int = 180_000,
        drm: JSONValue = .null, broker: String = "api-v2.soundcloud.com"
    ) -> JSONValue {
        .object([
            "url": .string("https://\(broker)/media/\(label)"),
            "format": .object(["protocol": .string(transport), "mime_type": .string("audio/mpeg")]),
            "duration": .int(duration), "snipped": snipped, "drm": drm
        ])
    }

    private func track(
        _ variants: [JSONValue], id: String = "123", policy: String = "ALLOW",
        access: JSONValue = .null, drm: JSONValue = .null
    ) -> JSONValue {
        .object([
            "id": .string(id), "policy": .string(policy), "full_duration": .int(180_000),
            "access": access, "drm": drm, "media": .object(["transcodings": .array(variants)])
        ])
    }

    func testHLSOnlyHasNoAlternate() {
        let original = variant("hls", transport: "hls")
        let json = track([original])
        XCTAssertNil(SoundCloudEQSource.transcoding(for: ref, track: json))
        XCTAssertEqual(SoundCloud.pickTranscoding(json), original, "Normal source selection is unchanged")
    }

    func testAlternateIsFullSameSoundCloudTrack() {
        let full = variant("full")
        let json = track([variant("preview", snipped: .bool(true), duration: 30_000), full])
        XCTAssertEqual(SoundCloudEQSource.transcoding(for: ref, track: json), full)
        XCTAssertNil(SoundCloudEQSource.transcoding(for: "sc:124", track: json))
        XCTAssertNil(SoundCloudEQSource.transcoding(for: "ym:123", track: json))
    }

    func testPreviewDRMAndWrongBrokerFailClosed() {
        let full = variant("full")
        XCTAssertNil(SoundCloudEQSource.transcoding(for: ref, track: track([full], policy: "SNIP")))
        XCTAssertNil(SoundCloudEQSource.transcoding(for: ref, track: track([full], policy: "BLOCK")))
        XCTAssertNil(SoundCloudEQSource.transcoding(for: ref, track: track([full], access: .string("preview"))))
        XCTAssertNil(SoundCloudEQSource.transcoding(for: ref, track: track([full], drm: .bool(true))))
        for unsafe in [variant("unknown", snipped: .null), variant("short", duration: 30_000),
                       variant("encrypted", drm: .bool(true)), variant("other", broker: "example.test")] {
            XCTAssertNil(SoundCloudEQSource.transcoding(for: ref, track: track([unsafe])))
            XCTAssertEqual(SoundCloudEQSource.transcoding(for: ref, track: track([unsafe, full])), full)
        }
    }

    func testResolvedLinkMustBeASoundCloudFileCandidate() {
        let good = URL(string: "https://cf-media.sndcdn.com/audio.mp3")!
        XCTAssertNotNil(SoundCloudEQSource.resolvedFile(.file(url: good, quality: "MP3")))
        XCTAssertNil(SoundCloudEQSource.resolvedFile(.hls(url: good, quality: "HLS")))
        for link in ["https://invalid.example/abc.mp3", "https://a.sndcdn.com/file.m3u8",
                     "https://a.sndcdn.com.invalid.example/abc.mp3", "http://a.sndcdn.com/abc.mp3"] {
            XCTAssertNil(SoundCloudEQSource.resolvedFile(.file(url: URL(string: link)!, quality: "MP3")))
        }
    }

    func testProbeRejectsStaleTrackAccountQueueAndItem() {
        let item = NSObject(), replacement = NSObject()
        let before = SoundCloudEQSource.ProbeScope(ref: ref, account: "A", loadToken: 7,
                                                  queuePosition: 2, item: ObjectIdentifier(item))
        XCTAssertTrue(before.isCurrent(before))
        XCTAssertFalse(before.isCurrent(nil))
        for changed in [
            SoundCloudEQSource.ProbeScope(ref: "sc:124", account: "A", loadToken: 7, queuePosition: 2, item: ObjectIdentifier(item)),
            SoundCloudEQSource.ProbeScope(ref: ref, account: "B", loadToken: 7, queuePosition: 2, item: ObjectIdentifier(item)),
            SoundCloudEQSource.ProbeScope(ref: ref, account: "A", loadToken: 8, queuePosition: 2, item: ObjectIdentifier(item)),
            SoundCloudEQSource.ProbeScope(ref: ref, account: "A", loadToken: 7, queuePosition: 3, item: ObjectIdentifier(item)),
            SoundCloudEQSource.ProbeScope(ref: ref, account: "A", loadToken: 7, queuePosition: 2, item: ObjectIdentifier(replacement))
        ] {
            XCTAssertFalse(before.isCurrent(changed))
        }
    }
}
