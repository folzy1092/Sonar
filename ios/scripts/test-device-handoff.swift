import Foundation

struct Track {
    var ref = "sc:123", title = "Песня", artist = "Группа", durationMs = 180000
    var explicit = false, available = true
}
struct PlaybackSnapshot { let track: Track? }
enum RestoreMode { case queue }
enum PlaybackLegacyOwnership { struct Selection: Equatable { let row:Int } }
struct ListeningSession: Equatable {
    @MainActor static var current = Self(id:1)
    var id:Int
    var owner: (accountKey:String?,other:Int) { ("one",1) }
}
@MainActor final class AccountStore {
    static let shared = AccountStore()
    var signedIn = true
    func handoff(_ request:HandoffRequest) async throws -> HandoffReply { fatalError() }
}
enum OfflineFlag { static let isOn = false }
@MainActor final class SettingsStore {
    static let shared = SettingsStore()
    var privateMode = false
    func string(_ key:String)->String { privateMode ? "nobody" : "everyone" }
}
func t(_ text:String)->String { text }
@MainActor final class Item {
    enum Status { case readyToPlay }
    let status = Status.readyToPlay
    enum Property { case isPlayable, duration }
    var asset: Item { self }
    func load(_ p:Property, _ q:Property) async throws -> (Bool, (seconds:Double, valid:Bool)) {
        (true,(MusicCore.shared.seconds,true))
    }
}
@MainActor final class MusicCore {
    static let shared = MusicCore()
    struct Playable { let source:String;let via:String? }
    var seconds = 180.0
    var candidate = Track()
    func track(ref:String) async -> Track? { candidate }
    func stream(_ ref:String,fresh:Bool) async throws -> String {ref}
}
@MainActor final class PlaybackEngine {
    var finishingPlaylistSlot: Int?
    var visiblePlayback = true
    func refreshPlaylistQueue() -> Bool { true }
    static var shared = PlaybackEngine()
    var loadToken=0, intentGeneration=0, handoffPauseSequence=0
    var legacySelection: PlaybackLegacyOwnership.Selection? = .init(row:0)
    var playbackBlocked=false,sharedSessionProtected=false,blendHold=false,holdsOfflineStop=false,isPlaying=false
    var sessionActivation=(interrupted:false,other:false),renderTail:Int?,current:Track?,servedBy:String?
    var playingPreview=false,isLoading=false,provisionalItem:Item?,loadIntent=(autoplay:false,other:false),queueEnded=false,outputSeekPending:Int?
    var playbackPresentation=(canAdvance:false,elapsed:0.0),duration=180.0, currentItem:Item?, lastFailedRef:String?
    var player: PlaybackEngine { self }
    var saved = 0, pauses = 0, starts = 0, failed = false
    struct SharedItem {let ref:String;let playable: MusicCore.Playable;let item:Item;var handoffTime: Double?}
    func currentSnapshot()->PlaybackSnapshot?{.init(track:current)}
    func makeItem(_ source:String)->Item { Item() }
    func play(_ list:[Track],at index:Int,context:String,tapped:Bool,prepared:SharedItem?) {
        current = list[index]; currentItem = prepared!.item
        playbackPresentation.elapsed = prepared!.handoffTime!
        if failed { lastFailedRef = current!.ref; return }
        resume()
    }
    func pause() { pauses += 1; handoffPauseSequence += 1; isPlaying=false; loadIntent.autoplay=false; playbackPresentation.canAdvance=false }
    func resume() { starts += 1; isPlaying=true; loadIntent.autoplay=true; playbackPresentation.canAdvance=true }
    func saveSnapshot(force:Bool) { saved += 1 }
    func dropQueueInMemory() {current = nil}
    func apply(_ s:PlaybackSnapshot,mode:RestoreMode) {current=s.track}
}
@MainActor func send(_ line:String)->Data {
    FileHandle.standardOutput.write(Data((line + "\n").utf8))
    return Data(readLine()!.utf8)
}
@MainActor func wait(limit: Int = 1500, _ test:()->Bool) async {
    for _ in 0..<limit { if test() { return };try? await Task.sleep(for:.milliseconds(2)) }
    fatalError("timeout")
}
@main struct Run {
    @MainActor static func main() async throws {
        let outage = ProcessInfo.processInfo.environment["SONAR_HANDOFF_OUTAGE"] == "1"
        for mode in outage ? ["outage"] : ["ok","lost","slowAck","cancel","different","duration","ref","sourceChanged","sourcePaused","expired","decode","session"] {
            _ = send("reset {}")
            let source = PlaybackEngine(), target = PlaybackEngine()
            source.current = Track()
            source.resume()
            source.playbackPresentation.elapsed = 15
            target.current = Track(ref:"ym:4")
            var lost = Set<String>()
            var disconnected = false
            func coordinator(_ label:String, _ engine: PlaybackEngine) -> DeviceHandoff {
                DeviceHandoff(poll:.milliseconds(outage ? 80 : 8),makePlayer:{
                    PlaybackEngine.shared = engine
                    return PlaybackEngine.Transfer()
                }) { request in
                    if disconnected {
                        precondition(!source.isPlaying)
                        throw URLError(.notConnectedToInternet)
                    }
                    let json = String(decoding:try JSONEncoder().encode(request),as:UTF8.self)
                    let actor = mode == "expired" && request.action == .playing ? "expire" : label
                    let data = send(actor + " " + json)
                    if request.action == .playing { precondition(!source.isPlaying && target.isPlaying) }
                    if mode == "lost", [.release,.playing].contains(request.action), lost.insert(label).inserted {
                        throw URLError(.timedOut)
                    }
                    var reply = try JSONDecoder().decode(HandoffReply.self, from:data)
                    // Последний полученный пакет — разрешение приёмнику начать.
                    // С этого момента обе стороны полностью отрезаны от сервера.
                    if outage, label == "target", reply.phase == .released {
                        reply.remainingMs = 1600
                        disconnected = true
                    }
                    if mode == "slowAck", label == "target" {
                        if reply.phase == .released { reply.remainingMs = 1000 }
                        if request.action == .playing {
                            try await Task.sleep(for: .milliseconds(320))
                            precondition(!source.isPlaying && !target.isPlaying && target.pauses == 1)
                        }
                    }
                    return reply
                }
            }
            let sender = coordinator("source",source), receiver = coordinator("target",target)
            if mode == "ok" {
                let beforeInbox = receiver.generation
                receiver.begin()
                await wait { !receiver.busy }
                precondition(receiver.generation != beforeInbox)
                precondition(receiver.notice == .empty)
            }
            let senderStamp = sender.generation, receiverStamp = receiver.generation
            sender.begin(target:"target")
            await wait { sender.notice == .waiting }
            try await Task.sleep(for:.milliseconds(15))
            receiver.begin()
            await wait { receiver.incoming != nil }
            precondition(source.isPlaying && !target.isPlaying && source.pauses == 0)
            source.playbackPresentation.elapsed = 31.76
            MusicCore.shared.candidate = Track()
            MusicCore.shared.seconds = 180
            switch mode {
            case "cancel": receiver.cancel()
            case "different": MusicCore.shared.candidate.title += " Live"
            case "duration": MusicCore.shared.seconds = 178.999
            case "ref": MusicCore.shared.candidate.ref = "sc:222"
            case "decode": target.failed = true
            case "sourceChanged": source.legacySelection = .init(row:1)
            case "sourcePaused": source.pause()
            case "session": ListeningSession.current.id += 1
            default: break
            }
            receiver.accept()
            if outage {
                await wait { disconnected && target.starts == 1 }
                await wait { !target.isPlaying }
                precondition(!source.isPlaying && target.saved == 0)
            }
            await wait(limit: outage ? 40000 : 1500) { !sender.busy && !receiver.busy }
            precondition(sender.generation != senderStamp && receiver.generation != receiverStamp)
            if outage {
                precondition(!source.isPlaying && !target.isPlaying)
                precondition(sender.notice == .failed && receiver.notice == .failed)
                precondition(target.current?.ref == "ym:4" && target.saved == 0)
                precondition(source.starts == 1 && target.starts == 1)
            } else if ["ok","lost","slowAck"].contains(mode) {
                precondition(!source.isPlaying && target.isPlaying && target.saved == 1)
                precondition(source.pauses == 1 && target.starts == (mode == "slowAck" ? 2 : 1) && target.playbackPresentation.elapsed == 31.76)
            } else {
                precondition(source.isPlaying == (mode != "sourcePaused") && !target.isPlaying)
                precondition(target.current?.ref == "ym:4" && target.saved == 0)
            }
            print("PASS", mode)
        }
        let source = PlaybackEngine()
        PlaybackEngine.shared = source
        source.current = Track(ref:"local:1")
        source.resume()
        precondition(PlaybackEngine.Transfer().offer == nil)
        source.current = Track()
        source.playingPreview = true
        precondition(PlaybackEngine.Transfer().offer == nil)
        source.playingPreview = false
        source.blendHold = true
        precondition(PlaybackEngine.Transfer().offer == nil)
        source.blendHold = false
        source.visiblePlayback = false
        precondition(PlaybackEngine.Transfer().offer == nil)
        source.visiblePlayback = true
        let prior = PlaybackEngine.Transfer()
        precondition(prior.offer != nil)
        PrivateSession.shared.set(true)
        precondition(prior.offer == nil && PlaybackEngine.Transfer().offer == nil)
        PrivateSession.shared.set(false)
        precondition(prior.offer == nil && PlaybackEngine.Transfer().offer != nil)
        SettingsStore.shared.privateMode = true
        precondition(PlaybackEngine.Transfer().offer == nil)
        print("PASS local, preview, unfinished Blend, private")
    }
}
