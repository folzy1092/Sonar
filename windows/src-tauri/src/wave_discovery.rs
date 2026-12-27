use crate::wave::repeats::{Keys, Repeats};
use std::collections::{HashMap, HashSet};

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Discovery {
  Low,
  Medium,
  High,
}

impl Discovery {
  pub fn from_setting(raw: Option<&str>) -> Self {
    match raw {
      Some("low") => Self::Low,
      Some("high") => Self::High,
      _ => Self::Medium,
    }
  }

  pub fn short(self, count: usize, unknown: usize) -> bool {
    unknown < self.target(count)
  }

  fn target(self, count: usize) -> usize {
    let tenths = match self {
      Self::Low => 1,
      Self::Medium => 4,
      Self::High => 7,
    };
    (count / 10) * tenths + ((count % 10) * tenths + 5) / 10
  }
}

pub struct Choice<'a> {
  pub reference: &'a str,
  pub artist: &'a str,
  /// Ключи повторов исполнителей (`wave_repeats.rs`).
  pub keys: &'a Keys,
  pub seed: Option<&'a str>,
  pub known: bool,
  pub fresh: bool,
  pub forgotten: bool,
  pub evidence: u8,
}

/// Кандидаты уже прошли запреты и отсортированы от лучшего к худшему.
/// Доля задаёт цель, а не предел: при нехватке добираем из второй группы.
/// Повторы исполнителей (`repeats`) — сразу после стиля: сначала кандидат без повтора, потом с ослабленным
/// интервалом, потом с ослабленным лимитом окна (наименее повторяющийся). Прежние лимиты по главному артисту — как были.
#[allow(clippy::too_many_arguments)]
pub fn order(
  ranked: &[Choice<'_>],
  discovery: Discovery,
  n: usize,
  served: &HashMap<String, usize>,
  tail: &HashSet<&str>,
  artist_cap: usize,
  session_cap: usize,
  seed_cap: usize,
  repeats: &Repeats,
) -> Vec<usize> {
  let n = n.min(ranked.len());
  let mut out: Vec<usize> = Vec::with_capacity(n);
  let mut artists: HashMap<&str, usize> = HashMap::new();
  let mut seeds: HashMap<&str, usize> = HashMap::new();
  let mut used = HashSet::new();
  let mut unknown = 0;
  let mut forgotten = 0;
  while out.len() < n {
    let want_unknown = discovery.target(out.len() + 1) > unknown;
    let want_forgotten = [2, 5, 8].iter().filter(|&&slot| slot <= out.len()).count() > forgotten;
    let last = out.last().map(|&i| ranked[i].artist);
    let chosen: Vec<&Keys> = out.iter().map(|&i| ranked[i].keys).collect();
    let next = ranked.iter().enumerate()
      .filter(|(_, track)| {
        let count = artists.get(track.artist).copied().unwrap_or(0);
        !used.contains(track.reference)
          && !(out.is_empty() && tail.contains(track.artist))
          && last != Some(track.artist)
          && count < artist_cap
          && count + served.get(track.artist).copied().unwrap_or(0) < session_cap
      })
      .min_by_key(|(_, track)| {
        let capped = track.seed.is_some_and(|s| seeds.get(s).copied().unwrap_or(0) >= seed_cap);
        (track.evidence, repeats.cost(&chosen, track.keys), !track.fresh, track.known == want_unknown, capped, track.forgotten != want_forgotten)
      });
    let Some((index, track)) = next else { break };
    used.insert(track.reference);
    *artists.entry(track.artist).or_default() += 1;
    if let Some(seed) = track.seed { *seeds.entry(seed).or_default() += 1; }
    unknown += usize::from(!track.known);
    forgotten += usize::from(track.forgotten);
    out.push(index);
  }
  out
}

#[cfg(test)]
mod tests {
  use super::{order, Choice, Discovery};
  use crate::wave::repeats::{Keys, Repeats};
  use std::collections::{HashMap, HashSet};

  static NONE: Keys = Keys { strong: Vec::new(), weak: Vec::new() };

  #[test]
  fn hundred_portions_per_setting_and_shortage() {
    let refs: Vec<_> = (0..80).map(|i| format!("artist{i}")).collect();
    for (mode, expected) in [(Discovery::Low, 100), (Discovery::Medium, 400), (Discovery::High, 700)] {
      let mut total = 0;
      for offset in 0..100 {
        let mut ranked: Vec<_> = refs.iter().enumerate().map(|(i, r)| Choice {
          reference: r, artist: r, keys: &NONE, seed: None, known: i < 40, fresh: false, forgotten: false, evidence: 0,
        }).collect();
        ranked.rotate_left(offset % refs.len());
        let out = order(&ranked, mode, 10, &HashMap::new(), &HashSet::new(), 2, 4, 4, &Repeats::default());
        let unknown = out.iter().filter(|&&i| !ranked[i].known).count();
        assert_eq!(out.len(), 10);
        assert!(!mode.short(out.len(), unknown));
        total += unknown;
      }
      assert_eq!(total, expected);
      assert!(mode.short(10, 0));
      assert!(!mode.short(0, 0));
    }
  }

  #[test]
  fn discovery_common_fixture() {
    let fixture = include_str!("../../../docs/fixtures/wave-discovery.tsv");
    for line in fixture.lines().filter(|line| !line.is_empty() && !line.starts_with('#')) {
      let fields: Vec<_> = line.split_whitespace().collect();
      let values: Vec<usize> = fields[1..].iter().map(|s| s.parse().unwrap()).collect();
      let (count, familiar, unfamiliar, size, new) = (values[0], values[1], values[2], values[3], values[4]);
      let refs: Vec<_> = (0..familiar + unfamiliar).map(|i| i.to_string()).collect();
      let ranked: Vec<_> = refs.iter().enumerate().map(|(i, r)| Choice {
        reference: r, artist: r, keys: &NONE, seed: None, known: i < familiar, fresh: false, forgotten: (1..=3).contains(&i), evidence: 0,
      }).collect();
      let out = order(&ranked, Discovery::from_setting(Some(fields[0])), count, &HashMap::new(), &HashSet::new(), 2, 4, 4, &Repeats::default());
      assert_eq!(out.len(), size, "{line}");
      assert_eq!(out.iter().filter(|&&i| i >= familiar).count(), new, "{line}");
      assert_eq!(out.iter().collect::<HashSet<_>>().len(), out.len(), "{line}");
      if let Some(first) = out.first() {
        assert!(!ranked[*first].forgotten || ranked.iter().all(|c| c.forgotten || c.known != ranked[*first].known));
      }
    }
  }

  #[test]
  fn discovery_constraints_and_fresh_tier() {
    let ranked = [
      Choice { reference: "a", artist: "A", keys: &NONE, seed: None, known: false, fresh: true, forgotten: false, evidence: 0 },
      Choice { reference: "a", artist: "A", keys: &NONE, seed: None, known: false, fresh: true, forgotten: false, evidence: 0 },
      Choice { reference: "b", artist: "B", keys: &NONE, seed: None, known: true, fresh: true, forgotten: false, evidence: 0 },
      Choice { reference: "c", artist: "A", keys: &NONE, seed: None, known: false, fresh: true, forgotten: false, evidence: 0 },
      Choice { reference: "d", artist: "D", keys: &NONE, seed: None, known: false, fresh: false, forgotten: false, evidence: 0 },
      Choice { reference: "e", artist: "E", keys: &NONE, seed: None, known: false, fresh: true, forgotten: false, evidence: 0 },
      Choice { reference: "f", artist: "F", keys: &NONE, seed: None, known: false, fresh: false, forgotten: false, evidence: 0 },
    ];
    let out = order(&ranked, Discovery::High, 10, &HashMap::from([("E".into(), 4)]), &HashSet::from(["A"]), 2, 4, 4, &Repeats::default());
    assert_eq!(out, vec![2, 0, 4, 3, 6]);
  }
}
