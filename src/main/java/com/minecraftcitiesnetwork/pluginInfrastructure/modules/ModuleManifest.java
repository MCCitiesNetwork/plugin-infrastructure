package com.minecraftcitiesnetwork.pluginInfrastructure.modules;

import org.jetbrains.annotations.NotNull;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Required;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

@ConfigSerializable
public record ModuleManifest(
        @Required @NotNull String moduleName,
        @Required @NotNull String entryClass,
        @Required @NotNull String author,
        @Required @NotNull String expectedPluginClass,
        boolean reloadable
) {

    private static final String FILE_NAME = "module-manifest.yml";

    /**
     * Reads the manifest from a module jar without loading any of its classes.
     *
     * @return the manifest, or empty if the jar has none and so is not a module
     * @throws IOException if the jar or its manifest cannot be read
     */
    public static @NotNull Optional<ModuleManifest> readFrom(@NotNull Path jar) throws IOException {
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            JarEntry entry = jarFile.getJarEntry(FILE_NAME);
            if (entry == null || entry.isDirectory()) {
                return Optional.empty();
            }
            String contents;
            try (InputStream in = jarFile.getInputStream(entry)) {
                contents = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return Optional.ofNullable(YamlConfigurationLoader.builder()
                    .buildAndLoadString(contents)
                    .get(ModuleManifest.class));
        }
    }
}
