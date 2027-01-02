#!/usr/bin/env python3
"""Real palette/policy on host + actual SwiftUI binding/source checks (not a device rendering test)."""
from pathlib import Path
import subprocess
import sys
import tempfile

args = [arg for arg in sys.argv[1:] if arg != "--source-only"]
root = Path(args[0]) if args else Path(__file__).resolve().parents[2]
src = root / "ios/Sonar"
read = lambda path: (src / path).read_text()
full = read("Features/Player/FullPlayerView.swift")
prefs = read("Features/Settings/Player/PlayerViewSettingsView.swift")
mini = read("Features/Player/MiniStyle.swift")
footer = read("Features/Player/PlayerNextFooter.swift")
fill = read("Features/Player/PlayerSurfaceFill.swift")
defaults = read("Core/Settings/SettingsDefaults+Player.swift")
look_defaults = read("Core/Settings/SettingsDefaults+Look.swift")
look = read("Features/Settings/Look/LookSettingsView.swift")
look_components = read("Features/Settings/Look/LookComponents.swift")
chrome = read("App/RootView.swift")
sync_policy = read("Core/Sync/SyncModels.swift")
assert all("role: ." + role in full for role in ["lyrics", "context", "controls", "queue"])
assert "PlayerSurfacePalette.queueTextAccent(" in full and "tintAlpha: glass ? prefs.tintAlpha : 1" in full
assert "role: .next" in footer and "PlayerSurfaceFill(shape: shape" in mini
assert "style.background == .cover" in mini and "style.corners.radius(height: height)" in mini
assert "PlayerMatteFill" not in full + footer
assert "shape.fill(.ultraThinMaterial)" in fill and "shape.fill(tint.opacity(prefs.tintAlpha))" in fill
assert "shape.fill(.regularMaterial)" in fill and "case .noBlur: EmptyView()" in fill
assert "glass && glassType == .noBlur ? 0 : 6" in fill
assert "knownThemeBackdrop: knownThemeBackdrop" in fill and "!overScrollingContent || glassType == .noBlur" in fill
assert ".opacity(glass ? prefs.tintAlpha : 1)" in fill and ".compositingGroup()" in fill
assert "accessibilityReduceTransparency" in fill and "contrast == .increased" in fill
assert "if surface.material == .glass {" in prefs and "range: 5 ... 100, step: 5" in prefs
assert prefs.count('ChoiceItem(id: "matte"') == prefs.count('ChoiceItem(id: "glass"') == 1
assert "PlayerSurfaceMaterial.matte.rawValue" in defaults and "defaultOpacity" in defaults
assert '"appearance.glass": .bool(VisualBeta.enabled)' in look_defaults
assert "PlayerSurfacePreferences.appearanceDefaultOpacity" in look_defaults
assert "PlayerSurfacePreferences.setMaterial(" in look and "PlayerSurfacePreferences.setMaterial(" in prefs
assert "PlayerSurfacePreferences.setOpacity(" in look and "PlayerSurfacePreferences.setOpacity(" in prefs
assert "range: 5 ... 100, step: 5" in look
assert "settings.set(LookKey.glass, material == .glass)" in fill and "settings.set(LookKey.opacity" in fill
# Old per-player keys survive in the file format, but the canonical effective value is used.
store = read("Core/Settings/SettingsStore.swift")
profile = read("Core/Settings/SettingsFileV2.swift")
assert "settings.explicitValue(LookKey.glass)" in fill and "settings.explicitValue(key)" in fill
assert "return local" in store and "explicitValue(key) ?? Self.defaults[key]" in store
assert "values[LookKey.glass] == nil" in profile and "values[LookKey.opacity] == nil" in profile
assert "surfaceValues[key] ?? store.value(key)" in profile
assert "PlayerSurfaceFill(shape: shape, role: adapted ? .chromePalette : .chrome," in look_components
assert "overScrollingContent: overScrollingContent" in look_components
assert "BarSurface(top: top, bottom: bottom, adapted: adapted" in chrome
assert "BarSurface(top: r, bottom: r, adapted: adapted)" in chrome
assert "solid: collapsed" not in chrome and "solid: true" not in chrome
assert "GlassFill(shape: shape, adapted: adapted, overScrollingContent: true)" in chrome and ".chromeFadeAlpha(" in chrome
assert ".shadow(color: clear ?" in chrome
assert '"player.surface_material"' in sync_policy and '"player.surface_opacity"' in sync_policy
assert "glassEffect(" not in fill
print("Shared iPhone surface/opacity entry-point and compact/expanded/no-blur source checks passed")
# The player sound panel must expose actual shared transition controls, not just a link.
quick = read("Features/Player/BlendSheet.swift")
audio = read("Features/Settings/Player/AudioSettingsView.swift")
section = read("Features/Player/PlayerSoundPanel.swift")
kind = read("Features/Settings/Player/BlendSettingsCard.swift")
assert "struct AudioTransitionControls: View" in audio, "quick panel and Audio must share transition controls"
page, controls = audio.split("struct AudioTransitionControls: View", 1)
controls = controls.split("struct PlaybackRouteHint: View", 1)[0]
quick_body = quick.split("var body: some View {", 1)[1].split("\n    }", 1)[0]
assert "case .equalizer: EqualizerSheet(" in section and "case .blend: BlendSheet()" in section
assert "AudioTransitionControls()" in page and "BlendSettingsCard()" in page
assert "PlayerCard { AudioTransitionControls() }" in quick_body
details = quick.split("private var details: some View", 1)[1].split("// MARK: - Следующий переход", 1)[0]
assert quick_body.index("AudioTransitionControls()") < quick_body.index("details")
assert details.index("BlendRateRow()") < details.index("nextCard") < details.index("BlendSettingsCard(inline: true)") < details.index("partyButton")
assert "audioSettingsLink" not in quick and "SettingsDestination(pane: .audio)" not in quick
assert "if mode == .blend" in details and "if engine.blendOn { nextCard }" in details
assert "case .blend: \"Переход\"" in section
assert "ForEach(BlendPrefs.types" in kind and ".choiceSheet" in kind
assert 'settings.set("audio.blend_type", .string(type.rawValue))' in kind
assert "if !blendOff, !blendLocked {\n                    details" in quick_body
assert all("ChoiceItem(id: TransitionMode." + mode + ".rawValue" in controls for mode in ("normal", "crossfade", "blend"))
assert "disabled: blendOff || blendLocked" in controls
assert "if mode == .crossfade {" in controls and "crossfadeSlider" in controls
assert "BlendPrefs.applyMode(picked" in controls and 'settings.set("audio.blend", next.blend)' in controls and 'settings.set("audio.crossfade", .int(Int(next.crossfade)))' in controls
assert "if !next.blend, BlendPartyStore.shared.isActive { BlendPartyStore.shared.end() }" in controls
assert 'settings.set("audio.blend_type", .string($0))' in kind
assert "@State" not in controls and "AudioTransitionControls.mode(in: settings)" in quick and "AudioTransitionControls.mode(in: settings)" in page
assert all(token in quick for token in ("partyButton", "logButton", "PlaybackRouteHint()", "BlendRateRow()", "chooseBlendMoment(selection)", "seekToBlendMoment(selection)"))
print("Quick blend mode, character, lock and shared settings wiring checks passed")
if "--source-only" in sys.argv:
    sys.exit(0)
