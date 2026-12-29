package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StagingAreaTest {

    private static final String HOST = "a.Realty";
    private static final String CHAT = "chat-adapter";
    private static final UpdateSource SOURCE = new UpdateSource("o/r", "realty-paper-{version}-all.jar",
            Map.of(CHAT, "chat-adapter-{version}-all.jar", "query", "query-{version}.jar"));
    private static final ReleaseVersion V27 = ReleaseVersion.parse("2.7.0").orElseThrow();
    private static final ReleaseVersion V28 = ReleaseVersion.parse("2.8.0").orElseThrow();
    private static final ReleaseVersion V29 = ReleaseVersion.parse("2.9.0").orElseThrow();

    @TempDir
    private Path root;
    private Path updates;
    private Path modules;
    private Path updateFolder;
    private final List<Level> logged = new ArrayList<>();
    private StagingArea area;

    @BeforeEach
    void setUp() throws IOException {
        this.updates = this.root.resolve("plugins/Realty/updates");
        this.modules = Files.createDirectories(this.root.resolve("plugins/Realty/modules"));
        this.updateFolder = this.root.resolve("plugins/update");
        this.area = area(this.updateFolder);
    }

    private StagingArea area(@Nullable Path folder) {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                StagingAreaTest.this.logged.add(record.getLevel());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return new StagingArea(this.updates, this.modules, folder, "Realty", HOST, SOURCE, logger);
    }

    /** Downloads are simulated by building the jars in the work folder, as the updater does. */
    private void stage(ReleaseVersion version, String... moduleNames) throws IOException {
        Path work = this.area.emptyWorkFolder();
        Path plugin = TestJars.plugin(work.resolve("p.jar"), "Realty", version.toString(), "26.1");
        Map<String, Path> staged = new HashMap<>();
        for (String module : moduleNames) {
            staged.put(module, TestJars.module(work.resolve(module), module, HOST, "from " + version));
        }
        this.area.stage(version, plugin, staged);
    }

    private Path installed(String fileName, String module, String marker) throws IOException {
        return TestJars.module(this.modules.resolve(fileName), module, HOST, marker);
    }

    private static List<String> names(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    // --- installed modules ---

    @Test
    void findsTheInstalledModulesThisSourcePublishes() throws IOException {
        installed("renamed.jar", CHAT, "x");
        installed("third.jar", "third-party", "x");
        TestJars.module(this.modules.resolve("nested/query.jar"), "query", HOST, "x");
        Files.writeString(this.modules.resolve("broken.jar"), "not a zip");
        assertEquals(Set.of(CHAT, "query"), this.area.installedModules());
    }

    @Test
    void ignoresAModuleBuiltForAnotherHost() throws IOException {
        TestJars.module(this.modules.resolve("chat.jar"), CHAT, "a.Other", "x");
        assertEquals(Set.of(), this.area.installedModules());
    }

    @Test
    void findsNothingWithoutAModuleFolder() throws IOException {
        Files.delete(this.modules);
        assertEquals(Set.of(), this.area.installedModules());
    }

    // --- staging ---

    @Test
    void stagesThePluginForPaperAndTheModulesBesideIt() throws IOException {
        stage(V28, CHAT);
        assertEquals(List.of("realty-paper-2.8.0-all.jar"), names(this.updateFolder));
        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.updates.resolve("2.8.0")));
        assertTrue(this.area.isStaged(V28, Set.of()));
        assertFalse(this.area.isStaged(V29, Set.of()));
    }

    @Test
    void marksAnUpdateWithoutModulesToo() throws IOException {
        stage(V28);
        assertTrue(Files.isDirectory(this.updates.resolve("2.8.0")));
        assertTrue(this.area.isStaged(V28, Set.of()));
    }

    @Test
    void replacesAnUpdateThatIsStillWaiting() throws IOException {
        stage(V28, CHAT);
        stage(V29, CHAT);
        assertEquals(List.of("realty-paper-2.9.0-all.jar"), names(this.updateFolder));
        assertFalse(Files.exists(this.updates.resolve("2.8.0")));
        assertTrue(this.area.isStaged(V29, Set.of()));
    }

    @Test
    @DisplayName("an admin's own jar for this plugin blocks staging, even under our file name")
    void leavesAnAdminsJarAlone() throws IOException {
        Path own = TestJars.plugin(this.updateFolder.resolve("realty-paper-2.8.0-all.jar"), "Realty", "2.8.0-custom", "26.1");
        byte[] before = Files.readAllBytes(own);
        assertThrows(IOException.class, () -> stage(V28));
        assertEquals(List.of("realty-paper-2.8.0-all.jar"), names(this.updateFolder));
        assertTrue(Arrays.equals(before, Files.readAllBytes(own)));
        assertFalse(this.area.isStaged(V28, Set.of()));
    }

    @Test
    void ignoresOtherPluginsWaitingInTheUpdateFolder() throws IOException {
        TestJars.plugin(this.updateFolder.resolve("other.jar"), "Other", "1.0", "26.1");
        stage(V28);
        assertEquals(List.of("other.jar", "realty-paper-2.8.0-all.jar"), names(this.updateFolder));
    }

    @Test
    void explainsADisabledUpdateFolder() {
        this.area = area(null);
        IOException failure = assertThrows(IOException.class, () -> stage(V28));
        assertTrue(failure.getMessage().contains("settings.update-folder"), failure.getMessage());
    }

    @Test
    @DisplayName("the plugin jar is placed last, so a failure before it leaves Paper nothing to install")
    void placesNoPluginJarWhenAModuleCannotBePlaced() throws IOException {
        Path work = this.area.emptyWorkFolder();
        Path plugin = TestJars.plugin(work.resolve("p.jar"), "Realty", "2.8.0", "26.1");
        assertThrows(IOException.class, () -> this.area.stage(V28, plugin, Map.of(CHAT, work.resolve("missing.jar"))));
        assertEquals(List.of(), names(this.updateFolder));
        assertFalse(this.area.isStaged(V28, Set.of()));
    }

    @Test
    void isNotStagedWhenThePluginJarCannotBePlaced() throws IOException {
        Files.writeString(this.updateFolder, "a file where the folder should be");
        assertThrows(IOException.class, () -> stage(V28, CHAT));
        assertFalse(this.area.isStaged(V28, Set.of()));
    }

    // --- applying ---

    @Test
    void replacesEveryCopyOfAnInstalledModule() throws IOException {
        stage(V28, CHAT);
        installed("chat-adapter-2.7.0-all.jar", CHAT, "old");
        installed("chat-adapter.jar", CHAT, "old");

        this.area.applyModules(V28);

        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.modules));
        assertEquals("from 2.8.0", TestJars.marker(this.modules.resolve("chat-adapter-2.8.0-all.jar")));
        assertEquals(List.of(), names(this.updates));
    }

    @Test
    void replacesAModuleThatAlreadyHasTheNewFileName() throws IOException {
        stage(V28, CHAT);
        Path jar = installed("chat-adapter-2.8.0-all.jar", CHAT, "old");
        this.area.applyModules(V28);
        assertEquals("from 2.8.0", TestJars.marker(jar));
    }

    @Test
    void appliesToAPluginThatWritesTheSameVersionDifferently() throws IOException {
        stage(V28, CHAT);
        installed("chat.jar", CHAT, "old");
        this.area.applyModules(ReleaseVersion.parse("2.8").orElseThrow());
        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.modules));
    }

    @Test
    void doesNotBringBackAModuleRemovedWhileWaiting() throws IOException {
        stage(V28, CHAT);
        installed("third.jar", "third-party", "x");
        this.area.applyModules(V28);
        assertEquals(List.of("third.jar"), names(this.modules));
        assertEquals(List.of(), names(this.updates));
    }

    @Test
    void keepsAnUpdatePaperHasNotInstalledYet() throws IOException {
        stage(V28, CHAT);
        this.area.emptyWorkFolder();
        installed("chat.jar", CHAT, "old");

        this.area.applyModules(V27);

        assertEquals("old", TestJars.marker(this.modules.resolve("chat.jar")));
        assertEquals(List.of("2.8.0"), names(this.updates));
        assertTrue(this.area.isStaged(V28, Set.of()));
    }

    @Test
    void clearsAnUpdateWhosePluginJarIsGone() throws IOException {
        stage(V28, CHAT);
        installed("chat.jar", CHAT, "old");
        Files.delete(this.updateFolder.resolve("realty-paper-2.8.0-all.jar"));

        this.area.applyModules(V27);

        assertEquals("old", TestJars.marker(this.modules.resolve("chat.jar")));
        assertEquals(List.of(), names(this.updates));
    }

    @Test
    @DisplayName("finishes a swap that was interrupted between adding the new jar and removing the old")
    void resumesAnInterruptedSwap() throws IOException {
        stage(V28, CHAT);
        installed("chat-adapter-2.7.0-all.jar", CHAT, "old");
        installed("chat-adapter-2.8.0-all.jar", CHAT, "from 2.8.0");
        this.area.applyModules(V28);
        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.modules));
    }

    @Test
    void keepsBothCopiesWhenASwapFails() throws IOException {
        stage(V28, CHAT, "query");
        installed("chat.jar", CHAT, "old");
        installed("query.jar", "query", "old");
        // A non-empty directory cannot be replaced by a file.
        Files.createDirectories(this.modules.resolve("chat-adapter-2.8.0-all.jar/child"));

        assertDoesNotThrow(() -> this.area.applyModules(V28));

        assertTrue(this.logged.contains(Level.SEVERE));
        assertEquals(List.of("chat-adapter-2.8.0-all.jar", "chat.jar", "query-2.8.0.jar"), names(this.modules));
        assertEquals("old", TestJars.marker(this.modules.resolve("chat.jar")));
        assertTrue(Files.exists(this.updates.resolve("2.8.0/chat-adapter-2.8.0-all.jar")));
    }

    @Test
    @DisplayName("a module jar that cannot be read may be the one to update, so the update is kept")
    void keepsTheUpdateWhenAnInstalledJarCannotBeRead() throws IOException {
        stage(V28, CHAT);
        Files.writeString(this.modules.resolve("chat.jar"), "unreadable");
        this.area.applyModules(V28);
        assertTrue(this.logged.contains(Level.SEVERE));
        assertTrue(Files.exists(this.updates.resolve("2.8.0/chat-adapter-2.8.0-all.jar")));
    }

    @Test
    void warnsAboutAnInstalledModuleTheUpdateDoesNotContain() throws IOException {
        stage(V28, CHAT);
        installed("chat.jar", CHAT, "old");
        installed("query.jar", "query", "old");
        this.area.applyModules(V28);
        assertTrue(this.logged.contains(Level.WARNING));
        assertEquals(List.of("chat-adapter-2.8.0-all.jar", "query.jar"), names(this.modules));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS) // Only Windows refuses to delete a file that is open.
    void appliesModulesEvenWhenLeftoversCannotBeDeleted() throws IOException {
        stage(V28, CHAT);
        installed("chat.jar", CHAT, "old");
        Path leftover = Files.writeString(this.area.emptyWorkFolder().resolve("a.jar"), "x");
        try (FileInputStream lock = new FileInputStream(leftover.toFile())) {
            this.area.applyModules(V28);
        }
        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.modules));
        assertFalse(Files.exists(this.updates.resolve("2.8.0")));
    }

    @Test
    void doesNothingWhenNothingWasEverStaged() {
        assertDoesNotThrow(() -> this.area.applyModules(V28));
        assertEquals(List.of(), this.logged);
    }
}
