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
assert "set: { enter($0) }" in source and ".onChange(of: offline.revision)" in source
# Локальный ввод не должен автоматически уходить провайдеру или сохраняться в истории каталога.
assert 'VisualLibraryMatches(text: libraryText, owner: owner)' in source
assert 'text: $libraryText' in source and 'libraryText = ""' in source
assert not any(call in source for call in ('enter(libraryText', 'remember(libraryText', 'query = libraryText'))
tiles = method('genreTiles')
assert 'genre = genres[index]' in tiles and 'search(immediately: true)' in tiles
assert 'remember(' not in tiles and 'enter(' not in tiles
gate = next(line for line in source.splitlines() if 'var ownsSearch:' in line)

def declaration(name):
    start = source.index(name + " {")
    return source[start:source.index("\n    }",start)+6].replace("private var", "var", 1)

binding = source[source.index("extension SearchHistory {"):source.index("\n}",source.index("extension SearchHistory {"))+2]
binding = binding.replace("defaults: .standard", "defaults: SearchFixture.defaults")
route = (root / 'Sonar/App/Router.swift').read_text()
router = route[route.index("    private(set) var searchSeed:"):route.index("    /// Открыт полный плеер.",route.index("    private(set) var searchSeed:"))]
assert "router.takeSearch(seed)" in source
assert "guard model.hasLiveImport, !OfflineMode.shared.isOn" in (root / 'Sonar/Features/Library/ImportScreen.swift').read_text()
assert "LibraryStore.shared.liked" not in source and "PlayHistory.shared.recent" not in source
storage = (root / 'Sonar/Features/Settings/System/StorageSettingsView.swift').read_text()
assert "SearchHistory.shared.clear(owner: owner)" in storage and '@AppStorage("search.history")' not in storage
swift = r'''
import Foundation
@MainActor enum RemoteLibraryScope { static var ownerKey = "A|1" }
@MainActor enum SearchFixture {
    static let suite="sonar.tests.search.\(UUID())"
    static let defaults=UserDefaults(suiteName:suite)!
}
@MainActor final class AccountStore {
    static let shared=AccountStore()
    enum Scope { case device, account(String) }
    var smartPlaylistScope=Scope.account("A")
    var user:String?="A"
}
''' + binding + r'''
enum IconName { case soundcloud, yandexMusic, youtubeMusic }
func song(_ ref:String,_ title:String?=nil) -> Track {
    Track(ref:ref,title:title ?? ref,artist:"Синтетика",artists:[],durationMs:10000,explicit:false,available:true)
}
enum LinkItem { case track(Track), album(Track), playlist(Track), artist(Track) }
@MainActor final class OfflineMode {
    static let shared=OfflineMode()
    var isOn=false, revision:UInt64=0
    func set(_ on:Bool) { if on != isOn {revision += 1;isOn=on} }
}
struct TrackMenuItem { let track:Track; let lookupOwner:String }
@MainActor enum OfflineFlag { static var isOn: Bool { OfflineMode.shared.isOn } }
@MainActor final class Router {
''' + router + r'''
}
struct Snapshot: Sendable {
    let refs:Set<String>
    func hasAudio(_ ref:String)->Bool { refs.contains(ref) }
}
struct DownloadStore {
    static let shared=DownloadStore()
    let downloaded=[song("expired","Аврора"),song("live","Аврора (Live)"),song("artist","Фонарь")]
    let fileSnapshot=Snapshot(refs:["live","artist"])
}
struct WaveCache {
    static let shared=WaveCache()
    let tracks=[song("wave","Аврора"),song("live","Аврора (Live)")]
    let fileSnapshot=Snapshot(refs:["wave","live"])
}
func t(_ s:String)->String{s}

@MainActor final class MusicCore {
    static let shared=MusicCore()
    var replies=[CheckedContinuation<Track,Error>]()
    var requests=[String]()
    var epoch=UUID()
    func soundCloudSessionEpoch()->UUID {epoch}
    let yandexEpoch=UUID()
    func yandexSessionEpoch()->UUID {yandexEpoch}
    var played=[String](), messages=[String]()
    func read(_ query:String) async throws -> Track {
        requests.append(query)
        return try await withCheckedThrowingContinuation { replies.append($0) }
    }
    func ready(_ n:Int=1) async { while replies.count<n {await Task.yield()} }
    func finish(_ ref:String?, index:Int=0) {
        let pending=replies.remove(at:index)
        if let ref { pending.resume(returning:song(ref)) } else {pending.resume(throwing:URLError(.timedOut))}
    }
    func resolveLink(_ text:String) async throws -> LinkItem {.playlist(try await read(text))}
    struct List {let tracks:[Track]}
    func playlist(_ ref:String) async throws -> List {.init(tracks:[try await read(ref)])}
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
    enum Source {case soundcloud, yandex}
    @State var source=Source.soundcloud
    @State var versionLookup=false
    @State var versionSource:Source?=nil
    @State var versionSetup:UUID?=nil
    @State var versionChoices:[Source]=[]
    @State var catalogProvider:ExternalCatalogLink.Provider?=nil
    @State var yandexResultEpoch:UUID?=nil
    static func availableVersionSources() async -> [Source] { [.soundcloud,.yandex] }
    @State var kind=Kind.all
    let offline=OfflineMode()
    @State var onlineRevision:UInt64?=nil
    @State var focused=true
    var isLink:Bool {ServiceLink.looksLikeLink(query)}
    @State var genre:SearchGenre?=nil
    @State var query=""
    @State var tracks=[Track]()
    @State var more=SearchResults()
    @State var loading=false
    @State var error:String?=nil
    @State var link:LinkItem?=nil
    @State var task:Task<Void,Never>?=nil
    @State var linkPlay:Task<Void,Never>?=nil
    static func findGenre(_ genre:SearchGenre,in service:Source) async throws -> [Track] {
        [try await MusicCore.shared.read("genre:"+genre.chartKey)]
    }
    static func findTracks(_ text:String,in service:Source) async throws -> [Track] {
        let track=try await MusicCore.shared.read(text)
        return ["Аврора","fdhjhf"].contains(text)
            ? [song("feat","Аврора feat. Север"),song("other"),song("title","Аврора")] : [track]
    }
    static func findMore(_ text:String,in service:Source) async throws -> SearchResults {
        MusicCore.shared.requests.append("more:"+text)
        return .init(artists:[.init(ref:text,name:text)])
    }
''' + gate + '\n' + method('clearVersionLookup') + '\n' + declaration('    private var yandexResultCurrent: Bool') + '\n' + method('play') + '\n' + method('enter') + '\n' + method('search') + '\n' + method('remember') + '\n' + declaration('    private var history: [String]') + '\n' + declaration('    private var suggestion: Autocomplete.Suggestion?') + r'''
}
@main struct Probe {
    @MainActor static func main() async {
        let core=MusicCore.shared
        defer { SearchFixture.defaults.removePersistentDomain(forName:SearchFixture.suite) }
        let a=Session(owner:"A|1")
        a.onlineRevision=0
        a.query="Сев"
        a.remember("Север")
        precondition(a.history==["Север"] && a.suggestion?.full=="Север")
        a.offline.set(true)
        precondition(a.suggestion==nil)
        a.offline.set(false)
        precondition(a.suggestion==nil)
        AccountStore.shared.smartPlaylistScope = .account("B")
        RemoteLibraryScope.ownerKey="B|2"
        let b=Session(owner:"B|2")
        b.onlineRevision=0
        b.query="Сев"
        a.remember("Северный")
        precondition(b.history.isEmpty && b.suggestion==nil && a.history.isEmpty)
        b.remember("Юг")
        AccountStore.shared.smartPlaylistScope = .account("A")
        RemoteLibraryScope.ownerKey="A|3"
        let again=Session(owner:"A|3")
        precondition(again.history==["Север"])
        print("PASS search history and suggestion scoped to active verified account, offline hint disabled")
        let router=Router()
        router.requestSearch("A")
        let original=router.searchSeed!
        RemoteLibraryScope.ownerKey="B|4"
        precondition(router.takeSearch(original)==nil && router.searchSeed==nil)
        router.requestSearch("B")
        let online=router.searchSeed!
        OfflineMode.shared.set(true);OfflineMode.shared.set(false)
        precondition(router.takeSearch(online)==nil && router.searchSeed==nil)
        router.requestSearch("current")
        let currentSeed=router.searchSeed!
        precondition(router.takeSearch(currentSeed)=="current" && router.searchSeed==nil)
        print("PASS delayed search seed ignored across account or mode changes, accepted once in same session")
        for next in ["B|2","A|3"] {
            for query in ["query","https://soundcloud.com/fixture/track","play"] {
                for fail in [false,true] {
                    RemoteLibraryScope.ownerKey="A|1"
                    let old=Session(owner:"A|1")
                    if query=="play" {
                        old.onlineRevision=old.offline.revision
                        old.play(.playlist(song("old")))
                    } else {old.enter(query,immediately:true)}
                    let pending=old.task ?? old.linkPlay!
                    await core.ready()
                    RemoteLibraryScope.ownerKey=next
                    core.finish(fail ? nil : "old")
                    await pending.value
                    precondition(old.tracks.isEmpty && old.link==nil && old.more.artists.isEmpty && old.error==nil)
                    precondition(core.played.isEmpty && core.messages.isEmpty)
                }
            }
        }
        let live=Session(owner:"A|3")
        live.enter("new",immediately:true)
        await core.ready()
        core.finish("new")
        await live.task?.value
        precondition(live.tracks.map(\.ref)==["new"] && live.more.artists.first?.name=="new" && !live.loading)
        let item=LinkItem.playlist(song("new"))
        live.play(item);await core.ready();let late=live.linkPlay!
        live.search(immediately:true)
        core.finish("abandoned")
        await late.value
        await core.ready();core.finish("new");await live.task?.value
        live.play(item);await core.ready();let current=live.linkPlay!
        core.finish("played");await current.value
        precondition(core.played==["played"] && live.linkPlay==nil)
        print("PASS 12 delayed results, current query, cancelled and accepted link playback")

        live.enter("old",immediately:true);await core.ready()
        let first=live.task!
        live.enter("middle",immediately:true);await core.ready(2)
        let second=live.task!
        live.enter("old",immediately:true);await core.ready(3)
        precondition(live.tracks.isEmpty && live.more.artists.isEmpty)
        core.finish("latest",index:2);await live.task?.value
        core.finish("stale");core.finish(nil);await first.value;await second.value
        precondition(live.tracks.map(\.ref)==["latest"] && live.error==nil && !live.loading)
        live.enter("service",immediately:true);await core.ready()
        live.source = .yandex
        core.finish("wrong-source");await live.task?.value
        precondition(live.tracks.isEmpty)
        live.source = .soundcloud
        live.enter("session",immediately:true);await core.ready()
        core.epoch=UUID()
        core.finish("wrong-epoch");await live.task?.value
        precondition(live.tracks.isEmpty)
        live.enter("abandoned",immediately:true);await core.ready()
        live.offline.set(true);live.offline.set(false)
        core.finish("crossed-offline");await live.task?.value
        precondition(live.tracks.isEmpty)
        print("PASS A→B→A, provider switch, provider session, two mode changes")

        core.requests=[]
        live.enter("debounced")
        live.offline.set(true);live.offline.set(false)
        await live.task?.value
        precondition(core.requests.isEmpty)
        live.offline.set(true)
        live.enter("fdhjhf",immediately:true);await live.task?.value
        precondition(live.tracks.map(\.ref)==["wave","live"])
        live.offline.set(false);live.search(immediately:true);await live.task?.value
        precondition(core.requests.isEmpty && live.tracks.map(\.ref)==["wave","live"])
        live.enter(live.query,immediately:true);await core.ready();core.finish("online");await live.task?.value
        precondition(live.tracks.map(\.ref)==["title","feat","other"])
        precondition(core.requests.sorted()==["fdhjhf","more:fdhjhf"].sorted())
        core.requests=[]
        live.offline.set(true)
        let url="https://soundcloud.com/fixture/offline"
        live.enter(url,immediately:true);await live.task?.value
        live.offline.set(false);live.search(immediately:true);await live.task?.value
        precondition(core.requests.isEmpty && live.link==nil && live.query==url)
        live.enter(url,immediately:true);await core.ready();core.finish("explicit");await live.task?.value
        precondition(core.requests==[url] && live.link != nil)
        core.requests=[]
        live.enter("Аврора",immediately:true);await core.ready();core.finish("online");await live.task?.value
        precondition(live.tracks.map(\.ref)==["title","feat","other"])
        precondition(core.requests.sorted()==["Аврора","more:Аврора"].sorted())
        core.requests=[]
        let beforeGenres=live.history
        live.query=""
        live.genre = .rock
        live.search(immediately:true)
        await core.ready()
        let oldGenre=live.task
        live.genre = .pop
        live.search(immediately:true)
        await core.ready(2)
        core.finish("pop-only",index:1)
        await live.task?.value
        core.finish("late-rock")
        await oldGenre?.value
        precondition(core.requests==["genre:rock","genre:pop"])
        precondition(live.tracks.map(\.ref)==["pop-only"] && live.query.isEmpty && live.history==beforeGenres)
        live.enter("manual",immediately:true)
        await core.ready()
        core.finish("manual")
        await live.task?.value
        precondition(live.genre==nil && live.tracks.map(\.ref)==["manual"])
        core.requests=[]
        live.query=""
        live.genre = .jazz
        live.offline.set(true)
        live.search(immediately:true)
        await live.task?.value
        precondition(live.genre==nil && core.requests.isEmpty && live.tracks.isEmpty && !live.loading)
        print("PASS genre-only request, late response discarded, history preserved, keyboard and offline reset")
        print("PASS no replay of offline text or link, explicit submit, original query only, stable provider order")
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    program = Path(tmp) / 'Probe.swift'
    program.write_text(swift)
    exe = Path(tmp) / 'probe'
    files = ['Models/Track', 'Models/ServiceRegistry', 'Providers/Links', 'Search/Autocomplete', 'Search/SearchMatch', 'Search/SearchHistory', 'Search/SearchFilters', 'Search/SearchSeed', 'Search/SearchGenre']
    subprocess.run([os.environ.get('SWIFTC','swiftc'),'-swift-version','6','-parse-as-library',
                    *[str(root / 'Sonar/Core' / (name+'.swift')) for name in files],
                    str(program),'-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True,timeout=30)
