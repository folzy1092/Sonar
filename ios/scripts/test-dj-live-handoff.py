#!/usr/bin/env python3
"""Run the shipping DJ host promote→advance→updateFades and hold(false) with observable AV doubles.
No model of the physical output. Pass a baseline checkout to exercise the exact prior functions.
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
src = (root / "ios/Sonar/Playback/PlaybackEngine.swift").read_text()


def method(name):
    offset = src.index("func " + name + "(")
    return src[offset : src.index("\n    }", offset) + len("\n    }")]


swift = r"""
import Foundation
enum Pitch {case timeDomain, varispeed}
final class AVURLAsset {let url=URL(fileURLWithPath:"/fixture.wav")}
final class Item {
 let asset:Any?=AVURLAsset()
 var t=21.03, writes=0; var audioTimePitchAlgorithm=Pitch.timeDomain {didSet {writes+=1}}
 func currentTime()->(seconds:Double,valid:Bool){(t,true)}
}
final class Player {
 var currentItem:Item?; var volume:Float=1 {didSet {writes+=1}}
 var defaultRate:Float=1,writes=0
 func items()->[Item] {currentItem.map{[$0]} ?? []}
}
protocol BlendDeckControl: AnyObject {}
final class BlendPlayerDeck: BlendDeckControl {
 let item=Item(),player:Player,dsp=1;var hls=false,baseGain=1.0,hlsGain=1.0,rate=1.0
 init(_ p:Player){player=p;p.currentItem=item}
}
struct Track {let ref:String;var durationMs=101000}
struct Via {enum Service:String {case other};var service:Service}
struct Preloaded {var pos=1, ref="B";let item:Item;var onStandby=true,hls=false,forBlend=true,quality="",via:Via?}
enum Lane {case promoted};struct Trace {let id=2}
struct Intent {var autoplay=true;static let play=Intent()}
struct Blend {var traceId="t";var done:Int?}
enum PlaybackTrace {struct Field {init(_ name:String,_ val:Bool){};init(_ name:String,tag:String?){};init(blendID:String){}}}
struct Journal {static let shared=Self();func trace(_ t:Trace,_ label:String,_ fields:[PlaybackTrace.Field]=[]){}}
enum BlendClock {static func now()->Double{0}}
enum Flight {case attached}
struct NowPlaying {func update(artworkFor:Track){};func update(){}}
struct PlayerRateDeck {init(player:Player,item:Item,dsp:Int?){}}
struct BlendRateReturn {
 var isDucked=false
 // INSERT_HOLD_POLICY
 func promoted(_ deck:PlayerRateDeck,heard:Float){};func transitionEnded(){};func transitionStarting(){}
}
struct BlendRatings {static let shared=Self();func open(_ a:Int){}}
struct TelemetryLive {static let shared=Self();func blendDone(_ a:Int){}}
struct SonarDeep {static let amDev=false;static func mine()->Bool{false};static func gatedSpace(_ x:Int,_ on:Bool)->Int{x}
 static func gatedReverb(_ x:Double,_ on:Bool)->Double{x}}
