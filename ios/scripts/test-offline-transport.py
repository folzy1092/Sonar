#!/usr/bin/env python3
"""O01. Реальная URLSession на macOS, в конце цепочки только запрещающий URLProtocol."""
from pathlib import Path
import sys, tempfile, subprocess
if sys.platform != "darwin":
    sys.exit("Требуется URLSession Apple (macOS)")
root = Path(__file__).resolve().parents[1] / "Sonar/Core/Offline"
swift = r'''
import Foundation
import os

enum SettingValue:Codable {case bool(Bool)}
final class NoNetwork: URLProtocol, @unchecked Sendable {
    static let hits = OSAllocatedUnfairLock(initialState:[String]())
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        Self.hits.withLock { $0.append(request.url!.lastPathComponent) }
        client?.urlProtocol(self,didFailWithError: URLError(.cannotConnectToHost))
    }
    override func stopLoading() {}
}

@main struct Probe {
    static func main() async throws {
        let base = URLSessionConfiguration.ephemeral
        base.protocolClasses = [NoNetwork.self]
        base.urlCache = nil
        let session = URLSession(configuration: Net.configuration(base))
        defer { session.invalidateAndCancel() }
        let routes = ["cover", "lyrics", "telemetry", "update", "queue", "blend"]
        for offline in [false, true, false] {
            NoNetwork.hits.withLock { $0.removeAll() }
            OfflineFlag.set(offline)
            for route in routes {
                let url = URL(string:"https://sonar-test.invalid/\(UUID())/\(route)")!
                var request = URLRequest(url:url)
                if route=="telemetry" {request.httpMethod="POST"}
                do {
                    if route == "blend" {
                        _ = try await session.download(for:request)
                    } else {
                        _ = try await session.data(for:request)
                    }
                    fatalError("unexpected data")
                } catch let error as URLError {
                    precondition(error.code == (offline ? .notConnectedToInternet : .cannotConnectToHost), route)
                }
            }
            let calls = NoNetwork.hits.withLock { $0 }
            precondition(calls == (offline ? [] : routes))
            precondition(OfflineFlag.blocked == (offline ? routes.count : 0))
            print("offline=\(offline) stoppedBeforeTransport=\(OfflineFlag.blocked) rejectedAtTransport=\(calls.count)")
        }
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    probe = Path(tmp)/'probe.swift'
    probe.write_text(swift)
    exe = Path(tmp)/'probe'
    subprocess.run(['swiftc','-parse-as-library','-swift-version','6',
                    str(root/'OfflineGuard.swift'), str(root/'OfflineFlag.swift'), str(probe), '-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True,timeout=30)
