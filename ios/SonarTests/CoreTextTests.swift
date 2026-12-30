import XCTest
@testable import Sonar

/// Названия, ссылки и сопоставление SoundCloud → Яндекс — те же случаи, что в Rust-тестах
/// (`lyrics/mod.rs`, `providers/links.rs`, `providers/matching.rs`).
final class CoreTextTests: XCTestCase {
    func testTitlesAndArtists() {
        XCTAssertEqual(TrackText.cleanTitle("gates (prod. nepuhz)"), "gates")
        XCTAssertEqual(TrackText.cleanTitle("Song feat. X"), "Song")
        XCTAssertEqual(TrackText.artistVariants("Big Baby Tape, Kizaru"), ["Big Baby Tape, Kizaru", "Big Baby Tape"])
        XCTAssertEqual(TrackText.artistVariants("Solo"), ["Solo"])
        let keyword = TrackText.keywordTitle("+ elox1m PAGER =( #2016")
        XCTAssertEqual(keyword.keywords, "elox1m PAGER")
        XCTAssertEqual(keyword.core, "PAGER")
        XCTAssertEqual(keyword.feats, ["elox1m"])
        XCTAssertEqual(TitleSplit.reuploadVariants(artist: "x", title: "Кизару - Дежавю").first, TitlePair("Кизару", "Дежавю"))
        XCTAssertTrue(TitleSplit.reuploadVariants(artist: "x", title: "no dash").isEmpty)
        XCTAssertEqual(TrackText.firstArtist("A feat. B"), "A")
        XCTAssertEqual(TrackText.keywordTitle("Song (feat. Guest) 🔥").feats, ["Guest"])
        XCTAssertEqual(TrackText.keywordTitle("Song (feat. Guest) 🔥").core, "Song")
    }

    func testSimilarity() {
        XCTAssertEqual(TrackText.similarity("abc", "abc"), 1, accuracy: 1e-9)
        XCTAssertLessThan(TrackText.similarity("gates", "gatesaltered"), 0.8)
        XCTAssertGreaterThan(TrackText.similarity(TrackText.norm("Дежавю!"), TrackText.norm("дежавю")), 0.99)
        XCTAssertEqual(TrackText.norm("Ёлка, 2!"), "елка2")
    }

    func testYandexLinks() {
        XCTAssertEqual(ServiceLink.parse("https://music.yandex.ru/album/123/track/456?utm_source=x"), .ref("ym:456"))
        XCTAssertEqual(ServiceLink.parse("https://music.yandex.com/track/789"), .ref("ym:789"))
        XCTAssertEqual(ServiceLink.parse("music.yandex.ru/album/123"), .ref("ymalb:123"))
        XCTAssertEqual(ServiceLink.parse("https://music.yandex.by/artist/42/tracks"), .ref("yma:42"))
        XCTAssertEqual(ServiceLink.parse("https://music.yandex.ru/users/folzy/playlists/1003"), .ref("ympl:folzy:1003"))
        XCTAssertNil(ServiceLink.parse("https://music.yandex.ru/home"))
        XCTAssertNil(ServiceLink.parse("https://music.yandex.ru/album/abc"))
    }

    func testSoundCloudLinks() {
        XCTAssertEqual(ServiceLink.parse("https://soundcloud.com/lil-peep/star-shopping?si=abc&utm_medium=text"),
                       .soundCloud("https://soundcloud.com/lil-peep/star-shopping"))
        XCTAssertEqual(ServiceLink.parse("https://m.soundcloud.com/x/sets/y"), .soundCloud("https://m.soundcloud.com/x/sets/y"))
        guard case .soundCloud = ServiceLink.parse("https://on.soundcloud.com/AbC123") else {
            return XCTFail("короткая ссылка SoundCloud")
        }
        XCTAssertNil(ServiceLink.parse("https://soundcloud.com/"))
        XCTAssertNil(ServiceLink.parse("https://youtube.com/watch?v=1"))
    }

