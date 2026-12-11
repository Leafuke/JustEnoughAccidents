package com.leafuke.jea.mixin;

import com.leafuke.jea.incident.FallDamageProbe;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(LivingEntity.class)
public abstract class DoubleFallDamageMixin implements FallDamageProbe {
    @Shadow(remap = false)
    protected abstract int calculateFallDamage(double distance, float multiplier);

    @Override
    public int jea$calculateBaseFallDamage(double distance) {
        return calculateFallDamage(distance, 1.0F);
    }
}
