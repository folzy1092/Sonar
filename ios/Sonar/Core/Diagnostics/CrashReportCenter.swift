import Foundation
import Observation

/// Состояние окна «Sonar закрылся с ошибкой»: какой отчёт ждёт, как идёт отправка.
@MainActor
@Observable
final class CrashReportCenter {
    /// Отправка через сервер Sonar; ошибка — отчёт уходит ботом отчётов.
    typealias ServerSend = @MainActor (CrashReport) async throws -> Void

    static let shared = CrashReportCenter.live()

    /// Центр приложения: с отправкой через сервер Sonar. Отдельной функцией, а не замыканием в `shared`:
    /// замыкание главного актора в начальном значении свойства Swift 6 не собирает.
    private static func live() -> CrashReportCenter {
        CrashReportCenter(server: sendThroughServer)
    }

    private static func sendThroughServer(_ report: CrashReport) async throws {
        guard let server = ReportServer.live else { throw APIError.serverOff }
        try await server.send(caption: report.caption, fileName: report.fileName, text: report.text)
    }

    enum Phase: Equatable {
        case idle
        case sending
        case sent
        /// Не вышло; текст — для подписи (ключ перевода или ответ Telegram).
        case failed(String)
    }

    /// Ждущий отчёт; `nil` — окна нет.
    private(set) var report: CrashReport?
    private(set) var phase: Phase = .idle
    /// Файл для системного «Поделиться» (бота нет в сборке или отправка не вышла и выбрали «Поделиться»).
    var shareFile: URL?

    /// Бот отчётов из сборки — запасной путь, когда сервер Sonar не принял отчёт. Нет ни сервера, ни бота —
    /// «Отправить лог» открывает «Поделиться».
    let bot: ReportBot?
    private let server: ServerSend?
    private let sender: @Sendable (ReportBot, CrashReport) async throws -> Void
    private let dismissStore: () -> Void
    private let exporter: (CrashReport) throws -> URL
    @ObservationIgnored private var observer: (any NSObjectProtocol)?

    init(bot: ReportBot? = ReportBot.bundled,
         server: ServerSend? = nil,
         report: CrashReport? = nil,
         sender: @escaping @Sendable (ReportBot, CrashReport) async throws -> Void = { bot, report in
             try await bot.send(caption: report.caption, fileName: report.fileName, file: Data(report.text.utf8))
         },
         dismiss: @escaping () -> Void = { CrashLog.dismiss() },
         exporter: @escaping (CrashReport) throws -> URL = CrashLog.exportFile) {
        self.bot = bot
        self.server = server
        self.report = report
        self.sender = sender
        self.dismissStore = dismiss
        self.exporter = exporter
    }

    /// Подхватить ждущий отчёт и следить за новыми (MetricKit приходит позже запуска).
    func observe() {
        refresh()
        guard observer == nil else { return }
        observer = NotificationCenter.default.addObserver(forName: CrashLog.didChange, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated { CrashReportCenter.shared.refresh() }
        }
    }

    func refresh() {
        // во время отправки отчёт не подменяем — дополнение MetricKit уйдёт в следующий раз
        guard phase == .idle || report == nil else { return }
        report = CrashLog.pendingReport
    }

    /// «Отправить лог» / «Ещё раз»: сервер Sonar → бот отчётов → «Поделиться» (как ПК `crashlog.rs` `send`).
    func send() async {
        guard let report, phase != .sending else { return }
        guard server != nil || bot != nil else { share(); return }
        phase = .sending
        if await viaServer(report) {
            phase = .sent
            dismissStore()
            return
        }
        guard let bot else {
            phase = .idle
            share()
            return
        }
        do {
            try await sender(bot, report)
            phase = .sent
            dismissStore()
        } catch let ReportBot.SendError.rejected(status, description) {
            phase = .failed(description.map { "Telegram: \($0)" } ?? "Telegram не принял отчёт (\(status))")
        } catch {
            phase = .failed("Нет связи с Telegram")
        }
    }

    private func viaServer(_ report: CrashReport) async -> Bool {
        guard let server else { return false }
        do {
            try await server(report)
            return true
        } catch {
            return false
        }
    }

    /// «Поделиться»: файл отчёта для системного листа.
    func share() {
        guard let report else { return }
        do {
            shareFile = try exporter(report)
        } catch {
            phase = .failed("Не удалось сохранить файл отчёта")
        }
    }

    /// Лист «Поделиться» закрыт: отправили — отчёт снимаем, отменили — окно остаётся.
    func shareFinished(completed: Bool) {
        if let shareFile { try? FileManager.default.removeItem(at: shareFile) }
        shareFile = nil
        if completed {
            phase = .sent
            dismissStore()
        }
    }

    /// «Закрыть» (и закрытие после «Отправлено ✓»).
    func close() {
        if phase != .sent { dismissStore() }
        report = nil
        phase = .idle
        shareFile = nil
    }
}

extension ReportServer {
    /// Сервер Sonar с текущей сессией; офлайн-режим или адреса сервера нет — `nil`.
    @MainActor
    static var live: ReportServer? {
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL else { return nil }
        return ReportServer(client: APIClient(base: base, token: AccountStore.shared.sessionToken))
    }
}
