package com.leafuke.jea.anchor;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.config.JeaConfig;
import com.leafuke.jea.incident.CreateNowBackupStrategy;
import com.leafuke.jea.incident.DangerScanState;
import com.leafuke.minebackup.api.v2.BackendCapabilitiesRequest;
import com.leafuke.minebackup.api.v2.BackendCapabilitiesResult;
import com.leafuke.minebackup.api.v2.BackupId;
import com.leafuke.minebackup.api.v2.BackupReference;
import com.leafuke.minebackup.api.v2.BackupRequest;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.BackupView;
import com.leafuke.minebackup.api.v2.LinkedOperationStatus;
import com.leafuke.minebackup.api.v2.MineBackupApi;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class SafeAnchorCoordinator implements AutoCloseable {
    private static final String CALLER_ID = JustEnoughAccidents.MOD_ID + ".safe_anchor";
    private static final Duration RETRY_BACKOFF = Duration.ofSeconds(10);
    private static final long FOREGROUND_WAIT = Duration.ofSeconds(30).toNanos();
    private static final long READ_TIMEOUT_SECONDS = 5;
    private static final Executor JOURNAL_EXECUTOR = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("JEA safe-anchor journal").factory());

    private final JeaConfig.SafeAnchor config;
    private final JeaConfig.Backup backupConfig;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final Executor serverExecutor;
    private final Operations operations;
    private final SafeAnchorJournal journal;
    private final Executor journalExecutor;
    private final Set<UUID> notifiedPlayers = new HashSet<>();

    private Instant quietSince;
    private long quietWindow;
    private long checkedWindow = -1;
    private Instant nextCheckAt;
    private Instant retryAfter;
    private boolean maintenanceAllowed;
    private CatalogCheck catalogCheck;
    private Satisfaction lastSatisfied;
    private PreparedWrite preparing;
    private WriteAttempt write;
    private SafeAnchorJournal.Pending pending;
    private SafeAnchorJournal.Pending observing;
    private SafeAnchorJournal.Pending clearing;
    private UUID announced;
    private long nextObservation;
    private long catalogSequence;
    private long latestCatalogResult;
    private boolean journalLoading;
    private boolean accountedFor;
    private boolean storageUnavailable;
    private boolean closed;

    public SafeAnchorCoordinator(
            JeaConfig.SafeAnchor config, JeaConfig.Backup backupConfig, Executor serverExecutor, Path worldRoot) {
        this(config, backupConfig, Clock.systemDefaultZone(), System::nanoTime, serverExecutor, new ApiOperations(),
                new SafeAnchorJournal(FabricLoader.getInstance().getConfigDir()
                        .resolve("just-enough-accidents").resolve("pending-anchors"), worldRoot), JOURNAL_EXECUTOR);
    }

    SafeAnchorCoordinator(
            JeaConfig.SafeAnchor config, JeaConfig.Backup backupConfig, Clock clock, LongSupplier nanoTime,
            Executor serverExecutor, Operations operations, SafeAnchorJournal journal, Executor journalExecutor) {
        this.config = config;
        this.backupConfig = backupConfig;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.serverExecutor = serverExecutor;
        this.operations = operations;
        this.journal = journal;
        this.journalExecutor = journalExecutor;
        nextObservation = nanoTime.getAsLong();
        loadJournal();
    }

    public void onIncidentSignal() {
        quietSince = null;
        maintenanceAllowed = false;
    }

    public void tick(DangerScanState scanState, boolean incidentPending, boolean incidentInFlight) {
        if (closed) {
            return;
        }
        long nowNanos = nanoTime.getAsLong();
        if (foregroundWrite() && nowNanos - write.deadline >= 0) {
            markUnconfirmed("the foreground wait expired");
        }
        if (pending != null && pending.operation() != null && !foregroundWrite() && clearing == null
                && observing == null && nowNanos - nextObservation >= 0) {
            observePending(nowNanos);
        }
        if (!enabled()) {
            return;
        }

        Instant now = clock.instant();
        if (!scanState.isQuiet()) {
            onIncidentSignal();
            return;
        }
        if (quietSince == null) {
            quietSince = now;
            quietWindow++;
        }
        maintenanceAllowed = !incidentPending && !incidentInFlight
                && !now.isBefore(quietSince.plusSeconds(config.quietSeconds));
        if (!maintenanceAllowed || writeState() != WriteState.IDLE || pending != null
                || preparing != null || catalogCheck != null
                || retryAfter != null && now.isBefore(retryAfter)
                || checkedWindow == quietWindow && nextCheckAt != null && now.isBefore(nextCheckAt)) {
            return;
        }
        checkCatalog(new CatalogCheck(quietWindow, null, null));
    }

    public boolean enabled() {
        return config.enabled;
    }

    public enum WriteState { IDLE, CHECKING_RECORD, WRITING, UNCONFIRMED }

    public WriteState writeState() {
        if (foregroundWrite()) {
            return WriteState.WRITING;
        }
        if (journalLoading) {
            return WriteState.CHECKING_RECORD;
        }
        return !accountedFor && (pending != null || storageUnavailable)
                ? WriteState.UNCONFIRMED : WriteState.IDLE;
    }

    private boolean foregroundWrite() {
        return write != null && write.foreground;
    }

    public record Status(WriteState state, Optional<UUID> record, boolean storageUnavailable) {
    }

    public Status status() {
        return new Status(writeState(), Optional.ofNullable(pending).map(SafeAnchorJournal.Pending::id),
                storageUnavailable);
    }

    public Optional<UUID> takeUnconfirmedNotice() {
        if (writeState() != WriteState.UNCONFIRMED || pending == null || pending.id().equals(announced)) {
            return Optional.empty();
        }
        announced = pending.id();
        return Optional.of(announced);
    }

    public Optional<UUID> unconfirmedNoticeFor(UUID player) {
        if (writeState() != WriteState.UNCONFIRMED || pending == null || !notifiedPlayers.add(player)) {
            return Optional.empty();
        }
        return Optional.of(pending.id());
    }

    public enum Resolution { CLEARED, NO_MATCH, ACTIVE, STORAGE_UNAVAILABLE }

    public boolean resolve(UUID record, Consumer<Resolution> reply) {
        if (closed || pending == null || !pending.id().equals(record)) {
            reply.accept(Resolution.NO_MATCH);
            return false;
        }
        if (foregroundWrite() || clearing != null) {
            reply.accept(Resolution.ACTIVE);
            return false;
        }
        clearPending(pending, false, cleared -> {
            if (cleared) {
                resetMaintenance();
            }
            reply.accept(cleared ? Resolution.CLEARED : Resolution.STORAGE_UNAVAILABLE);
        });
        return true;
    }

    public void lookupRecovery(
            Instant incidentAt, Optional<BackupId> incidentArchive,
            Consumer<Optional<BackupReference>> onSuccess, Consumer<Throwable> onFailure) {
        if (closed || !enabled()) {
            return;
        }
        readCatalog((catalog, error) -> {
            if (error != null) {
                onFailure.accept(error);
            } else if (incidentArchive.isPresent() && !catalog.ready().contains(incidentArchive.orElseThrow())) {
                onSuccess.accept(Optional.empty());
            } else {
                onSuccess.accept(catalog.latestBefore(incidentAt).map(SafeAnchorSelector.Anchor::reference));
            }
        });
    }

    private void checkCatalog(CatalogCheck check) {
        catalogCheck = check;
        readCatalog((catalog, error) -> finishCatalog(check, catalog, error));
    }

    private void finishCatalog(CatalogCheck check, SafeAnchorSelector.Catalog catalog, Throwable error) {
        if (catalogCheck != check) {
            return;
        }
        catalogCheck = null;
        if (error != null) {
            lastSatisfied = null;
            retry("catalog", error.toString());
            return;
        }
        Instant now = clock.instant();
        if (check.result() != null) {
            verifyRefresh(check, catalog, now);
            return;
        }
        if (!maintenanceAllowed || check.quietWindow() != quietWindow || writeState() != WriteState.IDLE) {
            return;
        }

        checkedWindow = quietWindow;
        retryAfter = null;
        var latest = catalog.latestAt(now, Optional.empty());
        Instant satisfiedAt = latest.map(SafeAnchorSelector.Anchor::createdAt).orElse(null);
        if (lastSatisfied != null) {
            if (!lastSatisfied.scope().equals(catalog.scope())
                    || catalog.latestAt(now, Optional.of(lastSatisfied.anchor())).isEmpty()) {
                lastSatisfied = null;
            } else if (satisfiedAt == null || lastSatisfied.at().isAfter(satisfiedAt)) {
                satisfiedAt = lastSatisfied.at();
            }
        }
        if (satisfiedAt != null) {
            nextCheckAt = satisfiedAt.plus(Duration.ofMinutes(config.refreshMinutes));
            if (now.isBefore(nextCheckAt)) {
                return;
            }
        }
        prepareAnchor(catalog);
    }

    private void verifyRefresh(CatalogCheck check, SafeAnchorSelector.Catalog catalog, Instant now) {
        boolean created = check.result().outcome() == BackupResult.Outcome.CREATED;
        var exact = check.result().backupId();
        var usable = catalog.latestAt(now, exact);
        nextCheckAt = now.plus(Duration.ofMinutes(config.refreshMinutes));
        retryAfter = null;
        lastSatisfied = null;
        if ((!created || exact.isPresent()) && usable.isPresent()
                && check.origin().matchesWrite(catalog.scope(), created && exact.isPresent())) {
            var anchor = usable.orElseThrow();
            lastSatisfied = new Satisfaction(catalog.scope(), anchor.reference().backupId(), now);
            JustEnoughAccidents.LOGGER.info("JEA safe anchor refresh verified: outcome={}", check.result().outcome());
        }
    }

    private void loadJournal() {
        journalLoading = true;
        onJournal(journal::read, (record, error) -> {
            journalLoading = false;
            storageUnavailable = error != null;
            if (error != null) {
                JustEnoughAccidents.LOGGER.error("Could not load the JEA safe anchor operation record", error);
            } else {
                pending = record;
                nextObservation = nanoTime.getAsLong();
            }
        });
    }

    private void prepareAnchor(SafeAnchorSelector.Catalog origin) {
        var scope = origin.scope();
        var reservation = new SafeAnchorJournal.Pending(UUID.randomUUID(), scope.domain(), null,
                scope.target().orElse(null));
        var preparation = new PreparedWrite(scope, origin.revision(), quietWindow, reservation);
        preparing = preparation;
        onJournal(() -> journal.prepare(reservation), (reserved, error) -> {
            if (preparing != preparation) {
                return;
            }
            if (error != null) {
                retry("operation record", error.toString());
                cancelPreparation(preparation);
            } else if (!reserved) {
                preparing = null;
                loadJournal();
            } else if (!canSubmit(preparation)) {
                cancelPreparation(preparation);
            } else {
                recheckPreparedScope(preparation);
            }
        });
    }

    private boolean canSubmit(PreparedWrite preparation) {
        return preparing == preparation && maintenanceAllowed && quietWindow == preparation.quietWindow()
                && pending == null && writeState() == WriteState.IDLE;
    }

    private void recheckPreparedScope(PreparedWrite preparation) {
        readCatalog((catalog, error) -> {
            if (preparing != preparation) {
                return;
            }
            if (error != null) {
                retry("catalog", error.toString());
                cancelPreparation(preparation);
            } else if (!canSubmit(preparation) || !preparation.scope().equals(catalog.scope())
                    || !preparation.revision().equals(catalog.revision())) {
                cancelPreparation(preparation);
            } else {
                createAnchor(preparation);
            }
        });
    }

    private void cancelPreparation(PreparedWrite preparation) {
        if (retryAfter == null) {
            nextCheckAt = null;
        }
        onJournal(() -> journal.clear(preparation.reservation()), (removed, error) -> {
            if (preparing != preparation) {
                return;
            }
            preparing = null;
            if (error != null || !removed) {
                loadJournal();
            }
        });
    }

    private void createAnchor(PreparedWrite preparation) {
        preparing = null;
        pending = preparation.reservation();
        var attempt = new WriteAttempt(preparation.scope(), pending, nanoTime.getAsLong() + FOREGROUND_WAIT);
        write = attempt;
        final OperationHandle<BackupResult> handle;
        try {
            handle = operations.createBackup(CreateNowBackupStrategy.createRequest(
                    CALLER_ID, backupConfig, SafeAnchorProtocol.COMMENT));
            if (handle.phase() == OperationPhase.REJECTED) {
                finishAnchor(attempt, new BackupResult(BackupResult.Outcome.REJECTED, Optional.empty(), Optional.empty()),
                        null);
                return;
            }
            pending = pending.withOperation(handle.id());
        } catch (RuntimeException error) {
            markUnconfirmed(error.toString());
            return;
        }
        var submitted = pending;
        onJournal(() -> journal.recordOperation(submitted), (saved, error) -> {
            if (submitted.sameRecord(pending) && (error != null || !saved)) {
                storageUnavailable = true;
                JustEnoughAccidents.LOGGER.error("Could not persist the MineBackup ID for JEA anchor record {}",
                        submitted.id(), error);
            }
        });
        try {
            handle.completion().whenComplete((result, error) ->
                    executeOnServer(() -> finishAnchor(attempt, result, error)));
        } catch (RuntimeException error) {
            markUnconfirmed(error.toString());
        }
    }

    private void finishAnchor(WriteAttempt attempt, BackupResult result, Throwable error) {
        if (write != attempt || !attempt.reservation.sameRecord(pending) || clearing != null) {
            return;
        }
        if (error != null || result == null || uncertain(result)) {
            markUnconfirmed(error == null ? "the backend result is unknown" : error.toString());
            return;
        }
        attempt.foreground = false;
        clearPending(pending, true, cleared -> {
            if (!cleared) {
                return;
            }
            switch (result.outcome()) {
                case CREATED, NO_CHANGES -> checkCatalog(new CatalogCheck(quietWindow, attempt.scope, result));
                case COPIED -> {
                    lastSatisfied = null;
                    nextCheckAt = clock.instant().plus(Duration.ofMinutes(config.refreshMinutes));
                }
                case CANCELLED, FAILED, REJECTED -> retry("backup", result.failure()
                        .map(failure -> failure.code().name()).orElse(result.outcome().name()));
            }
        });
    }

    private static boolean uncertain(BackupResult result) {
        return result.failure().filter(failure -> switch (failure.code()) {
            case CROSS_PROCESS_STATE_UNCERTAIN, COMMUNICATION_ERROR, CONNECTION_CLOSED, CLIENT_CLOSED,
                    RESPONSE_TIMEOUT, SERVER_STOPPED, SAVE_TIMEOUT, KNOTLINK_UNREACHABLE, PROTOCOL_ERROR -> true;
            default -> false;
        }).isPresent();
    }

    private void markUnconfirmed(String detail) {
        boolean firstNotice = write.foreground;
        write.foreground = false;
        nextObservation = nanoTime.getAsLong();
        if (firstNotice) {
            JustEnoughAccidents.LOGGER.warn(
                    "JEA safe anchor record {} is unconfirmed ({}). Use /jea anchor status.",
                    pending.id(), detail);
        }
    }

    private void observePending(long now) {
        var record = pending;
        observing = record;
        nextObservation = now + RETRY_BACKOFF.toNanos();
        bounded(() -> operations.observe(record.domain(), record.operation()), (result, error) -> {
            if (observing != record || pending != record) {
                return;
            }
            observing = null;
            if (error == null && record.confirms(result) && clearing == null) {
                clearPending(record, true, cleared -> {
                    if (cleared) {
                        resetMaintenance();
                    }
                });
            }
        });
    }

    private void clearPending(SafeAnchorJournal.Pending record, boolean confirmed, Consumer<Boolean> reply) {
        clearing = record;
        accountedFor = confirmed || accountedFor;
        onJournal(() -> journal.clear(record), (removed, error) -> {
            if (clearing != record || !record.sameRecord(pending)) {
                return;
            }
            clearing = null;
            if (error != null || !removed) {
                if (!storageUnavailable) {
                    JustEnoughAccidents.LOGGER.error("Could not clear JEA safe anchor record {}", record.id(), error);
                }
                storageUnavailable = true;
                reply.accept(false);
                return;
            }
            pending = null;
            observing = null;
            write = null;
            notifiedPlayers.clear();
            storageUnavailable = false;
            accountedFor = false;
            reply.accept(true);
        });
    }

    private void resetMaintenance() {
        onIncidentSignal();
        nextCheckAt = null;
        retryAfter = null;
        lastSatisfied = null;
    }

    private void retry(String operation, String detail) {
        retryAfter = clock.instant().plus(RETRY_BACKOFF);
        nextCheckAt = retryAfter;
        JustEnoughAccidents.LOGGER.warn("JEA safe anchor {} failed ({}); next catalog check after {}.",
                operation, detail, retryAfter);
    }

    private void readCatalog(BiConsumer<SafeAnchorSelector.Catalog, Throwable> completion) {
        long sequence = ++catalogSequence;
        final UUID domain;
        try {
            domain = operations.linkedDomain().orElseThrow(() -> new IllegalStateException("No linked backend"));
        } catch (RuntimeException error) {
            latestCatalogResult = sequence;
            completion.accept(null, error);
            return;
        }
        bounded(() -> readWithBinding(domain), (catalog, error) -> {
            if (sequence < latestCatalogResult) {
                completion.accept(null, new IllegalStateException("The catalog query was superseded"));
                return;
            }
            latestCatalogResult = sequence;
            if (error != null) {
                completion.accept(null, error);
                return;
            }
            try {
                if (operations.linkedDomain().filter(domain::equals).isEmpty()) {
                    throw new IllegalStateException("The linked backend changed during the catalog query");
                }
            } catch (RuntimeException invalid) {
                completion.accept(null, invalid);
                return;
            }
            completion.accept(catalog, null);
        });
    }

    private CompletionStage<SafeAnchorSelector.Catalog> readWithBinding(UUID domain) {
        return operations.bindingGeneration().thenCompose(before -> operations.listBackups()
                .thenCompose(view -> operations.bindingGeneration().thenApply(after -> {
                    if (!before.equals(after)) {
                        throw new IllegalStateException("The backend binding changed during the catalog query");
                    }
                    var catalog = SafeAnchorSelector.read(view, domain, ZoneId.systemDefault(), after);
                    if (after.isEmpty() && catalog.scope().target().isEmpty()) {
                        throw new IllegalStateException("The catalog has no backend binding or source identity");
                    }
                    return catalog;
                })));
    }

    private <T> void bounded(Supplier<CompletionStage<T>> query, BiConsumer<T, Throwable> completion) {
        // The timeout belongs to JEA, while MineBackup owns its original read stage.
        var result = new CompletableFuture<T>();
        try {
            query.get().whenComplete((value, error) -> {
                if (error == null) {
                    result.complete(value);
                } else {
                    result.completeExceptionally(error);
                }
            });
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
        }
        result.orTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((value, error) ->
                executeOnServer(() -> completion.accept(value, error)));
    }

    private <T> void onJournal(IoTask<T> task, BiConsumer<T, Throwable> reply) {
        try {
            journalExecutor.execute(() -> {
                final T result;
                try {
                    result = task.run();
                } catch (IOException | RuntimeException error) {
                    executeOnServer(() -> reply.accept(null, error));
                    return;
                }
                executeOnServer(() -> reply.accept(result, null));
            });
        } catch (RuntimeException unavailable) {
            executeOnServer(() -> reply.accept(null, unavailable));
        }
    }

    private void executeOnServer(Runnable task) {
        try {
            serverExecutor.execute(() -> {
                if (!closed) {
                    task.run();
                }
            });
        } catch (RuntimeException error) {
            JustEnoughAccidents.LOGGER.debug("Could not deliver JEA safe anchor completion", error);
        }
    }

    @Override
    public void close() {
        closed = true;
        if (preparing != null) {
            var unsubmitted = preparing.reservation();
            onJournal(() -> journal.clear(unsubmitted), (ignored, error) -> { });
        }
        preparing = null;
        write = null;
        catalogCheck = null;
        observing = null;
    }

    @FunctionalInterface
    private interface IoTask<T> {
        T run() throws IOException;
    }

    interface Operations {
        Optional<UUID> linkedDomain();

        CompletionStage<OptionalLong> bindingGeneration();

        CompletionStage<BackupView> listBackups();

        OperationHandle<BackupResult> createBackup(BackupRequest request);

        CompletionStage<LinkedOperationStatus> observe(UUID domain, UUID operation);
    }

    private static final class ApiOperations implements Operations {
        @Override
        public Optional<UUID> linkedDomain() {
            return MineBackupApi.getInstance().linkedDomainId();
        }

        @Override
        public CompletionStage<OptionalLong> bindingGeneration() {
            return MineBackupApi.getInstance().backendCapabilities(BackendCapabilitiesRequest.create(CALLER_ID))
                    .thenApply(result -> result.outcome() == BackendCapabilitiesResult.Outcome.SUCCESS
                            && result.generation() != 0L ? OptionalLong.of(result.generation()) : OptionalLong.empty());
        }

        @Override
        public CompletionStage<BackupView> listBackups() {
            return MineBackupApi.getInstance().listBackupView(CALLER_ID, Optional.empty());
        }

        @Override
        public OperationHandle<BackupResult> createBackup(BackupRequest request) {
            return MineBackupApi.getInstance().backupCurrent(request);
        }

        @Override
        public CompletionStage<LinkedOperationStatus> observe(UUID domain, UUID operation) {
            return MineBackupApi.getInstance().observeOperation(domain, operation);
        }
    }

    private record CatalogCheck(long quietWindow, SafeAnchorSelector.Scope origin, BackupResult result) {
    }

    private record Satisfaction(SafeAnchorSelector.Scope scope, BackupId anchor, Instant at) {
    }

    private record PreparedWrite(SafeAnchorSelector.Scope scope, String revision, long quietWindow,
                                 SafeAnchorJournal.Pending reservation) {
    }

    private static final class WriteAttempt {
        private final SafeAnchorSelector.Scope scope;
        private final SafeAnchorJournal.Pending reservation;
        private final long deadline;
        private boolean foreground = true;

        private WriteAttempt(SafeAnchorSelector.Scope scope, SafeAnchorJournal.Pending reservation, long deadline) {
            this.scope = scope;
            this.reservation = reservation;
            this.deadline = deadline;
        }
    }
}
