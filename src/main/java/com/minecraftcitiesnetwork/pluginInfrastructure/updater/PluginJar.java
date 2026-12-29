package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/** What a plugin jar's descriptor says about it. */
record PluginJar(@NotNull String name, @NotNull String version, @Nullable String apiVersion) {

    /** @throws IOException if the file is not a plugin jar with a name and a version */
    static @NotNull PluginJar read(@NotNull Path jar) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            // Paper's own order: a jar with both is loaded as a Paper plugin.
            ZipEntry entry = file.getEntry("paper-plugin.yml");
            if (entry == null) {
                entry = file.getEntry("plugin.yml");
            }
            if (entry == null) {
                throw new IOException(jar.getFileName() + " is not a plugin jar");
            }
            String text;
            try (InputStream in = file.getInputStream(entry)) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            ConfigurationNode root = YamlConfigurationLoader.builder().buildAndLoadString(text);
            String name = root.node("name").getString();
            String version = root.node("version").getString();
            if (name == null || version == null) {
                throw new IOException(jar.getFileName() + " has no plugin name or version");
            }
            return new PluginJar(name, version, root.node("api-version").getString());
        }
    }

    /** False only when the jar clearly needs a newer server, which would refuse to load it. */
    boolean supports(@NotNull String serverVersion) {
        Optional<ReleaseVersion> needed = Optional.ofNullable(this.apiVersion).flatMap(ReleaseVersion::parse);
        Optional<ReleaseVersion> server = ReleaseVersion.parse(serverVersion);
        return needed.isEmpty() || server.isEmpty() || needed.get().compareTo(server.get()) <= 0;
    }
}
