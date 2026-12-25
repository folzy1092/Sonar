#!/usr/bin/env python3
"""Compile actual Wave/Recent retention functions with host Swift; no AVFoundation proof."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
playback = root / 'ios/Sonar/Playback'
recent = (playback / 'RecentCache.swift').read_text()
wave = (playback / 'PlayerExtras.swift').read_text()
recent_plan = recent[recent.index('enum RecentCachePlan {'):recent.index('/// Короткая память последних треков', recent.index('enum RecentCachePlan {'))]
wave_plan = wave[wave.index('enum WaveCachePlan {'):wave.index('// MARK: - «Почему этот трек»')]
fixture = root / 'windows/src/lib/recent-cache.fixture.json'
compiler = shutil.which('swiftc')
if not compiler:
    raise SystemExit('swiftc required; no host test executed')
source = 'import Foundation\n' + recent_plan + '\n' + wave_plan + r'''
var checked = 0
@MainActor func require(_ condition: @autoclosure () -> Bool, _ message: String) {
    precondition(condition(), message)
    checked += 1
}
let fixture = try JSONSerialization.jsonObject(with: Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))) as! [String: Any]
let cases = fixture["cases"] as! [[String: Any]]
for c in cases {
    let files = (c["files"] as! [[String: Any]]).map { RecentCachePlan.File(ref: $0["ref"] as! String, bytes: ($0["bytes"] as! NSNumber).int64Value) }
    let plan = RecentCachePlan.plan(queue: c["queue"] as! [String], pos: c["pos"] as! Int,
        history: c["history"] as! [String], files: files, limit: (c["limit"] as! NSNumber).int64Value)
    require(plan.ring == c["ring"] as! [String], "legacy ring")
    require(plan.keep == c["keep"] as! [String], "legacy keep")
    require(plan.drop == c["drop"] as! [String], "legacy drop")
}
let files = ["a", "b", "c", "d", "e", "old"].map { RecentCachePlan.File(ref: $0, bytes: 10) }
let cached: Set<String> = ["a", "b", "c", "old"]
for enabled in [true, false] {
    let pinned = WaveCachePlan.plan(upcoming: ["c"], current: "b", cached: cached,
        downloaded: [], attempted: [], enabled: enabled, pinned: ["a", "b"])
    require(pinned.evict == (enabled ? ["old"] : ["c", "old"]), "owned tail must not be evicted")
    let released = WaveCachePlan.plan(upcoming: ["c"], current: "b", cached: cached,
        downloaded: [], attempted: [], enabled: enabled, pinned: ["b"])
    require(released.evict == (enabled ? ["a", "old"] : ["a", "c", "old"]), "exact release evicts old")
}
let p = RecentCachePlan.plan(queue: ["b", "c", "d", "e"], pos: 0, history: ["a", "b"], files: files, limit: 30, pinned: ["a", "b"])
require(p.keep == ["b", "c", "a"], "old tail counts towards cap")
require(p.drop == ["d", "e", "old"], "cap evicts unpinned first")
let r = RecentCachePlan.plan(queue: ["b", "c", "d", "e"], pos: 0, history: ["a", "b"], files: files, limit: 30, pinned: ["b"])
require(r.keep == ["b", "c", "d"] && r.drop.contains("a"), "release restores normal ring")
let c = RecentCachePlan.plan(queue: ["b", "c", "d"], pos: 0, history: [], files: files, limit: 10, pinned: ["a", "b"])
require(c.keep == ["b", "a"], "owned files only may exceed cap")
let q = ["a", "b", "a", "c", "d"]
let d = RecentCachePlan.plan(queue: q, pos: 2, history: ["a", "b", "a"], files: files, pinned: ["a", "d"])
require(Set(d.keep).count == d.keep.count, "same ref not counted twice")
require(d.keep.count <= 1 + RecentCachePlan.back + RecentCachePlan.ahead + 2, "bounded 2 extra slots")
let empty = RecentCachePlan.plan(queue: [], pos: 0, history: [], files: files, limit: 10, pinned: ["a", "b"])
require(empty.keep == ["a", "b"], "queue mutation cannot evict owned slots")
require(RecentCachePlan.plan(queue: [], pos: 0, history: [], files: files).keep.isEmpty, "all pins released, no leak")
print("\(checked) host Swift assertions; \(cases.count) original cross-platform fixture cases unchanged")
'''
with tempfile.TemporaryDirectory() as work:
    path = Path(work) / 'main.swift'
    path.write_text(source)
    binary = Path(work) / 'pin-tests'
    subprocess.run([compiler, '-swift-version', '6', '-module-cache-path', str(Path(work) / 'modules'), str(path), '-o', str(binary)], check=True)
    subprocess.run([str(binary), str(fixture)], check=True)
