import XCTest
@testable import Sonar

/// «Найти дубли» на телефоне: удаление копии по месту, «Отменить» на те же места, отметки листа (`DupePick`).
@MainActor
final class DupePickTests: XCTestCase {
    private func store() -> PlaylistStore {
        guestPlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
    }

    /// Плейлист с повторами одного ref — такой приходит синком с ПК (`create` повторы не пускает).
    private func seeded(_ store: PlaylistStore, _ tracks: [Track]) -> String {
        let playlist = SonarPlaylist(id: "pl_test", name: "Тест", tracks: tracks, hidden: false, sourceRef: nil,
                                     createdAt: 1, updatedAt: 1)
        store.applySynced(upsert: [playlist])
        return playlist.id
    }

    private func refs(_ store: PlaylistStore, _ id: String) -> [String] {
        store.playlist(id)?.tracks.map(\.ref) ?? []
    }

    private var list: [Track] {
        [makeTrack("sc:1", "Artist", title: "Alpha"), makeTrack("sc:2", "Other", title: "Beta"),
         makeTrack("sc:1", "Artist", title: "Alpha"), makeTrack("sc:3", "Third", title: "Gamma"),
         makeTrack("sc:1", "Artist", title: "Alpha")]
    }

    func testRemovingBySpotKeepsOtherCopies() {
        let s = store()
        let id = seeded(s, list)
        let removed = s.removeAt([PlaylistSpot(index: 2, track: list[2])], from: id)
        XCTAssertEqual(removed.map(\.index), [2])
        XCTAssertEqual(refs(s, id), ["sc:1", "sc:2", "sc:3", "sc:1"], "первая и последняя копии остались")
    }

    func testRestoreReturnsToSamePlaces() {
        let s = store()
        let id = seeded(s, list)
        let spots = [PlaylistSpot(index: 4, track: list[4]), PlaylistSpot(index: 0, track: list[0]), PlaylistSpot(index: 2, track: list[2])]
        let removed = s.removeAt(spots, from: id)
        XCTAssertEqual(removed.map(\.index), [0, 2, 4], "убранное — по возрастанию места")
        XCTAssertEqual(refs(s, id), ["sc:2", "sc:3"])
        XCTAssertEqual(s.restore(removed, to: id), 3)
        XCTAssertEqual(s.playlist(id)?.tracks, list, "порядок и состав как были")
    }

    func testStaleSpotsAreSkipped() {
        let s = store()
        let id = seeded(s, list)
        let wrong = PlaylistSpot(index: 1, track: makeTrack("sc:9", "Nobody"))
        let out = PlaylistSpot(index: 40, track: list[0])
        XCTAssertEqual(s.removeAt([wrong, out], from: id), [], "на месте другой трек или места нет — ничего не убрано")
        XCTAssertEqual(s.playlist(id)?.tracks, list)
        let twice = PlaylistSpot(index: 3, track: list[3])
        XCTAssertEqual(s.removeAt([twice, twice], from: id).count, 1, "одно место дважды — один раз")
    }

    func testRestoreIntoShorterListClampsToEnd() {
        let rebuilt = PlaylistMath.restoring([PlaylistSpot(index: 9, track: list[0])], into: [list[1]])
        XCTAssertEqual(rebuilt.map(\.ref), ["sc:2", "sc:1"])
    }

    func testGroupsGetPositionsOfEachCopy() {
        let groups = DupePick.groups(list)
        XCTAssertEqual(groups.count, 1)
        XCTAssertEqual(groups.first?.items.map(\.index), [0, 2, 4], "одинаковый ref — места по порядку списка")
        XCTAssertEqual(DupePick.initialMarks(groups), [2, 4], "отмечены все копии кроме первой")
        XCTAssertEqual(DupePick.extraCount(groups), 2)
    }

    func testLikedKeepsLowerCopyBecauseItWasAddedEarlier() {
        let tracks = [makeTrack("sc:2", "Beta Artist", title: "Beta"), makeTrack("sc:1", "Alpha Artist", title: "Alpha"),
                      makeTrack("sc:2", "Beta Artist", title: "Beta")]
        let groups = DupePick.groups(tracks, newestFirst: true)
        XCTAssertEqual(groups.count, 1)
        XCTAssertEqual(groups.first?.items.map(\.index), [2, 0], "Любимые идут новыми сверху: оставлена нижняя копия")
        XCTAssertEqual(DupePick.initialMarks(groups), [0], "к удалению отмечена верхняя копия")
        XCTAssertEqual(DupePick.keeperReason(groups[0]), .earlier, "подпись «Добавлен раньше» верна")
        let playlist = DupePick.groups(tracks, newestFirst: false)
        XCTAssertEqual(DupePick.initialMarks(playlist), [2], "плейлист: оставлена верхняя копия")
    }

