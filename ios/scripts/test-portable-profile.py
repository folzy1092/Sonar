"""P08. Swift 6 на macOS. На входе файлы Windows/Android или общий вектор, на выходе файл iOS."""
from argparse import ArgumentParser
from pathlib import Path
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
src = ios / "Sonar"
parser = ArgumentParser()
parser.add_argument("inputs", nargs="*", type=Path)
parser.add_argument("--output", type=Path)
parser.add_argument("--appearance", type=Path, help="Реальный экспорт Sonar/monolith")
parser.add_argument("--appearance-output", type=Path)
args = parser.parse_args()
inputs = args.inputs or [ios.parent / "shared/studio/portable-profile.json"]


def section(file, begin, end):
    raw = (src / (file + ".swift")).read_text()
    start = raw.index(begin)
    return raw[start:raw.index(end, start)]


with tempfile.TemporaryDirectory(prefix="sonar-profile-") as directory:
    folder = Path(directory)
    look = "Features/Settings/Look/LookModel"
    deps = folder / "Dependencies.swift"
    deps.write_text("""import Foundation
enum Surface: String { case classic, monolith, echo, signal, edge, tactile }
enum MixOptions { static let keys = ["wave.discovery"] }
struct AccountStore {
    struct User { let id: String }
    static let shared = Self()
    let user: User? = nil
    let apiBaseURL: URL? = nil
}
enum SettingsDefaults {
    static let look: [String: SettingValue] = ["appearance.style": .string("classic"), "appearance.surface": .string("classic")]
    static let player: [String: SettingValue] = ["audio.eq": .string(""), "audio.eq_enabled": .bool(true)]
    static let system: [String: SettingValue] = [:]
}
extension PlayerSurfacePreferences {
    @MainActor static func current(_ store: SettingsStore) -> Self { Self(material: "matte", opacity: 80) }
}
""" + section(look, "enum LookKey {", "enum AppearanceMode:")
        + section("DesignSystem/Icons/IconPaths", "enum IconName:", "extension IconName")
        + section("Core/Sync/SyncModels", "enum RetiredAudioSettings", "\n}") + "\n}\n"
        + section("Core/Sync/SyncModels", "extension JSONValue {", "\n}") + "\n}\n"
        + section(look, "struct StylePreset:", "enum ClassicSwitch")
        + section("Playback/PlayerDSP", "enum Equalizer {", "    static func filters(")
        + section("Playback/PlayerDSP", "    private static func formatted(", "\n}") + "\n}\n"
        + section("Core/Settings/EqualizerExtras", "enum EqualizerUserPresets", "enum EqualizerCurve")
        + section("Features/Player/PlayerSurfacePolicy", "enum PlayerSurfaceMaterial", "enum PlayerSurfaceRole"))
    binary = folder / "test"
    files = ["Core/Settings/" + item for item in
             ("SettingsFileV2", "SettingsFileV3", "SettingsProfile", "SettingsStore")]
    files += ["Core/Library/LibraryFolders", "Core/Models/JSONValue", "Core/Appearance/CustomStyles", "Playback/Gestures", "Playback/WavePickRevision"]
    subprocess.run(["swiftc", "-swift-version", "6", *[src / (file + ".swift") for file in files],
                    deps, ios / "scripts/test-portable-profile.swift", "-o", binary], check=True, timeout=90)
    subprocess.run([binary, args.output or folder / "ios.sonarprefs", *inputs], check=True, timeout=60)
    subprocess.run([binary, "--appearance", args.appearance_output or folder / "style.sonarprefs",
                    *([args.appearance] if args.appearance else [])], check=True, timeout=60)
