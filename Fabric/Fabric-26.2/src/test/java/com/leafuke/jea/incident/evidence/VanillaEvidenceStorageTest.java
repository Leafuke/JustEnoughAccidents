package com.leafuke.jea.incident.evidence;

import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VanillaEvidenceStorageTest {
    @BeforeAll
    static void bootstrapGameData() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void theActualWorldSaveCarriesTheSceneAndLaterMakesItsCleanupVerifiable(@TempDir Path world)
            throws IOException {
        Path directory = Files.createDirectories(world.resolve("data"));
        var player = UUID.randomUUID();
        var marker = new IncidentMarker(UUID.randomUUID(), List.of(
                new IncidentMarker.Key(player, "minecraft:overworld", "low_health", "self")));
        var session = UUID.randomUUID();
        try (var storage = open(directory)) {
            var data = storage.computeIfAbsent(IncidentEvidenceSavedData.TYPE);
            data.setState(IncidentEvidenceState.EMPTY.withMarker(marker));
            storage.saveAndJoin();
        }

        assertTrue(IncidentEvidenceSavedData.readCleanup(world).isEmpty());
        try (var storage = open(directory)) {
            var data = storage.computeIfAbsent(IncidentEvidenceSavedData.TYPE);
            assertEquals(Optional.of(marker), data.state().marker());
            data.setState(IncidentEvidenceState.cleaned(session, 2));
            storage.saveAndJoin();
        }

        assertEquals(Optional.of(new IncidentEvidenceState.Cleanup(session, 2)),
                IncidentEvidenceSavedData.readCleanup(world));
        try (var storage = open(directory)) {
            assertTrue(storage.computeIfAbsent(IncidentEvidenceSavedData.TYPE).state().marker().isEmpty());
        }
    }

    private static SavedDataStorage open(Path directory) {
        return new SavedDataStorage(directory, DataFixers.getDataFixer(), RegistryAccess.EMPTY);
    }
}
