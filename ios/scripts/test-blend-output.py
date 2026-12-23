#!/usr/bin/env python3
"""Run real iOS PCM recording, snapshot, admission and BlendPlayerDeck.outputConfirmed on a deterministic clock.
Usage: python3 ios/scripts/test-blend-output.py [checkout]. Requires swiftc; uses a contended NSLock
instead of Apple's OSAllocatedUnfairLock. Native BlendDeckDSPTests also drive TapContext/AudioBufferList.
"""
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
src = root / 'ios/Sonar'

def declaration(file, needle):
    source = (src / file).read_text()
    start = source.index(needle)
    depth = 1
    end = source.index('{', start) + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]

d = 'Playback/BlendDeckDSP.swift'
gate = declaration('Core/Blend/BlendController.swift', 'struct BlendRenderGate')
observation = declaration(d, 'struct BlendPCMObservation')
latest = declaration(d, 'var latestPCMBlock:')
snapshot = declaration(d, 'var pcmObservation:')
record = declaration(d, 'func noteBlock(')
bad = declaration(d, 'func noteInvalidBlock()')
mark = declaration(d, 'func markRateRequest()')
admit = declaration('Playback/BlendPlayerDeck.swift', 'func outputConfirmed()')
# Exercise precisely the same snapshot reset as the production lifecycle callbacks.
resets = [x.strip() for x in (src/d).read_text().splitlines() if '$0.observation = BlendPCMObservation(' in x]
assert len(resets) == 2 and resets[0] == resets[1], 'review prepare/unprepare parity'
atomic = next((x.strip() for x in (src/d).read_text().splitlines() if 'let invalidPCMThrough =' in x), '')
program = '''
import Foundation
import Synchronization
enum BlendClock {
    static let tick = Atomic<UInt64>(1000)
    static func now() -> Double { 1 }
    static func seconds(ticks: UInt64) -> Double { Double(ticks)/1000 }
}
func mach_absolute_time() -> UInt64 { BlendClock.tick.load(ordering: .relaxed) }
enum State { case readyToPlay, playing, paused }
final class Item { var status = State.readyToPlay }
final class Player { var currentItem: Item?; var timeControlStatus = State.playing }
''' + gate + '\n' + observation + '''
final class MonitorBox: @unchecked Sendable {
    struct Entry {
        var prepares=0, unprepares=0, next=0, count=0, speed=1.0, observation=BlendPCMObservation()
    }
    let lock=NSLock(); var entry=Entry()
    func withLock<T>(_ body:(inout Entry)->T)->T { lock.lock(); defer {lock.unlock()}; return body(&entry) }
    func withLockIfAvailable<T>(_ body:(inout Entry)->T)->T? {
        guard lock.try() else { return nil }; defer {lock.unlock()}; return body(&entry)
    }
}
final class BlendDeckDSP {
    typealias Monitor = MonitorBox.Entry
    let monitor=MonitorBox()
    var lastBlockTicks:UInt64=0, speedSeen=1.0, lastBlockSec=0.0, sampleRate=44100.0
    let ticksDenom:UInt64=1, ticksNumer:UInt64=1, dipGain:Float=1
    struct Automation { let isIdle=true }; let automation=Automation()
    static let gapSlackSec = 0.06, gapCapacity = 8
    var gapEnds = [UInt64](repeating: 0, count: 8), gapMillis = [Float](repeating: 0, count: 8)
''' + atomic + '\n' + snapshot + '\n' + latest + '\n' + record + '\n' + bad + '\n' + mark + '''
    func resetObservation() { monitor.withLock {
        let boundary = mach_absolute_time()
''' + resets[0] + '''
    }}
}
final class Deck {
    var hls=false, renderGate=BlendRenderGate()
    let player=Player(), item=Item(), dsp=BlendDeckDSP()
    init(){player.currentItem=item}
''' + admit + '''
}
let deck=Deck(), monitor=deck.dsp.monitor
var failed=0
@MainActor func check(_ name:String,_ ok:Bool){ print(ok ? "PASS":"FAIL", name); if !ok { failed+=1 } }
@MainActor func valid(_ tick:UInt64){deck.dsp.noteBlock(frames:128, at:tick, inputSignal:false, outputSignal:false)}
valid(820)
check("preroll baseline is not playback", !deck.outputConfirmed())
valid(890)
check("fresh quiet intro is eligible", deck.outputConfirmed())
deck.dsp.noteBlock(frames:128, at:891, mediaStartMs:1234.5)
check("source timestamp belongs to exact latest block",deck.dsp.pcmObservation.mediaStartMs==1234.5)
valid(892)
check("an unknown source timestamp never inherits the previous block's media time",deck.dsp.pcmObservation.mediaStartMs==nil)
let locked=DispatchSemaphore(value:0), resume=DispatchSemaphore(value:0), cleared=DispatchSemaphore(value:0)
DispatchQueue.global().async { monitor.lock.lock(); locked.signal(); resume.wait(); monitor.lock.unlock(); cleared.signal() }
locked.wait()
BlendClock.tick.store(900, ordering:.relaxed)
deck.dsp.noteInvalidBlock()  // a blocking implementation would deadlock here; timeout below
resume.signal(); cleared.wait()
check("contended invalid callback remains visible to diagnostics", deck.dsp.pcmObservation.lastBad==900)
check("contended invalid callback revokes last good PCM before handoff", !deck.outputConfirmed())
deck.dsp.noteInvalidBlock()
check("uncontended invalid also revokes admission", !deck.outputConfirmed())
valid(900)
check("equal clock stamps do not authorize promotion", !deck.outputConfirmed())
valid(930); _ = deck.outputConfirmed(); valid(950)
check("later quiet buffers restore eligibility", deck.outputConfirmed())
BlendClock.tick.store(960, ordering:.relaxed)
deck.dsp.resetObservation()
check("a graph reset discards pre-reset good AND bad evidence", deck.dsp.latestPCMBlock==0 && deck.dsp.pcmObservation.lastBad==0)
valid(955)
check("a delayed pre-prepare block cannot become fresh in the new graph", deck.dsp.latestPCMBlock==0)
valid(970); _ = deck.outputConfirmed(); valid(980)
check("post-prepare quiet input qualifies again", deck.outputConfirmed())
valid(1000)
BlendClock.tick.store(1010, ordering:.relaxed)
deck.dsp.markRateRequest()
valid(1030); valid(1070)
let pair=deck.dsp.pcmObservation
check("adjacent callbacks around request, not poll or acoustic time",pair.rateBefore==1000 && pair.rateAfter==1030
    && abs(pair.rateBlockBudget-128.0/44100.0)<1e-8 && pair.rateCallbackNote?.contains("tapSpanMs=30.0")==true)
BlendClock.tick.store(1080, ordering:.relaxed); deck.dsp.markRateRequest()
BlendClock.tick.store(1082, ordering:.relaxed); deck.dsp.noteInvalidBlock(); valid(1100); valid(1120)
check("invalid callback crossing the fence is not counted",deck.dsp.pcmObservation.rateCallbackNote==nil)
BlendClock.tick.store(1130, ordering:.relaxed); deck.dsp.markRateRequest()
monitor.lock.lock(); valid(1140); monitor.lock.unlock(); valid(1160)
check("missed sampling never substitutes a later pair",deck.dsp.pcmObservation.rateCallbackNote==nil)
BlendClock.tick.store(1170, ordering:.relaxed); deck.dsp.markRateRequest()
deck.dsp.resetObservation(); valid(1180)
check("graph epoch reset clears rate measurement",deck.dsp.pcmObservation.rateRequest==0 && deck.dsp.pcmObservation.rateCallbackNote==nil)
deck.player.currentItem=Item()
check("replaced AVPlayerItem cannot qualify", !deck.outputConfirmed())
exit(failed == 0 ? 0 : 1)
'''
with tempfile.TemporaryDirectory(prefix='sonar-deck-admission-') as tmp:
    path = Path(tmp) / 'main.swift'
    path.write_text(program)
    exe = Path(tmp) / 'run'
    subprocess.run(['swiftc','-swift-version', '6', '-module-cache-path', str(Path(tmp)/'modules'), str(path), '-o', str(exe)], check=True)
    sys.exit(subprocess.run([str(exe)], timeout=15).returncode)
