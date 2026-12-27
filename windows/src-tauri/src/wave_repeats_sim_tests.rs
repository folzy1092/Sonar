//! Повторы исполнителей в настоящем отборе волны (`pick_with_stats`): воспроизведение жалобы «один артист в 7 из 10»,
//! 30+ выдач со всеми окнами по 10, стык пачек, источники, любимые, «Чаще», узкий пул, повторный старт и
//! симуляция «до / после» на одинаковых входах (`cargo test wave_repeats_sim -- --nocapture` печатает таблицу).
use super::repeats::{metrics, track_keys, violations, Keys, Repeats, Stats, WINDOW};
use super::*;
use crate::wave_discovery::Discovery;

fn tr(r: &str, artist: &str, artists: &[&str], title: &str) -> Track {
  Track {
    ref_: r.into(),
    title: title.into(),
    artist: artist.into(),
    artists: artists.iter().map(|n| ArtistRef { ref_: format!("a:{n}"), name: (*n).into(), avatar_url: None }).collect(),
    album: None,
    duration_ms: 180_000,
    cover_url: None,
    url: None,
    explicit: false,
    available: true,
    plays: None,
    tags: None,
    release_year: None,
  }
}

/// Семь появлений OBLADAET у разных основных исполнителей и загрузчиков — все формы из жалобы.
fn x_forms(tag: &str) -> Vec<Track> {
  vec![
    tr(&format!("ym:{tag}1"), "OBLADAET", &["OBLADAET"], "Трек 1"),
    tr(&format!("ym:{tag}2"), "Другой", &["Другой", "OBLADAET"], "Трек 2"),
    tr(&format!("sc:{tag}3"), "Русская Рэп-Сцена", &[], "OBLADAET - Трек 3"),
    tr(&format!("sc:{tag}4"), "KILL ME, OBLADAET", &[], "Трек 4"),
    tr(&format!("sc:{tag}5"), "Другой2 feat. OBLADAET", &[], "Трек 5"),
    tr(&format!("ym:{tag}6"), "Y", &["Y"], "Трек 6 (feat. OBLADAET)"),
    tr(&format!("yt:{tag}7"), "Rap Channel", &[], "OBLADAET - Трек 7"),
  ]
}

fn others(prefix: &str, n: usize) -> Vec<Track> {
  (0..n).map(|i| tr(&format!("ym:{prefix}{i}"), &format!("{prefix} artist {i}"), &[], &format!("Song {i}"))).collect()
}

/// Первые `top` треков — с четырьмя голосами (выше в рейтинге), остальные — с одним. Сид у каждого свой, чтобы
/// лимит «4 от одного сида» не вмешивался.
fn origin_for(tracks: &[Track], top: usize) -> Origin {
  let mut o = Origin::default();
  for (i, t) in tracks.iter().enumerate() {
    for _ in 0..if i < top { 4 } else { 1 } {
      o.add(&format!("s{i}"), std::slice::from_ref(t), false);
    }
  }
  o
}

fn is_x(t: &Track) -> bool {
  let k = track_keys(t);
  k.strong.iter().chain(&k.weak).any(|k| k == "obladaet")
}

struct Run {
  seq: Vec<Track>,
  stats: Stats,
}

/// `portions` порций подряд, как `wave_portion` с интерфейсом: выданные — в `exclude` и в историю (группами по
/// трекам через стык пачек), главные артисты — в лимит сессии и хвост.
#[allow(clippy::too_many_arguments)]
fn simulate(pool: &[Track], origin: &Origin, taste: &Taste, filter: &Filter, portions: usize, on: bool, seed: Option<&Track>, rng: u64) -> Run {
  let mut rng = Rng::new(rng);
  let mut seq: Vec<Track> = Vec::new();
  let mut stats = Stats::default();
  let exempt: HashSet<String> = seed.map(|s| { let k = track_keys(s); k.strong.into_iter().chain(k.weak).collect() }).unwrap_or_default();
  for _ in 0..portions {
    let mut session = Session { recent_artists: seq.iter().map(artist_key).collect(), ..Default::default() };
    for a in &session.recent_artists {
      *session.served.entry(a.clone()).or_insert(0) += 1;
    }
    session.repeats = if on { Repeats::new(seq.iter().map(track_keys).collect(), exempt.clone()) } else { Repeats::off() };
    let mut f = filter.clone();
    f.exclude.extend(seq.iter().map(|t| t.ref_.clone()));
    let (out, s) = pick_with_stats(pool.to_vec(), taste, origin, &session, &f, None, "own", PORTION, false, &mut rng);
    if out.is_empty() {
      break;
    }
    stats.relaxed_gap += s.relaxed_gap;
    stats.relaxed_cap += s.relaxed_cap;
    stats.short += s.short;
    stats.blocked += s.blocked;
    seq.extend(out.into_iter().map(|p| p.track));
  }
  Run { seq, stats }
}

fn keys_of(seq: &[Track]) -> Vec<Keys> {
  seq.iter().map(track_keys).collect()
}

fn x_per_window(seq: &[Track]) -> usize {
  (0..seq.len()).map(|s| seq[s..(s + WINDOW).min(seq.len())].iter().filter(|t| is_x(t)).count()).max().unwrap_or(0)
}

