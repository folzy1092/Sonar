fn main() {
  #[cfg(target_os = "macos")]
  if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
    let mut build = cc::Build::new();
    for file in ["macos/Audio.m", "macos/System.m", "macos/Media.m", "macos/Shortcuts.m"] {
      println!("cargo:rerun-if-changed={file}");
      build.file(file);
    }
    build.flag("-fobjc-arc").flag("-fblocks").flag("-mmacosx-version-min=14.0").compile("sonar_macos");
    for framework in ["AppKit", "Carbon", "WebKit", "AudioToolbox", "CoreAudio", "ServiceManagement", "MediaPlayer", "ImageIO", "UserNotifications"] {
      println!("cargo:rustc-link-lib=framework={framework}");
    }
  }
  tauri_build::build()
}
