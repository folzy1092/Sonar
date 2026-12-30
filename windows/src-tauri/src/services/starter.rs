use super::*;

const FIRST_LIKES: usize = 20;

impl Core {
  /// Only sample the first available page. The full playlist endpoint would page through the library.
  pub(crate) async fn starter_likes(&self, source: &str) -> Result<Vec<Track>> {
    match source {
      "sc" => {
        let Some((_, uid)) = self.sc_uid().await? else { return Ok(vec![]) };
        let http = &self.http();
        let uid = uid.as_str();
        let raw = self.with_sc_personal(uid, |creds| async move {
          soundcloud::SoundCloud { http, creds: &creds }.user_likes_first(uid, FIRST_LIKES).await
        }).await?;
        // Never attach a publisher's free-text credit to the uploader's artist ID.
        Ok(raw.iter().filter(|j| resolved_sc_credit(j)).filter_map(soundcloud::track_from_json).collect())
      }
      "ym" => {
        if self.ym.read().await.is_none() { return Ok(vec![]); }
        self.with_ym(|s| async move {
          let uid = self.ym_uid(&s).await?;
          yandex::Yandex { http: &self.http(), creds: &s.creds }.likes(&uid, FIRST_LIKES).await
        }).await
      }
      "sp" => self.starter_sp_likes(FIRST_LIKES).await,
      "yt" => {
        let Some(creds) = self.yt.read().await.as_ref().map(|s| s.creds.clone()) else { return Ok(vec![]) };
        let (_, tracks) = youtube::YouTube { http: &self.http(), creds: Some(&creds) }.playlist_first("likes", FIRST_LIKES).await?;
        Ok(tracks)
      }
      _ => bail!("Неизвестный сервис"),
    }
  }
}

fn resolved_sc_credit(track: &Value) -> bool {
  let uploader = track["user"]["username"].as_str().unwrap_or("").trim().to_lowercase();
  let credit = track["publisher_metadata"]["artist"].as_str().unwrap_or("").trim().to_lowercase();
  !uploader.is_empty() && (credit.is_empty() || credit == uploader)
}

#[cfg(test)]
mod tests {
  use super::*;
  use serde_json::json;

  #[test]
  fn rejects_different_soundcloud_uploader_and_artist() {
    assert!(!resolved_sc_credit(&json!({"user":{"username":"Label"},"publisher_metadata":{"artist":"Musician"}})));
    assert!(resolved_sc_credit(&json!({"user":{"username":"Label"},"publisher_metadata":{"artist":" label "}})));
  }
}
