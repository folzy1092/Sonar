import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const screen = readFileSync(new URL('../app/src/main/java/com/folzy/sonar/features/account/SonarDeepScreen.kt', import.meta.url), 'utf8');

test('subscription reply and collector restart with the account generation', () => {
  assert.match(screen, /val generation by SonarApp\.account\.ownerGeneration\.collectAsState\(\)/);
  assert.match(screen, /val store = remember\(generation\) \{ newSeatsStore\([^\n]+generation\) \}/);
  assert.match(screen, /val info = key\(generation\) \{ store\.info\.collectAsState\(\)\.value \}/);
  assert.match(screen, /key\(generation\) \{ ResumeEffect \{ scope\.launch \{ store\.load\(\) \} \} \}/);
  assert.match(screen, /app\.accountStore\.sessionForOwner\(generation, it\)/);
  assert.match(screen, /isCurrentOwner = \{ app\.accountStore\.ownerGeneration\.value == generation \}/);
});
