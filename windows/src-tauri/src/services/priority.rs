//! Приоритетный сервис в общем поиске (`search.preferred`): для первых строк выдачи ищем тот же трек
//! в этом сервисе тем же строгим поиском двойника, что и резерв (`Core::search_twin`). Сырой запрос
//! в сервис не всегда поднимает нужный трек наверх, а строгая сверка находит.
//! Найденные и «нет» пары пишутся в `track_alias` (команда `preferred_twins` забирает их из `Fallback`).

use super::fallback::Fallback;
use super::Core;
use crate::providers::registry::{parse_ref, RefKind, ServiceId};
use crate::providers::{soundcloud, Track};
use serde_json::Value;
use std::collections::BTreeMap;
use std::time::Duration;

/// Сколько первых чужих треков выдачи проверяем.
pub const PREFERRED_MAX: usize = 5;

/// Один трек ждём не дольше: поиск в общей выдаче не должен задерживать показ.
const PREFERRED_TIMEOUT: Duration = Duration::from_secs(3);

/// Чьи треки проверять: не больше `PREFERRED_MAX`, порядок выдачи; треки самого `svc`, локальные и
/// с неразборчивым ref пропускаются.
pub fn candidates(tracks: &[Track], svc: ServiceId) -> Vec<&Track> {
  tracks
    .iter()
    .filter(|t| matches!(parse_ref(&t.ref_), Some((s, RefKind::Track)) if s.id != svc && s.id != ServiceId::Local))
    .take(PREFERRED_MAX)
    .collect()
}

/// Треки без закрепа «Играть из»: у закреплённых сервис выбран вручную, двойник им не нужен.
pub fn unpinned(tracks: Vec<Track>, is_pinned: impl Fn(&str) -> bool) -> Vec<Track> {
  tracks.into_iter().filter(|t| !is_pinned(&t.ref_)).collect()
}

/// Двойник из памяти пар (`track_alias`, подложенных в `fallback`) без сети: пара есть и её трек нашёлся
/// в кэше (`lookup`). Пара «нет», неизвестная пара и пара без трека в кэше — None.
pub fn cached_twin(fallback: &Fallback, track_ref: &str, svc: ServiceId, lookup: impl Fn(&str) -> Option<Track>) -> Option<Track> {
  let twin_ref = fallback.known(track_ref, svc)??;
  lookup(&twin_ref)
}

/// Итог проверки найденного поиском двойника: что вернуть и что записать в `track_alias`
/// (`Some(None)` — записать «нет», `None` — ничего не писать).
#[derive(Debug, PartialEq)]
pub struct Verdict {
  pub twin: Option<Track>,
  pub write: Option<Option<String>>,
}

/// Принять или отбросить кандидата поиска. `known` — пара, что уже была в памяти; `raw` — сырой JSON
/// найденного трека SoundCloud (из поиска). Отрывок Go+ (`policy: SNIP`, обрезанный поток) двойником
/// не становится и в `track_alias` не пишется — как у резерва: отрывок не играет как замена, пара
/// забывается (`Fallback::forget`), а следующий поиск проверит трек заново. Не знаем JSON трека
/// SoundCloud — как отрывок (так же в `sc_is_full`). Найденная пара не затирается «нет».
pub fn judge(known: &Option<Option<String>>, found: Option<Track>, raw: Option<&Value>) -> Verdict {
  let Some(twin) = found else {
    let write = known.is_none().then_some(None);
    return Verdict { twin: None, write };
  };
  let is_sc = matches!(parse_ref(&twin.ref_), Some((s, RefKind::Track)) if s.id == ServiceId::Sc);
  if is_sc && !raw.is_some_and(|j| !soundcloud::is_snippet(j)) {
    return Verdict { twin: None, write: None };
  }
  let write = Some(Some(twin.ref_.clone()));
  Verdict { twin: Some(twin), write }
}

