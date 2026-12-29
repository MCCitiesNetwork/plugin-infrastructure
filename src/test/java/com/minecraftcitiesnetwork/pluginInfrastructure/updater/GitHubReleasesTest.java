package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static com.minecraftcitiesnetwork.pluginInfrastructure.updater.FakeGitHub.asset;
import static com.minecraftcitiesnetwork.pluginInfrastructure.updater.FakeGitHub.json;
import static com.minecraftcitiesnetwork.pluginInfrastructure.updater.FakeGitHub.release;
import static com.minecraftcitiesnetwork.pluginInfrastructure.updater.FakeGitHub.sha256;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitHubReleasesTest {

    private static final String LIST = "/repos/o/r/releases";
    private static final byte[] BODY = "jar bytes".getBytes(StandardCharsets.UTF_8);

    @TempDir
    private Path dir;
    private FakeGitHub gitHub;
    private GitHubReleases releases;

    @BeforeEach
    void setUp() throws IOException {
        this.gitHub = new FakeGitHub();
        this.releases = new GitHubReleases(this.gitHub.uri(""), Duration.ofSeconds(30));
    }

    @AfterEach
    void tearDown() {
        this.releases.close();
        this.gitHub.close();
    }

    private Release.Asset assetAt(String path, long size, String sha256) {
        return new Release.Asset("a.jar", size, sha256, this.gitHub.uri(path));
    }

    private IOException assertDownloadFails(Release.Asset asset) {
        Path target = this.dir.resolve("a.jar");
        IOException failure = assertThrows(IOException.class, () -> this.releases.download(asset, target));
        assertFalse(Files.exists(target), "a failed download must leave no file");
        return failure;
    }

    @Test
    void readsReleasesAndTheirAssets() throws Exception {
        URI url = this.gitHub.uri("/a.jar");
        this.gitHub.serve(LIST, 200, json(release("v2.8.0",
                asset("a.jar", 9, "sha256:abc123", url),
                asset("old.jar", 5, null, url),
                asset("odd.jar", 5, "md5:abc", url))));

        List<Release> found = this.releases.list("o/r");

        assertEquals(1, found.size());
        Release release = found.getFirst();
        assertEquals("2.8.0", release.version().toString());
        assertEquals("https://github.com/o/r/releases/tag/v2.8.0", release.url());
        assertEquals(new Release.Asset("a.jar", 9, "abc123", url), release.assets().get("a.jar"));
        assertNull(release.assets().get("old.jar").sha256());
        assertNull(release.assets().get("odd.jar").sha256());
        assertEquals(List.of(LIST + "?per_page=100"), this.gitHub.requests);
        assertEquals(List.of("plugin-infrastructure-updater"), this.gitHub.userAgents);
    }

    @Test
    void leavesOutDraftsPreReleasesAndTagsThatAreNotVersions() throws Exception {
        JsonObject draft = release("3.0.0");
        draft.addProperty("draft", true);
        JsonObject preRelease = release("2.9.0");
        preRelease.addProperty("prerelease", true);
        this.gitHub.serve(LIST, 200, json(draft, preRelease, release("nightly"), release("2.8.0")));

        assertEquals(Set.of("2.8.0"), Set.copyOf(this.releases.list("o/r").stream()
                .map(release -> release.version().toString()).toList()));
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 500})
    void failsOnAnErrorStatus(int status) {
        this.gitHub.serve(LIST, status, "{}");
        IOException failure = assertThrows(IOException.class, () -> this.releases.list("o/r"));
        assertTrue(failure.getMessage().contains(String.valueOf(status)), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>Sorry</html>", "{\"message\":\"no\"}", "", "[1]", "[{}]", "[{\"tag_name\":"})
    @DisplayName("an answer that is not a release list is an IOException, never an unchecked one")
    void failsOnAnUnexpectedBody(String body) {
        this.gitHub.serve(LIST, 200, body);
        assertThrows(IOException.class, () -> this.releases.list("o/r"));
    }

    @Test
    @DisplayName("a release list that stalls after its headers fails at the limit instead of hanging")
    void givesUpOnAStalledList() {
        this.gitHub.stall(LIST);
        try (GitHubReleases impatient = new GitHubReleases(this.gitHub.uri(""), Duration.ofMillis(500))) {
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(IOException.class, () -> impatient.list("o/r")));
        }
    }

    @Test
    void downloadsAVerifiedFileThroughARedirect() throws Exception {
        this.gitHub.serve("/real.jar", 200, BODY);
        this.gitHub.on("/a.jar", exchange -> {
            exchange.getResponseHeaders().add("Location", "/real.jar");
            FakeGitHub.respond(exchange, 302, new byte[0]);
        });
        Path target = this.dir.resolve("a.jar");

        this.releases.download(assetAt("/a.jar", BODY.length, sha256(BODY)), target);

        assertArrayEquals(BODY, Files.readAllBytes(target));
    }

    @Test
    void rejectsAWrongHash() {
        this.gitHub.serve("/a.jar", 200, BODY);
        assertDownloadFails(assetAt("/a.jar", BODY.length, sha256(new byte[]{1})));
    }

    @Test
    void rejectsAnAssetWithoutAHash() {
        this.gitHub.serve("/a.jar", 200, BODY);
        assertDownloadFails(assetAt("/a.jar", BODY.length, null));
    }

    @Test
    void rejectsAWrongSizeEvenWithTheRightHash() {
        this.gitHub.serve("/a.jar", 200, BODY);
        assertDownloadFails(assetAt("/a.jar", BODY.length + 1, sha256(BODY)));
        assertDownloadFails(assetAt("/a.jar", BODY.length - 1, sha256(BODY)));
    }

    @Test
    void rejectsAMissingFile() {
        assertTrue(assertDownloadFails(assetAt("/a.jar", BODY.length, sha256(BODY))).getMessage().contains("404"));
    }

    @Test
    void rejectsADownloadUrlWithAnotherScheme() {
        URI https = URI.create(this.gitHub.uri("/a.jar").toString().replace("http:", "https:"));
        assertDownloadFails(new Release.Asset("a.jar", BODY.length, sha256(BODY), https));
        assertEquals(List.of(), this.gitHub.requests);
    }

    @Test
    @DisplayName("a download that stalls after its headers fails at the limit instead of hanging")
    void givesUpOnAStalledDownload() {
        this.gitHub.stall("/a.jar");
        try (GitHubReleases impatient = new GitHubReleases(this.gitHub.uri(""), Duration.ofMillis(500))) {
            Path target = this.dir.resolve("a.jar");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(IOException.class,
                    () -> impatient.download(assetAt("/a.jar", 1000, sha256(BODY)), target)));
            assertFalse(Files.exists(target));
        }
    }
}
