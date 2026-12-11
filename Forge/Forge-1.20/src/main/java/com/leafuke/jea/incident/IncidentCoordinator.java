package com.leafuke.jea.incident;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.OperationFailure;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import net.minecraft.server.MinecraftServer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

public final class IncidentCoordinator implements AutoCloseable {
    private final MinecraftServer server;
    private final IncidentBackupStrategy strategy;
    private final IncidentFeedback feedback;
    private final long cooldownNanos;
    private final EnumMap<IncidentType, LinkedHashMap<Object, IncidentSignal>> pending =
            new EnumMap<>(IncidentType.class);
    private Submission active;
    private boolean closed;
    private Long lastAcceptedAt;

    public IncidentCoordinator(
            MinecraftServer server,
            IncidentBackupStrategy strategy,
            IncidentFeedback feedback,
            int cooldownSeconds) {
        this.server = server;
        this.strategy = strategy;
        this.feedback = feedback;
        this.cooldownNanos = TimeUnit.SECONDS.toNanos(cooldownSeconds);
    }

    public void signal(IncidentSignal signal) {
        if (closed) {
            return;
        }
        Object key = signal.playerId() == null ? IncidentType.SCOREBOARD : signal.playerId();
        pending.computeIfAbsent(signal.type(), ignored -> new LinkedHashMap<>())
                .putIfAbsent(key, signal);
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

        var signals = new ArrayList<IncidentSignal>();
        for (var type : IncidentType.values()) {
            var byActor = pending.get(type);
            if (byActor != null) {
                signals.addAll(byActor.values());
            }
        }
        pending.clear();
        var batch = new IncidentBatch(signals);

        if (active != null) {
            JustEnoughAccidents.LOGGER.warn(
                    "Suppressed JEA incident snapshot while another request is in flight: {}",
                    batch.comment());
            feedback.suppressedInFlight(batch);
            return;
        }

        long remainingNanos = lastAcceptedAt == null
                ? 0 : cooldownNanos - (System.nanoTime() - lastAcceptedAt);
        if (remainingNanos > 0) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
            JustEnoughAccidents.LOGGER.info(
                    "Suppressed JEA incident snapshot during cooldown ({} ms remaining): {}",
                    remainingMillis,
                    batch.comment());
            feedback.suppressedCooldown(batch, remainingMillis);
            return;
        }

        submit(batch);
    }

    private void submit(IncidentBatch batch) {
        long startedAt = System.nanoTime();
        final OperationHandle<BackupResult> handle;
        try {
            handle = strategy.submit(batch);
        } catch (RuntimeException ex) {
            JustEnoughAccidents.LOGGER.error(
                    "Could not submit JEA incident snapshot: {}",
                    batch.comment(),
                    ex);
            feedback.submissionFailed(batch, ex);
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
                    server.execute(() -> finish(submission, result, error));
                } catch (RuntimeException unavailable) {
                    JustEnoughAccidents.LOGGER.warn("Could not deliver JEA backup completion on the server thread",
                            unavailable);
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
            lastAcceptedAt = System.nanoTime();
            JustEnoughAccidents.LOGGER.info("MineBackup accepted JEA incident snapshot {}: {}",
                    submission.handle.id(), submission.batch.comment());
            feedback.accepted(submission.batch);
        }
    }

    private void finish(Submission submission, BackupResult result, Throwable throwable) {
        if (closed || submission.finished || (!submission.rejectedImmediately && active != submission)) {
            return;
        }

        submission.finished = true;
        if (active == submission) {
            reportAcceptance(submission, result);
            active = null;
        }
        if (throwable == null && result == null) {
            throwable = new IllegalStateException("MineBackup returned no result");
        }
        var batch = submission.batch;
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - submission.startedAt).toMillis();
        feedback.completed(batch, result, throwable, elapsedMillis);
        if (throwable != null) {
            JustEnoughAccidents.LOGGER.error(
                    "JEA incident snapshot completed exceptionally after {} ms: {}",
                    elapsedMillis,
                    batch.comment(),
                    throwable);
            return;
        }

        String failure = result.failure()
                .map(value -> value.code() + ": " + value.message())
                .orElse("");
        if (result.outcome() == BackupResult.Outcome.CREATED
                || result.outcome() == BackupResult.Outcome.NO_CHANGES
                || result.outcome() == BackupResult.Outcome.COPIED) {
            JustEnoughAccidents.LOGGER.info(
                    "JEA incident snapshot finished after {} ms: outcome={}, file={}, incidents={}",
                    elapsedMillis,
                    result.outcome(),
                    result.backupId().map(value -> value.value()).orElse(""),
                    batch.comment());
        } else {
            JustEnoughAccidents.LOGGER.warn(
                    "JEA incident snapshot finished after {} ms: outcome={}, failure={}, incidents={}",
                    elapsedMillis,
                    result.outcome(),
                    failure,
                    batch.comment());
        }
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