impl Core {
  /// Двойники треков выдачи в сервисе `svc`: ref исходного трека → найденный трек. Известная пара
  /// «нет» пропускается; пара без трека в кэше и новые треки ищутся поиском (каждый — не дольше
  /// `PREFERRED_TIMEOUT`, не успели — этого трека в ответе нет).
  pub async fn preferred_twins(&self, tracks: &[Track], svc: ServiceId) -> BTreeMap<String, Track> {
    let epoch = self.ym_generation();
    let list = candidates(tracks, svc);
    if list.is_empty() || !self.can_search(svc).await {
      return BTreeMap::new();
    }
    let found = futures_util::future::join_all(list.iter().map(|t| async move {
      match tokio::time::timeout(PREFERRED_TIMEOUT, self.twin_track(t, svc,epoch)).await {
        Ok(found) => found,
        Err(_) => {
          log::info!("[preferred] {}: двойник в {svc:?} не успел за {PREFERRED_TIMEOUT:?}", t.ref_);
          None
        }
      }
    }))
    .await;
    list.iter().zip(found).filter_map(|(t, twin)| Some((t.ref_.clone(), twin?))).collect()
  }

  /// Двойник одного трека поиском. Пара «нет» — пропуск; ошибка поиска не запоминается (сеть — не «нет»).
  async fn twin_track(&self, track: &Track, svc: ServiceId, epoch:u64) -> Option<Track> {
    let scope = super::fallback::ym_pair(&track.ref_,svc).then_some(epoch);
    self.check_ym_generation(scope).ok()?;
    let known = self.fallback.known(&track.ref_, svc);
    if matches!(known, Some(None)) {
      return None;
    }
    let wanted = self.wanted(&track.ref_, Some(track)).await?;
    match self.search_twin_at(&wanted, svc,scope).await {
      Ok(found) => {
        let raw = found.as_ref().and_then(|t| self.sc_raw.lock().unwrap().get(&t.ref_).cloned());
        let verdict = judge(&known, found, raw.as_ref());
        let _ym = if scope.is_some() { Some(self.ym_write_fence(scope).await.ok()?) } else { None };
        if let Some(alias) = verdict.write {
          self.fallback.put(&track.ref_, svc, alias);
        }
        verdict.twin
      }
      Err(e) => {
        log::warn!("[preferred] поиск {svc:?} для {}: {e}", track.ref_);
        None
      }
    }
  }
}

#[cfg(test)]
mod tests {
  use super::*;
  use crate::store::TrackAlias;
  use serde_json::json;

  fn pair(src: &str, svc: &str, alias: Option<&str>) -> TrackAlias {
    TrackAlias { source_ref: src.into(), service: svc.into(), alias_ref: alias.map(str::to_owned), found_at: 1 }
  }

  fn full_sc() -> Value {
    let full = json!({"preset": "mp3_0_0", "format": {"protocol": "progressive", "mime_type": "audio/mpeg"}});
    json!({"policy": "ALLOW", "media": {"transcodings": [full]}})
  }

  fn track(r: &str) -> Track {
    Track {
      ref_: r.to_owned(),
      title: "t".into(),
      artist: "a".into(),
      artists: Vec::new(),
      album: None,
      duration_ms: 0,
      cover_url: None,
      url: None,
      explicit: false,
      available: true,
      plays: None,
      tags: None,
      release_year: None,
    }
  }

  fn refs(list: &[&Track]) -> Vec<String> {
    list.iter().map(|t| t.ref_.clone()).collect()
  }

  #[test]
  fn skips_own_service_and_local() {
    let tracks = [track("sc:1"), track("ym:2"), track("local:3"), track("sp:4")];
    assert_eq!(refs(&candidates(&tracks, ServiceId::Sc)), ["ym:2", "sp:4"]);
  }

  #[test]
  fn skips_non_track_and_unknown_refs() {
    let tracks = [track("ympl:likes"), track("garbage"), track("pl_1"), track("ym:2")];
    assert_eq!(refs(&candidates(&tracks, ServiceId::Sc)), ["ym:2"]);
  }

  #[test]
  fn limits_to_max_keeping_order() {
    let tracks: Vec<Track> = (0..9).map(|i| track(&format!("ym:{i}"))).collect();
    let got = refs(&candidates(&tracks, ServiceId::Sc));
    assert_eq!(got.len(), PREFERRED_MAX);
    assert_eq!(got, ["ym:0", "ym:1", "ym:2", "ym:3", "ym:4"]);
  }

