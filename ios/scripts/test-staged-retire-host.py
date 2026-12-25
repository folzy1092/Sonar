#!/usr/bin/env python3
"""Run the real iOS DJ host promote/release bodies with observable item/slot doubles.
Pass another checkout as argv[1] for before/after. Not an AVFoundation or acoustic test.
"""
from pathlib import Path
import tempfile, subprocess, os, sys
root = Path(sys.argv[1]).resolve() if len(sys.argv)>1 else Path(__file__).resolve().parents[2]
src = (root / "ios/Sonar/Playback/PlaybackEngine.swift").read_text()
def member(needle):
    start=src.index(needle)
    return src[start:src.index("\n    }",start)+6]
methods=[member(s) for s in ("func promote(_ deck:","func release(_ deck:")]
helper=root/"ios/Sonar/Playback/PlaybackStagedRetire.swift"
if helper.exists():
    methods += [member(s) for s in ("private func stageOldDeckIfOwned(","private func closeStagedRetire(")]
extra="""let stagedRetire = PlaybackStagedRetire<BlendPlayerDeck>()
var stagedPair:(old:AVPlayerItem,live:AVPlayerItem,generation:Int)?
func cut(){closeStagedRetire()}""" if helper.exists() else "func cut(){}"
swift=r"""
import Foundation
@MainActor protocol BlendTimer: AnyObject {func cancel()}
@MainActor final class Job:BlendTimer {
 let at:Double,f:@MainActor ()->Void; var cancelled=false
 init(_ n:Double,_ f:@escaping @MainActor ()->Void){at=n;self.f=f}
 func cancel(){cancelled=true}
}
@MainActor final class UserDefaults {static let standard=UserDefaults();var legacy=false
 func bool(forKey k:String)->Bool {k=="diag.legacyDeckRetire" && legacy}}
@MainActor enum SonarDeep {static var amDev=true}
struct AVURLAsset {let url:URL}
struct Clock {var seconds:Double}
@MainActor final class AVPlayerItem {
 let asset:Any; var duration=Clock(seconds:12),position=Clock(seconds:5)
 init(_ local:Bool=true){asset=AVURLAsset(url:local ? URL(fileURLWithPath:"/fixture.wav") : URL(string:"https://example.invalid/fixture")!)}
 func currentTime()->Clock{position}
}
@MainActor final class AVQueuePlayer {
 var currentItem:AVPlayerItem?, volume:Float=1, rate:Float=1, pauses=0,removes=0
 func items()->[AVPlayerItem]{[currentItem].compactMap{$0}}
 func pause(){pauses+=1;rate=0}
 func remove(_ i:AVPlayerItem){precondition(i===currentItem);removes+=1;currentItem=nil}
}
@MainActor protocol BlendDeckControl:AnyObject{}
@MainActor final class BlendPlayerDeck:BlendDeckControl {
 let item:AVPlayerItem,player:AVQueuePlayer;var hls=false;let dsp=1
 init(_ i:AVPlayerItem,_ p:AVQueuePlayer){item=i;player=p}
 var rate:Double{Double(player.rate)}
 var isLoaded:Bool{player.currentItem===item}
 var stops=0;func stop(cancelPendingPositioning:Bool=false){stops+=1}
}
struct Attempt {let id:Int,generation:Int}
struct Field {init(_ k:StaticString,_ n:Int){};init(_ k:StaticString,_ n:Bool){}}
@MainActor final class Journal {static let shared=Journal();var events=[String]()
 func trace(_ a:Attempt,_ event:StaticString,_ f:[Field]=[]){events.append("\(event)")}}
enum PlaybackFlight {static func ms(_ s:Double)->Int{ s.isFinite ? Int(s*1000) : -1 }}
struct PlayerRateDeck {let player:AVQueuePlayer,item:AVPlayerItem,dsp:Int?}
enum Phase {case retiring}
@MainActor final class Ratings {static let shared=Ratings();func open(_ s:Int){};func blendDone(_ s:Int){}}
typealias BlendRatings=Ratings;typealias TelemetryLive=Ratings
struct RateReturn{func promoted(_ d:PlayerRateDeck,heard:Float){}}
struct Preload {var forBlend=true,onStandby=true,pos=1,ref="test";let item:AVPlayerItem}
@MainActor final class Host {
 let decks=[AVQueuePlayer(),AVQueuePlayer()]
 var active=0, loadToken=1; var player:AVQueuePlayer{decks[active]};var standby:AVQueuePlayer{decks[1-active]}
 var currentItem:AVPlayerItem?,flightOldItem:AVPlayerItem?,flightNextItem:AVPlayerItem?
 var preloaded:Preload?, preloadStatus:Int?=nil, flightOldHLS=false,isHLS=false,inRoom=false,flightOldOp=0
 var loadIntent=(autoplay:true,id:1),currentTrace:Attempt?=Attempt(id:1,generation:1),blendPromoted=false
 var serialPlaybackActive=false // controlled latched admission; this host isolates retire behavior
 var rateReturn=RateReturn(),listenedMs=0.0,isPlaying=true,blend=(done:nil as Int?,traceActive:false)
 var traceDeckA=0, traceReleased=[false,false],jobs=[Job]()
 var blendDecks=[ObjectIdentifier:BlendPlayerDeck]()
 func after(_ sec:Double,_ f:@escaping @MainActor ()->Void)->BlendTimer{let j=Job(sec,f);jobs.append(j);return j}
 func now()->Double{0}
 func advance(to next:Preload){currentItem=next.item;loadToken+=1;currentTrace=Attempt(id:loadToken,generation:loadToken)}
 func refreshHeldDeckRate(){};func updateFades(){};func preloadTargetMatches(_ p:Int,ref:String)->Bool{true}
 func finishPlay(skipped:Bool){};func outputSnapshot(_ s:StaticString){};func blendEvent(_ s:String,_ info:String){}
 func recordFlight(_ trace:Attempt,_ phase:Phase,item:AVPlayerItem,deck:BlendPlayerDeck,hls:Bool,oldOp:Int){}
 func seed(local:Bool=true)->(BlendPlayerDeck,BlendPlayerDeck){
   let a=AVPlayerItem(),b=AVPlayerItem(local),A=BlendPlayerDeck(a,player),B=BlendPlayerDeck(b,standby)
   currentItem=a;player.currentItem=a;standby.currentItem=b;preloaded=Preload(item:b)
   blendDecks[ObjectIdentifier(a)]=A;blendDecks[ObjectIdentifier(b)]=B
   return(A,B)
 }
"""
swift+='\n'.join(methods)+'\n'+extra+'\n}\n'
swift+=r"""
@main enum Test {
 @MainActor static func main(){
 var n=0
 func ok(_ test:Bool,_ msg:String){n+=1;if !test{print("FAIL: \(msg)");exit(1)}}
 func transfer(_ e:Host,_ b:BlendPlayerDeck){var accepted=false;e.promote(b,listenedMs:2400){accepted=true};ok(accepted && e.currentItem===b.item,"real host promo accepted B")}
 let pending=Host(),(_,candidate)=pending.seed(), alias=BlendPlayerDeck(candidate.item,candidate.player)
 pending.release(alias)
 ok(pending.preloaded?.item===candidate.item && candidate.isLoaded && alias.stops==0,"stale wrapper cannot release the next owner's preload")
 var wrong=false
 pending.promote(alias,listenedMs:1){wrong=true}
 ok(!wrong && pending.currentItem !== candidate.item,"stale wrapper cannot promote another owner's preload")
 transfer(pending,candidate)
 let e=Host(),(a,b)=e.seed();transfer(e,b);e.release(a)
 ok(a.player.currentItem===a.item && a.player.pauses==0 && a.player.volume==0,"old A parked instead of immediate teardown")
 ok(e.jobs.map(\.at)==[0.75,2],"separate pause and detach times")
 e.jobs[0].f();ok(a.player.pauses==1 && a.player.removes==0,"pause only");e.release(a)
 e.jobs[1].f();ok(a.player.removes==1 && e.blendDecks[ObjectIdentifier(a.item)]==nil,"remove exactly once")
 ok(e.active==1 && e.currentItem===b.item && b.player.pauses==0 && b.player.volume==1 && b.player.rate==1,"B untouched")
 e.release(a)
 ok(a.player.removes==1 && a.player.pauses==1,"duplicate release after detach is inert")
 e.release(b)
 ok(b.stops==0 && e.blendDecks[ObjectIdentifier(b.item)]===b,"late release cannot reset the live DSP or remove B")
 let stale=BlendPlayerDeck(b.item,b.player)
 e.release(stale)
 ok(stale.stops==0 && e.blendDecks[ObjectIdentifier(b.item)]===b,"stale wrapper cannot remove live registration")
 for variant in ["remote","inRoom","hls","roomJoined","legacy"]{
   let h=Host(),(a,b)=h.seed(local:variant != "remote");UserDefaults.standard.legacy=variant == "legacy"
   SonarDeep.amDev=true;h.inRoom=variant=="inRoom";b.hls=variant=="hls"
   transfer(h,b);if variant=="roomJoined"{h.inRoom=true};h.release(a)
   ok(h.jobs.isEmpty && a.player.removes==1 && b.player.volume==1,"legacy path: \(variant)")
 }
 let ordinary=Host(),(ordinaryA,ordinaryB)=ordinary.seed()
 SonarDeep.amDev=false;UserDefaults.standard.legacy=true
 transfer(ordinary,ordinaryB);ordinary.release(ordinaryA)
 ok(ordinary.jobs.count==2 && ordinaryA.player.removes==0,"ordinary account ignores legacy Dev override")
 ordinary.cut()
 SonarDeep.amDev=true;UserDefaults.standard.legacy=false
 let f=Host(),(fa,fb)=f.seed();fa.item.position=Clock(seconds:11.85);transfer(f,fb);f.release(fa)
 ok(fa.player.pauses==1 && fa.player.removes==0 && f.jobs.map(\.at)==[2],"near EOF pauses immediately; native teardown isolated")
 f.cut();let c=AVPlayerItem();fa.player.currentItem=c;fa.player.volume=0.39;fa.player.rate=1
 f.jobs.forEach{$0.f()};ok(fa.player.currentItem===c && fa.player.volume==0.39 && fa.player.pauses==1 && fa.player.removes==1,"forced flush and stale callback preserve next owner")
 let g=Host(),(ga,gb)=g.seed();transfer(g,gb);g.release(ga);ga.player.currentItem=c
 ga.player.volume=0.39;g.jobs.reversed().forEach{$0.f()}
 ok(ga.player.currentItem===c && ga.player.volume==0.39 && ga.player.pauses==0 && ga.player.removes==0,"reused slot guard even when cancellation is late")
 let q=Host(),(qa,qb)=q.seed();transfer(q,qb);q.release(qa)
 let nextNative=AVPlayerItem();qb.player.currentItem=nextNative
 q.cut()
 ok(qa.player.currentItem==nil && qa.player.pauses==1 && qa.player.removes==1 && qb.player.currentItem===nextNative,
    "synchronous drain survives native advancement of the active queue without touching new owner")
 q.jobs.forEach{$0.f()}
 ok(qb.player.currentItem===nextNative && qb.player.pauses==0 && qa.player.removes==1,"stale jobs after native advance")
 let j=Host(),(ja,jb)=j.seed();transfer(j,jb);ja.player.currentItem=nil;j.release(ja)
 ok(j.jobs.isEmpty && ja.player.removes==0 && jb.player.pauses==0,"natural EOF before eligibility never schedules stale operation")
 ok(Journal.shared.events.contains("retire.legacy") && Journal.shared.events.contains("retire.armed") && Journal.shared.events.contains("retire.park") && Journal.shared.events.contains("retire.ineligible"),"exportable measured phase labels")
 // This fixture also exercises the new promotion guard, without touching the old-slot retire path.
 SERIAL_REJECTION_CHECK
 print("\(n)/\(n) real promote/release + virtual AVQueuePlayer cases")
 }}
"""
swift=swift.replace("SERIAL_REJECTION_CHECK", r"""
 let guarded=Host(),(ga0,gb0)=guarded.seed();guarded.serialPlaybackActive=true
 var serialAccepted=false;guarded.promote(gb0,listenedMs:1){serialAccepted=true}
 ok(!serialAccepted && guarded.currentItem===ga0.item && guarded.preloaded?.item===gb0.item && guarded.jobs.isEmpty,"serial owner rejects unexpected promotion without teardown")
""" if "guard !serialPlaybackActive, let next = preloaded" in src else "")
with tempfile.TemporaryDirectory() as d:
    p=Path(d)/'main.swift';p.write_text(swift)
    command=[os.environ.get("SWIFTC","swiftc"),"-swift-version","6","-parse-as-library",str(p)]
    if helper.exists(): command.append(str(helper))
    exe=str(Path(d)/'run')
    subprocess.run(command+['-o',exe],check=True)
    subprocess.run([exe],check=True)
