#!/usr/bin/env python3
"""Real palette/policy on host + actual SwiftUI binding/source checks (not a device rendering test)."""
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
src = root / "ios/Sonar"
read = lambda path: (src / path).read_text()
full = read("Features/Player/FullPlayerView.swift")
prefs = read("Features/Settings/Player/PlayerViewSettingsView.swift")
mini = read("Features/Player/MiniStyle.swift")
footer = read("Features/Player/PlayerNextFooter.swift")
fill = read("Features/Player/PlayerSurfaceFill.swift")
defaults = read("Core/Settings/SettingsDefaults+Player.swift")
sync_policy = read("Core/Sync/SyncModels.swift")
assert all("role: ." + role in full for role in ["lyrics", "context", "controls", "theme"])
assert "role: .next" in footer and "PlayerSurfaceFill(shape: shape" in mini
assert "style.background == .cover" in mini and "style.corners.radius(height: height)" in mini
assert "PlayerMatteFill" not in full + footer
assert "shape.fill(.ultraThinMaterial)" in fill and "shape.fill(tint.opacity(prefs.tintAlpha))" in fill
assert ".opacity(glass ? prefs.tintAlpha : 1)" in fill and ".compositingGroup()" in fill
assert "accessibilityReduceTransparency" in fill and "contrast == .increased" in fill
assert "if surface.material == .glass {" in prefs and "range: 5 ... 100, step: 5" in prefs
assert prefs.count('ChoiceItem(id: "matte"') == prefs.count('ChoiceItem(id: "glass"') == 1
assert "PlayerSurfaceMaterial.matte.rawValue" in defaults and "defaultOpacity" in defaults
assert '"player.surface_material"' in sync_policy and '"player.surface_opacity"' in sync_policy
assert "glassEffect(" not in fill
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
        let sources: [RGB?] = [nil, RGB(30,95,235), RGB(245,100,25), RGB(154,30,145), RGB(225,209,94), RGB(120,120,120)]
        let roles: [PlayerSurfaceRole] = [.context,.lyrics,.controls,.next,.theme,.miniPalette]
        let backgrounds = [RGB(0,0,0),RGB(255,255,255)]
        var tested = 0
        for source in sources { for light in [false,true] { for surface in Surface.allCases { for tint in Tint.allCases {
            let tokens = Palette.theme(from:source,surface:surface,light:light,tint:tint)
            for role in roles {
                let matte = PlayerSurfacePalette.matte(tokens,role:role)
                precondition(PlayerSurfacePalette.readable(matte,tokens:tokens,role:role),"matte not readable: \\(role), \\(tokens)")
                if role.onArtwork && !tokens.mono { precondition(Palette.oklch(matte).c > 0.01, "art palette gray") }
                let scrim = PlayerSurfacePalette.darkInk(tokens:tokens,role:role) ? backgrounds[1] : backgrounds[0]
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
