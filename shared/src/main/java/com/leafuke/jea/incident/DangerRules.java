package com.leafuke.jea.incident;

final class DangerRules {
    private DangerRules() {
    }

    static boolean isLowAirDanger(boolean active, boolean losesAir, int air, int trigger, int rearm) {
        return losesAir && (active ? air < rearm : air <= trigger);
    }

    static boolean isLowHealthDanger(boolean active, double effectiveHealth, double maxHealth, double trigger) {
        if (!active || maxHealth <= trigger) {
            return effectiveHealth <= trigger;
        }
        return effectiveHealth < Math.min(trigger + 2.0, maxHealth);
    }

    static boolean isPetDanger(double distanceSquared, double radius, double healthFraction, double threshold) {
        return distanceSquared <= radius * radius && healthFraction <= threshold;
    }
}
