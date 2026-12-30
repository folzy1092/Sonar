#!/usr/bin/env python3
"""Compile the actual pure Blend controller/curve policy and run deterministic quiet-window tests.
The OS-specific decoder/render/route acceptance remains in RenderOutputTests (Xcode required).
"""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
src = root / 'ios/Sonar'
blend = src / 'Core/Blend'
controller = (blend / 'BlendController.swift').read_text()
deck = (src / 'Playback/RenderDeck.swift').read_text()


def declaration(source, needle):
    start = source.index(needle)
    pos = source.index('{', start) + 1
    depth = 1
    while depth:
        depth += (source[pos] == '{') - (source[pos] == '}')
        pos += 1
    return source[start:pos]


# Source invariants supplement the compiled pure policy: actual native position path is separate.
assert 'ifStillQuiet: { [weak self, weak l, weak deck, weak a]' in controller
assert 'l.rollingPermitEpoch == permitEpoch' in controller and 'l.rollingPermitEpoch &+= 1' in controller
assert 'current.plan == plan, current.deckA === a' in controller and 'l.deckB === deck' in controller
assert 'l.seeks == seekNumber' in controller and 'self.host.now() - l.lastSeekAt < 3' in controller
assert deck.index('self.canCommitRollingCorrection(rollingPermit)') < deck.index('self.stream.cancelled.store')
assert 'self.rateRevision != requestedRateRevision' in deck
assert 'next?.cancelled.store(true' in deck
assert 'output?.engine.isRunning == true, let permit, permit()' in deck
assert 'rolling: Bool = false' in deck
print('9/9 rolling correction source fences')