swift = """
@main struct Test {
    static func main() {
        precondition(PlayerSurfacePreferences(material:"",opacity:nil).material == .matte)
        precondition(PlayerSurfacePreferences(material:"standard",opacity: nil).material == .matte)
        precondition(PlayerSurfacePreferences(material:"glass",opacity: 10).tintAlpha == 0.1)
        precondition(PlayerSurfacePreferences(material:"glass",opacity: 75).effectiveMaterial(reduceTransparency:true,increasedContrast:false) == .matte)
        precondition(PlayerSurfacePreferences(material:"glass",opacity: 75).effectiveMaterial(reduceTransparency:false,increasedContrast:true) == .matte)
        let values: [(Double?,Int)] = [(nil,35),(-1e100,5),(5,5),(35,35),(100,100),(1e100,100),(.nan,35),(.infinity,35),(36.8,37)]
        for (raw,expected) in values { precondition(PlayerSurfacePreferences.clampOpacity(raw) == expected) }
        let fresh = PlayerSurfacePreferences.unified(appearanceGlass:nil, appearanceOpacity:nil, legacyMaterial:nil, legacyOpacity:nil)
        precondition(fresh.material == .matte && fresh.opacity == 80)
        let legacy = PlayerSurfacePreferences.unified(appearanceGlass:nil, appearanceOpacity:nil, legacyMaterial:"glass", legacyOpacity:35)
        precondition(legacy.material == .glass && legacy.opacity == 35)
        precondition(PlayerSurfacePreferences.unified(appearanceGlass:nil, appearanceOpacity:nil, legacyMaterial:"glass", legacyOpacity:nil).opacity == 35)
        let explicit = PlayerSurfacePreferences.unified(appearanceGlass:true, appearanceOpacity:15, legacyMaterial:"matte", legacyOpacity:100)
        precondition(explicit.material == .glass && explicit.opacity == 15)
        precondition(abs(explicit.chromeFadeAlpha(reduceTransparency:false,increasedContrast:false) - 0.138) < 1e-9)
        precondition(explicit.chromeFadeAlpha(reduceTransparency:true,increasedContrast:false) == 0.92)
        let sources: [RGB?] = [nil, RGB(30,95,235), RGB(245,100,25), RGB(154,30,145), RGB(225,209,94), RGB(120,120,120)]
        let roles: [PlayerSurfaceRole] = [.context,.lyrics,.controls,.next,.theme,.queue,.miniPalette,.chrome,.chromePalette]
        let backgrounds = [RGB(0,0,0),RGB(255,255,255)]
        var tested = 0
        for source in sources { for light in [false,true] { for surface in Surface.allCases { for tint in Tint.allCases {
            let tokens = Palette.theme(from:source,surface:surface,light:light,tint:tint)
            for role in roles {
                let matte = PlayerSurfacePalette.matte(tokens,role:role)
                precondition(PlayerSurfacePalette.readable(matte,tokens:tokens,role:role),"matte not readable: \\(role), \\(tokens)")
                if role.onArtwork && !tokens.mono { precondition(Palette.oklch(matte).c > 0.01, "art palette gray") }
                let scrim = PlayerSurfacePalette.darkInk(tokens:tokens,role:role) ? backgrounds[1] : backgrounds[0]
                if role.isChrome {
                    for alpha in [0.05,0.15,0.35,1.0] {
                        let worst = PlayerSurfacePalette.scrimAlpha(tokens,role:role,tintAlpha:alpha)
                        let safety = PlayerSurfacePalette.scrimAlpha(tokens,role:role,tintAlpha:alpha,knownThemeBackdrop:true)
                        precondition(safety <= worst)
                        for background in PlayerSurfacePalette.themeBackdrops(tokens) {
                            let substrate = PlayerSurfacePalette.mix(background,scrim,by:safety)
                            precondition(PlayerSurfacePalette.readable(PlayerSurfacePalette.mix(substrate,matte,by:alpha),tokens:tokens,role:role))
                            tested += 1
                        }
                    }
                }
                let coverSafety = PlayerSurfacePalette.scrimAlpha(tokens,role:role,tintAlpha:0)
                for background in backgrounds {
                    for alpha in [0.05,0.35,0.70,1.0] {
                        for artwork in backgrounds {
                            let coverMix = PlayerSurfacePalette.mix(background,artwork,by:alpha)
                            let covered = PlayerSurfacePalette.mix(coverMix,scrim,by:coverSafety)
                            precondition(PlayerSurfacePalette.readable(covered,tokens:tokens,role:role),"cover contrast")
                            tested += 1
                        }
                        let safety = PlayerSurfacePalette.scrimAlpha(tokens,role:role,tintAlpha:alpha)
                        let substrate = PlayerSurfacePalette.mix(background,scrim,by:safety)
                        let glass = PlayerSurfacePalette.mix(substrate,matte,by:alpha)
                        precondition(PlayerSurfacePalette.readable(glass,tokens:tokens,role:role),"glass contrast: \\(role), \\(tokens), \\(alpha)")
                        tested += 1
                    }
                }
            }
        } } } }
        print("Player surface defaults/range/accessibility and \\(tested) contrast-bound cases passed")
    }
}
"""
with tempfile.TemporaryDirectory() as work:
    path = Path(work) / "SurfaceTest.swift"
    path.write_text(swift)
    executable = str(Path(work) / "surface-test")
    subprocess.run(["swiftc", "-parse-as-library", str(path),
        str(src / "DesignSystem/Palette.swift"), str(src / "DesignSystem/CoverShift.swift"),
        str(src / "Features/Player/PlayerSurfacePolicy.swift"), "-o", executable], check=True)
    subprocess.run([executable], check=True)
