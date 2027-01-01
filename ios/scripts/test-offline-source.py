#!/usr/bin/env python3
"""O02, TRIAL23. Отложенный ответ передаёт управление между выбором источника и созданием AVPlayerItem."""
from pathlib import Path
import subprocess, tempfile, wave

root = Path(__file__).resolve().parents[1]
engine = (root/'Sonar/Playback/PlaybackEngine.swift').read_text()
i = engine.index('    private static func source(for track: Track')
body = engine[i:engine.index('\n    }',i)+6]
# Служебные поля журнала не участвуют в выборе источника.
a = body.index('        let observer:')
b = body.find('        let response:',a)
if b<0: b=body.index('        return try await HTTP.$playbackObserver.withValue(observer)',a)
body = body[:a] + body[b:].replace('HTTP.$playbackObserver.withValue(observer)', 'observe')
# Переключение берём из движка. AVPlayer заменён счётчиком установленных источников.
queue = (root/'Sonar/Playback/Queue.swift').read_text()
intent = queue[queue.index('enum PlaybackLoadIntent'):].split('\n}',1)[0] + '\n}'
changed = engine[engine.index('    func sourceChanged('):].split('\n    }',1)[0].replace('        Journal.shared.action(.source)','') + '\n    }'
load = engine[engine.index('    private func load(autoplay:'):].split('\n    }',1)[0]
start = load[load.index('        let restoredBeforeLoad'):load.index('        blend.abort()')]
start = '\n'.join(line for line in start.splitlines() if line.strip().startswith((
    'let restoredBeforeLoad', 'let deferredBeforeLoad', 'pendingLegacySeek =', 'loadToken +=',
    'let token =', 'let selection =', 'let start =', 'pendingStart =')))
