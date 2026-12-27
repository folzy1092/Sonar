//! Ворота сети офлайн-режима (`docs/OFFLINE.md` §5.2): каждый `reqwest::Client` Sonar строится здесь.
//! Слой на уровне соединения (`connector_layer`) отказывает в любом новом соединении, пока `offline::is_on()`.
//! Уже открытое keep-alive соединение слой не видит — поэтому `Core::http()` в офлайне отдаёт второй клиент
//! без пула (`client(true)`): ему нечего переиспользовать, каждое соединение идёт через ворота.
use std::future::Future;
use std::pin::Pin;
use std::task::{Context, Poll};
use std::time::Duration;

use tower::{Layer, Service};

type BoxError = Box<dyn std::error::Error + Send + Sync>;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// Ограничивает ожидание следующей порции, не длительность всей загрузки трека или обновления.
const IDLE_READ_TIMEOUT: Duration = Duration::from_secs(45);

fn with_timeouts(builder: reqwest::ClientBuilder, read_timeout: Duration) -> reqwest::ClientBuilder {
  builder.connect_timeout(CONNECT_TIMEOUT).read_timeout(read_timeout)
}

/// Клиент Sonar. `no_pool` — без keep-alive (клиент офлайна).
pub fn client(no_pool: bool) -> reqwest::Client {
  build_client(no_pool, false)
}

/// Сеть автообновления с тем же TLS и офлайн-сторожем. Ссылки ленты и файла не должны перенаправлять.
pub fn update_client() -> reqwest::Client {
  build_client(true, true)
}

/// Канал «Только мне» (`github_dev.rs`): GitHub Releases. Перенаправления решает `redirect` (только HTTPS и хосты
/// GitHub из списка), без пула, с тем же TLS и офлайн-сторожем. Куки reqwest не хранит (нет фичи `cookies`).
pub fn github_client(redirect: fn() -> reqwest::redirect::Policy) -> reqwest::Client {
  build(true, Some(redirect))
}

fn build_client(no_pool: bool, no_redirects: bool) -> reqwest::Client {
  build(no_pool, if no_redirects { Some(reqwest::redirect::Policy::none) } else { None })
}

fn build(no_pool: bool, redirect: Option<fn() -> reqwest::redirect::Policy>) -> reqwest::Client {
  let base = || {
    let b = with_timeouts(reqwest::Client::builder(), IDLE_READ_TIMEOUT).gzip(true).connector_layer(OfflineLayer);
    let b = match redirect {
      Some(policy) => b.redirect(policy()),
      None => b,
    };
    if no_pool { b.pool_max_idle_per_host(0) } else { b }
  };
  // своя проверка сертификатов (`tls.rs`: UnknownIssuer → встроенные корни); не собралась или reqwest её не принял
  // (разошлись версии rustls) — клиент с проверкой reqwest, как было
  if let Some(cfg) = tls_config() {
    match base().tls_backend_preconfigured(cfg).build() {
      Ok(c) => return c,
      Err(e) => log::warn!("своя проверка сертификатов не подошла reqwest, остаётся обычная: {e}"),
    }
  }
  base().build().expect("http client")
}

fn tls_config() -> Option<rustls::ClientConfig> {
  static CFG: std::sync::OnceLock<Option<rustls::ClientConfig>> = std::sync::OnceLock::new();
  CFG
    .get_or_init(|| {
      crate::tls::client_config()
        .map_err(|e| log::warn!("своя проверка сертификатов не собралась, остаётся обычная: {e}"))
        .ok()
    })
    .clone()
}

/// Ошибка запроса со всей цепочкой причин: reqwest пишет только «error sending request for url (…)», а что внутри —
/// таймаут, обрыв, отказ в соединении или сертификат — лежит в `source()`. Для журнала.
pub fn why(err: &(dyn std::error::Error + 'static)) -> String {
  let mut out = err.to_string();
  let mut cur = err.source();
  while let Some(e) = cur {
    let t = e.to_string();
    if !out.contains(&t) {
      out.push_str(": ");
      out.push_str(&t);
    }
    cur = e.source();
  }
  out
}

#[derive(Debug)]
struct OfflineError;

impl std::fmt::Display for OfflineError {
  fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
    f.write_str(crate::offline::MESSAGE)
  }
}

