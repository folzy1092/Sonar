"""Portable structural checks, deliberately not Swift compilation or rendered-audio proof."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
def src(name): return (ROOT / 'Sonar' / 'Playback' / name).read_text()
C = src('SingleOutputGraphCoordinator.swift')
G = src('SingleOutputPersistentGraph.swift')
T = src('SingleOutputQueueTimeline.swift')
F = src('SingleOutputSourceFeed.swift')
D = (ROOT / 'Sonar' / 'Core' / 'Storage' / 'DownloadStore.swift').read_text()
def method(text, signature, next_signature):
    return text.split(signature, 1)[1].split(next_signature, 1)[0]
class Contract(unittest.TestCase):
    def test_incoming_not_audible_before_admission(self):
        append = method(C, 'func append(', 'func seal(')
        self.assertIn('entry.admitted', append)
        self.assertIn('chunk.startFrame == entry.mediaStart + entry.next - entry.start', append)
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
    def test_pause_fences_native_schedule_and_freezes_logical_clock(self):
        pause = method(C, 'func pause()', 'func resume()')
        self.assertLess(pause.index('graph.pause()'), pause.index('reconcileCursor(cursor, mayRetireNative: false)'))
        self.assertIn('timeline.pause(at: cursor)', pause)
        resume = method(C, 'func resume()', 'private func reconcileCursor')
        self.assertIn('candidate.resume(at: timeline.now, schedulesIntact: true)', resume)
        self.assertIn('graph.resume()', resume)
        self.assertNotIn('seek(', resume)
        self.assertIn('guard mayRetireNative else', C)
        self.assertIn('positionNeedsReconciliation', C)
        self.assertIn('evidence.upperAcceptanceBound >= boundary', C)
        self.assertNotIn('upperAcceptanceBound', pause)
    def test_rebuilt_source_media_origin_is_not_native_graph_origin(self):
        prepare = method(C, 'func prepareFirst(', 'func reserveNext(')
        self.assertIn('candidate.start(source, mediaFrame: mediaFrame, at: 0)', prepare)
        self.assertIn('mediaStart: mediaFrame', prepare)
        self.assertIn('start + logical.source.frames - mediaStart', C)
        self.assertIn('a.mediaStart + b.start - a.start', C)
    def test_admission_checks_both_native_clocks_before_commit(self):
        for signature, after in [('func admit(', 'func canCancelUnadmitted'), ('func admitStreaming(', 'func start()')]:
            admit = method(C, signature, after)
            self.assertLess(admit.index('graph.validateSchedulingClock(for: b.native)'), admit.index('timeline = candidate'))
            self.assertIn('graph.validateSchedulingClock(for: a.native)', admit)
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
    def test_exact_source_lease_is_required_before_native_materialization(self):
        append = method(C, 'func append(', 'func seal(')
        self.assertLess(append.index('chunk.lease == lease'), append.index('chunk.makeBuffer()'))
        self.assertIn('entry.logical == lease', append)
        admit = method(C, 'func admit(', 'func start()')
        self.assertIn('chunk.lease == incoming', admit)
        self.assertIn('let identity: UUID', T)
        self.assertIn('lease.source == source', F)
    def test_actor_transfer_contains_only_immutable_numeric_planes(self):
        chunk = F.split('struct SingleOutputPCMChunk: Sendable {', 1)[1].split('/// One worker actor', 1)[0]
        self.assertIn('fileprivate init(', chunk)
        self.assertIn('let left: [Float]', chunk)
        self.assertIn('let right: [Float]', chunk)
        self.assertIn('actor SingleOutputSourceFeed', F)
        self.assertIn('processor.process(decoded.buffer', F)
        self.assertIn('Array(UnsafeBufferPointer', F)
        self.assertNotIn('func append(_ chunk: SingleOutputLocalDecoder.Chunk', C)
    def test_indexed_file_admission_and_no_automatic_seek(self):
        authorize = method(D, 'func singleOutputAuthorization(', '/// Качество скачанного')
        for item in ('entry.track.ref == ref', 'entry.bytes', 'progress[ref] == nil', 'entry.file == Self.fileName'):
            self.assertIn(item, authorize)
        self.assertNotIn('"m4a"', authorize)
        self.assertNotIn('"mp4"', authorize)
        self.assertIn('authorized.isCurrent()', F)
        reading = F.split('func read(expected', 1)[1]
        self.assertIn('invalidated = true', reading)
        self.assertNotIn('seek(', reading)
    def test_native_four_source_regression_exists(self):
        native = (ROOT / 'SonarTests' / 'SingleOutputGraphCoordinatorTests.swift').read_text()
        self.assertIn('for index in 1...3', native)
        self.assertIn('c.identity, identity', native)
        self.assertIn('XCTAssertThrowsError(try c.append', native)
        self.assertIn('sqrt(energy / 240)', native)
        self.assertIn('SingleOutputSourceFeed.open(store: store', native)
        self.assertIn('testFeedCannotRelabelDuplicateSourceOrReuseCancelledLease', native)
        self.assertIn('testFeedRejectsMissingTruncatedWrongModeAndRemovedDownloads', native)
if __name__ == '__main__': unittest.main()
