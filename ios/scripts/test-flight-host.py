#!/usr/bin/env python3
"""Run the native marker/export bridge with mock AV objects and the actual compact PCM window reducer."""
import os
import io
from analyze_playback import analyze
from pathlib import Path
import tempfile
import subprocess
r = Path(__file__).resolve().parents[2]
engine = (r/'ios/Sonar/Playback/PlaybackEngine.swift').read_text()
dsp = Path(os.environ.get('SONAR_FLIGHT_DSP_SOURCE',r/'ios/Sonar/Playback/BlendDeckDSP.swift')).read_text()
types = dsp[dsp.index('struct BlendPCMFlightBucket:'):dsp.index('struct BlendPCMFlightTiming:')]
def method(start):
    a=engine.index(start);return engine[a:engine.index('\n    }',a)+6]
def section(s,start):
    a=s.index(start);return s[a:s.index('\n    }',a)+6]
route=(r/'ios/Sonar/Playback/PlaybackRouteTrace.swift').read_text()
journal=(r/'ios/Sonar/Core/Diagnostics/CrashLog.swift').read_text()
server=(r/'ios/Sonar/Core/Diagnostics/ReportServer.swift').read_text()
swift = '''import Foundation
enum LogLine { static func stamp(_ d: Date)->String {"12:00:00.000"} }
enum BlendClock { static func now()->Double {100}; static func seconds(ticks:UInt64)->Double {Double(ticks)} }
class AVPlayerItem {var audioMix:Int?=1;func currentTime()->Clock{.init()}}
struct Clock{var seconds=12.0}
typealias AVQueuePlayer = P
class P {var currentItem:AVPlayerItem?; var timeControlStatus=Raw();var rate:Float=1;var volume:Float=1;var isMuted=false}
struct Raw { var rawValue=2 }
struct Port {var portType=1};struct Route {var outputs=[Port()]}
@MainActor enum UIAccessibility {static var isMonoAudioEnabled = false}
class AVAudioSession { static func sharedInstance()->AVAudioSession{AVAudioSession()}; var outputVolume:Float=0.3;var currentRoute=Route();var outputNumberOfChannels=2; var sampleRate=48000.0; var ioBufferDuration=0.01; var outputLatency=0.2 }
class DSP {var report:BlendPCMFlightReport!;var pcmObservation=(began:UInt64(40),extra:0)
 func pcmFlight(since:Double)->BlendPCMFlightReport {report} }
class BlendPlayerDeck {let player=P(),item=AVPlayerItem(),dsp=DSP(); var traceSerial=7, hls=false}
class Blend{var traceActive=false; var peer:BlendPlayerDeck?;func diagnosticPeer(of current:BlendPlayerDeck)->BlendPlayerDeck?{peer}}
@MainActor class Journal {static let shared=Journal(); var exact=PlaybackTrace.CompactFlights();var history:[(Int,Int,[[PlaybackTrace.Field]])]=[]
 func flight(_ trace:PlaybackTrace.Attempt,phase:Int,marker:Int,rows:[[PlaybackTrace.Field]],compact:(@Sendable ()->String?)?=nil,details:(@Sendable () -> [[PlaybackTrace.Field]])?=nil){exact.save(phase:phase,marker:marker,text:compact?());history.append((phase,marker,rows+(details?() ?? [])))}
 func trace(_ t:PlaybackTrace.Attempt,_ e:StaticString,_ f:[PlaybackTrace.Field]){} }
class TestRender { let slot = 0 }; class TestOutput {var slots: [TestRender?] = [nil,nil]}
@MainActor enum PlaybackRouteTrace {
''' + route[route.index('    static let checkpoints'):route.index('    static func session(')] + '''
}
@MainActor class Engine {
 typealias MarkerScope = FixtureScope
 struct FixtureScope:Equatable,Sendable {let marker,op,generation,slot,route:Int;let owner:ObjectIdentifier}
 var rendered:TestRender?,output:TestOutput?,diagnosticRoute=0,markedScope:MarkerScope?
 struct RouteTraceFixture { var generation=0 }
 var routeTrace=RouteTraceFixture(),markedOutputGeneration = -1,markedRouteGeneration = -1
 var pendingPost:(trace:PlaybackTrace.Attempt, scope:MarkerScope,start:Double)?
 var postMarkerTask:Task<Void,Never>?
 var markerRouteProbe:Task<Void,Never>?
 func recordRoute(_ stage:StaticString,_ extra:[PlaybackTrace.Field]=[],priority:Int=1){}
 func renderMarkerFlight(_ p:PlaybackFlightPhase,marker:Int){};func renderSnapshot(_ s:StaticString,marker:Int?=nil,extra:[PlaybackTrace.Field]=[]){}
 var renderMarkerCurrent:Bool { false }
 func markRender()->Bool?{nil};func reportRender(_ heard:Bool?)->Bool{false}
 var currentTrace:PlaybackTrace.Attempt?,loadToken=1,active=0,soundMarker:Int?,markerSequence=0
 var markedItem:AVPlayerItem?,markerAttempt:PlaybackTrace.Attempt?,currentItem:AVPlayerItem?,decks=[P](),blendDecks=[ObjectIdentifier:BlendPlayerDeck]();var player:P{decks[0]}
 var standby=P(),blend=Blend(),outgoing:(deck:P,unused:Int)?,flightOldItem:AVPlayerItem?,flightNextItem:AVPlayerItem?,flightOldOp=1,flightOldHLS=false
 var outputEpoch=3,outputWindow:Double=75,outputSeekPending:Int?,isHLS=false
 var flightStarted:(op:Int,at:Double,flags:Int)?,loadIntent=(autoplay:true,unused:1),sessionActivation=(interrupted:false,unused:1)
 var blendHold=false,rateReturn=(isDucked:false,unused:1),fadeIn:Int?,rampStart:Int?
 static func traceItem(_ i:AVPlayerItem)->[PlaybackTrace.Field]{[]}
 static func traceRouteFamily(_ p:[Int])->StaticString{"a2dp"}
 func outputSnapshot(_ s:StaticString,_ f:[PlaybackTrace.Field]){}
 func noteOutput(_ t:PlaybackTrace.Attempt,item:AVPlayerItem,now:Double,explicit:StaticString,extra:[PlaybackTrace.Field]){}
''' + '\n'.join(method(x) for x in ('    private func cancelMarkerWindow(', '    private func markerScope(', '    private func armMarkerRouteProbe(', '    private func scheduleMarkerWindow()', '    private func captureMarkerWindow(', '    private func recordFlight(', '    private func currentFlight(', '    private func progressFlight(', '    var currentOutputMarker:', '    func markMissingSound()', '    func reportMarkedOutput(')) + '''
 func export(){currentFlight(.export)}
 func simulateWake(_ scope:MarkerScope?,after:Double){if let scope {captureMarkerWindow(scope,start:100-after,now:100)}}
 func promoted(){currentFlight(.attached);flightStarted=(currentTrace!.id,70,0)}
 func poll(_ now:Double){progressFlight(currentTrace!,now:now)}
}
var n=0
@MainActor func test(_ name:String,_ ok:Bool){precondition(ok,name);n+=1;print("PASS",name)}
let deck=BlendPlayerDeck();deck.player.currentItem=deck.item
let e=Engine(),tr=PlaybackTrace.Attempt(id:1,track:6,generation:1,lane:.promoted,start:0)
e.currentTrace=tr;e.currentItem=deck.item;e.decks=[deck.player];e.blendDecks[ObjectIdentifier(deck.item)]=deck
var bins=[BlendPCMFlightBucket]()
for i in 0..<399 {
 var b=BlendPCMFlightBucket();b.firstSec=60.06+Double(i)/10;b.lastSec=b.firstSec+0.02;b.graphStartSec=i==10 ? 39:40
 b.maxInputPeak=0.25;b.maxOutputPeak=0.125;b.valid=2;b.frames=400;b.signal=2;b.maxCadenceMs=[390,395].contains(i) ? 140:20;b.budgetAtMaxCadenceMs=20
 b.cadenceEndSec=b.firstSec;b.droppedBeforeOrWithin=i==385 ? 2:0
 bins.append(b)
}
deck.dsp.report=BlendPCMFlightReport(livePhase:1,liveEntrySec:99.1,liveGraphStartSec:40,droppedTotal:2,buckets:bins)
func strings(_ rows:[[PlaybackTrace.Field]])->[String]{rows.map{$0.map(\\.text).joined(separator:" ")}}
test("initial marker absent", e.currentOutputMarker==nil)
e.promoted();e.poll(73);e.poll(85.1);e.poll(99.9);e.poll(101);e.poll(106)
test("automatic windows without mark once per milestone",Journal.shared.history.map{$0.0} == [1,3,4,5])
e.flightStarted=(1,70,0);e.poll(140);test("late wake does not fake early or middle samples",Journal.shared.history.last!.0 == 5 && Journal.shared.history.count==5)
e.export();let exp=strings(Journal.shared.history.last!.2)
test("active manual export samples immediately without marker",exp[0].contains("phase=8") && exp[0].contains("marker=0"))
test("system mono separate from 2-channel route, read only",exp[0].contains("routeChannels=2") && exp[0].contains("systemMono=0"))
UIAccessibility.isMonoAudioEnabled = true
e.export()
test("mono setting captured even when route has two channels",strings(Journal.shared.history.last!.2)[0].contains("systemMono=1") && strings(Journal.shared.history.last!.2)[0].contains("routeChannels=2"))
UIAccessibility.isMonoAudioEnabled = false
test("inflight source/pending retained without claiming sound",exp[0].contains("livePhase=1") && exp[0].contains("liveAgeMs=900"))
test("independent measured maxima in regular and anomaly bins",exp.contains{$0.contains("inputMaxDb=-12") && $0.contains("outputMaxDb=-18") && $0.contains("detail=1")} && exp.contains{$0.contains("bins=") && $0.contains("inputMaxDb=-12")})
test("separate near-by callback holes kept",exp.filter{$0.contains("detail=1")}.count==2)
test("exposes old graph and observation losses",exp.contains{$0.contains("otherGraph=1")} && exp.contains{$0.contains("drops=2")})
test("manual mark after 30s has history",e.markMissingSound() && e.currentOutputMarker==1 && strings(Journal.shared.history.last!.2).contains{$0.contains("fromMs=-40000")})
e.reportMarkedOutput(heard:true)
test("matching audible return captures second window and clears marker",Journal.shared.history.last!.0==7 && strings(Journal.shared.history.last!.2)[0].contains("heard=1") && e.currentOutputMarker == nil)
let marked=e.markedScope
e.simulateWake(marked,after:2.1)
test("one tap yields two true post-marker bins even after an early listener response",Journal.shared.history.last!.0==12 && strings(Journal.shared.history.last!.2).contains{$0.contains("fromMs=-2000")})
_ = e.markMissingSound();let lateCount=Journal.shared.history.count;e.simulateWake(e.markedScope,after:7)
test("suspension cannot fabricate the post window",Journal.shared.history.count==lateCount)
_ = e.markMissingSound();let routeCount=Journal.shared.history.count;e.diagnosticRoute+=1;e.simulateWake(e.markedScope,after:2.1)
test("route change suppresses a late measurement",Journal.shared.history.count==routeCount)
e.routeTrace.generation += 1
test("saved marker still identifies its original output", e.markedOutputGeneration != e.diagnosticRoute && e.routeTrace.generation != e.markedRouteGeneration)
_ = e.markMissingSound();let count=Journal.shared.history.count;e.currentItem=AVPlayerItem();e.player.currentItem=e.currentItem
e.simulateWake(e.markedScope,after:2.1)
test("replacement item invalidates automatic measurement",Journal.shared.history.count==count)

test("replaced item invalidates menu marker",e.currentOutputMarker==nil)
e.reportMarkedOutput(heard:true);test("no snapshot from replacement on stale answer",Journal.shared.history.count==count)
e.isHLS=true;e.export();let hls=strings(Journal.shared.history.last!.2)
test("HLS absence is not zero audio",hls[0].contains("path=1") && !hls.dropFirst().contains{$0.contains("valid=")})
e.currentItem=deck.item;e.player.currentItem=deck.item;e.isHLS=false
let peer=BlendPlayerDeck();peer.player.currentItem=peer.item;peer.dsp.report=deck.dsp.report
e.blend.traceActive=true;e.blend.peer=peer;e.blendDecks[ObjectIdentifier(peer.item)]=peer;e.standby=peer.player
_ = e.markMissingSound()
test("during crossfade marker saves BOTH owned decks", Journal.shared.history.suffix(2).map{$0.0} == [6,9] && strings(Journal.shared.history.last!.2)[0].contains("path=0"))
peer.player.currentItem=AVPlayerItem(); e.export()
test("cancelled/reused standby yields explicit unavailable, not wrong graph",Journal.shared.history.last!.0==11 && strings(Journal.shared.history.last!.2)[0].contains("path=4"))
var store=PlaybackTrace.Flights()
for op in 1...9 {for phase in 1...8 {store.save(op:op,phase:phase,marker:phase == 6 || phase == 7 ? op:0,text:"op-\\(op)-\\(phase);")}}
test("flight archive bounds labels by recent automatic ops and last two marker pairs",!store.text.contains("op-6-") && store.text.contains("op-7-1;") && !store.text.contains("op-7-6;") && store.text.contains("op-8-7;") && !store.text.contains("op-8-8;"))
var full=PlaybackTrace.Flights()
for op in 1...8 {for phase in 1...13 {
 let isMark=[6,7,9,10,12,13].contains(phase)
 full.save(op:op,phase:phase,marker:isMark ? op:0,text:String(repeating:"x",count:6144))
}}
test("worst-case archives preserve room in the 2MiB export",full.text.utf8.count<=29*6145 && full.text.utf8.count+PlaybackTrace.Ring().limit+64*1024<PlaybackTrace.exportBytes)

let dump = Journal.shared.exact.text
test("only measured own sparse bins sorted; wrong graph counted", dump.contains("otherGraph=1") && dump.contains("rows=398 omitted=0") && !dump.contains("OMIT_UNSAFE"))
test("current export cannot retain an invalid peer's old full-resolution data",!dump.contains("phase=11 ") && dump.contains("phase=9 "))
var sparse=bins[0]; sparse.valid=1; sparse.unknown=1; sparse.signal=0; sparse.maxInputPeak=nil;sparse.maxOutputPeak=nil
sparse.maxCadenceMs = -1; sparse.budgetAtMaxCadenceMs = -1; sparse.cadenceEndSec=0
let manual = PlaybackFlight.csv(.init(livePhase:0,liveEntrySec:0,liveGraphStartSec:40,droppedTotal:1,buckets:[sparse]),
 now:100,graph:40,phase:.marker,op:1,gen:2,marker:1,at:0,slot:0,path:0,serial:3,epoch:1)!
test("unmeasured peaks/timing encoded as ?, not zero",manual.contains("B,-39940,-39920,1,0,1,0,0,0,0,?,?,?,?"))
// Stress serialization with very wide realistic schema fields and explicit clipping before a row.
func shape(_ pair: (Int) -> (Float,Float)) -> BlendPCMFlightBucket.Stereo {
 BlendPCMFlightBucket.Stereo.measure(frames:64,read:pair)
}
let left = shape{_ in (0.5,0)}, right = shape{_ in (0,0.5)}
test("left/right-only remains distinct; silent channel correlation unknown",left.leftRMS==0.5 && left.rightRMS==0 && left.correlationMilli==nil && right.leftRMS==0 && right.rightRMS==0.5)
let same = shape{ i in (i%2==0 ? 0.5 : -0.5, i%2==0 ? 0.5 : -0.5)}
let anti = shape{ i in (i%2==0 ? 0.5 : -0.5, i%2==0 ? -0.5 : 0.5)}
let independent = shape{ i in (i%2==0 ? 0.5 : -0.5, i%4<2 ? 0.5 : -0.5)}
test("mono-like duplication, anti-phase, independent are not conflated",same.correlationMilli==1000 && anti.correlationMilli == -1000 && independent.correlationMilli==0)
let hot = shape{ i in (i%2==0 ? 1 : 0.5,0.1)}
test("sampled level above limiter knee separately per channel",hot.hotLMilli==500 && hot.hotRMilli==0)
let bounded = BlendPCMFlightBucket.Stereo.measure(frames:100000){_ in (1,Float.nan)}
test("decimation <=64, nonfinite pairs rejected not silence",bounded.pairs==0 && bounded.rejected<=64 && bounded.rejected>0 && bounded.correlationMilli==nil && bounded.leftRMS==nil)
var stereoBin=bins[0];stereoBin.channelMask=2;stereoBin.layoutMask=1;stereoBin.beforeStereo=independent;stereoBin.afterStereo=hot
let stereoReport=BlendPCMFlightReport(livePhase:0,liveEntrySec:0,liveGraphStartSec:40,droppedTotal:0,buckets:[stereoBin])
let stereoCSV=PlaybackFlight.csv(stereoReport,now:100,graph:40,phase:.marker,op:1,gen:2,marker:1,at:0,slot:0,path:0,serial:3,epoch:1)!
test("v2 includes actual sampled shapes and keeps v1 compatible",stereoCSV.hasPrefix("PCM100 v2 ") && manual.hasPrefix("PCM100 v1 ") && stereoCSV.contains("preCorrMilli") && strings(PlaybackFlight.rows(stereoReport,now:100,graph:40,phase:.marker,context:[])).contains{$0.contains("preCorrMilli=0") && $0.contains("postHotLMilli=500")})
var stereoMany=bins
for i in stereoMany.indices {
 stereoMany[i].graphStartSec=40;stereoMany[i].channelMask=2;stereoMany[i].layoutMask=1
 stereoMany[i].beforeStereo=independent;stereoMany[i].afterStereo=hot
}
let stereoFull=PlaybackFlight.csv(.init(livePhase:0,liveEntrySec:0,liveGraphStartSec:40,droppedTotal:0,buckets:stereoMany),now:100,graph:40,phase:.marker,op:1,gen:2,marker:1,at:0,slot:0,path:0,serial:3,epoch:1)!
test("realistic v2 399-bin capture fits existing 64KiB budget",stereoFull.utf8.count<=PlaybackTrace.CompactFlights.chunkLimit && stereoFull.contains("rows=399 omitted=0"))
var wide=[BlendPCMFlightBucket]()
for i in 0..<399 {
 var b=bins[i];b.graphStartSec=40;b.valid=Int.max;b.invalid=Int.max;b.unknown=Int.max/4
 b.quiet=Int.max/4;b.reduced=Int.max/4;b.signal=0;b.attenuated=Int.max-b.unknown-b.quiet-b.reduced
 b.lastError=Int32.min;b.droppedBeforeOrWithin=Int.max;b.maxSourceMs=999999999;b.maxDSPMs=999999999
 wide.append(b)
}
let clipped=PlaybackFlight.csv(.init(livePhase:0,liveEntrySec:0,liveGraphStartSec:40,droppedTotal:1,buckets:wide),
 now:100,graph:40,phase:.outcome,op:1,gen:2,marker:1,at:0,slot:0,path:0,serial:3,epoch:1)!
let post = PlaybackFlight.csv(.init(livePhase:0,liveEntrySec:0,liveGraphStartSec:40,droppedTotal:0,buckets:stereoMany),
 now:100,graph:40,phase:.afterMarker,op:1,gen:2,marker:1,at:0,slot:0,path:0,serial:3,epoch:1,postStart:97.57)!
test("post window strictly bounded to actual 2430ms, no pre-marker rows",post.contains("windowMs=2430") && post.utf8.count<=8192 && !post.contains("B,-2540,"))
let csvLines=clipped.split(separator:"\\n"),nRows=csvLines.count-2
test("byte budget drops only oldest whole rows and declares exact count", nRows>200 && nRows<399 && clipped.utf8.count<=PlaybackTrace.CompactFlights.chunkLimit && csvLines[0].contains("omitted=\\(399-nRows)") && csvLines.last!.hasPrefix("B,-140,-120"))
var big=PlaybackTrace.CompactFlights()
for op in 1...8 { for phase in [6,9,12,13,7,10,8,11] {big.save(phase:phase,marker:[8,11].contains(phase) ? 0:op,text:String(repeating:"b",count:PlaybackTrace.CompactFlights.limit(for:phase)))}}
test("eight CSV chunks at maximum, regular history stays above 1 MiB",big.text.utf8.count==6*65536+2*8192+7 && PlaybackTrace.Ring().limit>=1024*1024)
var routes=PlaybackTrace.Ring()
for i in 0...130 {
 routes.route("route_\(i)_end",uptime:Double(i),priority:3,pin:false)
 for _ in 0..<6 {routes.route(String(repeating:"z",count:1200),uptime:Double(i)+0.2,priority:0,pin:false)}
}
routes.route("actual_marker",uptime:130.9,priority:4,pin:true)
test("fresh route data remains unique before eviction",routes.text.components(separatedBy:"actual_marker").count==2)
for _ in 0..<1700 {routes.add(String(repeating:"r",count:1024))}
routes.add("late_seek")
let kept=routes.text
test("pin retains 120s including earlier route under bursts",!kept.contains("route_9_end") && (10...130).allSatisfy{kept.contains("route_\($0)_end")})
test("bounded export keeps earlier marker and recent seek without duplicates",kept.utf8.count<=routes.limit && kept.hasSuffix("late_seek") && kept.components(separatedBy:"actual_marker").count==2)
routes.route("second_marker",uptime:300,priority:4,pin:true)
test("new marker releases the old prehistory",!routes.text.contains("actual_marker") && routes.text.contains("second_marker"))
let native=ExportFixture();native.flights=full;native.compactFlights=big
native.playback.add(String(repeating:"p",count:native.playback.limit-1))
let delivered=native.sessionText()
test("production sessionText cap, whole UTF8 and both saturated archives survive", delivered.utf8.count<=PlaybackTrace.exportBytes && delivered.contains("PLAYBACK FLIGHTS") && delivered.contains("PCM100 (relative ms; no acoustic output)") && delivered.contains(big.text) && delivered.contains(full.text) && delivered.hasSuffix(native.actions.text))
print("CSVROUNDTRIP\\nPCM100 (relative ms; no acoustic output)\\n" + manual + "\\n" + clipped + "\\n" + stereoCSV + "\\n" + post + "\\nCSVEND")
print("Executed",n,"host/retention tests")
'''
swift += """
struct BundleInfo {let line="Sonar test"}
struct TestText {var text:String}
enum LogMask {static func forExport(_ input:String)->String {input}}
enum ReportServer {
""" + section(server,'    static func tail(') + """
}
final class ExportFixture {
 let queue=DispatchQueue(label:"fixture"),lock=NSLock()
 var device:BundleInfo?=BundleInfo(),ring=TestText(text:String(repeating:"Я",count:500000))
 var actions=TestText(text:String(repeating:"p",count:8192)),playback=PlaybackTrace.Ring()
 var flights=PlaybackTrace.Flights(),compactFlights=PlaybackTrace.CompactFlights()
""" + section(journal,'    func sessionText() -> String {') + """
}
"""
with tempfile.TemporaryDirectory() as d:
    p=Path(d)/'main.swift';p.write_text(types+'\n'+swift)
    args=['swiftc','-swift-version','6','-module-cache-path',d+'/cache',str(r/'ios/Sonar/Core/Diagnostics/PlaybackTrace.swift'),str(r/'ios/Sonar/Playback/PlaybackFlight.swift'),str(p),'-o',d+'/test']
    subprocess.run(args,check=True)
    out=subprocess.check_output([d+'/test'],text=True)
    before, sample = out.split('CSVROUNDTRIP\n'); sample, after = sample.split('\nCSVEND\n')
    print(before+after,end='')
    captures=analyze(io.BytesIO(sample.encode()),include_pcm100=True)['pcm100']
    assert len(captures)==4 and all(c['complete_encoding'] for c in captures)
    assert captures[0]['data'][0][9:11]==[None,None] and captures[1]['omitted']>0
    assert len(captures[1]['data'])+captures[1]['omitted']==399
    assert captures[3]['phase']==12 and captures[3]['windowMs']==2430
    assert captures[3]['data'] and min(r[0] for r in captures[3]['data']) >= -2430
    stereo = dict(zip(captures[2]['columns'],captures[2]['data'][0]))
    assert stereo['channelMask']==2 and stereo['preCorrMilli']==0 and stereo['postHotLMilli']==500
    print('PASS native CSV → offline decoder, including measured values, nulls and oldest-row truncation')
