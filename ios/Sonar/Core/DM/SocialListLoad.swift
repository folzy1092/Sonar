/// Первая загрузка списка ЛС или комнат — отдельный запрос: открытый сокет не заменяет снимок.
struct SocialListLoad {
    private(set) var loaded = false
    private(set) var failed = false
    private var revision: UInt64 = 0
    private var acceptedRevision: UInt64 = 0

    mutating func begin() -> UInt64 {
        revision &+= 1
        return revision
    }

    mutating func reset() {
        revision &+= 1
        acceptedRevision = revision
        loaded = false
        failed = false
    }

    func accepts(_ ticket: UInt64) -> Bool { ticket > acceptedRevision && ticket <= revision }

    /// Поздний ответ с прошлого экрана/аккаунта не может затереть новый.
    @discardableResult
    mutating func finish(_ ticket: UInt64, success: Bool) -> Bool {
        guard accepts(ticket) else { return false }
        if success {
            // Поток новых запросов не отбрасывает уже пришедший снимок, пока нет более свежего успешного.
            acceptedRevision = ticket
            loaded = true
            failed = false
        } else if ticket == revision {
            failed = !loaded
        }
        return true
    }

    func needsPoll(connected: Bool) -> Bool { !connected || !loaded }
}
