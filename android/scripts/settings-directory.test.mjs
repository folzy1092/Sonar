import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
const root = new URL('../../', import.meta.url);
const file = path => readFileSync(new URL(path, root), 'utf8');
const mobile = 'android/app/src/main/java/com/folzy/sonar/';
test('the actual iPhone profile and Android directory expose identical groups and shared destinations in order', () => {
  const apple = file('ios/Sonar/Features/Profile/ProfileView.swift');
  const android = file(mobile + 'features/settings/SettingsDirectory.kt');
  const sections = [...apple.matchAll(/section\("([^"]+)", \d+\) \{([\s\S]*?)\n\s*\}/g)].map(([,name,body]) => [name,[...body.matchAll(/link\(\.(\w+)/g)].map(m=>m[1].toLowerCase())]);
  assert.equal(sections.length, 7);
  const indexed = new Map();
  for (const [,id,group] of android.matchAll(/^    (\w+)\("([^"]+)",/gm)) {
    if (!indexed.has(group)) indexed.set(group, []);
    indexed.get(group).push(id === 'Mini' ? 'miniplayer' : id.toLowerCase());
  }
  assert.deepEqual([...indexed], sections);
});
test('settings directory never eagerly initializes audio, credentials or integration actions', () => {
  const settings = file(mobile+'features/settings/SettingsScreen.kt');
  const rootOnly = settings.split('private fun DirectoryRow')[0];
  for (const name of ['SoundSection()', 'TransitionSection()', 'IntegrationKeySection(', 'ServicesScreen(', 'SourceRoutingRows()']) {
    assert.ok(!rootOnly.includes(name), name);
  }
  assert.match(settings,/SettingsEntry\.Audio -> audioRows\(\)/);
  assert.match(settings,/fun LazyListScope\.audioRows\(\) \{[\s\S]*?SourceRoutingRows\(\)[\s\S]*?TransitionSection\(\)[\s\S]*?SoundSection\(\)/);
  assert.doesNotMatch(settings,/QualitySettings\(/);
  const blend = file(mobile+'features/player/blend/BlendSheet.kt');
  assert.match(blend,/SettingsList\(.*\{ audioRows\(\) \}/);
  assert.doesNotMatch(blend,/BlendToggle\(|OptionsCard\(|setType\(/);
  assert.match(blend,/TransitionSection\(quickPanel = true\)/);
  assert.match(settings,/SettingsEntry\.Queue -> \{[\s\S]*?QueueOfflineWaveSection\(\)/);
});
test('quick Sound sheet reuses the actual settings transition mode and character picker', () => {
  const panel = file(mobile+'features/player/PlayerSoundPanel.kt');
  const player = file(mobile+'features/player/FullPlayerScreen.kt');
  const transition = file(mobile+'features/player/blend/BlendTransitionSection.kt');
  const sheet = file(mobile+'features/player/blend/BlendSheet.kt');
  assert.match(panel,/PlayerQuickPanel\.Blend -> BlendSheetContent\(player\)/);
  assert.doesNotMatch(panel,/disabled = if \(blendOff\)/);
  assert.doesNotMatch(player,/quickPanel\.available\(/);
  assert.match(transition,/fun TransitionSection\(quickPanel: Boolean = false\)/);
  assert.match(transition,/if \(!quickPanel\) \{\s*GaplessRow\(\)/);
  assert.match(transition,/disabled = BlendScreensLogic\.disabledModes\(blendOff, locked\)/);
  assert.match(transition,/editor\.setMode\(picked\)/);
  assert.match(transition,/picked != TransitionMode\.BLEND && !RemoteGraph\.controller\.ui\.value\.isActive && SonarApp\.blendParty\.isActive\) \{\s*PlaybackService\.commands\.blendEndParty\(\)/);
  assert.match(transition,/mode == TransitionMode\.CROSSFADE[\s\S]*?onChange = editor::setCrossfade/);
  assert.match(transition,/if \(mode == TransitionMode\.BLEND && \(!quickPanel \|\| !blendOff && !locked\)\) BlendSettingsCard\(\)/);
  assert.match(sheet,/TransitionSection\(quickPanel = true\)[\s\S]*?LinkRow\(R.drawable.ic_sliders, t\("Аудио"\)[\s\S]*?if \(!blendOff && !locked\)[\s\S]*?PartyButton\(/);
});
test('native Android screens stay reachable separately and global services link is preserved',()=>{
  const shell=file(mobile+'app/root/RootScreen.kt'), routes=file(mobile+'features/settings/SettingsRoutes.kt');
  assert.match(shell,/Route\.Services -> ServicesScreen\(/);
  assert.match(shell,/if \(only != null\) ServicesScreen\([^\n]*only = only/);
  for(const name of ['Stats','Privacy','Subscription','Taste','Updates','Storage']) assert.ok(routes.includes('SettingsEntry.'+name+' -> Route.'+name));
});
test('the compact chrome uses actual opacity, queue preview hides only the chip, not prefetch',()=>{
  const root = file(mobile+'app/root/RootScreen.kt');
  const player=file(mobile+'features/player/FullPlayerScreen.kt');
  assert.match(root,/Theme\.background\.copy\(alpha = [^)]*chromeFadeAlpha\(\)/);
  assert.match(player,/else if \(upNext == null \|\| ![^)]*ChromeOption\.Preview.observe\(\)\) null else/);
});
