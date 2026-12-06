import XCTest
@testable import Sonar

/// Свои стили (`appearance.custom_styles`): формат ПК (`windows/src/theme/style.ts`), круг encode / decode,
/// выбор и удаление, синк массив ⇄ строка.
@MainActor
final class CustomStylesTests: XCTestCase {
    /// Так ПК кладёт в настройки (`newCustom` + `StyleAxes`): массив объектов, `icon_stroke` — число.
    private let pcJSON = """
    [{"id":"k3j9x2","name":"Мой","axes":{"surface":"monolith","font":"Golos Text Variable","font_display":"Unbounded Variable","title_style":"editorial","icon_stroke":1.5,"anim_track":"edge","anim_like":"signal","anim_nav":"dot","progress_look":"wave","loading":"ring"}},
     {"id":"0a0a0a","name":"  Тихий  ","axes":{"surface":"echo","font":"Onest Variable","font_display":"Science Gothic Variable","title_style":"plain","icon_stroke":2,"anim_track":"echo","anim_like":"pop","anim_nav":"capsule","progress_look":"line","loading":"color"}}]
    """

    private func settings() -> SettingsStore {
        SettingsStore(storage: UserDefaults(suiteName: "custom-styles-\(UUID().uuidString)")!)
    }

    func testParsesPCFormat() throws {
        let list = CustomStyles.decode(pcJSON)
        XCTAssertEqual(list.map(\.id), ["k3j9x2", "0a0a0a"])
        XCTAssertEqual(list[0].name, "Мой")
        XCTAssertEqual(list[1].name, "Тихий")
        let axes = list[0].axes
        XCTAssertEqual(axes.surface, "monolith")
        XCTAssertEqual(axes.fontDisplay, "Unbounded Variable")
        XCTAssertEqual(axes.titleStyle, "editorial")
        XCTAssertEqual(axes.iconStroke, 1.5)
        XCTAssertEqual(axes.animLike, "signal")
        XCTAssertEqual(axes.progressLook, "wave")
        XCTAssertEqual(axes.loading, "ring")
        XCTAssertEqual(list[1].axes.iconStroke, 2)
        XCTAssertEqual(list[0].styleID, "custom:k3j9x2")
        XCTAssertEqual(list[0].surface, .monolith)
    }

    func testRoundTripKeepsPCKeys() throws {
        let list = CustomStyles.decode(pcJSON)
        XCTAssertEqual(CustomStyles.decode(CustomStyles.encode(list)), list)
        // синк отдаёт ПК тот же массив: те же ключи осей, snake_case
        let json = CustomStyles.json(list)
        XCTAssertEqual(json.array?.count, 2)
        XCTAssertEqual(json[0]["id"].string, "k3j9x2")
        XCTAssertEqual(json[0]["axes"]["font_display"].string, "Unbounded Variable")
        XCTAssertEqual(json[0]["axes"]["icon_stroke"].number, 1.5)
        XCTAssertEqual(json[0]["axes"]["progress_look"].string, "wave")
        XCTAssertEqual(CustomStyles.parse(json), list)
    }

    func testBrokenEntriesAreSkipped() {
        let raw = """
        [{"id":"a1","name":"Ок","axes":{"surface":"edge"}},{"id":"","name":"Без id","axes":{}},{"name":"Нет id"},
         {"id":"a1","name":"Дубль","axes":{}},{"id":"b2","name":"   ","axes":{}},5]
        """
        let list = CustomStyles.decode(raw)
        XCTAssertEqual(list.map(\.id), ["a1"])
        // недостающие оси — из «Классики», записанная — как есть
        XCTAssertEqual(list[0].axes.surface, "edge")
        XCTAssertEqual(list[0].axes.font, CustomStyleAxes.classic.font)
        XCTAssertEqual(CustomStyles.decode("не json"), [])
        XCTAssertEqual(CustomStyles.decode("{}"), [])
        XCTAssertEqual(CustomStyles.parse(nil), [])
    }

