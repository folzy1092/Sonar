#!/usr/bin/env python3
"""Run the real iOS DJ host promote/release bodies with observable item/slot doubles.
Pass another checkout as argv[1] for before/after. Not an AVFoundation or acoustic test.
"""
from pathlib import Path
import tempfile, subprocess, os, sys
root = Path(__file__).resolve().parents[2]
# --compare читает только файлы Playback из Git, не меняет ветки и не запускает старые сборки.
if sys.argv[1:] == ["--compare"]:
    for label, commit in (("1492", "fc9ab0ab0b49de7949085e219ff411de0f77c5d4"),
                          ("1533", "e5bbf310c7c15fc6f9818ffa60bed62024cd7590"),
                          ("2118", "7a46444183faa7a0af089c2ed13d1d3c848af704")):
        print(f"=== {label} {commit} ===", flush=True)
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)/"ios/Sonar/Playback"
            directory.mkdir(parents=True)
            files = ["PlaybackEngine.swift"]
            if label == "2118":
                files.append("PlaybackStagedRetire.swift")
            for name in files:
                (directory/name).write_bytes(subprocess.check_output(
                    ["git", "show", f"{commit}:ios/Sonar/Playback/{name}"], cwd=root))
            subprocess.run([sys.executable, __file__, d], check=True)
    print("=== working tree ===", flush=True)
    sys.argv = sys.argv[:1]
baseline = len(sys.argv)>1
playback = (Path(sys.argv[1]).resolve() if baseline else root) / "ios/Sonar/Playback"
src = (playback / "PlaybackEngine.swift").read_text()
def member(needle):
    start=src.index(needle)
    return src[start:src.index("\n    }",start)+6]
if not baseline:
    deck = (playback / "BlendPlayerDeck.swift").read_text()
    prime = deck[deck.index("    func primeStandby()"):deck.index("    func pause()")]
    assert prime.index("player.volume = 0") < prime.index("player.playImmediately")
    assert prime.index("6_000_000") < prime.index("player.pause()") < prime.index("player.volume = gain")
    assert "guard ownsCurrentItem else" in prime and "renderGate.reset()" in prime
    load = member("func load(_ ref:")
    assert load.index("AudioTap.attach") < load.index("await deck.primeStandby()") < load.index("await item.seek")
    assert "self.routeTrace.generation == route" in load
    assert "bluetoothA2DP" in load and "blend.airpods_prime" in load

methods=[member(s) for s in ("func promote(_ deck:","func release(_ deck:")]
helper=playback/"PlaybackStagedRetire.swift"
staged = baseline and helper.exists()
if baseline:
    load=member("func load(_ ref:")
    install=load[load.index("let standby = self.standby"):load.index("self.preloaded = Preloaded")]
    methods.append("func installBlendStandby(_ item: AVPlayerItem,gain:Double)->AVQueuePlayer {\n"
                   + install + load.split("deck.baseGain = Loudness.gain",1)[1].split("\n",1)[1]
                   .split("Journal.shared.trace",1)[0].split("done(deck)",1)[0].replace("deck.baseGain","gain")+"return standby\n}")
    if not staged:
        # В 1492 и 1533 нет обратного вызова принятия. Определяем его по смене текущего item.
        methods.append("""func promote(_ d:any BlendDeckControl,listenedMs:Double,accepted:()->Void) {
            let before=currentItem
            promote(d,listenedMs:listenedMs)
            if currentItem !== before { accepted() }
        }""")
if staged:
    methods += [member(s) for s in ("private func stageOldDeckIfOwned(","private func closeStagedRetire(",
                                   "private func preloadTargetMatches(")]
    methods.append("""let stagedRetire = PlaybackStagedRetire<BlendPlayerDeck>()
var stagedPair:(old:AVPlayerItem,live:AVPlayerItem,generation:Int)?""")
elif not baseline:
    methods += [member("private func blendOwner("), member("private func installBlendStandby("),
                member("private func preloadTargetMatches("), member("private func failedBlendPeer("),
                member("private func editionCurrent(")]
    assert src.count("if self?.failedBlendPeer(id) == true") == 2
    assert "_ = self?.failedBlendPeer(ObjectIdentifier(item))" in src
