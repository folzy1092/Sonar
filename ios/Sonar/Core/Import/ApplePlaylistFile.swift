import Foundation
#if canImport(FoundationXML)
import FoundationXML
#endif
import CoreFoundation
import CryptoKit

/// Parses a user-selected Music/iTunes XML playlist export. This is metadata-only:
/// Location, cloud URLs, custom fields and all account identifiers are never consumed.
enum ApplePlaylistFile {
    static let sourceMarker = "local-import:apple-xml"

    /// Recognize older drafts without migrating or deleting older saved playlists.
    static func isSource(_ raw: String) -> Bool {
        raw == "sonar:music-xml" || raw == sourceMarker || raw.hasPrefix(sourceMarker + ":") || raw.hasPrefix("local-import:vk-json:") || raw.hasPrefix("local-import:deezer-json:")
    }

    /// Same SHA-256 input as Android. Metadata only, ordered occurrences (including repeats).
    static func sourceRef(title: String, ordered: [Track?]) -> String {
        var bytes = Data()
        func value(_ s: String) {
            bytes.append(contentsOf: s.utf8)
            bytes.append(0)
        }
        value(title)
        for row in ordered {
            value(row?.ref ?? "")
            value(row?.title ?? "")
            value(row?.artist ?? "")
            value(row.map { String($0.durationMs) } ?? "null")
        }
        let hash = SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
        return sourceMarker + ":" + hash
    }
    static let maxBytes = 2 * 1024 * 1024
    static let maxRows = 2000
    static let invalid = "Не удалось прочитать XML-плейлист Apple Music"
    static let tooLarge = "XML-плейлист превышает лимит 2 МБ или 2000 треков"

    static func read(_ url: URL) throws -> [ImportSource] {
        guard url.isFileURL else { throw ServiceError(message: invalid) }
        #if canImport(Darwin)
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        #endif
        do {
            let file = try FileHandle(forReadingFrom: url)
            defer { try? file.close() }
            var data = Data()
            while data.count <= maxBytes {
                try Task.checkCancellation()
                let n = min(65536, maxBytes + 1 - data.count)
                guard let chunk = try file.read(upToCount: n), !chunk.isEmpty else { break }
                data.append(chunk)
            }
            return try parse(data)
        } catch is CancellationError {
            throw CancellationError()
        } catch let error as ServiceError {
            throw error
        } catch {
            // Path and filenames may contain personal data. Never forward system error details.
            throw ServiceError(message: invalid)
        }
    }

