package com.leafuke.jea.incident;

import com.leafuke.jea.config.JeaConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectUtil;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class PlayerDangerScanner {
    private final JeaConfig.Detectors config;
    private final Map<UUID, PlayerScan> active = new HashMap<>();

    public PlayerDangerScanner(JeaConfig.Detectors config) {
        this.config = config;
    }

    public DangerScanState scan(MinecraftServer server, Consumer<IncidentSignal> sink) {
        return scan(server, sink, ignored -> {});
    }

    public DangerScanState scan(MinecraftServer server, Consumer<IncidentSignal> sink, Consumer<UUID> sampled) {
        var eligible = new HashSet<UUID>();
        boolean activeDanger = false;
        for (var player : server.getPlayerList().getPlayers()) {
            if (!isEligible(player)) {
                continue;
            }

            UUID playerId = player.getUUID();
            eligible.add(playerId);
            Level level = player.level();
            var previous = active.get(playerId);
            boolean firstSample = previous == null || previous.player() != player || previous.level() != level;
            PlayerDangerState danger;
            if (firstSample) {
                String dimension = level.dimension().identifier().toString();
                danger = new PlayerDangerState(playerId, player.getScoreboardName(), dimension);
                active.put(playerId, new PlayerScan(player, level, danger));
            } else {
                danger = previous.danger();
            }

            scanPlayer(player, danger, firstSample, sink);
            activeDanger |= danger.hasActiveDanger();
            sampled.accept(playerId);
        }

        active.keySet().retainAll(eligible);
        return new DangerScanState(eligible.size(), activeDanger);
    }

    public boolean isStillActive(IncidentSignal signal) {
        var player = active.get(signal.playerId());
        return player != null && player.danger().isStillActive(signal);
    }

    public boolean isEligible(ServerPlayer player) {
        return player.isAlive()
                && !player.isRemoved()
                && !player.isCreative()
                && !player.isSpectator()
                && !player.hasDisconnected()
                && player.connection != null;
    }

    public void clear() {
        active.clear();
    }

    private void scanPlayer(ServerPlayer player, PlayerDangerState danger, boolean firstSample,
                            Consumer<IncidentSignal> sink) {
        danger.observePlayer(IncidentType.FATAL_FALL, config.fatalFall.enabled && isFatalFall(player), sink);
        danger.observePlayer(IncidentType.LOW_AIR, config.lowAir.enabled && DangerRules.isLowAirDanger(
                danger.isActive(IncidentType.LOW_AIR), losesAir(player), player.getAirSupply(),
                config.lowAir.triggerAir, config.lowAir.rearmAir), sink);

        danger.observeLava(config.lava.enabled && player.isInLava() && !player.hasEffect(MobEffects.FIRE_RESISTANCE),
                () -> findLavaSource(player), sink);

        danger.observePlayer(IncidentType.ELYTRA, config.elytra.enabled && isElytraDanger(player), sink);
        danger.observePlayer(IncidentType.LOW_HEALTH, config.lowHealth.enabled && DangerRules.isLowHealthDanger(
                danger.isActive(IncidentType.LOW_HEALTH), effectiveHealth(player),
                player.getMaxHealth(), config.lowHealth.effectiveHealth), sink);
        observeEntity(player, danger, IncidentType.CREEPER, firstSample, config.creeper.enabled,
                Creeper.class, config.creeper.chargedRadius, creeper -> isCreeperDanger(player, creeper), sink);
        observeEntity(player, danger, IncidentType.TNT, firstSample, config.tnt.enabled,
                PrimedTnt.class, config.tnt.radius, tnt -> isTntDanger(player, tnt), sink);
        observeEntity(player, danger, IncidentType.PET_DANGER, firstSample, config.petDanger.enabled,
                TamableAnimal.class, config.petDanger.radius, pet -> isPetDanger(player, pet), sink);
    }

    private static boolean losesAir(ServerPlayer player) {
        return player.isEyeInFluid(FluidTags.WATER)
                && !player.canBreatheUnderwater()
                && !MobEffectUtil.hasWaterBreathing(player)
                && !player.getAbilities().invulnerable
                && !player.level().getBlockState(BlockPos.containing(player.getX(), player.getEyeY(), player.getZ()))
                        .is(Blocks.BUBBLE_COLUMN);
    }

    private boolean isFatalFall(ServerPlayer player) {
        if (player.onGround()
                || player.getDeltaMovement().y >= 0.0
                || player.isFallFlying()
                || player.isInWater()
                || player.isInLava()) {
            return false;
        }

        double safeDistance = player.getAttributeValue(Attributes.SAFE_FALL_DISTANCE);
        double multiplier = player.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER);
        int predictedDamage = Math.max(
                0,
                Mth.floor((player.fallDistance + 1.0E-6 - safeDistance) * multiplier));
        return predictedDamage >= effectiveHealth(player);
    }

    private static String findLavaSource(ServerPlayer player) {
        var level = player.level();
        var box = player.getBoundingBox().deflate(0.001);
        BlockPos source = null;
        for (var pos : BlockPos.betweenClosed(
                Mth.floor(box.minX), Mth.floor(box.minY), Mth.floor(box.minZ),
                Mth.ceil(box.maxX) - 1, Mth.ceil(box.maxY) - 1, Mth.ceil(box.maxZ) - 1)) {
            if (!level.hasChunkAt(pos)) {
                return "";
            }

            var fluid = level.getFluidState(pos);
            if (fluid.is(FluidTags.LAVA) && pos.getY() + fluid.getHeight(level, pos) >= box.minY) {
                if (source != null) {
                    return "";
                }
                source = pos.immutable();
            }
        }

        return source == null ? "" : Long.toString(source.asLong());
    }

    private boolean isElytraDanger(ServerPlayer player) {
        if (!player.isFallFlying()) {
            return false;
        }
        var chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.getItem() != Items.ELYTRA || !chest.isDamageableItem()) {
            return false;
        }
        int remaining = chest.getMaxDamage() - chest.getDamageValue();
        return remaining <= config.elytra.remainingDurability;
    }

    private boolean isCreeperDanger(ServerPlayer player, Creeper creeper) {
        double radius = creeper.isPowered() ? config.creeper.chargedRadius : config.creeper.normalRadius;
        return creeper.isAlive() && creeper.getSwellDir() > 0 && player.distanceToSqr(creeper) <= radius * radius;
    }

    private boolean isTntDanger(ServerPlayer player, PrimedTnt tnt) {
        double radius = config.tnt.radius;
        return tnt.isAlive()
                && tnt.getFuse() <= config.tnt.maxFuseTicks
                && (!config.tnt.excludeUnderwater || !tnt.isInWater())
                && player.distanceToSqr(tnt) <= radius * radius;
    }

    private boolean isPetDanger(ServerPlayer player, TamableAnimal pet) {
        double radius = config.petDanger.radius;
        return pet.isAlive()
                && pet.isTame()
                && DangerRules.isPetDanger(player.distanceToSqr(pet), radius, pet.getHealth() / pet.getMaxHealth(),
                        config.petDanger.healthThreshold)
                && pet.getOwner() == player;
    }

    private static <T extends Entity> void observeEntity(
            ServerPlayer player, PlayerDangerState danger, IncidentType type, boolean firstSample,
            boolean enabled, Class<T> entityClass, double radius, Predicate<T> qualifies,
            Consumer<IncidentSignal> sink) {
        if (!enabled) {
            danger.observe(type, null, null, sink);
            return;
        }

        var level = (ServerLevel) player.level();
        UUID previous = danger.entityId(type);
        if (previous != null) {
            var entity = level.getEntity(previous);
            if (entityClass.isInstance(entity) && qualifies.test(entityClass.cast(entity))) {
                return;
            }
        }

        var box = player.getBoundingBox().inflate(radius);
        T entity = firstMatching(level, entityClass, box, qualifies);
        if (entity == null) {
            danger.observe(type, null, null, sink);
            return;
        }

        UUID source = entity.getUUID();
        // Recovery may suppress a first sample only when its source can be identified unambiguously.
        boolean ambiguous = firstSample && firstMatching(level, entityClass, box,
                other -> !source.equals(other.getUUID()) && qualifies.test(other)) != null;
        danger.observe(type, ambiguous ? "" : source.toString(), source, sink);
    }

    private static <T extends Entity> T firstMatching(
            ServerLevel level, Class<T> entityClass, AABB box, Predicate<T> qualifies) {
        var result = new ArrayList<T>(1);
        level.getEntities(EntityTypeTest.forClass(entityClass), box, qualifies, result, 1);
        return result.isEmpty() ? null : result.get(0);
    }

    private static double effectiveHealth(ServerPlayer player) {
        return (double) player.getHealth() + player.getAbsorptionAmount();
    }

    private record PlayerScan(ServerPlayer player, Level level, PlayerDangerState danger) {
    }
}
