package com.leafuke.jea.incident.evidence;

import com.leafuke.jea.incident.IncidentSignal;
import com.leafuke.jea.incident.IncidentType;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

record IncidentMarker(UUID id, List<Key> entries) {
    static final Codec<UUID> UUID_CODEC = IdCodec.VALUE;
    static final Codec<IncidentMarker> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            UUID_CODEC.fieldOf("id").forGetter(IncidentMarker::id),
            Key.CODEC.listOf().fieldOf("entries").forGetter(IncidentMarker::entries)
    ).apply(instance, IncidentMarker::new));

    IncidentMarker {
        entries = List.copyOf(entries);
    }

    String fingerprint() {
        var digest = sha256();
        entries.stream().sorted(Key.ORDER).forEach(key -> {
            update(digest, key.playerId().toString());
            update(digest, key.dimension());
            update(digest, key.type());
            update(digest, key.source());
        });
        return HexFormat.of().formatHex(digest.digest());
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static void update(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    record Key(UUID playerId, String dimension, String type, String source) {
        private static final Comparator<Key> ORDER = Comparator.comparing(Key::playerId)
                .thenComparing(Key::dimension).thenComparing(Key::type).thenComparing(Key::source);
        private static final Codec<String> KEY_PART = Codec.STRING.comapFlatMap(value -> validPart(value)
                ? DataResult.success(value) : DataResult.error(() -> "Invalid JEA evidence key"), value -> value);
        private static final Codec<Key> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                IdCodec.VALUE.fieldOf("player").forGetter(Key::playerId),
                KEY_PART.fieldOf("dimension").forGetter(Key::dimension),
                KEY_PART.fieldOf("type").forGetter(Key::type),
                KEY_PART.fieldOf("source").forGetter(Key::source)
        ).apply(instance, Key::new));

        static Optional<Key> from(IncidentSignal signal) {
            if (signal.playerId() == null || signal.type() == IncidentType.TOTEM || signal.type() == IncidentType.SCOREBOARD
                    || !validPart(signal.dimensionKey()) || !validPart(signal.sourceKey())) {
                return Optional.empty();
            }
            return Optional.of(new Key(signal.playerId(), signal.dimensionKey(), signal.type().id(), signal.sourceKey()));
        }

        private static boolean validPart(String value) {
            return !value.isBlank() && value.codePoints().noneMatch(Character::isISOControl);
        }
    }

    private static final class IdCodec {
        private static final Codec<UUID> VALUE = Codec.STRING.comapFlatMap(IdCodec::parse, UUID::toString);

        private static DataResult<UUID> parse(String value) {
            try {
                return DataResult.success(UUID.fromString(value));
            } catch (IllegalArgumentException exception) {
                return DataResult.error(() -> "Invalid JEA evidence UUID");
            }
        }
    }
}
