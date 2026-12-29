import Foundation

/// Узкий редактор уже декодированного JSON-снимка: остальные поля остаются байт-в-байт.
/// Не ищет `"rows"` в строках и вложенных объектах; учитывает escape, вложенность,
/// пробелы, пустой массив. Любое несовпадение формы/числа записей → полный Codable encode.
enum ListeningJSON {
    static func replace(_ data: Data, array: String, count: Int, index: Int, element: Data,
                        fields: [String]? = nil) -> Data? {
        guard let layout = layout(data, array: array, count: count),
              layout.elements.indices.contains(index) else { return nil }
        let range = layout.elements[index]
        let replacement: Data
        if let fields {
            // На финализации меняются только длительность и, возможно, интервалы.
            // Даже неизвестные поля той же строки остаются нетронутыми.
            guard let patched = patchObject(data.subdata(in: range), with: element, fields: fields) else { return nil }
            replacement = patched
        } else { replacement = element }
        var result = data
        result.replaceSubrange(range, with: replacement)
        return result
    }

    private struct ObjectField {
        let name: Range<Int>
        let value: Range<Int>
    }

    private struct ObjectLayout {
        let end: Int
        let fields: [String: ObjectField]
    }

    private static func objectLayout(_ data: Data) -> ObjectLayout? {
        data.withUnsafeBytes { bytes in
            var scanner = Scanner(bytes: bytes)
            guard scanner.take(123) else { return nil }
            var fields: [String: ObjectField] = [:]
            let decoder = JSONDecoder()
            if !scanner.take(125) {
                while true {
                    guard let key = scanner.string(), scanner.take(58), let value = scanner.value(),
                          let name = try? decoder.decode(String.self, from: Data(bytes[key])),
                          fields[name] == nil else { return nil }
                    fields[name] = ObjectField(name: key, value: value)
                    if scanner.take(125) { break }
                    guard scanner.take(44) else { return nil }
                }
            }
            let end = scanner.position - 1
            scanner.space()
            guard scanner.position == bytes.count else { return nil }
            return ObjectLayout(end: end, fields: fields)
        }
    }

    private static func patchObject(_ old: Data, with new: Data, fields: [String]) -> Data? {
        guard Set(fields).count == fields.count, let original = objectLayout(old), let update = objectLayout(new) else { return nil }
        var replacements: [(Range<Int>, Data)] = []
        var additions = Data()
        for name in fields {
            guard let next = update.fields[name] else { return nil }
            if let previous = original.fields[name] {
                replacements.append((previous.value, new.subdata(in: next.value)))
            } else {
                if !original.fields.isEmpty || !additions.isEmpty { additions.append(44) }
                additions.append(new.subdata(in: next.name.lowerBound ..< next.value.upperBound))
            }
        }
        var result = old
        if !additions.isEmpty { result.insert(contentsOf: additions, at: original.end) }
        for (range, value) in replacements.sorted(by: { $0.0.lowerBound > $1.0.lowerBound }) {
            result.replaceSubrange(range, with: value)
        }
        return result
    }

    static func append(_ data: Data, array: String, count: Int, drop: Int, element: Data) -> Data? {
        guard drop >= 0, drop <= count, let layout = layout(data, array: array, count: count) else { return nil }
        // Непрерывный суффикс берём из исходного JSON без повторного кодирования.
        var content = Data()
        if drop < count {
            content.append(data.subdata(in: layout.elements[drop].lowerBound ..< layout.elements[count - 1].upperBound))
            content.append(44) // comma
        }
        content.append(element)
        var result = data
        result.replaceSubrange(layout.content, with: content)
        return result
    }

    private struct Layout {
        let content: Range<Int>
        let elements: [Range<Int>]
    }

    private static func layout(_ data: Data, array: String, count: Int) -> Layout? {
        guard count >= 0, data.startIndex == 0 else { return nil }
        return data.withUnsafeBytes { bytes in
            var scanner = Scanner(bytes: bytes)
            guard scanner.take(123) else { return nil } // {
            let decoder = JSONDecoder()
            var match: Layout?
            if scanner.take(125) { return nil }
            while true {
                guard let name = scanner.string(), scanner.take(58),
                      let field = try? decoder.decode(String.self, from: Data(bytes[name])) else { return nil }
                if field == array {
                    guard match == nil, let found = scanner.array(count: count) else { return nil }
                    match = found
                } else if scanner.value() == nil { return nil }
                if scanner.take(125) { break }
                guard scanner.take(44) else { return nil }
            }
            scanner.space()
            return scanner.position == bytes.count ? match : nil
        }
    }

    private struct Scanner {
        let bytes: UnsafeRawBufferPointer
        var position = 0

        mutating func space() {
            while position < bytes.count {
                switch bytes[position] {
                case 9, 10, 13, 32: position += 1
                default: return
                }
            }
        }

        mutating func take(_ byte: UInt8) -> Bool {
            space()
            guard position < bytes.count, bytes[position] == byte else { return false }
            position += 1
            return true
        }

        mutating func string() -> Range<Int>? {
            space()
            let start = position
            guard take(34) else { return nil }
            while position < bytes.count {
                let c = bytes[position]
                position += 1
                if c == 34 { return start ..< position }
                if c == 92 { // Escape: следующий байт не может завершить строку.
                    guard position < bytes.count else { return nil }
                    position += 1
                }
            }
            return nil
        }

        mutating func value() -> Range<Int>? {
            space()
            let start = position
            guard position < bytes.count else { return nil }
            let first = bytes[position]
            if first == 34 { return string() }
            if first == 123 || first == 91 {
                // JSONDecoder уже проверил синтаксис всего снимка. Здесь только
                // пропускаем вложенные значения без декодирования их содержимого.
                var depth = 1
                position += 1
                while position < bytes.count {
                    switch bytes[position] {
                    case 34: guard string() != nil else { return nil }
                    case 123, 91: depth += 1; position += 1
                    case 125, 93:
                        depth -= 1
                        position += 1
                        if depth == 0 { return start ..< position }
                    default: position += 1
                    }
                }
                return nil
            }
            while position < bytes.count {
                switch bytes[position] {
                case 9, 10, 13, 32, 44, 93, 125:
                    return position > start ? start ..< position : nil
                default: position += 1
                }
            }
            return position > start ? start ..< position : nil
        }

        mutating func array(count: Int) -> Layout? {
            guard take(91) else { return nil }
            let start = position
            var elements = [Range<Int>]()
            if take(93) { return count == 0 ? Layout(content: start ..< (position - 1), elements: []) : nil }
            elements.reserveCapacity(count)
            while true {
                guard elements.count < count, let item = value() else { return nil }
                elements.append(item)
                if take(93) {
                    guard elements.count == count else { return nil }
                    return Layout(content: start ..< (position - 1), elements: elements)
                }
                guard take(44) else { return nil }
            }
        }
    }
}
