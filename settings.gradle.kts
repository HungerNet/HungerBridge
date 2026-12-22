pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/")
        maven("https://maven.neoforged.net/releases")
    }
    plugins {
        // One Loom for both Fabric variants: the remapping plugin for obfuscated Minecraft
        // (1.21.11 and older) and the plain plugin for unobfuscated Minecraft (26.1+).
        id("net.fabricmc.fabric-loom-remap") version "1.20.2"
        id("net.fabricmc.fabric-loom") version "1.20.2"
        id("net.neoforged.moddev") version "2.0.151"
    }
}

rootProject.name = "HungerBridge"

// HungerBridge ships ONE jar (see build.gradle, task universalJar). Its parts:
//   common        loader-independent core (HTTP API, auth, stream, config)
//   paper         Paper / Purpur / Folia plugin, compiled once against the oldest supported Paper API
//   fabric:mc1_21 Fabric runtime for obfuscated Minecraft (intermediary names, Loom remap)
//   fabric:mc26   Fabric runtime for unobfuscated Minecraft 26.x (Mojang names)
//   neoforge      NeoForge runtime, compiled once against the oldest supported NeoForge
// The Fabric and NeoForge runtimes are nested jars; Fabric Loader picks the one matching the game.
// vanilla/ is not a project: its sources (Minecraft code without a loader) are compiled into each
// Fabric and NeoForge runtime.
//
// -Phb.commonOnly configures only :common (no Minecraft download), for its unit tests and
// the standalone bridge.
include("common")

if (!providers.gradleProperty("hb.commonOnly").isPresent) {
    include("paper")
    include("fabric:mc1_21")
    include("fabric:mc26")
    include("neoforge")
}
