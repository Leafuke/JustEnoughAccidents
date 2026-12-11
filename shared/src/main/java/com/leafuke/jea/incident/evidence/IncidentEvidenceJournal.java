package com.leafuke.jea.incident.evidence;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.minebackup.api.v2.BackupId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

final class IncidentEvidenceJournal {
    static final int MAX_RECEIPTS = 1024;
    private static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAGIC = 0x4a454101;

    private final Path world;
    private final Path file;
    private final Map<UUID, Archive> restoredReceipts;

    private IncidentEvidenceJournal(Path world, Path file) {
        this.world = world;
        this.file = file;
        this.restoredReceipts = Map.copyOf(read());
    }

    static IncidentEvidenceJournal open(Path root, Path config) throws IOException {
        Path world = root.toRealPath();
        String key = HexFormat.of().formatHex(IncidentMarker.sha256().digest(
                world.toString().getBytes(StandardCharsets.UTF_8)));
        Path file = config.toRealPath().resolve("just-enough-accidents").resolve("incident-evidence").resolve(key + ".bin");
        if (file.startsWith(world)) {
            throw new IOException("JEA journal must be outside the world folder");
        }
        return new IncidentEvidenceJournal(world, file);
    }

    Path world() {
        return world;
    }

    boolean confirms(IncidentMarker marker) {
        Archive archive = restoredReceipts.get(marker.id());
        return archive != null && archive.fingerprint().equals(marker.fingerprint());
    }

    void append(List<Receipt> confirmed) throws IOException {
        if (confirmed.isEmpty()) {
            return;
        }
        var archives = read();
        for (Receipt receipt : confirmed) {
            archives.putIfAbsent(receipt.markerId(), new Archive(receipt.backupId(), receipt.fingerprint()));
        }
        while (archives.size() > MAX_RECEIPTS) {
            archives.remove(archives.keySet().iterator().next());
        }
        write(archives);
    }

    private LinkedHashMap<UUID, Archive> read() {
        var result = new LinkedHashMap<UUID, Archive>();
        if (!Files.exists(file)) {
            return result;
        }
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            int size = bytes.length - Integer.BYTES;
            if (size < 0 || bytes.length > MAX_FILE_BYTES
                    || ByteBuffer.wrap(bytes, size, Integer.BYTES).getInt() != checksum(bytes, size)) {
                throw new IOException("Invalid JEA evidence checksum or length");
            }
            try (var data = new DataInputStream(new ByteArrayInputStream(bytes, 0, size))) {
                if (data.readInt() != MAGIC) {
                    throw new IOException("Unknown JEA evidence format");
                }
                int count = data.readInt();
                if (count < 0 || count > MAX_RECEIPTS) {
                    throw new IOException("Invalid JEA evidence count");
                }
                for (int i = 0; i < count; i++) {
                    var id = new UUID(data.readLong(), data.readLong());
                    var archive = new Archive(BackupId.of(data.readUTF()), data.readUTF());
                    if (result.put(id, archive) != null) {
                        throw new IOException("Duplicate JEA evidence entry");
                    }
                }
                if (data.read() != -1) {
                    throw new IOException("Trailing JEA evidence data");
                }
            }
        } catch (IOException | IllegalArgumentException exception) {
            JustEnoughAccidents.LOGGER.debug("Could not read JEA evidence for {}", world, exception);
            result.clear();
        }
        return result;
    }

    private void write(Map<UUID, Archive> archives) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(MAGIC);
            out.writeInt(archives.size());
            for (var entry : archives.entrySet()) {
                out.writeLong(entry.getKey().getMostSignificantBits());
                out.writeLong(entry.getKey().getLeastSignificantBits());
                out.writeUTF(entry.getValue().backupId().value());
                out.writeUTF(entry.getValue().fingerprint());
            }
        }
        byte[] bytes = buffer.toByteArray();
        if (bytes.length + Integer.BYTES > MAX_FILE_BYTES) {
            throw new IOException("JEA evidence exceeds its maximum file size");
        }
        ByteBuffer encoded = ByteBuffer.allocate(bytes.length + Integer.BYTES);
        encoded.put(bytes).putInt(checksum(bytes, bytes.length)).flip();

        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "jea-evidence-", ".tmp");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                while (encoded.hasRemaining()) {
                    channel.write(encoded);
                }
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static int checksum(byte[] bytes, int size) {
        var checksum = new CRC32();
        checksum.update(bytes, 0, size);
        return (int) checksum.getValue();
    }

    record Receipt(long generation, UUID markerId, BackupId backupId, String fingerprint) {
        Receipt(long generation, IncidentMarker marker, BackupId backupId) {
            this(generation, marker.id(), backupId, marker.fingerprint());
        }
    }

    private record Archive(BackupId backupId, String fingerprint) {
        private Archive {
            if (HexFormat.of().parseHex(fingerprint).length != 32) {
                throw new IllegalArgumentException("Invalid JEA evidence fingerprint");
            }
        }
    }
}