swift=r"""
import Foundation
@MainActor protocol BlendTimer: AnyObject {func cancel()}
@MainActor final class Job:BlendTimer {
 let at:Double,f:@MainActor ()->Void; var cancelled=false
 init(_ n:Double,_ f:@escaping @MainActor ()->Void){at=n;self.f=f}
 func cancel(){cancelled=true}
}
@MainActor final class UserDefaults {static let standard=UserDefaults();var legacy=false
 var censor=false
 func bool(forKey k:String)->Bool {k=="service.yandex.censor_tracks" ? censor : k=="diag.legacyDeckRetire" && legacy}}
@MainActor enum OfflineFlag {static var isOn=false}
@MainActor enum SonarDeep {static var amDev=true}
struct AVURLAsset {let url:URL}
struct Clock {var seconds:Double}
@MainActor final class AVPlayerItem {
 let asset:Any; var duration=Clock(seconds:12),position=Clock(seconds:5)
 init(_ local:Bool=true){asset=AVURLAsset(url:local ? URL(fileURLWithPath:"/fixture.wav") : URL(string:"https://example.invalid/fixture")!)}
 func currentTime()->Clock{position}
}
@MainActor final class AVQueuePlayer {
 var currentItem:AVPlayerItem?; var volume:Float=1 {didSet {writes.append("volume")}}
 var rate:Float=0, pauses=0,removes=0, writes=[String](), insertedAt:Float?, detachedObserver=false
 func insert(_ i:AVPlayerItem,after:AVPlayerItem?){precondition(currentItem==nil);currentItem=i;insertedAt=volume}
 func removeTimeObserver(_ token:Int){detachedObserver=true}
 func removeAllItems(){currentItem=nil}
 func items()->[AVPlayerItem]{[currentItem].compactMap{$0}}
 func pause(){pauses+=1;rate=0;writes.append("pause")}
 func remove(_ i:AVPlayerItem){precondition(i===currentItem);removes+=1;currentItem=nil;writes.append("detach")}
}
@MainActor protocol BlendDeckControl:AnyObject{}
@MainActor final class BlendPlayerDeck:BlendDeckControl {
 let item:AVPlayerItem,player:AVQueuePlayer;var hls=false;let dsp=1
 init(_ i:AVPlayerItem,_ p:AVQueuePlayer){item=i;player=p}
 var rate:Double{Double(player.rate)}
 var isLoaded:Bool{player.currentItem===item}
 var stops=0;func stop(cancelPendingPositioning:Bool=false){stops+=1;player.writes.append("stop")}
}
struct Attempt {let id:Int,generation:Int}
struct Field {init(_ k:StaticString,_ n:Int){};init(_ k:StaticString,_ n:Bool){}}
@MainActor final class Journal {static let shared=Journal();var events=[String]()
 func trace(_ a:Attempt,_ event:StaticString,_ f:[Field]=[]){events.append("\(event)")}}
enum PlaybackFlight {static func ms(_ s:Double)->Int{ s.isFinite ? Int(s*1000) : -1 }}
struct PlayerRateDeck {let player:AVQueuePlayer,item:AVPlayerItem,dsp:Int?;var ownsSelection:@MainActor ()->Bool={true}}
enum Phase {case retiring}
@MainActor final class Ratings {static let shared=Ratings();func open(_ s:Int){};func blendDone(_ s:Int){}}
typealias BlendRatings=Ratings;typealias TelemetryLive=Ratings
final class RateReturn{var current:PlayerRateDeck?;func promoted(_ d:PlayerRateDeck,heard:Float){current=d}}
struct Preload {var slot=1;var forBlend=true,onStandby=true,pos=1,ref="test";let item:AVPlayerItem;var blendOwner:PlaybackLegacyOwnership.Handoff?;var editionStamp:EditionStamp?=nil}
@MainActor final class Blend {
 enum BlendPhase {case idle,planned,prerolling,running,promoting,fallback}
 var phase=BlendPhase.idle
 var isActive:Bool {phase == .running || phase == .promoting}
 var done:Int?=nil,traceActive=false,generation=1
 var failures=[ObjectIdentifier]()
 func onDeckError(_ deck:BlendPlayerDeck)->Bool{failures.append(ObjectIdentifier(deck.item));return true}
}
@MainActor final class Host {
 var editionPreferenceRevision:UInt64=0
 var visiblePlayback=true
 func sendFailure(_ id:ObjectIdentifier)->Bool{failedBlendPeer(id)}
 func promoteRender(_ d:any BlendDeckControl,listened:Double,accepted:()->Void)->Bool{false}
 func recordRoute(_ stage:StaticString,_ extra:[Field]=[],priority:Int=1){};func armHandoffRouteProbe(_ trace:Attempt,item:AVPlayerItem){}
 func recordRelease(_ deck: BlendPlayerDeck, slot: Int) {}
 var probes=0
 func testBluetoothHandoff() {
   precondition(standby.currentItem == nil && player.currentItem === currentItem)
   probes += 1
 }
 func releaseRender(_ d:any BlendDeckControl)->Bool{false}
 var decks=[AVQueuePlayer(),AVQueuePlayer()]
 struct Control { func cancel(){} }
 var timeObservers=[0:0,1:1],timeControls=[0:Control(),1:Control()]
 func observePlayer(at index:Int){timeObservers[index]=index;timeControls[index]=Control()}
 var legacySelection:PlaybackLegacyOwnership.Selection? {
   .init(generation:loadToken,slot:active,queue:queue,trackIndex:order[pos],ref:"test")
 }
 struct Track { let ref = "test" }
 let tracks = Array(repeating: Track(), count: 4)
 var loopMode = RepeatMode.off
 var pos=0,queue=12,order=[0,1,2,3],holdsOfflineStop=false
 struct Sleep {var isEndOfTrack=true}
 var sleep:Sleep?
 let sessionActivation=PlaybackSessionActivation()
 var active=0, loadToken=1; var player:AVQueuePlayer{decks[active]};var standby:AVQueuePlayer{decks[1-active]}
 func playlistAllows(_ slot:Int)->Bool{ true }
 var currentItem:AVPlayerItem?,flightOldItem:AVPlayerItem?,flightNextItem:AVPlayerItem?
 var preloaded:Preload?, preloadStatus:Int?=nil, flightOldHLS=false,isHLS=false,inRoom=false,flightOldOp=0
 var loadIntent=(autoplay:true,id:1),currentTrace:Attempt?=Attempt(id:1,generation:1),blendPromoted=false
 var rateReturn=RateReturn(),listenedMs=0.0,isPlaying=true,blend=Blend()
 var intervals = ListeningIntervals()
 var traceDeckA=0, traceReleased=[false,false],jobs=[Job]()
 var blendDecks=[ObjectIdentifier:BlendPlayerDeck]()
 func after(_ sec:Double,_ f:@escaping @MainActor ()->Void)->BlendTimer{let j=Job(sec,f);jobs.append(j);return j}
 func now()->Double{0}
 func advance(to next:Preload){pos=next.pos;isHLS=false;currentItem=next.item;loadToken+=1;currentTrace=Attempt(id:loadToken,generation:loadToken)}
 func refreshHeldDeckRate(){};func updateFades(){}
 func finishPlay(skipped:Bool){};func outputSnapshot(_ s:StaticString){};func blendEvent(_ s:String,_ info:String){}
 func recordFlight(_ trace:Attempt,_ phase:Phase,item:AVPlayerItem,deck:BlendPlayerDeck,hls:Bool,oldOp:Int){}
 func seed(_ index:Int,hls:Bool)->BlendPlayerDeck{
   active=index;isHLS=hls
   let item=AVPlayerItem(!hls),a=BlendPlayerDeck(item,player)
   currentItem=item;player.currentItem=item;player.rate=1;a.hls=hls
   blendDecks[ObjectIdentifier(item)]=a
   return a
 }
 func cue(_ gain:Double=1)->BlendPlayerDeck{
   let item=AVPlayerItem(),p=installBlendStandby(item,gain:gain)
   var row=Preload(pos:QueueMath.nextPos(pos,length:order.count,repeat:loopMode,manual:false)!,item:item)
   // OWNER
   row.slot = order[row.pos]
   preloaded=row
   let b=BlendPlayerDeck(item,p)
   blendDecks[ObjectIdentifier(item)]=b
   p.rate=1;p.writes=[]
   return b
 }
"""
if baseline:
    methods.append('func failedBlendPeer(_ id:ObjectIdentifier?)->Bool{false}')
