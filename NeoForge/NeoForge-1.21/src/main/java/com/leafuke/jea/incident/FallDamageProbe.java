package com.leafuke.jea.incident;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.lang.reflect.Field;

public interface FallDamageProbe {
    int jea$calculateBaseFallDamage(double distance);

    static int calculate(ServerPlayer player) {
        try {
            // Reflection widens the public float field on older 1.21 versions.
            double distance = FallDistance.FIELD.getDouble(player);
            return ((FallDamageProbe) player).jea$calculateBaseFallDamage(distance);
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("Cannot read Minecraft's fall distance", exception);
        }
    }

    final class FallDistance {
        private static final Field FIELD = findField();

        private FallDistance() {
        }

        private static Field findField() {
            try {
                return Entity.class.getField("fallDistance");
            } catch (NoSuchFieldException exception) {
                throw new IllegalStateException("Cannot find Minecraft's fall distance", exception);
            }
        }
    }
}
