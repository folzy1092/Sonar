#!/usr/bin/env python3
"""K01. Настоящая ScrollView SwiftUI, сухая смена содержимого без запроса в сеть."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1] / "Sonar/Features/Home"
source = (root / "HomeView.swift").read_text()
assert ".homeContent()" in source and ".homeSection(section)" in source and ".homeReadingPosition($scroll)" in source
layout = source[source.index("enum HomeSectionID:"):source.index("struct HomeSectionsSheet:")]
swift = """
import SwiftUI
enum VisualBeta { static let enabled = false }
enum IconName { case calendar, userHeart, user, chart, play, wave, history, disc }
""" + layout + """
@MainActor @Observable final class Feed {
    var layout = HomeSectionLayout()
    var height: CGFloat = 100
    var scroll = ScrollPosition(idType: HomeSectionID.self)
    var actual: CGFloat = 0
}
struct Stand: View {
    @Bindable var feed: Feed
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text("Sonar").frame(height: 120)
                ForEach(feed.layout.visible, id: \\.self) { section in
                    Text(section.rawValue)
                        .frame(height: section == .friends ? feed.height : 100)
                        .homeSection(section)
                }
                Color.clear.frame(height: 450)
            }
            .homeContent()
        }
        .homeReadingPosition($feed.scroll)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            feed.actual = offset
        }
        .frame(width: 390, height: 420)
    }
}

@main struct Run {
    @MainActor static func main() {
        _ = NSApplication.shared
        let data = Feed()
        let host = NSHostingView(rootView: Stand(feed: data))
        let window = NSWindow(contentRect:NSRect(x:-2000,y:-2000,width:390,height:420),
                              styleMask:.borderless, backing:.buffered, defer:true)
        window.contentView = host
        defer { window.contentView = nil }
        host.setFrameSize(NSSize(width: 390, height: 420))
        func wait(_ y: CGFloat, _ label: String) {
            for _ in 0..<15 {
                window.layoutIfNeeded()
                window.displayIfNeeded()
                host.layoutSubtreeIfNeeded()
                _ = host.fittingSize
                RunLoop.main.run(until: Date().addingTimeInterval(0.01))
            }
            guard abs(data.actual - y) < 1 else {
                print("FAIL", label, data.actual, "expected", y)
                exit(1)
            }
        }
        wait(0,"initial")
        data.scroll.scrollTo(y: 657)
        wait(657,"mixes +37")
        data.height = 230
        wait(787,"refresh above")
        data.layout.hidden.insert(.friends)
        wait(557,"hide above")
        data.layout.hidden.insert(.mixes)
        wait(520,"hide current")
        data.layout = HomeSectionLayout()
        wait(850,"reset")
        data.scroll.scrollTo(edge: .top)
        wait(0,"top")
        data.height = 50
        wait(0,"top after refresh")
        var anchor = HomeReadingAnchor(frames: [.friends: CGRect(x:0,y:100,width:390,height:100)],
                                       offset:130, scrolling:true)
        precondition(anchor.refresh([.friends: CGRect(x:0,y:200,width:390,height:100)]) == nil)
        print("PASS SwiftUI refresh, hide above/current, reset, top and interrupted scroll")
    }
}
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "Home.swift"
    path.write_text(swift)
    out = Path(folder) / "home"
    subprocess.run(["xcrun", "swiftc", "-swift-version", "6", path, root / "HomeReadingPosition.swift", "-o", out], check=True)
    subprocess.run([out], check=True, timeout=30)
