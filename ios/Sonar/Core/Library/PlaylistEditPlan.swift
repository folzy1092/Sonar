/// Apply only edits to rows present when the editor opened. Indexes point into the latest rows,
/// so their metadata and any newly arrived tracks survive. This planner does not touch storage.
struct PlaylistEditPlan {
    let indexes: [Int]
    let removedRefs: Set<String>
    let removedCount: Int

    // Legacy lists can contain multiple occurrences of one ref. Never collapse them on Done.
    private struct Slot: Hashable { let ref: String; let ordinal: Int }
    private static func slots(_ refs: [String]) -> [Slot] {
        var counts: [String: Int] = [:]
        return refs.map { ref in
            let ordinal = counts[ref, default: 0]
            counts[ref] = ordinal + 1
            return Slot(ref: ref, ordinal: ordinal)
        }
    }

    static func merge(base: [String], draft: [String], current: [String]) -> PlaylistEditPlan? {
        guard draft != base else { return nil }
        let original = slots(base), edited = slots(draft), live = slots(current)
        let originalSet = Set(original), editedSet = Set(edited), liveSet = Set(live)
        let deleted = originalSet.subtracting(editedSet)
        let surviving = originalSet.intersection(editedSet).intersection(liveSet)
        let wanted = edited.filter(surviving.contains)
        // A deletion on this device must not undo an independent reorder on the other one.
        let reordered = original.filter(surviving.contains) != wanted
        let liveIndex = Dictionary(uniqueKeysWithValues: live.enumerated().map { ($0.element, $0.offset) })
        var next = wanted.makeIterator()
        let indexes = live.enumerated().compactMap { i, key -> Int? in
            if deleted.contains(key) { return nil }
            // A deliberate local reorder wins only in the surviving original tracks’ slots.
            if reordered, surviving.contains(key), let slot = next.next() { return liveIndex[slot] }
            return i
        }
        guard !indexes.elementsEqual(current.indices) else { return nil }
        return PlaylistEditPlan(indexes: indexes,
                                removedRefs: Set(current).subtracting(indexes.map { current[$0] }),
                                removedCount: current.count - indexes.count)
    }
}
