#!/usr/bin/env python3
"""K07. Только функции разбора метаданных. Все ответы синтетические, загрузчиков в стенде нет."""
from pathlib import Path
import subprocess
import tempfile

core = Path(__file__).resolve().parents[1] / 'Sonar/Core'


def read(name):
    return (core / 'Providers' / (name + '.swift')).read_text()


def function(source, signature):
    start = source.index(signature)
    return source[start:source.index('\n    }', start) + 6] + '\n'


sc = read('SoundCloud')
ym = read('Yandex')
sp = read('SpotifyGQL')
yt = read('YouTubeParse')
code = 'import Foundation\nenum IconName { case soundcloud, yandexMusic, youtubeMusic }\n'
code += 'enum SoundCloud {\n'
for signature in ['static func parseTrack', 'static func bigArtwork', 'static func tags']:
    code += function(sc, signature)
code += '}\nenum Yandex {\n'
for signature in ['static func parseTrack', 'static func cover', 'private static func artistRefs']:
    code += function(ym, signature)
code += '}\nenum SpotifyGQL {\n' + sp[sp.index('    static func id('):sp.index('    static func releaseKind(')] + '}\n'
code += yt[yt.index('enum YTParse {'):yt.index('    static func track(panel')] + '}\n'
code += yt[yt.index('private extension Character'):]
code += r'''
func sample(_ raw: String) -> JSONValue { try! JSONValue(data: Data(raw.utf8)) }
let cloud = SoundCloud.parseTrack(sample(#"{"id":123,"title":"A","created_at":"2022-01-01","release_date":"2010-05-03"}"#))
precondition(cloud?.releaseYear == 2010)
let upload = SoundCloud.parseTrack(sample(#"{"id":456,"title":"A","created_at":"2022-01-01"}"#))
precondition(upload != nil && upload?.releaseYear == nil)
let yandex = Yandex.parseTrack(sample(#"{"id":1,"title":"B","albums":[{"id":42,"year":1999}]}"#))
precondition(yandex?.releaseYear == 1999)
let spotify = SpotifyGQL.track(sample(#"{"uri":"spotify:track:123","name":"C","albumOfTrack":{"date":{"isoString":"2020-02-02"}}}"#))
precondition(spotify?.releaseYear == 2020)
let youtube = YTParse.track(item: sample(#"{"playlistItemData":{"videoId":"example"}}"#), fallback: .init(year: 2023))
precondition(youtube?.releaseYear == 2023)
print("PASS SC date, unknown upload, YM album, Spotify date, YouTube album")
'''
with tempfile.TemporaryDirectory(prefix="sonar-search-years-") as tmp:
    main = Path(tmp) / 'main.swift'
    main.write_text(code)
    files = [core / 'Models' / (name + '.swift') for name in ['Track', 'ServiceRegistry', 'JSONValue']]
    output = Path(tmp) / 'check'
    subprocess.run(['swiftc', '-swift-version', '6', *files, main, '-o', output], timeout=120, check=True)
    subprocess.run([output], timeout=10, check=True)
