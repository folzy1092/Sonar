//! Проверка сертификатов (docs/PACK_1.md §3). Обычно — платформенная проверка Windows (`rustls-platform-verifier`,
//! как у reqwest по умолчанию). Если Windows не знает издателя (`UnknownIssuer`: в хранилище нет нужного корня или
//! сертификат подменил VPN / антивирус) — повторяем проверку по встроенным корням `webpki-roots`. Прошла — работаем и
//! один раз пишем в журнал, какой хост; не прошла и там — та же ошибка, что раньше. «Принять любой сертификат» нет.
//! Помогает это, когда в Windows не хватает корня; сертификат, подменённый VPN или антивирусом, встроенные корни не
//! примут никогда — тогда подсказка в «Проверке сервисов». Запасная проверка слабее Windows в двух местах: не смотрит
//! отзыв сертификата и примет корень, который админ убрал из «Доверенных» (не через «Недоверенные»).
//! Обновлятор (`tauri-plugin-updater`, JS `check()`) строит свой клиент мимо `net.rs` — его это не касается.
//!
//! «10 секунд» у `/cover` (PACK_1 §7а, корень 2026-12-02): на Windows платформенная проверка синхронно проверяет отзыв
//! сертификата (OCSP / CRL) с `dwUrlRetrievalTimeout = 10 с`; медленный OCSP-сервер CDN держал рукопожатие ровно 10 с,
//! и `connect_timeout` (тоже 10 с) отдавал 502. Теперь: успешная проверка запоминается на час (хост + сертификат) —
//! повторные соединения к тому же CDN её не ждут; новую ждём не дольше `PLATFORM_DEADLINE`, дальше — встроенные корни
//! (как при `UnknownIssuer`, без отзыва), а ответ Windows дописывается в фоне: «отозван» — следующее соединение упадёт.
use std::collections::{HashMap, HashSet};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::CryptoProvider;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{CertificateError, DigitallySignedStruct, Error, SignatureScheme};

/// Цель журнала платформенной проверки: её строки без хоста глушим (`crashlog::FileLogger`) — но только пока
/// идёт наш вызов (`QUIET`), у чужих клиентов (обновлятор) строка остаётся.
pub const PLATFORM_LOG_TARGET: &str = "rustls_platform_verifier";

thread_local! {
  static QUIET: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}

/// Строка журнала платформенной проверки, пока её зовёт `FallbackVerifier` (итог с хостом он пишет сам).
pub fn muted(target: &str) -> bool {
  target.starts_with(PLATFORM_LOG_TARGET) && QUIET.with(|q| q.get())
}

fn quietly<T>(f: impl FnOnce() -> T) -> T {
  struct Reset(bool);
  impl Drop for Reset {
    fn drop(&mut self) {
      QUIET.with(|q| q.set(self.0));
    }
  }
  let _reset = Reset(QUIET.with(|q| q.replace(true)));
  f()
}

/// Готовая настройка TLS для `reqwest::ClientBuilder::tls_backend_preconfigured`.
pub fn client_config() -> Result<rustls::ClientConfig, Error> {
  let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
  let platform = rustls_platform_verifier::Verifier::new(provider.clone())?;
  let verifier = FallbackVerifier::new(Arc::new(platform), builtin(provider.clone())?);
  let mut cfg = rustls::ClientConfig::builder_with_provider(provider)
    .with_safe_default_protocol_versions()?
    .dangerous()
    .with_custom_certificate_verifier(Arc::new(verifier))
    .with_no_client_auth();
  // HTTP/2 в reqwest Sonar не включён — как у reqwest без своей настройки
  cfg.alpn_protocols = vec![b"http/1.1".to_vec()];
  Ok(cfg)
}

/// Проверка по встроенным корням (`webpki-roots`, те же, что у librespot).
fn builtin(provider: Arc<CryptoProvider>) -> Result<Arc<dyn ServerCertVerifier>, Error> {
  let mut roots = rustls::RootCertStore::empty();
  roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
  rustls::client::WebPkiServerVerifier::builder_with_provider(Arc::new(roots), provider)
    .build()
    .map(|v| v as Arc<dyn ServerCertVerifier>)
    .map_err(|e| Error::General(e.to_string()))
}