    func testMakeIsLikePCNewCustom() {
        let axes = CustomStyleAxes.classic
        let a = CustomStyles.make(name: "  Мой  ", fallbackName: "Мой стиль 1", axes: axes, existing: [], random: { 0.5 })
        XCTAssertEqual(a.name, "Мой")
        XCTAssertEqual(a.id.count, 6)
        XCTAssertEqual(a.id, "i00000") // 0.5 · 36⁶ = 18 · 36⁵
        // пустое имя — запасное, длинное — 40 знаков
        XCTAssertEqual(CustomStyles.make(name: " ", fallbackName: "Мой стиль 2", axes: axes, existing: [a]).name, "Мой стиль 2")
        XCTAssertEqual(CustomStyles.make(name: String(repeating: "я", count: 60), fallbackName: "x", axes: axes, existing: []).name.count, 40)
        // id не повторяется: первый бросок совпал — берётся следующий
        var rolls = [0.5, 0.5, 0.25].makeIterator()
        let b = CustomStyles.make(name: "Другой", fallbackName: "x", axes: axes, existing: [a], random: { rolls.next() ?? 0 })
        XCTAssertNotEqual(a.id, b.id)
        // нулевой бросок — id добит нулями до шести знаков
        XCTAssertEqual(CustomStyles.make(name: "Z", fallbackName: "x", axes: axes, existing: [], random: { 0 }).id, "000000")
    }

    func testSaveApplyDelete() {
        let s = settings()
        // оси текущего стиля («Классика» по умолчанию) + правка поверхности вручную
        s.set(LookKey.surface, .string("tactile"))
        s.set("appearance.anim_like", .string("echo"))
        let saved = CustomStyles.save(name: "Свой", fallbackName: "Мой стиль 1", s)
        XCTAssertEqual(s.string(LookKey.style), saved.styleID)
        XCTAssertEqual(saved.axes.surface, "tactile")
        XCTAssertEqual(saved.axes.animLike, "echo")
        XCTAssertEqual(saved.axes.font, CustomStyleAxes.classic.font)
        XCTAssertEqual(CustomStyles.load(s), [saved])
        XCTAssertEqual(StylePickerSheet.selectedID(s, customs: [saved]), saved.styleID)

        // готовый стиль, потом обратно на свой — все оси встают как записаны
        for (k, v) in StylePreset.named("sonar")!.axes { s.set(k, v) }
        s.set(LookKey.style, .string("sonar"))
        XCTAssertEqual(StylePickerSheet.selectedID(s, customs: [saved]), "sonar")
        CustomStyles.apply(saved, s)
        XCTAssertEqual(s.string(LookKey.surface), "tactile")
        XCTAssertEqual(s.string("appearance.anim_like"), "echo")
        XCTAssertEqual(s.double("appearance.icon_stroke"), saved.axes.iconStroke)
        XCTAssertEqual(s.string(LookKey.style), saved.styleID)

        // удалить выбранный — стиль «Свой» без сохранения, как на ПК
        CustomStyles.delete(saved.styleID, s)
        XCTAssertEqual(CustomStyles.load(s), [])
        XCTAssertEqual(s.string(LookKey.style), "custom")
        XCTAssertEqual(s.string(CustomStyles.key), "[]")
    }

    func testSyncAdapterConvertsArrayAndString() {
        let s = settings()
        let adapter = SettingsSyncAdapter(settings: s)
        let journal = SyncJournal()
        let pc = (try? JSONValue(data: Data(pcJSON.utf8))) ?? .null
        // с ПК приходит массив — на телефоне лежит строкой
        XCTAssertTrue(adapter.apply(SyncChange(type: "setting", key: CustomStyles.key, value: pc, rev: 1), journal: journal))
        XCTAssertEqual(CustomStyles.load(s).map(\.id), ["k3j9x2", "0a0a0a"])
        guard case .string? = s.value(CustomStyles.key) else { return XCTFail("ожидалась строка") }
        // и уходит обратно массивом
        let out = adapter.snapshot(journal: journal)[SyncKey("setting", CustomStyles.key)]
        XCTAssertEqual(out?.array?.count, 2)
        XCTAssertEqual(CustomStyles.parse(out), CustomStyles.load(s))
        // пустой массив с ПК — пустой список
        XCTAssertTrue(adapter.apply(SyncChange(type: "setting", key: CustomStyles.key, value: .array([]), rev: 2), journal: journal))
        XCTAssertEqual(CustomStyles.load(s), [])
    }

