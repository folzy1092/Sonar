import Foundation

struct ProbeMetric: Codable, Equatable {
    var dnsMs: Double?; var connectMs: Double?; var tlsMs: Double?
    var requestToResponseMs: Double?; var ttfbMs: Double?; var downloadMs: Double?
    var protocolName: String?; var reused = false; var proxy = false
    var remoteAddress: String?; var remotePort: Int?; var family: String?
}
struct ProbeErrorCode: Codable, Equatable { let domain: String; let code: Int }
struct ProbeDiagnostic: Codable, Equatable {
    var version: String?; var uptime_s: Double?; var rss_mb: Double?
    var requests_per_min: Double?; var loop_lag: Lag?
    struct Lag: Codable, Equatable { var max_ms: Double?; var p95_ms: Double?; var samples: Int? }
}
struct ProbeAttempt: Codable, Identifiable, Equatable {
    let id: UUID
    let pair: Int?
    let target: String
    let host: String
    let path: String
    let port: Int
    let startedUTC: String
    var durationMs = 0.0
    var status: Int?
    var expectedBytes: Int?
    var declaredContentLength: Int64?
    var taskBytesReceived: Int64?
    var receivedBytes = 0
    var acceptedBytes = 0
    var outcome = "pending"
    var reason: String?
    var headersMs: Double?
    var firstByteMs: Double?
    var lastProgressMs: Double?
    var wasWaitingForConnectivity = false
    var metrics: [ProbeMetric] = []
    var errors: [ProbeErrorCode] = []
    var retryAfter: String?
    var cfRay: String?
    var requestID: String?
    var diagnostic: ProbeDiagnostic?
}

enum ProbeTarget: Equatable {
    case config, shop, sonarRoot, access, sonarTCP, shopTCP, diag, payload(Int)
    var name: String {
        switch self {
        case .config: return "config"; case .shop: return "shop"; case .sonarRoot: return "sonarRoot"
        case .access: return "access"; case .sonarTCP: return "sonarTCP"; case .shopTCP: return "shopTCP"
        case .diag: return "diag"; case .payload: return "payload"
        }
    }
    var host: String {
        switch self {
        case .shop: return "alone-shop.n5.host.rooni.dev"
        case .access: return "p5k.try-sonar.ru"
        case .shopTCP, .sonarTCP: return "217.60.245.201"
        default: return "try-sonar.ru"
        }
    }
    var tcp: Bool { self == .shopTCP || self == .sonarTCP }
    var port: Int { self == .shopTCP ? 5009 : (self == .sonarTCP ? 5007 : 443) }
    var path: String {
        switch self {
        case .config: return "/api/config"; case .diag: return "/api/diag"
        case let .payload(kb): return "/api/diag/payload?kb=\(kb)"
        case .shopTCP, .sonarTCP: return ""
        default: return "/"
        }
    }
    var expected: Int? { if case let .payload(kb) = self { return kb * 1024 }; return nil }
}
struct ProbeStep {
    let target: ProbeTarget
    var pair: Int? = nil
    var fresh = false
    func attempt(at date: Date) -> ProbeAttempt {
        let f = ISO8601DateFormatter(); f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return ProbeAttempt(id: UUID(), pair: pair, target: target.name, host: target.host, path: target.path,
                            port: target.port, startedUTC: f.string(from: date), expectedBytes: target.expected)
    }
}
enum ProbePlan {
    static let maxBytes = 5 * 1024 * 1024
    static let maxDiagnosticBytes = 16 * 1024
    static let groups: [[ProbeStep]] = {
        var g = [[ProbeStep(target: .diag, fresh: true)]]
        for n in 1...3 { g.append([.init(target: .config, pair: n, fresh: n == 1), .init(target: .shop, pair: n, fresh: n == 1)]) }
        g += [[.init(target: .sonarRoot, pair: 4), .init(target: .shop, pair: 4)],
              [.init(target: .sonarTCP, pair: 5), .init(target: .shopTCP, pair: 5)],
              [.init(target: .access)]]
        for n in [1,16,64,256,1024] { for _ in 0..<2 { g.append([.init(target: .payload(n))]) } }
        g.append([.init(target: .diag)]); return g
    }()
    static func httpResult(_ a: ProbeAttempt, target: ProbeTarget) -> String {
        guard let s = a.status else { return "transportError" }
        if target == .access && [302,403].contains(s) { return "accessResponse" }
        if (300..<400).contains(s) { return "redirect" }
        guard (200..<300).contains(s) else { return "httpError" }
        if let n = a.expectedBytes, (a.receivedBytes != n || s != 200) { return "sizeMismatch" }
        return "ok"
    }
    // Protocol name is not a trace ID: retain the standard URLSession values "http/1.1", "h2", "h3".
    static func protocolLabel(_ s: String?) -> String? {
        guard let s, (1...24).contains(s.utf8.count),
              s.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || [45,46,47].contains($0) })
        else { return nil }
        return s
    }
    static func milliseconds(_ start: Date?, _ end: Date?) -> Double? {
        guard let start, let end, end >= start else { return nil }; return end.timeIntervalSince(start) * 1000
    }
    // Only the server's defined numeric fields and a short Git identifier can leave the phone.
    static func diagnostic(_ data: Data, receivedBytes: Int) -> ProbeDiagnostic? {
        // A valid JSON prefix is not evidence that the whole response was valid.
        guard data.count == receivedBytes, data.count <= maxDiagnosticBytes,
              var d = try? JSONDecoder().decode(ProbeDiagnostic.self, from: data) else { return nil }
        if let v = d.version, !(v.count <= 40 && !v.isEmpty && v.utf8.allSatisfy({ (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0) })) { d.version = nil }
        return d
    }
}


struct ProbeByteBudget {
    let limit: Int
    private(set) var accepted = 0
    var exhausted: Bool { accepted >= limit }
    init(limit: Int = ProbePlan.maxBytes) { self.limit = limit }
    mutating func take(_ size: Int) -> Int {
        let n = min(max(0, size), limit - accepted); accepted += n; return n
    }
}
