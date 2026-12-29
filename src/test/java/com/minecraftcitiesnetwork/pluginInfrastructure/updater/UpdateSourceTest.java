package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UpdateSourceTest {

    private static final String PLUGIN = "realty-paper-{version}-all.jar";

    @Test
    void fillsInTheVersion() {
        UpdateSource source = new UpdateSource("MCCitiesNetwork/realty", PLUGIN,
                Map.of("query-service", "query-service-{version}.jar"));
        ReleaseVersion version = ReleaseVersion.parse("v2.8.0").orElseThrow();
        assertEquals("realty-paper-2.8.0-all.jar", source.pluginAssetName(version));
        assertEquals("query-service-2.8.0.jar", source.moduleAssetName("query-service", version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"realty", "a/b/c", "a/b?x", "/b"})
    void rejectsABadRepository(String repository) {
        assertThrows(IllegalArgumentException.class, () -> new UpdateSource(repository, PLUGIN, Map.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"realty.jar", "realty-{version}.zip", "../realty-{version}.jar", "a\\realty-{version}.jar"})
    void rejectsABadAssetPattern(String pattern) {
        assertThrows(IllegalArgumentException.class, () -> new UpdateSource("a/b", pattern, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new UpdateSource("a/b", PLUGIN, Map.of("m", pattern)));
    }
}
