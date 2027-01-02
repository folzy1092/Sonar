import SwiftUI
import WebKit

/// Один и тот же WKWebView переживает сворачивание панели и смену вида плеера.
struct SoundCloudWidgetPanel: View {
    let widget: SoundCloudWidgetPlayer
    let retry: @MainActor () -> Void

    var body: some View {
        VStack(spacing: 0) {
            Button {
                widget.collapsed.toggle()
            } label: {
                HStack(spacing: 8) {
                    SonarIcon(.soundcloud, size: 22)
                    Text(verbatim: "SoundCloud").sonarFont(.small, weight: .semibold)
                    if widget.state == .loading { ProgressView().controlSize(.small) }
                    SonarIcon(.chevronDown, size: 16)
                        .rotationEffect(.degrees(widget.collapsed ? 0 : 180))
                }
                .foregroundStyle(Theme.text)
                .padding(.horizontal, 16)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.97))
            .accessibilityLabel("SoundCloud, " + t(widget.collapsed ? "Развернуть" : "Свернуть"))

            if widget.state == .failed {
                if !widget.collapsed {
                    VStack(spacing: 12) {
                        Text(t("SoundCloud не запустил этот трек."))
                            .sonarFont(.small).foregroundStyle(Theme.text).multilineTextAlignment(.center)
                        AccentCapsuleButton(icon: .refresh, title: t("Повторить"), action: retry)
                    }
                    .padding(.horizontal, 16).padding(.bottom, 12)
                }
            } else {
                Frame(webView: widget.webView)
                    .frame(maxWidth: 460).frame(height: 166)
                    .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                    .padding(.horizontal, 8).padding(.bottom, 8)
                    .frame(height: widget.collapsed ? 0 : nil)
                    .clipped().allowsHitTesting(!widget.collapsed).accessibilityHidden(widget.collapsed)
            }
        }
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 21, style: .continuous))
        .shadow(color: .black.opacity(0.18), radius: 12, y: 4)
        .padding(.horizontal, Theme.gutter)
    }

    private struct Frame: UIViewRepresentable {
        let webView: WKWebView
        func makeUIView(context: Context) -> WKWebView { webView }
        func updateUIView(_ uiView: WKWebView, context: Context) {}
    }
}
