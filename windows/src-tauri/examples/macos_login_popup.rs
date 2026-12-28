//! cargo run --locked --example macos_login_popup
//! Локальная страница и about:blank. Без сети, аккаунтов и данных приложения.
#[cfg(target_os = "macos")]
#[path = "../src/macos/login/popups.rs"]
mod popups;

#[cfg(target_os = "macos")]
fn main() {
  use std::{sync::mpsc, time::{Duration, Instant}};
  use tauri::{Manager, WebviewUrl, WebviewWindowBuilder};

  let mut context = tauri::generate_context!();
  context.config_mut().identifier = format!("com.folzy.popup-test-{}", std::process::id());
  context.config_mut().app.windows.clear();
  tauri::Builder::default().register_uri_scheme_protocol("sonar-fixture", |_, request| {
    let page = match request.uri().path() {
      "/auth" => "<script>window.opener.postMessage('fixture-complete', '*')</script>",
      _ => "<!doctype html><title>Login fixture</title>",
    };
    tauri::http::Response::builder().header("Content-Type", "text/html")
      .body(page.as_bytes()).unwrap()
  }).setup(|app| {
    app.set_activation_policy(tauri::ActivationPolicy::Prohibited);
    let handle = app.handle().clone();
    let (tx, rx) = mpsc::channel();
    let blank = WebviewUrl::External("about:blank".parse()?);
    let windows = popups::SoundCloudPopups::new();
    let page = WebviewUrl::External("sonar-fixture://localhost/index.html".parse()?);
    let parent = WebviewWindowBuilder::new(app.handle(), "fixture-login", page)
      .incognito(true).visible(false).focused(false);
    let opener = windows.attach(app.handle(), parent).build()?;
    let other = WebviewWindowBuilder::new(app.handle(), "fixture-other", blank)
      .incognito(true).visible(false).focused(false).build()?;
    std::thread::spawn(move || {
      let result = (|| -> anyhow::Result<()> {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
          let reply = tx.clone();
          opener.eval_with_callback(r#"(() => {
            try {
              if (!window.fixture) {
                window.addEventListener('message', e => {
                  if (e.source === window.fixture && e.data === 'fixture-complete') window.completed = true;
                });
                window.fixture = window.open('sonar-fixture://localhost/auth', '_blank', 'width=650,height=650');
              }
              if (!window.fixture) return 'failed';
              return window.completed ? 'complete' : 'waiting';
            } catch (e) { return String(e); }
          })()"#, move |value| { let _ = reply.send(value); })?;
          if let Ok(result) = rx.recv_timeout(Duration::from_millis(150)) {
            if result == r#""complete""# { break; }
            anyhow::ensure!(result == r#""waiting""#, "window.opener отсутствует ({result})");
            std::thread::sleep(Duration::from_millis(25));
          }
          anyhow::ensure!(Instant::now() < deadline, "не получен ответ дочернего окна");
        }
        let open = handle.webview_windows();
        anyhow::ensure!(open.len() == 3, "ожидалось отдельное управляемое окно");
        drop(open);
        drop(windows);
        let deadline = Instant::now() + Duration::from_secs(5);
        while handle.webview_windows().len() != 2 && Instant::now() < deadline {
          std::thread::sleep(Duration::from_millis(25));
        }
        let remaining = handle.webview_windows();
        anyhow::ensure!(remaining.len() == 2 && remaining.contains_key(opener.label()) && remaining.contains_key(other.label()),
          "проверка закрытия дочернего окна не прошла");
        Ok(())
      })();
      match result {
        Ok(()) => { println!("WKWebView получил ответ через window.opener. Закрыто только дочернее окно."); handle.exit(0); }
        Err(e) => { eprintln!("WKWebView: {e}"); handle.exit(1); }
      }
    });
    Ok(())
  }).run(context).unwrap();
}

#[cfg(not(target_os = "macos"))]
fn main() {}
