//! Яндекс Музыка за общим видом сервиса. Один запрос — один снимок подключения.

use super::provider::Provider;
use super::{Core, PlaylistPage};
use crate::providers::registry::ServiceId;
use crate::providers::{yandex, Album, AlbumPage, ArtistPage, ArtistTrack, SearchResults, ServicePlaylist, Source, Track};
use anyhow::{anyhow, Result};

const MAX: usize = 1000;
const MAX_LIKES: usize = 2000;

pub struct YmProvider<'a> {
  pub(super) core: &'a Core,
}

impl YmProvider<'_> {
  pub(super) async fn similar_artists(&self, id: &str) -> Result<Vec<crate::providers::Artist>> {
    self.core.with_ym(|s| async move { yandex::Yandex { http: &self.core.http(), creds: &s.creds }.similar_artists(id).await }).await
  }
}

impl Provider for YmProvider<'_> {
  fn id(&self) -> ServiceId { ServiceId::Ym }

  async fn search(&self, q: &str, limit: u32) -> Result<Vec<Track>> {
    self.core.with_ym(|s| async move { yandex::Yandex { http: &self.core.http(), creds: &s.creds }.search(q, limit).await }).await
  }

  async fn search_more(&self, q: &str, limit: u32) -> Result<SearchResults> {
    self.core.with_ym(|s| async move {
      let (artists, albums, playlists) = yandex::Yandex { http: &self.core.http(), creds: &s.creds }.search_more(q, limit).await?;
      Ok(SearchResults { tracks: vec![], artists, albums, playlists })
    }).await
  }

  async fn artist_page(&self, id: &str) -> Result<ArtistPage> {
    self.core.with_ym(|s| async move {
      let (artist, top, albums) = yandex::Yandex { http: &self.core.http(), creds: &s.creds }.artist(id).await?;
      Ok(ArtistPage { artist, top, albums })
    }).await
  }

  async fn artist_tracks(&self, id: &str) -> Result<Vec<ArtistTrack>> {
    self.core.with_ym(|s| async move {
      let list = yandex::Yandex { http: &self.core.http(), creds: &s.creds }.artist_tracks(id, MAX).await?;
      Ok(list.into_iter().map(|(track, released)| ArtistTrack { track, likes: None, released }).collect())
    }).await
  }

  async fn artist_top(&self, id: &str, limit: u32) -> Result<Vec<Track>> {
    self.core.with_ym(|s| async move {
      let (_, mut top, _) = yandex::Yandex { http: &self.core.http(), creds: &s.creds }.artist(id).await?;
      top.truncate(limit as usize);
      Ok(top)
    }).await
  }

  async fn artist_albums(&self, id: &str) -> Result<Vec<Album>> {
    self.core.with_ym(|s| async move { Ok(yandex::Yandex { http: &self.core.http(), creds: &s.creds }.artist(id).await?.2) }).await
  }

  async fn album_page(&self, id: &str) -> Result<AlbumPage> {
    self.core.with_ym(|s| async move {
      let (album, tracks) = yandex::Yandex { http: &self.core.http(), creds: &s.creds }.album(id).await?;
      Ok(AlbumPage { album, tracks })
    }).await
  }

  async fn similar(&self, id: &str, limit: u32) -> Result<Vec<Track>> {
    self.core.with_ym(|s| async move {
      let mut t = yandex::Yandex { http: &self.core.http(), creds: &s.creds }.similar(id).await?;
      t.truncate(limit as usize);
      Ok(t)
    }).await
  }

  /// `fresh` Яндексу не нужен: сырого JSON он не кэширует, ссылку каждый раз берёт заново.
  async fn stream(&self, id: &str, _fresh: bool) -> Result<Source> {
    self.core.with_ym(|s| async move { yandex::Yandex { http: &self.core.http(), creds: &s.creds }.stream(id).await }).await
  }

  async fn playlists(&self) -> Result<Vec<ServicePlaylist>> {
    let core = self.core;
    if core.ym.read().await.is_none() { return Ok(vec![]); }
    core.with_ym(|s| async move {
      let uid = core.ym_uid(&s).await?;
      let mut out = vec![ServicePlaylist {
        ref_: "ympl:likes".into(), title: "Мне нравится".into(),
        owner: s.account.name.clone().unwrap_or_default(), cover_url: None, track_count: 0,
      }];
      let lists = yandex::Yandex { http: &core.http(), creds: &s.creds }.user_playlists(&uid).await?;
      // «Мне нравится» в Яндексе — kind 3, он уже есть первой строкой.
      out.extend(lists.into_iter().filter(|p| !p.ref_.ends_with(":3")));
      Ok(out)
    }).await
  }

  async fn playlist(&self, id: &str) -> Result<PlaylistPage> {
    let core = self.core;
    // Keep malformed-ref validation independent of login state, before taking
    // the credential snapshot. Both valid branches still use the same fence.
    let pair = if id == "likes" { None } else {
      Some(id.split_once(':').ok_or_else(|| anyhow!("плохой ref ympl:{id}"))?)
    };
    core.with_ym(|s| async move {
      if let Some((uid, kind)) = pair {
        let (playlist, tracks) = yandex::Yandex { http: &core.http(), creds: &s.creds }.playlist(uid, kind).await?;
        return Ok(PlaylistPage { playlist, tracks });
      }
      let uid = core.ym_uid(&s).await?;
      let tracks = yandex::Yandex { http: &core.http(), creds: &s.creds }.likes(&uid, MAX_LIKES).await?;
      let playlist = ServicePlaylist {
        ref_: "ympl:likes".into(), title: "Мне нравится".into(), owner: s.account.name.clone().unwrap_or_default(),
        cover_url: tracks.first().and_then(|t| t.cover_url.clone()), track_count: tracks.len() as u32,
      };
      Ok(PlaylistPage { playlist, tracks })
    }).await
  }
}
