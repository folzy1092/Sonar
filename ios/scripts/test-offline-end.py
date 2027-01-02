#!/usr/bin/env python3
"""Regression: run the production iOS end/next/tick/offline dispatch with controlled media callbacks.

Requires Python 3 and swiftc on PATH; no downloads, device or account. Resolves an AV item by identity,
models AVQueuePlayer clearing its slot before the notification, and does not simulate acoustic output.
Usage: python3 ios/scripts/test-offline-end.py [checkout]   (use a baseline checkout for red-to-green)
"""
from pathlib import Path
import shutil, subprocess, sys, tempfile

r = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
swiftc = shutil.which("swiftc")
if not swiftc:
    sys.exit("swiftc not found on PATH")
scratch = tempfile.TemporaryDirectory(prefix="sonar-offline-end-")
o = Path(scratch.name)
s=(r/'ios/Sonar/Playback/PlaybackEngine.swift').read_text()
q=(r/'ios/Sonar/Core/Offline/OfflineFilter.swift').read_text().split('enum OfflineQueue {',1)[1].split('/// Предложить',1)[0]
q='enum OfflineQueue {'+q
names=['    func release(_ deck: any BlendDeckControl)', '    private func seekWatchingOutput(', '    func offlineChanged()', '    private func tick(', '    private func itemEnded(', '    func next()', '    func resume()', '    private func interrupted(']
render_access = r/'ios/Sonar/Playback/PlaybackRenderAccess.swift'
if '    func suspendForRemoteControl()' in s:
    names.append('    func suspendForRemoteControl()')
if 'private func returnEndedItem()' in s:
    names.append('    private func returnEndedItem()')
if 'private func keepLyricLoop(' in s:
    names.append('    private func keepLyricLoop(')
methods=[]
for name in names:
    start=s.index(name); end=s.index('\n    }',start)+6; methods.append(s[start:end])
# Адаптеры имитируют уведомления. Решения о паузе, маршруте и возврате берём из движка.
route=s.split("AVAudioSession.routeChangeNotification",1)[1].split("MainActor.assumeIsolated {",1)[1].split('\n            }',1)[0]
methods.append('''func route(_ reason:AVAudioSession.RouteChangeReason?,previous:String="A2DP"){
let handler = { [weak self] in
''' + route + '''
}
handler()
}''')
for signature in ('    func renderRouteChanged(', '    func pause()'):
    start=s.index(signature)
    methods.append(s[start:s.index('\n    }',start)+6].replace('func pause()', 'func pauseEngine()'))
if '    func currentRouteIsPrivate()' in s:
    start=s.index('    func currentRouteIsPrivate()')
    methods.append(s[start:s.index('\n    }',start)+6])
output=(r/'ios/Sonar/Playback/RenderOutput.swift').read_text()
start=output.index('    enum Action {')
action=output[start:output.index('\n    }',output.index('    static func routeAction(',start))+6]
# Including the queued guard: the old logical item can still outlive its native slot.
attach=s.split("private func attach(_ item:",1)[1]
gate=attach.split('MainActor.assumeIsolated {',1)[1].split('if let trace =',1)[0]
deck=(r/'ios/Sonar/Playback/BlendPlayerDeck.swift').read_text()
start=deck.index('    private func cueIsCurrent(')
methods.append(deck[start:deck.index('\n    }',start)+6])
failed=s.split('case .failed:',1)[1].split('                    default:',1)[0]
methods.append('''func emitStatus(_ item: Item, status:Status) {
 let deliver = { [weak self, weak item] in
''' + gate + '''
 if status == .readyToPlay { self.readies += 1; return }
''' + failed + '''
 }
 deliver()
}
func emitFailure(_ item:Item) {item.status = .failed;emitStatus(item,status:.failed)}
''')
# Run the queued AV time-control observer with controlled delivered vs live statuses.
sink=s.split('timeControls[index] = deck.publisher(', 1)[1].split('.sink { [weak self, weak deck] status in', 1)[1].split('\n            }', 1)[0]
methods.append('func emitControl(_ status: Control, slot index:Int=0, sender:Deck?=nil) { let deck = sender ?? player; let handler = { [weak self, weak deck] in\n'+sink+'\n}; handler() }')
for fn in ['    private func rememberPrimaryAtHandoff()', '    private func newLoadIntent(', '    private func finishOfflineStop()', '    private func parkLateNaturalEnd()', '    private func resumeParkedNaturalEnd()']:
    if fn in s:
       start=s.index(fn); end=s.index('\n    }',start)+6; methods.append(s[start:end])
for name in ['    @ObservationIgnored private var offlineStop:', '    private var holdsOfflineStop:']:
    if name in s:
       start=s.index(name)
       end=s.index('\n',start) if 'Ignored' in name else s.index('\n    }',start)+6
       methods.append(s[start:end].replace('@ObservationIgnored ',''))
