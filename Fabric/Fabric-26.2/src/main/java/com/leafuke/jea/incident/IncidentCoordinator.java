package com.leafuke.jea.incident;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.anchor.SafeAnchorCoordinator.WriteState;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.OperationFailure;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import net.minecraft.server.MinecraftServer;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class IncidentCoordinator implements AutoCloseable {
    private static final long ANCHOR_WAIT_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final IncidentBackupStrategy strategy;
    private final IncidentFeedback feedback;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final Executor serverExecutor;
    private final Supplier<WriteState> anchorWriteState;
    private final long cooldownNanos;
    private final EnumMap<IncidentType, LinkedHashMap<Object, IncidentSignal>> pending =
            new EnumMap<>(IncidentType.class);
    private Instant firstDetectedAt;
    private long firstDetectedNanos;
    private WriteState waitingForAnchor;
    private boolean closed;
    private Long lastAcceptedAt;
    private Submission active;

    public IncidentCoordinator(
            MinecraftServer server, IncidentBackupStrategy strategy, IncidentFeedback feedback,
            int cooldownSeconds, Supplier<WriteState> anchorWriteState) {
        this(strategy, feedback, cooldownSeconds, Clock.systemUTC(), System::nanoTime, server, anchorWriteState);
    }

    IncidentCoordinator(
            IncidentBackupStrategy strategy, IncidentFeedback feedback, int cooldownSeconds, Clock clock,
            LongSupplier nanoTime, Executor serverExecutor, Supplier<WriteState> anchorWriteState) {
        this.strategy = strategy;
        this.feedback = feedback;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.serverExecutor = serverExecutor;
        this.anchorWriteState = anchorWriteState;
        this.cooldownNanos = TimeUnit.SECONDS.toNanos(cooldownSeconds);
    }

    public void signal(IncidentSignal signal) {
        if (closed) {
            return;
        }
        if (pending.isEmpty()) {
            firstDetectedAt = clock.instant();
            firstDetectedNanos = nanoTime.getAsLong();
            var state = anchorWriteState.get();
            waitingForAnchor = canWaitForAnchor(state) ? state : null;
        }
        Object key = signal.playerId() == null ? signal.type() : signal.playerId();
        pending.computeIfAbsent(signal.type(), ignored -> new LinkedHashMap<>()).put(key, signal);
    }

    public void flush() {
        if (closed) {
            return;
        }
        if (active != null) {
            reportAcceptance(active, null);
        }
        if (pending.isEmpty()) {
            return;
        }
        if (active != null) {
            feedback.suppressedInFlight(takeBatch());
            return;
        }
        if (lastAcceptedAt != null) {
            long sinceAcceptance = firstDetectedNanos - lastAcceptedAt;
            if (sinceAcceptance >= 0 && sinceAcceptance < cooldownNanos) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(cooldownNanos - sinceAcceptance);
                feedback.suppressedCooldown(takeBatch(), remaining);
                return;
            }
        }
        var state = anchorWriteState.get();
        if (canWaitForAnchor(state)) {
            waitingForAnchor = state;
        }
        if (waitingForAnchor != null && nanoTime.getAsLong() - firstDetectedNanos >= ANCHOR_WAIT_NANOS) {
            if (waitingForAnchor == WriteState.CHECKING_RECORD) {
                feedback.anchorRecordWaitExpired(takeBatch());
            } else {
                feedback.anchorWaitExpired(takeBatch());
            }
            return;
        }
        if (state == WriteState.UNCONFIRMED) {
            feedback.anchorUnconfirmed(takeBatch());
            return;
        }
        if (state == WriteState.IDLE) {
            submit(takeBatch());
        }
    }

    private static boolean canWaitForAnchor(WriteState state) {
        return state == WriteState.CHECKING_RECORD || state == WriteState.WRITING;
    }

    private IncidentBatch takeBatch() {
        var signals = new ArrayList<IncidentSignal>();
        for (var byActor : pending.values()) {
            signals.addAll(byActor.values());
        }
        var batch = new IncidentBatch(signals, firstDetectedAt);
        pending.clear();
        waitingForAnchor = null;
        return batch;
    }

    private void submit(IncidentBatch batch) {
        long startedAt = nanoTime.getAsLong();
        final OperationHandle<BackupResult> handle;
        try {
            handle = strategy.submit(batch);
        } catch (RuntimeException error) {
            JustEnoughAccidents.LOGGER.warn("Could not submit JEA incident snapshot {}", batch.comment(), error);
            feedback.submissionFailed(batch, error);
            return;
        }

        var submission = new Submission(batch, handle, startedAt);
        if (!submission.rejectedImmediately) {
            active = submission;
            reportAcceptance(submission, null);
        }
        try {
            handle.completion().whenComplete((result, error) -> {
                try {
                    serverExecutor.execute(() -> finish(submission, result, error));
                } catch (RuntimeException unavailable) {
                    JustEnoughAccidents.LOGGER.debug("Could not deliver JEA incident completion", unavailable);
                }
            });
        } catch (RuntimeException error) {
            finish(submission, null, error);
        }
    }

    private void reportAcceptance(Submission submission, BackupResult result) {
        if (submission.accepted) {
            return;
        }
        var phase = submission.handle.phase();
        boolean acceptedByResult = result != null && switch (result.outcome()) {
            case CREATED, NO_CHANGES, COPIED -> true;
            case CANCELLED -> result.failure().filter(failure ->
                    failure.code() == OperationFailure.Code.BACKEND_CANCELLED).isPresent();
            case FAILED, REJECTED -> false;
        };
        if (phase == OperationPhase.RUNNING || phase == OperationPhase.SUCCEEDED || acceptedByResult) {
            submission.accepted = true;
            lastAcceptedAt = nanoTime.getAsLong();
            feedback.accepted(submission.batch);
            JustEnoughAccidents.LOGGER.info("MineBackup accepted JEA incident snapshot {}: {}",
                    submission.handle.id(), submission.batch.comment());
        }
    }

    private void finish(Submission submission, BackupResult result, Throwable error) {
        if (closed || submission.finished || !submission.rejectedImmediately && active != submission) {
            return;
        }
        submission.finished = true;
        if (active == submission) {
            reportAcceptance(submission, result);
            active = null;
        }
        if (error == null && result == null) {
            error = new IllegalStateException("MineBackup returned no result");
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - submission.startedAt);
        feedback.completed(submission.batch, result, error, elapsedMillis);
        if (error != null) {
            JustEnoughAccidents.LOGGER.warn("JEA incident snapshot {} failed after {} ms",
                    submission.handle.id(), elapsedMillis, error);
        } else {
            JustEnoughAccidents.LOGGER.info("JEA incident snapshot {} finished after {} ms: {}",
                    submission.handle.id(), elapsedMillis, result.outcome());
        }
    }

    public boolean hasPending() {
        return !pending.isEmpty();
    }

    public boolean isInFlight() {
        return active != null;
    }

    @Override
    public void close() {
        closed = true;
        pending.clear();
        active = null;
    }

    private static final class Submission {
        private final IncidentBatch batch;
        private final OperationHandle<BackupResult> handle;
        private final long startedAt;
        private final boolean rejectedImmediately;
        private boolean accepted;
        private boolean finished;

        private Submission(IncidentBatch batch, OperationHandle<BackupResult> handle, long startedAt) {
            this.batch = batch;
            this.handle = handle;
            this.startedAt = startedAt;
            this.rejectedImmediately = handle.phase() == OperationPhase.REJECTED;
        }
    }
}