    func testShortSoundCloudLinks() {
        XCTAssertTrue(ServiceLink.isShortSoundCloud("https://on.soundcloud.com/cvWmCDu2mtkVReZy50"))
        XCTAssertTrue(ServiceLink.isShortSoundCloud("https://snd.sc/abc"))
        XCTAssertFalse(ServiceLink.isShortSoundCloud("https://soundcloud.com/lil-peep/star-shopping"))
        let landed = "https://soundcloud.com/voidvoiceforever/rotting-cryariandel?ref=clipboard&p=i&c=0&si=6E19&utm_source=clipboard"
        XCTAssertEqual(ServiceLink.expandedSoundCloud(landed), "https://soundcloud.com/voidvoiceforever/rotting-cryariandel")
        XCTAssertNil(ServiceLink.expandedSoundCloud("https://on.soundcloud.com/abc"))
        XCTAssertNil(ServiceLink.expandedSoundCloud("https://soundcloud.com/"))
        XCTAssertNil(ServiceLink.expandedSoundCloud("https://example.com/a/b"))
    }

    // Те же случаи, что `spotify_links` / `youtube_links` / `apple_links` в `providers/links.rs` (FIXES Э5б §2.3).
    func testSpotifyLinks() {
        let id = "37i9dQZF1DXcBWIGoYBM5M"
        XCTAssertEqual(ServiceLink.parse("https://open.spotify.com/playlist/\(id)?si=abc"), .ref("sppl:\(id)"))
        XCTAssertEqual(ServiceLink.parse("https://open.spotify.com/intl-de/track/\(id)"), .ref("sp:\(id)"))
        XCTAssertEqual(ServiceLink.parse("open.spotify.com/album/\(id)"), .ref("spalb:\(id)"))
        XCTAssertEqual(ServiceLink.parse("spotify:artist:\(id)"), .ref("spa:\(id)"))
        XCTAssertEqual(ServiceLink.parse("https://open.spotify.com/collection/tracks"), .ref("sppl:likes"))
        XCTAssertNil(ServiceLink.parse("https://open.spotify.com/playlist/short"))
        XCTAssertNil(ServiceLink.parse("https://open.spotify.com/show/\(id)"))
    }

