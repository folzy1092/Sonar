use super::*;
use std::collections::BTreeSet;

const FIXTURE: &str = include_str!("../../../docs/fixtures/wave-repeats.tsv");

fn rows(kind: &str) -> Vec<Vec<&'static str>> {
  FIXTURE.lines().filter(|l| !l.starts_with('#') && l.starts_with(kind)).map(|l| l.split('\t').collect()).collect()
}

fn dash(s: &str) -> &str {
  if s == "-" { "" } else { s }
}

/// «a|~b» → ключи; «-» — пусто.
pub(crate) fn group(s: &str) -> Keys {
  let mut k = Keys::default();
  for p in dash(s).split('|').filter(|p| !p.is_empty()) {
    match p.strip_prefix('~') {
      Some(w) => k.weak.push(w.to_string()),
      None => k.strong.push(p.to_string()),
    }
  }
  k
}

fn groups(s: &str) -> Vec<Keys> {
  if s == "-" { Vec::new() } else { s.split(';').map(group).collect() }
}

fn names(list: &str) -> Vec<ArtistRef> {
  dash(list).split('|').filter(|n| !n.is_empty()).map(|n| ArtistRef { ref_: format!("a:{n}"), name: n.into(), avatar_url: None }).collect()
}

#[test]
fn fixture_keys() {
  let rows = rows("keys");
  assert!(rows.len() >= 20);
  for r in rows {
    let got: BTreeSet<String> = keys(r[1], r[2], &names(r[3]), r[4]).flat().into_iter().collect();
    let want: BTreeSet<String> = dash(r[5]).split('|').filter(|p| !p.is_empty()).map(str::to_string).collect();
    assert_eq!(got, want, "{}", r.join(" / "));
  }
}

#[test]
fn fixture_order() {
  let rows = rows("order");
  assert!(rows.len() >= 6);
  for r in rows {
    let exempt: HashSet<String> = dash(r[3]).split('|').filter(|p| !p.is_empty()).map(str::to_string).collect();
    let rules = Repeats::new(groups(r[2]), exempt);
    let cands = groups(r[4]);
    let out = rules.arrange(&cands, r[5].parse().unwrap());
    let want: Vec<usize> = r[6].split(',').map(|x| x.parse().unwrap()).collect();
    assert_eq!(out, want, "{}", r[1]);
    let picked: Vec<&Keys> = out.iter().map(|&i| &cands[i]).collect();
    let rest: Vec<&Keys> = (0..cands.len()).filter(|i| !out.contains(i)).map(|i| &cands[i]).collect();
    let s = rules.audit(&picked, &rest);
    assert_eq!((s.relaxed_gap, s.relaxed_cap), (r[7].parse().unwrap(), r[8].parse().unwrap()), "{}", r[1]);
    // ослабление — только от нехватки: в чистом порядке других правил нет
    assert_eq!(s.blocked, 0, "{}", r[1]);
  }
}

#[test]
fn off_is_free_and_history_keeps_window_tail() {
  let x = group("x");
  assert_eq!(Repeats::off().cost(&[&x, &x], &x), Cost::default());
  // из длинной истории в окне — только последние 9: x десять треков назад уже не мешает
  let mut h = vec![group("x")];
  h.extend((0..9).map(|i| group(&format!("o{i}"))));
  assert_eq!(Repeats::new(h, HashSet::new()).cost(&[], &x).level, 0);
}

#[test]
fn levels_gap_then_cap() {
  let r = Repeats::new(groups("x;a;b"), HashSet::new());
  // x три трека назад: между ними два других — нарушен только интервал
  assert_eq!(r.cost(&[], &group("x")), Cost { level: 1, penalty: 1 });
  let r = Repeats::new(groups("x;a;b;c;x;d;e;f;g"), HashSet::new());
  assert_eq!(r.cost(&[], &group("x")).level, 2, "третье появление в окне");
  // часть составного имени без подтверждения в окне — не повтор («не склеивать неизвестных»)
  let r = Repeats::new(groups("kill me, obladaet|~kill me|~obladaet"), HashSet::new());
  assert_eq!(r.cost(&[], &group("obladaet, other|~obladaet|~other")).level, 0);
  assert_eq!(r.cost(&[], &group("obladaet")).level, 1, "точный OBLADAET подтверждает часть имени");
}

#[test]
fn violations_and_metrics() {
  let seq = groups("x;a;x;b;c;d;x");
  let none = HashSet::new();
  assert_eq!(violations(&seq, &none, 0), 2, "x через один и третий x в окне");
  let (max, uniq, gap) = metrics(&seq, &none);
  assert_eq!((max, uniq, gap), (3, 5, Some(1)));
  assert_eq!(violations(&seq, &HashSet::from(["x".to_string()]), 0), 0, "артист волны вне правила");
}
