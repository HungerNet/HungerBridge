package com.hungerbridge.fabric.mixin;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Applies a mixin only on the Minecraft versions whose code it targets. One Fabric runtime
 * covers a whole range of Minecraft versions; a mixin whose target exists in only part of
 * that range is listed here (mixins not listed always apply). Everything else stays strict:
 * the config keeps {@code defaultRequire: 1}, so a listed mixin that applies must still find
 * its target.
 */
public final class MinecraftVersionMixinPlugin implements IMixinConfigPlugin {

    /** Mixin class -> Minecraft versions it applies to (Fabric version-predicate syntax). */
    private static final Map<String, String> VERSIONS = Map.of(
            // Commands#registerVanillaCommands exists from 26.4 (which also removed getDispatcher()).
            "com.hungerbridge.fabric.mixin.CommandsMixin", ">=26.4-");

    private Version minecraft;

    @Override
    public void onLoad(String mixinPackage) {
        minecraft = FabricLoader.getInstance().getModContainer("minecraft")
                .orElseThrow(() -> new IllegalStateException("Minecraft is not loaded"))
                .getMetadata().getVersion();
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        String versions = VERSIONS.get(mixinClassName);
        if (versions == null) return true;
        try {
            return VersionPredicate.parse(versions).test(minecraft);
        } catch (VersionParsingException e) {
            throw new IllegalStateException("Invalid version predicate for " + mixinClassName + ": " + versions, e);
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
