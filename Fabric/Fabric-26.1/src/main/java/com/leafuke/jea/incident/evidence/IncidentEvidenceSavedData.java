package com.leafuke.jea.incident.evidence;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

final class IncidentEvidenceSavedData extends SavedData {
    private static final Identifier ID = Identifier.fromNamespaceAndPath("just_enough_accidents", "incident_evidence");
    private static final SavedDataType<IncidentEvidenceSavedData> TYPE = new SavedDataType<>(
            ID,
            () -> new IncidentEvidenceSavedData(IncidentEvidenceState.EMPTY),
            IncidentEvidenceState.CODEC.xmap(IncidentEvidenceSavedData::new, IncidentEvidenceSavedData::state),
            // Vanilla requires a fix type. Command storage preserves the custom NBT fields as remainder.
            DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

    private IncidentEvidenceState state;

    IncidentEvidenceSavedData(IncidentEvidenceState state) {
        this.state = state;
    }

    static Path configDirectory() {
        return FabricLoader.getInstance().getConfigDir();
    }

    static IncidentEvidenceSavedData open(MinecraftServer server) {
        return server.getDataStorage().computeIfAbsent(TYPE);
    }

    IncidentEvidenceState state() {
        return state;
    }

    void setState(IncidentEvidenceState state) {
        this.state = state;
        setDirty();
    }

    static Optional<IncidentEvidenceState.Cleanup> readCleanup(Path world) throws IOException {
        Path file = ID.withSuffix(".dat").resolveAgainst(world.resolve("data"));
        var root = NbtIo.readCompressed(file, NbtAccounter.create(4 * 1024 * 1024));
        return root.getCompound("data")
                .flatMap(data -> IncidentEvidenceState.CODEC.parse(NbtOps.INSTANCE, data).result())
                .flatMap(IncidentEvidenceState::cleanup);
    }
}