# Exercise the exact ownership sampling point from the non-restarting promotion's advance(to:).
advance=s[s.index('    private func advance(to next:'):].split('\n    }',1)[0]
handoff='rememberPrimaryAtHandoff()' if 'rememberPrimaryAtHandoff()' in advance else '()'
load=s[s.index('    private func load(autoplay:'):].split('\n    }',1)[0]
beginLoad=load.split('let token = loadToken',1)[1].split('if !fresh',1)[0].strip()
# New preparation snapshots must be sampled by the same extracted load path.
# Historical checkouts without edition ownership retain their original fixture.
edition_support = 'let edition = editionStamp(for: track.ref)' in beginLoad
edition_types = edition_fields = edition_checks = ''
if edition_support:
    edit=(r/'ios/Sonar/Core/Providers/YandexEditions.swift').read_text()
    start=edit.index('    struct PreferenceStamp:')
    stamp=edit[start:edit.index('\n    }',start)+6]
    edition_types='enum YandexEditions {\n'+stamp+'\n}\ntypealias EditionStamp=YandexEditions.PreferenceStamp\n'+r'''
@MainActor final class UserDefaults {static let standard=UserDefaults();var censor=false
 func bool(forKey key:String)->Bool {key=="service.yandex.censor_tracks" && censor}}
'''
    edition_fields=r'''
 var editionPreferenceRevision:UInt64=0
 var capturedEdition:EditionStamp?
 func isCapturedEditionCurrent()->Bool {editionCurrent(capturedEdition)}
'''
    for name in ('    private func editionStamp(for ref:', '    private func editionCurrent('):
        start=s.index(name);methods.append(s[start:s.index('\n    }',start)+6])
    beginLoad='let track=current!\n'+beginLoad.replace(
        'let edition = editionStamp(for: track.ref)',
        'let edition = editionStamp(for: track.ref)\n        capturedEdition=edition')
    edition_checks=r'''
   do {
     let previous=OfflineFlag.isOn
     defer {OfflineFlag.isOn=previous;UserDefaults.standard.censor=false}
     OfflineFlag.isOn=false;UserDefaults.standard.censor=false
     let e=Engine();e.tracks[0]=Track(ref:"ym:1");e.editionPreferenceRevision=5
     e.load(autoplay:false)
     test("Yandex load captures exact preference and revision",e.capturedEdition == .init(censor:false,revision:5) && e.isCapturedEditionCurrent())
     UserDefaults.standard.censor=true
     test("preference change revokes old unresolved load",!e.isCapturedEditionCurrent())
     UserDefaults.standard.censor=false;e.editionPreferenceRevision=6
     test("same value but new revision also revokes old load",!e.isCapturedEditionCurrent())
     OfflineFlag.isOn=true
     test("existing offline edition remains eligible",e.isCapturedEditionCurrent())
     e.tracks[0]=Track(ref:"A");e.load(autoplay:false)
     test("other provider has no edition stamp",e.capturedEdition==nil && e.isCapturedEditionCurrent())
   }
'''

