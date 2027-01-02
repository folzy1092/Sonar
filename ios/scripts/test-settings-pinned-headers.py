#!/usr/bin/env python3
"""Source wiring regression: settings headers must be siblings of, not inside, the scroll view.

This verifies the SwiftUI hierarchy and used page templates; it does not render an iPhone screen.
Set SONAR_TEST_REF to a git ref to check the same contract against an old revision.
"""

import os
from pathlib import Path
import re
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[2]


def read(path):
    full_path = "ios/Sonar/" + path
    ref = os.environ.get("SONAR_TEST_REF")
    if ref:
        return subprocess.check_output(
            ["git", "show", f"{ref}:{full_path}"], cwd=ROOT, text=True
        )
    return (ROOT / full_path).read_text()


def body(source, name):
    # These are top-level view types with a standard four-space-indented body.
    source = source.split(f"struct {name}", 1)[1]
    return source.split("    var body: some View {\n", 1)[1].split("\n    }", 1)[0]


class PinnedSettingsHeaders(unittest.TestCase):
    def assert_pinned(self, path, name, header, inset, *, tracks_scroll=False,
                      accessible=False, backdrop=None):
        source = body(read(path), name)
        self.assertTrue(source.startswith("        VStack(spacing: 0) {"), name)
        header_at = source.index("            " + header)
        scroll_at = source.index("            ScrollView {")
        self.assertLess(header_at, scroll_at)
        self.assertIn("            ScrollView {\n                VStack(alignment: .leading", source)
        self.assertIn(f"                .padding(.bottom, {inset})", source)
        self.assertIn("            .scrollIndicators(.hidden)", source)
        self.assertIn(".toolbar(.hidden, for: .navigationBar)", source)
        self.assertNotIn(".statusBarBackdrop(", source)  # pinned-header screens need no strip
        if tracks_scroll:
            self.assertIn("            .onScrollGeometryChange", source)
            self.assertIn("chrome.scrolled(to: offset)", source)
        if accessible:
            header_source = source[header_at:scroll_at]
            self.assertIn('label: t("навигация::Назад")', header_source)
            self.assertIn("{ dismiss() }", header_source)
            self.assertIn(".accessibilityAddTraits(.isHeader)", header_source)
        if backdrop is not None:
            self.assertIn(backdrop, source)

    def test_player_settings(self):
        self.assert_pinned("Features/Settings/Player/PlayerSettingsKit.swift", "PlayerSettingsPage",
                           "ZStack {", "BottomChrome.rootListInset",
                           accessible=False, backdrop=".background(Theme.background.ignoresSafeArea())")
        source = read("Features/Settings/Player/PlayerSettingsKit.swift")
        header = body(source, "PlayerSettingsPage").split("            ScrollView {", 1)[0]
        self.assertIn("if centeredTitle", header)
        self.assertIn("label: t(\"навигация::Назад\")", header)
        self.assertIn("{ dismiss() }", header)
        self.assertIn(".accessibilityAddTraits(.isHeader)", source)
        self.assertIn("PlayerSettingsPage(title: t(\"Аудио\"), centeredTitle: true)", read("Features/Settings/Player/AudioSettingsView.swift"))

    def test_look_settings(self):
        self.assert_pinned("Features/Settings/Look/LookComponents.swift", "LookScreen",
                           "HStack(spacing: 12)", "BottomChrome.rootListInset",
                           tracks_scroll=True, accessible=True, backdrop=".pageBackground()")

    def test_mini_settings(self):
        self.assert_pinned("Features/Settings/MiniPlayerSettingsView.swift", "MiniPlayerSettingsView",
                           "HStack(spacing: 12)", "BottomChrome.rootListInset",
                           accessible=True, backdrop=".pageBackground()")

    def test_system_and_devices_already_pinned(self):
        self.assert_pinned("Features/Settings/System/SystemKit.swift", "SystemScreen",
                           "HStack(spacing: 12)", "BottomChrome.rootListInset", tracks_scroll=True)

    def test_other_settings_already_pinned(self):
        self.assert_pinned("DesignSystem/Components/SettingsKit.swift", "SettingsScreen",
                           "ScreenHeader(title: title)", "VisualBeta.enabled ? BottomChrome.rootListInset : 120", tracks_scroll=True)

    def test_settings_chrome_uses_shared_material(self):
        for path, name in [
            ("Features/Settings/Player/PlayerSettingsKit.swift", "PlayerSettingsPage"),
            ("Features/Settings/Look/LookComponents.swift", "LookScreen"),
            ("Features/Settings/MiniPlayerSettingsView.swift", "MiniPlayerSettingsView"),
            ("Features/Settings/System/SystemKit.swift", "SystemScreen"),
        ]:
            with self.subTest(path=path):
                header = body(read(path), name).split("            ScrollView {", 1)[0]
                self.assertIn("chromeMaterial: true", header)
                self.assertIn("GlassFill(shape: Capsule())", header)
        header = body(read("DesignSystem/Components/SettingsKit.swift"), "ScreenHeader")
        self.assertIn("GlassFill(shape: Circle())", header)
        self.assertIn("GlassFill(shape: Capsule())", header)
        self.assertIn("if chromeMaterial { GlassFill(shape: Circle()) }", read("DesignSystem/Components/Buttons.swift"))

    def test_real_navigation_uses_fixed_templates(self):
        routes = {
            "Features/Settings/Player/PlayerViewSettingsView.swift": "PlayerSettingsPage",
            "Features/Settings/Player/AudioSettingsView.swift": "PlayerSettingsPage",
            "Features/Settings/Player/QueueSettingsView.swift": "PlayerSettingsPage",
            "Features/Settings/Player/GesturesSettingsView.swift": "PlayerSettingsPage",
            "Features/Settings/Look/LookSettingsView.swift": "LookScreen",
            "Features/Settings/Look/TabsSettingsView.swift": "LookScreen",
            "Features/Settings/Look/ProfileEditView.swift": "LookScreen",
            "Features/Settings/Look/AppIconSettingsView.swift": "LookScreen",
            "Features/Settings/System/GeneralSettingsView.swift": "SystemScreen",
            "Features/Account/DevicesView.swift": "SystemScreen",
            "Features/Settings/ServicesView.swift": "SettingsScreen",
        }
        for path, template in routes.items():
            with self.subTest(path=path):
                self.assertRegex(read(path), rf"\b{re.escape(template)}\(title:")


if __name__ == "__main__":
    unittest.main()
