import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const read = name => readFileSync(new URL('../app/src/main/java/com/folzy/sonar/app/root/' + name + '.kt', import.meta.url), 'utf8');

test('mini swipe draws the current and real adjacent queue pages before UP without changing transport', () => {
    const gesture = read('MiniGesture');
    const card = read('MiniPlayer');
    assert.match(gesture, /if \(horizontal\) \{\s*change\.consume\(\)\s*if \(animate\) motion\.drag\(delta\.x, step\)/);
    assert.ok(gesture.indexOf('motion.drag(delta.x, step)') < gesture.indexOf('if (!change.pressed)'));
    assert.match(gesture, /if \(!change.pressed\)[\s\S]*dispatch\?\.invoke\(action\)/);
    assert.match(card, /MiniPlayerCard\(frame\?\.current \?: state/);
    assert.match(card, /translationX = motion\.shift \+ step/);
    assert.match(card, /translationX = motion\.shift - step/);
    assert.doesNotMatch(card, /val (?:drag|shift)\s*by\s*motion\./);
    assert.match(read('RootScreen'), /miniSwipeNeighbor\(mini, player\.state\.value, player\.liked\.value, action\)/);
});

test('mini swipe resets on identity and configuration changes, preserves gestures with motion disabled', () => {
    const gesture = read('MiniGesture');
    assert.match(gesture, /queueEpoch, mini\.timelineEpoch/);
    assert.match(gesture, /LaunchedEffect\(width, animate, enabled, left, right\) \{ motion\.reset\(\) \}/);
    assert.match(gesture, /if \(animate\) motion\.begin/);
    assert.match(gesture, /horizontal && sameMiniSwipeAnchor\(anchor, current\) && miniSwipeAccepted/);
    assert.match(gesture, /finally \{\s*if \(!finished && animate\) motion\.cancelled\(scope\)/);
    assert.match(read('MiniPlayer'), /rememberPlayerMotionAllowed\(\)/);
    assert.match(read('MiniPlayer'), /key\(state\.trackRef, state\.queuePosition, state\.queueEpoch, state\.timelineEpoch\) \{/);
});
