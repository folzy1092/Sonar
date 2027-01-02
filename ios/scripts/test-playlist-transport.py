#!/usr/bin/env python3
"""SVC-02. Исполняем методы настоящего диспетчера без звука. Вместо AV — счётчики дек и загрузок."""
from pathlib import Path
import subprocess
import tempfile

playback = Path(__file__).resolve().parents[1] / "Sonar/Playback"
engine = (playback / "PlaybackEngine.swift").read_text()


def method(signature):
    start = engine.index("    " + signature)
    return engine[start:engine.index("\n    }", start) + 6]


access = engine[engine.index("    private(set) var tracks:"):engine.index("    private func observePlaylistChanges()")]
access = access.replace("@ObservationIgnored ", "")
commands = "\n".join(method(signature) for signature in [
    "func next()", "func resume()", "private func preloadTargetMatches(", "private func editionCurrent(",
    "func editUpcoming(", "func undoUpcoming(", "private func applyUpcoming("
])
edit=(playback.parent / "Core/Providers/YandexEditions.swift").read_text()
start=edit.index("    struct PreferenceStamp:")
stamp=edit[start:edit.index("\n    }",start)+6]
stubs = r'''
import Foundation
struct Track: Hashable, Sendable { let ref:String; var durationMs=200000; var available=true }
enum PlaybackOrigin {case playlist}
@MainActor final class RemovedTracks {static let shared=RemovedTracks();var refs=Set<String>()}
struct SettingsStore {static let shared=SettingsStore();func bool(_ key:String)->Bool {false}}
struct BlendPartyStore {static let shared=BlendPartyStore(); func picked(_ id:Int){};func removed(_ id:Int){}}
struct QueueMarks {var manual=Set<Int>(),pinned=Set<Int>()}
struct PlaylistSpot { let itemID:String? }
struct SonarPlaylist {
    var id="pl1", createdAt=1, updatedAt=1, owner:String?, isCollab=false, hidden=false
    var tracks=(0..<510).map {Track(ref:"r\($0)")}
    var keys=(0..<510).map {"slot\($0)"}
    func personalLimit(_ limit:Int?)->Int? {limit}
}
enum PlaylistItemIDs {static func keys(_ list:SonarPlaylist)->[String] {list.keys}}
enum PlaylistAccess {static let freeRows=500}
@MainActor final class PlaylistStore {
    static let shared=PlaylistStore()
    var list=SonarPlaylist(), playbackRevision:UInt64=0
    func playlist(_ id:String)->SonarPlaylist? { list.id==id ? list : nil }
}
struct ListeningSession:Equatable {var id=0; @MainActor static var current=Self()}
@MainActor final class DeepAccess {static let shared=DeepAccess(); var testOwnerID:Int?}
@MainActor enum SonarDeep {static let freeQuotasLive=false; static let myPlaylistLimit:Int?=500}
@MainActor enum OfflineFlag {static var isOn=false}
@MainActor final class UserDefaults {static let standard=UserDefaults();var censor=false
    func bool(forKey key:String)->Bool {key=="service.yandex.censor_tracks" && censor}}
func t(_ raw:String)->String {raw}
struct BackgroundHold {static let shared=Self(); func end(_ token:inout Int){token=0}}
struct BlendAnalysisHub {static let shared=Self(); func stopFollowing(){}}
struct InstalledBuildAccess {static let shared=Self(); let permitsUse=true}
struct RemoteControl {static let shared=Self();let isActive=false}
enum PlaybackRenderAccess {static func blocksLocalStart(remoteActive:Bool,inRoom:Bool)->Bool{false}}
struct Journal {static let shared=Self();enum Action {case next,play};func action(_ action:Action){}}
struct Room {func transport(_ action:Journal.Action){}}
@MainActor final class Engine {
    enum Status {case playing,paused}
    // This harness exercises the native deck only. Routing a test to a widget is a failure.
    struct Widget {
        enum State { case ready, failed }
        var state = State.ready
        func seek(_ seconds: Double) { preconditionFailure("unexpected widget seek") }
        func play() { preconditionFailure("unexpected widget play") }
    }
    var soundCloudWidget: Widget?
    func returnEndedItem() { preconditionFailure("deck still owns the item") }
    class Deck {
        var currentItem: Int? = 1
        var timeControlStatus=Status.playing, starts=0, stopped=0, rate=1, defaultRate=1
        func removeAllItems(){stopped+=1}
        func playImmediately(atRate:Int){starts+=1}
    }
    struct Blend {
        enum Phase {case idle,prerolling,running,promoting}
        var phase=Phase.idle, aborted=0
        var isActive:Bool {
            get {phase == .running || phase == .promoting}
            set {phase = newValue ? .running : .idle}
        }
        mutating func abort(){isActive=false;aborted+=1}
        func finishNow()->Bool{false}
        func resume(){}
    }
    struct Session {var interrupted=false; func endedInterruption(){}}
    struct Sleep {var isEndOfTrack=false;func isDue(now:Date)->Bool{false}}
    struct Noop {func clear(){};func update(){};func settle(){}}
    struct Peer {let pos:Int;let slot:Int;var editionStamp:EditionStamp?=nil}
    var editionPreferenceRevision:UInt64=0
    struct Graph {let fresh:Bool}
    var order=[Int](), pos=0, shuffle=false, position=23.5, duration=200.0
    var loadIntent=PlaybackLoadIntent.play, isPlaying=true, isLoading=false, queueEnded=false
    var player=Deck(), rendered:Graph?, blend=Blend(), sleep:Sleep?, preloaded:Peer?
    var sessionActivation=Session(), naturalEndGate=Noop(), nowPlaying=Noop(), rateReturn=Noop()
    var loadToken=1, loadHold=0, tempoQueueRevision=0, autoIndices=Set<Int>()
    var currentItem:Int?=1, itemStatus:Int?, pendingStart:Int?, pendingLegacySeek:Int?, quality:Int?, servedBy:Int?, servedAlias:Int?
    var message:String?,loopMode=RepeatMode.off,currentRoom:Room?,inRoom=false
    var pausedOutsideRoom=false, playbackBlocked=false,holdsOfflineStop=false,blendHold=false,effectiveRate=1
    var loaded=[Int](), drops=0, histories=0
    var queueId=8, holdsNextForEdit=false, queueMarks=QueueMarks(), waveSlots=Set<Int>()
    var isWave=false, walk:Int?, scopedTempoTarget:Int?
    var current:Track?{order.indices.contains(pos) ? tracks[order[pos]] : nil}
    static func isLocal(_ ref:String)->Bool{false}
    func stopLyricLoop(){};func stopAutoplayRequest(){};func stopOutgoing(){};func stopRender(){}
    func pruneAnalysis(){};func resetListening(){};func saveSnapshot(force:Bool){}
    func logMarkedAction(_ name:String){};func touch(){};func activateSession()->Bool{true}
    func armOutputWatch(){};func resumeRender(){};func resumeParkedNaturalEnd()->Bool{false}
    func dropPreload(){drops+=1;preloaded=nil}
    func dropQueueInMemory(){order=[];isPlaying=false;loadIntent = .paused; bindPlaylist(nil)}
    func pause(){loadIntent = .paused;isPlaying=false;if finishingPlaylistSlot != nil {refreshPlaylistQueue(continuous:false)}}
    func finishPlay(skipped:Bool){histories+=1}
    func load(autoplay:Bool,userSelection:Bool=false,fresh:Bool=false){
        precondition(!fresh)
        guard refreshPlaylistQueue(continuous:false) else{return}
        if autoplay{loaded.append(order[pos])}
    }
'''
stubs=stubs.replace("struct Track:", "enum YandexEditions {\n"+stamp+"\n}\ntypealias EditionStamp=YandexEditions.PreferenceStamp\nstruct Track:")
cases = r'''
    static func fixture(_ pos:Int)->Engine {
        DeepAccess.shared.testOwnerID=nil
        var list=SonarPlaylist()
        list.tracks[500]=list.tracks[49]
        PlaylistStore.shared.list=list
        let slots=list.keys.map {PlaylistSpot(itemID:$0)}
        let engine=Engine()
        engine.tracks=list.tracks + [list.tracks[500]]
        engine.order=Array(engine.tracks.indices)
        engine.pos=pos
        engine.bindPlaylist(PlaylistQueue(list,visible:slots,selected:slots,limited:false))
        precondition(engine.refreshPlaylistQueue())
        return engine
    }

    static func check(){
        do {
            let order=Array(0..<2000)
            let rows=(0..<1999).map {QueueUpcomingSelection(queue:8,order:order,pos:0,offset:$0)!}
            let group=QueueGroupDrag.range(in:rows,from:rows[2],through:rows[1726])!
            let drag=QueueGroupDrag.move(rows:rows,selected:group,offsets:[2],destination:1999,hold:true)!
            let edit=QueueBatchEdit(queue:8, order:order, pos:0, hold:true,
                                    selected:Set(drag.group.map { $0.trackIndex }),action:drag.action)!
            precondition(edit.updated.suffix(1725).elementsEqual(3...1727))
            precondition(edit.updated.prefix(3)==[0,1,2])
            precondition(edit.undo(queue:8,order:edit.updated,pos:1,hold:false){ _ in true }==order)
            precondition(QueueGroupDrag.move(rows:rows,selected:group,offsets:[2],destination:2000,hold:true)==nil)
            print("J02 1725 of 2000 to the end, in order, undo after A ends")
        }
        do {
            let e=fixture(0)
            e.holdsNextForEdit = true
            e.isWave = true
            e.waveSlots = [49]
            e.autoIndices = [500]
            let rows = (0..<510).map { QueueUpcomingSelection(queue:8,order:e.order,pos:0,offset:$0)! }
            for indices in [(48,499),(499,48)] {
                let group = QueueGroupDrag.range(in:rows,from:rows[indices.0],through:rows[indices.1])!
                precondition(group.count==452)
                precondition(QueueGroupDrag.move(rows:rows,selected:group,offsets:[48],destination:0,hold:true)==nil)
                let drag = QueueGroupDrag.move(rows:rows,selected:group,offsets:[48],destination:1,hold:true)!
                let edit = e.editUpcoming(drag.group,action:drag.action)!
                precondition(e.order.prefix(2)==[0,1] && Array(e.order[2...453])==Array(49...500))
                precondition(e.queueMarks.manual.count==452 && e.waveSlots.isEmpty && e.autoIndices.isEmpty)
                e.undoUpcoming(edit)
                precondition(e.order==Array(0...510) && e.waveSlots==[49] && e.autoIndices==[500])
                precondition(e.queueMarks.manual.isEmpty && e.loaded.isEmpty && e.player.starts==0)
            }
            print("J02 452 entries in both directions, held deck unchanged, duplicate restored")
        }
        do {
            let e=fixture(0)
            e.holdsNextForEdit=true
            e.autoIndices=[3]
            let rows=Set((1..<510).map {QueueUpcomingSelection(queue:8,order:e.order,pos:0,offset:$0)!})
            let clear=e.editUpcoming(rows,action:.remove)!
            precondition(e.order==[0,1])
            e.pos=1
            e.holdsNextForEdit=false
            e.queueEnded=true
            e.isPlaying=false
            PlaylistStore.shared.list.tracks[2].available=false
            PlaylistStore.shared.list.keys[4]="otherCopy"
            RemovedTracks.shared.refs=["r5"]
            e.undoUpcoming(clear)
            precondition(e.order==[0,1]+Array(6...510))
            let skipped=e.playlistQueue!.source!.omitted!
            precondition(skipped==["slot2","slot3","slot4","slot5"])
            precondition(e.queueEnded && !e.isPlaying && e.player.starts==0 && e.loaded.isEmpty && e.pos==1)
            RemovedTracks.shared.refs=[]
            precondition(clear.undo(queue: 8, order:[0,1,7,6], pos:1, hold:false){_ in true} == nil)
            print("J03 clear after end, disabled autoplay, stale, removed and unavailable never return")
        }
        do {
            let e=fixture(0)
            let rows=Set([48,499,509].map {QueueUpcomingSelection(queue:8,order:e.order,pos:0,offset:$0)!})
            let edit=e.editUpcoming(rows,action:.remove)!
            DeepAccess.shared.testOwnerID=1
            e.undoUpcoming(edit)
            precondition(e.order.contains(49) && !e.order.contains(500) && e.order.contains(510))
            precondition(e.loaded.isEmpty && e.player.starts==0)
            print("J03 three equal refs, position 501 independently rechecked")
        }
        do {
            let e=fixture(498)
            e.order.removeLast()
            e.preloaded=Peer(pos:499,slot:499)
            DeepAccess.shared.testOwnerID=1
            e.next();e.next()
            precondition(e.loaded == [499] && e.pos == 499 && e.order.count==500 && e.preloaded == nil)
            print("T04 499 → 500 → stop")
        }
        do {
            let e=fixture(499)
            e.preloaded=Peer(pos:500,slot:500); e.blend.isActive=true
            precondition(e.preloadTargetMatches(500,ref:"r49"))
            e.preloaded?.editionStamp = .init(censor:true,revision:0)
            precondition(e.preloadTargetMatches(500,ref:"r49"))
            DeepAccess.shared.testOwnerID=1
            precondition(!e.preloadTargetMatches(500,ref:"r49"))
            precondition(e.refreshPlaylistQueue() && e.preloaded == nil && !e.blend.isActive)
            precondition(e.order[500]==510 && e.position==23.5 && e.isPlaying && e.loaded.isEmpty)
            e.preloaded=Peer(pos:500,slot:500)
            precondition(!e.preloadTargetMatches(500,ref:"r49"))
            e.preloaded=nil
            e.next()
            precondition(e.loaded == [510])
            print("T10 duplicate B rejected, independent copy retained")
        }
        do {
            let e=fixture(500)
            e.pause()
            DeepAccess.shared.testOwnerID=1
            e.resume()
            precondition(e.order[e.pos]==510 && e.position==0 && e.loaded.isEmpty && e.player.starts==0 && !e.isPlaying)
            DeepAccess.shared.testOwnerID=nil
            precondition(e.refreshPlaylistQueue() && !e.isPlaying && e.loaded.isEmpty)
            print("T12 paused queue and entitlement restoration remain silent")
        }
        do {
            let e=fixture(500);e.loopMode = .one
            DeepAccess.shared.testOwnerID=1
            precondition(e.refreshPlaylistQueue() && e.finishingPlaylistSlot==500)
            precondition(!e.playlistAllows(500))
            precondition(e.endPlaylistPass())
            precondition(e.loaded == [510] && e.finishingPlaylistSlot == nil && !e.order.contains(500))
            print("T12 no repeat of the finishing pass")
        }
        do {
            let e=fixture(499)
            e.preloaded=Peer(pos:500,slot:500)
            PlaylistStore.shared.list.tracks.removeFirst()
            PlaylistStore.shared.list.keys.removeFirst()
            PlaylistStore.shared.playbackRevision+=1
            precondition(e.refreshPlaylistQueue() && e.order.count==511 && e.preloaded != nil)
            DeepAccess.shared.testOwnerID=1
            precondition(e.refreshPlaylistQueue() && e.order.contains(500))
            ListeningSession.current.id+=1
            precondition(!e.refreshPlaylistQueue() && e.order == [510] && e.loaded.isEmpty)
            print("Disabled policy unaffected, revision and owner rechecked")
        }
    }
}
@main struct Run { @MainActor static func main(){Engine.check()} }
'''
with tempfile.TemporaryDirectory(prefix="sonar-playlist-transport-") as temp:
    source = Path(temp) / "Harness.swift"
    source.write_text(stubs + access + commands + cases)
    output = Path(temp) / "check"
    subprocess.run(["swiftc", "-swift-version", "6", str(source), str(playback / "PlaylistQueue.swift"),
                    str(playback / "Queue.swift"), "-o", str(output)], timeout=150, check=True)
    subprocess.run([str(output)], check=True, timeout=30)
