import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const root = new URL('../../', import.meta.url);
const mobile = 'android/app/src/main/java/com/folzy/sonar/';
const file = path => readFileSync(new URL(mobile + path, root), 'utf8');

test('activity and root do not observe full playback/search streams just to save an error or query', () => {
  const player = file('playback/PlayerController.kt');
  const controller = player.slice(player.indexOf('fun rememberPlayer()'), player.indexOf('internal fun errorToShow'));
  assert.doesNotMatch(controller, /controller\.state\.collectAsState/);
  assert.match(controller, /LaunchedEffect\(controller, context\) \{\s*controller\.state\.playbackErrors\(\)\.collect/);
  assert.match(player, /fun Flow<PlaybackState>\.playbackErrors\(\): Flow<String\?> = map \{ it\.error \}\.distinctUntilChanged\(\)/);
  const app = file('app/root/RootScreen.kt');
  const search = app.slice(app.indexOf('private fun rememberSearch('), app.indexOf('internal class ScrollOffsetConnection'));
  assert.doesNotMatch(search, /controller\.state\.collectAsState/);
  assert.match(search, /LaunchedEffect\(controller\) \{\s*controller\.state\.restoreFields\(\)\.collect/);
  assert.match(file('features/search/SearchLogic.kt'), /map \{ \(if \(it\.versionLookup \|\| it\.catalog != null \|\| CatalogLink\.onCatalogHost\(it\.query\)\) "" else it\.query\) to it\.offline \}\.distinctUntilChanged\(\)/);
});

test('scroll anchor is private; animated chrome insets are read in padding measurement or draw, not root composition', () => {
  const app = file('app/root/RootScreen.kt');
  assert.match(app, /private var logical = initial/);
  assert.match(app, /var state by mutableStateOf\(initial\.presentation\(\)\)/);
  assert.match(app, /update\(logical\.scrolled\(offsetDp\)\)/);
  assert.match(app, /state = next\.presentation\(\)/);
  assert.match(file('app/root/ChromeState.kt'), /internal fun presentation\(\) = ChromePresentation\(tab, collapsed, nested\)/);
  assert.match(app, /val chromeHeight = animateFloatAsState/);
  assert.doesNotMatch(app, /val chromeHeight by animateFloatAsState/);
  assert.match(app, /derivedStateOf \{ chromeHeight\.value\.dp \+ ChromeLayout\.EDGE_PADDING\.dp \+ navBottom \}/);
  assert.match(app, /calculateBottomPadding\(\): Dp = offset\.value \+ extra/);
  assert.match(app, /Canvas\(Modifier\.align\(Alignment\.BottomCenter\)\.fillMaxSize\(\)\) \{\s*val height = \(chromeOffset\.value \+ FADE_REACH\.dp\)/);
  assert.match(app, /val env = remember\(padding, connection, activePage, toTopRequests\)/);
  assert.match(app, /if \(motionAllowed\) ChromeHeightSpec else snap<Float>\(\)/);
});

test('cover palette and image-alpha animation no longer update the composition-local value on every frame', () => {
  const surfaces = file('features/player/PlayerSurface.kt');
  const provider = surfaces.slice(surfaces.indexOf('internal fun ProvidePlayerSurfaces('), surfaces.indexOf('internal fun miniArtwork()'));
  assert.match(surfaces, /val palette: State<PlayerCoverPalette>/);
  assert.match(surfaces, /val imageAlpha: State<Float>/);
  assert.match(provider, /fade\.asState\(\)/);
  assert.doesNotMatch(provider, /fade\.value/);
  assert.match(surfaces, /private fun playerPalette[^\n]+: State<PlayerCoverPalette>/);
  assert.match(surfaces, /onDrawBehind \{ drawRect\(tint\(\)\)/);
  assert.match(surfaces, /alpha = scope\.imageAlpha\.value/);
});

test('tabs enter with a short incoming-only fade while nested push/back and disabled motion keep existing rules', () => {
  const nav = file('app/nav/Nav.kt');
  assert.match(nav, /private const val TAB_FADE_MS = 160/);
  assert.match(nav, /from\.tab != to\.tab ->\s*fadeIn\(tween\(TAB_FADE_MS\), initialAlpha = 0\.88f\) togetherWith ExitTransition\.None/);
  assert.match(nav, /to\.entry\.id > from\.entry\.id ->/);
  assert.match(nav, /transitionSpec = \{ if \(motionAllowed\) pageTransition\(initialState, targetState\) else EnterTransition\.None togetherWith ExitTransition\.None \}/);
  assert.match(nav, /transition\.isRunning && pages\.segment\.initialState\.tab == pages\.segment\.targetState\.tab/);
  assert.match(nav, /if \(animating \|\| page != top\) Modifier\.swallowTouches\(\)/);
  assert.match(nav, /PredictiveBackHandler\(enabled = backEnabled && stacks.isNested\(tab\)\)/);
});
