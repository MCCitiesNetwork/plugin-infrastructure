package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReleaseVersionTest {

    private static ReleaseVersion version(String text) {
        return ReleaseVersion.parse(text).orElseThrow();
    }

    private static void assertOlder(String older, String newer) {
        assertTrue(version(older).compareTo(version(newer)) < 0, older + " < " + newer);
        assertTrue(version(newer).compareTo(version(older)) > 0, newer + " > " + older);
    }

    @Test
    void dropsTheLeadingV() {
        assertEquals("1.5.0", version("v1.5.0").toString());
    }

    @Test
    void comparesPartsAsNumbers() {
        assertOlder("1.9.9", "1.10.0");
    }

    @Test
    void treatsAMissingPartAsZero() {
        assertEquals(0, version("2.0").compareTo(version("2.0.0")));
        assertEquals(version("2.0"), version("2.0.0"));
        assertEquals(version("2.0").hashCode(), version("2.0.0").hashCode());
    }

    @Test
    void ordersASuffixBelowTheSameVersionWithoutOne() {
        assertOlder("2.7.1-SNAPSHOT", "2.7.1");
        assertOlder("2.7.0", "2.7.1-SNAPSHOT");
    }

    @Test
    void recognisesSnapshots() {
        assertTrue(version("2.7.1-SNAPSHOT").isSnapshot());
        assertFalse(version("2.7.1").isSnapshot());
        assertFalse(version("2.7.1-rc1").isSnapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest", "", "1..2", "1.0/../../x", "1.0-a/b", "99999999999999999999.0"})
    void rejectsTextThatIsNotAVersion(String text) {
        assertTrue(ReleaseVersion.parse(text).isEmpty());
    }
}
