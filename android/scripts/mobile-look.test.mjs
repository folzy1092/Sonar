import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
const root=new URL('../../',import.meta.url), b='android/app/src/main/java/com/folzy/sonar/';
const file=path=>readFileSync(new URL(path,root),'utf8');
test('the six iPhone surface formulas are present with all numeric parameters, in both modes',()=>{
  const ios=file('ios/Sonar/DesignSystem/Palette.swift');
  const android=file(b+'ui/theme/MobileSurfacePalette.kt');
  const source=[...ios.matchAll(/\.(\w+): SurfaceFormula\(([\s\S]*?)\),\s*\n/g)];
  const target=[...android.matchAll(/"(\w+)" to Formula\((.*?)\)/g)];
  assert.equal(target.length,12); assert.equal(source.length,target.length);
  source.forEach(([,key,values],i)=>{
    assert.equal(target[i][1],key);
    const numbers=values.replace(/\b[a-zA-Z][a-zA-Z0-9]*:/g,'').match(/(?:0?\.\d+|\b0\b)/g).map(Number);
    assert.deepEqual(target[i][2].split(',').map(Number),numbers);
  });
});
test('both mini-player modes derive from the same preferences as the settings rows',()=>{
  const mini=file(b+'app/root/MiniPlayer.kt'), tabs=file(b+'app/root/BottomChrome.kt'), rows=file(b+'features/settings/MobileLookRows.kt');
  for(const [key,expr] of [['CORNERS','style.corners'],['ART','style.art'],['SHAPE','style.shape'],['PROGRESS','style.progress']]){
    assert.ok(rows.includes('MobileLook.'+key)); assert.ok(mini.includes(expr));
  }
  assert.ok(tabs.includes('LocalMobileLook.current')); assert.ok(tabs.includes('MobileLook.width(style, w, g, tabs.size)'));
  assert.ok(mini.includes('if ("fill" in indicators)')); assert.ok(mini.includes('if ("ring" in indicators)')); assert.ok(mini.includes('if ("line" in indicators)'));
  assert.ok(tabs.includes('miniOpen')||tabs.includes('onMiniOpen')); assert.ok(tabs.includes('compact = collapsed'));
});
test('user-selected wallpaper is process-local media and never serializes a content URI or account path',()=>{
  const photo=file(b+'ui/theme/MobileBackdrop.kt'), spec=file(b+'ui/theme/MobileLook.kt'), profile=file(b+'core/share/SettingsFileV2.kt');
  assert.match(photo,/noBackupFilesDir/);assert.match(photo,/decoded\.compress/);assert.match(photo,/MAX_BYTES/);
  assert.match(profile,/MobileLook\.choices \+ mapOf/);assert.match(profile,/MobileLook\.numbers \+ MobileLook\.bools/);
  assert.doesNotMatch(spec,/content:\/\/|".*\.(?:uri|token|photo_path)"/i);
});

test('Android native background mode is local, absent from inter-platform export, and safe without its photo',()=>{
  const ios=file('ios/Sonar/Core/Settings/SettingsFileV2.swift'), look=file(b+'ui/theme/MobileLook.kt');
  const choices=ios.match(/"appearance\.background": "([^"]+)"/)[1].split(' ');
  assert.ok(!choices.includes('custom')); assert.match(look,/BACKDROP to "[^"\n]* custom"/);
  // v2 validates the origin; neither client treats a native file as a portable profile.
  const profile=file(b+'core/share/SettingsFileV2.kt'), portable=file(b+'core/share/SettingsFileV3.kt'), ui=file(b+'features/settings/SettingsProfileUi.kt');
  assert.match(ios,/header\.decode\(String\.self\) == "ios"/);
  assert.match(profile,/a\[2\] == JsonPrimitive\("android"\)/);
  assert.match(ui,/if \(portable\) LocalSettings\.layer\.exportPortable\(fields\) else SettingsFileV2\.encode\(fields\)/);
  assert.doesNotMatch(portable,/appearance\.background/);
  const renderer=file(b+'ui/theme/MobileBackdrop.kt');
  assert.match(renderer,/BackdropPhoto\.read\(context\)[\s\S]*?\} \?: return/);
});
