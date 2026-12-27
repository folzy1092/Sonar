"""F03–F06, F08, G01–G08. Снимки сета, стыки, ручные точки и порядок. Настоящие Swift-планировщики без приложения и сети."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
src = ios / 'Sonar'
blend = src / 'Core/Blend'


def block(text, start):
    first = text.index(start)
    offset = text.index('{', first) + 1
    depth = 1
    while depth:
        depth += (text[offset] == '{') - (text[offset] == '}')
        offset += 1
    return text[first:offset]


with tempfile.TemporaryDirectory(prefix='sonar-set-versions-') as temp:
    root = Path(temp)
    files = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SetVersionsHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for name in ('SetBuilder SetOffline SetSlots SetBuilderTime SetDraft SetVersion SetTransition BlendPreview BlendRecipe BlendAnalysis BlendCamelot '
                 'BlendCurves+Kinds BlendCurves BlendDeckAutomation BlendFixedTempo BlendLoudness BlendPlanner+Score '
                 'BlendPlanner BlendTempo BlendTimeline BlendTailAnalysis BlendFFT BlendFeatures BlendGroove '
                 'BlendPulse BlendKey BlendSections BlendSettings').split():
        shutil.copy(blend / f'{name}.swift', files)
    shutil.copy(src / 'Core/Models/JSONValue.swift', files)
    shutil.copy(blend / 'BlendPartyOrder.swift', files)
    shutil.copy(src / 'Playback/Queue.swift', files)
    engine = (src / 'Playback/PlaybackEngine.swift').read_text()
    editor = (ios / 'scripts/test-blend-preview.swift').read_text()
    (tests / 'EditorPlayerTests.swift').write_text(editor.replace(
        '// PREVIEW_LEASE', block(engine, 'func previewLease(')))
    actions = '\n'.join(block(engine, name) for name in (
        'var protectingPartyNext:', 'var holdsNextForEdit:', 'func setPartyNext(', 'func removeUpcoming(', 'func moveUpcoming('))
    host = (ios / 'scripts/test-set-party.swift').read_text()
    store = (src / 'Playback/BlendPartyStore.swift').read_text()
    (tests / 'PartyHostTests.swift').write_text(host.replace('// ENGINE_ACTIONS', actions) + '\n' + store)
    view = (src / 'Features/Player/FullPlayerView.swift').read_text()
    decisions = (ios / 'scripts/test-set-presentation.swift').read_text()
    (tests / 'PresentationHostTests.swift').write_text(decisions.replace(
        '// ENGINE_DECISIONS', block(engine, 'var finishedSet:') + '\n' + block(engine, 'func shownSetTransitions(')
    ).replace('// VIEW_DECISIONS', block(view, 'private var pendingSet:')) + '\n' +
        (src / 'App/SwipeIntent.swift').read_text())
    model = (src / 'Core/Models/Track.swift').read_text().split('struct Album:')[0]
    (files / 'Track.swift').write_text(model.replace('    var service: Service? { Service(ref: ref) }', ''))
    store = (src / 'Core/Storage/DownloadStore.swift').read_text()
    controller = (blend / 'BlendController.swift').read_text()
    constants = [line for line in controller.splitlines() if 'static let minLeadSec =' in line or 'static let minTrackMs =' in line]
    extras = (src / 'Playback/PlayerExtras.swift').read_text()
    (files / 'Support.swift').write_text('import Foundation\n' + block(store, 'struct AudioFileStamp:') +
        '\nenum Fades {\n' + block(extras, 'static func overlapSpan(') + '\n}\nenum BlendController {\n' +
        '\n'.join(constants) + '\n' + block(controller, 'nonisolated static func ahead(') + '\n}\n')
    back = (src / 'Playback/BlendRateReturn.swift').read_text()
    limits = [line for line in back.splitlines() if 'static let delaySec =' in line or 'static let epsRel =' in line]
    (files / 'RateReturn.swift').write_text('enum BlendRateReturn {\n' + '\n'.join(limits) + '\n' +
        block(back, 'nonisolated static func same(') + '\n' + block(back, 'nonisolated static func returnDelay(') + '\n}\n')
    analysis = (src / 'Playback/BlendAnalysisStore.swift').read_text()
    (files / 'Files.swift').write_text('import Foundation\n' + block(analysis, 'enum BlendAnalysisFiles {') +
        '\nenum StoredAudio {\n' + block(store, 'static func partial(') + '\n}\nenum DownloadStore {\n' +
        block(store, 'struct Entry:') + '\n' + block(store, 'struct FileSnapshot:') + '\n}\n')
    clip = (src / 'Playback/TransitionClip.swift').read_text().split('    func render(')[0]
    (files / 'TransitionClip.swift').write_text(clip + '}\n')
    support = (ios / 'SonarTests/TestSupport.swift').read_text()
    (tests / 'TestSupport.swift').write_text('import Foundation\n@testable import Sonar\n' +
        block(support, 'func makeTrack(') + '\n' + block(support, 'func tempDirectory('))
    for name in ('BlendCurvesTests', 'SetOfflineTests', 'BlendPartyTests', 'BlendFixtures', 'SetBuilderTimeTests', 'SetSlotsTests', 'SetEnergyTests', 'SetVersionTests', 'SetTransitionTests', 'BlendPreviewTests'):
        shutil.copy(ios / 'SonarTests' / f'{name}.swift', tests)
    recipes = Path('shared/studio/recipes.json')
    (root / recipes).parent.mkdir(parents=True, exist_ok=True)
    shutil.copy(ios.parent / recipes, root / recipes)
    for name in ('time', 'energy'):
        ref = Path(f'windows/src/player/blend/set-builder-{name}.fixture.json')
        (root / ref).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(ios.parent / ref, root / ref)
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '1'], cwd=root, check=True)
