package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/** Builds the small jars the updater tests move around. */
final class TestJars {

    private static final String MARKER = "marker.txt";

    private TestJars() {
    }

    static Path plugin(Path file, String name, String version, String apiVersion) throws IOException {
        return jar(file, Map.of("paper-plugin.yml", "name: " + name + "\nversion: \"" + version
                + "\"\nmain: a.B\napi-version: \"" + apiVersion + "\"\n"));
    }

    /** @param marker text that tells two builds of the same module apart; see {@link #marker} */
    static Path module(Path file, String moduleName, String hostClass, String marker) throws IOException {
        return jar(file, Map.of(
                "module-manifest.yml", "module-name: " + moduleName + "\nentry-class: a.B\nauthor: me\n"
                        + "expected-plugin-class: " + hostClass + "\nreloadable: false\n",
                MARKER, marker));
    }

    static String marker(Path moduleJar) throws IOException {
        try (JarFile jar = new JarFile(moduleJar.toFile())) {
            return new String(jar.getInputStream(jar.getEntry(MARKER)).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static Path jar(Path file, Map<String, String> entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return file;
    }
}
