import Foundation

/// Для виджета нужен только публичный идентификатор. Адреса вариантов и данные
/// авторизации остаются в провайдере. Решение о проигрывании принимает SoundCloud.
struct SoundCloudWidgetRequest: Error, Equatable, Sendable {
    let id: String

    init?(_ card: JSONValue, id: String) {
        guard !id.isEmpty, id.utf8.count <= 20, id.first != "0",
              id.utf8.allSatisfy({ (48...57).contains($0) }),
              card["id"].idString == id, card["sharing"].string == "public",
              card["streamable"].bool == true, card["embeddable_by"].string == "all",
              card["access"].isNull || card["access"].string == "playable",
              card["policy"].string == "ALLOW" || card["policy"].string == "MONETIZE" else { return nil }
        let formats = card["media"]["transcodings"].items
        guard !formats.isEmpty, formats.allSatisfy({ item in
            let kind = item["format"]["protocol"].string
            return (kind == "cbc-encrypted-hls" || kind == "ctr-encrypted-hls") && item["snipped"].bool == false
        }) else { return nil }
        self.id = id
    }

    var html: String {
        """
        <!doctype html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; frame-src https://w.soundcloud.com; script-src https://w.soundcloud.com 'unsafe-inline'; style-src 'unsafe-inline'">
        <style>html,body,iframe{margin:0;width:100%;height:100%;border:0;display:block}</style>
        </head><body>
        <iframe id="player" title="SoundCloud" allow="autoplay"
          src="https://w.soundcloud.com/player/?url=https%3A%2F%2Fapi.soundcloud.com%2Ftracks%2F\(id)&amp;auto_play=false&amp;show_comments=false&amp;show_reposts=false&amp;show_related=false"></iframe>
        <script src="https://w.soundcloud.com/player/api.js"></script>
        <script>\(bridge)</script></body></html>
        """
    }

    var bridge: String {
        """
        (() => {
          const post = (kind, ms = 0) => window.webkit.messageHandlers.sonarWidget.postMessage({kind, ms});
          try {
            const w = SC.Widget('player'), e = SC.Widget.Events;
            const check = callback => w.getCurrentSound(sound => {
              if (String(sound?.id) === '\(id)' || sound?.urn === 'soundcloud:tracks:\(id)') callback();
              else { w.pause(); post('error'); }
            });
            window.sonarPlayer = w;
            w.bind(e.ERROR, () => post('error'));
            w.bind(e.READY, () => check(() => w.getDuration(ms => post('ready',ms))));
            let generation = 0;
            w.bind(e.PLAY, () => {
              const pending = ++generation;
              check(() => { if (generation === pending) post('play'); });
            });
            w.bind(e.PAUSE, () => { generation++; post('pause'); });
            w.bind(e.PLAY_PROGRESS, data => post('progress',data.currentPosition));
            w.bind(e.SEEK, data => post('seek',data.currentPosition));
            w.bind(e.FINISH, () => { generation++; post('finish'); });
          } catch { post('error'); }
        })();
        """
    }
}