  #[test]
  fn skipped_tracks_do_not_use_up_limit() {
    let mut tracks: Vec<Track> = (0..4).map(|i| track(&format!("sc:{i}"))).collect();
    tracks.extend((0..7).map(|i| track(&format!("yt:{i}"))));
    let got = refs(&candidates(&tracks, ServiceId::Sc));
    assert_eq!(got, ["yt:0", "yt:1", "yt:2", "yt:3", "yt:4"]);
  }

  #[test]
  fn empty_input_gives_no_candidates() {
    assert!(candidates(&[], ServiceId::Sc).is_empty());
  }

  #[test]
  fn pinned_tracks_are_excluded() {
    let tracks = vec![track("ym:1"), track("ym:2"), track("yt:3")];
    let got = unpinned(tracks, |r| r == "ym:2");
    assert_eq!(refs(&got.iter().collect::<Vec<_>>()), ["ym:1", "yt:3"]);
    assert!(unpinned(Vec::new(), |_| true).is_empty());
  }

  #[test]
  fn pair_from_memory_is_taken_without_network() {
    let f = Fallback::default();
    f.remember(&[pair("sp:1", "sc", Some("sc:10"))]);
    let got = cached_twin(&f, "sp:1", ServiceId::Sc, |r| Some(track(r)));
    assert_eq!(got.map(|t| t.ref_), Some("sc:10".to_owned()));
    // трека пары нет в кэше — None (дальше его найдёт поиск)
    assert!(cached_twin(&f, "sp:1", ServiceId::Sc, |_| None).is_none());
    // пары нет вообще
    assert!(cached_twin(&f, "ym:9", ServiceId::Sc, |r| Some(track(r))).is_none());
  }

  #[test]
  fn known_no_pair_gives_no_twin() {
    let f = Fallback::default();
    f.remember(&[pair("sp:1", "sc", None)]);
    assert_eq!(f.known("sp:1", ServiceId::Sc), Some(None));
    assert!(cached_twin(&f, "sp:1", ServiceId::Sc, |r| Some(track(r))).is_none());
  }

  #[test]
  fn found_twin_is_accepted_and_saved() {
    let v = judge(&None, Some(track("sc:10")), Some(&full_sc()));
    assert_eq!(v.twin.map(|t| t.ref_), Some("sc:10".to_owned()));
    assert_eq!(v.write, Some(Some("sc:10".to_owned())));
    // трек другого сервиса: JSON не нужен
    let v = judge(&None, Some(track("ym:5")), None);
    assert_eq!(v.write, Some(Some("ym:5".to_owned())));
  }

  #[test]
  fn nothing_found_writes_no_only_when_pair_unknown() {
    assert_eq!(judge(&None, None, None), Verdict { twin: None, write: Some(None) });
    // известная пара не затирается «нет»
    let known = Some(Some("sc:10".to_owned()));
    assert_eq!(judge(&known, None, None), Verdict { twin: None, write: None });
    assert_eq!(judge(&Some(None), None, None), Verdict { twin: None, write: None });
  }

  #[test]
  fn found_pair_replaces_known_no() {
    let v = judge(&Some(None), Some(track("sc:10")), Some(&full_sc()));
    assert_eq!(v.write, Some(Some("sc:10".to_owned())));
  }

  #[test]
  fn soundcloud_snippet_is_not_a_twin() {
    let snip = json!({"policy": "SNIP", "media": {"transcodings": []}});
    let v = judge(&None, Some(track("sc:10")), Some(&snip));
    assert_eq!(v, Verdict { twin: None, write: None });
    // известная пара тоже остаётся как есть
    let v = judge(&Some(None), Some(track("sc:10")), Some(&snip));
    assert_eq!(v, Verdict { twin: None, write: None });
    // JSON трека SoundCloud неизвестен — не рискуем отрывком
    assert_eq!(judge(&None, Some(track("sc:10")), None), Verdict { twin: None, write: None });
  }
}
