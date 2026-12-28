fn main() {
  #[cfg(windows)]
  {
    println!("cargo:rerun-if-changed=src/local/queue_drag.cpp");
    cc::Build::new().cpp(true).file("src/local/queue_drag.cpp").compile("sonar_queue_drag");
    for lib in ["shell32", "ole32", "user32", "uuid"] {
      println!("cargo:rustc-link-lib={lib}");
    }
  }
  tauri_build::build()
}