enum SpaceParams {static func reverb(_ x:Double,space:Int)->Double{x}}
enum BlendFixedTempoTarget {static func userPitch(linked:Bool,ownRate:Double,pitch:Double)->Double{pitch}}
enum TrackSound {static func pitchRatio(_ x:Double)->Double{1}}
enum AudioTap {struct Params{func updateEffects(pitchRatio:Double,reverb:Double,space:Int){}};static let params=Params()}
struct Sleep {func factor(now:Date,position:Double,duration:Double)->Double{0.25};var isEndOfTrack=false}
struct Fades {static func crossOut(_ v:Double)->Double{1-v}}
@MainActor final class Engine {
 let decks=[Player(),Player()];var active:Int
 var player:Player {decks[active]};var standby:Player {decks[1-active]}
 let a:BlendPlayerDeck,b:BlendPlayerDeck;var currentItem:Item?, preloaded:Preloaded?;var preloadStatus:Int?
 init(_ oldSlot:Int=0){active=oldSlot;a=BlendPlayerDeck(decks[oldSlot]);b=BlendPlayerDeck(decks[1-oldSlot])
 currentItem=a.item;preloaded=Preloaded(item:b.item);blendDecks[ObjectIdentifier(b.item)]=b}
 var currentTrace:Trace?;var flightOldItem:Item?,flightNextItem:Item?,flightOldOp=0,flightOldHLS=false,isHLS=false
 var loadIntent=Intent.play,blend=Blend(),rateReturn=BlendRateReturn(),nowPlaying=NowPlaying()
 var blendHold=true,userRateInHold=false,blendPromoted=false,isPlaying=true, listenedMs=0.0
 // Controlled effective device-local request. The shipping boundary sampler is extracted below.
 var serialPlaybackActive=false,serialRequestedForSession=false
 var stagedPair:(Item,Item,Int)?;func closeStagedRetire(){} // optional developer experiment stays off
 func rememberPrimaryAtHandoff(){} // interruption ownership has a separate offline-end harness
 var pos=0,loadToken=0,retried=true,safeRetried=true,brokenTried=true,position=99.0,quality=""
 var endCap:Double?,endCapHit=false,duration=10.0,flightStarted:(Int,Double,Int)?
 var rate:Float=1,effectiveRate:Float=1,space=0,spaceLast=0,currentTempoRate:Double?,pitchLinked=false,pitch=0.0,reverb=0.0,inRoom=false
 var pitchAlgorithm:Pitch {pitchLinked ? .varispeed : .timeDomain}
 var snapshots=[Double](),handed=0
 var current:Track? {Track(ref:pos==0 ? "A":"B")}
 var sleep:Sleep?,recapGain=1.0,gain=1.0,blendDecks:[ObjectIdentifier:BlendPlayerDeck]=[:]
 var outgoing:(deck:Player,start:Date,span:Double,gain:Double)?,fadeIn:Int?,rampStart:Date?
 var fadeTask:Task<Void,Never>?,fadeBusy=false
 func checkSleep(){};func stopOutgoing(){outgoing=nil};func fadeFactor(now:Date)->Double{gain}
 func currentSeconds()->Double{player.currentItem?.t ?? 0}
 func preloadTargetMatches(_ p:Int,ref:String)->Bool {p==1 && ref=="B"}
 func finishPlay(skipped:Bool){};func resetListening(){};func refreshHeldDeckRate(){};func applyRate(_ r:Float){}
 func traceAttempt(_ l:Lane,ref:String)->Trace{Trace()};func beginClockTrace(_ t:Trace){};func expectClock(_ t:Trace){}
 static func traceItem(_ i:Item)->[PlaybackTrace.Field]{[]};func announce(_ v:Via?,ref:String){}
 func applyTrackSound(for ref:String){applyTempo()};func attach(_ item:Item){currentItem=item}
 func armOutputWatch(){};func currentFlight(_ p:Flight){};func outputSnapshot(_ s:String){}
 func saveSnapshot(force:Bool){snapshots.append(position)};func topUpAutoplay(){};func refreshWaveCache(){}
 func handoff(){promote(b,listenedMs:10_000){handed+=1};hold(false)}
"""
# Use the actual hold-end decision. The scheduling of a non-unity rate return is covered
# by the dedicated BlendRateReturn tests; this scenario has matched user rates.
rate_src = (root / "ios/Sonar/Playback/BlendRateReturn.swift").read_text()
start = rate_src.index("    nonisolated static let epsRel")
end = rate_src.index("\n    }", rate_src.index("    nonisolated static func holdEnd", start)) + len("\n    }")
swift = swift.replace(" // INSERT_HOLD_POLICY", rate_src[start:end])
has_serial = "private func sampleSerialPlayback(" in src
members = ["promote","advance","hold","applyTempo","updateFades","applyVolumes"]
if has_serial:
    members.append("sampleSerialPlayback")
swift += "\n".join(method(m) for m in members)
swift += r"""
}
var failures=0,total=0
@MainActor func check(_ label:String,_ good:Bool){total+=1;if !good{failures+=1};print(good ? "PASS":"FAIL",label)}
for slot in 0...1 {
 let e=Engine(slot);e.a.item.audioTimePitchAlgorithm = .varispeed;e.a.item.writes=0
 e.handoff()
 check("committed from slot \(slot)",e.handed==1 && e.currentItem === e.b.item && e.active==1-slot)
 check("retiring A receives no new pitch / slot \(slot)",e.a.item.writes==0 && e.a.item.audioTimePitchAlgorithm == .varispeed)
 check("playing B receives no equivalent volume or pitch / slot \(slot)",e.b.player.writes==0 && e.b.item.writes==0)
 e.applyTempo()
 check("later preference callback still cannot reconfigure A / slot \(slot)", e.a.item.writes==0)
 check("snapshot has actual position / slot \(slot)",e.snapshots==[21.03] && e.position==21.03)
}
let volume=Engine();volume.gain=0.62;volume.handoff()
check("different normalization writes once",volume.b.player.writes==1 && volume.b.player.volume==Float(0.62))
volume.updateFades();check("identical recomputation adds no writes",volume.b.player.writes==1)
volume.sleep=Sleep();volume.updateFades()
check("active sleep fade retained",volume.b.player.volume==Float(0.62*0.25));volume.fadeTask?.cancel()
let linked=Engine();linked.pitchLinked=true;linked.handoff()
check("real change of B pitch applies once",linked.b.item.writes==1 && linked.b.item.audioTimePitchAlgorithm == .varispeed)
let upcoming=Engine();upcoming.blendHold=false;upcoming.pitchLinked=true;upcoming.applyTempo()
check("explicit standby preload still receives pitch",upcoming.a.item.writes==1 && upcoming.b.item.writes==1)
let rejected=Engine();rejected.loadIntent.autoplay=false;rejected.handoff()
check("reject is not a promotion",rejected.handed==0 && rejected.currentItem === rejected.a.item && rejected.snapshots.isEmpty)
let invalid=Engine();invalid.b.item.t = .nan;invalid.handoff()
check("invalid native position not persisted",invalid.snapshots==[0])
let negative=Engine();negative.b.item.t = -2;negative.handoff()
check("negative native position not persisted",negative.snapshots==[0])
"""
if has_serial:
    swift += r"""
let serial=Engine();serial.serialPlaybackActive=true
serial.promote(serial.b,listenedMs:100){serial.handed+=1}
check("active serial guard rejects an accidental DJ promotion",serial.handed==0 && serial.currentItem === serial.a.item && serial.active==0 && serial.snapshots.isEmpty)
let pending=Engine();pending.serialRequestedForSession=true
pending.handoff()
check("accepted pre-existing transition samples requested serial mode only at boundary",pending.handed==1 && pending.currentItem === pending.b.item && pending.serialPlaybackActive && pending.b.player.writes==0 && pending.a.item.writes==0)
"""
swift += r"""
print("\(total-failures)/\(total) checks; \(failures) failures")
exit(failures == 0 ? 0 : 1)
"""
with tempfile.TemporaryDirectory(prefix="sonar-dj-handoff-") as directory:
    d = Path(directory)
    source = d / "main.swift"
    source.write_text(swift)
    subprocess.run([os.environ.get("SWIFTC","swiftc"),"-swift-version","6","-module-cache-path",str(d/"cache"),str(source),"-o",str(d/"check")],check=True)
    sys.exit(subprocess.run([str(d/"check")],timeout=20).returncode)
