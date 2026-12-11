package com.leafuke.jea.incident;

import com.leafuke.jea.anchor.SafeAnchorCoordinator.WriteState;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncidentCoordinatorTest {
    private static final Instant START = Instant.parse("2026-08-19T04:00:00Z");

    @Test
    void waitsForAnAnchorWriteAndMergesIntoOneBatchWithItsFirstDetectionTime() {
        var fixture = fixture(0);
        fixture.anchor.set(WriteState.WRITING);
        UUID player = UUID.randomUUID();
        fixture.coordinator.signal(new IncidentSignal(IncidentType.LAVA, player, "Alex", "nether", "old"));
        fixture.coordinator.flush();
        assertTrue(fixture.coordinator.hasPending());
        assertEquals(0, fixture.strategy.handles.size());

        fixture.advance(1);
        fixture.coordinator.signal(new IncidentSignal(IncidentType.LAVA, player, "Alex", "overworld", "new"));
        fixture.coordinator.signal(new IncidentSignal(IncidentType.LOW_HEALTH, player, "Alex"));
        fixture.anchor.set(WriteState.IDLE);
        fixture.coordinator.flush();

        assertEquals(1, fixture.strategy.handles.size());
        assertFalse(fixture.coordinator.hasPending());
        assertEquals(START, fixture.strategy.lastBatch.detectedAt());
        assertEquals(2, fixture.strategy.lastBatch.signals().size());
        assertEquals("new", fixture.strategy.lastBatch.signals().stream()
                .filter(signal -> signal.type() == IncidentType.LAVA).findFirst().orElseThrow().sourceKey());
    }

    @Test
    void expiresOneBatchAtTwoSecondsEvenWhenTheNextTickFindsTheWriteFinished() {
        var fixture = fixture(0);
        fixture.anchor.set(WriteState.WRITING);
        fixture.trigger();
        fixture.advance(2);
        fixture.anchor.set(WriteState.IDLE);
        fixture.coordinator.flush();
        fixture.coordinator.flush();

        assertFalse(fixture.coordinator.hasPending());
        assertEquals(0, fixture.strategy.handles.size());
        assertEquals(List.of("expired"), fixture.feedback.events);
    }

    @Test
    void unconfirmedAnchorOperationSuppressesWithoutKeepingAPendingIncident() {
        var fixture = fixture(0);
        fixture.anchor.set(WriteState.UNCONFIRMED);
        fixture.trigger();
        assertFalse(fixture.coordinator.hasPending());
        assertEquals(0, fixture.strategy.handles.size());
        assertEquals(List.of("unconfirmed"), fixture.feedback.events);
    }

    @Test
    void firstIncidentWaitsForTheSavedRecordCheckAndSubmitsWhenTheWorldIsClear() {
        var fixture = fixture(0);
        fixture.anchor.set(WriteState.CHECKING_RECORD);
        fixture.trigger();
        assertTrue(fixture.coordinator.hasPending());
        assertEquals(0, fixture.strategy.handles.size());

        fixture.advance(1);
        fixture.anchor.set(WriteState.IDLE);
        fixture.coordinator.flush();
        assertEquals(1, fixture.strategy.handles.size());
        assertEquals(START, fixture.strategy.lastBatch.detectedAt());
    }

    @Test
    void startupRecordCheckCannotHoldAnIncidentBeyondTwoSeconds() {
        var fixture = fixture(0);
        fixture.anchor.set(WriteState.CHECKING_RECORD);
        fixture.trigger();
        fixture.advance(2);
        fixture.coordinator.flush();

        assertFalse(fixture.coordinator.hasPending());
        assertEquals(0, fixture.strategy.handles.size());
        assertEquals(List.of("record check expired"), fixture.feedback.events);
    }

    @Test
    void neitherImmediateRejectionNorBackendRejectionDuringSubmissionStartsCooldown() {
        assertRejectedWithoutCooldown(OperationPhase.REJECTED);
        assertRejectedWithoutCooldown(OperationPhase.SUBMITTING);
    }

    @Test
    void acceptedSubmissionStartsCooldownAfterTheHandleHasCompleted() {
        var fixture = fixture(60);
        fixture.trigger();
        fixture.strategy.finish(BackupResult.Outcome.NO_CHANGES, OperationPhase.SUCCEEDED);
        fixture.advance(1);
        fixture.trigger();

        assertFalse(fixture.coordinator.isInFlight());
        assertEquals(1, fixture.strategy.handles.size());
        assertEquals(List.of("accepted", "completed", "cooldown"), fixture.feedback.events);
    }

    @Test
    void usesTheDetectionTimeEvenIfTheCooldownExpiresBeforeFlush() {
        var fixture = fixture(60);
        fixture.trigger();
        fixture.strategy.finish(BackupResult.Outcome.NO_CHANGES, OperationPhase.SUCCEEDED);
        fixture.advance(59);
        fixture.anchor.set(WriteState.WRITING);
        fixture.coordinator.signal(IncidentSignal.global(IncidentType.SCOREBOARD));
        fixture.advance(1);
        fixture.coordinator.flush();
        assertEquals(List.of("accepted", "completed", "cooldown"), fixture.feedback.events);
        assertFalse(fixture.coordinator.hasPending());

        fixture.anchor.set(WriteState.IDLE);
        fixture.trigger();
        assertEquals(2, fixture.strategy.handles.size());
    }

    @Test
    void asynchronousAcceptanceStartsCooldownWhenTheHandleBecomesRunning() {
        var fixture = fixture(60);
        fixture.strategy.phase = OperationPhase.SUBMITTING;
        fixture.trigger();
        assertEquals(List.of(), fixture.feedback.events);

        fixture.advance(10);
        fixture.strategy.handles.getLast().phase = OperationPhase.RUNNING;
        fixture.coordinator.flush();
        fixture.strategy.finish(BackupResult.Outcome.NO_CHANGES, OperationPhase.SUCCEEDED);
        fixture.advance(59);
        fixture.trigger();
        assertEquals(List.of("accepted", "completed", "cooldown"), fixture.feedback.events);
    }

    @Test
    void closingDiscardsLateResultsAndPendingBatches() {
        var fixture = fixture(60);
        fixture.trigger();
        fixture.coordinator.close();
        fixture.strategy.finish(BackupResult.Outcome.NO_CHANGES, OperationPhase.SUCCEEDED);
        fixture.trigger();

        assertEquals(List.of("accepted"), fixture.feedback.events);
        assertFalse(fixture.coordinator.hasPending());
        assertFalse(fixture.coordinator.isInFlight());
    }

    private static void assertRejectedWithoutCooldown(OperationPhase initial) {
        var fixture = fixture(60);
        fixture.strategy.phase = initial;
        fixture.trigger();
        fixture.strategy.finish(BackupResult.Outcome.REJECTED, OperationPhase.REJECTED);
        fixture.coordinator.flush();
        assertEquals(1, fixture.strategy.handles.size());
        assertFalse(fixture.coordinator.isInFlight());

        fixture.strategy.phase = OperationPhase.RUNNING;
        fixture.trigger();
        assertEquals(2, fixture.strategy.handles.size());
        assertEquals(List.of("completed", "accepted"), fixture.feedback.events);
    }

    private static Fixture fixture(int cooldownSeconds) {
        var anchor = new AtomicReference<>(WriteState.IDLE);
        var strategy = new RecordingStrategy();
        var feedback = new RecordingFeedback();
        var seconds = new AtomicLong();
        var clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return START.plusSeconds(seconds.get()); }
        };
        var coordinator = new IncidentCoordinator(strategy, feedback, cooldownSeconds, clock,
                () -> TimeUnit.SECONDS.toNanos(seconds.get()), Runnable::run, anchor::get);
        return new Fixture(anchor, strategy, feedback, seconds, coordinator);
    }

    private record Fixture(AtomicReference<WriteState> anchor, RecordingStrategy strategy, RecordingFeedback feedback,
                           AtomicLong seconds, IncidentCoordinator coordinator) {
        void advance(long amount) {
            seconds.addAndGet(amount);
        }

        void trigger() {
            coordinator.signal(IncidentSignal.global(IncidentType.SCOREBOARD));
            coordinator.flush();
        }
    }

    private static final class RecordingStrategy implements IncidentBackupStrategy {
        private final List<TestHandle> handles = new ArrayList<>();
        private OperationPhase phase = OperationPhase.RUNNING;
        private IncidentBatch lastBatch;

        @Override
        public OperationHandle<BackupResult> submit(IncidentBatch batch) {
            lastBatch = batch;
            var handle = new TestHandle(phase);
            handles.add(handle);
            return handle;
        }

        void finish(BackupResult.Outcome outcome, OperationPhase terminal) {
            var handle = handles.getLast();
            handle.phase = terminal;
            assertTrue(handle.future.complete(new BackupResult(outcome, Optional.empty(), Optional.empty())));
        }
    }

    private static final class TestHandle implements OperationHandle<BackupResult> {
        private final UUID id = UUID.randomUUID();
        private final CompletableFuture<BackupResult> future = new CompletableFuture<>();
        private OperationPhase phase;

        private TestHandle(OperationPhase phase) {
            this.phase = phase;
        }

        @Override public UUID id() { return id; }
        @Override public String callerId() { return "jea.incident"; }
        @Override public OperationPhase phase() { return phase; }
        @Override public CompletionStage<BackupResult> completion() { return future; }
    }

    private static final class RecordingFeedback implements IncidentFeedback {
        private final List<String> events = new ArrayList<>();

        @Override public void suppressedInFlight(IncidentBatch batch) { events.add("in flight"); }
        @Override public void suppressedCooldown(IncidentBatch batch, long remainingMillis) { events.add("cooldown"); }
        @Override public void anchorWaitExpired(IncidentBatch batch) { events.add("expired"); }
        @Override public void anchorRecordWaitExpired(IncidentBatch batch) { events.add("record check expired"); }
        @Override public void anchorUnconfirmed(IncidentBatch batch) { events.add("unconfirmed"); }
        @Override public void submissionFailed(IncidentBatch batch, Throwable throwable) { events.add("submit failed"); }
        @Override public void accepted(IncidentBatch batch) { events.add("accepted"); }
        @Override public void completed(IncidentBatch batch, BackupResult result, Throwable throwable, long elapsedMillis) {
            events.add("completed");
        }
    }
}