    static func parse(_ raw: Data) throws -> [ImportSource] {
        try Task.checkCancellation()
        let payload = raw.prefix(3) == Data([0xef, 0xbb, 0xbf]) ? raw.dropFirst(3) : raw
        if raw.count <= maxBytes, payload.first(where: { ![9, 10, 13, 32].contains($0) }) == 123 {
            return [try readCatalogJSON(payload)]
        }
        guard raw.count <= maxBytes else { throw ServiceError(message: tooLarge) }
        // Music exports a standard XML property list. Reject binary plists, entity declarations
        // and alternate encodings; strip Apple's fixed DTD so neither parser can resolve it.
        guard let xml = String(data: raw, encoding: .utf8), !xml.contains("\u{0}") else {
            throw ServiceError(message: invalid)
        }
        let dtd = #"<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">"#
        let legacy = dtd.replacingOccurrences(of: "-//Apple//DTD", with: "-//Apple Computer//DTD")
        let allowed = [dtd, legacy, dtd.replacingOccurrences(of: "http://", with: "https://"),
                       legacy.replacingOccurrences(of: "http://", with: "https://")]
        var clean = xml
        var position = clean.startIndex
        if position < clean.endIndex, clean[position] == "\u{FEFF}" {
            position = clean.index(after: position)
        }
        func skipWhitespace() {
            while position < clean.endIndex, clean[position].isWhitespace {
                position = clean.index(after: position)
            }
        }
        skipWhitespace()
        if clean[position...].hasPrefix("<?xml") {
            guard let declarationEnd = clean[position...].range(of: "?>") else {
                throw ServiceError(message: invalid)
            }
            position = declarationEnd.upperBound
            skipWhitespace()
        }
        if let declaration = allowed.first(where: { clean[position...].hasPrefix($0) }) {
            clean.removeSubrange(position..<clean.index(position, offsetBy: declaration.count))
        }
        // Only one exact declaration in the prolog may be removed. Duplicates, embedded
        // declarations, unknown DTDs and entity definitions are rejected, not normalized.
        guard !clean.contains("<!DOCTYPE"), !clean.contains("<!ENTITY") else { throw ServiceError(message: invalid) }
        let data = Data(clean.utf8)
        let bounds = XMLBounds()
        let parser = XMLParser(data: data)
        parser.shouldResolveExternalEntities = false
        parser.delegate = bounds
        guard parser.parse(), !bounds.invalid else { throw ServiceError(message: invalid) }
        var format = PropertyListSerialization.PropertyListFormat.xml
        guard let root = (try? PropertyListSerialization.propertyList(from: data, options: [], format: &format)) as? [String: Any],
              format == .xml, let tracks = root["Tracks"] as? [String: Any],
              let playlists = root["Playlists"] as? [[String: Any]], !playlists.isEmpty else {
            throw ServiceError(message: invalid)
        }
        guard tracks.count <= maxRows, playlists.count <= 100 else { throw ServiceError(message: tooLarge) }
        // Ignore the synthetic system master list. Each explicit playlist remains user-selectable.
        let collections = playlists.filter { ($0["Master"] as? Bool) != true && $0["Playlist Items"] != nil }
        guard !collections.isEmpty else { throw ServiceError(message: invalid) }
        var rowsSeen = 0
        var sources: [ImportSource] = []
        for list in collections {
            try Task.checkCancellation()
            guard let title = string(list["Name"]), !title.isEmpty,
                  let items = list["Playlist Items"] as? [[String: Any]] else {
                throw ServiceError(message: invalid)
            }
            if items.isEmpty { continue }
            guard items.count <= maxRows - rowsSeen else { throw ServiceError(message: tooLarge) }
            rowsSeen += items.count
            let ordered = try items.map { item -> Track? in
                guard let trackID = integer(item["Track ID"]), trackID > 0 else {
                    throw ServiceError(message: invalid)
                }
                guard let entry = tracks[String(trackID)] as? [String: Any],
                      let title = string(entry["Name"]), !title.isEmpty,
                      let artist = string(entry["Artist"]), !artist.isEmpty else { return nil }
                let rawDuration = integer(entry["Total Time"]) ?? 0
                let duration = (0...Int(Int32.max)).contains(rawDuration) ? rawDuration : 0
                let key = string(entry["Persistent ID"]).flatMap { id in
                    id.utf8.count == 16 && id.range(of: #"^[0-9A-Fa-f]{16}$"#, options: .regularExpression) != nil
                        ? id.uppercased() : nil
                } ?? String(trackID)
                return Track(ref: "catalog:apple-file:" + key, title: title, artist: artist, artists: [], album: nil,
                             durationMs: duration, coverURL: nil, url: nil, explicit: false, available: false)
            }
            let rows = ordered.compactMap { $0 }
            let head = ImportHead(service: nil, album: false, title: title, owner: "", coverURL: nil,
                                  total: ordered.count, source: sourceRef(title: title, ordered: ordered),
                                  catalog: .apple, partial: rows.count != ordered.count)
            sources.append(ImportSource(head: head, tracks: rows))
        }
        guard !sources.isEmpty else { throw ServiceError(message: invalid) }
        return sources
    }

    private static func readCatalogJSON(_ raw: Data) throws -> ImportSource {
        struct List: Decodable {
            struct Row: Decodable {
                let id: String
                let title: String
                let artist: String
                let duration_ms: Int?
            }
            let provider: ExternalCatalogLink.Provider
            let title: String
            let tracks: [Row]
        }
        let invalid = ServiceError(message: "Не удалось прочитать JSON плейлиста.")
        func text(_ value: String) -> String? {
            guard value.utf16.count <= 300, !value.unicodeScalars.contains(where: { $0.value < 32 || $0.value == 127 }) else { return nil }
            let trimmed = value.trimmingCharacters(in: .whitespaces)
            return trimmed.isEmpty ? nil : trimmed
        }
        guard let list = try? JSONDecoder().decode(List.self, from: raw),
              list.provider != .apple, let title = text(list.title), !list.tracks.isEmpty else { throw invalid }
        guard list.tracks.count <= maxRows else { throw ServiceError(message: tooLarge) }
        let idPattern = list.provider == .vk ? #"^-?[1-9][0-9]{0,18}_[1-9][0-9]{0,18}$"# : #"^[1-9][0-9]{0,18}$"#
        let provider = list.provider.rawValue
        let tracks = try list.tracks.map { row in
            let duration = row.duration_ms ?? 0
            guard row.id.range(of: idPattern, options: .regularExpression) != nil,
                  let name = text(row.title), let artist = text(row.artist), (0...86_400_000).contains(duration) else { throw invalid }
            return Track(ref: "catalog:\(provider)-file:" + row.id, title: name, artist: artist, artists: [], album: nil,
                         durationMs: duration, coverURL: nil, url: nil, explicit: false, available: false)
        }
        let source = sourceRef(title: title, ordered: tracks.map(Optional.some))
            .replacingOccurrences(of: sourceMarker, with: "local-import:\(provider)-json")
        return ImportSource(head: .init(service: nil, album: false, title: title, owner: "", coverURL: nil,
                          total: tracks.count, source: source, catalog: list.provider), tracks: tracks)
    }

    private static func string(_ value: Any?) -> String? {
        guard let value = value as? String, value.utf16.count <= 1024 else { return nil }
        return value.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func integer(_ value: Any?) -> Int? {
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
              let integer = Int(number.stringValue) else { return nil }
        return integer
    }

    /// Reject deeply nested and excessively fragmented XML before Foundation builds its property-list object graph.
    private final class XMLBounds: NSObject, XMLParserDelegate {
        var invalid = false
        private var depth = 0
        private var count = 0
        func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?,
                    qualifiedName qName: String?, attributes attributeDict: [String: String]) {
            depth += 1
            count += 1
            if depth > 16 || count > 100_000 {
                invalid = true
                parser.abortParsing()
            }
        }
        func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) {
            depth -= 1
        }
    }
}