position = load[load.index('        itemStatus = nil'):].split('\n        duration =',1)[0].splitlines()[-1]
attached = load[load.index('                let latestSelection ='):load.index('                let item = incoming')].replace('incoming?.handoffTime ?? ', '')
seek = engine[engine.index('            case .deferred:',engine.index('private func seek(to seconds:')):].split('            case .discard:',1)[0]
seek = '\n'.join(line for line in seek.splitlines() if line.strip().startswith(('position =', 'pendingLegacySeek =', 'pendingStart =')))
swift = r'''
import Foundation
import AVFoundation
struct Track: Sendable {
    var ref="sc:123",title="Fixture",artist="Fixture Artist",durationMs=120000,explicit=false,available=true
    struct Artist: Sendable {let ref:String;var name=""};var artists=[Artist]()
    struct Album: Sendable {let ref:String;let title:String};var album:Album?=nil;var releaseYear:Int?=nil
}
extension Int {static let ym=4}
final class UserDefaults {
    @MainActor static let standard=UserDefaults()
    @MainActor var censor=false
    @MainActor func bool(forKey key:String)->Bool {key=="service.yandex.censor_tracks" && censor}
    func data(forKey key:String)->Data? {nil}
}
struct SettingsStore {static let shared=Self();func bool(_ key:String)->Bool{false}}
enum TrackCachePlan {static let enabledKey="cache"}
@MainActor final class Journal {static let shared=Journal()
    func trace(_ attempt:Int,_ event:StaticString,_ fields:[PlaybackTrace.Field]){}}
enum StreamSource: Sendable {case file(url:URL,quality:String), hls(url:URL,quality:String)}
struct ServiceError:Error {let message:String}
func t(_ text:String)->String{text}
enum PlaybackTrace {typealias Attempt=Int;struct Field {init(_ key:StaticString,fixed:StaticString){};init(_ key:StaticString,_ value:Bool){}}}
enum SettingValue:Codable { case bool(Bool) }
@MainActor final class Store {
    var url:URL?
    func localURL(_ ref:String,touch:Bool=false)->URL?{url}
    func quality(_ ref:String)->String?{nil}
    func use(_ ref:String)->(url:URL,quality:String)?{url.map{($0,"")}}
    var pin:Int?
    func source(for ref:String)->Int?{pin}
}
@MainActor enum DownloadStore {static let shared=Store()}
@MainActor enum WaveCache {static let shared=Store()}
@MainActor enum RecentCache {static let shared=Store()}
@MainActor enum BlendStitchCache {static let shared=Store()}
@MainActor enum TrackCache {static let shared=Store()}
@MainActor enum LibraryStore {static let shared=Store()}
enum BlendStitchPlan {
    static func source(ref:String,blendOn:Bool,fresh:Bool,stitched:URL?)->StreamSource?{
        blendOn && !fresh ? stitched.map{.file(url:$0,quality:"")} : nil
    }
}
@MainActor final class MusicCore {
    struct Playable: Sendable {let source:StreamSource,via:Int?}
    static let shared=MusicCore()
    let local=URL(fileURLWithPath:CommandLine.arguments[1])
    let network=URL(string:"https://sonar-test.invalid/fixture")!
    var delayed:CheckedContinuation<Void,Never>?
    var held=[Int:CheckedContinuation<Void,Never>]()
    var returned=[Int]()
    var cache:Store?, kind="url",calls=0, change=true
    var editionOnlyRequests=[Bool]()
    func playable(_ track:Track,fresh:Bool,safe:Bool,broken:Bool,pin:Int?,editionOnly:Bool=false) async throws -> Playable {
        calls+=1;editionOnlyRequests.append(editionOnly)
        if kind=="editionMissing" {throw ServiceError(message:"no alternate")}
        if kind=="editionToggle" {UserDefaults.standard.censor.toggle()}
        if kind=="editionDownload" {DownloadStore.shared.url=local}
        if kind.hasPrefix("edition") {return Playable(source:.file(url:network,quality:"alternate"),via:nil)}
        if kind=="hold", let pin {
            await withCheckedContinuation { held[pin]=$0 }
            returned.append(pin)
            if pin==1 {throw ServiceError(message:"expired")}
            return Playable(source:.file(url:network,quality:"late"),via:pin)
        }
        if kind=="expired" {
            await withCheckedContinuation { delayed=$0 }
            throw ServiceError(message:"expired")
        }
        await Task.yield()
        if change {OfflineFlag.set(true)}
        if kind=="back" { OfflineFlag.set(false) }
        if kind=="switch" {LibraryStore.shared.pin=2}
        cache?.url=local
        if kind=="cancel" {throw URLError(.cancelled)}
        let source:StreamSource = kind=="url" ? .file(url:network,quality:"") : .hls(url:network,quality:"")
        return Playable(source:source,via:nil)
    }
}
''' + intent + r'''
@main @MainActor final class Engine {
    let current:Track? = Track()
    var isLoading=false,isPlaying=true,position=49.75,loadToken=0
    var loadIntent = PlaybackLoadIntent.play
    var pendingStart:PlaybackLegacyOwnership.PendingSeek?, pendingLegacySeek:PlaybackLegacyOwnership.PendingSeek?
    var legacySelection:PlaybackLegacyOwnership.Selection? { .init(generation:loadToken,slot:1,queue:7,trackIndex:1,ref:current!.ref) }
    var resolving:Task<Void,Never>?
    var attached=[URL](),failed=0
''' + changed + r'''
    func seek(_ target:Double) {
        let intended=legacySelection!
''' + seek + r'''
    }
    func load(autoplay:Bool) {
        resolving?.cancel()
        let fresh=false
        let track=current!
''' + start + '\n' + position + r'''
        loadIntent = .init(autoplay:autoplay)
        isPlaying=false;isLoading=true
        resolving=Task {
            do {
                let playable=try await Self.source(for:track,fresh:fresh)
                guard token==self.loadToken else{return}
''' + attached + r'''
                guard case let .file(url,_)=playable.source else {fatalError("not file")}
                attached.append(url)
                position=attachedStart
                isPlaying=loadIntent.autoplay
                isLoading=false
            } catch {
                if token==loadToken {failed+=1}
            }
        }
    }
    static func trial(offlineFirst:Bool) async {
        let pins = offlineFirst ? [1] : [1,2]
        let core=MusicCore.shared
        for pause in [false,true] {
            for seek in [nil,0.0,0.15,29.5] as [Double?] {
                let e=Engine(),before=core.calls
                core.kind="hold"; core.returned=[]
                OfflineFlag.set(false)
                DownloadStore.shared.url=nil
                for pin in pins {
                    LibraryStore.shared.pin=pin
                    e.sourceChanged("sc:123")
                    while core.held[pin]==nil {await Task.yield()}
                    precondition(e.position==49.75)
                }
                if pause {e.loadIntent = .paused}
                if let seek {e.seek(seek)}
                DownloadStore.shared.url=core.local
                OfflineFlag.set(true)
                if offlineFirst {
                    // Старая ссылка истекла, ответ ещё в пути. Смена сервиса
                    // после разрыва не должна запускать второй запрос.
                    LibraryStore.shared.pin=2
                    e.sourceChanged("sc:123")
                }
                for _ in 0..<200 where e.attached.isEmpty {try? await Task.sleep(for:.milliseconds(5))}
                precondition(e.attached==[core.local] && !e.isLoading && core.returned.isEmpty)
                let file=try! AVAudioFile(forReading:e.attached[0])
                file.framePosition=Int64((e.position*file.processingFormat.sampleRate).rounded())
                let buffer=AVAudioPCMBuffer(pcmFormat:file.processingFormat,frameCapacity:32)!
                try! file.read(into:buffer)
                precondition(buffer.frameLength==32 && buffer.floatChannelData![0][0]==0.03125)
                OfflineFlag.set(false)
                for pin in pins.reversed() {core.held.removeValue(forKey:pin)!.resume()}
                while core.returned.count<pins.count {await Task.yield()}
                precondition(e.position==(seek ?? 49.75) && e.isPlaying != pause)
                precondition(LibraryStore.shared.pin==2 && e.failed==0 && e.attached==[core.local] && core.calls==before+pins.count)
            }
        }
        print("TRIAL23: offline",offlineFirst ? "before" : "after","source change, expired and late replies, manual pin, pause and 4 seek positions: 8/8")
    }
    static func observe(_ block:() async throws -> MusicCore.Playable) async rethrows -> MusicCore.Playable {try await block()}
''' + body + r'''
    static func main() async {
        let core=MusicCore.shared
        let stores:[Store?]=[nil,DownloadStore.shared,WaveCache.shared,TrackCache.shared,RecentCache.shared,BlendStitchCache.shared]
        var failed=0
        for kind in ["url","hls","cancel"] {
            for cache in stores {
                OfflineFlag.set(false)
                core.kind=kind;core.cache=cache
                let item=try? await source(for:Track(),fresh:true,blend:true)
                let success:Bool
                switch item?.source {
                case .file(let url,_): success=cache != nil && url==core.local
                case .hls: success=false
                case nil: success=cache==nil
                }
                if !success {failed+=1}
                cache?.url=nil
            }
        }
        for cache in stores {
            OfflineFlag.set(false)
            core.kind="back";core.cache=cache
            let item=try? await source(for:Track(),fresh:true,blend:true)
            if let cache {
                guard case let .file(url,_) = item?.source, url == core.local else {fatalError("late result")}
                cache.url=nil
            } else {precondition(item == nil)}
        }
        core.change=false;core.kind="switch";core.cache=nil
        LibraryStore.shared.pin=1
        let changed=try? await source(for:Track(),fresh:true,blend:false)
        precondition(changed==nil && LibraryStore.shared.pin==2)
        let prior=core.calls
        core.kind="expired"
        let old=Task {try await source(for:Track(),fresh:true)}
        while core.delayed == nil { await Task.yield() }
        old.cancel()
        LibraryStore.shared.pin=3
        core.kind="url"
        let latest=try? await source(for:Track(),fresh:false)
        guard case let .file(url,_)=latest?.source, url==core.network else {fatalError("new source missing")}
        core.delayed?.resume()
        do { _ = try await old.value; fatalError("old response") }
        catch is CancellationError {}
        catch {fatalError("old failure escaped")}
        precondition(core.calls==prior+2 && LibraryStore.shared.pin==3)
        OfflineFlag.set(true)
        let before=core.calls
        let denied=try? await source(for:Track(),fresh:false)
        precondition(denied==nil && core.calls==before)
        OfflineFlag.set(false)
        core.change=false;core.cache=nil;core.kind="url"
        let online=try? await source(for:Track(),fresh:false)
        precondition(online != nil && core.calls==before+1)
        // Real source selection + actual metadata matching policy, no network or music.
        let ym=Track(ref:"ym:1",title:"Fixture (Clean)",explicit:false)
        LibraryStore.shared.pin=nil; UserDefaults.standard.censor=false
        WaveCache.shared.url=core.local; core.change=false; core.cache=nil
        for kind in ["editionFound","editionMissing","editionDownload","editionToggle"] {
            core.kind=kind; DownloadStore.shared.url=nil; UserDefaults.standard.censor=false
            let before=core.calls
            let result=try? await source(for:ym,fresh:false)
            precondition(core.calls==before+1 && core.editionOnlyRequests.last==true)
            if kind=="editionToggle" {precondition(result==nil)}
            else if case let .file(url,_) = result?.source {
                precondition(url == (kind=="editionFound" ? core.network : core.local))
            } else {fatalError("edition source missing")}
        }
        // Explicit downloads and offline cached files never query another edition.
        UserDefaults.standard.censor=false; DownloadStore.shared.url=core.local
        let priorEdition=core.calls
        let downloaded=try? await source(for:ym,fresh:false)
        precondition(downloaded != nil && core.calls==priorEdition)
        DownloadStore.shared.url=nil; OfflineFlag.set(true)
        let offlineEdition=try? await source(for:ym,fresh:false)
        precondition(offlineEdition != nil && core.calls==priorEdition)
        WaveCache.shared.url=nil; OfflineFlag.set(false); UserDefaults.standard.censor=false
        print("offline after await: \(failed)/18 failures, six reconnect races, pin switch, expired result after replacement and online/offline controls passed")
        if failed>0 {exit(1)}
        await trial(offlineFirst:false)
        await trial(offlineFirst:true)
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    probe=Path(tmp)/'probe.swift'
    probe.write_text(swift)
    exe=Path(tmp)/'probe'
    subprocess.run(['swiftc','-swift-version','6','-parse-as-library',str(root/'Sonar/Core/Offline/OfflineFlag.swift'),str(root/'Sonar/Playback/PlaybackLegacyOwnership.swift'),str(root/'Sonar/Core/Providers/YandexEditions.swift'),str(probe),'-o',str(exe)],check=True)
    # Одна минута тестовых импульсов. Декодируем отсчёты с выбранной позиции до возврата сети.
    audio=Path(tmp)/'fixture.wav'
    with wave.open(str(audio),'wb') as output:
        output.setparams((1,2,8000,0,'NONE','NONE'))
        output.writeframes((bytes([0,4])+bytes(798))*1200)
    subprocess.run([str(exe),str(audio)],check=True,timeout=30)
