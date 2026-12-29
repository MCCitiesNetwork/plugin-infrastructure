package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ReleaseSelectorTest {

    private static final UpdateSource SOURCE = new UpdateSource("o/r", "realty-paper-{version}-all.jar",
            Map.of("chat-adapter", "chat-adapter-{version}-all.jar"));
    private static final Set<String> CHAT = Set.of("chat-adapter");

    private static ReleaseVersion version(String text) {
        return ReleaseVersion.parse(text).orElseThrow();
    }

    /** A release with the given files, all of them with a hash. */
    private static Release release(String version, String... files) {
        Map<String, Release.Asset> assets = new HashMap<>();
        for (String file : files) {
            assets.put(file, new Release.Asset(file, 1, "abc", URI.create("https://example.invalid/" + file)));
        }
        return new Release(version(version), "https://example.invalid", assets);
    }

    private static Release complete(String version) {
        return release(version, "realty-paper-" + version + "-all.jar", "chat-adapter-" + version + "-all.jar");
    }

    private static ReleaseSelector.Selection select(Set<String> installed, @Nullable String pin, Release... releases) {
        return ReleaseSelector.select(List.of(releases), version("2.7.0"), SOURCE, installed,
                pin == null ? null : version(pin));
    }

    private static @Nullable String chosen(ReleaseSelector.Selection selection) {
        return selection.release() == null ? null : selection.release().version().toString();
    }

    @Test
    void picksTheNewestWhateverTheOrder() {
        assertEquals("2.9.0", chosen(select(CHAT, null, complete("2.8.0"), complete("2.9.0"), complete("2.6.0"))));
    }

    @Test
    void picksNothingWithoutANewerRelease() {
        ReleaseSelector.Selection selection = select(CHAT, null, complete("2.7.0"), complete("2.6.0"));
        assertNull(chosen(selection));
        assertEquals(Map.of(), selection.incomplete());
    }

    @Test
    void passesOverAReleaseWithoutThePluginJar() {
        ReleaseSelector.Selection selection = select(Set.of(), null, release("2.9.0"), complete("2.8.0"));
        assertEquals("2.8.0", chosen(selection));
        assertEquals(Map.of(version("2.9.0"), List.of("realty-paper-2.9.0-all.jar")), selection.incomplete());
    }

    @Test
    void countsAFileWithoutAHashAsMissing() {
        String name = "realty-paper-2.8.0-all.jar";
        Release release = new Release(version("2.8.0"), "u",
                Map.of(name, new Release.Asset(name, 1, null, URI.create("https://example.invalid"))));
        ReleaseSelector.Selection selection = select(Set.of(), null, release);
        assertNull(chosen(selection));
        assertEquals(List.of(name), selection.incomplete().get(version("2.8.0")));
    }

    @Test
    void needsAModulesFileOnlyWhereThatModuleIsInstalled() {
        Release withoutChat = release("2.8.0", "realty-paper-2.8.0-all.jar");
        assertEquals("2.8.0", chosen(select(Set.of(), null, withoutChat)));
        ReleaseSelector.Selection selection = select(CHAT, null, withoutChat);
        assertNull(chosen(selection));
        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), selection.incomplete().get(version("2.8.0")));
    }

    @Test
    void ignoresAnInstalledModuleTheSourceDoesNotPublish() {
        assertEquals("2.8.0", chosen(select(Set.of("third-party"), null, complete("2.8.0"))));
    }

    @Test
    void picksOnlyThePinnedVersion() {
        assertEquals("2.8.0", chosen(select(CHAT, "2.8.0", complete("2.9.0"), complete("2.8.0"))));
    }

    @Test
    @DisplayName("a pin never downgrades or reinstalls")
    void doesNotPickAPinThatIsNotNewer() {
        assertNull(chosen(select(CHAT, "2.7.0", complete("2.8.0"), complete("2.7.0"))));
        assertNull(chosen(select(CHAT, "2.6.0", complete("2.8.0"), complete("2.6.0"))));
    }

    @Test
    void neverFallsBackFromAnIncompletePin() {
        ReleaseSelector.Selection selection =
                select(CHAT, "2.9.0", release("2.10.0"), release("2.9.0"), complete("2.8.0"));
        assertNull(chosen(selection));
        assertEquals(Set.of(version("2.9.0")), selection.incomplete().keySet());
    }
}
