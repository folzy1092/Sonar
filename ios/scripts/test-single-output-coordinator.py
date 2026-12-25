"""Portable structural checks, deliberately not Swift compilation or rendered-audio proof."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
def src(name): return (ROOT / 'Sonar' / 'Playback' / name).read_text()
C = src('SingleOutputGraphCoordinator.swift')
G = src('SingleOutputPersistentGraph.swift')
T = src('SingleOutputQueueTimeline.swift')
def method(text, signature, next_signature):
    return text.split(signature, 1)[1].split(next_signature, 1)[0]
class Contract(unittest.TestCase):
    def test_incoming_not_audible_before_admission(self):
        append = method(C, 'func append(', 'func seal(')
        self.assertIn('entry.admitted', append)
        self.assertIn('chunk.startFrame == entry.next - entry.start', append)
        admit = method(C, 'func admit(', 'func start()')
        self.assertLess(admit.index('scheduleHandoff('), admit.index('try append('))
        self.assertLess(admit.index('b.admitted = true'), admit.index('try append('))
        self.assertIn('coverage > overlap', admit)
    def test_common_cursor_before_admission(self):
        admit = method(C, 'func admit(', 'func start()')
        self.assertIn('let cursor = try graph.renderedFrames()', admit)
        self.assertIn('candidate.advance(to: cursor)', admit)
    def test_retirement_only_releases_old_metadata(self):
        retire = method(G, 'func retire(', 'private func matchingSlot(')
        self.assertIn('slots[lease.slot] = nil', retire)
        for action in ('stop()', 'reset()', 'pause()', 'disconnect'):
            self.assertNotIn(action, retire)
        poll = method(C, 'func poll()', 'private func underflow()')
        self.assertIn('catch Native.GraphError.unavailableClock', poll)
        self.assertIn('timeline.acknowledgeRetired', poll)
    def test_terminal_end_does_not_readmit(self):
        self.assertIn('!reportedEnd, let entry', C)
        self.assertIn('reportedEnd = true', C)
    def test_common_mixer_is_measured_but_not_acoustic(self):
        self.assertIn('graph.outputDiagnostics(maxBlocks: maxBlocks)', C)
        self.assertIn('let mixer = engine.mainMixerNode', G)
        self.assertIn('mixer.installTap', G)
        self.assertIn('case unknown, quiet, signal', G)
        self.assertIn('captureUnstable', G)
    def test_production_not_switched_yet(self):
        engine = src('PlaybackEngine.swift')
        self.assertNotIn('SingleOutputGraphCoordinator(', engine)
    def test_native_four_source_regression_exists(self):
        native = (ROOT / 'SonarTests' / 'SingleOutputGraphCoordinatorTests.swift').read_text()
        self.assertIn('for index in 1...3', native)
        self.assertIn('c.identity, identity', native)
        self.assertIn('XCTAssertThrowsError(try c.append', native)
        self.assertIn('sqrt(energy / 240)', native)
if __name__ == '__main__': unittest.main()
