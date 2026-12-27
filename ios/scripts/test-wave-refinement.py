#!/usr/bin/env python3
"""K04/K05, MIX-03. Ранжирование, причины, ограничения и отмена. Только искусственная библиотека."""
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
playback = ios / 'Sonar/Playback'
core = ios / 'Sonar/Core'
tests = ios / 'SonarTests'


def build(root):
    # Настоящие история и очередь. Никаких внешних клиентов.
    runpy.run_path(str(ios / 'scripts/test-import-versions.py'))['build'](root)
    src, suite = root / 'Sources/Sonar', root / 'Tests/SonarTests'
    for name in ['WaveStyle', 'WaveRefinement', 'WaveDiscovery', 'WavePickRevision', 'WaveRepeats', 'MyWave']:
        shutil.copyfile(playback / f'{name}.swift', src / f'{name}.swift')
    shutil.copyfile(core / 'Library/TrackMoods.swift', src / 'TrackMoods.swift')
    artist = (core / 'Library/ArtistPrefs.swift').read_text()
    (src / 'ArtistPrefs.swift').write_text(artist.split('@MainActor\nextension SettingsStore')[0])
    source = (core / 'Providers/MusicSource.swift').read_text()
    source = source[:source.index('protocol MusicProvider:')] + source[source.index('func concurrentMap<'):]
    (src / 'MusicSource.swift').write_text(source)
    reasons = (playback / 'PlayerExtras.swift').read_text()
    (src / 'WaveReason.swift').write_text('import Foundation\n' + reasons[reasons.index('enum WaveReason {'):])
    options = (ios / 'Sonar/Features/Home/WaveOptionsRows.swift').read_text()
    (src / 'MixOptions.swift').write_text(options[options.index('enum MixOptions {'):options.index('    @MainActor static func resetFilters')] + '}\n')
    settings = (core / 'Settings/SettingsStore.swift').read_text()
    mode = next(row for row in settings.splitlines() if row.strip().startswith('"wave.mode":'))
    (src / 'WaveHost.swift').write_text("""
import Foundation
@MainActor final class LibraryStore {
    init(file: URL) {}
    var liked: [Track] = []
    var moods: [String:[String]] = [:]
    var disliked: Set<String> = []
    func toggleLike(_ track: Track) { liked.append(track) }
    func toggleDislike(_ track: Track) { disliked.insert(track.ref) }
}
@MainActor extension SettingsStore {
    static let defaults: [String:JSONValue] = [""" + mode + """
    ]
    var waveOptionsRevision: UInt64 { 0 }
    var artistPrefs: [String: ArtistPref] { [:] }
    func string(_ key: String) -> String { "" }
}
struct MusicCore { static let releaseArtistLimit = 12 }
struct AccountStore {
    static let shared = Self()
    struct User { let id: String }
    let user: User? = nil
}
struct FirstArtistsStore {
    static let shared = Self()
    var selectedKey = ""
    var selected: [ArtistRef] = []
    struct Sample { let track: Track }
    func samples(for artists: [ArtistRef], disliked: Set<String>) async -> [Sample] { [] }
}
struct LyricsStore {
    static let shared = Self()
    func waveOriginals(_ refs: Set<String>) async -> [String:[String]] { [:] }
}
struct WaveEventLog {
    static let shared = Self()
    func served(sessionId: String, mode: String, items: [(track:Track,source:String,seedRef:String?)]) {}
    func finish(sessionId: String, ref: String, reward: Double, listenedMs: Int) {}
}
struct DailySummary {
    struct TrackInput {
        let mode:String,ref:String,listenedMs:Int,durationMs:Int,skipped:Bool,bpm:Double?,key:Int?,genre:String?
    }
}
struct BlendAnalysisHub {
    static let shared = Self()
    struct Analysis { let bpm:Double, key:Int }
    func peek(_ ref: String) -> Analysis? { nil }
}
struct TelemetryLive {
    func mixEnded(_ input: DailySummary.TrackInput) {}
    func mixServed(mode: String, n: Int) {}
}
""")
    for name in ['WaveTests','WaveRepeatsTests','WaveDiscoveryTests','WavePickRevisionTests','WaveStyleTests','WaveRefinementTests','TestSupport']:
        shutil.copyfile(tests / f'{name}.swift', suite / f'{name}.swift')
    for fixture in (ios.parent / 'docs/fixtures').glob('wave-*.tsv'):
        shutil.copyfile(fixture, root / 'docs/fixtures' / fixture.name)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='sonar-wave-') as tmp:
        build(Path(tmp))
        subprocess.run(['swift', 'test', '--package-path', tmp, '--jobs', '1', '--filter', 'Wave'], timeout=360, check=True)