/// Ошибка сертификата где-то в цепочке (rustls прячет её внутри `io::Error` и `reqwest::Error`) — для подсказки
/// «проверь VPN / антивирус» в «Проверке сервисов».
pub fn is_cert_error(err: &anyhow::Error) -> bool {
  err.chain().any(|e| {
    if let Some(Error::InvalidCertificate(_)) = e.downcast_ref::<Error>() {
      return true;
    }
    // rustls кладёт ошибку внутрь io::Error, а его source() отдаёт уже её источник — достаём руками
    let inner = e.downcast_ref::<std::io::Error>().and_then(|io| io.get_ref());
    if let Some(Error::InvalidCertificate(_)) = inner.and_then(|x| x.downcast_ref::<Error>()) {
      return true;
    }
    let text = e.to_string();
    text.contains("invalid peer certificate") || text.contains("UnknownIssuer")
  })
}

/// Сколько ждать платформенную проверку (с отзывом по сети), прежде чем принять встроенные корни.
pub const PLATFORM_DEADLINE: Duration = Duration::from_secs(2);
/// Сколько помнить, что Windows сертификат приняла.
const VERIFIED_TTL: Duration = Duration::from_secs(3600);
const VERIFIED_MAX: usize = 512;

/// Что Windows сказала про сертификат: приняла (до какого времени помним) или отвергла.
#[derive(Debug, Clone)]
enum Verdict {
  Ok(Instant),
  Bad(Error),
}

#[derive(Debug)]
pub struct FallbackVerifier {
  platform: Arc<dyn ServerCertVerifier>,
  builtin: Arc<dyn ServerCertVerifier>,
  /// Хосты, о которых уже написали «проверен по встроенным корням», — одна строка на хост за запуск.
  noted: Mutex<HashSet<String>>,
  /// Ответы платформы по (хост, сертификат) — общие с фоновыми потоками опоздавших проверок.
  verdicts: Arc<Mutex<HashMap<(String, Vec<u8>), Verdict>>>,
  deadline: Duration,
}

impl FallbackVerifier {
  pub fn new(platform: Arc<dyn ServerCertVerifier>, builtin: Arc<dyn ServerCertVerifier>) -> Self {
    Self::with_deadline(platform, builtin, PLATFORM_DEADLINE)
  }

  pub fn with_deadline(platform: Arc<dyn ServerCertVerifier>, builtin: Arc<dyn ServerCertVerifier>, deadline: Duration) -> Self {
    Self { platform, builtin, noted: Mutex::new(HashSet::new()), verdicts: Arc::new(Mutex::new(HashMap::new())), deadline }
  }

  fn note_once(&self, host: &str) -> bool {
    self.noted.lock().unwrap_or_else(|p| p.into_inner()).insert(host.to_string())
  }
}

/// Хост без порта, пути и прочего — `ServerName` другого и не несёт.
pub fn host_of(name: &ServerName<'_>) -> String {
  name.to_str().into_owned()
}

fn remember(verdicts: &Mutex<HashMap<(String, Vec<u8>), Verdict>>, key: (String, Vec<u8>), result: &Result<ServerCertVerified, Error>) {
  let mut map = verdicts.lock().unwrap_or_else(|p| p.into_inner());
  if map.len() >= VERIFIED_MAX {
    let now = Instant::now();
    map.retain(|_, v| matches!(v, Verdict::Ok(until) if *until > now));
    if map.len() >= VERIFIED_MAX {
      map.clear();
    }
  }
  let verdict = match result {
    Ok(_) => Verdict::Ok(Instant::now() + VERIFIED_TTL),
    // надолго помним только отзыв: остальные отказы бывают временными (сеть не дала промежуточный сертификат,
    // сбитые часы, сбой системного вызова) — их Windows перепроверит на следующем соединении
    Err(e @ Error::InvalidCertificate(CertificateError::Revoked)) => Verdict::Bad(e.clone()),
    Err(_) => return,
  };
  map.insert(key, verdict);
}