    func testSpotsOfMarksAreSortedAndOnlyMarked() {
        let groups = DupePick.groups(list)
        let spots = DupePick.spots(groups, [4, 2, 99])
        XCTAssertEqual(spots.map(\.index), [2, 4])
    }

    func testLastKeptTrackCannotBeMarked() {
        let groups = DupePick.groups(list)
        guard let group = groups.first else { return XCTFail("нет группы") }
        var marks = DupePick.initialMarks(groups)
        XCTAssertEqual(DupePick.toggled(marks, in: group, at: 0), marks, "единственную оставленную отметить нельзя")
        marks = DupePick.toggled(marks, in: group, at: 2)
        XCTAssertEqual(marks, [4], "отметку можно снять")
        XCTAssertEqual(DupePick.kept(in: group, marks), 2)
        marks = DupePick.keepingOnly(marks, in: group, at: 4)
        XCTAssertEqual(marks, [0, 2])
        XCTAssertEqual(DupePick.toggled(marks, in: group, at: 7), marks, "чужого места в группе нет")
    }

    // MARK: - Любимые

    /// Любимые с повторами одного ref — такие приходят синком (`toggleLike` повторов не делает).
    private func likedStore(_ tracks: [Track], dates: [String: Int] = [:]) -> LibraryStore {
        let library = LibraryStore(file: tempDirectory().appendingPathComponent("library.json"))
        library.applySynced(liked: tracks, likedAt: dates)
        return library
    }

    func testLikedRemoveAtKeepsOtherCopiesAndRestoreReturnsToSamePlaces() {
        let library = likedStore(list)
        let spots = [PlaylistSpot(index: 4, track: list[4]), PlaylistSpot(index: 2, track: list[2])]
        let removed = library.removeLikedAt(spots)
        XCTAssertEqual(removed.map(\.index), [2, 4], "убранное — по возрастанию места")
        XCTAssertEqual(library.liked.map(\.ref), ["sc:1", "sc:2", "sc:3"])
        XCTAssertTrue(library.isLiked(list[0]), "первая копия осталась — трек всё ещё в Любимых")
        XCTAssertEqual(library.restoreLiked(removed), 2)
        XCTAssertEqual(library.liked, list, "порядок и состав как были")
    }

    func testLikedStaleSpotsAreSkipped() {
        let library = likedStore(list)
        let wrong = PlaylistSpot(index: 1, track: makeTrack("sc:9", "Nobody"))
        XCTAssertEqual(library.removeLikedAt([wrong, PlaylistSpot(index: 40, track: list[0])]), [])
        XCTAssertEqual(library.liked, list)
    }

    func testLikedUndoKeepsDateOfFullyRemovedTrack() {
        let tracks = [makeTrack("sc:1", "A", title: "One"), makeTrack("ym:1", "A", title: "One")]
        let library = likedStore(tracks, dates: ["sc:1": 100, "ym:1": 200])
        let removed = library.removeLikedAt([PlaylistSpot(index: 1, track: tracks[1])])
        XCTAssertFalse(library.isLiked(tracks[1]))
        XCTAssertNil(library.likedAt["ym:1"], "трек ушёл — даты у него нет")
        XCTAssertEqual(library.likedAt["sc:1"], 100, "остальные даты на месте")
        XCTAssertEqual(library.restoreLiked(removed), 1)
        XCTAssertEqual(library.liked.map(\.ref), ["sc:1", "ym:1"])
        XCTAssertEqual(library.likedAt["ym:1"], 200, "после «Отменить» — прежняя дата, не новая")
    }

    func testLikedRestoreDoesNotDuplicateReLikedTrack() {
        let tracks = [makeTrack("sc:1", "A", title: "One"), makeTrack("ym:1", "A", title: "One")]
        let library = likedStore(tracks)
        let removed = library.removeLikedAt([PlaylistSpot(index: 1, track: tracks[1])])
        library.toggleLike(tracks[1])
        XCTAssertEqual(library.restoreLiked(removed), 0, "трек уже снова в Любимых — второй копии не будет")
        XCTAssertEqual(library.liked.map(\.ref).sorted(), ["sc:1", "ym:1"])
    }

    func testEndToEndRemoveMarkedAndUndo() {
        let s = store()
        let id = seeded(s, list)
        let groups = DupePick.groups(s.playlist(id)?.tracks ?? [])
        let removed = s.removeAt(DupePick.spots(groups, DupePick.initialMarks(groups)), from: id)
        XCTAssertEqual(refs(s, id), ["sc:1", "sc:2", "sc:3"])
        s.restore(removed, to: id)
        XCTAssertEqual(s.playlist(id)?.tracks, list)
    }
}
