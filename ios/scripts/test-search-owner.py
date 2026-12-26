#!/usr/bin/env python3
"""Задерживаем провайдер после запроса. Выполняем Swift-методы экрана без SwiftUI, сети и аккаунта."""
from pathlib import Path
import os, subprocess, tempfile

root = Path(__file__).resolve().parents[1]
source = (root / 'Sonar/Features/Search/SearchView.swift').read_text()

def method(name):
    a = source.index("    private func " + name + "(")
    return source[a:source.index('\n    }',a)+6].replace('private func ', 'func ', 1)

assert "SearchSession(owner: owner).id(owner)" in source
gate = next(line for line in source.splitlines() if 'var ownsSearch:' in line)
swift = r'''
import Foundation
@MainActor enum RemoteLibraryScope { static var ownerKey = "A|1" }
struct Track: Sendable { let ref:String }
struct SearchResults: Sendable { var title = "" }
enum LinkItem { case track(Track), album(Track), playlist(Track), artist(Track) }
enum ServiceLink { static func looksLikeLink(_ text:String)->Bool { text.hasPrefix("link") } }
enum OfflineSearch { static func match(_ tracks:[Track],query:String)->[Track]{tracks} }
enum Motion { static let spring = 0 }
@MainActor func withAnimation(_ n:Int,_ block:()->Void){block()}
func t(_ s:String)->String{s}

@MainActor final class MusicCore {
    static let shared=MusicCore()
    var reply:CheckedContinuation<Track,Error>?
    var played=[String](), messages=[String]()
    func read() async throws -> Track { try await withCheckedThrowingContinuation { reply=$0 } }
    func ready() async { while reply==nil {await Task.yield()} }
    func finish(_ ref:String?) {
        let pending=reply!
        reply=nil
        if let ref { pending.resume(returning:Track(ref:ref)) } else {pending.resume(throwing:URLError(.timedOut))}
    }
    func resolveLink(_ text:String) async throws -> LinkItem {.playlist(try await read())}
    struct List {let tracks:[Track]}
    func playlist(_ ref:String) async throws -> List {.init(tracks:[try await read()])}
    func album(_ ref:String) async throws -> List {try await playlist(ref)}
    func artist(_ ref:String) async throws -> List {try await playlist(ref)}
    func play(_ tracks:[Track],at:Int,context:String){played += tracks.map(\.ref)}
    func say(_ s:String){messages.append(s)}
}

@propertyWrapper final class State<Value> {
    var wrappedValue: Value
    init(wrappedValue:Value){self.wrappedValue=wrappedValue}
}
@MainActor struct Session {
    let owner:String
    let engine=MusicCore.shared,router=MusicCore.shared
    enum Kind {case tracks,all}
    let source="SC",kind=Kind.all
    let offline=(isOn:false,availableTracks:[Track]())
    @State var query=""
    @State var tracks=[Track]()
    @State var more=SearchResults()
    @State var loading=false
    @State var error:String?=nil
    @State var link:LinkItem?=nil
    @State var task:Task<Void,Never>?=nil
    @State var linkPlay:Task<Void,Never>?=nil
    static func findTracks(_ text:String,in service:String) async throws -> [Track] {[try await MusicCore.shared.read()]}
    static func findMore(_ text:String,in service:String) async throws -> SearchResults { .init(title:text) }
''' + gate + '\n' + method('play') + '\n' + method('search') + r'''
}
@main struct Probe {
    @MainActor static func main() async {
        let core=MusicCore.shared
        for next in ["B|2","A|3"] {
            for query in ["query","link","play"] {
                for fail in [false,true] {
                    RemoteLibraryScope.ownerKey="A|1"
                    let old=Session(owner:"A|1")
                    old.query=query
                    if query=="play" {old.play(.playlist(.init(ref:"old")))} else {old.search(immediately:true)}
                    let pending=old.task ?? old.linkPlay!
                    await core.ready()
                    RemoteLibraryScope.ownerKey=next
                    core.finish(fail ? nil : "old")
                    await pending.value
                    precondition(old.tracks.isEmpty && old.link==nil && old.more.title.isEmpty && old.error==nil)
                    precondition(core.played.isEmpty && core.messages.isEmpty)
                }
            }
        }
        let live=Session(owner:"A|3")
        live.query="new"
        live.search(immediately:true)
        await core.ready()
        core.finish("new")
        await live.task?.value
        precondition(live.tracks.map(\.ref)==["new"] && live.more.title=="new" && !live.loading)
        let item=LinkItem.playlist(Track(ref:"new"))
        live.play(item);await core.ready();let late=live.linkPlay!
        live.search(immediately:true)
        core.finish("abandoned")
        await late.value
        await core.ready();core.finish("new");await live.task?.value
        live.play(item);await core.ready();let current=live.linkPlay!
        core.finish("played");await current.value
        precondition(core.played==["played"] && live.linkPlay==nil)
        print("PASS 12 delayed results, current query, cancelled and accepted link playback")
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    program = Path(tmp) / 'Probe.swift'
    program.write_text(swift)
    exe = Path(tmp) / 'probe'
    subprocess.run([os.environ.get('SWIFTC','swiftc'),'-swift-version','6','-parse-as-library',str(program),'-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True,timeout=30)
