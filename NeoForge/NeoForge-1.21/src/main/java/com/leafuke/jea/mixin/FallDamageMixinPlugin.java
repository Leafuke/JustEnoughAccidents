package com.leafuke.jea.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.util.List;
import java.util.Set;

public final class FallDamageMixinPlugin implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        String mixin = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
        if (!mixin.equals("FloatFallDamageMixin") && !mixin.equals("DoubleFallDamageMixin")) {
            return true;
        }

        try {
            ClassNode target = MixinService.getService().getBytecodeProvider().getClassNode(targetClassName, false);
            if (hasFallCalculation(target, "(DF)I")) {
                return mixin.equals("DoubleFallDamageMixin");
            }
            if (hasFallCalculation(target, "(FF)I")) {
                return mixin.equals("FloatFallDamageMixin");
            }
            throw new IllegalStateException("Cannot resolve Minecraft's base fall damage calculation");
        } catch (ClassNotFoundException | IOException exception) {
            throw new IllegalStateException("Cannot inspect Minecraft's base fall damage calculation", exception);
        }
    }

    private static boolean hasFallCalculation(ClassNode target, String descriptor) {
        return target.methods.stream().anyMatch(method ->
                method.name.equals("calculateFallDamage") && method.desc.equals(descriptor));
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return List.of(); }
    @Override public void preApply(String targetClassName, ClassNode target, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode target, String mixinClassName, IMixinInfo mixinInfo) {}
}