with tempfile.TemporaryDirectory(prefix='sonar-rolling-policy-') as tmp:
    tmp = Path(tmp)
    # All controller/planner/curve helpers below are actual source, not a surrogate controller.
    # Only unrelated platform log and trace sinks are stubbed; telemetry/vocal types extracted verbatim.
    stats = declaration((src / 'Core/Telemetry/DailySummary.swift').read_text(), 'struct TransitionStat')
    vocal = declaration((blend / 'BlendVocalCues.swift').read_text(), 'struct BlendVocalSnapshot')
    (tmp / 'Support.swift').write_text('''import Foundation
@MainActor enum CrashLog { static func note(_ text: String) {} }
enum BlendTrace { static func newId() -> String { "synthetic-trace" } }
''' + stats + '\n' + vocal)
    # Linux Foundation does not re-export these CoreFoundation symbols, unlike Apple's SDK.
    (tmp / 'BlendSettings.swift').write_text('import CoreFoundation\n' + (blend / 'BlendSettings.swift').read_text())
    tests = root / 'ios/SonarTests'
    fixture = declaration((tests / 'BlendFixtures.swift').read_text(), 'enum BlendFixtures {')
    arrangement = declaration((tests / 'BlendPlannerTests.swift').read_text(), 'enum BlendArrangementChecks {')
    (tmp / 'Arrangement.swift').write_text('import Foundation\n' + fixture + '\n' + arrangement)
    # Те же стенды с ручными часами, что в XCTest. Ветка AVQueuePlayer проверяется отдельно.
    for test, checks, end in [('BlendRateReturnTests', 'BlendReturnChecks', 'final class BlendRateReturnTests'),
                              ('BlendControllerTests', 'BlendTailChecks', 'final class BlendControllerTests')]:
        source = (tests / (test+'.swift')).read_text()
        rig = source[source.index('private let step ='):source.index(end)].rsplit('@MainActor',1)[0]
        body = declaration(source, 'enum ' + checks + ' {')
        (tmp / (checks+'.swift')).write_text('import Foundation\n' + rig + '\n@MainActor\n' + body)
    back = (src/'Playback/BlendRateReturn.swift').read_text().split('final class PlayerRateDeck:',1)[0].rsplit('@MainActor',1)[0]
    (tmp/'Return.swift').write_text(back.replace('import AVFoundation',''))
    rate = declaration(deck, 'static func settledRollingRate(')
    (tmp / 'Runner.swift').write_text('''import Foundation
struct RatePolicy { ''' + rate + ''' }
@main struct Runner {
  @MainActor static func main() throws {
    var count = 0
    func check(_ result: Bool, _ name: String) { precondition(result, name); count += 1; print("PASS", name) }
    var c = BlendCurves(a: [:], b: [.gain: [
      .init(bar: 0, v: 0, shape: .lin), .init(bar: 2, v: 0.05, shape: .lin),
      .init(bar: 3, v: 0.3, shape: .lin), .init(bar: 4, v: 0.05, shape: .lin),
      .init(bar: 8, v: 1, shape: .lin)
    ]], promoteBar: 8, endBar: 8, echoDelaySec: 0, rest: BlendMix.restValues(nyquist: 24000))
    func allowed(_ a: Double, _ b: Double, _ d: Double) -> Bool {
      BlendController.rollingCorrectionQuiet(curves: c, aBar: a, bBar: b, destinationBar: d,
                                          aMsPerBar: 2000, bMsPerBar: 2000)
    }
    check(allowed(1,1,1), "early quiet correction admitted")
    check(!allowed(3,1,1), "delayed completion has become audible")
    check(!allowed(1,3,1), "actual source audible despite quiet planned bar")
    check(!allowed(1,1,3), "destination audible")
    check(!allowed(7.8,1,1), "promotion margin")
    check(!allowed(.nan,1,1), "unknown clock rejected")
    c.b[.gain] = [.init(bar: 0, v: 0, shape: .lin), .init(bar: 1, v: 0.25, shape: .lin),
                 .init(bar: 1.1, v: 0, shape: .lin), .init(bar: 2, v: 0, shape: .lin)]
    check(!allowed(1,1,1), "inside-window knot peak")
    c.b[.gain] = [.init(bar: 0.6, v: 0.08, shape: .lin), .init(bar: 1.4, v: 0.08, shape: .eq)]
    check(!allowed(1,1,1), "equal-power hidden interior peak")
    check(RatePolicy.settledRollingRate(actual: 0.935,target: 0.935), "settled fractional rate accepted")
    check(!RatePolicy.settledRollingRate(actual: 0.9675,target: 1), "in-flight return not reset")
    check(!RatePolicy.settledRollingRate(actual: .nan,target: 1), "unknown rate rejected")
    for (title, ok) in BlendArrangementChecks.run() { check(ok, title) }
    for (title, ok) in try BlendTailChecks.run() { check(ok, title) }
    let returns = try BlendReturnChecks.run()
    for (title, ok) in returns { precondition(ok, title) }
    count += returns.count
    print("PASS 120 transitions, 20 A→B→C cycles in both modes")
    print("\\(count) actual Swift policy and arrangement checks passed; native renderer tests not run here")
  }
}
''')
    names = ('BlendAnalysis BlendCamelot BlendController BlendCurves+Kinds BlendCurves BlendDeckAutomation '
             'BlendFixedTempo BlendLoudness BlendPlanner+Score BlendPlanner BlendTempo BlendTimeline '
             'BlendTailAnalysis BlendFFT BlendFeatures BlendGroove BlendPulse BlendKey BlendSections').split()
    subprocess.run(['swiftc','-swift-version','6','-module-cache-path',str(tmp/'modules'),
                    *map(str, (blend/(n+'.swift') for n in names)),
                    str(tmp/'Support.swift'), str(tmp/'BlendSettings.swift'), str(tmp/'Arrangement.swift'), str(tmp/'Runner.swift'),
                    str(tmp/'Return.swift'), str(tmp/'BlendReturnChecks.swift'), str(tmp/'BlendTailChecks.swift'),
                    '-o',str(tmp/'check')], check=True)
    subprocess.run([str(tmp/'check')], check=True)