else:
    swift=swift.replace('// OWNER','row.blendOwner=blendOwner(at:row.pos)')
    methods.append('func matchesCue()->Bool{guard let next=preloaded else{return false};return preloadTargetMatches(next.pos,ref:next.ref)}')
# Use the actual stamp contract, not a permissive dummy predicate.
edit=(root/'ios/Sonar/Core/Providers/YandexEditions.swift').read_text()
start=edit.index('    struct PreferenceStamp:')
stamp=edit[start:edit.index('\n    }',start)+6]
swift=swift.replace('struct Preload {','enum YandexEditions {\n'+stamp+'\n}\ntypealias EditionStamp=YandexEditions.PreferenceStamp\nstruct Preload {')
swift+='\n'.join(methods)+'\n}\n'
swift+=r"""
@main enum Test {
 @MainActor static func main(){
 let baseline=CommandLine.arguments.contains("--baseline")
 let staged=CommandLine.arguments.contains("--staged")
 var n=0
 func ok(_ test:Bool,_ msg:String){n+=1;precondition(test,msg)}
 func transfer(_ e:Host,_ b:BlendPlayerDeck){
   var accepted=false
   e.promote(b,listenedMs:9504){accepted=true}
   if !baseline {
     ok(e.intervals.spans.count == 1 && abs(e.intervals.spans[0].end.timeIntervalSince(e.intervals.spans[0].start) - 9.504) < 0.001, "heard part of B")
   }
   ok(accepted && e.currentItem===b.item && e.player===b.player,"take over exactly this rolling B")
 }
 if !baseline {
   for slot in 0...1 {
     let host=Host(), old=host.seed(slot,hls:false), incoming=host.cue()
     host.traceDeckA=slot
     host.blend.traceActive=true
     transfer(host,incoming)
     ok(host.probes==0,"no probe during promotion")
     host.release(old)
     host.release(old)
     ok(host.probes==1,"one probe after old item removal")
   }
   // EDITION_CASES
   for slot in 0...1 {
     for emptied in [false,true] {
       let e=Host(), a=e.seed(slot,hls:false), b=e.cue()
       let id=ObjectIdentifier(b.item)
       if emptied { e.standby.currentItem=nil }
       ok(!e.sendFailure(ObjectIdentifier(a.item)), "EOF of A is handled by queue")
       ok(e.sendFailure(id) && e.blend.failures==[id], "only staged B reaches controller")
       e.standby.currentItem=AVPlayerItem()
       ok(!e.sendFailure(id) && e.blend.failures==[id], "reused standby slot is not B")
       e.standby.currentItem=b.item
       e.preloaded?.forBlend=false
       ok(!e.sendFailure(id), "ordinary preload is not a Blend error")
       e.preloaded?.forBlend=true
       e.currentItem=b.item
       ok(!e.sendFailure(id), "accepted peer belongs to current-item recovery")
       ok(a.player.rate==1 && a.player.pauses==0, "A remains live")
     }
   }
 }
 for slot in 0...1 {
   for hls in [true,false] {
     let e=Host()
     e.loadToken=2
     let first=e.seed(slot,hls:hls), second=e.cue(0.73)
     if hls {first.player.volume=0} // outgoing HLS envelope reached silence
     transfer(e,second)
     e.release(first)
     e.jobs.forEach{$0.f()};e.jobs=[]
     ok(e.pos==1 && e.active==1-slot && second.player.volume==0.73 && second.player.writes.isEmpty,"HLS or local to normalized file")
     let third=e.cue()
     ok((third.player===first.player)==baseline,"physical reuse of the first slot")
     ok(third.player.insertedAt==(baseline ? 0:1),"native gain when item is attached")
     if !baseline {ok(first.player.detachedObserver,"periodic token removed on the player that issued it")}
     third.item.position=Clock(seconds:9.504)
     second.item.duration=Clock(seconds:76.80);second.item.position=Clock(seconds:75.566)
     second.player.writes=[]
     transfer(e,third)
     ok(e.pos==2 && e.active==slot && e.loadToken==4,"second handoff in same queue and slots")
     e.release(second) // controller's release after the natural curve / tail
     // TRIAL01. Запускаем таймеры, которые поставил сам хост, к отметкам после передачи.
     let parked=second.player.writes
     if staged {
       ok(e.jobs.map(\.at)==[0.75,2] && second.player.rate==1 && second.player.volume==0,"2118 park before timers")

     } else {
       ok(e.jobs.isEmpty && second.player.writes==["pause","stop","detach"],"retire after fade in one pass")
     }
     var timeline = ["421=\(parked)"]
     for ms in [1174,2427,23135] {
       let before=second.player.writes.count
       for job in e.jobs where !job.cancelled && 421+Int(job.at*1000)<=ms {job.cancel();job.f()}
       let delta=Array(second.player.writes.dropFirst(before))
       let want = !staged || ms==23135 ? [] : (ms==1174 ? ["pause"] : ["stop","detach"])
       ok(delta==want && third.player.writes.isEmpty,"unexpected command at \(ms) ms")
       timeline.append("\(ms)=\(delta)")
     }
     ok(second.player.removes==1 && second.stops==1,"one teardown")
     if !baseline || staged {e.release(first);e.release(second)}
     // Сравнить реакцию на отложенный release уже принятой деки. В 1492 и 1533 сбрасывался её DSP.
     e.release(third)
     if baseline && !staged {
       ok(third.stops==1 && third.player.writes==["stop"],"1492/1533 release resets the live DSP")
     } else {
     ok(e.player.currentItem===third.item && third.player.rate==1 && third.player.volume==1 && third.player.writes.isEmpty,
        "stale and duplicate releases leave B alone")
     ok(third.item.position.seconds==9.504 && third.stops==0 && e.blendDecks[ObjectIdentifier(third.item)]===third,"no implicit seek or live DSP reset")
     }
     print("slot \(slot), HLS=\(hls), reused=\(third.player===first.player), insertGain=\(third.player.insertedAt!), old(ms)=\(timeline), lateReleaseLive=\(third.player.writes)")
   }
 }
 for change in ["plan","generation","queue","sameRef","logical","native","interruption","sleep","offline","pause","wrapper","slot"] {
     let e=Host(),a=e.seed(0,hls:false),b=e.cue()
     let alias=BlendPlayerDeck(b.item,b.player)
     if !baseline {
       e.release(alias)
       ok(e.preloaded?.item===b.item && alias.stops==0,"stale wrapper cannot clear B")
     }
     switch change {
     case "plan":e.blend.generation+=1
     case "generation":e.loadToken+=1
     case "queue":e.queue+=1
     case "sameRef":e.order.swapAt(1,2)
     case "logical":e.currentItem=AVPlayerItem()
     case "native":e.player.currentItem=AVPlayerItem()
     case "interruption":e.sessionActivation.beganInterruption()
     case "sleep":e.sleep=Host.Sleep()
     case "offline":e.holdsOfflineStop=true
     case "pause":e.loadIntent.autoplay=false
     case "slot":e.active=1
     default:break
     }
     var accepted=false
     e.promote(change=="wrapper" ? alias:b,listenedMs:1){accepted=true}
     let expected = baseline && (!staged || !["pause","wrapper","slot"].contains(change))
     ok(accepted==expected && e.pos==(expected ? 1:0) && a.player.pauses==0 && b.player.writes.isEmpty,"stale \(change)")
     print("promote: \(change) -> \(accepted ? "accepted" : "skipped")")
   }
 if !baseline {
   for slot in 0...1 {
     for edit in ["move", "remove", "replace", "one", "all", "wrap", "unrelated", "manual"] {
       let e=Host()
       if edit=="wrap" { e.pos=3; e.loopMode = .all }
       let a=e.seed(slot,hls:false), b=e.cue()
       let before=e.pos, target=e.preloaded!.pos, next=e.order[target]
       switch edit {
       case "move": e.order=QueueMath.moveUpcoming(order:e.order,pos:e.pos,offset:1,toEnd:false)
       case "remove": e.order=QueueMath.removeUpcoming(order:e.order,pos:e.pos,offset:0)
       case "replace": e.queue+=1
       case "one": e.loopMode = .one
       case "all": e.loopMode = .all
       case "unrelated": e.order=QueueMath.removeUpcoming(order:e.order,pos:e.pos,offset:2)
       case "manual": e.loadToken+=1
       default: break
       }
       let valid=["wrap","all","unrelated"].contains(edit)
       var accepted=false
       e.promote(b,listenedMs:0){accepted=true}
       ok(accepted == valid && e.pos == (valid ? target : before), "queue edit: \(edit)")
       if valid {
         ok(e.order[e.pos]==next && e.player.currentItem===b.item,"same occurrence kept")
       } else {
         e.release(b)
         ok(e.player.currentItem===a.item && a.player.rate==1 && a.player.pauses==0,"old occurrence rejected")
       }
     }
   }
   print("queue: 8 changes × 2 slots, identical refs")
   let e=Host(),a=e.seed(1,hls:false),b=e.cue()
   a.player.currentItem=nil
   transfer(e,b);e.release(a)
   ok(a.player.pauses==0 && b.player.writes.isEmpty && e.jobs.isEmpty,"natural EOF before release")
   let f=Host(),fa=f.seed(0,hls:false),fb=f.cue()
   transfer(f,fb)
   let rate=f.rateReturn.current!
   ok(rate.ownsSelection(),"rate belongs to promoted B")
   f.loadToken+=1
   ok(!rate.ownsSelection(),"old return loses its generation even on the same item")
   let c=AVPlayerItem();fa.player.currentItem=c;fa.player.volume=0.39
   f.release(fa)
   ok(fa.player.currentItem===c && fa.player.pauses==0 && fa.player.volume==0.39,"new owner of old slot untouched")
 }
 print("\(n) command checks passed, physical sound unknown")
 }}
"""

