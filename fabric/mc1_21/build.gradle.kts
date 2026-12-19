plugins {
    id("net.fabricmc.fabric-loom-remap")
}

// Fabric runtime for obfuscated Minecraft 1.21.11: compiled in Mojang names, remapped to
// intermediary (the namespace Fabric Loader runs obfuscated versions in).
apply(from = "../variant.gradle")

dependencies {
    minecraft("com.mojang:minecraft:1.21.11")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.19.2")
}
