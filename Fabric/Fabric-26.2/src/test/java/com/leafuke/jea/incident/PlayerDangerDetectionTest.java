package com.leafuke.jea.incident;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerDangerDetectionTest {
    @Test
    void lowAirRearmsAtTheSafeThresholdOrAsSoonAsVanillaAirLossStops() {
        assertTrue(DangerRules.isLowAirDanger(false, true, 60, 60, 200));
        assertFalse(DangerRules.isLowAirDanger(false, true, 61, 60, 200));
        assertTrue(DangerRules.isLowAirDanger(true, true, 199, 60, 200));
        assertFalse(DangerRules.isLowAirDanger(true, true, 200, 60, 200));
        assertFalse(DangerRules.isLowAirDanger(true, false, 0, 60, 200));
    }

    @Test
    void defaultLowHealthTriggersAtTwoAndRearmsAtFourEffectiveHealth() {
        assertTrue(DangerRules.isLowHealthDanger(false, 2.0, 20.0, 2.0));
        assertFalse(DangerRules.isLowHealthDanger(false, 1.0 + 2.0, 20.0, 2.0));
        assertTrue(DangerRules.isLowHealthDanger(true, 1.0 + 2.0, 20.0, 2.0));
        assertFalse(DangerRules.isLowHealthDanger(true, 2.0 + 2.0, 20.0, 2.0));
    }

    @Test
    void customLowHealthRearmUsesTwoAdditionalPointsAndAnAttainableThreshold() {
        assertTrue(DangerRules.isLowHealthDanger(true, 8.5, 20.0, 7.0));
        assertFalse(DangerRules.isLowHealthDanger(true, 9.0, 20.0, 7.0));
        assertTrue(DangerRules.isLowHealthDanger(true, 7.5, 8.0, 7.0));
        assertFalse(DangerRules.isLowHealthDanger(true, 8.0, 8.0, 7.0));
        assertTrue(DangerRules.isLowHealthDanger(true, 7.0, 7.0, 7.0));
        assertFalse(DangerRules.isLowHealthDanger(true, 7.0 + 0.5, 7.0, 7.0));
    }

    @Test
    void petMustBeAtOrBelowTheHealthThresholdAndWithinTheSphere() {
        double radius = 4.0;
        assertTrue(DangerRules.isPetDanger(16.0, radius, 0.25, 0.25));
        assertFalse(DangerRules.isPetDanger(3.0 * 3.0 + 3.0 * 3.0, radius, 0.25, 0.25));
        assertFalse(DangerRules.isPetDanger(9.0, radius, 0.26, 0.25));
    }

    @Test
    void aSecondEdgeWithTheSameSourceDoesNotReactivateTheFirst() {
        UUID player = UUID.randomUUID();
        var state = new PlayerDangerState(player, "Alex", "minecraft:overworld");
        var signals = new ArrayList<IncidentSignal>();

        state.observePlayer(IncidentType.LOW_HEALTH, true, signals::add);
        state.observePlayer(IncidentType.LOW_HEALTH, true, signals::add);
        assertEquals(1, signals.size());
        assertTrue(state.isStillActive(signals.getFirst()));

        state.observePlayer(IncidentType.LOW_HEALTH, false, signals::add);
        assertFalse(state.hasActiveDanger());
        assertFalse(state.isStillActive(signals.getFirst()));
        state.observePlayer(IncidentType.LOW_HEALTH, true, signals::add);

        assertEquals(2, signals.size());
        assertEquals(signals.getFirst(), signals.getLast());
        assertEquals("minecraft:overworld", signals.getLast().dimensionKey());
        assertEquals(player, signals.getLast().playerId());
        assertFalse(state.isStillActive(signals.getFirst()));
        assertTrue(state.isStillActive(signals.getLast()));
    }

    @Test
    void staysOnTheSameLavaEdgeWhileMovingAndIdentifiesTheNextEntry() {
        var state = new PlayerDangerState(UUID.randomUUID(), "Alex", "minecraft:the_nether");
        var signals = new ArrayList<IncidentSignal>();

        state.observeLava(true, () -> "128", signals::add);
        state.observeLava(true, () -> "129", signals::add);
        assertEquals(1, signals.size());
        assertEquals("128", signals.getFirst().sourceKey());
        assertTrue(state.isStillActive(signals.getFirst()));

        state.observeLava(false, () -> "129", signals::add);
        state.observeLava(true, () -> "129", signals::add);
        assertEquals(2, signals.size());
        assertEquals("129", signals.getLast().sourceKey());
        assertFalse(state.isStillActive(signals.getFirst()));
    }

    @Test
    void ambiguousEntityStillTracksItsWitnessAndAReplacementStartsAnotherEdge() {
        var state = new PlayerDangerState(UUID.randomUUID(), "Alex", "minecraft:overworld");
        var signals = new ArrayList<IncidentSignal>();
        UUID firstCreeper = UUID.randomUUID();
        UUID secondCreeper = UUID.randomUUID();

        state.observe(IncidentType.CREEPER, "", firstCreeper, signals::add);
        assertEquals("", signals.getFirst().sourceKey());
        assertEquals(firstCreeper, state.entityId(IncidentType.CREEPER));
        assertTrue(state.hasActiveDanger());

        state.observe(IncidentType.CREEPER, secondCreeper.toString(), secondCreeper, signals::add);
        assertEquals(2, signals.size());
        assertEquals(secondCreeper.toString(), signals.getLast().sourceKey());
        assertFalse(state.isStillActive(signals.getFirst()));
        assertTrue(state.isStillActive(signals.getLast()));
    }

    @Test
    void instantSignalsHaveNoDimensionOrPersistentSource() {
        var totem = new IncidentSignal(IncidentType.TOTEM, UUID.randomUUID(), "Alex");
        var scoreboard = IncidentSignal.global(IncidentType.SCOREBOARD);
        assertEquals("", totem.dimensionKey());
        assertEquals("", totem.sourceKey());
        assertEquals("", scoreboard.dimensionKey());
        assertEquals("", scoreboard.sourceKey());
    }
}
