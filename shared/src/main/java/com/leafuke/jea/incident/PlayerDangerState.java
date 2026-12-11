package com.leafuke.jea.incident;

import java.util.EnumMap;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class PlayerDangerState {
    private static final String PLAYER_SOURCE = "player";

    private final UUID playerId;
    private final String playerName;
    private final String dimensionKey;
    private final EnumMap<IncidentType, ActiveDanger> active = new EnumMap<>(IncidentType.class);

    PlayerDangerState(UUID playerId, String playerName, String dimensionKey) {
        this.playerId = playerId;
        this.playerName = playerName;
        this.dimensionKey = dimensionKey;
    }

    boolean hasActiveDanger() {
        return !active.isEmpty();
    }

    boolean isActive(IncidentType type) {
        return active.containsKey(type);
    }

    UUID entityId(IncidentType type) {
        var danger = active.get(type);
        return danger == null ? null : danger.entityId();
    }

    boolean isStillActive(IncidentSignal signal) {
        var danger = active.get(signal.type());
        // A new edge can have the same evidence as an edge that already ended.
        return danger != null && danger.signal() == signal;
    }

    void observePlayer(IncidentType type, boolean dangerous, Consumer<IncidentSignal> sink) {
        observe(type, dangerous ? PLAYER_SOURCE : null, null, sink);
    }

    void observeLava(boolean inLava, Supplier<String> identifySource, Consumer<IncidentSignal> sink) {
        String source = null;
        if (inLava) {
            var previous = active.get(IncidentType.LAVA);
            source = previous == null ? identifySource.get() : previous.signal().sourceKey();
        }
        observe(IncidentType.LAVA, source, null, sink);
    }

    void observe(IncidentType type, String sourceKey, UUID entityId, Consumer<IncidentSignal> sink) {
        if (sourceKey == null) {
            active.remove(type);
            return;
        }

        var previous = active.get(type);
        if (previous != null && previous.signal().sourceKey().equals(sourceKey)
                && Objects.equals(previous.entityId(), entityId)) {
            return;
        }

        var signal = new IncidentSignal(type, playerId, playerName, dimensionKey, sourceKey);
        active.put(type, new ActiveDanger(signal, entityId));
        sink.accept(signal);
    }

    private record ActiveDanger(IncidentSignal signal, UUID entityId) {
    }
}
