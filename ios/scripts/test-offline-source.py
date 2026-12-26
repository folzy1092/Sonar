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
@MainActor enum OfflineFlag {static var isOn=false}
@MainActor final class Store {
    var url:URL?
    func localURL(_ ref:String,touch:Bool=false)->URL?{url}
    func quality(_ ref:String)->String?{nil}
    func use(_ ref:String)->(url:URL,quality:String)?{url.map{($0,"")}}
    func source(for ref:String)->Int?{nil}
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
    var cache:Store?, kind="url",calls=0, change=true
    func playable(_ track:Track,fresh:Bool,safe:Bool,broken:Bool,pin:Int?) async throws -> Playable {
        calls+=1
        await Task.yield()
        if change {OfflineFlag.isOn=true}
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
                OfflineFlag.isOn=false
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
        let before=core.calls
        let denied=try? await source(for:Track(),fresh:false)
        precondition(denied==nil && core.calls==before)
        OfflineFlag.isOn=false
        core.change=false;core.cache=nil;core.kind="url"
        let online=try? await source(for:Track(),fresh:false)
        precondition(online != nil && core.calls==before+1)
        print("offline after await: \(failed)/18 failures, online and offline controls passed")
        if failed>0 {exit(1)}
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    probe=Path(tmp)/'probe.swift'
    probe.write_text(swift)
    exe=Path(tmp)/'probe'
    subprocess.run(['swiftc','-swift-version','6','-parse-as-library',str(probe),'-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True,timeout=30)
