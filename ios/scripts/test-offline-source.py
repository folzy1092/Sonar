#!/usr/bin/env python3
"""O02. Отложенный ответ передаёт управление между выбором источника и созданием AVPlayerItem."""
from pathlib import Path
import subprocess, tempfile

root = Path(__file__).resolve().parents[1]
engine = (root/'Sonar/Playback/PlaybackEngine.swift').read_text()
i = engine.index('    private static func source(for track: Track')
body = engine[i:engine.index('\n    }',i)+6]
# Служебные поля журнала не участвуют в выборе источника.
a = body.index('        let observer:')
b = body.find('        let response:',a)
if b<0: b=body.index('        return try await HTTP.$playbackObserver.withValue(observer)',a)
body = body[:a] + body[b:].replace('HTTP.$playbackObserver.withValue(observer)', 'observe')
swift = r'''
import Foundation
struct Track {let ref="sc:123"}
enum StreamSource {case file(url:URL,quality:String), hls(url:URL,quality:String)}
struct ServiceError:Error {let message:String}
func t(_ text:String)->String{text}
enum PlaybackTrace {typealias Attempt=Int}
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
    struct Playable {let source:StreamSource,via:Int?}
    static let shared=MusicCore()
    let local=URL(fileURLWithPath:"/fixture.wav")
    let network=URL(string:"https://sonar-test.invalid/fixture")!
    var delayed:CheckedContinuation<Void,Never>?
    var cache:Store?, kind="url",calls=0, change=true
    func playable(_ track:Track,fresh:Bool,safe:Bool,broken:Bool,pin:Int?) async throws -> Playable {
        calls+=1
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
@main @MainActor struct Engine {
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
        print("offline after await: \(failed)/18 failures, six reconnect races, pin switch, expired result after replacement and online/offline controls passed")
        if failed>0 {exit(1)}
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    probe=Path(tmp)/'probe.swift'
    probe.write_text(swift)
    exe=Path(tmp)/'probe'
    subprocess.run(['swiftc','-swift-version','6','-parse-as-library',str(root/'Sonar/Core/Offline/OfflineFlag.swift'),str(probe),'-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True,timeout=30)