impl FallbackVerifier {
  /// Платформенная проверка, но не дольше `deadline`: `Err(rx)` — не успела (её ответ допишется в `verdicts` сам,
  /// а дождаться его можно из `rx`).
  fn platform_in_time(
    &self,
    key: &(String, Vec<u8>),
    end_entity: &CertificateDer<'_>,
    intermediates: &[CertificateDer<'_>],
    server_name: &ServerName<'_>,
    ocsp_response: &[u8],
    now: UnixTime,
  ) -> Result<Result<ServerCertVerified, Error>, mpsc::Receiver<Result<ServerCertVerified, Error>>> {
    match self.verdicts.lock().unwrap_or_else(|p| p.into_inner()).get(key) {
      Some(Verdict::Ok(until)) if *until > Instant::now() => return Ok(Ok(ServerCertVerified::assertion())),
      Some(Verdict::Bad(e)) => return Ok(Err(e.clone())),
      _ => {}
    }
    let (tx, rx) = mpsc::channel();
    let platform = self.platform.clone();
    let verdicts = self.verdicts.clone();
    let (end, inter, name, ocsp, key) = (
      end_entity.clone().into_owned(),
      intermediates.iter().map(|c| c.clone().into_owned()).collect::<Vec<_>>(),
      server_name.to_owned(),
      ocsp_response.to_vec(),
      key.clone(),
    );
    let spawned = std::thread::Builder::new().name("tls-verify".into()).spawn(move || {
      let result = quietly(|| platform.verify_server_cert(&end, &inter, &name, &ocsp, now));
      remember(&verdicts, key, &result);
      let _ = tx.send(result);
    });
    if spawned.is_err() {
      // поток не создался — проверяем здесь же, как раньше
      return Ok(quietly(|| self.platform.verify_server_cert(end_entity, intermediates, server_name, ocsp_response, now)));
    }
    rx.recv_timeout(self.deadline).map_err(|_| rx)
  }
}

impl ServerCertVerifier for FallbackVerifier {
  fn verify_server_cert(
    &self,
    end_entity: &CertificateDer<'_>,
    intermediates: &[CertificateDer<'_>],
    server_name: &ServerName<'_>,
    ocsp_response: &[u8],
    now: UnixTime,
  ) -> Result<ServerCertVerified, Error> {
    let host = host_of(server_name);
    let key = (host.clone(), end_entity.as_ref().to_vec());
    let first = match self.platform_in_time(&key, end_entity, intermediates, server_name, ocsp_response, now) {
      Ok(first) => first,
      Err(rx) => {
        // Windows проверяет отзыв по сети дольше `deadline`: встроенные корни приняли — пускаем сейчас, её ответ — к
        // следующему соединению. Не приняли (корень антивируса, неполная цепочка) — решает Windows, ждём её до конца.
        let late = self.builtin.verify_server_cert(end_entity, intermediates, server_name, ocsp_response, now);
        if late.is_ok() {
          if self.note_once(&format!("slow:{host}")) {
            log::warn!("сертификат {host}: Windows долго проверяет отзыв — пока проверен по встроенным корням");
          }
          return late;
        }
        rx.recv().unwrap_or_else(|_| Err(Error::General("проверка сертификата не ответила".into())))
      }
    };
    match first {
      Ok(ok) => Ok(ok),
      Err(Error::InvalidCertificate(CertificateError::UnknownIssuer)) => {
        match self.builtin.verify_server_cert(end_entity, intermediates, server_name, ocsp_response, now) {
          Ok(ok) => {
            if self.note_once(&host) {
              log::warn!("сертификат {host} проверен по встроенным корням (Windows не знает издателя)");
            }
            Ok(ok)
          }
          Err(e) => {
            log::error!(
              "сертификат {host} не прошёл проверку: UnknownIssuer, по встроенным корням — {e}; \
               возможно, VPN или антивирус подменяют сертификаты"
            );
            Err(Error::InvalidCertificate(CertificateError::UnknownIssuer))
          }
        }
      }
      Err(e) => {
        log::error!("сертификат {host} не прошёл проверку: {e}");
        Err(e)
      }
    }
  }

  fn verify_tls12_signature(
    &self,
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
  ) -> Result<HandshakeSignatureValid, Error> {
    self.platform.verify_tls12_signature(message, cert, dss)
  }

  fn verify_tls13_signature(
    &self,
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
  ) -> Result<HandshakeSignatureValid, Error> {
    self.platform.verify_tls13_signature(message, cert, dss)
  }

  fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
    self.platform.supported_verify_schemes()
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use std::sync::atomic::{AtomicUsize, Ordering};

  /// Подставная проверка: заданный ответ и счётчик вызовов.
  #[derive(Debug)]
  struct Fake {
    answer: Option<CertificateError>,
    calls: AtomicUsize,
  }

  impl Fake {
    fn new(answer: Option<CertificateError>) -> Arc<Self> {
      Arc::new(Self { answer, calls: AtomicUsize::new(0) })
    }
  }

  impl ServerCertVerifier for Fake {
    fn verify_server_cert(
      &self,
      _: &CertificateDer<'_>,
      _: &[CertificateDer<'_>],
      _: &ServerName<'_>,
      _: &[u8],
      _: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
      self.calls.fetch_add(1, Ordering::SeqCst);
      match &self.answer {
        None => Ok(ServerCertVerified::assertion()),
        Some(e) => Err(Error::InvalidCertificate(e.clone())),
      }
    }
    fn verify_tls12_signature(
      &self,
      _: &[u8],
      _: &CertificateDer<'_>,
      _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
      Ok(HandshakeSignatureValid::assertion())
    }
    fn verify_tls13_signature(
      &self,
      _: &[u8],
      _: &CertificateDer<'_>,
      _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
      Ok(HandshakeSignatureValid::assertion())
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
      vec![SignatureScheme::ED25519]
    }
  }

  fn check(v: &FallbackVerifier) -> Result<ServerCertVerified, Error> {
    let cert = CertificateDer::from(vec![0u8; 4]);
    let name = ServerName::try_from("api.example.com").unwrap();
    v.verify_server_cert(&cert, &[], &name, &[], UnixTime::now())
  }

  #[test]
  fn unknown_issuer_falls_back_to_builtin_roots() {
    let (platform, builtin) = (Fake::new(Some(CertificateError::UnknownIssuer)), Fake::new(None));
    let v = FallbackVerifier::new(platform.clone(), builtin.clone());
    assert!(check(&v).is_ok(), "встроенные корни приняли — соединяемся");
    assert!(check(&v).is_ok());
    assert_eq!(builtin.calls.load(Ordering::SeqCst), 2);
    assert!(!v.note_once("api.example.com"), "о хосте уже написали — второй строки не будет");
  }

  #[test]
  fn builtin_refusal_keeps_the_original_error() {
    let v = FallbackVerifier::new(
      Fake::new(Some(CertificateError::UnknownIssuer)),
      Fake::new(Some(CertificateError::BadSignature)),
    );
    assert!(matches!(check(&v), Err(Error::InvalidCertificate(CertificateError::UnknownIssuer))));
  }

  #[test]
  fn other_errors_and_success_do_not_touch_builtin() {
    let builtin = Fake::new(None);
    let expired = FallbackVerifier::new(Fake::new(Some(CertificateError::Expired)), builtin.clone());
    assert!(matches!(check(&expired), Err(Error::InvalidCertificate(CertificateError::Expired))), "просроченный — не чиним");
    let fine = FallbackVerifier::new(Fake::new(None), builtin.clone());
    assert!(check(&fine).is_ok());
    assert_eq!(builtin.calls.load(Ordering::SeqCst), 0);
    assert_eq!(fine.supported_verify_schemes(), vec![SignatureScheme::ED25519], "схемы подписи — от платформы");
  }

  #[test]
  fn builtin_store_is_real_and_rejects_garbage() {
    let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
    let v = FallbackVerifier::new(Fake::new(Some(CertificateError::UnknownIssuer)), builtin(provider).unwrap());
    assert!(check(&v).is_err(), "мусор вместо сертификата встроенные корни не принимают");
  }

  #[test]
  fn cert_error_is_found_deep_in_the_chain() {
    let io = std::io::Error::new(std::io::ErrorKind::InvalidData, Error::InvalidCertificate(CertificateError::UnknownIssuer));
    assert!(is_cert_error(&anyhow::Error::new(io).context("error sending request")));
    // без текста — только по типу внутри io::Error
    let io = std::io::Error::new(std::io::ErrorKind::InvalidData, Error::InvalidCertificate(CertificateError::Expired));
    assert!(is_cert_error(&anyhow::Error::new(io)));
    assert!(is_cert_error(&anyhow::anyhow!("invalid peer certificate: UnknownIssuer")));
    assert!(!is_cert_error(&anyhow::anyhow!("SoundCloud: не ответил за 8 с")));
  }

  #[test]
  fn platform_lines_are_muted_only_inside_our_call() {
    let target = "rustls_platform_verifier::verification::windows";
    assert!(!muted(target), "чужой клиент (обновлятор) — строка остаётся");
    assert!(quietly(|| muted(target) && !muted("sonar_lib::tls")));
    assert!(!muted(target), "после вызова — снова слышно");
  }

  #[test]
  fn host_has_no_port_or_path() {
    assert_eq!(host_of(&ServerName::try_from("music.yandex.ru").unwrap()), "music.yandex.ru");
  }

  /// Платформа отвечает, когда её отпустят: проверка «Windows ждёт OCSP».
  #[derive(Debug)]
  struct Slow {
    delay: Duration,
    answer: Option<CertificateError>,
    calls: AtomicUsize,
  }

  impl ServerCertVerifier for Slow {
    fn verify_server_cert(
      &self,
      _: &CertificateDer<'_>,
      _: &[CertificateDer<'_>],
      _: &ServerName<'_>,
      _: &[u8],
      _: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
      self.calls.fetch_add(1, Ordering::SeqCst);
      std::thread::sleep(self.delay);
      match &self.answer {
        None => Ok(ServerCertVerified::assertion()),
        Some(e) => Err(Error::InvalidCertificate(e.clone())),
      }
    }
    fn verify_tls12_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
      Ok(HandshakeSignatureValid::assertion())
    }
    fn verify_tls13_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
      Ok(HandshakeSignatureValid::assertion())
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
      vec![SignatureScheme::ED25519]
    }
  }

  #[test]
  fn verified_cert_is_remembered() {
    let (platform, builtin) = (Fake::new(None), Fake::new(None));
    let v = FallbackVerifier::new(platform.clone(), builtin.clone());
    assert!(check(&v).is_ok());
    assert!(check(&v).is_ok());
    assert_eq!(platform.calls.load(Ordering::SeqCst), 1, "второе соединение не ждёт Windows");
  }

  #[test]
  fn slow_platform_does_not_hold_the_handshake() {
    let platform = Arc::new(Slow { delay: Duration::from_millis(300), answer: None, calls: AtomicUsize::new(0) });
    let builtin = Fake::new(None);
    let v = FallbackVerifier::with_deadline(platform.clone(), builtin.clone(), Duration::from_millis(20));
    let started = Instant::now();
    assert!(check(&v).is_ok());
    assert!(started.elapsed() < Duration::from_millis(250), "не ждём медленный OCSP");
    assert_eq!(builtin.calls.load(Ordering::SeqCst), 1);
    std::thread::sleep(Duration::from_millis(400));
    assert!(check(&v).is_ok());
    assert_eq!(platform.calls.load(Ordering::SeqCst), 1, "опоздавший ответ Windows запомнен");
  }

  #[test]
  fn late_revocation_fails_next_connection() {
    let platform = Arc::new(Slow { delay: Duration::from_millis(100), answer: Some(CertificateError::Revoked), calls: AtomicUsize::new(0) });
    let v = FallbackVerifier::with_deadline(platform, Fake::new(None), Duration::from_millis(10));
    assert!(check(&v).is_ok(), "пока Windows думает — встроенные корни");
    std::thread::sleep(Duration::from_millis(250));
    assert!(matches!(check(&v), Err(Error::InvalidCertificate(CertificateError::Revoked))));
  }

  #[test]
  fn builtin_refusal_waits_for_slow_platform() {
    // корень антивируса знает только Windows: встроенные корни отказали — ждём её ответа, а не рвём соединение
    let platform = Arc::new(Slow { delay: Duration::from_millis(60), answer: None, calls: AtomicUsize::new(0) });
    let v = FallbackVerifier::with_deadline(platform, Fake::new(Some(CertificateError::UnknownIssuer)), Duration::from_millis(5));
    assert!(check(&v).is_ok());
  }

  #[test]
  fn temporary_platform_errors_are_not_remembered() {
    let platform = Fake::new(Some(CertificateError::Expired));
    let v = FallbackVerifier::new(platform.clone(), Fake::new(None));
    assert!(check(&v).is_err());
    assert!(check(&v).is_err());
    assert_eq!(platform.calls.load(Ordering::SeqCst), 2, "часы поправили или сеть вернулась — Windows проверит заново");
  }
}