fn filters() -> [(&'static str, Filter); 2] {
  [("по рейтингу", Filter::default()), ("«Новое» средне", Filter { discovery: Some(Discovery::Medium), ..Default::default() })]
}

#[test]
fn seven_of_ten_reproduced_before_and_two_after() {
  // очередь из 10: семь OBLADAET выше всех в рейтинге + три других; запас — 20 альтернатив ниже
  let mut pool = x_forms("x");
  pool.extend(others("a", 3));
  pool.extend(others("alt", 20));
  let origin = origin_for(&pool, 10);
  for (name, filter) in filters() {
    let before = simulate(&pool, &origin, &Taste::default(), &filter, 1, false, None, 3);
    assert_eq!(before.seq.len(), 10, "{name}");
    assert!(before.seq.iter().filter(|t| is_x(t)).count() >= 7, "{name}: до правки один артист в 7 из 10");
    let after = simulate(&pool, &origin, &Taste::default(), &filter, 1, true, None, 3);
    assert_eq!(after.seq.len(), 10, "{name}");
    assert!(x_per_window(&after.seq) <= 2, "{name}: после — не больше двух на окно");
    assert_eq!(after.stats, Stats::default(), "{name}: альтернатив хватает — без ослаблений");
  }
}

/// Пул «разные источники»: формы OBLADAET (основной, соавтор, фит в названии и в имени, перезаливы SC и YouTube,
/// составное имя), второй частый артист Y основным, ложные совпадения (ремикс в скобках, упоминание в названии) и
/// много других.
fn big_pool() -> (Vec<Track>, Origin) {
  let mut top = Vec::new();
  for tag in ["p", "q", "r"] {
    top.extend(x_forms(tag));
  }
  top.extend((0..6).map(|i| tr(&format!("ym:y{i}"), "Y", &["Y"], &format!("Y song {i}"))));
  top.push(tr("ym:fp1", "Z1", &["Z1"], "Love Is Here (OBLADAET Remix)"));
  top.push(tr("sc:fp2", "Z2", &[], "Track about OBLADAET"));
  let n = top.len();
  let mut pool = top;
  pool.extend(others("o", 60));
  let origin = origin_for(&pool, n);
  (pool, origin)
}

#[test]
fn forty_tracks_every_window_of_ten() {
  let (pool, origin) = big_pool();
  for (name, filter) in filters() {
    for seed in 1..=5 {
      let run = simulate(&pool, &origin, &Taste::default(), &filter, 4, true, None, seed);
      assert_eq!(run.seq.len(), 40, "{name}");
      let keys = keys_of(&run.seq);
      assert_eq!(violations(&keys, &HashSet::new(), 0), 0, "{name}/{seed}: все окна по 10, все стыки пачек");
      let (max, _, gap) = metrics(&keys, &HashSet::new());
      assert!(max <= 2 && gap.is_none_or(|g| g >= 3), "{name}/{seed}: {max} {gap:?}");
      assert_eq!(run.stats, Stats::default());
      // ложные совпадения не считаются OBLADAET: ремикс и упоминание в названии
      assert!(!is_x(&pool.iter().find(|t| t.ref_ == "ym:fp1").unwrap().clone()));
      assert!(!is_x(&pool.iter().find(|t| t.ref_ == "sc:fp2").unwrap().clone()));
      // повтор ref невозможен
      let refs: HashSet<_> = run.seq.iter().map(|t| &t.ref_).collect();
      assert_eq!(refs.len(), run.seq.len());
    }
  }
}

#[test]
fn long_queue_respects_guest_spacing_at_every_discovery_level() {
  let mut pool: Vec<_> = (0..10).flat_map(|i| x_forms(&format!("group{i}_"))).collect();
  pool.extend(others("alt", 160));
  let origin = origin_for(&pool, 70);
  let mut taste = Taste::default();
  taste.liked_artists.extend(pool.iter().step_by(2).map(artist_key));
  for level in [Discovery::Low, Discovery::Medium, Discovery::High] {
    let filter = Filter { discovery: Some(level), ..Default::default() };
    let run = simulate(&pool, &origin, &taste, &filter, 10, true, None, 42);
    assert_eq!(run.seq.len(), 100);
    assert_eq!(run.seq.iter().map(|t| &t.ref_).collect::<HashSet<_>>().len(), 100);
    assert!(run.seq.iter().filter(|t| is_x(t)).count() > 2);
    assert!(x_per_window(&run.seq) <= 2);
    assert_eq!(violations(&keys_of(&run.seq), &HashSet::new(), 0), 0);
  }
}

#[test]
fn liked_and_more_stay_inside_limits() {
  let (pool, origin) = big_pool();
  // «Чаще» OBLADAET и его треки — «забытые любимые» (места 2, 5, 8): оценка выше, но лимит тот же
  let mut taste = Taste::default();
  taste.artist_pref.insert("obladaet".into(), 1.0);
  let forgotten: HashSet<String> = pool.iter().filter(|t| is_x(t)).map(|t| t.ref_.clone()).collect();
  for (name, mut filter) in filters() {
    filter.forgotten = forgotten.clone();
    let run = simulate(&pool, &origin, &taste, &filter, 4, true, None, 9);
    assert_eq!(run.seq.len(), 40, "{name}");
    assert!(x_per_window(&run.seq) <= 2, "{name}");
    assert_eq!(violations(&keys_of(&run.seq), &HashSet::new(), 0), 0, "{name}");
    // и «Чаще» работает: OBLADAET звучит на пределе — два раза в первых десяти
    assert_eq!(run.seq[..10].iter().filter(|t| is_x(t)).count(), 2, "{name}");
  }
}

#[test]
fn narrow_pool_relaxes_gap_then_cap_and_keeps_length() {
  // 8 OBLADAET и 4 других — правило выполнить нельзя: порция та же по длине, ослабления посчитаны как нехватка
  let mut pool = x_forms("n");
  pool.push(tr("ym:n8", "OBLADAET", &["OBLADAET"], "Трек 8"));
  pool.extend(others("w", 4));
  let origin = origin_for(&pool, 8);
  for (name, filter) in filters() {
    let before = simulate(&pool, &origin, &Taste::default(), &filter, 2, false, None, 4);
    let after = simulate(&pool, &origin, &Taste::default(), &filter, 2, true, None, 4);
    assert_eq!(after.seq.len(), before.seq.len(), "{name}: длина выдачи не падает");
    assert!(after.stats.relaxed_gap + after.stats.relaxed_cap > 0, "{name}");
    assert_eq!(after.stats.blocked, 0, "{name}: только нехватка альтернатив");
    // наименее повторяющиеся: другие артисты не теряются, а OBLADAET не идёт подряд, пока есть кто-то ещё
    assert!(after.seq[..5].windows(2).all(|w| !(is_x(&w[0]) && is_x(&w[1]))), "{name}");
  }
}

#[test]
fn restart_starts_clean_and_seed_wave_keeps_its_artist() {
  let (pool, origin) = big_pool();
  let filter = Filter::default();
  let first = simulate(&pool, &origin, &Taste::default(), &filter, 1, true, None, 2);
  // повторный старт — новая сессия: прошлая история не тянется, OBLADAET снова может открыть порцию
  let again = simulate(&pool, &origin, &Taste::default(), &filter, 1, true, None, 2);
  assert_eq!(first.seq.iter().map(|t| &t.ref_).collect::<Vec<_>>(), again.seq.iter().map(|t| &t.ref_).collect::<Vec<_>>());
  // волна по треку OBLADAET: его исполнитель — смысл волны, правило к нему не применяется (как раньше)
  let seed = tr("ym:seed", "OBLADAET", &["OBLADAET"], "Сид");
  let wave = simulate(&pool, &origin, &Taste::default(), &filter, 1, true, Some(&seed), 2);
  assert!(x_per_window(&wave.seq) > 2, "артист волны звучит чаще двух раз");
  // к остальным правило применяется: Y и прочие — в пределах окна
  assert_eq!(violations(&keys_of(&wave.seq), &HashSet::from(["obladaet".to_string()]), 0), 0);
}

#[test]
fn wave_repeats_sim_table() {
  let (pool, origin) = big_pool();
  let mut narrow = x_forms("n");
  narrow.push(tr("ym:n8", "OBLADAET", &["OBLADAET"], "Трек 8"));
  narrow.extend(others("w", 4));
  let narrow_origin = origin_for(&narrow, 8);
  println!("| пул | ветка | правило | выдано | макс. на окно 10 | OBLADAET на окно | уникальных | мин. интервал | ослаблен интервал | ослаблен лимит |");
  println!("|---|---|---|---|---|---|---|---|---|---|");
  for (pname, p, o, portions) in [("большой", &pool, &origin, 4), ("узкий", &narrow, &narrow_origin, 2)] {
    for (fname, filter) in filters() {
      for on in [false, true] {
        let mut acc = (0usize, 0usize, 0usize, 0usize, usize::MAX, 0usize, 0usize);
        for seed in 1..=10 {
          let run = simulate(p, o, &Taste::default(), &filter, portions, on, None, seed);
          let (max, uniq, gap) = metrics(&keys_of(&run.seq), &HashSet::new());
          acc.0 += run.seq.len();
          acc.1 = acc.1.max(max);
          acc.2 = acc.2.max(x_per_window(&run.seq));
          acc.3 += uniq;
          acc.4 = acc.4.min(gap.unwrap_or(usize::MAX));
          acc.5 += run.stats.relaxed_gap;
          acc.6 += run.stats.relaxed_cap;
        }
        let gap = if acc.4 == usize::MAX { "—".to_string() } else { acc.4.to_string() };
        println!(
          "| {pname} | {fname} | {} | {:.1} | {} | {} | {:.1} | {gap} | {:.1} | {:.1} |",
          if on { "после" } else { "до" },
          acc.0 as f64 / 10.0,
          acc.1,
          acc.2,
          acc.3 as f64 / 10.0,
          acc.5 as f64 / 10.0,
          acc.6 as f64 / 10.0
        );
      }
    }
  }
}
