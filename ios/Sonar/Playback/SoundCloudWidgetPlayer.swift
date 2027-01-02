import SwiftUI
import WebKit

@MainActor @Observable
final class SoundCloudWidgetPlayer {
    enum Event: String { case ready, play, pause, progress, seek, finish, error }
    enum State { case loading, ready, playing, failed, stopped }
    let request: SoundCloudWidgetRequest
    let webView: WKWebView
    private(set) var state: State = .loading
    var collapsed = false
    @ObservationIgnored var receive: ((Event, Double) -> Void)?
    @ObservationIgnored private let delegate = Delegate()
    @ObservationIgnored private var timeout: Task<Void, Never>?
    @ObservationIgnored private var pendingSeek: Double?
    @ObservationIgnored private var volume = 100
    @ObservationIgnored private var finishPending = false

    init(request: SoundCloudWidgetRequest) {
        self.request = request
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.userContentController.add(delegate, name: "sonarWidget")
        webView = WKWebView(frame: .zero, configuration: config)
        webView.isOpaque = false
        webView.scrollView.isScrollEnabled = false
        webView.navigationDelegate = delegate
        delegate.owner = self
    }

    func start() {
        guard !OfflineFlag.isOn else { return fail() }
        webView.loadHTMLString(request.html, baseURL: URL(string: "https://try-sonar.ru/"))
        armTimeout()
    }

    private func armTimeout() {
        timeout?.cancel()
        timeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(15))
            guard !Task.isCancelled, let self else { return }
            // iOS может потребовать касания внутри iframe. Не убираем рабочий плеер.
            if self.state == .ready { self.collapsed = false }
            else if self.state == .loading { self.fail() }
        }
    }

    private func send(_ command: String) {
        guard state == .ready || state == .playing else { return }
        webView.evaluateJavaScript("window.sonarPlayer." + command, completionHandler: nil)
    }

    func play() {
        guard state == .ready, !OfflineFlag.isOn else { return }
        send("play()")
        armTimeout()
    }

    func pause() {
        if state != .loading { timeout?.cancel() }
        if state == .playing { state = .ready }
        send("pause()")
        webView.pauseAllMediaPlayback(completionHandler: nil)
    }

    func seek(_ seconds: Double) {
        guard seconds.isFinite, seconds >= 0, seconds < 1e8 else { return }
        if state == .loading { pendingSeek = seconds; return }
        send("seekTo(\(Int(seconds * 1000)))")
    }

    func setVolume(_ gain: Double) {
        guard gain.isFinite else { return }
        let target = Int((max(0, min(1, gain)) * 100).rounded())
        if target != volume { volume = target; send("setVolume(\(target))") }
    }

    func accept(_ event: Event, ms: Double) {
        guard state != .stopped, state != .failed, ms.isFinite, ms >= 0, ms < 1e11 else { return }
        guard !OfflineFlag.isOn else { return fail() }
        switch event {
        case .error: return fail()
        case .ready:
            guard state == .loading else { return }
            state = .ready
            timeout?.cancel()
            send("setVolume(\(volume))")
            if let pendingSeek { seek(pendingSeek); self.pendingSeek = nil }
        case .play:
            guard state == .ready else { return }
            timeout?.cancel()
            state = .playing
            finishPending = true
        case .finish:
            guard finishPending else { return }
            finishPending = false
            state = .ready
        case .pause:
            guard state == .playing || state == .ready else { return }
            state = .ready
        case .progress:
            guard state == .playing else { return }
        case .seek:
            guard state != .loading else { return }
        }
        receive?(event, ms / 1000)
    }

    private func fail() {
        guard state != .stopped, state != .failed else { return }
        state = .failed
        collapsed = false
        shutDown()
        receive?(.error, 0)
    }

    func stop() {
        state = .stopped
        receive = nil
        shutDown()
    }

    private func shutDown() {
        timeout?.cancel()
        delegate.owner = nil
        webView.navigationDelegate = nil
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "sonarWidget")
        webView.pauseAllMediaPlayback(completionHandler: nil)
        webView.stopLoading()
        webView.loadHTMLString("", baseURL: nil)
    }

    private final class Delegate: NSObject, WKScriptMessageHandler, WKNavigationDelegate {
        weak var owner: SoundCloudWidgetPlayer?
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard message.frameInfo.isMainFrame, message.webView === owner?.webView,
                  let body = message.body as? [String: Any], let key = body["kind"] as? String,
                  let event = Event(rawValue: key) else { return }
            owner?.accept(event, ms: body["ms"] as? Double ?? 0)
        }

        func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
            if action.navigationType == .linkActivated || action.targetFrame == nil {
                if let url = action.request.url, url.scheme == "https",
                   let host = url.host, host == "soundcloud.com" || host.hasSuffix(".soundcloud.com") {
                    await UIApplication.shared.open(url)
                }
                return .cancel
            }
            if action.targetFrame?.isMainFrame == true, action.request.url?.scheme != "about",
               action.request.url?.absoluteString != "https://try-sonar.ru/" { return .cancel }
            return .allow
        }

        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { owner?.fail() }
        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) { owner?.fail() }
        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) { owner?.fail() }
    }
}
