//! TRIAL14. Очередь, ограниченный Writer, очистка и офлайн-сет в отдельном процессе.
//! Режим live обслуживает tests/studio/trial14.py. Входные файлы — только тестовые сигналы.
use super::{tests::tr, *};
use crate::{offline, offline_index, store::Store, stream, track_cache::storage_map};
use axum::body::Bytes;
use serde_json::{Value, json};
use std::{fs, path::Path, time::Duration};

const CURRENT: &str = "sc:900";
const DURATION: u32 = 64_000;
const CHUNK: usize = 16_384;

fn signal(id: u32, duration: u32) -> Vec<u8> {
  let mut wav = crate::local::fixtures::wav_bytes(duration);
  let hz = (90 + id % 19 * 7) as f64;
  for (i, sample) in wav[44..].chunks_exact_mut(2).enumerate() {
    let phase = std::f64::consts::TAU * hz * i as f64 / 8000.;
    sample.copy_from_slice(&((phase.sin() * 1400.) as i16).to_le_bytes());
  }
  wav
}

fn cache(r: &str, wav: &[u8]) {
  let mut w = track_cache::Writer::playback(r, "audio/wav", Some(wav.len() as u64)).unwrap();
  w.write(wav);
  assert!(w.finish());
}

async fn transfer(store: &Store, jobs: &mut Queue, wav: &[u8], available: u64) -> String {
  let r = jobs.take(offline::is_on()).unwrap().ref_;
  let mut reads = 0;
  let outcome = save_audio(&r, async {
    let mut writer = track_cache::Writer::pinned(&r, "audio/wav", Some(wav.len() as u64)).unwrap().unwrap();
    writer.test_capacity = Some(available);
    let body = futures_util::stream::iter(wav.chunks(CHUNK).map(|chunk| {
      reads += 1;
      Ok::<_, &str>(Bytes::copy_from_slice(chunk))
    }));
    stream::write_body(writer, body, &|| !jobs.keeps(&r)).await
  }).await;
  if available < wav.len() as u64 {
    assert_eq!(outcome, Outcome::Failed("no_space".into()));
    assert_eq!(reads, available as usize / CHUNK + 1, "после ошибки нельзя читать остаток ответа");
  } else {
    assert_eq!(outcome, Outcome::Done);
    assert_eq!(reads, wav.len().div_ceil(CHUNK));
    confirm_audio(store, &r).unwrap();
  }
  jobs.finish(&r, outcome);
  r
}

fn publish(root: &Path, name: &str, value: Value) {
  let partial = root.join("writing.tmp");
  fs::write(&partial, serde_json::to_vec(&value).unwrap()).unwrap();
  fs::rename(partial, root.join(name)).unwrap();
}

async fn wait(root: &Path, name: &str) -> Value {
  tokio::time::timeout(Duration::from_secs(300), async {
    while !root.join(name).is_file() { tokio::time::sleep(Duration::from_millis(50)).await; }
  }).await.unwrap();
  serde_json::from_slice(&fs::read(root.join(name)).unwrap()).unwrap()
}

