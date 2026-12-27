#!/usr/bin/env python3
"""U04. Пересборка двух колонок настоящим SwiftUI без открытия окна или запуска плеера."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1] / "Sonar"
tabs = (root / "App/ChromeState.swift").read_text().split("enum Tab: String", 1)[1]
swift = """
import SwiftUI
enum IconName { case home, library, search, settings }
struct SonarIcon: View {
    init(_ icon:IconName, filled:Bool, size:CGFloat) {}
    var body:some View { Color.clear.frame(width:24,height:24) }
}
struct PressableStyle:ButtonStyle {
    var scale:CGFloat
    func makeBody(configuration:Configuration) -> some View { configuration.label }
}
enum Sp { static let s2:CGFloat = 8, s3:CGFloat = 12 }
enum Ctl { static let l:CGFloat = 48 }
enum Theme { static let text = Color.white, textSecondary = Color.gray, card = Color.black }
enum Scale { case body }
extension View {
    func onboardingTip(_ id:String?)->some View { self }
    func sonarFont(_ scale:Scale, weight:Font.Weight)->some View { font(.body.weight(weight)) }
}
func t(_ label:String)->String { label + " · Очень длинное название раздела" }
enum Tab: String""" + tabs + """
@MainActor final class Recorder {
    var sessions = Set<UUID>()
    var widths = Set<Int>()
}
struct Content: View {
    let recorder: Recorder
    let width: CGFloat
    @State private var identity = UUID()
    var body: some View {
        let _ = recorder.sessions.insert(identity)
        let _ = recorder.widths.insert(Int(width))
        Text("Медиатека")
    }
}
struct Stand: View {
    let recorder: Recorder
    let width: CGFloat
    let large: Bool
    var body: some View {
        let column = TabletLayout.sidebarWidth(window:width,tablet:true,regular:width>=700,largeText:large)
        TabletColumns(width:column,selection:.library,activate:{ _ in }) {
            Content(recorder:recorder,width:width)
        }.frame(width:width,height:460).dynamicTypeSize(large ? .accessibility3 : .large)
    }
}
@main struct Run {
    @MainActor static func main() {
        _ = NSApplication.shared
        let record = Recorder()
        let host = NSHostingView(rootView: Stand(recorder:record,width:1024,large:false))
        for large in [false,true] {
            for width:CGFloat in [320,375,640,730,732,768,804,1024,1366,390] {
                let actual = TabletLayout.sidebarWidth(window: width, tablet:true,regular:true,largeText:large)
                let expected:CGFloat = large ? 304 : 232
                precondition(actual == (width >= expected + 500 ? expected : 0))
                precondition(TabletLayout.sidebarWidth(window:width,tablet:false,regular:true,largeText:large) == 0)
                precondition(TabletLayout.sidebarWidth(window:width,tablet:true,regular:false,largeText:large) == 0)
                host.rootView = Stand(recorder:record,width:width,large:large)
                host.setFrameSize(NSSize(width:width,height:460))
                host.layoutSubtreeIfNeeded()
                _ = host.fittingSize
                RunLoop.main.run(until: Date().addingTimeInterval(0.01))
            }
        }
        precondition(record.widths.count == 10 && record.sessions.count == 1)
        precondition(Tab.allCases.map { $0.shortcut.character } == Array("1234"))
        print("PASS 20 wide/compact changes, one SwiftUI content identity, shortcuts 1…4")
    }
}
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "Tablet.swift"
    path.write_text(swift)
    out = Path(folder) / "tablet"
    subprocess.run(["xcrun", "swiftc", "-swift-version", "6", path, root / "App/TabletSidebar.swift", "-o", out], check=True)
    subprocess.run([out], check=True, timeout=30)
