#!/usr/bin/env python3
"""N01. Настоящие граф папок, UserDefaults, reset и путь setting в адаптере, без аккаунта и сервера."""
import shutil
import subprocess
import tempfile
from pathlib import Path

ios = Path(__file__).resolve().parents[1]
core = ios / "Sonar/Core"
store = (core / "Settings/SettingsStore.swift").read_text()
adapter = (core / "Sync/StoreAdapters.swift").read_text().split("@MainActor\nfinal class SettingsSyncAdapter:", 1)[1].split("\nextension PlayUpload", 1)[0]
folder_part = store[store.rindex("extension SettingsStore {"):]
reset = store[store.index("    func reset() {"):store.index("\n    }", store.index("    func reset() {")) + 6]
with tempfile.TemporaryDirectory(prefix="sonar-folders-") as folder:
    root = Path(folder)
    src = root / "Sources/Sonar"
    tests = root / "Tests/SonarTests"
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name:"FoldersHost",platforms:[.macOS(.v15)],targets:[
    .target(name:"Sonar"), .testTarget(name:"SonarTests",dependencies:["Sonar"])])
""")
    for file in ["Library/LibraryFolders", "Sync/SyncModels", "Models/JSONValue"]:
        shutil.copy(core / (file + ".swift"), src)
    shutil.copy(ios / "SonarTests/LibraryFolderTests.swift", tests)
    # Остальные домены (не папки) здесь не активны.
    (src / "Storage.swift").write_text(store[:store.index("@MainActor\n@Observable")] + """
struct SyncJournal {}
protocol SyncAdapter {}
enum Other {
    static let key = "", keys = Set<String>()
    static func parse(_ value: JSONValue) -> String { "" }
    static func encode(_ value: String) -> String { value }
    static func decode(_ value: String) -> String { value }
    static func json(_ value: String) -> JSONValue { .string(value) }
}
typealias ArtistPrefs = Other
typealias CustomStyles = Other
typealias HiddenPlaylists = Other
enum ReleaseMemory {
    static let keys = Set<String>()
    static func parse(_ value: JSONValue) -> [String] { [] }
    static func decode(_ value: String) -> [String] { [] }
    static func json(_ value: [String]) -> JSONValue { .null }
    static func encode(_ value: [String]) -> String { "" }
    static func merge(incoming: [String], local: [String]) -> [String] { [] }
}
@MainActor final class SettingsStore {
    let storage: UserDefaults
    let owner: @MainActor () -> String
    var onChange: (@MainActor (String) -> Void)?
    var folderRevision = 0
    static let storageKey = "base"
    var values = [String: SettingValue]()
    var storedValues: [String:SettingValue] { values }
    var serverRevision = 0
    var roomVisibilityRevision: UInt64? = 0
    init(storage: UserDefaults, owner: @escaping @MainActor () -> String) {
        self.storage = storage
        self.owner = owner
    }
    func clearProfile() {}
    func serverSetting(_ key: String) -> Bool { false }
    func observeWaveSettings() {}
    func remove(_ key: String) { fatalError() }
    func set(_ key: String, _ value: SettingValue, fromSync: Bool) { fatalError() }
""" + reset + "\n}\n" + folder_part + "\n@MainActor final class SettingsSyncAdapter:" + adapter)
    subprocess.run(["swift","test","--package-path",folder,"--jobs","1"],check=True,timeout=240)
