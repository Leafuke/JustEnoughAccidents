package com.leafuke.jea.incident.evidence;

import com.leafuke.jea.incident.IncidentBatch;
import com.leafuke.jea.incident.IncidentSignal;
import com.leafuke.jea.incident.IncidentType;
import com.leafuke.minebackup.api.v2.BackupId;
import com.leafuke.minebackup.api.v2.BackupResult;
import com.leafuke.minebackup.api.v2.OperationHandle;
import com.leafuke.minebackup.api.v2.OperationPhase;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncidentEvidenceTest {
    private static final UUID PLAYER = UUID.randomUUID();
    private static final UUID FRIEND = UUID.randomUUID();
    private static final String OVERWORLD = "minecraft:overworld";
    private static final BackupId BACKUP = BackupId.of("incident.zip");

    @TempDir
    Path directory;
    private Path config;

    @BeforeEach
    void createConfigDirectory() throws IOException {
        config = Files.createDirectory(directory.resolve("config"));
    }

    @Test
    void requiresCleanupOnDiskAndRecognizesRepeatedRestores() throws IOException {
        var world = Files.createDirectory(directory.resolve("world"));
        var live = data(IncidentEvidenceState.EMPTY);
        live.setDirty();
        var original = session(world, live);
        original.tick();
        assertFalse(live.isDirty());
        var lava = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2");
        var creeper = signal(IncidentType.CREEPER, PLAYER, OVERWORLD, "entity/first");
        var sceneA = createScene(original, live, lava, created());
        var sceneB = createScene(original, live, creeper, created());

        writeState(world, sceneB);
        live.setDirty(false);
        original.tick();
        assertFalse(session(world, data(sceneB)).suppress(creeper));

        original.close();
        writeState(world, live.state());
        original.afterStop();

        assertFalse(session(world, data(live.state())).suppress(lava));
        assertTrue(session(world, data(sceneA)).suppress(lava));
        assertTrue(session(world, data(sceneB)).suppress(creeper));
        assertTrue(session(world, data(sceneA)).suppress(lava));
    }

    @Test
    void suppressesOnlyExactEntriesAndConsumesEveryEntryAtTheEndOfThatPlayersFirstScan() throws IOException {
        var world = Files.createDirectory(directory.resolve("world"));
        var lava = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2");
        var creeper = signal(IncidentType.CREEPER, PLAYER, OVERWORLD, "entity/first");
        var friend = signal(IncidentType.LAVA, FRIEND, OVERWORLD, "block/0/1/2");
        var marker = new IncidentMarker(UUID.randomUUID(), List.of(key(lava), key(creeper), key(friend)));
        prove(world, marker);
        var restored = session(world, data(IncidentEvidenceState.EMPTY.withMarker(marker)));

        assertFalse(restored.suppress(signal(IncidentType.LAVA, PLAYER, "minecraft:the_nether", lava.sourceKey())));
        assertFalse(restored.suppress(signal(IncidentType.LOW_AIR, PLAYER, OVERWORLD, lava.sourceKey())));
        assertFalse(restored.suppress(signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/3")));
        assertFalse(restored.suppress(signal(IncidentType.LAVA, PLAYER, OVERWORLD, "")));
        assertFalse(restored.suppress(signal(IncidentType.LAVA, UUID.randomUUID(), OVERWORLD, lava.sourceKey())));
        assertTrue(restored.suppress(lava));
        assertFalse(restored.suppress(lava));
        restored.sampled(PLAYER);
        assertFalse(restored.suppress(creeper));
        assertTrue(restored.suppress(friend));
    }

    @Test
    void recordsOnlyStillActiveIdentifiedContinuousSignalsAndObservesTheOriginalHandle() throws IOException {
        var world = Files.createDirectory(directory.resolve("world"));
        var live = data(IncidentEvidenceState.EMPTY);
        var original = session(world, live);
        var lava = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2");
        var expired = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/9/1/2");
        var totem = signal(IncidentType.TOTEM, PLAYER, OVERWORLD, "ignored");
        var scoreboard = signal(IncidentType.SCOREBOARD, PLAYER, OVERWORLD, "ignored");
        var unknown = signal(IncidentType.CREEPER, PLAYER, OVERWORLD, "");
        var handle = new TestHandle(OperationPhase.RUNNING);
        var recording = original.recording(batch -> {
            assertEquals(List.of(key(lava)), live.state().marker().orElseThrow().entries());
            return handle;
        }, signal -> signal != expired);

        assertSame(handle, recording.submit(new IncidentBatch(List.of(totem, scoreboard, expired, unknown, lava))));
        handle.completion().complete(created());
        assertTrue(live.state().marker().isEmpty());
    }

    @Test
    void avoidsEvidenceForOtherOutcomesOrMissingIdAndDropsCompletionsAfterClose() throws IOException {
        var danger = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2");
        for (BackupResult.Outcome outcome : BackupResult.Outcome.values()) {
            var world = Files.createDirectory(directory.resolve(outcome.name()));
            var live = data(IncidentEvidenceState.EMPTY);
            var original = session(world, live);
            var result = new BackupResult(outcome,
                    outcome == BackupResult.Outcome.CREATED ? Optional.empty() : Optional.of(BACKUP), Optional.empty());
            var scene = createScene(original, live, danger, result);
            writeState(world, live.state());
            original.close();
            original.afterStop();
            assertFalse(session(world, data(scene)).suppress(danger), outcome.name());
        }

        var world = Files.createDirectory(directory.resolve("late"));
        var live = data(IncidentEvidenceState.EMPTY);
        var serverQueue = new ArrayDeque<Runnable>();
        var original = new IncidentEvidence(serverQueue::addLast, Runnable::run, world, config, () -> live);
        var scene = createScene(original, live, danger, created());
        assertTrue(live.state().marker().isPresent());
        original.close();
        writeState(world, live.state());
        original.afterStop();
        serverQueue.removeFirst().run();

        assertTrue(live.state().marker().isEmpty());
        assertFalse(session(world, data(scene)).suppress(danger));
    }

    @Test
    void nextSubmissionGetsItsOwnMarkerWhenCoordinatorReceivesCompletionFirst() throws IOException {
        var world = Files.createDirectory(directory.resolve("world"));
        var live = data(IncidentEvidenceState.EMPTY);
        var serverQueue = new ArrayDeque<Runnable>();
        var original = new IncidentEvidence(serverQueue::addLast, Runnable::run, world, config, () -> live);
        var first = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2");
        var second = signal(IncidentType.CREEPER, PLAYER, OVERWORLD, "entity/next");
        var sceneA = createScene(original, live, first, created());
        var sceneB = createScene(original, live, second, created());

        var markerB = sceneB.marker().orElseThrow();
        assertFalse(sceneA.marker().orElseThrow().id().equals(markerB.id()));
        assertEquals(List.of(key(second)), markerB.entries());
        serverQueue.removeFirst().run();
        assertEquals(Optional.of(markerB), live.state().marker());
        serverQueue.removeFirst().run();
        assertTrue(live.state().marker().isEmpty());
    }

    @Test
    void lateJournalLoadCannotChangeAnOngoingFirstScan() throws IOException {
        var world = Files.createDirectory(directory.resolve("world"));
        var danger = signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2");
        var friend = signal(IncidentType.LAVA, FRIEND, OVERWORLD, "block/0/1/2");
        var marker = new IncidentMarker(UUID.randomUUID(), List.of(key(danger), key(friend)));
        prove(world, marker);
        var files = new ArrayDeque<Runnable>();
        var restored = new IncidentEvidence(Runnable::run, files::addLast, world, config,
                () -> data(IncidentEvidenceState.EMPTY.withMarker(marker)));

        assertFalse(restored.suppress(signal(IncidentType.TOTEM, FRIEND, OVERWORLD, "ignored")));
        assertFalse(restored.suppress(danger));
        files.removeFirst().run();
        assertFalse(restored.suppress(danger));
        restored.sampled(PLAYER);
        assertFalse(restored.suppress(danger));
        assertTrue(restored.suppress(friend));
    }

    @Test
    void retainsLatestReceiptsByWorldAndRejectsCorruption() throws IOException {
        var world = Files.createDirectory(directory.resolve("world"));
        var other = Files.createDirectory(directory.resolve("other"));
        var danger = key(signal(IncidentType.LAVA, PLAYER, OVERWORLD, "block/0/1/2"));
        var markers = new ArrayList<IncidentMarker>();
        var receipts = new ArrayList<IncidentEvidenceJournal.Receipt>();
        for (int i = 0; i < IncidentEvidenceJournal.MAX_RECEIPTS + 1; i++) {
            var marker = new IncidentMarker(UUID.randomUUID(), List.of(danger));
            markers.add(marker);
            receipts.add(new IncidentEvidenceJournal.Receipt(i, marker, BACKUP));
        }

        var journal = IncidentEvidenceJournal.open(world, config);
        journal.append(receipts.subList(0, IncidentEvidenceJournal.MAX_RECEIPTS));
        journal.append(List.of(receipts.getLast()));
        var readBack = IncidentEvidenceJournal.open(other.resolve("..").resolve("world"), config);
        assertFalse(readBack.confirms(markers.getFirst()));
        assertTrue(readBack.confirms(markers.get(1)));
        assertTrue(readBack.confirms(markers.getLast()));
        assertFalse(readBack.confirms(new IncidentMarker(markers.getLast().id(), List.of())));
        assertFalse(IncidentEvidenceJournal.open(other, config).confirms(markers.getLast()));

        try (var files = Files.list(config.resolve("just-enough-accidents/incident-evidence"))) {
            var file = files.findFirst().orElseThrow();
            byte[] bytes = Files.readAllBytes(file);
            bytes[24] ^= 1;
            Files.write(file, bytes);
        }
        assertFalse(IncidentEvidenceJournal.open(world, config).confirms(markers.getLast()));
    }

    @Test
    void shutdownAllowsQueuedFileWorkToFinishWithABoundedWait() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                entered.countDown();
                release.await();
                return null;
            });
            var queued = executor.submit(() -> true);
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertFalse(IncidentEvidence.finishFileWork(executor, 0, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(IncidentEvidence.finishFileWork(executor, 2, TimeUnit.SECONDS));
            assertTrue(queued.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private IncidentEvidence session(Path world, IncidentEvidenceSavedData data) {
        return new IncidentEvidence(Runnable::run, Runnable::run, world, config, () -> data);
    }

    private static IncidentEvidenceSavedData data(IncidentEvidenceState state) {
        return new IncidentEvidenceSavedData(state);
    }

    private static IncidentEvidenceState createScene(IncidentEvidence evidence, IncidentEvidenceSavedData data,
                                                    IncidentSignal signal, BackupResult result) {
        var handle = new TestHandle(OperationPhase.RUNNING);
        var scene = new AtomicReference<IncidentEvidenceState>();
        evidence.recording(batch -> {
            scene.set(data.state());
            return handle;
        }, ignored -> true).submit(new IncidentBatch(List.of(signal)));
        handle.completion().complete(result);
        return scene.get();
    }

    private static void writeState(Path world, IncidentEvidenceState state) throws IOException {
        Path file = world.resolve("data/just_enough_accidents/incident_evidence.dat");
        Files.createDirectories(file.getParent());
        var root = new CompoundTag();
        root.put("data", IncidentEvidenceState.CODEC.encodeStart(NbtOps.INSTANCE, state).getOrThrow());
        NbtIo.writeCompressed(root, file);
    }

    private static IncidentSignal signal(IncidentType type, UUID player, String dimension, String source) {
        return new IncidentSignal(type, player, "player", dimension, source);
    }

    private static IncidentMarker.Key key(IncidentSignal signal) {
        return IncidentMarker.Key.from(signal).orElseThrow();
    }

    private static BackupResult created() {
        return new BackupResult(BackupResult.Outcome.CREATED, Optional.of(BACKUP), Optional.empty());
    }

    private void prove(Path world, IncidentMarker marker) throws IOException {
        IncidentEvidenceJournal.open(world, config).append(List.of(new IncidentEvidenceJournal.Receipt(1, marker, BACKUP)));
    }

    private record TestHandle(UUID id, OperationPhase phase, CompletableFuture<BackupResult> completion)
            implements OperationHandle<BackupResult> {
        private TestHandle(OperationPhase phase) {
            this(UUID.randomUUID(), phase, new CompletableFuture<>());
        }

        @Override
        public String callerId() {
            return "jea-test";
        }
    }
}
