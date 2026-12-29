package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginJarTest {

    private static final String PAPER = "name: Realty\nversion: \"2.8.0\"\napi-version: \"26.1.2\"\n";
    private static final String BUKKIT = "name: Legacy\nversion: 1.0.0\n";

    @TempDir
    private Path dir;

    private PluginJar read(Map<String, String> entries) throws IOException {
        return PluginJar.read(TestJars.jar(this.dir.resolve("a.jar"), entries));
    }

    @Test
    void readsEitherDescriptorAndPrefersPapers() throws IOException {
        assertEquals(new PluginJar("Realty", "2.8.0", "26.1.2"), read(Map.of("paper-plugin.yml", PAPER)));
        assertEquals(new PluginJar("Legacy", "1.0.0", null), read(Map.of("plugin.yml", BUKKIT)));
        assertEquals("Realty", read(Map.of("plugin.yml", BUKKIT, "paper-plugin.yml", PAPER)).name());
    }

    @Test
    void rejectsAFileThatIsNotAPlugin() throws IOException {
        assertThrows(IOException.class, () -> read(Map.of("other.yml", PAPER)));
        assertThrows(IOException.class, () -> read(Map.of("plugin.yml", "version: 1.0.0\n")));
        assertThrows(IOException.class, () -> read(Map.of("plugin.yml", "name: [unclosed\n")));
        Path text = Files.writeString(this.dir.resolve("text.jar"), "not a zip");
        assertThrows(IOException.class, () -> PluginJar.read(text));
    }

    @Test
    @DisplayName("an unquoted api-version, which YAML reads as a number, is still usable")
    void readsAnUnquotedApiVersion() throws IOException {
        assertTrue(read(Map.of("plugin.yml", BUKKIT + "api-version: 1.20\n")).supports("1.20.4"));
    }

    @ParameterizedTest
    @CsvSource({"26.1.2,26.3,true", "26.3,26.3,true", "26.3,26.1.2,false", ",26.3,true", "odd,26.3,true", "26.3,odd,true"})
    void supportsServersAtLeastAsNewAsItsApi(String apiVersion, String server, boolean supported) {
        assertEquals(supported, new PluginJar("a", "1", apiVersion).supports(server));
    }
}