impl std::error::Error for OfflineError {}

#[derive(Clone, Copy)]
struct OfflineLayer;

impl<S> Layer<S> for OfflineLayer {
  type Service = OfflineGate<S>;
  fn layer(&self, inner: S) -> Self::Service {
    OfflineGate(inner)
  }
}

#[derive(Clone)]
struct OfflineGate<S>(S);

impl<S, R> Service<R> for OfflineGate<S>
where
  S: Service<R, Error = BoxError>,
  S::Response: Send + 'static,
  S::Future: Send + 'static,
{
  type Response = S::Response;
  type Error = BoxError;
  type Future = Pin<Box<dyn Future<Output = Result<S::Response, BoxError>> + Send>>;

  fn poll_ready(&mut self, cx: &mut Context<'_>) -> Poll<Result<(), BoxError>> {
    self.0.poll_ready(cx)
  }

  fn call(&mut self, req: R) -> Self::Future {
    if crate::offline::is_on() {
      crate::offline::note_blocked();
      return Box::pin(std::future::ready(Err(Box::new(OfflineError) as BoxError)));
    }
    Box::pin(self.0.call(req))
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::offline::{set_on, tests::FLAG};
  use std::sync::atomic::{AtomicUsize, Ordering};
  use std::sync::Arc;
  use tokio::io::{AsyncReadExt, AsyncWriteExt};

  /// Сервер на 127.0.0.1: считает принятые соединения, на каждый запрос отвечает «ok» и держит keep-alive.
  async fn counting_server() -> (String, Arc<AtomicUsize>) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    let accepted = Arc::new(AtomicUsize::new(0));
    let count = accepted.clone();
    tokio::spawn(async move {
      while let Ok((mut sock, _)) = listener.accept().await {
        count.fetch_add(1, Ordering::SeqCst);
        tokio::spawn(async move {
          let mut buf = [0u8; 2048];
          while let Ok(n) = sock.read(&mut buf).await {
            if n == 0 {
              break;
            }
            let reply = b"HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: keep-alive\r\n\r\nok";
            if sock.write_all(reply).await.is_err() {
              break;
            }
          }
        });
      }
    });
    (url, accepted)
  }

  /// Как `Core::http()`: в офлайне — клиент без пула.
  fn pick<'a>(live: &'a reqwest::Client, dead: &'a reqwest::Client) -> &'a reqwest::Client {
    if crate::offline::is_on() { dead } else { live }
  }

  /// HTTP-сеанс уже установлен: зависание до заголовков и посреди тела не должно ждать вечно.
  #[tokio::test]
  async fn idle_read_expires_before_headers_and_in_the_body() {
    for headers in [false, true] {
      let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
      let url = format!("http://{}/", listener.local_addr().unwrap());
      let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buf = [0u8; 1024];
        socket.read(&mut buf).await.unwrap();
        if headers {
          socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\na").await.unwrap();
        }
        std::future::pending::<()>().await;
      });
      let client = with_timeouts(reqwest::Client::builder().no_proxy(), Duration::from_millis(100)).build().unwrap();
      let result = tokio::time::timeout(Duration::from_secs(4), async {
        client.get(url).send().await?.bytes().await
      }).await.expect("чтение должно прерваться само");
      server.abort();
      assert!(result.unwrap_err().is_timeout());
    }
  }

  /// Пока приходят байты, весь ответ может занимать дольше одного окна таймаута.
  #[tokio::test]
  async fn active_stream_outlives_single_read_window() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/", listener.local_addr().unwrap());
    let server = tokio::spawn(async move {
      let (mut socket, _) = listener.accept().await.unwrap();
      let mut buf = [0u8; 1024];
      socket.read(&mut buf).await.unwrap();
      socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 16\r\n\r\n").await.unwrap();
      for _ in 0..16 {
        tokio::time::sleep(Duration::from_millis(40)).await;
        socket.write_all(b"a").await.unwrap();
      }
    });
    let client = with_timeouts(reqwest::Client::builder().no_proxy(), Duration::from_millis(400)).build().unwrap();
    assert_eq!(client.get(url).send().await.unwrap().text().await.unwrap(), "aaaaaaaaaaaaaaaa");
    server.await.unwrap();
  }

  #[tokio::test]
  async fn why_shows_the_cause_under_reqwest_text() {
    let _lock = FLAG.lock().unwrap_or_else(|p| p.into_inner());
    set_on(false);
    // порт 1 на 127.0.0.1 закрыт — reqwest скажет «error sending request», причина — глубже
    let err = client(true).get("http://127.0.0.1:1/").send().await.unwrap_err();
    let text = why(&err);
    assert!(text.starts_with(&err.to_string()), "{text}");
    assert!(text.len() > err.to_string().len(), "причина дописана: {text}");
  }

  #[tokio::test]
  async fn strict_offline_never_reaches_rejecting_transport() {
    let _lock = FLAG.lock().unwrap_or_else(|p| p.into_inner());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let hits = Arc::new(AtomicUsize::new(0));
    let count = hits.clone();
    let endpoint = tokio::spawn(async move {
      while let Ok((mut socket, _)) = listener.accept().await {
        count.fetch_add(1, Ordering::SeqCst);
        let mut buf = [0; 2048];
        socket.read(&mut buf).await.unwrap();
        socket.write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").await.unwrap();
      }
    });
    let (live, dead, update) = (client(false), client(true), update_client());
    let routes = ["cover", "lyrics", "telemetry", "update", "queue", "blend"];
    for offline in [false, true, false] {
      hits.store(0, Ordering::SeqCst);
      set_on(offline);
      for route in routes {
        let url = format!("{base}/{route}");
        let http = pick(&live, &dead);
        let result = match route {
          "telemetry" => http.post(url),
          "blend" => http.get(url).header("Range", "bytes=0-2047"),
          "update" => update.get(url),
          _ => http.get(url),
        }.send().await;
        if offline {
          let error = result.unwrap_err();
          assert!(why(&error).contains(crate::offline::MESSAGE), "{route}: {error:?}");
        } else {
          assert_eq!(result.unwrap().status(), reqwest::StatusCode::FORBIDDEN, "{route}");
        }
      }
      assert_eq!(hits.load(Ordering::SeqCst), if offline { 0 } else { routes.len() });
    }
    endpoint.abort();
  }

  #[tokio::test]
  async fn offline_opens_no_connections_even_over_keep_alive() {
    let _lock = FLAG.lock().unwrap_or_else(|p| p.into_inner());
    let (url, accepted) = counting_server().await;
    let (live, dead) = (client(false), client(true));

    set_on(false);
    assert_eq!(pick(&live, &dead).get(&url).send().await.unwrap().text().await.unwrap(), "ok");
    assert_eq!(accepted.load(Ordering::SeqCst), 1, "в сети — одно соединение, дальше оно в пуле");

    set_on(true);
    let before = crate::offline::blocked();
    let err = pick(&live, &dead).get(&url).send().await.unwrap_err();
    assert!(crate::offline::blocked() > before, "отбитое соединение попало в счётчик");
    let chain = std::iter::successors(Some(&err as &dyn std::error::Error), |e| e.source());
    assert!(chain.map(|e| e.to_string()).any(|t| t == crate::offline::MESSAGE), "ошибка офлайна, а не сети: {err:?}");
    assert!(dead.get(&url).send().await.is_err());

    set_on(false);
    assert_eq!(live.get(&url).send().await.unwrap().text().await.unwrap(), "ok");
    assert_eq!(accepted.load(Ordering::SeqCst), 1, "пока режим был включён, к серверу не ходили");
  }
}
