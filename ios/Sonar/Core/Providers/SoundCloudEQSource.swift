import Foundation

/// Eligibility for an opt-in file version. This does not choose the normal stream, attach
/// an AVPlayerItem, or decide that an already playing HLS stream supports EQ.
enum SoundCloudEQSource {
    /// Guards a candidate prepared for the same occurrence, device account and AV item.
    /// A future handoff still needs its own queue/transport/seek lease at commit time.
    struct ProbeScope: Equatable {
        let ref: String
        let account: String
        let loadToken: Int
        let queuePosition: Int
        let item: ObjectIdentifier

        func isCurrent(_ latest: Self?) -> Bool {
            guard let latest else { return false }
            return self == latest
        }
    }

    static func trackID(for ref: String) -> String? {
        guard ref.hasPrefix("sc:") else { return nil }
        let value = String(ref.dropFirst(3))
        guard let id = Int(value), id > 0, String(id) == value else { return nil }
        return value
    }

    static func transcoding(for ref: String, track: JSONValue) -> JSONValue? {
        guard let id = trackID(for: ref), track["id"].idString == id,
              let policy = track["policy"].string?.uppercased(), ["ALLOW", "MONETIZE"].contains(policy),
              track["access"].isNull || track["access"].string?.lowercased() == "playable",
              track["streamable"].isNull || track["streamable"].bool == true,
              !protected(track),
              let fullMs = track["full_duration"].number ?? track["duration"].number,
              fullMs.isFinite, fullMs > 0
        else { return nil }

        return SoundCloud.pickProgressive(track) { candidate in
            guard candidate["snipped"].bool == false,
                  !protected(candidate), !protected(candidate["format"]),
                  let length = candidate["duration"].number, length.isFinite, length > 0,
                  abs(length - fullMs) <= min(1_000, fullMs * 0.01),
                  let url = candidate["url"].string.flatMap(URL.init(string:)),
                  let host = trustedHTTPSHost(url), host == "api-v2.soundcloud.com"
            else { return false }
            return url.path.hasPrefix("/media/")
        }
    }

    /// The provider returned a file link, not a playlist or another catalog. This is
    /// not AVFoundation media validation; staged playback must verify length, DRM and seek.
    static func resolvedFile(_ source: StreamSource) -> StreamSource? {
        guard case let .file(url, _) = source,
              let host = trustedHTTPSHost(url),
              host == "sndcdn.com" || host.hasSuffix(".sndcdn.com"),
              !["m3u", "m3u8", "mpd"].contains(url.pathExtension.lowercased())
        else { return nil }
        return source
    }

    private static func protected(_ value: JSONValue) -> Bool {
        ["drm", "is_drm", "encrypted", "encryption", "key_system"].contains { key in
            let flag = value[key]
            return !flag.isNull && flag.bool != false
        }
    }

    private static func trustedHTTPSHost(_ url: URL) -> String? {
        guard url.scheme?.lowercased() == "https", url.user == nil, url.password == nil,
              url.port == nil || url.port == 443 else { return nil }
        return url.host?.lowercased()
    }
}
