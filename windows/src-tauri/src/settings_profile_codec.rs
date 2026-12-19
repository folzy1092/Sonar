// Только публичные поля, известные этой платформе. Повтор, пустое/чужое поле отклоняет профиль целиком.
pub fn parse(raw: &str) -> Option<Vec<(&'static str, &str)>> {
  if raw.len() > 2048 { return None }
  let body = raw.strip_prefix("v1.windows.")?;
  let mut fields = Vec::new();
  for part in body.split('~') {
    let (key, value) = part.split_once('=')?;
    let (name, choices): (_, &[&str]) = match key {
      "mode" => ("wave.mode", &["own","fun","calm","sad","hard","night","sleep","popular","focus","fresh"]),
      "discovery" => ("wave.discovery", &["low","medium","high"]),
      "language" => ("wave.track_language", &["any","en","ru"]),
      "genre" => ("wave.genre", &["any","rap"]),
      "lyricsSize" => ("lyrics.size", &["S","M","L","XL"]),
      "lyricsMode" => ("lyrics.mode", &["words","lines"]),
      "lyricsStyle" => ("lyrics.style", &["normal","scale","blur","cinema","shift"]),
      "animations" => ("appearance.animations", &["on","off"]),
      _ => return None,
    };
    if !choices.contains(&value) || fields.iter().any(|(k,_)| *k == name) { return None }
    fields.push((name,value));
  }
  Some(fields)
}
#[cfg(test)] mod tests {
  use super::*;
  #[test] fn only_fields_of_this_platform() {
    assert_eq!(parse("v1.windows.mode=fun~animations=off"), Some(vec![("wave.mode","fun"),("appearance.animations","off")]));
    for r in ["v2.windows.mode=fun","v1.ios.mode=fun","v1.windows.","v1.windows.mode=own~~", "v1.windows.mode=own~mode=focus","v1.windows.mode=weird","v1.windows.auth=on","v1.windows.lyricsSize=L\n"]{assert!(parse(r).is_none());}
  }
}
