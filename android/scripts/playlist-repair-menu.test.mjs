import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const root = new URL('../../', import.meta.url);
const file = path => readFileSync(new URL(path, root), 'utf8');
const mobile = name => file('android/app/src/main/java/com/folzy/sonar/features/library/' + name);
const ios = file('ios/Sonar/Features/Library/PlaylistScreen.swift');

test('iPhone repair is an overflow row only, retains count and offline/limit notes', () => {
  const page = ios.slice(ios.indexOf('private var playlistContent:'), ios.indexOf('private var repairRow:'));
  assert.doesNotMatch(page, /brokenLinks|Недоступные ссылки/);
  const repair = ios.slice(ios.indexOf('private var repairRow:'), ios.indexOf('private func openBatch()'));
  assert.match(repair, /RemovedTracks\.Broken\(tracks: allTracks, removed: marks, indices: allowedIndices\)/);
  assert.match(repair, /guard result\.count > 0 else \{ return nil \}/);
  assert.match(repair, /!offline\.isOn && !result\.allowed\.isEmpty/);
  assert.match(repair, /За лимитом этого плейлиста/);
  assert.match(repair, /Недоступно в офлайне/);
  assert.match(repair, /subtitle: note, enabled: enabled/);
  assert.match(repair, /guard enabled, !offline\.isOn, key == source\.scanKey, SonarDeep\.myPlaylistLimit == limit/);
  assert.match(repair, /libraryBatch = \.init\(owner: key\.session, tracks: result\.allowed, excluded: result\.excluded, repair: true\)/);
  assert.match(ios, /if let repair = repairRow \{ rows\.append\(repair\) \}/);
});

test('Android repair is routed to the existing list overflow, while select tracks remains visible', () => {
  const batch = mobile('LibraryBatchSheet.kt');
  const menu = batch.slice(batch.indexOf('internal fun rememberBatchTools('), batch.indexOf('private fun BatchSheet'));
  assert.doesNotMatch(menu, /DialogButton\(t\("Недоступные ссылки/);
  assert.match(menu, /if \(missing\.isEmpty\(\)\) null else/);
  assert.match(menu, /missing\.size\.toString\(\)/);
  assert.match(menu, /enabled = note == null/);
  assert.match(menu, /За лимитом этого плейлиста/);
  assert.match(menu, /Недоступно в офлайне/);
  assert.match(menu, /latestKeys != keys/);
  assert.match(menu, /owner != SonarApp\.account\.ownerGeneration\.value/);
  assert.match(menu, /offline != OfflineFlag\.isOn/);
  assert.match(menu, /!broken\.all \{ SonarApp\.removedTracks\.isMarked\(it\.ref\) \}/);
  const screen = mobile('TrackListScreen.kt');
  assert.match(screen, /headerMenu\?\.invoke\(\{ undo = it \}, batchTools\?\.repair\)/);
  assert.match(screen, /batchTools\?\.select\?\.let \{ onSelect ->\s*Column[^\n]*DialogButton\(t\("Выбрать треки"\), onSelect\)/);
  assert.match(mobile('LikedScreen.kt'), /repair = repair/);
  assert.match(mobile('PlaylistScreen.kt'), /listOfNotNull\(repair\) \+ importActions/);
  assert.match(mobile('PlaylistScreen.kt'), /remove = remove, setList = setList, repair = repair/);
  assert.match(mobile('ListToolsMenu.kt'), /listToolsItems\([^\n]*\) \+ listOfNotNull\(repair\)/);
  assert.match(file('android/app/src/main/java/com/folzy/sonar/ui/components/Menus.kt'), /enabled = item\.enabled/);
});

test('list overflow belongs to the current account and cannot revive the previous menu', () => {
  assert.match(ios, /\.onChange\(of: ListeningSession\.current\) \{ _, owner in\s*if let menuID \{ playlistMenu\.close\(id: menuID\) \}/);
  assert.match(ios, /rows: owner == \.current \? menuRows : \[\]/);
  assert.match(mobile('ListToolsMenu.kt'), /val owner = SonarApp\.account\.ownerGeneration\.collectAsState\(\)\.value\s*var open by remember\(owner\)/);
  assert.match(mobile('PlaylistScreen.kt'), /var menu by remember\(owner, playlist\.id\)/);
});
