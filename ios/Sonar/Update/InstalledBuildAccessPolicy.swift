import Foundation

struct InstalledBuildAccessPolicy {
    struct Reply: Decodable, Equatable, Sendable {
        let platform: String
        let build: Int
        let tag: String
        let allowed: Bool
        let reason: String
        let channel: String?
        let validUntilMs: Int64?
        let offlineUntilMs: Int64?

        private enum CodingKeys: String, CodingKey {
            case platform, build, tag, allowed, reason, channel
            case validUntilMs = "valid_until_ms"
            case offlineUntilMs = "offline_until_ms"
        }
    }

    static let maxLeaseMs: Int64 = 300_000
    static let maxOfflineMs: Int64 = 3_600_000

    enum Decision: Equatable, Sendable {
        case permanentPublic
        case lease(milliseconds: Int64, offlineMilliseconds: Int64? = nil)
        case denied
        case invalid
    }

    static func decide(_ reply: Reply, build: Int, signedIn: Bool, nowMs: Int64) -> Decision {
        guard build > 0, reply.platform == "ios", reply.build == build, reply.tag == "ios-build-\(build)" else {
            return .invalid
        }
        guard reply.allowed else {
            return reply.channel == nil && reply.validUntilMs == nil && reply.offlineUntilMs == nil ? .denied : .invalid
        }
        if reply.reason == "public", reply.channel == "release",
           reply.validUntilMs == nil, reply.offlineUntilMs == nil { return .permanentPublic }
        guard signedIn, reply.reason == "entitled", ["release", "beta", "dev"].contains(reply.channel ?? ""),
              let expires = reply.validUntilMs, expires > nowMs else { return .invalid }
        let (remaining, overflow) = expires.subtractingReportingOverflow(nowMs)
        guard !overflow else { return .invalid }
        let online = min(maxLeaseMs, remaining)
        guard let offlineUntil = reply.offlineUntilMs else { return .lease(milliseconds: online) }
        let (offline, offlineOverflow) = offlineUntil.subtractingReportingOverflow(nowMs)
        guard !offlineOverflow, offlineUntil >= expires else { return .invalid }
        return .lease(milliseconds: online, offlineMilliseconds: min(maxOfflineMs, offline))
    }
}
