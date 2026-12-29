package com.minecraftcitiesnetwork.pluginInfrastructure.modules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ModuleManifestTest {

    @TempDir
    private Path dir;

    private Path jar(String entry, String content) throws IOException {
        Path file = this.dir.resolve("module.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new JarEntry(entry));
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return file;
    }

    @Test
    void readsTheManifest() throws IOException {
        Path jar = jar("module-manifest.yml", "module-name: chat\nentry-class: a.B\nauthor: me\n"
                + "expected-plugin-class: a.Host\nreloadable: true\n");
        assertEquals(Optional.of(new ModuleManifest("chat", "a.B", "me", "a.Host", true)), ModuleManifest.readFrom(jar));
    }

    @Test
    void isEmptyForAJarWithoutOne() throws IOException {
        assertEquals(Optional.empty(), ModuleManifest.readFrom(jar("other.yml", "a: b")));
    }

    @Test
    void failsForAFileThatIsNotAJar() throws IOException {
        Path text = Files.writeString(this.dir.resolve("text.jar"), "not a zip");
        assertThrows(IOException.class, () -> ModuleManifest.readFrom(text));
    }
}
