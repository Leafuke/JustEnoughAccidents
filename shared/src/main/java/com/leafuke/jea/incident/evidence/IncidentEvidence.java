package com.leafuke.jea.incident.evidence;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.incident.IncidentBackupStrategy;
import com.leafuke.jea.incident.IncidentBatch;
import com.leafuke.jea.incident.IncidentSignal;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class IncidentEvidence implements AutoCloseable {
    private static final int VERIFY_INTERVAL_TICKS = 20;
    private static final ExecutorService FILES = createFileExecutor();

    private final UUID sessionId = UUID.randomUUID();
    private final Executor serverExecutor;
    private final Executor fileExecutor;
    private final Supplier<IncidentEvidenceSavedData> savedDataSupplier;
    private final CompletableFuture<IncidentEvidenceJournal> journal;
    private final Map<UUID, FirstScan> firstScans = new HashMap<>();
    private final ArrayDeque<IncidentEvidenceJournal.Receipt> waiting = new ArrayDeque<>();
    private IncidentEvidenceSavedData savedData;
    private IncidentMarker restoredMarker;
    private Boolean restoredConfirmed;
    private Attempt active;
    private long generation;
    private int verificationDelay;
    private CompletableFuture<Long> pendingVerification;
    private boolean initialized;
    private boolean closed;

    public IncidentEvidence(MinecraftServer server) {
        this(server, FILES, server.getWorldPath(LevelResource.ROOT), IncidentEvidenceSavedData.configDirectory(),
                () -> IncidentEvidenceSavedData.open(server));
    }

    IncidentEvidence(Executor serverExecutor, Executor fileExecutor, Path world, Path config,
                     Supplier<IncidentEvidenceSavedData> savedDataSupplier) {
        this.serverExecutor = serverExecutor;
        this.fileExecutor = fileExecutor;
        this.savedDataSupplier = savedDataSupplier;
        this.journal = background(() -> {
            try {
                return IncidentEvidenceJournal.open(world, config);
            } catch (IOException | RuntimeException exception) {
                JustEnoughAccidents.LOGGER.debug("Could not open JEA evidence for {}", world, exception);
                return null;
            }
        }, null);
    }

    public boolean suppress(IncidentSignal signal) {
        if (closed) {
            return false;
        }
        var key = IncidentMarker.Key.from(signal).orElse(null);
        if (key == null || !initialize()) {
            return false;
        }
        FirstScan scan = firstScans.get(key.playerId());
        if (scan == null) {
            return false;
        }
        // An asynchronously loaded journal cannot change the result halfway through a player's first scan.
        if (scan.confirmed == null) {
            scan.confirmed = confirmsRestoredMarker();
        }
        return scan.confirmed && scan.remaining.remove(key);
    }

    public void sampled(UUID playerId) {
        if (!closed && initialize()) {
            firstScans.remove(playerId);
        }
    }

    public IncidentBackupStrategy recording(IncidentBackupStrategy delegate, Predicate<IncidentSignal> stillActive) {
        return batch -> submit(delegate, stillActive, batch);
    }

    private OperationHandle<BackupResult> submit(IncidentBackupStrategy delegate, Predicate<IncidentSignal> stillActive,
                                                 IncidentBatch batch) {
        if (closed || !initialize()) {
            return delegate.submit(batch);
        }
        finishSettledAttempt();
        if (active != null) {
            return delegate.submit(batch);
        }
        List<IncidentMarker.Key> entries = batch.signals().stream()
                .flatMap(signal -> IncidentMarker.Key.from(signal).filter(key -> stillActive.test(signal)).stream())
                .distinct()
                .toList();
        if (entries.isEmpty()) {
            return delegate.submit(batch);
        }

        var attempt = new Attempt(++generation, new IncidentMarker(UUID.randomUUID(), entries));
        active = attempt;
        savedData.setState(savedData.state().withMarker(attempt.marker));
        try {
            var handle = Objects.requireNonNull(delegate.submit(batch));
            if (handle.phase() == OperationPhase.REJECTED) {
                finish(attempt, null);
            } else {
                var completion = handle.completion();
                attempt.completion = completionView(completion);
                completion.whenComplete((result, failure) -> {
                    try {
                        serverExecutor.execute(() -> finish(attempt, failure == null ? result : null));
                    } catch (RuntimeException exception) {
                        JustEnoughAccidents.LOGGER.debug("Could not deliver JEA evidence completion", exception);
                    }
                });
            }
            return handle;
        } catch (RuntimeException | Error failure) {
            finish(attempt, null);
            throw failure;
        }
    }

    public void tick() {
        if (closed || !initialize()) {
            return;
        }
        finishSettledAttempt();
        if (pendingVerification != null) {
            if (!pendingVerification.isDone()) {
                return;
            }
            long through = pendingVerification.getNow(0L);
            waiting.removeIf(receipt -> receipt.generation() <= through);
            pendingVerification = null;
        }
        if (waiting.isEmpty() || savedData.isDirty()) {
            return;
        }
        if (verificationDelay > 0) {
            verificationDelay--;
            return;
        }
        verificationDelay = VERIFY_INTERVAL_TICKS;
        pendingVerification = verify(List.copyOf(waiting));
    }

    @Override
    public void close() {
        if (active != null) {
            finish(active, null);
        }
        closed = true;
        firstScans.clear();
    }

    public void afterStop() {
        if (closed && !waiting.isEmpty()) {
            // The server's normal shutdown may be the first save since an incident completed.
            verify(List.copyOf(waiting));
            waiting.clear();
        }
    }

    private boolean initialize() {
        if (!initialized) {
            initialized = true;
            try {
                savedData = savedDataSupplier.get();
                var state = savedData.state();
                if (state.equals(IncidentEvidenceState.EMPTY)) {
                    savedData.setDirty(false);
                }
                restoredMarker = state.marker().orElse(null);
                if (restoredMarker != null) {
                    for (IncidentMarker.Key entry : restoredMarker.entries()) {
                        firstScans.computeIfAbsent(entry.playerId(), ignored -> new FirstScan()).remaining.add(entry);
                    }
                    savedData.setState(state.withoutMarker());
                }
            } catch (RuntimeException | LinkageError exception) {
                savedData = null;
                JustEnoughAccidents.LOGGER.warn("Could not initialize JEA incident evidence", exception);
            }
        }
        return savedData != null;
    }

    private boolean confirmsRestoredMarker() {
        if (restoredConfirmed == null && journal.isDone()) {
            var opened = journal.getNow(null);
            restoredConfirmed = opened != null && opened.confirms(restoredMarker);
        }
        return Boolean.TRUE.equals(restoredConfirmed);
    }

    private void finishSettledAttempt() {
        var attempt = active;
        // The coordinator can see the same handle's completion before our server-thread callback runs.
        if (attempt != null && attempt.completion != null && attempt.completion.isDone()) {
            var completed = attempt.completion;
            finish(attempt, completed.isCompletedExceptionally() ? null : completed.getNow(null));
        }
    }

    private static CompletableFuture<BackupResult> completionView(CompletionStage<BackupResult> completion) {
        try {
            return completion.toCompletableFuture();
        } catch (UnsupportedOperationException exception) {
            return null;
        }
    }

    private void finish(Attempt attempt, BackupResult result) {
        if (closed || active != attempt) {
            return;
        }
        active = null;
        // A completion only clears this session's in-memory marker. Receipt eligibility needs a later disk read.
        savedData.setState(IncidentEvidenceState.cleaned(sessionId, attempt.generation));
        if (result != null && result.outcome() == BackupResult.Outcome.CREATED && result.failure().isEmpty()) {
            result.backupId().ifPresent(id -> {
                waiting.addLast(new IncidentEvidenceJournal.Receipt(attempt.generation, attempt.marker, id));
                if (waiting.size() > IncidentEvidenceJournal.MAX_RECEIPTS) {
                    waiting.removeFirst();
                }
            });
        }
    }

    private CompletableFuture<Long> verify(List<IncidentEvidenceJournal.Receipt> receipts) {
        // Queue verification before a subsequently opened world's journal read, even when this read is pending.
        return background(() -> {
            var opened = journal.join();
            if (opened == null) {
                return 0L;
            }
            try {
                var cleanup = IncidentEvidenceSavedData.readCleanup(opened.world()).orElse(null);
                if (cleanup != null && sessionId.equals(cleanup.session())) {
                    opened.append(receipts.stream().filter(receipt -> receipt.generation() <= cleanup.through()).toList());
                    return cleanup.through();
                }
            } catch (IOException | RuntimeException exception) {
                JustEnoughAccidents.LOGGER.debug("Could not confirm cleaned JEA evidence for {}", opened.world(), exception);
            }
            return 0L;
        }, 0L);
    }

    private <T> CompletableFuture<T> background(Supplier<T> work, T fallback) {
        try {
            return CompletableFuture.supplyAsync(work, fileExecutor);
        } catch (RejectedExecutionException exception) {
            return CompletableFuture.completedFuture(fallback);
        }
    }

    private static ExecutorService createFileExecutor() {
        var executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "JEA incident evidence");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(
                    () -> finishFileWork(executor, 2, TimeUnit.SECONDS), "JEA evidence shutdown"));
        } catch (IllegalStateException stopping) {
            executor.shutdown();
        }
        return executor;
    }

    static boolean finishFileWork(ExecutorService executor, long timeout, TimeUnit unit) {
        executor.shutdown();
        try {
            return executor.awaitTermination(timeout, unit);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static final class FirstScan {
        private final HashSet<IncidentMarker.Key> remaining = new HashSet<>();
        private Boolean confirmed;
    }

    private static final class Attempt {
        private final long generation;
        private final IncidentMarker marker;
        private CompletableFuture<BackupResult> completion;

        private Attempt(long generation, IncidentMarker marker) {
            this.generation = generation;
            this.marker = marker;
        }
    }
}
