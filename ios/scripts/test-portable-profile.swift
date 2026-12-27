import Foundation

@main struct CheckPortableProfile {
    @MainActor static func main() throws {
        if CommandLine.arguments[1] == "--appearance" {
            try appearance()
            return
        }
        try boundaries()
        let output = URL(fileURLWithPath: CommandLine.arguments[1])
        for path in CommandLine.arguments.dropFirst(2) {
            let suite = "v3-" + UUID().uuidString
            let defaults = UserDefaults(suiteName: suite)!
            defer { defaults.removePersistentDomain(forName: suite) }
            let store = SettingsStore(storage: defaults, owner: { "A" })
            let data = try Data(contentsOf: URL(fileURLWithPath: path))
            let profile = SettingsProfile(file: data)!
            let styled = profile.updates[LookKey.style] == .string("sonar")
            precondition(SettingsFileV2.decode(data) == nil)
            if styled {
                precondition(profile.updates[LookKey.surface] == .string("monolith"))
                precondition(profile.updates.count > 4)
            } else {
                precondition(profile.local?.count == 4)
            }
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
            precondition(presets.map(\.name) == [styled ? "Ночь [L], (2) 音" : "Ночь [L] (2)"])
            if styled {
                precondition(reopened.string(LookKey.style) == "sonar")
                precondition(reopened.string(LookKey.surface) == "monolith")
            }
            precondition(presets[0].gains == [0, 1, 2, 3, 4, 5, 4, 3, 2, 1, 0, -1])
            let other = SettingsStore(storage: defaults, owner: { "B" })
            precondition(!other.hasLocalProfile && !other.canUndoPortable && other.portableExtras.retained.isEmpty)
            other.undoPortable()
            precondition(reopened.hasLocalProfile && reopened.canUndoPortable)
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
            precondition(reopened.string(LookKey.style) == "classic")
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

extension CheckPortableProfile {
    @MainActor static func appearance() throws {
        let suite = "appearance-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = SettingsStore(storage: defaults, owner: { "A" })
        func wire(_ rows: String) -> SettingsProfile {
            SettingsProfile(file: Data(#"["sonarprefs",3,"android",[\#(rows)]]"#.utf8))!
        }
        func encode(_ store: SettingsStore) throws -> [String: SettingValue] {
            let bytes = try SettingsFileV3.export(store)
            let pairs = (try JSONSerialization.jsonObject(with: bytes) as! [Any])[3] as! [[Any]]
            return Dictionary(uniqueKeysWithValues: pairs.compactMap { pair in
                guard let field = pair[0] as? String, field.hasPrefix("x.appearance_"), let value = pair[1] as? String else { return nil }
                return (field, .string(value))
            })
        }
        let standard = try encode(store)
        precondition(standard == ["x.appearance_style":.string("classic"), "x.appearance_surface":.string("classic")])
        let v1 = SettingsProfile(file: Data("v1.ios.animations=off".utf8))!
        precondition(store.apply(v1) && !store.bool("appearance.animations"))
        let old = SettingsProfile(file: Data(#"["sonarprefs",2,"ios",[["appearance.style","echo"],["appearance.surface","echo"]]]"#.utf8))!
        precondition(store.apply(old))
        let previous = store.storedValues
        var changes = 0
        store.onChange = { _ in changes += 1 }
        for preset in StylePreset.all {
            let profile = wire(#"["x.appearance_style","\#(preset.id)"]"#)
            precondition(store.string(LookKey.style) == "echo")
            precondition(profile.updates.count == preset.axes.count+1)
            for (key,value) in preset.axes { precondition(profile.updates[key] == value) }
            precondition(store.apply(profile))
            let reopened = SettingsStore(storage: defaults, owner: { "A" })
            let exported = try encode(reopened)
            precondition(exported["x.appearance_style"] == .string(preset.id))
            precondition(exported["x.appearance_surface"] == .string(preset.surface.rawValue))
            precondition(reopened.storedValues == previous)
            store.undoPortable()
            precondition(store.string(LookKey.style) == "echo" && store.string(LookKey.surface) == "echo")
        }
        let surface = wire(#"["x.appearance_surface","tactile"]"#)
        precondition(surface.updates == [LookKey.surface:.string("tactile")])
        precondition(store.apply(surface))
        precondition(store.string(LookKey.style) == "echo")
        store.undoPortable()
        for (id,material) in [("unknown","monolith"), ("sonar","other")] {
            let unsupported = wire(#"["x.appearance_style","\#(id)"],["x.appearance_surface","\#(material)"]"#)
            precondition(unsupported.updates.isEmpty && store.apply(unsupported))
            precondition(store.string(LookKey.style) == "echo" && store.string(LookKey.surface) == "echo")
            let exported = try encode(store)
            precondition(exported == unsupported.portable?.retained)
        }
        let data = try CommandLine.arguments.count == 4
            ? Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[3]))
            : Data(#"["sonarprefs",3,"windows",[["x.appearance_style","sonar"],["x.appearance_surface","monolith"]]]"#.utf8)
        let profile = SettingsProfile(file: data)!
        precondition(profile.updates[LookKey.style] == .string("sonar"))
        precondition(store.apply(profile))
        let reopened = SettingsStore(storage: defaults, owner: { "A" })
        precondition(reopened.portableExtras.retained.isEmpty && reopened.string(LookKey.surface) == "monolith")
        let exported = try SettingsFileV3.export(reopened)
        let read = SettingsProfile(file: exported)!
        precondition(read.updates[LookKey.style] == .string("sonar") && read.updates[LookKey.surface] == .string("monolith"))
        try exported.write(to: URL(fileURLWithPath: CommandLine.arguments[2]), options: .atomic)
        precondition(changes == 0 && reopened.storedValues == previous)
        let other = SettingsStore(storage: defaults, owner: { "B" })
        precondition(!other.hasLocalProfile && other.string(LookKey.style) == "classic")
        reopened.set("appearance.icon_stroke", .double(1.5))
        let changed = try encode(reopened)
        precondition(changed["x.appearance_style"] == nil && changed["x.appearance_surface"] == .string("monolith"))
        reopened.undoPortable()
        precondition(reopened.double("appearance.icon_stroke") == 1.5)
        precondition(reopened.string(LookKey.style) == "echo")
        precondition(reopened.portableExtras.retained["x.appearance_surface"] == .string("other"))
        reopened.clearProfile()
        reopened.set(LookKey.style, .string("custom:private"))
        let localOnly = try encode(reopened)
        precondition(localOnly.isEmpty)
        let extras = (0..<63).map { #"["windows.a\#($0)",true]"# }
        let limit = wire((extras + [#"["x.appearance_style","sonar"]"#]).joined(separator: ","))
        precondition(reopened.apply(limit))
        let packed = try SettingsFileV3.export(reopened)
        let unpacked = SettingsProfile(file: packed)!
        precondition(unpacked.portable?.retained.count == 63 && unpacked.updates[LookKey.style] == .string("sonar"))
        print("H08: v1, v2, семь стилей v3, только поверхность, неизвестная пара, 64 поля, отмена и ручная правка")
    }
}
