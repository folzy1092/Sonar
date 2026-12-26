import Foundation

@main struct CheckPortableProfile {
    @MainActor static func main() throws {
        try boundaries()
        let output = URL(fileURLWithPath: CommandLine.arguments[1])
        for path in CommandLine.arguments.dropFirst(2) {
            let suite = "v3-" + UUID().uuidString
            let defaults = UserDefaults(suiteName: suite)!
            defer { defaults.removePersistentDomain(forName: suite) }
            let store = SettingsStore(storage: defaults, owner: { "A" })
            let data = try Data(contentsOf: URL(fileURLWithPath: path))
            let profile = SettingsProfile(file: data)!
            precondition(profile.local?.count == 4 && SettingsFileV2.decode(data) == nil)
            precondition(profile.portable?.retained == ["x.future.mode": .string("quiet"), "windows.visualizer": .bool(true)])
            precondition(store.bool("appearance.animations") && !store.hasLocalProfile)
            var changes = 0
            store.onChange = { _ in changes += 1 }
            store.apply(profile)
            precondition(changes == 0 && store.storedValues.isEmpty)
            let reopened = SettingsStore(storage: defaults, owner: { "A" })
            precondition(reopened.value("x.future.mode") == nil && reopened.value("windows.visualizer") == nil)
            precondition(reopened.bool("audio.eq_enabled") && !reopened.bool("appearance.animations"))
            precondition(reopened.string("audio.eq") == "-3,1,2,0,-2,1,0,2,1,0,2,-1")
            let presets = EqualizerUserPresets.parse(reopened.string(EqualizerUserPresets.key))
            precondition(presets.map(\.name) == ["Ночь [L] (2)"])
            precondition(presets[0].gains == [0, 1, 2, 3, 4, 5, 4, 3, 2, 1, 0, -1])
            let other = SettingsStore(storage: defaults, owner: { "B" })
            precondition(!other.hasLocalProfile && !other.canUndoPortable && other.portableExtras.retained.isEmpty)
            let exported = try SettingsFileV3.export(reopened)
            let reread = SettingsProfile(file: exported)!
            precondition(reread.portable?.retained == profile.portable?.retained)
            precondition(Set(reread.updates.keys) == Set(profile.updates.keys))
            precondition(reread.local?["audio.eq"] == profile.local?["audio.eq"])
            try exported.write(to: output, options: .atomic)
            reopened.set("audio.eq_enabled", false)
            reopened.undoPortable()
            precondition(!reopened.hasLocalProfile && !reopened.bool("audio.eq_enabled"))
            precondition(reopened.portableExtras.retained.isEmpty && reopened.bool("appearance.animations"))
            print("P08: \(URL(fileURLWithPath: path).lastPathComponent) → iOS → повторное чтение и отмена")
        }
    }

    @MainActor static func boundaries() throws {
        func data(_ rows: String, source: String = "android") -> Data {
            Data(#"["sonarprefs",3,"\#(source)",[\#(rows)]]"#.utf8)
        }
        let good = #"["x.next",true]"#
        for item in [
            #"["x.next",2]"#, #"["x.num",1000001]"#, #"["android.value",-1000001]"#,
            #"["x.f",0.1]"#, #"["x.str","abc/def"]"#, #"["x.str","_abc"]"#,
            #"["x.kkk","ABCDEFGHIJKLMNOPQRSTUVWXYZ"]"#, #"["x.Invalid","yes"]"#,
            #"["macos.view",false]"#, #"["profile.name","abc"]"#, #"["audio.eq",[1,2,3]]"#,
            #"["audio.eq",[0,0,0,0,0,0,0,0,0,0,0,12.1]]"#, #"["audio.eq_enabled",1]"#,
            #"["audio.eq_presets",[["a/b",[0,0,0,0,0,0,0,0,0,0,0,0]]]]"#,
            #"["x.future",true,false]"#, #"["x.future",null]"#, #"["x.future",{}]"#,
            #"["x.future",["array"]]"#, #"["x.future",false,]"#
        ] {
            precondition(SettingsProfile(file: data(good + "," + item)) == nil, item)
        }
        for word in ["token","secret","pass","path","auth","email","login","user","url","key","cookie"] {
            precondition(SettingsProfile(file: data(#"["ios.a\#(word)b",true]"#)) == nil)
        }
        precondition(SettingsProfile(file: data("")) == nil)
        precondition(SettingsProfile(file: data(good, source: "linux")) == nil)
        precondition(SettingsProfile(file: data(good) + Data(repeating: 32, count: 65_536)) == nil)
        precondition(SettingsProfile(file: Data(#"["sonarprefs",2,"ios",[["x.next",true]]]"#.utf8)) == nil)
        let suite = "v3-boundary-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = SettingsStore(storage: defaults)
        let entries = (0..<64).map { #"["windows.a\#($0)",-1000000]"# }
        let all = entries.joined(separator: ",")
        precondition(SettingsProfile(file: data(all + "," + good)) == nil)
        store.apply(SettingsProfile(file: data(all))!)
        let sixtyFour = try SettingsFileV3.export(store)
        precondition(SettingsProfile(file: sixtyFour)?.portable?.retained.count == 64)
        let subset = entries.dropLast().joined(separator: ",") + #",["appearance.animations",false]"#
        precondition(!store.apply(SettingsProfile(file: data(subset))!))
        precondition(store.portableExtras.retained.count == 64)
        store.clearProfile()
        store.apply(SettingsProfile(file: data(#"["windows.a0",true]"#))!)
        store.apply(SettingsProfile(file: data(subset))!)
        let preferred = try SettingsFileV3.export(store)
        precondition(SettingsProfile(file: preferred)?.updates == ["appearance.animations": .bool(false)])
        store.undoPortable()
        precondition(store.portableExtras.retained == ["windows.a0": .bool(true)])
        store.clearProfile()
        precondition(!store.hasLocalProfile && !store.canUndoPortable)
        print("P08: ограничения 64 поля и 64 КиБ, разделение v2/v3, неполный профиль и откат")
    }
}
