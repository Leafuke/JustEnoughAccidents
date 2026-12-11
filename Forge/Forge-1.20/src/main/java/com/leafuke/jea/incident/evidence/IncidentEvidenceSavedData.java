package com.leafuke.jea.incident.evidence;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

final class IncidentEvidenceSavedData extends SavedData {
    private static final String NAME = "just_enough_accidents_incident_evidence";
    private static final long MAX_NBT_BYTES = 4 * 1024 * 1024;
    private IncidentEvidenceState state;

    IncidentEvidenceSavedData(IncidentEvidenceState state) {
        this.state = state;
    }

    static Path configDirectory() {
        return FMLPaths.CONFIGDIR.get();
    }

    static IncidentEvidenceSavedData open(MinecraftServer server) {
        return Storage.LOADER.apply(server.overworld().getDataStorage());
    }

    IncidentEvidenceState state() {
        return state;
    }

    void setState(IncidentEvidenceState state) {
        this.state = state;
        setDirty();
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        return (CompoundTag) IncidentEvidenceState.CODEC.encodeStart(NbtOps.INSTANCE, state).result().orElse(tag);
    }

    static Optional<IncidentEvidenceState.Cleanup> readCleanup(Path world) throws IOException {
        Path file = world.resolve("data").resolve(NAME + ".dat");
        try (var stream = Files.newInputStream(file);
             var input = new DataInputStream(new GZIPInputStream(stream))) {
            var root = NbtIo.read(input, NbtAccounting.CREATE.get());
            return decode(root.get("data")).cleanup();
        }
    }

    private static IncidentEvidenceState decode(Tag tag) {
        return tag == null ? IncidentEvidenceState.EMPTY
                : IncidentEvidenceState.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(IncidentEvidenceState.EMPTY);
    }

    private static final class Storage {
        private static final Function<DimensionDataStorage, IncidentEvidenceSavedData> LOADER = findLoader();

        private static Function<DimensionDataStorage, IncidentEvidenceSavedData> findLoader() {
            Supplier<IncidentEvidenceSavedData> empty = () -> new IncidentEvidenceSavedData(IncidentEvidenceState.EMPTY);
            Function<CompoundTag, IncidentEvidenceSavedData> decode =
                    tag -> new IncidentEvidenceSavedData(IncidentEvidenceSavedData.decode(tag));
            try {
                // 1.20.2 groups the constructor and load function in SavedData.Factory.
                var type = Class.forName("net.minecraft.world.level.saveddata.SavedData$Factory");
                var factory = type.getConstructor(Supplier.class, Function.class, DataFixTypes.class)
                        .newInstance(empty, decode, DataFixTypes.valueOf("SAVED_DATA_COMMAND_STORAGE"));
                Method compute = findFactoryMethod(type);
                return storage -> {
                    try {
                        return (IncidentEvidenceSavedData) compute.invoke(storage, factory, NAME);
                    } catch (ReflectiveOperationException exception) {
                        throw new IllegalStateException("Could not open JEA SavedData", exception);
                    }
                };
            } catch (ClassNotFoundException exception) {
                return storage -> storage.computeIfAbsent(decode, empty, NAME);
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException("Could not bind JEA SavedData", exception);
            }
        }

        private static Method findFactoryMethod(Class<?> factoryType) {
            try {
                return DimensionDataStorage.class.getMethod("computeIfAbsent", factoryType, String.class);
            } catch (NoSuchMethodException exception) {
                return ObfuscationReflectionHelper.findMethod(DimensionDataStorage.class,
                        "m_164861_", factoryType, String.class);
            }
        }
    }

    private static final class NbtAccounting {
        private static final Supplier<NbtAccounter> CREATE = findConstructor();

        private static Supplier<NbtAccounter> findConstructor() {
            try {
                // 1.20.3 adds maximum nesting depth to the constructor.
                var constructor = NbtAccounter.class.getConstructor(long.class, int.class);
                return () -> {
                    try {
                        return constructor.newInstance(MAX_NBT_BYTES, 512);
                    } catch (ReflectiveOperationException exception) {
                        throw new IllegalStateException("Could not create JEA NBT accounter", exception);
                    }
                };
            } catch (NoSuchMethodException exception) {
                return () -> new NbtAccounter(MAX_NBT_BYTES);
            }
        }
    }
}
