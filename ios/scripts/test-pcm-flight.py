#!/usr/bin/env python3
"""Exercise the production flight recorder with a deterministic monotonic clock and contended lock.
No AVFoundation device required; checks native instrumentation order, not actual acoustics.
"""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
src = root / 'ios/Sonar/Playback'
d = (src / 'BlendDeckDSP.swift').read_text()
a = (src / 'AudioTap.swift').read_text()
recorder = d[d.index('struct BlendPCMFlightBucket:'):d.index('/// Дырка в звуке')]
callback = a[a.index('process: { tap, frames'):a.index('var unmanaged:')]
assert callback.index('let entered = mach_absolute_time()') < callback.index('MTAudioProcessingTapGetSourceAudio(')
assert callback.index('MTAudioProcessingTapGetSourceAudio(') < callback.index('let sourceReady = mach_absolute_time()')
assert 'status == noErr ? flagsOut.pointee : 0' in callback and callback.index('guard status == noErr') < callback.index('Int(framesOut.pointee)')
assert callback.index('flight.enter(entered)') < callback.index('MTAudioProcessingTapGetSourceAudio(')
assert callback.index('MTAudioProcessingTapGetSourceAudio(') < callback.index('flight.sourceReturned(entered)')
assert 'defer { context.blend?.flight.finish(entered) }' in callback
assert 'timing: timing' in callback and 'context.sourceFailed(timing' in callback
rt = recorder[recorder.index('func record('):recorder.index('/// Main actor only')]
for blocked in ('withLock {', 'withLockUnchecked', 'Array(', '.append(', '.allocate(', 'String(', 'Date(', 'Task {', 'for ', 'while '):
    assert blocked not in rt, 'unexpected realtime operation: ' + blocked
assert '.withLockIfAvailable' in rt and 'flight.record(' in d and 'mask: valid && layout.complete ? 0 : 8' in a
assert d.count('flight.resetGraph(at: boundary)') == 2

