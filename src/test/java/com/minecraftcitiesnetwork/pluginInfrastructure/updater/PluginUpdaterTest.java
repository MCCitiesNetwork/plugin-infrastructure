package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import com.google.gson.JsonObject;
import com.minecraftcitiesnetwork.pluginInfrastructure.updater.UpdateStatus.State;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginUpdaterTest {

    private static final String HOST = "a.Realty";
    private static final String CHAT = "chat-adapter";
    private static final String LIST = "/repos/o/r/releases";
    private static final UpdateSource SOURCE = new UpdateSource("o/r", "realty-paper-{version}-all.jar",
            Map.of(CHAT, "chat-adapter-{version}-all.jar"));

    @TempDir
    private Path root;
    private Path dataFolder;
    private Path modules;
    private Path updateFolder;
    private FakeGitHub gitHub;
    private final List<UpdateStatus> announced = new CopyOnWriteArrayList<>();
    private final List<PluginUpdater> open = new ArrayList<>();
    private Executor mainThread = Runnable::run;
    private Duration downloadLimit = Duration.ofSeconds(30);

    @BeforeEach
    void setUp() throws IOException {
        this.dataFolder = this.root.resolve("plugins/Realty");
        this.modules = this.dataFolder.resolve("modules");
        this.updateFolder = this.root.resolve("plugins/update");
        this.gitHub = new FakeGitHub();
        TestJars.module(this.modules.resolve("chat-adapter-2.7.0-all.jar"), CHAT, HOST, "old");
    }

    @AfterEach
    void tearDown() {
        this.open.forEach(PluginUpdater::close);
        this.gitHub.close();
    }

    private PluginUpdater updater(String installed, @Nullable String mode, @Nullable String pin) {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        PluginUpdater updater = new PluginUpdater(
                new PluginUpdater.Host("Realty", installed, HOST, this.dataFolder, this.updateFolder, "26.3", logger,
                        this.mainThread),
                SOURCE, new UpdateSettings(mode, 0, pin), this.modules, this.announced::add,
                new GitHubReleases(this.gitHub.uri(""), this.downloadLimit), Duration.ZERO);
        this.open.add(updater);
        return updater;
    }

    private JsonObject file(Path jar, String name) throws IOException {
        byte[] bytes = Files.readAllBytes(jar);
        this.gitHub.serve("/files/" + name, 200, bytes);
        return FakeGitHub.asset(name, bytes.length, "sha256:" + FakeGitHub.sha256(bytes),
                this.gitHub.uri("/files/" + name));
    }

    /** A complete release whose files also serve correctly; the arguments let a test spoil one. */
    private JsonObject release(String version, String pluginName, String pluginVersion, String apiVersion,
                               String moduleName, String moduleHost) throws IOException {
        Path build = this.root.resolve("build-" + version);
        return FakeGitHub.release("v" + version,
                file(TestJars.plugin(build.resolve("p.jar"), pluginName, pluginVersion, apiVersion),
                        "realty-paper-" + version + "-all.jar"),
                file(TestJars.module(build.resolve("m.jar"), moduleName, moduleHost, "new"),
                        "chat-adapter-" + version + "-all.jar"));
    }

    private JsonObject release(String version) throws IOException {
        return release(version, "Realty", version, "26.1.2", CHAT, HOST);
    }

    private void publish(JsonObject... releases) {
        this.gitHub.serve(LIST, 200, FakeGitHub.json(releases));
    }

    private static UpdateStatus get(CompletableFuture<UpdateStatus> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out");
            Thread.sleep(10);
        }
    }

    private List<State> announcedStates() {
        return this.announced.stream().map(UpdateStatus::state).toList();
    }

    private void assertNothingInstalledOrStaged() throws IOException {
        assertEquals(List.of("chat-adapter-2.7.0-all.jar"), names(this.modules));
        assertEquals("old", TestJars.marker(this.modules.resolve("chat-adapter-2.7.0-all.jar")));
        assertEquals(List.of(), names(this.updateFolder));
        assertEquals(List.of(), names(this.dataFolder.resolve("updates")));
    }

    private static List<String> names(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    // --- checking ---

    @Test
    void announcesANewReleaseOnceAndDownloadsNothing() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "notify", null);
        assertEquals(State.UNKNOWN, updater.status().state());

        for (int i = 0; i < 3; i++) {
            get(updater.runScheduledCheck());
        }

        UpdateStatus expected = new UpdateStatus(State.AVAILABLE, "2.7.0", "2.8.0",
                "https://github.com/o/r/releases/tag/v2.8.0", null);
        assertEquals(List.of(expected), this.announced);
        assertEquals(expected, updater.status());
        assertEquals(0, this.gitHub.requestsTo("/files/"));
    }

    @Test
    @DisplayName("an outage neither hides a known update nor announces it again afterwards")
    void remembersAnUpdateThroughAnOutage() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "notify", null);
        get(updater.checkNow());

        this.gitHub.serve(LIST, 500, "down");
        assertEquals(State.FAILED, get(updater.checkNow()).state());
        assertEquals(State.FAILED, get(updater.checkNow()).state());
        assertEquals(State.AVAILABLE, updater.status().state());

        publish(release("2.8.0"));
        assertEquals(State.AVAILABLE, get(updater.checkNow()).state());
        assertEquals(List.of(State.AVAILABLE, State.FAILED), announcedStates());
    }

    @Test
    void survivesAnAnswerThatIsNotJson() throws Exception {
        this.gitHub.serve(LIST, 200, "<html>Sorry</html>");
        PluginUpdater updater = updater("2.7.0", "notify", null);
        UpdateStatus failed = get(updater.checkNow());
        assertEquals(State.FAILED, failed.state());
        assertNotNull(failed.message());
        publish(release("2.8.0"));
        assertEquals(State.AVAILABLE, get(updater.checkNow()).state());
    }

    @Test
    void checksOnItsOwnAfterStart() throws Exception {
        publish(release("2.8.0"));
        updater("2.7.0", "notify", null).start();
        await(() -> announcedStates().equals(List.of(State.AVAILABLE)));
    }

    @Test
    void makesNoScheduledRequestWhenOff() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "off", null);
        updater.start();
        assertEquals(State.AVAILABLE, get(updater.checkNow()).state());
        assertEquals(1, this.gitHub.requests.size(), "only the requested check may reach GitHub");
    }

    @Test
    void cannotCheckForAnUnversionedBuild() throws Exception {
        PluginUpdater updater = updater("dev-build", "auto", null);
        updater.start();
        assertEquals(State.FAILED, get(updater.checkNow()).state());
        assertEquals(State.FAILED, get(updater.stage()).state());
        assertEquals(List.of(), this.gitHub.requests);
    }

    // --- downloading ---

    @Test
    void stagesOnRequestAndDownloadsOnlyOnce() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "notify", null);

        assertEquals(State.STAGED, get(updater.stage()).state());
        assertEquals(State.STAGED, get(updater.stage()).state());
        assertEquals(State.STAGED, get(updater.checkNow()).state());

        assertEquals(2, this.gitHub.requestsTo("/files/"));
        assertEquals(List.of("realty-paper-2.8.0-all.jar"), names(this.updateFolder));
        assertEquals(List.of("2.8.0"), names(this.dataFolder.resolve("updates")));
        assertEquals("old", TestJars.marker(this.modules.resolve("chat-adapter-2.7.0-all.jar")));
    }

    @Test
    @DisplayName("a module installed while an update waits is added to it, so versions never mix")
    void stagesAgainForAModuleInstalledMeanwhile() throws Exception {
        Path chat = this.modules.resolve("chat-adapter-2.7.0-all.jar");
        Files.delete(chat);
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "notify", null);
        assertEquals(State.STAGED, get(updater.stage()).state());

        TestJars.module(chat, CHAT, HOST, "old");

        assertEquals(State.AVAILABLE, get(updater.checkNow()).state());
        assertEquals(State.STAGED, get(updater.stage()).state());
        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.dataFolder.resolve("updates/2.8.0")));
    }

    @Test
    @DisplayName("a release withdrawn after it was staged still installs, so the admin is told")
    void saysThatAWithdrawnReleaseIsStillWaiting() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "notify", null);
        get(updater.stage());
        publish(release("2.7.0"));
        UpdateStatus result = get(updater.checkNow());
        assertEquals(State.UP_TO_DATE, result.state());
        assertNotNull(result.message());
        assertTrue(result.message().contains("2.8.0"), result.message());
    }

    @Test
    void keepsWorkingAfterAStalledList() throws Exception {
        this.gitHub.stall(LIST);
        this.downloadLimit = Duration.ofMillis(500);
        PluginUpdater updater = updater("2.7.0", "notify", null);
        assertEquals(State.FAILED, get(updater.checkNow()).state());
        publish(release("2.8.0"));
        assertEquals(State.AVAILABLE, get(updater.checkNow()).state());
    }

    @Test
    void hasNothingToStageWhenUpToDate() throws Exception {
        publish(release("2.7.0"));
        assertEquals(State.UP_TO_DATE, get(updater("2.7.0", "notify", null).stage()).state());
        assertNothingInstalledOrStaged();
    }

    private void assertRejected(JsonObject release) throws Exception {
        publish(release);
        PluginUpdater updater = updater("2.7.0", "notify", null);
        UpdateStatus result = get(updater.stage());
        assertEquals(State.FAILED, result.state());
        assertEquals("2.8.0", result.newVersion());
        assertEquals(State.AVAILABLE, updater.status().state());
        assertNothingInstalledOrStaged();
    }

    @Test
    void rejectsAnotherPluginsJar() throws Exception {
        assertRejected(release("2.8.0", "Other", "2.8.0", "26.1.2", CHAT, HOST));
    }

    @Test
    @DisplayName("a jar built with the wrong version would be downloaded again after every restart")
    void rejectsAJarWithAnotherVersion() throws Exception {
        assertRejected(release("2.8.0", "Realty", "2.7.0", "26.1.2", CHAT, HOST));
    }

    @Test
    void rejectsAJarForANewerServer() throws Exception {
        assertRejected(release("2.8.0", "Realty", "2.8.0", "26.4", CHAT, HOST));
    }

    @Test
    void rejectsTheWrongModule() throws Exception {
        assertRejected(release("2.8.0", "Realty", "2.8.0", "26.1.2", "query", HOST));
    }

    @Test
    void rejectsAModuleForAnotherHost() throws Exception {
        assertRejected(release("2.8.0", "Realty", "2.8.0", "26.1.2", CHAT, "a.Other"));
    }

    @Test
    void downloadsNothingWhenAnAdminsJarIsInTheWay() throws Exception {
        TestJars.plugin(this.updateFolder.resolve("mine.jar"), "Realty", "2.7.5", "26.1");
        publish(release("2.8.0"));
        assertEquals(State.FAILED, get(updater("2.7.0", "notify", null).stage()).state());
        assertEquals(0, this.gitHub.requestsTo("/files/"));
        assertEquals(List.of("mine.jar"), names(this.updateFolder));
    }

    // --- auto ---

    @Test
    void stagesByItselfInAutoWithOneAnnouncement() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "auto", null);
        updater.start();
        await(() -> updater.status().state() == State.STAGED);
        get(updater.runScheduledCheck());
        assertEquals(List.of(State.STAGED), announcedStates());
    }

    @Test
    void announcesARepeatedAutoFailureOnce() throws Exception {
        publish(release("2.8.0", "Realty", "2.7.0", "26.1.2", CHAT, HOST));
        PluginUpdater updater = updater("2.7.0", "auto", null);
        for (int i = 0; i < 3; i++) {
            assertEquals(State.FAILED, get(updater.runScheduledCheck()).state());
        }
        assertEquals(List.of(State.AVAILABLE, State.FAILED), announcedStates());
    }

    @Test
    void neverReplacesASnapshotByItself() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.1-SNAPSHOT", "auto", null);
        assertEquals(State.AVAILABLE, get(updater.runScheduledCheck()).state());
        assertEquals(0, this.gitHub.requestsTo("/files/"));
        assertEquals(State.STAGED, get(updater.stage()).state());
    }

    // --- pinning ---

    @Test
    void stagesThePinnedVersionInsteadOfTheNewest() throws Exception {
        publish(release("2.9.0"), release("2.8.0"));
        UpdateStatus result = get(updater("2.7.0", "notify", "2.8.0").stage());
        assertEquals(State.STAGED, result.state());
        assertEquals("2.8.0", result.newVersion());
    }

    @Test
    void staysOnThePinnedVersion() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "auto", "2.7.0");
        assertEquals(State.UP_TO_DATE, get(updater.runScheduledCheck()).state());
        assertNothingInstalledOrStaged();
    }

    @Test
    void neverDowngradesToAPin() throws Exception {
        publish(release("2.8.0"), release("2.6.0"));
        UpdateStatus result = get(updater("2.7.0", "auto", "2.6.0").stage());
        assertEquals(State.UP_TO_DATE, result.state());
        assertTrue(result.message().contains("2.6.0"), result.message());
        assertNothingInstalledOrStaged();
    }

    @Test
    void failsOnAnUnusablePinInsteadOfTakingTheNewest() throws Exception {
        publish(release("2.8.0"));
        UpdateStatus absent = get(updater("2.7.0", "auto", "3.0.0").stage());
        assertEquals(State.FAILED, absent.state());
        assertTrue(absent.message().contains("3.0.0"), absent.message());

        int requests = this.gitHub.requests.size();
        UpdateStatus invalid = get(updater("2.7.0", "auto", "newest").stage());
        assertEquals(State.FAILED, invalid.state());
        assertTrue(invalid.message().contains("newest"), invalid.message());
        assertEquals(requests, this.gitHub.requests.size());
        assertNothingInstalledOrStaged();
    }

    // --- closing ---

    @Test
    void closesPromptlyDuringADownload() throws Exception {
        publish(release("2.8.0"));
        this.gitHub.stall("/files/realty-paper-2.8.0-all.jar");
        PluginUpdater updater = updater("2.7.0", "notify", null);
        CompletableFuture<UpdateStatus> running = updater.stage();
        CompletableFuture<UpdateStatus> queued = updater.checkNow();
        await(() -> this.gitHub.requestsTo("/files/") == 1);
        this.announced.clear();

        assertTimeoutPreemptively(Duration.ofSeconds(5), updater::close);

        assertTrue(running.isCompletedExceptionally());
        assertTrue(queued.isCompletedExceptionally());
        assertTrue(updater.checkNow().isCompletedExceptionally());
        assertEquals(List.of(), this.announced);
        assertEquals(List.of(), names(this.updateFolder));
        updater.close();
    }

    @Test
    @DisplayName("an announcement already queued for the main thread is dropped by close")
    void deliversNothingAfterClose() throws Exception {
        List<Runnable> queue = new CopyOnWriteArrayList<>();
        this.mainThread = queue::add;
        publish(release("2.8.0"));
        PluginUpdater updater = updater("2.7.0", "notify", null);
        get(updater.checkNow());
        assertFalse(queue.isEmpty());
        updater.close();
        queue.forEach(Runnable::run);
        assertEquals(List.of(), this.announced);
    }

    @Test
    void startsOnlyOnce() {
        PluginUpdater updater = updater("2.7.0", "off", null);
        updater.start();
        assertThrows(IllegalStateException.class, updater::start);
    }

    // --- the whole way ---

    @Test
    void updatesPluginAndModulesAcrossARestart() throws Exception {
        publish(release("2.8.0"));
        PluginUpdater before = updater("2.7.0", "notify", null);
        get(before.stage());
        before.close();

        // Paper's part of the restart: it moves the jar out of its update folder.
        Files.move(this.updateFolder.resolve("realty-paper-2.8.0-all.jar"),
                this.root.resolve("plugins/realty-paper-2.8.0-all.jar"));
        PluginUpdater after = updater("2.8.0", "notify", null);
        after.applyStagedModules();

        assertEquals(List.of("chat-adapter-2.8.0-all.jar"), names(this.modules));
        assertEquals("new", TestJars.marker(this.modules.resolve("chat-adapter-2.8.0-all.jar")));
        assertEquals(List.of(), names(this.dataFolder.resolve("updates")));
        assertEquals(State.UP_TO_DATE, get(after.checkNow()).state());
    }
}
