// Q1–Q5. Полный порядок ID в одном собственном списке до фильтров. Не связан с оплатой.
struct PlaylistAccess: Sendable {
    enum Mode: String, Decodable, Sendable { case off, free, deep }
    let space: Int?
    private let allowed: Set<String>
    var playable: Int { allowed.count }

    init(orderedIDs: [String], mode: Mode = .off) {
        switch mode {
        case .off: space = nil
        case .free: space = max(0, 500 - orderedIDs.count)
        case .deep: space = max(0, 2000 - orderedIDs.count)
        }
        // Не ухудшаем доступ к прежним спискам Deep длиннее 2000.
        allowed = Set(orderedIDs.prefix(mode == .free ? 500 : orderedIDs.count))
    }

    func allows(_ itemID: String) -> Bool { allowed.contains(itemID) }
}