#[tokio::test]
async fn download_retry_offline_set() {
  // У каталога кэша и обработчика изменений OnceLock. Изоляция обязательна и при одном потоке.
  let Ok(mode) = std::env::var("SONAR_TRIAL14_CHILD") else {
    let dir = std::env::temp_dir().join(format!("sonar-trial14-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let result = std::process::Command::new(std::env::current_exe().unwrap())
      .args(["--exact", std::thread::current().name().unwrap(), "--nocapture"])
      .env("SONAR_TRIAL14_CHILD", "test").env("TMPDIR", &dir).env("TMP", &dir).env("TEMP", &dir)
      .status().unwrap();
    let complete = dir.join("trial14/complete.json").is_file();
    fs::remove_dir_all(dir).unwrap();
    assert!(result.success() && complete);
    return;
  };
  let live = mode == "live";
  let root = std::env::temp_dir().join("trial14");
  fs::create_dir(&root).unwrap();
  let regular = root.join("cache");
  let pinned = root.join("pinned");
  track_cache::set_dir(regular.clone());
  track_cache::set_pinned_dir(pinned.clone());
  track_cache::configure(true, 64, None);
  let mut store = Store::open(&root.join("test.sqlite")).unwrap();
  let core = Arc::new(Core::new_empty_for_tests());
  let port = stream::start(core.clone()).await.unwrap();
  let http = reqwest::Client::builder().no_proxy().build().unwrap();
  let (tx, rx) = std::sync::mpsc::channel();
  track_cache::on_change(move |change| tx.send(change).unwrap());
  let tracks: Vec<_> = (1..=3).map(|id| {
    let mut t = tr(&format!("sc:{id}"));
    t.duration_ms = DURATION.into();
    t
  }).collect();
  let refs: Vec<_> = tracks.iter().map(|t| t.ref_.clone()).collect();
  store.upsert_tracks(&tracks).unwrap();
  let sync = || for c in rx.try_iter() { offline_index::apply(&store, c).unwrap(); };
  let current = signal(900, DURATION);
  cache(CURRENT, &current);
  cache("sc:901", &signal(901, 31_000));
  cache("sc:902", &signal(902, 33_000));
  // Новая копия типа не записывается. Не теряем текущий файл и не пытаемся скачать второй раз.
  let blocked_mime = pinned.join(format!("{}.mime", track_cache::key(CURRENT)));
  fs::create_dir(&blocked_mime).unwrap();
  assert!(matches!(save_audio(CURRENT, async { panic!("лишняя загрузка") }).await, Outcome::Failed(_)));
  fs::remove_dir(&blocked_mime).unwrap();
  let active = stream::track_url(port, "file", CURRENT);
  assert_eq!(http.get(&active).send().await.unwrap().bytes().await.unwrap(), current.as_slice());
  let keep = vec![CURRENT.to_string()];
  if live {
    publish(&root, "start.json", json!({"port":port,"current":CURRENT,"tracks":tracks,"usage":storage_map::usage(&keep)}));
    assert_eq!(wait(&root, "download.json").await, json!(refs));
  }
  let mut jobs = Queue::default();
  assert_eq!(jobs.add(tracks.clone()), 3);
  for id in 1..=2 {
    assert_eq!(transfer(&store, &mut jobs, &signal(id, DURATION), u64::MAX).await, format!("sc:{id}"));
  }
  let remaining = CHUNK as u64;
  let last = signal(3, DURATION);
  assert_eq!(transfer(&store, &mut jobs, &last, remaining).await, "sc:3");
  sync();
  assert_eq!(jobs.snapshot().done, 2);
  assert!(!jobs.busy() && !track_cache::is_pinned("sc:3"));
  assert!(!fs::read_dir(&pinned).unwrap().flatten().any(|e| e.path().extension().is_some_and(|x| x == "part")));
  assert_eq!(store.test_set_files(&refs, &core.local).iter().map(Option::is_some).collect::<Vec<_>>(), [true, true, false]);
  let before = storage_map::usage(&keep);
  let disk = || fs::read_dir(&regular).unwrap().flatten()
    .filter(|e| e.path().extension().is_some_and(|x| x == "audio"))
    .map(|e| e.metadata().unwrap().len()).sum::<u64>();
  let bytes = disk();
  assert_eq!(before.tracks_free, bytes - current.len() as u64);
  if live {
    publish(&root, "failure.json", json!({"queue":jobs.snapshot(),"usage":before}));
    assert_eq!(wait(&root, "clear.json").await, json!(keep));
  }
  let freed = storage_map::clear(&keep, true, false);
  sync();
  assert_eq!((freed, bytes - disk()), (before.tracks_free, before.tracks_free));
  assert_eq!(store.offline_refs().unwrap(), ["sc:1", "sc:2", CURRENT]);
  assert_eq!(http.get(&active).send().await.unwrap().bytes().await.unwrap(), current.as_slice());
  if live {
    publish(&root, "cleared.json", json!({"freed":freed,"usage":storage_map::usage(&keep)}));
    assert_eq!(wait(&root, "retry.json").await, true);
  }
  jobs.retry();
  assert_eq!(jobs.snapshot().left, 1);
  assert_eq!(transfer(&store, &mut jobs, &last, remaining + freed).await, "sc:3");
  sync();
  assert_eq!(jobs.snapshot().done, 3);
  assert!(jobs.snapshot().jobs.is_empty());
  // Потерянный индекс при целой аудиозаписи восстанавливается по кнопке повтора, без сети.
  store.offline_drop_file(&format!("{}.audio", track_cache::key("sc:3")), crate::store::OFFLINE_KIND_PINNED).unwrap();
  assert!(store.test_set_files(&refs, &core.local)[2].is_none());
  assert_eq!(save_audio("sc:3", async { panic!("не нужно скачивать готовый файл") }).await, Outcome::Done);
  confirm_audio(&store, "sc:3").unwrap();
  offline::set_on(true);
  assert_eq!(offline::blocked(), 0);
  let ready = store.test_set_files(&refs, &core.local);
  assert!(ready.iter().all(Option::is_some));
  for (i, r) in refs.iter().enumerate() {
    let url = stream::track_url(port, "file", r);
    let data = signal(i as u32 + 1, DURATION);
    assert_eq!(http.get(&url).send().await.unwrap().bytes().await.unwrap(), data.as_slice());
    let start = data.len() - 1024;
    let tail = http.get(url).header("range", format!("bytes={start}-")).send().await.unwrap();
    assert_eq!(tail.status(), 206);
    assert_eq!(tail.bytes().await.unwrap(), &data[start..]);
  }
  if live {
    publish(&root, "ready.json", json!({"queue":jobs.snapshot(),"tracks":tracks,"refs":store.offline_refs().unwrap(),"files":ready}));
    assert_eq!(wait(&root, "stop.json").await, true);
  }
  assert_eq!(offline::blocked(), 0);
  assert_eq!(fs::read(track_cache::lookup(CURRENT).unwrap().0).unwrap(), current);
  let report = json!({"before":bytes,"after":disk(),"estimated":before.tracks_free,"freed":freed,
    "retried":"sc:3","pinned":store.offline_pinned_refs().unwrap().len(),"blocked":offline::blocked()});
  publish(&root, "complete.json", report.clone());
  println!("TRIAL14 {report}");
}
