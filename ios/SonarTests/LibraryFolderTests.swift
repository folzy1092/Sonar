import Foundation
import XCTest
@testable import Sonar

@MainActor
final class LibraryFolderTests: XCTestCase {
    private typealias Field = LibraryFolders.Field
    private let a = "00000000-0000-4000-8000-00000000000a"
    private let b = "00000000-0000-4000-8000-00000000000b"
    private let c = "00000000-0000-4000-8000-00000000000c"
    private var root: LibraryFolders {
        .init([Field.name(a).key:"A", Field.name(b).key:"B", Field.name(c).key:"C",
               Field.parent(b).key:a, Field.parent(c).key:b, Field.playlist("pl_x").key:c])
    }

    func testReadRepairAndOrderIndependence() throws {
        var raw = root.rows
        raw[Field.parent(a).key] = c
        let keys = Array(raw.keys)
        for n in keys.indices {
            let order = Array(keys[n...]) + Array(keys[..<n])
            let folders = LibraryFolders(Dictionary(uniqueKeysWithValues: order.map { ($0, raw[$0]!) }))
            XCTAssertEqual(folders.children(nil), [a])
            XCTAssertEqual(folders.parents, [b:a, c:b])
            XCTAssertEqual(folders.rows, raw)
        }
        raw[Field.name(b).key] = ""
        XCTAssertEqual(LibraryFolders(raw).children(nil), [c])
        raw[Field.name(c).key] = ""
        XCTAssertNil(LibraryFolders(raw).location(.playlist("pl_x")))
        XCTAssertFalse(root.canMove(.folder(a), to: c))
        XCTAssertFalse(root.canMove(.folder(b), to: b))
        XCTAssertNil(root.move(.folder(a), to: c))
    }

    func testRenameMoveDeleteUndoAndStaleWrites() throws {
        let outer = try XCTUnwrap(root.move(.folder(c), to: nil))
        var changed = try XCTUnwrap(root.applying(outer))
        XCTAssertEqual(LibraryFolders(changed).children(nil), [a,c])
        changed[Field.name(b).key] = "renamed"
        let undo = LibraryFolders(try XCTUnwrap(LibraryFolders(changed).applying(outer.undo)))
        XCTAssertEqual(undo.parents[c], b)
        XCTAssertEqual(undo.names[b], "renamed")
        changed[Field.parent(b).key] = c
        XCTAssertNil(LibraryFolders(changed).applying(outer.undo))
        changed[Field.parent(c).key] = a
        XCTAssertNil(LibraryFolders(changed).applying(outer.undo))
        let remove = try XCTUnwrap(root.remove(c))
        let deleted = LibraryFolders(try XCTUnwrap(root.applying(remove)))
        XCTAssertNil(deleted.location(.playlist("pl_x")))
        let move = try XCTUnwrap(deleted.move(.playlist("pl_x"), to: a))
        let other = LibraryFolders(try XCTUnwrap(deleted.applying(move)))
        let restored = LibraryFolders(try XCTUnwrap(other.applying(remove.undo)))
        XCTAssertEqual(restored.location(.playlist("pl_x")), a)
        XCTAssertEqual(restored.names[c], "C")
    }

    func testScopesSyncResetAndDelayedAccount() throws {
        final class Owner { var id = "one" }
        let owner = Owner()
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults, owner: { owner.id })
        let adapter = SettingsSyncAdapter(settings: settings)
        let change = try XCTUnwrap(LibraryFolders([:]).create("  Зал  ", in:nil, id:a))
        XCTAssertTrue(settings.applyFolderEdit(change, owner:"one"))
        settings.reset()
        let key = Field.name(a).key
        XCTAssertEqual(adapter.snapshot(journal:.init())[SyncKey("setting",key)], .string("Зал"))
        let foreign = SyncChange(type:"setting", key:key, value:.string("Спорт"), rev:4)
        owner.id = "two"
        XCTAssertTrue(settings.folderRows.isEmpty)
        XCTAssertFalse(settings.applyFolderEdit(change.undo, owner:"one"))
        XCTAssertFalse(adapter.apply(foreign, journal:.init()))
        let other = SettingsSyncAdapter(settings:settings)
        XCTAssertTrue(other.apply(foreign, journal:.init()))
        XCTAssertEqual(settings.folderRows[key], "Спорт")
        XCTAssertNil(adapter.snapshot(journal:.init())[SyncKey("setting",key)])
        owner.id = "one"
        let restarted = SettingsStore(storage:defaults, owner:{ owner.id })
        XCTAssertEqual(restarted.folderRows[key], "Зал")
        XCTAssertTrue(adapter.apply(foreign, journal:.init()))
        XCTAssertFalse(settings.applyFolderEdit(change.undo, owner:"one"))
        for invalid in [JSONValue.int(1), .bool(false), .string(String(repeating:"X",count:121)), .string("   ")] {
            XCTAssertFalse(adapter.apply(.init(type:"setting",key:key,value:invalid,rev:5), journal:.init()))
        }
        XCTAssertNil(Field(LibraryFolders.prefix + "parent." + a.uppercased()))
        XCTAssertNil(Field(LibraryFolders.prefix + "playlist./bad"))
        XCTAssertEqual(settings.folderRows[key], "Спорт")
    }
}
