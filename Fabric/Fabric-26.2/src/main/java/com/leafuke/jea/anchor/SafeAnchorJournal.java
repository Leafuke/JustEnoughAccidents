package com.leafuke.jea.anchor;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.leafuke.minebackup.api.v2.LinkedOperationStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class SafeAnchorJournal {
    private static final Map<Path, Pending> KNOWN_OPERATIONS = new HashMap<>();

    private final Path directory;
    private final Path world;
    private Path resolvedFile;

    SafeAnchorJournal(Path directory, Path world) {
        this.directory = directory.toAbsolutePath().normalize();
        this.world = world;
    }

    // Called under the journal lock on its I/O executor. Aliases of a world must share pending writes.
    private Path file() throws IOException {
        if (resolvedFile != null) {
            return resolvedFile;
        }
        Path root = world.toRealPath();
        String name = root.toString();
        if (root.getFileSystem().getSeparator().equals("\\")) {
            name = name.replace('\\', '/').toLowerCase(Locale.ROOT);
        }
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            resolvedFile = directory.resolve(HexFormat.of().formatHex(hash) + ".json");
            return resolvedFile;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    Pending read() throws IOException {
        synchronized (KNOWN_OPERATIONS) {
            return readCurrent();
        }
    }

    boolean prepare(Pending pending) throws IOException {
        synchronized (KNOWN_OPERATIONS) {
            if (readCurrent() != null) {
                return false;
            }
            write(pending);
            return true;
        }
    }

    boolean recordOperation(Pending pending) throws IOException {
        synchronized (KNOWN_OPERATIONS) {
            var current = readCurrent();
            if (!pending.sameRecord(current) || current.operation() != null && !pending.equals(current)) {
                return false;
            }
            // Retain the original backend ID in this process if replacing the prepared record fails.
            Path file = file();
            KNOWN_OPERATIONS.put(file, pending);
            write(pending);
            KNOWN_OPERATIONS.remove(file, pending);
            return true;
        }
    }

    boolean clear(Pending pending) throws IOException {
        synchronized (KNOWN_OPERATIONS) {
            if (!pending.sameRecord(readCurrent())) {
                return false;
            }
            Path file = file();
            Files.deleteIfExists(file);
            KNOWN_OPERATIONS.remove(file);
            return true;
        }
    }

    private void write(Pending pending) throws IOException {
        var json = new JsonObject();
        json.addProperty("recordId", pending.id().toString());
        json.addProperty("domainId", pending.domain().toString());
        if (pending.operation() != null) {
            json.addProperty("operationId", pending.operation().toString());
        }
        if (pending.target() != null) {
            json.addProperty("targetRef", pending.target());
        }
        Path file = file();
        Files.createDirectories(file.getParent());
        var temp = Files.createTempFile(file.getParent(), ".safe-anchor-", ".tmp");
        try {
            var bytes = StandardCharsets.UTF_8.encode(json.toString());
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private Pending readCurrent() throws IOException {
        Path file = file();
        var memory = KNOWN_OPERATIONS.get(file);
        final String text;
        try {
            text = Files.readString(file);
        } catch (NoSuchFileException absent) {
            return memory;
        }
        try {
            var json = JsonParser.parseString(text).getAsJsonObject();
            var disk = new Pending(UUID.fromString(json.get("recordId").getAsString()),
                    UUID.fromString(json.get("domainId").getAsString()),
                    json.has("operationId") ? UUID.fromString(json.get("operationId").getAsString()) : null,
                    json.has("targetRef") ? json.get("targetRef").getAsString() : null);
            if (memory != null && disk.sameRecord(memory) && disk.operation() == null) {
                return memory;
            }
            return disk;
        } catch (RuntimeException malformed) {
            throw new IOException("Invalid safe anchor operation record", malformed);
        }
    }

    record Pending(UUID id, UUID domain, UUID operation, String target) {
        Pending withOperation(UUID operationId) {
            return new Pending(id, domain, operationId, target);
        }

        boolean sameRecord(Pending other) {
            return other != null && id.equals(other.id) && domain.equals(other.domain);
        }

        boolean confirms(LinkedOperationStatus result) {
            return operation != null && result != null && domain.equals(result.domainId())
                    && operation.equals(result.operationId())
                    && result.failure().isEmpty() && result.snapshot().filter(snapshot ->
                        "backup".equals(snapshot.kind()) && "finished".equals(snapshot.state())
                                && !snapshot.recoveryPending()
                                && (target == null || target.equals(snapshot.targetRef()))
                                && snapshot.outcome().filter(outcome -> switch (outcome) {
                                    case "succeeded", "failed", "cancelled" -> true;
                                    default -> false;
                                }).isPresent()).isPresent();
        }
    }
}