swift=r'''
import Foundation
EDITION_TYPES
@MainActor enum OfflineFlag {static var isOn=true}
@MainActor final class BlendAnalysisHub {static let shared=BlendAnalysisHub();func forgetFailures(){};func stopFollowing(){}}
@MainActor final class InstalledBuildAccess {static let shared=InstalledBuildAccess();var permitsUse=true}
@MainActor final class RemoteControl {static let shared=RemoteControl();var isActive=false}
struct Tag { init(_ s:StaticString,_ n:Int){}; init(_ s:StaticString,fixed:StaticString){} }
struct Trace { var generation=0 }
@MainActor final class Journal {
 enum A {case next,play,pause};static let shared=Journal();func action(_ a:A){}
 func trace(_ t:Trace,_ action:StaticString,_ fields:[Tag]=[]){}
}
enum FallbackGate { static func isNetwork(_ e:Error)->Bool { e is URLError } }
enum Control:Int {case paused, waiting, playing}
enum Reason {case evaluatingBufferingRate,toMinimizeStalls,noItemToPlay,other}
@MainActor final class NowPlaying {var calls=0;func update(){calls+=1}}
enum APIClient {static func reason(of:Error)->String {""}}
struct ServiceError:Error {var message=""}
struct APIError:Error {var detail:String?;var message=""}
enum CrashLog {static func warn(_ s:String){}}
struct CMTime {let seconds:Double;static let zero=Self(seconds:0)}
typealias AVPlayerItem = Item
struct Sleep {var isEndOfTrack=false;func isDue(now:Date)->Bool {false}}
struct Track {let ref:String;var durationMs=1000}
enum Phase {case idle,prerolling,promoting}
enum Status {case readyToPlay, failed}
struct AVURLAsset {let url:URL}
@MainActor final class Item {
 var asset:Any?
 var requests=[Double](), callbacks=[@Sendable (Bool)->Void]()
 func seek(to time:CMTime,toleranceBefore:CMTime,toleranceAfter:CMTime,completionHandler:@escaping @Sendable (Bool)->Void){
    precondition(toleranceBefore.seconds==0 && toleranceAfter.seconds==0)
    requests.append(time.seconds)
    callbacks.append(completionHandler)
 }
 var status=Status.readyToPlay;var error:Error?;var seconds=0.0;func currentTime()->CMTime{.init(seconds:seconds)}}
@MainActor final class Deck {var rate=1.0;var volume=Float(1);var currentItem:Item?=Item();var starts=0,pauses=0,defaultRate:Float=1;var timeControlStatus=Control.playing,reasonForWaitingToPlay:Reason?;func removeAllItems(){currentItem=nil};func insert(_ item:Item,after:Item?){currentItem=item};func pause(){pauses+=1;timeControlStatus = .paused};func playImmediately(atRate:Float){starts+=1};func advanceToNextItem(){}}
protocol BlendDeckControl: AnyObject {}
@MainActor final class BlendPlayerDeck: BlendDeckControl {
 let item:Item, player:Deck
 let hls=false
 var stops=0
 init(_ item:Item,_ player:Deck){self.item=item;self.player=player}
 func stop(cancelPendingPositioning:Bool){stops+=1}
}
extension Deck {func remove(_ item:Item){if currentItem === item {currentItem=nil}}}
enum ReleasePhase {case retiring}
@MainActor final class Blend {
 let traceActive=false
    var isActive=false,phase=Phase.idle,finishes=0
    func finishNow(naturalEnd:Bool=false)->Bool {finishes+=1;return true}
    func resume(){};func invalidateHandoff(_ s:String){};func onDeckError(_ d:BlendPlayerDeck)->Bool {false}
    func pause(){};func abort(){isActive=false;phase = .idle}
}
@MainActor struct Pre {var ref="B";var forBlend=false,onStandby=false,withoutOverlap=false,pos=1;var item=Item()}
enum Fades {static func overlapSpan(seconds:Double,outgoing:Double,incoming:Double)->Double{seconds}}
enum Autoplay {static func needsLastCall(left:Int,remaining:Double)->Bool{false};static let retrySec=1.0}
struct Lease {var isActive=false}
struct RateReturn {var routeChanges=0; mutating func routeChanged(){routeChanges+=1};func settle(){};func cancel(){}}
enum AVAudioSession {
 enum InterruptionType {case began,ended}
 enum RouteChangeReason:UInt {case newDeviceAvailable,oldDeviceUnavailable,categoryChange}
 enum Port {case builtInSpeaker,builtInReceiver,bluetoothA2DP,bluetoothLE,bluetoothHFP,headphones,airPlay}
 struct Output {var portType=Port.bluetoothA2DP}
 struct Route {var outputs=[Output()]}
 struct Session {var currentRoute=Route()}
 @MainActor static var ports:[Port] = [.bluetoothA2DP]
 @MainActor static func sharedInstance()->Session{
   Session(currentRoute:Route(outputs:ports.map{Output(portType:$0)}))
 }
}
struct RenderOutput {
 ACTION
 struct Graph{var isRunning=true}
 var engine=Graph()
}
@MainActor enum InterruptionMode {case pause,duck,none;static var selected=Self.none;static func current(_ settings:SettingsStore)->Self{selected}}
struct SettingsStore {static let shared=Self()}
struct BackgroundHold {static let shared=Self();func end(_ counter:inout Int) {counter=0}}
@MainActor final class RoomProbe {
 enum Intent { case next }
 var commands: [Intent] = []
 func transport(_ intent:Intent) { commands.append(intent) }
}
@MainActor final class EqProbe {
 var active = true
 func resetPreview() { active = false }
}
@MainActor final class Engine {
 // Local queue scenarios must never start a network widget.
 final class TestWidget {
   enum State { case ready, failed }
   var state = State.ready
   func play() { preconditionFailure("unexpected widget playback in offline fixture") }
   func pause() {}
   func seek(_ seconds: Double) { preconditionFailure("unexpected widget seek in offline fixture") }
 }
 var soundCloudWidget: TestWidget?
 var lastTick: Double?
 func stopSoundCloudWidget() { soundCloudWidget = nil }
 EDITION_FIELDS
 struct MarkerSeek:Sendable {}
 func finishMarkedSeek(_ mark:MarkerSeek?,finished:Bool){}
 func recordItemSeek(_ ticket:Int,target:CMTime,finished:Bool?){}
 var routeEvents:[String]=[]
 func beginRouteChange(_ reason:AVAudioSession.RouteChangeReason?,previous:String)->Int{
    routeEvents.append("before");return routeEvents.count
 }
 func routeDidChange(_ generation:Int){precondition(generation==routeEvents.count);routeEvents.append("after")}
 func invalidateMarkerRoute(_ reason:StaticString="route_changed"){}
 var roomDeck:(a:Item,frame:Double?,output:Deck)?
 func discardRoomBlend(){roomDeck?.output.pause();roomDeck=nil}
 let equalizer = EqProbe()
 var eqScopeUpdates = 0
 func refreshEqualizerScope() {
    precondition(!equalizer.active)
    eqScopeUpdates += 1
 }
 var finishingPlaylistSlot:Int?
 @discardableResult func refreshPlaylistQueue(continuous:Bool=true)->Bool {true}
 func endPlaylistPass()->Bool {false}
 func preloadTargetMatches(_ target:Int,ref:String)->Bool { order.indices.contains(target) && tracks[order[target]].ref == ref }
 var currentRoom: RoomProbe?
 var rendered:Int?
 var renderRevision=0, output:RenderOutput?, privateRoute=true, renderTail:Int?
 func cancelPlain(){};func rememberRoute(){}
 func noteAudioOutput(reason:String,routeReason:AVAudioSession.RouteChangeReason?,previous:String){}
 func resumeRender(){};func pauseRender(){};func checkRenderInventory(){}
 func revokeRenderAccess(){pause();rendered=nil}
 var order=[0,1,2],tracks=[Track(ref:"A"),Track(ref:"B"),Track(ref:"C")],pos=0,loadToken=0,active=0
 var current:Track?{tracks[order[pos]]};let player=Deck();var decks:[Deck]{[player]};var currentItem:Item?;let blend=Blend()
 var legacySelection:PlaybackLegacyOwnership.Selection?{current.map{.init(generation:loadToken,slot:active,queue:0,trackIndex:order[pos],ref:$0.ref)}}
 var lyricLoopOwner:PlaybackLegacyOwnership.Selection?, lyricLoop:Range<Double>?
 func stopLyricLoop(){lyricLoopOwner=nil;lyricLoop=nil}
 func seek(to:Double, internalLoop:Bool){seeks+=1;position=to}
 var readies=0
 var item:Item { currentItem! }
 var seekToken=1
 func staleCue() -> Bool {cueIsCurrent(0)}
 var tracedSeconds:Double?
 var handoffPauseSequence=0, outputSeekSequence=0, outputSeekPending:Int?
 var nativeAdvancing=false
 func requestSeek(_ t:Double) {
    if seekWatchingOutput(to:.init(seconds:t),item:currentItem!,generation:loadToken,slot:active) {
       naturalEndGate.didSeek(generation:loadToken,autoplay:loadIntent.autoplay)
       position=t
    }
 }
 func traceProgress(_ time:CMTime,on deck:Int){tracedSeconds=time.seconds}
 var offlineFadeTask:Task<Void,Never>?,endCap:Double?,endCapHit=false
 var isLoading=false,isPlaying=true,loadIntent=PlaybackLoadIntent.play,loopMode=RepeatMode.off,sleep:Sleep?,queueEnded=false
 static let preloadLead=30.0
 var position=0.0,duration=1.0,overlapSec=0.0,effectiveRate:Float=1,outgoing:Int?,fadeIn:Int?,gapless=true,blendOn=false,inRoom=false
 var preloadLease=Lease(),preloadFailure:(ref:String,reason:String)?,preloaded:Pre?,preloadStatus:Int?,topUpRetryAt=Date.distantFuture
 var startPushPending=false,autoplayLoading=false,waveMoreLoading=false
 var pendingStart:PlaybackLegacyOwnership.PendingSeek?,itemStatus:Int?
 var playbackBlocked=false,pausedOutsideRoom=false,blendHold=false,playingBeforeInterruption=false,rampStart:Date?,rateReturn=RateReturn()
 var retried=false,safeRetried=false,safeNext=false,brokenTried=false,brokenNext=false,loadHold=0,provisionalItem:Item?,lastFailedRef:String?,blendDecks:[ObjectIdentifier:BlendPlayerDeck]=[:]
 let standby=Deck()
 var flightOldItem:Item?,flightNextItem:Item?,flightOldOp=0,traceDeckA=0,traceReleased=[false,false]
 func now()->Double {0}
 func recordRelease(_ deck: BlendPlayerDeck, slot: Int) {}
 func testBluetoothHandoff() { preconditionFailure("unexpected live handoff") }
 func recordRoute(_ stage:StaticString,_ extra:[Tag]=[],priority:Int=1){}
 func releaseRender(_ deck:any BlendDeckControl)->Bool {false}
 func recordFlight(_ trace:Trace,_ phase:ReleasePhase,item:Item,deck:BlendPlayerDeck,hls:Bool,oldOp:Int){}
 func blendEvent(_ name:String,_ data:String){}
 func outputSnapshot(_ event:String){}
 let sessionActivation=PlaybackSessionActivation(), nowPlaying=NowPlaying()
 var lastPlayingGeneration:Int?, interruptionOwner:Int?
 var privateBeforeInterruption=false
 var naturalEndGate=PlaybackNaturalEndGate(), currentTrace:Trace?, outputTask:Int?, snapshotCount=0
 func returnAfterRemoval(_ item:Item) {}
 func stopOutgoing() {outgoing=nil}
 func armOutputWatch(){};func stopOutputWatch(){};func logMarkedAction(_ action:StaticString){}
 static func traceItem(_ item:Item?) -> [Tag] {[]}
 func touch(){}
 func failed(_ t:Track,_ e:Error){loaded.append("fallback")}
 func beginInterruption(){interrupted(.began,resume:false)};func endInterruption(allow:Bool){interrupted(.ended,resume:allow)}
 func callEndedInterruption(){beginInterruption();endInterruption(allow:true)}
 var loaded:[String]=[], paused:[String]=[],preloads=0,considers=0,seeks=0
 init(){currentItem=player.currentItem}
 static func isLocal(_ ref:String)->Bool {ref != "A"}
 func applyVolumes(){player.volume=1}
 func saveSnapshot(force:Bool=false){snapshotCount+=1}
 func dropPreload(){preloaded=nil}
 func pause(){paused.append(current!.ref);pauseEngine();isPlaying=false}
 func finishPlay(skipped:Bool){}
 func load(autoplay:Bool,fresh:Bool=false,userSelection:Bool=false){loadToken+=1;loaded.append(current!.ref);BEGIN_LOAD;isPlaying=false;player.currentItem=Item();currentItem=player.currentItem}
 func handoffToRollingB(){loadToken+=1;player.currentItem=Item();currentItem=player.currentItem;player.timeControlStatus = .playing;HANDOFF_SAMPLE;isPlaying=true}
 func seek(to:Double){seeks+=1}
 func needsSingleDeckFallback(to:String)->Bool{false}
 func advance(to next:Pre){pos=next.pos;load(autoplay:true)}
 func activateSession()->Bool{!sessionActivation.interrupted}
 func updateFades(){};func armTrackFade(){}
 var downloadPriorityUpdates=0
 func updateDownloadPriority(){downloadPriorityUpdates+=1}
 func topUpFixedTempo(){}
 func considerBlend(seconds:Double)->Bool{considers+=1;return false}
 func topUpAutoplay(){}
 func preloadNext(){preloads+=1}
 func listened(at seconds:Double){}
 func startCrossfade(span:Double){}
 func suspendForBuildAccess(){}
 func emitEnded(_ old:Item){itemEnded(ObjectIdentifier(old))}
 func finalTick(){currentItem?.seconds=0.8;tick(deck:0)}
 func queuedWake(actual:Double){currentItem?.seconds=actual;tick(deck:0)}
 METHODS
}
@main struct Report {
 @MainActor static func main() async {
   var failures=0
   func test(_ name:String,_ ok:Bool){print(ok ? "PASS":"FAIL",name);if !ok{failures+=1}}
   func stream()->Engine{OfflineFlag.isOn=true;let e=Engine();e.offlineChanged();return e}
   do {let e=Engine(), b=Deck()
     OfflineFlag.isOn=false
     e.roomDeck=(e.currentItem!,0.9,b)
     e.emitEnded(e.currentItem!)
     test("room deck waits for the leader at EOF",e.loaded.isEmpty && e.paused.isEmpty)
     e.pause()
     test("manual hold pauses the room deck",b.pauses==1)
   }
   func waitForFade(_ e:Engine) async {
      let deadline=ContinuousClock.now.advanced(by:.seconds(5))
      while e.paused.isEmpty, ContinuousClock.now < deadline {try? await Task.sleep(for:.milliseconds(5))}
      precondition(!e.paused.isEmpty,"no pause within timeout")
   }
   do {let e=Engine();OfflineFlag.isOn=true
     let b=Deck()
     e.roomDeck=(e.currentItem!,0.5,b)
     e.currentItem!.asset=AVURLAsset(url:URL(fileURLWithPath:"/stitched.m4a"))
     e.offlineChanged()
     test("offline drops the network room deck even when the first file is local", e.roomDeck == nil && b.pauses == 1)
     test("offline preserves an open local stitch after cache eviction", e.offlineFadeTask==nil && e.isPlaying && e.player.pauses==0)
   }
   do {let e=Engine();OfflineFlag.isOn=true;e.pos=1
     e.currentItem!.asset=AVURLAsset(url:URL(string:"https://example.invalid/stream")!)
     e.offlineChanged()
     test("a newly cached ref cannot waive offline stop for its open network item",e.offlineFadeTask != nil)
     e.offlineFadeTask?.cancel()
   }
   EDITION_CHECKS
   LYRIC_CHECKS
   do {let e=stream(),a=e.currentItem!;try? await Task.sleep(for:.milliseconds(200));e.player.currentItem=nil;e.emitEnded(a);e.emitEnded(a);test("stream A ended during fade; no B, A stays paused", e.pos==0 && !e.isPlaying && e.loaded.isEmpty)}
   do {let e=stream();e.finalTick();test("no blend planning or preloading during forced stop", e.considers==0 && e.preloads==0)}
   do {let e=stream(),a=e.currentItem!;e.blend.isActive=true;e.emitEnded(a);test("late blend cannot finishNow",e.blend.finishes==0 && !e.isPlaying && e.pos==0)}
   do {let e=stream(),a=e.currentItem!;e.loopMode = .one;e.emitEnded(a);test("repeat-one does not replay A",e.player.starts==0 && !e.isPlaying)}
   do {let e=stream(),a=e.currentItem!;await waitForFade(e);e.emitEnded(a);test("ended delivered after final fade cannot advance", e.pos==0 && !e.isPlaying && e.loaded.isEmpty)}
   do {
     let e=Engine(),room=RoomProbe()
     e.inRoom=true;e.currentRoom=room;e.next()
     test("room Next sends exactly one command without advancing the local queue", room.commands == [.next] && e.pos==0 && e.loaded.isEmpty)
     e.currentRoom=nil;e.next()
     test("room Next without a current room controller never falls through to local playback", room.commands == [.next] && e.pos==0 && e.loaded.isEmpty)
   }
   do {let e=stream(),a=e.currentItem!;e.next();e.emitEnded(a);let b=e.currentItem!;e.emitEnded(b);test("manual Next wins; B naturally advances to C",e.loaded==["B","C"])}
   do {let e=stream(),a=e.currentItem!;OfflineFlag.isOn=false;e.offlineChanged();e.emitEnded(a);test("mode off releases A for natural B",e.loaded==["B"])}
   do {let e=stream(),a=e.currentItem!;OfflineFlag.isOn=false;e.offlineChanged();OfflineFlag.isOn=true;e.offlineChanged();e.emitEnded(a);test("off then on rearms A",e.pos==0 && !e.isPlaying && e.loaded.isEmpty)}
   do {let e=Engine();e.pos=1;OfflineFlag.isOn=true;e.offlineChanged();e.emitEnded(e.currentItem!);test("already cached current B naturally advances to C",e.loaded==["C"])}
   do {let e=stream();await waitForFade(e);e.resume();test("Play cannot restart unavailable A after the fade",e.player.starts==0 && !e.loadIntent.autoplay)}
   do {let e=stream();e.callEndedInterruption();test("Siri interruption cannot restart held A",e.player.starts==0)}
   do {let e=stream();e.emitFailure(e.currentItem!);test("stream failure cannot start a fresh load or skip to B",!e.retried && e.loaded.isEmpty && !e.loadIntent.autoplay)}
   do {let e=stream();OfflineFlag.isOn=false;e.offlineChanged();e.resume();test("mode off allows Play",e.player.starts==1 && e.loadIntent.autoplay)}
   do {let e=stream();e.next();e.pause();e.resume();test("local B permits Play while offline",e.pos==1 && e.player.starts==1 && e.loadIntent.autoplay)}
   do {let e=stream(),a=e.currentItem!;e.position=0.8;a.status = .failed;e.emitFailure(a);OfflineFlag.isOn=false;e.offlineChanged();let noStart=e.loaded.isEmpty;e.resume();test("after failed source mode off waits for Play, then reloads A", noStart && e.loaded==["A"] && e.pendingStart?.seconds==0.8)}
   do {let e=stream(),a=e.currentItem!;e.player.currentItem=nil;e.emitEnded(a);OfflineFlag.isOn=false;e.offlineChanged();let noStart=e.loaded.isEmpty;e.resume();test("after natural end mode off waits for Play, then reloads A from start", noStart && e.loaded==["A"] && e.pendingStart?.seconds==0)}
   do {
     let e=Engine();e.isPlaying=false;e.queueEnded=true;e.player.timeControlStatus = .paused
     e.emitControl(.playing)
     test("delayed playing event cannot clear an ended queue or publish Now Playing", !e.isPlaying && e.queueEnded && e.nowPlaying.calls==0)
   }
   do { let e=Engine();e.isPlaying=false;e.queueEnded=true;e.emitControl(.playing)
     test("live playing update still publishes the new active state", e.isPlaying && !e.queueEnded && e.nowPlaying.calls==1) }
   do { let e=Engine();e.emitControl(.paused)
     test("delayed pause cannot save a snapshot of the playing primary", e.isPlaying && e.snapshotCount==0 && e.nowPlaying.calls==0) }
   do { let e=Engine();e.player.timeControlStatus = .paused;e.emitControl(.paused,sender:Deck())
     test("an old player from the same slot cannot publish even a matching pause", e.isPlaying && e.snapshotCount==0 && e.nowPlaying.calls==0) }
   do { let e=Engine();e.player.timeControlStatus = .paused;e.emitControl(.paused,slot:1)
     test("an old slot cannot change download priority",e.downloadPriorityUpdates==0)
     test("an inactive slot cannot publish state", e.isPlaying && e.nowPlaying.calls==0) }
   do { let e=Engine();e.player.timeControlStatus = .paused;e.emitControl(.paused)
     test("live pause recomputes download priority once",e.downloadPriorityUpdates==1)
     test("live pause still records the user state", !e.isPlaying && e.snapshotCount==1 && e.nowPlaying.calls==1) }
   do { let e=Engine(),a=e.currentItem!
     e.beginInterruption();e.endInterruption(allow:false);e.emitEnded(a)
     test("denied resumption parks a delayed end instead of starting B", !e.loadIntent.autoplay && e.loaded.isEmpty && e.pos==0)
     e.resume()
     test("explicit Play after denied resumption consumes the end exactly once", e.loaded==["B"] && e.pos==1) }
   for graph in [false,true] {
     for manual in [false,true] {
       for unplug in [false,true] {
         let e=Engine(); if graph {e.output=RenderOutput()}
         e.emitControl(.playing)
         // Экран заблокирован, KVO системной паузы опережает начало звонка.
         e.player.timeControlStatus = .paused;e.emitControl(.paused)
         e.beginInterruption();e.beginInterruption()
         if manual {e.pause()}
         if unplug {
           let before=e.paused.count
           e.route(.oldDeviceUnavailable)
           precondition(e.routeEvents.suffix(2)==["before","after"])
           test("A2DP removed once, graph=\(graph), manual=\(manual)", e.paused.count==before+1)
         }
         e.endInterruption(allow:true);e.endInterruption(allow:true)
         e.route(.newDeviceAvailable)
         test("rate return receives each route event, graph=\(graph), manual=\(manual), unplug=\(unplug)",
              e.rateReturn.routeChanges == (unplug ? 2 : 1))
         let shouldPlay = !manual && !unplug
         test("KVO, call, A2DP, graph=\(graph), manual=\(manual), unplug=\(unplug)",
              e.loadIntent.autoplay==shouldPlay && e.player.starts==(shouldPlay ? 1 : 0))
       }
     }
   }
   for port in [AVAudioSession.Port.airPlay, .headphones, .bluetoothLE, .bluetoothHFP] {
     AVAudioSession.ports=[port]
     let e=Engine();e.emitControl(.playing);e.beginInterruption()
     AVAudioSession.ports=[.builtInSpeaker]
     e.route(.categoryChange);e.endInterruption(allow:true)
     test("смена выхода закрывает сравнение до выбора профиля", !e.equalizer.active && e.eqScopeUpdates == 1)
     test("interruption cannot resume from \(port) on speaker", !e.loadIntent.autoplay && e.player.starts==0)
   }
   for manual in [false,true] {
     for restored in [false,true] {
       let e=Engine()
       AVAudioSession.ports=[.bluetoothA2DP]
       e.emitControl(.playing)
       e.beginInterruption()
       AVAudioSession.ports=[.builtInSpeaker]
       e.route(.categoryChange)
       e.beginInterruption()
       if manual {e.pause()}
       if restored {
         AVAudioSession.ports=[.bluetoothA2DP]
         e.route(.newDeviceAvailable)
       }
       e.endInterruption(allow:true); e.endInterruption(allow:true)
       let play = restored && !manual
       test("A2DP to speaker without unplug event, returned=\(restored), manual=\(manual)",
            e.loadIntent.autoplay==play && e.player.starts==(play ? 1 : 0))
     }
   }
   do {
     AVAudioSession.ports=[.builtInSpeaker]
     let e=Engine();e.emitControl(.playing);e.beginInterruption();e.endInterruption(allow:true)
     test("speaker playback before the call may resume on speaker", e.player.starts==1 && e.loadIntent.autoplay)
     AVAudioSession.ports=[.bluetoothA2DP]
   }
   do { let e=Engine(),a=e.currentItem!;InterruptionMode.selected = .pause
     e.beginInterruption();e.endInterruption(allow:true);e.emitEnded(a)
     test("remain-paused preference survives a delayed natural end", e.loaded.isEmpty && !e.loadIntent.autoplay)
     InterruptionMode.selected = .none }
   do { let e=Engine();e.emitControl(.playing);e.player.timeControlStatus = .paused;e.emitControl(.paused)
     e.callEndedInterruption()
     test("system KVO pause ahead of began does not lose authorized resumption", e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine();e.emitControl(.playing);e.pause();e.player.timeControlStatus = .paused;e.emitControl(.paused)
     e.callEndedInterruption()
     test("explicit pause prior to interruption overrides observed playing", e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine();e.emitControl(.playing);e.beginInterruption();e.pause();e.endInterruption(allow:true)
     test("pause during interruption prevents automatic resume", e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine();e.emitControl(.playing);e.beginInterruption();e.resume();let starts=e.player.starts
     e.endInterruption(allow:true)
     test("late ended after explicit Play does not reissue play", starts==1 && e.player.starts==starts && e.loadIntent.autoplay) }
   do { let e=Engine();e.emitControl(.playing);e.beginInterruption();e.resume();e.endInterruption(allow:false)
     test("late denied ended after explicit Play cannot disarm the new session", e.loadIntent.autoplay) }
   do { let e=Engine();e.emitControl(.playing);e.loadToken += 1;e.isPlaying=false;e.isLoading=true
     e.callEndedInterruption()
     test("observed playback of an earlier generation does not authorize loading replacement", e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine();e.beginInterruption();e.load(autoplay:true);e.endInterruption(allow:true)
     test("replacement from automatic fallback cannot inherit A's resume grant", e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine();e.beginInterruption();e.load(autoplay:true);let pauses=e.player.pauses;e.endInterruption(allow:false)
     test("old ended denial does not call pause on unrelated replacement", e.player.pauses==pauses && !e.loadIntent.autoplay) }
   do { let e=Engine();e.beginInterruption();e.next();e.endInterruption(allow:true)
     test("manual Next during call waits then starts the selected B", e.loaded==["B"] && e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine();e.beginInterruption();e.next();e.endInterruption(allow:false)
     test("manual Next selection still deferred if system refuses resumption", e.loaded==["B"] && e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine();e.beginInterruption();e.next();e.resume();let pauses=e.player.pauses;e.endInterruption(allow:false)
     test("explicit Play of B before old ended cannot pause B", e.player.pauses==pauses && e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine();e.beginInterruption();e.load(autoplay:true,fresh:true);e.endInterruption(allow:true)
     test("fresh retry of same interrupted track keeps resume permission", e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine();e.handoffToRollingB();e.player.timeControlStatus = .paused;e.emitControl(.paused);e.callEndedInterruption()
     test("rolling standby promoted without a second playing KVO retains resume permission", e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine();e.emitControl(.playing);e.queueEnded=true;e.isPlaying=false;e.callEndedInterruption()
     test("terminal queue cannot inherit earlier playing signal", e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine();e.player.timeControlStatus = .waiting;e.emitControl(.waiting);e.callEndedInterruption()
     test("buffering with an explicit play intent can continue when permitted", e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine(),a=e.currentItem!;e.beginInterruption();e.player.currentItem=Item();e.endInterruption(allow:true)
     test("unknown native occupant is not started by A resumption", e.player.starts==0 && e.currentItem===a) }
   do { let e=Engine();e.player.timeControlStatus = .waiting;e.emitControl(.waiting)
     e.player.timeControlStatus = .paused;e.emitControl(.paused);e.callEndedInterruption()
     test("a buffering current item keeps its request when system pause KVO arrives first", e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine(),b=Item();e.beginInterruption();e.preloaded=Pre(item:b);e.player.currentItem=b;e.endInterruption(allow:true)
     test("owned gapless successor already advanced by AVQueuePlayer may resume", e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine(),b=Item();e.emitControl(.playing);e.preloaded=Pre(item:b);e.player.currentItem=b
     e.player.timeControlStatus = .paused;e.emitControl(.paused);e.callEndedInterruption()
     test("native owned B and paused KVO before began preserve the old generation resume request",e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine(),a=e.currentItem!,b=Item();e.emitControl(.playing);e.preloaded=Pre(item:b);e.player.currentItem=b
     e.player.timeControlStatus = .paused;e.emitControl(.paused);e.beginInterruption();e.emitEnded(a);e.endInterruption(allow:true)
     test("owned native B and end A during interruption consume deferred end once",e.loaded==["B"] && e.pos==1 && e.loadIntent.autoplay) }
   do { let e=Engine(),b=Item();e.emitControl(.playing);e.preloaded=Pre(item:b);e.player.currentItem=b
     e.pause();e.player.timeControlStatus = .paused;e.emitControl(.paused);e.callEndedInterruption()
     test("explicit pause cannot inherit resume grant from native successor",e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine(),b=Item();e.emitControl(.playing);e.preloaded=Pre(onStandby:true,item:b);e.player.currentItem=b
     e.player.timeControlStatus = .paused;e.emitControl(.paused);e.callEndedInterruption()
     test("standby B is not an owned native successor",e.player.starts==0 && !e.loadIntent.autoplay) }
   do { let e=Engine(),b=Item();e.preloaded=Pre(item:b);e.player.currentItem=b;e.emitControl(.playing)
     e.player.timeControlStatus = .paused;e.emitControl(.paused);e.callEndedInterruption()
     test("native B playing KVO also records the existing generation",e.player.starts==1 && e.loadIntent.autoplay) }
   do { let e=Engine();e.pause();e.finalTick()
     test("late tick after Pause records position but cannot schedule a new transition",e.position==0.8 && e.considers==0 && e.preloads==0)
     e.resume();e.finalTick()
     test("Play restores transition eligibility",e.considers==1 && e.preloads==1) }
   do { let e=Engine();e.handoffToRollingB();e.beginInterruption();e.finalTick()
     test("late primary tick during a call cannot prime the standby slot",e.considers==0 && e.preloads==0)
     e.endInterruption(allow:true);e.finalTick()
     test("authorized resumption enables planning again",e.considers==1 && e.preloads==1) }
   do {
     let e=Engine(), a=e.currentItem!
     e.duration=40;e.endCap=40
     e.requestSeek(39.85);e.requestSeek(0)
     e.queuedWake(actual:39.95)
     test("pending exact zero supersedes the last 150 ms, including stale pre-seek clock",e.position==0 && e.snapshotCount==0 && e.considers==0 && a.requests==[39.85,0])
     a.callbacks[0](false)
     await Task.yield()
     e.queuedWake(actual:41.2)
     test("cancelled completion cannot rearm the old end cap",e.outputSeekPending==2 && e.position==0 && e.loaded.isEmpty && !e.endCapHit)
     a.callbacks[1](true)
     for _ in 0..<50 where e.outputSeekPending != nil { await Task.yield() }
     e.queuedWake(actual:0.08)
     test("latest completion unblocks the current clock",e.outputSeekPending==nil && e.position==0.08 && e.considers==1)
   }
   do {
     let e=Engine(), a=e.currentItem!
     e.requestSeek(0)
     e.next()
     let b=e.currentItem!
     e.requestSeek(0.85)
     a.callbacks[0](true)
     await Task.yield()
     e.queuedWake(actual:0.01)
     test("a completion on A cannot expose the pre-seek clock of B", e.outputSeekPending==2 && e.position==0.85 && e.currentItem===b && b.requests==[0.85])
     b.callbacks[0](true)
     for _ in 0..<50 where e.outputSeekPending != nil { await Task.yield() }
     e.queuedWake(actual:0.91)
     test("a seek in the last 200 ms accepts B's own completion", e.position==0.91 && e.considers==1)
   }
   do {
     let e=Engine(),a=e.currentItem!, b=Item()
     e.preloaded=Pre(item:b);e.player.currentItem=b
     e.emitStatus(a,status:.readyToPlay)
     e.emitFailure(a)
     test("A ready/failure queued behind native gapless transfer cannot retry or attach to B",
          e.readies==0 && !e.retried && e.loaded.isEmpty && e.player.currentItem===b)
   }
   do {
     let e=Engine(),a=e.currentItem!
     a.status = .failed
     e.emitStatus(a,status:.readyToPlay)
     test("ready callback cannot outlive live status",e.readies==0)
     e.emitFailure(a)
     test("a real failure on the current item still retries once",e.retried && e.loaded==["A"])
   }
   do {
     let e=Engine(), a=e.currentItem!
     e.player.currentItem=nil
     e.emitFailure(a)
     test("native failure after AVPlayer removed the broken item can still retry", e.retried && e.loaded==["A"])
   }
   do {
     let events = ["ready","cue","end","pause","KVO","seek"]
     var passed=0
     for first in events {
       for second in events where first != second {
         let e=Engine(),a=e.currentItem!, oldPlayer=Deck()
         e.requestSeek(0.78)
         e.handoffToRollingB()
         let b=e.currentItem!
         e.requestSeek(0.15)
         var staleCueAccepted=false
         for event in [first,second] {
           switch event {
           case "ready": e.emitStatus(a,status:.readyToPlay)
           case "cue": staleCueAccepted=e.staleCue()
           case "end": e.emitEnded(a)
           case "pause": e.emitControl(.paused,sender:oldPlayer)
           case "KVO": e.emitControl(.playing,sender:oldPlayer)
           default: a.callbacks[0](false); await Task.yield()
           }
         }
         if !staleCueAccepted && e.outputSeekPending==2 && e.currentItem===b && e.isPlaying &&
             e.loaded.isEmpty && e.readies==0 && e.nowPlaying.calls==0 && e.position==0.15 { passed+=1 }
       }
     }
     test("30 ordered late event pairs leave B and its pending seek alone",passed==30)
   }
   do {
     let e=Engine(),first=e.currentItem!
     e.requestSeek(0.91)
     let retired=BlendPlayerDeck(first,e.standby)
     e.blendDecks[ObjectIdentifier(first)]=retired
     e.standby.currentItem=first
     e.next()
     let b=e.currentItem!
     e.requestSeek(0.78)
     e.pos=0
     e.load(autoplay:true,userSelection:true)
     let again=e.currentItem!
     e.requestSeek(0.63)
     e.loopMode = .one
     e.load(autoplay:true)
     let active=e.currentItem!
     e.requestSeek(0.12)
     e.standby.currentItem=again
     let armed=BlendPlayerDeck(again,e.standby)
     e.blendDecks[ObjectIdentifier(again)]=armed
     e.preloaded=Pre(item:again)
     e.release(retired)
     e.release(BlendPlayerDeck(again,e.standby))
     test("legacy A-B-A and repeat: late release cannot retire another item or its current owner",
        e.preloaded?.item===again && e.standby.currentItem===again && e.standby.pauses==0 &&
        e.blendDecks[ObjectIdentifier(again)]===armed && retired.stops==0 && armed.stops==0)
     e.beginInterruption()
     e.pause()
     AVAudioSession.ports=[.builtInSpeaker]
     e.route(.oldDeviceUnavailable)
     precondition(e.routeEvents.suffix(2)==["before","after"])
     for prior in [again,b,first] { prior.callbacks[0](true); await Task.yield() }
     e.endInterruption(allow:true)
     test("legacy A-B-A and repeat: old seeks and route change preserve user pause and current seek",
        e.currentItem===active && e.outputSeekPending==4 && e.position==0.12 && !e.loadIntent.autoplay && e.player.starts==0)
     active.seconds=0.13
     active.callbacks[0](true)
     for _ in 0..<50 where e.outputSeekPending != nil {await Task.yield()}
     test("legacy A-B-A current seek can still complete while paused",
        e.outputSeekPending==nil && e.position==0.13 && e.player.starts==0)
     e.release(armed)
     e.release(armed)
     test("legacy release of the actual standby owner clears it exactly once",
        e.standby.currentItem==nil && e.preloaded==nil && e.standby.pauses==1 && armed.stops==1)
   }
   REMOTE_TESTS
   do { let e=Engine();e.handoffToRollingB();e.endCap=0.5
     // A's queued periodic callback now carries no time; model B's actual frame near its start.
     e.queuedWake(actual:0.1)
     test("reused slot wake uses B clock for trace and end cap", e.position==0.1 && e.tracedSeconds==0.1 && !e.endCapHit && e.loaded.isEmpty)
     let before=e.position;e.player.currentItem=Item();e.queuedWake(actual:99)
     test("logical/native mismatch rejects delayed tick before history or planning", e.position==before && e.tracedSeconds==0.1 && !e.endCapHit) }
   exit(failures > 0 ? 1:0)
 }
}
'''
remote_tests = r'''
   do { let e=Engine();e.isPlaying=false;e.isLoading=true
     RemoteControl.shared.isActive=true;e.suspendForRemoteControl();e.resume()
     test("remote activation revokes pending local intent before any Play", !e.loadIntent.autoplay && e.player.starts==0 && e.loaded.isEmpty)
     RemoteControl.shared.isActive=false;e.resume()
     test("new explicit local Play after remote disconnect is accepted", e.loadIntent.autoplay && e.player.starts==1) }
   do { let e=Engine();e.inRoom=true;e.isPlaying=false;e.isLoading=true
     RemoteControl.shared.isActive=true;e.suspendForRemoteControl()
     test("room pending timing is unchanged by remote activation", e.loadIntent.autoplay && e.paused.isEmpty)
     RemoteControl.shared.isActive=false }
   do { let e=Engine();e.beginInterruption();RemoteControl.shared.isActive=true;e.endInterruption(allow:true)
     test("system interruption end cannot reclaim remote-owned local output", !e.loadIntent.autoplay && e.player.starts==0)
     RemoteControl.shared.isActive=false }
''' if '    func suspendForRemoteControl()' in s else ''
lyric_checks = r'''
   do { OfflineFlag.isOn=false
     let e=Engine()
     e.lyricLoopOwner=e.legacySelection;e.lyricLoop=0.15..<0.8
     e.queuedWake(actual:0.79)
     test("lyrics block automatic preparation", e.seeks==0 && e.considers==0 && e.preloads==0)
     e.finalTick()
     test("lyrics wrap at upper bound without changing entry", e.seeks==1 && e.position==0.15 && e.pos==0 && e.considers==0)
     e.loadIntent = .paused;e.finalTick()
     test("pause blocks lyrics wrap", e.seeks==1 && e.player.starts==0)
     e.loadIntent = .play;e.loadToken+=1;e.finalTick()
     test("same ref after reload cannot inherit loop", e.lyricLoop==nil && e.seeks==1 && e.considers==1)
   }
   do { let e=Engine();e.lyricLoopOwner=e.legacySelection;e.lyricLoop=0.3..<1
     e.item.seconds=1;e.emitEnded(e.item)
     test("last line repeats on end without starting B", e.loaded.isEmpty && e.position==0.3 && e.player.starts==1)
   }
   do { let e=Engine();e.lyricLoopOwner=e.legacySelection;e.lyricLoop=0.3..<1
     e.item.seconds=0.4;e.emitEnded(e.item)
     test("real early end drops unreachable loop", e.lyricLoop==nil && e.seeks==0)
   }
''' if 'private func keepLyricLoop(' in s else ''
(o/'sim.swift').write_text(swift.replace('EDITION_TYPES',edition_types).replace('EDITION_FIELDS',edition_fields).replace('EDITION_CHECKS',edition_checks).replace('LYRIC_CHECKS',lyric_checks).replace(' ACTION',action).replace('REMOTE_TESTS',remote_tests).replace(' METHODS','\n'.join(methods)).replace('BEGIN_LOAD',beginLoad).replace('HANDOFF_SAMPLE',handoff)+'\n'+q)
subprocess.run([swiftc,'-swift-version','6','-module-cache-path',str(o/'module-cache'),'-parse-as-library',str(o/'sim.swift'),str(r/'ios/Sonar/Playback/Queue.swift'),str(r/'ios/Sonar/Playback/PreloadMiss.swift'),str(r/'ios/Sonar/Playback/PlaybackNaturalEndGate.swift'),str(r/'ios/Sonar/Playback/PlaybackSessionActivation.swift'),*([str(render_access)] if render_access.exists() else []),str(r/'ios/Sonar/Playback/PlaybackLegacyOwnership.swift'),'-o',str(o/'sim')],check=True)
# The existing CI step also covers the pure seek/slot ownership policy and source integration.
subprocess.run([swiftc,'-swift-version','6','-module-cache-path',str(o/'module-cache'),'-parse-as-library',
                str(r/'ios/Sonar/Playback/PlaybackLegacyOwnership.swift'),
                str(r/'ios/scripts/test-legacy-playback-ownership.swift'),'-o',str(o/'legacy-ownership')],check=True)
subprocess.run([str(o/'legacy-ownership')],check=True)
subprocess.run([sys.executable,str(r/'ios/scripts/test-legacy-playback-ownership.py')],check=True)
sys.exit(subprocess.run([str(o/'sim')]).returncode)
