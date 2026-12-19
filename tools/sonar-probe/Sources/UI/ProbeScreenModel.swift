import Foundation
import SwiftUI
import Network
import UIKit

@MainActor
final class ProbeScreenModel: ObservableObject {
    @Published private(set) var runs: [ProbeRecord] = []
    @Published private(set) var network: ProbeNetwork?
    @Published private(set) var engine: ProbeEngine?
    @Published private(set) var activeID: UUID?
    @Published var storageIssue: String?
    @Published var selected: Set<UUID> = []
    private let history: ProbeHistory
    private let monitor = NWPathMonitor()
    private var pathIdentity: String?
    private var canWrite = true
    private var reason: String?

    init(history: ProbeHistory = ProbeHistory()) {
        self.history = history
        do {
            runs = try history.loadInterrupted()
            if let newest = runs.first { selected = [newest.id] }
        } catch { storageFailure() }
        monitor.pathUpdateHandler = { [weak self] path in
            let snapshot = Self.snapshot(path)
            // Used in memory only; do not write interface names/indexes to the report.
            let identity = path.availableInterfaces.filter { path.usesInterfaceType($0.type) }
                .map { "\($0.type):\($0.index)" }.sorted().joined(separator: "|")
            Task { @MainActor in self?.accept(snapshot, identity: identity) }
        }
        monitor.start(queue: DispatchQueue(label: "SonarProbe.path"))
    }

    nonisolated private static func snapshot(_ path: NWPath) -> ProbeNetwork {
        let types: [(NWInterface.InterfaceType, String)] = [(.wifi, "Wi-Fi"), (.cellular, "cellular"),
                                                              (.wiredEthernet, "ethernet"), (.loopback, "loopback"), (.other, "other")]
        let state: String
        switch path.status {
        case .satisfied: state = "satisfied"
        case .unsatisfied: state = "unsatisfied"
        case .requiresConnection: state = "requiresConnection"
        @unknown default: state = "unknown"
        }
        return .init(state: state, interfaces: types.filter { path.usesInterfaceType($0.0) }.map(\.1),
                     expensive: path.isExpensive, constrained: path.isConstrained,
                     ipv4: path.supportsIPv4, ipv6: path.supportsIPv6)
    }

    deinit { monitor.cancel() }

    private func accept(_ next: ProbeNetwork, identity: String) {
        let changed = network != nil && (next != network || pathIdentity != identity)
        network = next
        pathIdentity = identity
        if changed, let id = activeID, let i = runs.firstIndex(where: { $0.id == id }), reason == nil {
            runs[i].paths.append(.init(utc: ProbeRecord.utcString(Date()), network: next))
            stop("pathChanged")
        }
    }

    var canStart: Bool { canWrite && activeID == nil && network != nil }

    func start(mode: ProbeMode, carrier: String, region: String) {
        guard canStart, let network else { return }
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?"
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "?"
        let record = ProbeRecord.begin(mode: mode, network: network, carrier: carrier, region: region,
                                       appVersion: "\(version) (\(build))", osVersion: UIDevice.current.systemVersion)
        let run = record.id
        runs = Array(([record] + runs).prefix(20))
        selected.formIntersection(Set(runs.map(\.id)))
        selected.insert(run)
        guard save() else { return }
        reason = nil
        let runner = ProbeEngine()
        engine = runner
        activeID = run
        Task { [weak self] in
            guard let self, activeID == run else { return }
            if reason == nil {
                let end = await runner.run { [weak self] result in self?.append(result, to: run) }
                finish(run: run, result: reason ?? end)
            } else {
                finish(run: run, result: reason ?? "cancelled")
            }
        }
    }

    private func append(_ attempt: ProbeAttempt, to id: UUID) {
        guard id == activeID, let i = runs.firstIndex(where: { $0.id == id }),
              !runs[i].attempts.contains(where: { $0.id == attempt.id }) else { return }
        runs[i].attempts.append(attempt)
        if !save(), reason == nil { reason = "storageError"; engine?.stop("storageError") }
    }

    func stop(_ cause: String) {
        guard let id = activeID, reason == nil, let i = runs.firstIndex(where: { $0.id == id }) else { return }
        reason = cause
        engine?.stop(cause)
        runs[i].state = cause
        _ = save()
    }

    private func finish(run id: UUID, result: String) {
        guard id == activeID, let i = runs.firstIndex(where: { $0.id == id }) else { return }
        runs[i].state = result
        _ = save()
        activeID = nil
        engine = nil
    }

    func clear() {
        guard activeID == nil else { return }
        do {
            try history.clear()
            runs = []
            selected = []
            canWrite = true
            storageIssue = nil
        } catch { storageFailure() }
    }

    private func save() -> Bool {
        guard canWrite else { return false }
        do { try history.write(runs); return true }
        catch { storageFailure(); return false }
    }

    private func storageFailure() {
        canWrite = false
        storageIssue = NSLocalizedString("Не удалось прочитать или сохранить историю. Новые проверки остановлены. Разблокируй iPhone и открой приложение снова. Если файл повреждён, его можно очистить.", comment: "")
    }
}
