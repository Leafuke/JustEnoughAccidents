package com.leafuke.jea.anchor;

import com.leafuke.jea.anchor.SafeAnchorCoordinator.Resolution;
import com.leafuke.jea.anchor.SafeAnchorCoordinator.WriteState;
import com.leafuke.jea.config.JeaConfig;
import com.leafuke.jea.incident.DangerScanState;
import com.leafuke.minebackup.api.v2.BackupDetail;
import com.leafuke.minebackup.api.v2.BackupId;
import com.leafuke.minebackup.api.v2.BackupReference;
import com.leafuke.minebackup.api.v2.BackupRequest;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.BackupView;
import com.leafuke.minebackup.api.v2.BranchRef;
import com.leafuke.minebackup.api.v2.LinkedOperationStatus;
import com.leafuke.minebackup.api.v2.OperationFailure;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SafeAnchorCoordinatorTest {
    private static final Instant START = Instant.parse("2026-08-19T10:00:00Z");
    private static final UUID DOMAIN = UUID.randomUUID();
    private static final BackupView.Branch ACTIVE =
            new BackupView.Branch(new BranchRef(DOMAIN, "source", UUID.randomUUID()), "main");
    private static final DangerScanState SAFE = new DangerScanState(1, false);
    private static final DangerScanState DANGER = new DangerScanState(1, true);

    @TempDir
    Path directory;

    @Test
    void requiresEligiblePlayersAndAFullQuietPeriodAfterAnIncident() {
        var fixture = fixture(30);
        fixture.coordinator.tick(new DangerScanState(0, false), false, false);
        fixture.coordinator.tick(DANGER, false, false);
        fixture.tick();
        fixture.clock.advance(29);
        fixture.coordinator.onIncidentSignal();
        fixture.tick();
        fixture.clock.advance(29);
        fixture.tick();
        assertEquals(0, fixture.operations.catalogs.size());

        fixture.clock.advance(1);
        fixture.tick();
        assertEquals(1, fixture.operations.catalogs.size());
        fixture.completePrewriteCatalogs(catalog(ACTIVE));
        assertEquals(1, fixture.operations.writes.size());
    }

    @Test
    void resamplesTheCatalogAtTheNormalRefreshTimeAndKeepsARecentAnchor() {
        var fixture = fixture(0);
        fixture.tick();
        fixture.operations.completeCatalog(catalog(ACTIVE, anchor("recent", START)));
        fixture.clock.advance(29 * 60);
        fixture.tick();
        assertEquals(1, fixture.operations.catalogs.size());

        fixture.clock.advance(60);
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(ACTIVE));
        assertEquals(1, fixture.operations.writes.size());
    }

    @Test
    void aCatalogReadDoesNotReserveTheWriteSlotOrSurviveNewDangerForMaintenance() {
        var fixture = fixture(0);
        fixture.tick();
        assertEquals(WriteState.IDLE, fixture.coordinator.writeState());
        fixture.coordinator.onIncidentSignal();
        fixture.coordinator.tick(DANGER, true, false);
        fixture.operations.completeCatalog(catalog(ACTIVE));

        assertEquals(0, fixture.operations.writes.size());
    }

    @Test
    void emptyNoChangesWaitsForANewQuietWindowOrTheNormalPeriod() {
        var fixture = fixture(0);
        fixture.startWrite();
        fixture.operations.completeBackup(BackupResult.Outcome.NO_CHANGES, null);
        fixture.operations.completeCatalog(catalog(ACTIVE));

        fixture.clock.advance(29 * 60);
        fixture.tick();
        assertEquals(3, fixture.operations.catalogs.size());
        assertEquals(1, fixture.operations.writes.size());

        fixture.coordinator.onIncidentSignal();
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(ACTIVE));
        assertEquals(2, fixture.operations.writes.size());
    }

    @Test
    void noChangesWithAUsableAnchorSatisfiesTheRefreshInTheCurrentScope() {
        var fixture = fixture(0);
        var old = anchor("old", START.minusSeconds(3600));
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(ACTIVE, old));
        fixture.operations.completeBackup(BackupResult.Outcome.NO_CHANGES, null);
        fixture.operations.completeCatalog(catalog(ACTIVE, old));

        fixture.coordinator.onIncidentSignal();
        fixture.tick();
        fixture.operations.completeCatalog(catalog(ACTIVE, old));
        assertEquals(1, fixture.operations.writes.size());

        fixture.coordinator.onIncidentSignal();
        var other = new BackupView.Branch(new BranchRef(DOMAIN, "source", UUID.randomUUID()), "other");
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(other, old));
        assertEquals(2, fixture.operations.writes.size());
    }

    @Test
    void aCreatedReceiptMustIdentifyTheAvailableAnchor() {
        var fixture = fixture(0);
        var old = anchor("old", START.minusSeconds(3600));
        fixture.startWrite();
        fixture.operations.completeBackup(BackupResult.Outcome.CREATED, "new");
        fixture.operations.completeCatalog(catalog(ACTIVE, old));

        fixture.coordinator.onIncidentSignal();
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(ACTIVE, old));
        assertEquals(2, fixture.operations.writes.size());
    }

    @Test
    void noChangesWithAnExactReceiptCannotUseADifferentOlderAnchor() {
        var fixture = fixture(0);
        var old = anchor("old", START.minusSeconds(3600));
        fixture.startWrite();
        fixture.operations.completeBackup(BackupResult.Outcome.NO_CHANGES, "other-archive");
        fixture.operations.completeCatalog(catalog(ACTIVE, old));

        fixture.coordinator.onIncidentSignal();
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(ACTIVE, old));
        assertEquals(2, fixture.operations.writes.size());
    }

    @Test
    void recoveryReadsWhileAWriteIsActiveAndChecksAnIncidentReceiptAgainstTheScope() {
        var fixture = fixture(0);
        fixture.startWrite();
        var anchor = anchor("safe", START.minusSeconds(1));
        var selected = new AtomicReference<Optional<BackupReference>>();
        fixture.coordinator.lookupRecovery(START, Optional.empty(), selected::set, error -> {
            throw new AssertionError(error);
        });
        fixture.operations.completeCatalog(catalog(ACTIVE, anchor));
        assertEquals(WriteState.WRITING, fixture.coordinator.writeState());
        assertEquals(Optional.of(anchor.reference()), selected.get());

        fixture.coordinator.lookupRecovery(START, Optional.of(BackupId.of("unrelated")), selected::set, error -> {
            throw new AssertionError(error);
        });
        fixture.operations.completeCatalog(catalog(ACTIVE, anchor));
        assertEquals(Optional.empty(), selected.get());
        assertEquals(WriteState.WRITING, fixture.coordinator.writeState());
    }

    @Test
    void afterTimeoutAndReopenOnlyTheOriginalConfirmedBackendOperationCanReleaseTheRecord() throws IOException {
        var fixture = fixture(0);
        fixture.startWrite();
        var operation = fixture.operations.writes.getFirst().id();
        var record = fixture.coordinator.status().record().orElseThrow();
        fixture.clock.advance(30);
        fixture.coordinator.tick(DANGER, false, false);
        assertEquals(WriteState.UNCONFIRMED, fixture.coordinator.writeState());
        assertEquals(new Observation(DOMAIN, operation), fixture.operations.observations.getFirst());
        fixture.coordinator.close();

        var nextOps = new RecordingOperations();
        nextOps.domain = UUID.randomUUID();
        var aliasBase = Files.createDirectory(directory.resolve("other"));
        var next = create(new JeaConfig.SafeAnchor(), fixture.clock, nextOps, aliasBase.resolve("../world"));
        assertEquals(Optional.of(record), next.status().record());
        next.tick(DANGER, false, false);
        assertEquals(new Observation(DOMAIN, operation), nextOps.observations.getFirst());

        fixture.operations.completeBackup(BackupResult.Outcome.NO_CHANGES, null);
        fixture.operations.observationResults.getFirst().complete(terminal(DOMAIN, operation, "source"));
        nextOps.observationResults.getFirst().complete(terminal(nextOps.domain, operation, "source"));
        assertEquals(WriteState.UNCONFIRMED, next.writeState());

        fixture.clock.advance(10);
        next.tick(DANGER, false, false);
        nextOps.observationResults.getLast().complete(terminal(DOMAIN, operation, "different-source"));
        assertEquals(WriteState.UNCONFIRMED, next.writeState());

        fixture.clock.advance(10);
        next.tick(DANGER, false, false);
        nextOps.observationResults.getLast().complete(terminal(DOMAIN, operation, "source", true));
        assertEquals(WriteState.UNCONFIRMED, next.writeState());
        fixture.clock.advance(10);
        next.tick(DANGER, false, false);
        nextOps.observationResults.getLast().complete(terminal(DOMAIN, operation, "source"));
        assertEquals(WriteState.IDLE, next.writeState());
        assertEquals(0, nextOps.writes.size());
    }

    @Test
    void manualResolutionIsSpecificToItsWorldAndRecordAndDoesNotIssueAWrite() throws Exception {
        var fixture = fixture(0);
        fixture.startWrite();
        var record = fixture.coordinator.status().record().orElseThrow();
        assertEquals(Resolution.ACTIVE, resolve(fixture.coordinator, record));
        fixture.operations.writes.getFirst().future.complete(new BackupResult(
                BackupResult.Outcome.FAILED, Optional.empty(), Optional.of(new OperationFailure(
                        OperationFailure.Code.CROSS_PROCESS_STATE_UNCERTAIN, "result_unknown"))));
        var anotherWorld = create(new JeaConfig.SafeAnchor(), fixture.clock, new RecordingOperations(),
                directory.resolve("different-world"));

        assertEquals(Resolution.NO_MATCH, resolve(anotherWorld, record));
        assertEquals(Resolution.NO_MATCH, resolve(fixture.coordinator, UUID.randomUUID()));
        assertEquals(Resolution.CLEARED, resolve(fixture.coordinator, record));
        assertEquals(Resolution.NO_MATCH, resolve(fixture.coordinator, record));
        assertEquals(WriteState.IDLE, fixture.coordinator.writeState());
        assertEquals(1, fixture.operations.writes.size());
        assertNull(journal(directory.resolve("world")).read());
    }

    @Test
    void closingDropsAnOutstandingRestoreLookup() {
        var fixture = fixture(0);
        var selected = new AtomicReference<Optional<BackupReference>>();
        fixture.coordinator.lookupRecovery(START, Optional.empty(), selected::set, error -> {
            throw new AssertionError(error);
        });
        fixture.coordinator.close();
        fixture.operations.completeCatalog(catalog(ACTIVE, anchor("safe", START.minusSeconds(1))));
        assertNull(selected.get());
    }

    @Test
    void aLateCatalogFromAnEarlierBindingDoesNotPublishItsAnchor() {
        var fixture = fixture(0);
        var failure = new AtomicReference<Throwable>();
        fixture.coordinator.lookupRecovery(START, Optional.empty(), result -> {
            throw new AssertionError("Unexpected anchor from earlier source");
        }, failure::set);
        fixture.coordinator.lookupRecovery(START, Optional.empty(), result -> assertTrue(result.isEmpty()), error -> {
            throw new AssertionError(error);
        });

        var newSource = new BackupView.Branch(new BranchRef(DOMAIN, "new-source", UUID.randomUUID()), "main");
        fixture.operations.completeCatalog(catalog(newSource));
        fixture.operations.catalogs.getFirst().complete(catalog(ACTIVE, anchor("safe", START.minusSeconds(1))));
        assertTrue(failure.get() instanceof IllegalStateException);
    }

    @Test
    void aPreparedRecordSurvivesASubmissionInterruptedBeforeTheHandleIsReturned() throws Exception {
        var fixture = fixture(0);
        var world = directory.resolve("world");
        fixture.operations.beforeCreate = () -> {
            try {
                var draft = journal(world).read();
                assertEquals(DOMAIN, draft.domain());
                assertNull(draft.operation());
            } catch (Exception error) {
                throw new AssertionError(error);
            }
            throw new IllegalStateException("interrupted submit");
        };
        fixture.tick();
        fixture.completePrewriteCatalogs(catalog(ACTIVE));
        assertEquals(WriteState.UNCONFIRMED, fixture.coordinator.writeState());
        var record = fixture.coordinator.status().record().orElseThrow();
        assertEquals(record, journal(world).read().id());
        fixture.coordinator.close();

        var nextOps = new RecordingOperations();
        var next = create(new JeaConfig.SafeAnchor(), fixture.clock, nextOps, world);
        assertEquals(Optional.of(record), next.status().record());
        next.tick(DANGER, false, false);
        assertTrue(nextOps.observations.isEmpty());
        assertEquals(Resolution.CLEARED, resolve(next, record));
        assertEquals(0, nextOps.writes.size());
    }

    @Test
    void aNewIncidentCanCancelThePreparedWriteWhileBackgroundRegistrationIsPending() throws Exception {
        var config = new JeaConfig.SafeAnchor();
        config.quietSeconds = 0;
        var clock = new MutableClock();
        var operations = new RecordingOperations();
        var io = new QueuedExecutor();
        var journal = journal(directory.resolve("world"));
        var coordinator = new SafeAnchorCoordinator(config, new JeaConfig.Backup(), clock, clock::nanoTime,
                Runnable::run, operations, journal, io);
        assertEquals(WriteState.CHECKING_RECORD, coordinator.writeState());
        io.runNext();
        coordinator.tick(SAFE, false, false);
        operations.completeCatalog(catalog(ACTIVE));

        assertEquals(WriteState.IDLE, coordinator.writeState());
        coordinator.onIncidentSignal();
        coordinator.tick(DANGER, true, false);
        io.runNext();
        assertNull(journal.read().operation());
        io.runNext();

        assertNull(journal.read());
        assertEquals(0, operations.writes.size());
        assertEquals(WriteState.IDLE, coordinator.writeState());
    }

    @Test
    void rechecksTheActiveBranchAfterPreRegistrationBeforeSubmitting() throws Exception {
        var fixture = fixture(0);
        fixture.tick();
        fixture.operations.completeCatalog(catalog(ACTIVE));
        var other = new BackupView.Branch(new BranchRef(DOMAIN, "source", UUID.randomUUID()), "other");
        fixture.operations.completeCatalog(catalog(other));

        assertEquals(0, fixture.operations.writes.size());
        assertNull(journal(directory.resolve("world")).read());
    }

    @Test
    void aBindingChangeInvalidatesIdenticalEmptyFlatCatalogsBetweenRegistrationAndSubmission() throws Exception {
        var config = new JeaConfig.SafeAnchor();
        config.quietSeconds = 0;
        var clock = new MutableClock();
        var operations = new RecordingOperations();
        var io = new QueuedExecutor();
        var journal = journal(directory.resolve("world"));
        var coordinator = new SafeAnchorCoordinator(config, new JeaConfig.Backup(), clock, clock::nanoTime,
                Runnable::run, operations, journal, io);
        var empty = new BackupView(BackupView.Scope.FLAT, Optional.empty(), Optional.empty(), false, "",
                List.of(), Optional.empty());
        io.runNext();
        coordinator.tick(SAFE, false, false);
        operations.completeCatalog(empty);

        operations.generation = OptionalLong.of(2);
        io.runNext();
        operations.completeCatalog(empty);
        io.runNext();

        assertEquals(0, operations.writes.size());
        assertNull(journal.read());
    }

    @Test
    void anEmptyCatalogWithoutBindingGenerationCannotReserveAWrite() throws Exception {
        var fixture = fixture(0);
        fixture.operations.generation = OptionalLong.empty();
        fixture.tick();
        fixture.operations.completeCatalog(new BackupView(
                BackupView.Scope.FLAT, Optional.empty(), Optional.empty(), false, "", List.of(), Optional.empty()));

        assertEquals(1, fixture.operations.catalogs.size());
        assertEquals(0, fixture.operations.writes.size());
        assertNull(journal(directory.resolve("world")).read());
    }

    @Test
    void aLateTerminalHandleCanClearTheSameUnconfirmedRecord() {
        var fixture = fixture(0);
        fixture.startWrite();
        fixture.clock.advance(30);
        fixture.coordinator.tick(DANGER, false, false);
        assertEquals(WriteState.UNCONFIRMED, fixture.coordinator.writeState());

        fixture.operations.completeBackup(BackupResult.Outcome.NO_CHANGES, null);
        assertEquals(WriteState.IDLE, fixture.coordinator.writeState());
        assertEquals(Optional.empty(), fixture.coordinator.status().record());
    }

    @Test
    void lateCompletionAfterManualResolutionCannotClearTheNextWrite() {
        var fixture = fixture(0);
        fixture.startWrite();
        var old = fixture.operations.writes.getFirst();
        var oldRecord = fixture.coordinator.status().record().orElseThrow();
        fixture.clock.advance(30);
        fixture.coordinator.tick(DANGER, false, false);
        assertEquals(Resolution.CLEARED, resolve(fixture.coordinator, oldRecord));
        fixture.startWrite();
        var newRecord = fixture.coordinator.status().record();

        old.future.complete(new BackupResult(BackupResult.Outcome.NO_CHANGES, Optional.empty(), Optional.empty()));
        fixture.operations.observationResults.getFirst().complete(terminal(DOMAIN, old.id(), "source"));
        assertEquals(newRecord, fixture.coordinator.status().record());
        assertEquals(WriteState.WRITING, fixture.coordinator.writeState());
    }

    private Fixture fixture(int quietSeconds) {
        var config = new JeaConfig.SafeAnchor();
        config.quietSeconds = quietSeconds;
        var clock = new MutableClock();
        var operations = new RecordingOperations();
        return new Fixture(clock, operations, create(config, clock, operations, directory.resolve("world")));
    }

    private SafeAnchorCoordinator create(
            JeaConfig.SafeAnchor config, MutableClock clock, RecordingOperations operations, Path world) {
        return new SafeAnchorCoordinator(config, new JeaConfig.Backup(), clock, clock::nanoTime,
                Runnable::run, operations, journal(world), Runnable::run);
    }

    @Test
    void aWorldThatCannotBeIdentifiedCannotReserveAnAnchorWrite() {
        var missing = new SafeAnchorJournal(directory.resolve("records"), directory.resolve("missing"));
        var record = new SafeAnchorJournal.Pending(UUID.randomUUID(), DOMAIN, null, null);
        assertThrows(IOException.class, () -> missing.prepare(record));
    }

    private SafeAnchorJournal journal(Path world) {
        try {
            return new SafeAnchorJournal(directory.resolve("records"), Files.createDirectories(world));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static BackupView catalog(BackupView.Branch branch, BackupView.Entry... entries) {
        return new BackupView(BackupView.Scope.BRANCH, Optional.of(branch), Optional.of(branch), false, "rev",
                List.of(entries), Optional.empty());
    }

    private static BackupView.Entry anchor(String id, Instant at) {
        var ref = new BackupReference(DOMAIN, "source", BackupId.of(id));
        var detail = new BackupDetail(ref.backupId(), Optional.of(at), Optional.of("[JEA SAFE]"), Optional.empty());
        return new BackupView.Entry(ref, detail, true, true);
    }

    private static LinkedOperationStatus terminal(UUID domain, UUID op, String source) {
        return terminal(domain, op, source, false);
    }

    private static LinkedOperationStatus terminal(UUID domain, UUID op, String source, boolean recoveryPending) {
        return new LinkedOperationStatus(domain, op, Optional.of(new LinkedOperationStatus.Snapshot(
                "backup", source, 1, "finished", Optional.of("succeeded"), Optional.empty(), recoveryPending,
                Optional.empty(), Optional.empty())), Optional.empty());
    }

    private static Resolution resolve(SafeAnchorCoordinator coordinator, UUID record) {
        var reply = new AtomicReference<Resolution>();
        coordinator.resolve(record, reply::set);
        return reply.get();
    }

    private record Fixture(MutableClock clock, RecordingOperations operations, SafeAnchorCoordinator coordinator) {
        void tick() {
            coordinator.tick(SAFE, false, false);
        }

        void startWrite() {
            tick();
            completePrewriteCatalogs(catalog(ACTIVE));
            assertEquals(WriteState.WRITING, coordinator.writeState());
        }

        void completePrewriteCatalogs(BackupView catalog) {
            operations.completeCatalog(catalog);
            operations.completeCatalog(catalog);
        }
    }

    private record Observation(UUID domain, UUID operation) {
    }

    private static final class RecordingOperations implements SafeAnchorCoordinator.Operations {
        private UUID domain = DOMAIN;
        private OptionalLong generation = OptionalLong.of(1);
        private final List<CompletableFuture<BackupView>> catalogs = new ArrayList<>();
        private final List<TestHandle> writes = new ArrayList<>();
        private final List<Observation> observations = new ArrayList<>();
        private final List<CompletableFuture<LinkedOperationStatus>> observationResults = new ArrayList<>();
        private Runnable beforeCreate = () -> { };

        @Override
        public Optional<UUID> linkedDomain() {
            return Optional.of(domain);
        }

        @Override
        public CompletionStage<OptionalLong> bindingGeneration() {
            return CompletableFuture.completedFuture(generation);
        }

        @Override
        public CompletionStage<BackupView> listBackups() {
            var future = new CompletableFuture<BackupView>();
            catalogs.add(future);
            return future;
        }

        @Override
        public OperationHandle<BackupResult> createBackup(BackupRequest request) {
            assertEquals(Optional.of("[JEA SAFE]"), request.comment());
            beforeCreate.run();
            var handle = new TestHandle();
            writes.add(handle);
            return handle;
        }

        @Override
        public CompletionStage<LinkedOperationStatus> observe(UUID domain, UUID operation) {
            observations.add(new Observation(domain, operation));
            var future = new CompletableFuture<LinkedOperationStatus>();
            observationResults.add(future);
            return future;
        }

        void completeCatalog(BackupView view) {
            assertTrue(catalogs.getLast().complete(view));
        }

        void completeBackup(BackupResult.Outcome outcome, String archive) {
            assertTrue(writes.getLast().future.complete(new BackupResult(
                    outcome, Optional.ofNullable(archive).map(BackupId::of), Optional.empty())));
        }
    }

    private static final class QueuedExecutor implements Executor {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override
        public void execute(Runnable task) {
            queue.addLast(task);
        }

        void runNext() {
            queue.removeFirst().run();
        }
    }

    private static final class TestHandle implements OperationHandle<BackupResult> {
        private final UUID id = UUID.randomUUID();
        private final CompletableFuture<BackupResult> future = new CompletableFuture<>();

        @Override public UUID id() { return id; }
        @Override public String callerId() { return "just_enough_accidents.safe_anchor"; }
        @Override public OperationPhase phase() { return OperationPhase.RUNNING; }
        @Override public CompletionStage<BackupResult> completion() { return future; }
    }

    private static final class MutableClock extends Clock {
        private long seconds;

        void advance(long amount) {
            seconds += amount;
        }

        long nanoTime() {
            return TimeUnit.SECONDS.toNanos(seconds);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return START.plusSeconds(seconds); }
    }
}
