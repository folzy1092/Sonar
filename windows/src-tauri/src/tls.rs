//! Проверка сертификатов (docs/PACK_1.md §3). Обычно — платформенная проверка Windows (`rustls-platform-verifier`,
//! как у reqwest по умолчанию). Если Windows не знает издателя (`UnknownIssuer`: в хранилище нет нужного корня или
//! сертификат подменил VPN / антивирус) — повторяем проверку по встроенным корням `webpki-roots`. Прошла — работаем и
//! один раз пишем в журнал, какой хост; не прошла и там — та же ошибка, что раньше. «Принять любой сертификат» нет.
//! Помогает это, когда в Windows не хватает корня; сертификат, подменённый VPN или антивирусом, встроенные корни не
//! примут никогда — тогда подсказка в «Проверке сервисов». Запасная проверка слабее Windows в двух местах: не смотрит
//! отзыв сертификата и примет корень, который админ убрал из «Доверенных» (не через «Недоверенные»).
//! Обновлятор (`tauri-plugin-updater`, JS `check()`) строит свой клиент мимо `net.rs` — его это не касается.
use std::collections::HashSet;
use std::sync::{Arc, Mutex};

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

#[derive(Debug)]
pub struct FallbackVerifier {
  platform: Arc<dyn ServerCertVerifier>,
  builtin: Arc<dyn ServerCertVerifier>,
  /// Хосты, о которых уже написали «проверен по встроенным корням», — одна строка на хост за запуск.
  noted: Mutex<HashSet<String>>,
}

impl FallbackVerifier {
  pub fn new(platform: Arc<dyn ServerCertVerifier>, builtin: Arc<dyn ServerCertVerifier>) -> Self {
    Self { platform, builtin, noted: Mutex::new(HashSet::new()) }
  }

  fn note_once(&self, host: &str) -> bool {
    self.noted.lock().unwrap_or_else(|p| p.into_inner()).insert(host.to_string())
  }
}

/// Хост без порта, пути и прочего — `ServerName` другого и не несёт.
pub fn host_of(name: &ServerName<'_>) -> String {
  name.to_str().into_owned()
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
    let first =
      quietly(|| self.platform.verify_server_cert(end_entity, intermediates, server_name, ocsp_response, now));
    let host = host_of(server_name);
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
}