if not baseline:
    swift=swift.replace('   // EDITION_CASES',r"""
   // Stale policy must reject a prepared B, but never interrupt an audible handoff.
   let policy=Host(); _=policy.seed(0,hls:false); _=policy.cue()
   for phase in [Blend.BlendPhase.idle,.planned,.prerolling,.running,.promoting,.fallback] {
     policy.blend.phase=phase
     UserDefaults.standard.censor=false; OfflineFlag.isOn=false; policy.editionPreferenceRevision=7
     policy.preloaded?.editionStamp = .init(censor:false,revision:7)
     ok(policy.matchesCue(),"current edition in \(phase)")
     let audible=phase == .running || phase == .promoting
     UserDefaults.standard.censor=true
     ok(policy.matchesCue()==audible,"changed edition in \(phase)")
     UserDefaults.standard.censor=false; policy.editionPreferenceRevision=8
     ok(policy.matchesCue()==audible,"returned value with stale revision in \(phase)")
     OfflineFlag.isOn=true
     ok(policy.matchesCue(),"offline local edition in \(phase)")
     policy.preloaded?.editionStamp=nil; OfflineFlag.isOn=false
     ok(policy.matchesCue(),"unaffected provider in \(phase)")
   }
""")

with tempfile.TemporaryDirectory() as d:
    p=Path(d)/'main.swift';p.write_text(swift)
    command=[os.environ.get("SWIFTC","swiftc"),"-swift-version","6","-parse-as-library",str(p)]
    command.extend(str(root/"ios/Sonar/Playback"/f) for f in ("PlaybackLegacyOwnership.swift","PlaybackSessionActivation.swift","Queue.swift"))
    command.append(str(root/"ios/Sonar/Core/Stats/ListeningIntervals.swift"))
    if staged: command.append(str(helper))
    exe=str(Path(d)/'run')
    subprocess.run(command+['-o',exe],check=True)
    subprocess.run([exe]+(["--baseline"] if baseline else [])+(["--staged"] if staged else []),check=True,timeout=30)