program = r'''
import Foundation
import Synchronization
enum BlendClock {
    static let tick = Atomic<UInt64>(40_000)
    static func now() -> Double { seconds(ticks: tick.load(ordering: .relaxed)) }
    static func seconds(ticks: UInt64) -> Double { Double(ticks) / 1000 }
}
let pauseReader = Atomic<Bool>(false)
let held = DispatchSemaphore(value: 0), done = DispatchSemaphore(value: 0)
final class OSAllocatedUnfairLock<S: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var state: S
    init(initialState: S) { state = initialState }
    func withLockIfAvailable<T: Sendable>(_ f: @Sendable (inout S) throws -> T) rethrows -> T? {
        guard lock.try() else { return nil }; defer { lock.unlock() }; return try f(&state)
    }
    func withLockUnchecked<T>(_ f: (inout S) throws -> T) rethrows -> T {
        lock.lock(); defer { lock.unlock() }
        if pauseReader.exchange(false, ordering: .relaxed) { held.signal(); done.wait() }
        return try f(&state)
    }
}
''' + recorder + r'''
let f = BlendPCMFlight()
func put(_ entered:UInt64, _ src:Int=2, _ dsp:Int=3, _ input:Float?=1, _ output:Float?=1,
         frames:Int=480, speed:Double=1, mask:UInt8=0, status:Int32=0, flags:UInt32=0) {
    let r = entered + UInt64(src)
    f.record(.init(entered:entered, sourceReady:r, requested:512, flags:flags), ended:r+UInt64(dsp),
             frames:frames,sampleRate:48000,speed:speed,invalidMask:mask,error:status,
             mediaMs:mask==0 ? Double(entered) : nil, input:input, output:output,program:output==0,dipped:output==0)
}
@MainActor func snap()->BlendPCMFlightReport { f.snapshot(since:0) }
func close(_ a:Double,_ b:Double)->Bool { abs(a-b)<0.001 }
func check(_ caption:String, _ ok: Bool) { guard ok else { fatalError("FAIL " + caption) }; print("PASS " + caption) }
let stages = BlendPCMFlight()
stages.resetGraph(at:999)
stages.enter(1000)
check("source read still in flight, even before first bucket",stages.snapshot(since:0).livePhase==1 && stages.snapshot(since:0).buckets.isEmpty)
check("source read begun before the history window remains attributable",stages.snapshot(since:10).livePhase==1)
stages.sourceReturned(1000)
check("separate time inside processing",stages.snapshot(since:0).livePhase==2)
stages.finish(1000)
check("returned callbacks cannot be reported still processing",stages.snapshot(since:0).livePhase==3)
stages.enter(1010); stages.enter(1011)
check("overlapping callbacks not falsely attributed",stages.snapshot(since:0).livePhase==4)
stages.finish(1011); stages.finish(1010); stages.enter(1020)
check("new independent callback restores attribution",stages.snapshot(since:0).livePhase==1 && close(stages.snapshot(since:0).liveEntrySec,1.020))
stages.resetGraph(at:1021)
check("in-flight earlier graph not allowed to describe current graph",stages.snapshot(since:0).livePhase==0)
stages.sourceReturned(1020); stages.finish(1020)
check("outcome after graph reset never resurrects stale live state",stages.snapshot(since:0).livePhase==0)
f.resetGraph(at:995)
put(1000,flags:1); put(1020,2,3,1,0,flags:2); put(1040,2,3,0,0); put(1060,2,3,nil,nil); put(1080,2,3,.nan,0)
var b=snap().buckets.last!
check("paired in/out, intentionally quiet, bypass and nonfinite are distinct", b.valid==5 && b.attenuated==1 && b.quiet==1 && b.signal==1 && b.unknown==2)
check("timing/flags/frame count/entry PTS and explicit programmed dip retained", b.flags==3 && b.frames==2400 && b.requestedFrames==2560 && b.activeProgramBlocks==3 && b.dipBlocks==3 && b.firstMediaMs==1000 && b.lastMediaMs==1080)
put(1090,2,3,0.00224,0.000112); b=snap().buckets.last!
check("measured low output not classified as signal or severe attenuation", b.reduced==1 && b.signal==1 && b.valid==b.signal+b.reduced+b.attenuated+b.quiet+b.unknown)
put(1480,150,3); b=snap().buckets.last!
check("390ms inter-entry hole distinguishable from 150ms source wait", close(b.maxCadenceMs,390) && close(b.budgetAtMaxCadenceMs,10) && close(b.maxSourceMs,150) && close(b.maxDSPMs,3) && close(b.cadenceEndSec,1.480))
put(1650,2,150); b=snap().buckets.last!
check("slow DSP distinguished from fast source", close(b.maxSourceMs,2) && close(b.maxDSPMs,150))
put(1820,2,3,nil,nil,frames:0,mask:1,status:-1234); put(1830,2,3,nil,nil,frames:0,mask:4)
b=snap().buckets.last!
check("source error/status and empty callback do not become valid signal", b.valid==0 && b.invalid==2 && b.invalidMask==5 && b.lastError == -1234)
put(1870,2,3,nil,nil,frames:0,mask:8); put(1880,2,3,nil,nil,frames:0,mask:2)
check("layout and unsupported format remain distinct from zero-level PCM",snap().buckets.last!.invalidMask==15)
f.resetGraph(at:1890); put(1890); put(1885); put(1891)
let graph = snap()
check("same 100ms band split on graph reset; no late/equal previous-epoch evidence", graph.buckets.suffix(2).map(\.graphStartSec)==[0.995,1.890] && graph.buckets.last!.valid==1 && graph.buckets.last!.maxCadenceMs == -1 && graph.droppedTotal==2)
put(1900,frames:960,speed:0.5); put(1960,speed:2); b=snap().buckets.last!
check("variable source block size and speed yield correct previous-block budget",close(b.maxCadenceMs,60) && close(b.budgetAtMaxCadenceMs,40))
pauseReader.store(true, ordering:.relaxed)
DispatchQueue.global().async { held.wait(); put(2010); done.signal() }
_ = snap() // a blocking renderer would deadlock under the test deadline
put(2200); b=snap().buckets.last!
check("contended callback drops instead of waiting; missing interval never fabricates a cadence",snap().droppedTotal==3 && b.droppedBeforeOrWithin==1 && b.maxCadenceMs == -1)
for i in 0..<510 { put(UInt64(2300+i*100)) }
BlendClock.tick.store(53_200, ordering:.relaxed)
let history=snap().buckets
check("fixed-size ring wraps in chronological order",history.count==450 && history.first!.firstSec < history.last!.firstSec && zip(history,history.dropFirst()).allSatisfy{$0.lastSec <= $1.firstSec})
check("bounded recent selection",f.snapshot(since:52).buckets.allSatisfy{$0.lastSec>=52})
let stereo = BlendPCMFlight()
stereo.resetGraph(at:53001)
let firstShape = BlendPCMFlightBucket.Stereo.measure(frames:64) { _ in (0.25, 0.5) }
let secondShape = BlendPCMFlightBucket.Stereo.measure(frames:64) { _ in (0.25, -0.5) }
for (i,shape) in [firstShape,secondShape].enumerated() {
    let entry = UInt64(53010 + i*10)
    stereo.record(.init(entered:entry,sourceReady:entry+1,requested:64,flags:0),ended:entry+2,
         frames:64,sampleRate:48000,speed:1,tapChannels:2,tapLayout:1,beforeStereo:shape,afterStereo:shape)
}
let shapeBin=stereo.snapshot(since:53).buckets.last!
check("per-bucket stereo sums retain counts, energy and cross; no raw samples",shapeBin.channelMask==2 && shapeBin.layoutMask==1 && shapeBin.beforeStereo.pairs==128 && shapeBin.beforeStereo.correlationMilli==0 && shapeBin.afterStereo.leftRMS==0.25)
stereo.resetGraph(at:53030)
stereo.record(.init(entered:53040,sourceReady:53041,requested:64,flags:0),ended:53042,
    frames:64,sampleRate:48000,speed:1,tapChannels:1,tapLayout:0)
let monoBin=stereo.snapshot(since:53).buckets.last!
check("graph reset and actual mono source cannot inherit previous stereo",monoBin.channelMask==1 && monoBin.beforeStereo.pairs==0 && monoBin.beforeStereo.leftRMS==nil)
BlendClock.tick.store(100_000, ordering:.relaxed)
check("idle/stalled tap does not fabricate current windows",snap().buckets.isEmpty)
'''
with tempfile.TemporaryDirectory(prefix='sonar-pcm-flight-') as tmp:
    path = Path(tmp) / 'main.swift'
    path.write_text(program)
    exe = Path(tmp) / 'run'
    subprocess.run(['swiftc','-swift-version','6','-O','-module-cache-path',str(Path(tmp)/'modules'),str(path),'-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True,timeout=15)
