import Foundation
import Network
import Darwin

// Все обработчики URLSession (OperationQueue.main), NWConnection и таймеры используют main.
// Каждая попытка вынимается из таблицы до вызова completion; поздние события не меняют результат.
final class ProbeTransport: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private final class Entry {
        var attempt: ProbeAttempt
        let target: ProbeTarget
        let start = ProcessInfo.processInfo.systemUptime
        let done: (ProbeAttempt) -> Void
        var http: URLSessionDataTask?
        var tcp: NWConnection?
        var isolated: URLSession?
        var deadline: DispatchWorkItem?
        var diag = Data()
        init(_ step: ProbeStep, _ done: @escaping (ProbeAttempt) -> Void) {
            attempt = step.attempt(at: Date()); target = step.target; self.done = done
        }
        var ms: Double { (ProcessInfo.processInfo.systemUptime - start) * 1000 }
    }
    private var entries: [UUID: Entry] = [:]
    private var lookup: [ObjectIdentifier: UUID] = [:]
    private var reusable: URLSession?
    private let configuration: () -> URLSessionConfiguration
    private let startTask: (ProbeTransport, URLSession, URLSessionDataTask) -> Void
    private var budget = ProbeByteBudget()
    init(configuration: @escaping () -> URLSessionConfiguration = { .ephemeral },
         startTask: @escaping (ProbeTransport, URLSession, URLSessionDataTask) -> Void = { _, _, task in task.resume() }) {
        self.configuration = configuration
        self.startTask = startTask
        super.init()
    }
    private(set) var stopped: String?
    func perform(_ step: ProbeStep, done: @escaping (ProbeAttempt) -> Void) {
        dispatchPrecondition(condition: .onQueue(.main))
        let e = Entry(step, done)
        if let reason = stopped { e.attempt.outcome = reason; done(e.attempt); return }
        let id = e.attempt.id
        entries[id] = e
        let timeout = DispatchWorkItem { [weak self] in self?.finish(id, "timeout") }
        e.deadline = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + (step.target.tcp ? 5 : 15), execute: timeout)
        if step.target.tcp {
            let conn = NWConnection(host: NWEndpoint.Host(step.target.host),
                                    port: NWEndpoint.Port(rawValue: UInt16(step.target.port))!, using: .tcp)
            e.tcp = conn
            conn.stateUpdateHandler = { [weak self] state in
                guard let self, let current = self.entries[id] else { return }
                switch state {
                case .ready: self.finish(id, "tcpOK")
                case let .failed(error):
                    current.attempt.errors = Self.codes(error as NSError)
                    self.finish(id, "transportError")
                case .waiting: current.attempt.wasWaitingForConnectivity = true
                case .cancelled: self.finish(id, "cancelled")
                default: break
                }
            }
            conn.start(queue: .main)
        } else {
            guard let url = URL(string: "https://\(step.target.host)\(step.target.path)") else { finish(id, "transportError"); return }
            let session: URLSession
            if step.fresh { session = makeSession(); e.isolated = session }
            else if let s = reusable { session = s }
            else { session = makeSession(); reusable = session }
            var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
            req.httpMethod = "GET"; req.httpShouldHandleCookies = false
            let task = session.dataTask(with: req)
            lookup[ObjectIdentifier(task)] = id; e.http = task
            startTask(self, session, task)
        }
    }

    private func makeSession() -> URLSession {
        let c = configuration()
        c.urlCache = nil; c.requestCachePolicy = .reloadIgnoringLocalCacheData
        c.httpCookieStorage = nil; c.httpShouldSetCookies = false; c.urlCredentialStorage = nil
        c.timeoutIntervalForRequest = 15; c.timeoutIntervalForResource = 15
        c.waitsForConnectivity = true
        return URLSession(configuration: c, delegate: self, delegateQueue: .main)
    }
    func stop(_ reason: String) {
        dispatchPrecondition(condition: .onQueue(.main))
        if stopped == nil { stopped = reason }
        for id in Array(entries.keys) { finish(id, stopped ?? reason) }
        reusable?.invalidateAndCancel(); reusable = nil
    }
    func close() { reusable?.invalidateAndCancel(); reusable = nil }
    private func finish(_ id: UUID, _ outcome: String) {
        guard let e = entries.removeValue(forKey: id) else { return }
        e.deadline?.cancel()
        if let task = e.http {
            // CFNetwork can fail before delivering its buffered tail to the data delegate.
            // Keep the system counter separate; never invent decoded bytes or firstByteMs.
            let reported = task.countOfBytesReceived
            if reported >= 0 { e.attempt.taskBytesReceived = reported }
            lookup.removeValue(forKey: ObjectIdentifier(task))
            if task.state != .completed { task.cancel() }
        }
        e.isolated?.finishTasksAndInvalidate()
        e.tcp?.stateUpdateHandler = nil; e.tcp?.cancel()
        e.attempt.durationMs = e.ms; e.attempt.outcome = outcome
        if outcome == "ok" && e.target == .diag {
            e.attempt.diagnostic = ProbePlan.diagnostic(e.diag, receivedBytes: e.attempt.receivedBytes)
        }
        e.done(e.attempt)
    }
    private func entry(_ task: URLSessionTask) -> Entry? { lookup[ObjectIdentifier(task)].flatMap { entries[$0] } }
    func urlSession(_ session: URLSession, taskIsWaitingForConnectivity task: URLSessionTask) {
        entry(task)?.attempt.wasWaitingForConnectivity = true
    }
    // Never authenticate. Only normal system trust for TLS; no custom certificate or bypass.
    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        completionHandler(challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust
                          ? .performDefaultHandling : .rejectProtectionSpace, nil)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let e = entry(dataTask), let h = response as? HTTPURLResponse else { completionHandler(.cancel); return }
        e.attempt.headersMs = e.ms; e.attempt.status = h.statusCode
        // Header length can be compressed; never compare it with the decoded payload size.
        if let s = h.value(forHTTPHeaderField: "Content-Length"), let n = Int64(s), n >= 0 {
            e.attempt.declaredContentLength = n
        }
        if let s = h.value(forHTTPHeaderField: "Retry-After") {
            if let seconds = Int(s), seconds >= 0 { e.attempt.retryAfter = String(seconds) }
            else {
                let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX")
                f.timeZone = TimeZone(secondsFromGMT: 0); f.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
                if let d = f.date(from: s), s.utf8.count <= 40 { e.attempt.retryAfter = f.string(from: d) }
            }
        }
        e.attempt.cfRay = Self.identifier(h.value(forHTTPHeaderField: "CF-Ray"))
        e.attempt.requestID = Self.identifier(h.value(forHTTPHeaderField: "X-Request-ID"))
        completionHandler(.allow)
    }
    private static func identifier(_ s: String?) -> String? {
        guard let s, (1...80).contains(s.utf8.count),
              s.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95 }) else { return nil }
        return s
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let e = entry(dataTask), !data.isEmpty else { return }
        let now = e.ms
        if e.attempt.firstByteMs == nil { e.attempt.firstByteMs = now }; e.attempt.lastProgressMs = now
        // Count the actual delivered buffer even if it crosses the cap. No further buffers retained or scheduled.
        e.attempt.receivedBytes += data.count
        e.attempt.acceptedBytes += budget.take(data.count)
        if budget.exhausted { stop("byteBudget"); return }
        if e.target == .diag, e.diag.count + data.count <= ProbePlan.maxDiagnosticBytes, e.diag.count + data.count == e.attempt.receivedBytes {
            e.diag.append(data)
        }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        guard let e = entry(task) else { return }
        e.attempt.metrics = metrics.transactionMetrics.map { t in
            var m = ProbeMetric()
            m.reused = t.isReusedConnection; m.proxy = t.isProxyConnection
            if !m.reused {
                m.dnsMs = ProbePlan.milliseconds(t.domainLookupStartDate, t.domainLookupEndDate)
                m.connectMs = ProbePlan.milliseconds(t.connectStartDate, t.connectEndDate)
                m.tlsMs = ProbePlan.milliseconds(t.secureConnectionStartDate, t.secureConnectionEndDate)
            }
            m.requestToResponseMs = ProbePlan.milliseconds(t.requestStartDate, t.responseStartDate)
            m.ttfbMs = ProbePlan.milliseconds(metrics.taskInterval.start, t.responseStartDate)
            m.downloadMs = ProbePlan.milliseconds(t.responseStartDate, t.responseEndDate)
            m.protocolName = ProbePlan.protocolLabel(t.networkProtocolName)
            if let ip = t.remoteAddress, let family = Self.publicFamily(ip) {
                m.remoteAddress = ip; m.remotePort = t.remotePort; m.family = family
            }
            return m
        }
    }
    static func publicFamily(_ s: String) -> String? {
        var a = in_addr(); var b = in6_addr()
        if inet_pton(AF_INET, s, &a) == 1 {
            let raw = UInt32(bigEndian: a.s_addr), x = raw >> 24, y = (raw >> 16) & 255
            if [0,10,127].contains(x) || x >= 224 || (x == 100 && (64...127).contains(y)) ||
                (x == 169 && y == 254) || (x == 172 && (16...31).contains(y)) || (x == 192 && [0,168].contains(y)) ||
                (x == 198 && (18...19).contains(y)) { return nil }
            return "IPv4"
        }
        if inet_pton(AF_INET6, s, &b) == 1, withUnsafeBytes(of: &b, { ($0[0] & 0xE0) == 0x20 }) { return "IPv6" }
        return nil
    }
    private static func codes(_ err: NSError) -> [ProbeErrorCode] {
        let allowed = [NSURLErrorDomain,NSPOSIXErrorDomain,NSOSStatusErrorDomain,"kCFErrorDomainCFNetwork","kDNSServiceErr","NWError","NSMachErrorDomain"]
        var r: [ProbeErrorCode] = [], cur: NSError? = err
        while let e = cur, r.count < 4 {
            r.append(.init(domain: allowed.contains(e.domain) ? e.domain : "other", code: e.code))
            cur = e.userInfo[NSUnderlyingErrorKey] as? NSError
        }
        return r
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let e = entry(task) else { return }
        if let error {
            let n = error as NSError; e.attempt.errors = Self.codes(n)
            finish(e.attempt.id, (n.domain == NSURLErrorDomain && n.code == NSURLErrorTimedOut) ? "timeout" : "transportError")
        } else { finish(e.attempt.id, ProbePlan.httpResult(e.attempt, target: e.target)) }
    }
}
