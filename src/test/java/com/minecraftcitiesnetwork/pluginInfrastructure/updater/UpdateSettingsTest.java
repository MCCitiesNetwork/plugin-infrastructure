package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpdateSettingsTest {

    /** Loads real YAML, because the type YAML gives a value is part of what is tested. */
    private static UpdateSettings load(String yaml) throws Exception {
        return YamlConfigurationLoader.builder().buildAndLoadString("updates: " + yaml)
                .node("updates").get(UpdateSettings.class);
    }

    @Test
    @DisplayName("unquoted off, which YAML reads as the boolean false, means off")
    void readsUnquotedOff() throws Exception {
        assertEquals(UpdateMode.OFF, load("{mode: off}").updateMode());
        assertEquals(UpdateMode.OFF, load("{mode: 'off'}").updateMode());
        assertFalse(load("{mode: off}").hasUnknownMode());
    }

    @Test
    void ignoresCaseInTheMode() throws Exception {
        assertEquals(UpdateMode.AUTO, load("{mode: AUTO}").updateMode());
    }

    @Test
    void defaultsToNotifyEverySixHours() throws Exception {
        UpdateSettings settings = load("{pinned-version: ''}");
        assertEquals(UpdateMode.NOTIFY, settings.updateMode());
        assertEquals(Duration.ofHours(6), settings.checkInterval());
        assertFalse(settings.hasUnknownMode());
    }

    @Test
    void fallsBackToNotifyForAnUnknownMode() throws Exception {
        UpdateSettings settings = load("{mode: sometimes}");
        assertEquals(UpdateMode.NOTIFY, settings.updateMode());
        assertTrue(settings.hasUnknownMode());
    }

    @Test
    void neverChecksMoreThanHourly() throws Exception {
        assertEquals(Duration.ofHours(1), load("{check-interval-hours: -3}").checkInterval());
        assertEquals(Duration.ofHours(2), load("{check-interval-hours: 2}").checkInterval());
    }

    @Test
    void isNotPinnedWhenMissingOrBlank() throws Exception {
        assertFalse(load("{mode: auto}").isPinned());
        assertFalse(load("{pinned-version: ' '}").isPinned());
    }

    @Test
    void readsThePin() throws Exception {
        UpdateSettings settings = load("{pinned-version: \"v2.8.0\"}");
        assertTrue(settings.isPinned());
        assertEquals("2.8.0", settings.pin().orElseThrow().toString());
    }

    @Test
    @DisplayName("a pin that is not a version still counts as pinned, so it cannot be mistaken for no pin")
    void keepsAnInvalidPin() throws Exception {
        UpdateSettings settings = load("{pinned-version: newest}");
        assertTrue(settings.isPinned());
        assertTrue(settings.pin().isEmpty());
    }
}