    /// Память «Новинок» (`notify.releases_seen` / `_toasted`) едет тем же путём: массив строк с ПК ⇄ JSON-строка на телефоне.
    func testReleasesMemoryConvertsArrayAndString() {
        let s = settings()
        let adapter = SettingsSyncAdapter(settings: s)
        let journal = SyncJournal()
        let marks: [JSONValue] = [.string("album:ym:album:100"), .string("ym:1"), .string("day:тихий:2026-12-02")]
        for key in [ReleaseMemory.seenKey, ReleaseMemory.toastedKey] {
            XCTAssertTrue(SyncPolicy.settingSyncs(key), "общая память с ПК")
            XCTAssertTrue(adapter.apply(SyncChange(type: "setting", key: key, value: .array(marks), rev: 1), journal: journal))
            guard case let .string(raw)? = s.value(key) else { return XCTFail("ожидалась строка") }
            XCTAssertEqual(ReleaseMemory.decode(raw), ["album:ym:album:100", "ym:1", "day:тихий:2026-12-02"])
            // обратно уходит тот же массив
            XCTAssertEqual(adapter.snapshot(journal: journal)[SyncKey("setting", key)], .array(marks))
        }
        // мусор в массиве отбрасывается, повторы тоже; больше 300 — выпадают самые старые, как на ПК
        let noisy: [JSONValue] = [.string("a"), .int(5), .string("a"), .null, .string("b")]
        XCTAssertEqual(ReleaseMemory.parse(.array(noisy)), ["a", "b"])
        let many = (0 ..< 305).map { JSONValue.string("r\($0)") }
        let kept = ReleaseMemory.parse(.array(many))
        XCTAssertEqual(kept.count, ReleaseMemory.limit)
        XCTAssertEqual(kept.first, "r5")
        XCTAssertEqual(ReleaseMemory.decode("не json"), [])
    }

    /// Пришедшая память «Новинок» объединяется с локальной, а не затирает её: пришедшие, затем локальные без повторов.
    func testReleasesMemoryMergesWithLocal() {
        XCTAssertEqual(ReleaseMemory.merge(incoming: ["c", "a"], local: ["a", "b"]), ["c", "a", "b"])
        XCTAssertEqual(ReleaseMemory.merge(incoming: [], local: ["a", "b"]), ["a", "b"])
        XCTAssertEqual(ReleaseMemory.merge(incoming: ["a"], local: []), ["a"])
        // лимит 300: выпадают самые ранние
        let incoming = (0 ..< 200).map { "i\($0)" }
        let local = (0 ..< 200).map { "l\($0)" }
        let merged = ReleaseMemory.merge(incoming: incoming, local: local)
        XCTAssertEqual(merged.count, ReleaseMemory.limit)
        XCTAssertEqual(merged.last, "l199")
        XCTAssertEqual(merged.first, "i100")

        // через адаптер: локально [a, b], с ПК пришло [c, a] → [c, a, b]
        let s = settings()
        let adapter = SettingsSyncAdapter(settings: s)
        let journal = SyncJournal()
        for key in [ReleaseMemory.seenKey, ReleaseMemory.toastedKey] {
            s.set(key, .string(ReleaseMemory.encode(["a", "b"])))
            let change = SyncChange(type: "setting", key: key, value: .array([.string("c"), .string("a")]), rev: 1)
            XCTAssertTrue(adapter.apply(change, journal: journal))
            guard case let .string(raw)? = s.value(key) else { return XCTFail("ожидалась строка") }
            XCTAssertEqual(ReleaseMemory.decode(raw), ["c", "a", "b"])
        }
    }
}