    func testYouTubeLinks() {
        XCTAssertEqual(ServiceLink.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RD"), .ref("yt:dQw4w9WgXcQ"))
        XCTAssertEqual(ServiceLink.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDAMVMdQw4w9WgXcQ"), .ref("yt:dQw4w9WgXcQ"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=PLabc_123&index=2"), .ref("ytpl:PLabc_123"))
        XCTAssertEqual(ServiceLink.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=OLAK5uy_abc"), .ref("ytpl:OLAK5uy_abc"))
        XCTAssertEqual(ServiceLink.parse("https://youtu.be/dQw4w9WgXcQ?t=3"), .ref("yt:dQw4w9WgXcQ"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/watch?v=dQw4w9WgXcQ"), .ref("yt:dQw4w9WgXcQ"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/playlist?list=PLabc_123"), .ref("ytpl:PLabc_123"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/playlist?list=LM"), .ref("ytpl:likes"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/browse/MPREb_abc"), .ref("ytalb:MPREb_abc"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/browse/VLPLxyz"), .ref("ytpl:PLxyz"))
        XCTAssertEqual(ServiceLink.parse("https://music.youtube.com/channel/UCabc"), .ref("yta:UCabc"))
        XCTAssertNil(ServiceLink.parse("https://youtube.com/watch?v=1"))
        XCTAssertNil(ServiceLink.parse("https://youtube.com/feed/library"))
    }

    func testAppleLinks() {
        let pl = "https://music.apple.com/us/playlist/todays-hits/pl.f4d106fed2bd41149aaacabb233eb5eb"
        XCTAssertEqual(ServiceLink.parse("\(pl)?l=ru"), .apple(pl))
        let al = "https://music.apple.com/ru/album/housewife/6822497770"
        XCTAssertEqual(ServiceLink.parse(al), .apple(al))
        XCTAssertNil(ServiceLink.parse("\(al)?i=6822497774"), "Ссылка на песню не должна импортировать весь альбом")
        XCTAssertNil(ServiceLink.parse("https://music.apple.com/us/artist/tate-mcrae/1446365464"))
        XCTAssertNil(ServiceLink.parse("https://music.apple.com/library/playlist/p.abc"))
    }

    func testVKRecognitionDoesNotActivateNativePlayback() {
        // VK убран (2026-11-25): его ссылки — не музыка Sonar
        XCTAssertNil(ServiceLink.parse("https://vk.com/music/playlist/-2000123_456_ab12cd"))
        XCTAssertTrue(ServiceLink.looksLikeLink("vk.com/music/playlist/1_2"))
        XCTAssertNil(ServiceLink.parse("vk.com/music/playlist/1_2"), "Ссылка не является воспроизводимым VK ref")
    }

    func testLinkDetection() {
        XCTAssertTrue(ServiceLink.looksLikeLink("open.spotify.com/track/1"))
        XCTAssertTrue(ServiceLink.looksLikeLink("spotify:track:1"))
        XCTAssertTrue(ServiceLink.looksLikeLink("youtu.be/abc"))
        XCTAssertTrue(ServiceLink.looksLikeLink("https://soundcloud.com/a/b"))
        XCTAssertTrue(ServiceLink.looksLikeLink("music.yandex.ru/album/1"))
        XCTAssertFalse(ServiceLink.looksLikeLink("lil peep star shopping"))
    }

    private func ym(_ id: String, _ artist: String, _ title: String, _ ms: Int) -> Track {
        Track(ref: "ym:\(id)", title: title, artist: artist, artists: [ArtistRef(ref: "yma:1", name: artist)],
              album: nil, durationMs: ms, coverURL: nil, url: nil, explicit: false, available: true)
    }

    func testMatchesSameTrack() {
        let wanted = TrackMatch.soundCloud(uploader: "EsDeeKid", metaArtist: nil, title: "4 Raws", durationMs: 146_000)
        XCTAssertEqual(wanted.best([ym("1", "EsDeeKid", "4 Raws", 146_500)])?.ref, "ym:1")
    }

    func testRejectsOtherDurationArtistAndVersions() {
        let wanted = TrackMatch.soundCloud(uploader: "EsDeeKid", metaArtist: nil, title: "4 Raws", durationMs: 146_000)
        XCTAssertNil(wanted.best([
            ym("1", "EsDeeKid", "4 Raws", 160_000),
            ym("2", "Someone", "4 Raws", 146_000),
            ym("3", "EsDeeKid", "4 Raws (Sped Up)", 146_000),
        ]))
    }

    func testReuploadAndProdTags() {
        let wanted = TrackMatch.soundCloud(uploader: "random uploader", metaArtist: nil, title: "Кизару - Дежавю (prod. x)", durationMs: 180_000)
        XCTAssertTrue(wanted.queries[0].hasPrefix("Кизару"))
        let found = wanted.best([ym("7", "Kizaru, Другой", "Дежавю", 181_000), ym("8", "Кизару", "Дежавю", 181_000)])
        XCTAssertEqual(found?.ref, "ym:8")
    }

    func testRejectsVersionSubstitutionEvenWhenTheTitleCoreMatches() {
        let plain = ym("1", "A", "Morning Lights", 100_000)
        for label in ["Live", "Remix", "Acoustic", "Sped Up", "SpedUp", "SpeedUp", "Лайв", "Акустическая"] {
            let other = ym("2", "A", "Morning Lights (\(label))", 100_000)
            XCTAssertFalse(TrackMatch.sameTrack(other, plain), label)
            XCTAssertNil(TrackMatch.from(other).best([plain]), label)
        }
        let joined = ym("3", "A", "Morning Lights (SpedUp)", 100_000)
        XCTAssertTrue(TrackMatch.sameTrack(joined, ym("4", "A", "Morning Lights [Sped Up]", 100_000)))
    }

    func testSeparatesRecordingVersions() {
        for (one, two) in [
            ("Live in Paris 2021", "Live in Paris 2022"),
            ("Acoustic Session 1", "Acoustic Session 2"),
            ("DJ One Mix", "DJ Two Mix"),
            ("Radio Edit 1", "Radio Edit 2"),
            ("2016 Remaster", "2018 Remaster"),
            ("Remastered 2016", "Remastered 2018"),
            ("Ремастер 2016", "Ремастер 2018"),
            ("Концерт 2021", "Концерт 2022"),
        ] {
            let first = ym("1", "A", "Morning Lights (\(one))", 180_000)
            let other = ym("2", "A", "Morning Lights (\(two))", 180_000)
            let twin = ym("3", "A", "Morning Lights [\(one.uppercased())]", 180_100)
            XCTAssertFalse(TrackMatch.sameTrack(first, other), one)
            XCTAssertTrue(TrackMatch.sameTrack(first, twin), one)
            XCTAssertEqual(TrackMatch.from(first).best([other, twin])?.ref, twin.ref, one)
            let sc = TrackMatch.soundCloud(uploader: "A", metaArtist: nil, title: first.title, durationMs: 180_000)
            XCTAssertNil(sc.score(other), one)
            XCTAssertNotNil(sc.score(twin), one)
        }
        let original = ym("7", "A", "Song", 200_000)
        XCTAssertTrue(TrackMatch.sameTrack(original, ym("8", "A", "Song (Remastered)", 201_500)))
        XCTAssertFalse(TrackMatch.sameTrack(original, ym("9", "A", "Song (Remastered 2016)", 201_500)))
        let dated = ym("4", "A", "Song Live (Paris 2021)", 180_000)
        XCTAssertFalse(TrackMatch.sameTrack(dated, ym("5", "A", "Song Live", 180_000)))
        XCTAssertTrue(TrackMatch.sameTrack(dated, ym("6", "A", "Song Live [Paris 2021]", 180_000)))
    }

    func testRejectsNearlyIdenticalNamedRemixesAndEmptyTitles() {
        let first = ym("1", "A", "Morning Lights (DJ One Remix)", 100_000)
        let other = ym("2", "A", "Morning Lights (DJ Two Remix)", 100_000)
        XCTAssertFalse(TrackMatch.sameTrack(first, other))
        XCTAssertFalse(TrackMatch.sameTrack(first, ym("6", "A", "Morning Lights (DJ Two Remix Official Audio)", 100_000)))
        XCTAssertTrue(TrackMatch.sameTrack(first, ym("3", "A", "Morning Lights [DJ ONE Remix]", 100_000)))
        XCTAssertFalse(TrackMatch.sameTrack(ym("4", "A", "---", 100_000), ym("5", "A", "!!!", 100_000)))
    }

    func testKeepsRemixOnlyForRemix() {
        let wanted = TrackMatch.soundCloud(uploader: "A", metaArtist: nil, title: "Song (Remix)", durationMs: 100_000)
        XCTAssertEqual(wanted.best([ym("1", "A", "Song", 100_000), ym("2", "A", "Song (Remix)", 100_000)])?.ref, "ym:2")
    }

    func testTrackJSONMatchesAPI() throws {
        let json = #"{"ref":"sc:1","title":"T","artist":"A","artists":[{"ref":"sca:2","name":"A","avatar_url":null}],"album":null,"duration_ms":1000,"cover_url":"https://x/c.jpg","url":null,"explicit":false,"available":true,"plays":5}"#
        let track = try JSONDecoder().decode(Track.self, from: Data(json.utf8))
        XCTAssertEqual(track.durationMs, 1000)
        XCTAssertEqual(track.coverURL, "https://x/c.jpg")
        XCTAssertEqual(track.service, .soundcloud)
        XCTAssertNil(track.tags)
        let back = try JSONSerialization.jsonObject(with: JSONEncoder().encode(track)) as? [String: Any]
        XCTAssertEqual(back?["duration_ms"] as? Int, 1000)
        XCTAssertEqual(Service(ref: "ympl:u:3"), .yandex)
        XCTAssertEqual(ServiceError.http("Яндекс", 451).message, "Яндекс: недоступно в твоей стране (HTTP 451)")
    }
}
