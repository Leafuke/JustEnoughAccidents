package com.leafuke.jea.incident.evidence;

import com.mojang.serialization.Codec;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Supplier;

final class IncidentEvidenceSavedData extends SavedData {
    private static final String NAME = "just_enough_accidents_incident_evidence";
    private IncidentEvidenceState state;

    IncidentEvidenceSavedData(IncidentEvidenceState state) {
        this.state = state;
    }

    static Path configDirectory() {
        return FMLPaths.CONFIGDIR.get();
    }

    static IncidentEvidenceSavedData open(MinecraftServer server) {
        return Storage.LOADER.load(server.overworld().getDataStorage());
    }

    IncidentEvidenceState state() {
        return state;
    }

    void setState(IncidentEvidenceState state) {
        this.state = state;
        setDirty();
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        return (CompoundTag) IncidentEvidenceState.CODEC.encodeStart(NbtOps.INSTANCE, state).result().orElse(tag);
    }

    static Optional<IncidentEvidenceState.Cleanup> readCleanup(Path world) throws IOException {
        Path file = world.resolve("data").resolve(NAME + ".dat");
        var root = NbtIo.readCompressed(file, NbtAccounter.create(4 * 1024 * 1024));
        return decode(root.get("data")).cleanup();
    }

    private static IncidentEvidenceState decode(Tag tag) {
        return tag == null ? IncidentEvidenceState.EMPTY
                : IncidentEvidenceState.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(IncidentEvidenceState.EMPTY);
    }

    private interface Loader {
        IncidentEvidenceSavedData load(DimensionDataStorage storage);
    }

    private static final class Storage {
        private static final Loader LOADER = findLoader();

        private static Loader findLoader() {
            try {
                // 1.21.5 replaces SavedData.Factory with a codec-backed SavedDataType.
                var type = Class.forName("net.minecraft.world.level.saveddata.SavedDataType");
                var constructor = type.getConstructor(String.class, Supplier.class, Codec.class, DataFixTypes.class);
                Supplier<IncidentEvidenceSavedData> empty = () -> new IncidentEvidenceSavedData(IncidentEvidenceState.EMPTY);
                var codec = IncidentEvidenceState.CODEC.xmap(IncidentEvidenceSavedData::new, IncidentEvidenceSavedData::state);
                var spec = constructor.newInstance(NAME, empty, codec, null);
                Method compute = DimensionDataStorage.class.getMethod("computeIfAbsent", type);
                return storage -> {
                    try {
                        return (IncidentEvidenceSavedData) compute.invoke(storage, spec);
                    } catch (ReflectiveOperationException exception) {
                        throw new IllegalStateException("Could not open JEA SavedData", exception);
                    }
                };
            } catch (ClassNotFoundException exception) {
                return Legacy::load;
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException("Could not bind JEA SavedData", exception);
            }
        }
    }

    private static final class Legacy {
        private static final SavedData.Factory<IncidentEvidenceSavedData> FACTORY = new SavedData.Factory<>(
                () -> new IncidentEvidenceSavedData(IncidentEvidenceState.EMPTY),
                (tag, registries) -> new IncidentEvidenceSavedData(decode(tag)),
                null);

        private static IncidentEvidenceSavedData load(DimensionDataStorage storage) {
            return storage.computeIfAbsent(FACTORY, NAME);
        }
    }
}
