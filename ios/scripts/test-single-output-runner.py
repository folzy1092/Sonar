"""Portable source contracts only; no Swift typecheck, native audio, or device proof."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
P = ROOT / 'Sonar' / 'Playback'
R = (P / 'SingleOutputQueueRunner.swift').read_text()
C = (P / 'SingleOutputGraphCoordinator.swift').read_text()
G = (P / 'SingleOutputPersistentGraph.swift').read_text()

def section(src, start, end): return src.split(start,1)[1].split(end,1)[0]

class RunnerContract(unittest.TestCase):
    def test_long_overlap_admission_does_not_require_full_overlap_or_sealed_outgoing(self):
        admit = section(C, 'func admitStreaming(', 'func start()')
        self.assertIn('!a.sealed', admit)
        self.assertIn('a.next == b.start', admit)
        self.assertIn('countA >= min(overlap, Self.minimumStreamingPrefix)', admit)
        self.assertIn('b.start + max(countA, countB) - cursor <= graph.maximumQueuedFrames', admit)
        self.assertIn('b.start - cursor >= Self.minimumStreamingPrefix', admit)
        self.assertNotIn('coverage > overlap', admit)
    def test_no_fade_or_incoming_output_before_commit(self):
        admit = section(C, 'func admitStreaming(', 'func start()')
        for check in ('chunk.lease == lease','scheduleHandoff('):
            self.assertLess(admit.index(check), admit.index('a.fadeOut = b.start'))
        self.assertLess(admit.index('timeline = candidate'), admit.index('try append(chunk'))
        append = section(C,'func append(', 'func seal(')
        self.assertIn('planes[0][i] *= gain; planes[1][i] *= gain',append)
        self.assertIn('SingleOutputPairPlan.gains',append)
        self.assertIn('entry.admitted', append)
    def test_reservation_cancellation_is_metadata_only(self):
        cancel = section(G,'func cancelEmpty(', 'private func matchingSlot(')
        self.assertIn('slot.end == slot.start',cancel)
        self.assertIn('slots[lease.slot] = nil',cancel)
        for action in ('stop()', 'reset()', 'pause()', 'disconnect'):
            self.assertNotIn(action,cancel)
        abandon = section(R,'private func abandonPending(', 'func cancelNext(')
        self.assertIn('graph.cancelUnadmitted',abandon)
        self.assertNotIn('graph.stop()',abandon)
    def test_source_actor_read_and_schedule_are_bounded(self):
        self.assertIn('static let targetLookahead: Int64 = 49_152', R)
        self.assertIn('count <= Self.prefixFrames', R)
        self.assertIn('min(end - next, Int64(graph.maximumChunkFrames))', R)
        self.assertIn('try graph.append(chunk, to: slot.lease)', R)
        self.assertIn('opening = true',R)
        self.assertIn('let task = Task { @MainActor in try await self.openingFeed(request) }',R)
        self.assertIn('try verify(ticket)', R)
    def test_no_wall_clock_history_or_automatic_seek(self):
        self.assertIn('cursor = try graph.renderCursor(); try observeClock(cursor); update = try graph.poll()',R)
        self.assertIn('events.append(.promoted(b.lease))',R)
        self.assertIn('events.append(.ended(ended))',R)
        self.assertIn('eventsBeforeFailure = events; terminate(.failed)',R)
        self.assertNotIn('seek(',R)
        self.assertNotIn('Date()',R)
        self.assertNotIn('SingleOutputQueueRunner(', (P/'PlaybackEngine.swift').read_text())
    def test_prepare_does_not_schedule_native_samples_and_stop_receipt_is_observed(self):
        prepare = section(R,'func prepare(', 'func startPrepared()')
        self.assertIn('slot.held.append(chunk)',prepare)
        self.assertNotIn('graph.append(',prepare)
        self.assertNotIn('graph.start()',prepare)
        commit = section(R,'func startPrepared()', 'private func observeClock(')
        self.assertIn('state == .prepared',commit)
        self.assertIn('graph.start()',commit)
        self.assertNotIn('await ',commit)
        self.assertIn('terminate(.ended)',R)
        self.assertIn('engineStopped: !engine.isRunning',G)
        self.assertIn('firstNodeStopped: !nodes[0].isPlaying',G)
    def test_refill_does_not_await_candidate_and_clock_unknown_keeps_exact_chunk(self):
        step = section(R,'func step()', 'func stop()')
        self.assertLess(step.index('fill(&a'),step.index('launchPrefix('))
        self.assertIn('Task { await old.feed.cancel() }',step)
        fill = section(R,'private func fill(', 'private func prefix(')
        self.assertLess(fill.index('slot.held = [chunk]'),fill.index('graph.append(chunk'))
        self.assertLess(fill.index('catch SingleOutputPersistentGraph.GraphError.unavailableClock'),fill.index('slot.held.removeFirst()'))
        self.assertIn('b.dryTail = tail; pending = b',step)
        self.assertIn('canCancelUnadmitted',step)
        self.assertIn('last.duration(to: now)',R)
        self.assertIn('throw Failure.clockUnavailable',R)
    def test_native_long_source_regressions_exist(self):
        tests = (ROOT / 'SonarTests' / 'SingleOutputQueueRunnerTests.swift').read_text()
        for item in ('seconds: Int64 = 22', 'requests([6, 8, 10, 0])', 'r.queuedCoverage()',
                     'testUncommittedCancellationKeepsCurrentGraphAndDrySourceRunning',
                     'testMissedRefillFailsWithoutSeekingOrFakePromotion', 'tone(planes[channel]'):
            self.assertIn(item,tests)

if __name__ == '__main__': unittest.main()
