package com.leafuke.jea.incident.evidence;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import java.util.Optional;
import java.util.UUID;

record IncidentEvidenceState(Optional<IncidentMarker> marker, Optional<Cleanup> cleanup) {
    static final IncidentEvidenceState EMPTY = new IncidentEvidenceState(Optional.empty(), Optional.empty());
    static final Codec<IncidentEvidenceState> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            IncidentMarker.CODEC.optionalFieldOf("marker").forGetter(IncidentEvidenceState::marker),
            Cleanup.CODEC.optionalFieldOf("cleanup").forGetter(IncidentEvidenceState::cleanup)
    ).apply(instance, IncidentEvidenceState::new));

    IncidentEvidenceState withMarker(IncidentMarker value) {
        return new IncidentEvidenceState(Optional.of(value), cleanup);
    }

    IncidentEvidenceState withoutMarker() {
        return new IncidentEvidenceState(Optional.empty(), cleanup);
    }

    static IncidentEvidenceState cleaned(UUID session, long through) {
        return new IncidentEvidenceState(Optional.empty(), Optional.of(new Cleanup(session, through)));
    }

    // The stamp is written by vanilla after the original session clears the marker.
    // Later saves from that session can prove cleanup of several incidents at once.
    record Cleanup(UUID session, long through) {
        private static final Codec<Cleanup> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                IncidentMarker.UUID_CODEC.fieldOf("session").forGetter(Cleanup::session),
                Codec.LONG.fieldOf("through").forGetter(Cleanup::through)
        ).apply(instance, Cleanup::new));
    }
}
