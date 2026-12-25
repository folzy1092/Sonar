"""Portable source contracts only; no Swift typecheck, native audio, or device proof."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
P = ROOT / 'Sonar' / 'Playback'
R = (P / 'SingleOutputQueueRunner.swift').read_text()
C = (P / 'SingleOutputGraphCoordinator.swift').read_text()
G = (P / 'SingleOutputPersistentGraph.swift').read_text()
A = (P / 'SingleOutputPlaybackAdapter.swift').read_text()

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
    def test_pause_resume_preserve_queue_and_native_identity(self):
        pause = section(R, 'func pause()', 'func resume()')
        self.assertIn('acquireCommand(allowPaused: false)', pause)
        self.assertIn('graph.pause()', pause)
        self.assertIn('state = .paused', pause)
        resume = section(R, 'func resume()', 'func stopForSeek(')
        self.assertIn('graph.resume()', resume)
        self.assertNotIn('openingFeed(', resume)
        self.assertNotIn('prepareFirst(', resume)
        self.assertIn('if commandPending || state == .paused { return [] }', R)
    def test_explicit_seek_requires_matching_lease_then_actual_stop_then_new_admission(self):
        seek = section(R, 'func stopForSeek(', 'func stop()')
        self.assertIn('generation > lease.source.generation', seek)
        self.assertIn('generation > (maximumQueuedSourceGeneration ?? lease.source.generation)', seek)
        self.assertLess(seek.index('generation > (maximumQueuedSourceGeneration'), seek.index('apply(graph.poll()'))
        self.assertIn('maximumQueuedSourceGeneration = requests.map(\\.generation).max()', R)
        self.assertIn('Set(requests.map(\\.generation)).count == requests.count', R)
        self.assertIn('!graph.pausedOwnerUncertain', seek)
        self.assertIn('lastStepClockObserved = !graph.positionNeedsReconciliation', R)
        self.assertLess(seek.index('current.lease == lease'), seek.index('terminate(.stopped)'))
        self.assertLess(seek.index('terminate(.stopped)'), seek.index('guard stopped.quiescent'))
        self.assertLess(seek.index('guard stopped.quiescent'), seek.index('return SeekPlan'))
        self.assertNotIn('graph.start()', seek)
        prepare = section(R, 'func prepare(_ plan:', 'private func prepare(')
        self.assertIn('try plan.claim()', prepare)
        self.assertIn('explicitSeek: true', prepare)
        self.assertNotIn('startPrepared()', prepare)
        self.assertIn('guard !consumed', R)
    def test_near_eof_seek_keeps_order_and_stages_b_without_start(self):
        self.assertIn('let planRequests = [sought] + remaining', R)
        self.assertIn('slot.end < 2 * Self.admissionLead', R)
        prep = section(R, 'private func prepareShortSeekSuccessor(', 'private func abandonStagedSuccessor()')
        self.assertNotIn('graph.start()', prep)
        self.assertNotIn('graph.append(', prep)
        self.assertIn('prefix(slot, count: Self.prefixFrames', prep)
        self.assertIn('remainingRequestsAfterFailure = queue', R)
    def test_native_long_source_regressions_exist(self):
        tests = (ROOT / 'SonarTests' / 'SingleOutputQueueRunnerTests.swift').read_text()
        for item in ('seconds: Int64 = 22', 'requests([6, 8, 10, 0])', 'r.queuedCoverage()',
                     'testUncommittedCancellationKeepsCurrentGraphAndDrySourceRunning',
                     'testMissedRefillFailsWithoutSeekingOrFakePromotion', 'tone(planes[channel]'):
            self.assertIn(item,tests)

class AdapterContract(unittest.TestCase):
    def test_only_dispatcher_commits_prepared_graph(self):
        start = section(A, 'private func startGraphCommit(', 'private func checkedActive')
        self.assertIn('dispatcher.startPrepared(token.ticket)', start)
        self.assertNotIn('runner.startPrepared()', start)
        self.assertIn('isQueueCurrent(token.queue)', start)
        self.assertIn('position: nil', start)

    def test_event_and_queue_validation_precedes_publication(self):
        publish = section(A, 'private func publish(', 'func invalidate(')
        self.assertLess(publish.index('checkedActive(session)'), publish.index('onUpdate?(update)'))
        self.assertLess(publish.index('reconcile(raw'), publish.index('onUpdate?(update)'))
        self.assertIn('runner.lastStepClockObserved, !uncertain', publish)
        self.assertIn('evidence: .conservativeFrozenLowerBound', publish)

    def test_seek_stops_actual_owner_before_new_session_and_never_plays_during_preparation(self):
        seek = section(A, 'func stopForExplicitSeek(', 'func prepareExplicitSeek(')
        self.assertIn('runner.position?.lease == expected.sourceLease', seek)
        self.assertIn('plan.oldStop.quiescent', seek)
        self.assertLess(seek.index('runner.stopForSeek('), seek.index('case .confirmed = stop'))
        self.assertLess(seek.index('case .confirmed = stop'), seek.index('pendingSeek = handoff'))
        prep = section(A, 'func prepareExplicitSeek(', 'func outputDiagnostics(')
        self.assertIn('pendingSeek === handoff', prep)
        self.assertIn('pendingSeek = nil', prep)
        self.assertIn('try await runner.prepare(handoff.plan)', prep)
        self.assertNotIn('startGraphCommit(', prep)

    def test_paused_seek_does_not_inherit_play(self):
        normal = section(A, 'func startGraph(', 'func startSeekGraph(')
        self.assertIn('guard !token.isSeek', normal)
        seek_start = section(A, 'func startSeekGraph(', 'private func startGraphCommit(')
        self.assertIn('issuedSeekPermit == permit', seek_start)
        self.assertIn('permit.environment == environment', seek_start)
        self.assertIn('permit.intentEpoch == intentEpoch', seek_start)
        self.assertLess(seek_start.index('issuedSeekPermit = nil'), seek_start.index('startGraphCommit(token)'))
        self.assertIn('let retained = !wasPaused && playIntent != nil && playIntent == currentPlayIntent', A)
        self.assertIn('token.continuationEpoch == intentEpoch', A)
        self.assertNotIn('userIntendsPlaying: Bool', A)

    def test_native_callbacks_and_backend_admission_are_bound_to_actual_queue_item(self):
        self.assertIn('loadGeneration: track.queue.generation', A)
        self.assertIn('let track: NativeTrackIdentity', A)
        self.assertIn('candidate.player.currentItem === candidate.item', A)
        self.assertIn('return hooks.isCurrent(lease, candidate)', A)
        self.assertIn('item === token.binding.item', A)
        self.assertIn('guard lease.backend == .persistentGraph, dispatcher.acceptsPlaybackEvent', A)
        self.assertIn('try hooks.fenceGapless(lease, previous, next)', A)
        self.assertIn('binding.item.status == .readyToPlay', A)

    def test_start_requires_session_gate_and_native_receipt_before_fresh_position(self):
        start = section(A, 'private func startGraphCommit(', 'private func checkedActive')
        self.assertLess(start.index('try requireAudioSession(.persistentGraph)'), start.index('dispatcher.startPrepared'))
        self.assertIn('r.state == .running && r.nativeStartConfirmed', A)
        self.assertIn('status: .waiting', start)
        self.assertIn('observed.frame > anchor.frame', A)
        self.assertIn('state = .waiting; positionToPublish = nil', A)
        claimed = section(A, 'func start(_ ticket: Owner.Preparation, lease: Owner.Lease) throws {\n            guard active', 'func observeStart(')
        self.assertLess(claimed.index('active = .init'), claimed.index('guard hasPrepared(ticket)'))

    def test_seek_generation_rejects_reuse_across_tail_and_intent_revokes_on_route(self):
        self.assertIn('sourceGeneration > (runner.maximumQueuedSourceGeneration ?? expected.sourceGeneration)', A)
        self.assertIn('Set(plan.requests.map', A)
        self.assertIn('Set(handoff.plan.requests.map', A)
        invalidate = section(A, 'func invalidate(in expected:', 'func refreshStop(')
        self.assertIn('revokeIntent()', invalidate)
        self.assertIn('clearNativePreparation()', invalidate)

    def test_no_production_backend_activation_and_native_cases_present(self):
        self.assertNotIn('SingleOutputPlaybackAdapter(', (P / 'PlaybackEngine.swift').read_text())
        tests = (ROOT / 'SonarTests' / 'SingleOutputPlaybackAdapterTests.swift').read_text()
        for item in ('testRealRunnerAdmissionRefusesActualNonemptyNativeQueue',
                     'testQueueReplacementFencesOldActualRunner',
                     'testExplicitPausedSeekStopsOldGraphRebuildsSilently',
                     'testExplicitPlayingSeekRequiresRetainedCurrentUserIntent',
                     'testRealNativeBridgePendingItemIsNotRunning'):
            self.assertIn(item, tests)


if __name__ == '__main__': unittest.main()
