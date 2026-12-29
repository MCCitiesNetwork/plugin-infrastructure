# GitHub Release Updater Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an `updater` package that finds a plugin's new GitHub releases, downloads and verifies the plugin and module jars, and has them applied together at the next restart.

**Architecture:** Small package-private pieces (GitHub client, release selection, jar inspection, staging files) behind one public class, `PluginUpdater`. All network and staging work runs on one background thread. Paper swaps the plugin jar from its update folder; `applyStagedModules()` then swaps the matching modules before they load.

**Tech Stack:** Java 21, Paper API 1.21.8 (compile-only, provides Gson), Configurate 4.2, JDK `HttpClient`, JUnit 5, Mockito, JDK `HttpServer` for tests.

**Spec:** `docs/superpowers/specs/2026-12-29-github-release-updater-design.md`

**Scope:** plugin-infrastructure only. Realty's release workflow and the wiring in Realty and player-notifications are separate changes in their own repositories, planned once this is published.

## Global Constraints

- Java 21. No new dependency of any kind; Paper stays `compileOnly`.
- Package `com.minecraftcitiesnetwork.pluginInfrastructure.updater`. Types are package-private unless listed as public below.
- `@NotNull` / `@Nullable` from `org.jetbrains.annotations`; Javadoc on public API, including threading.
- Default mode `notify`; default interval 6 hours, minimum 1.
- Never throw out of `applyStagedModules()` for a file error. Never block the main thread on the network.
- `{version}` is the release version without a leading `v`.
- Commits end with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`.
- Test one class with `./gradlew test --tests '*ClassName'`; every task ends with a passing `./gradlew build`.

## Review Focus

1. Unquoted `mode: off` arrives as boolean `false` (confirmed with Configurate 4.2) and must mean off. Task 1.
2. A download that stalls midway must fail at a deadline, not block every later check. Task 2.
3. GitHub answering with an HTML page or malformed JSON must be a failed check, not a dead updater thread. Tasks 2 and 6.
4. GitHub failing for one check while an update is available must not forget it, or announce it again afterwards. Task 6.
5. Closing during a download must stop promptly, complete outstanding futures, and deliver no callback. Task 6.

## File Structure

Under `src/main/java/com/minecraftcitiesnetwork/pluginInfrastructure/`:

| File | Responsibility |
|---|---|
| `updater/ReleaseVersion.java` | Parse and order versions |
| `updater/UpdateMode.java`, `UpdateSettings.java`, `UpdateSource.java`, `UpdateStatus.java` | Public value types |
| `updater/Release.java`, `GitHubReleases.java` | List releases, download one verified file |
| `updater/ReleaseSelector.java` | Choose the newest complete release |
| `updater/PluginJar.java` | Read a plugin jar's name, version and api-version |
| `updater/StagingArea.java` | Every file move: stage, detect, apply, clean up |
| `updater/PluginUpdater.java` | Public entry point: scheduling, state, announcements |
| `modules/ModuleManifest.java`, `ModuleLoader.java` | Manifest reading moves to a shared method |

Tests mirror these in `src/test/java/.../updater/`, with a shared `TestJars` helper.

---

### Task 1: Versions and value types

**Files:** create the five types in the first two table rows; test `ReleaseVersionTest`, `UpdateSettingsTest`, `UpdateSourceTest`.

**Interfaces (produces):**

```java
final class ReleaseVersion implements Comparable<ReleaseVersion> {
    static Optional<ReleaseVersion> parse(String text);   // v?digits(.digits)*(-[0-9A-Za-z.-]+)?
    boolean isSnapshot();                                 // suffix ends with SNAPSHOT
    String toString();                                    // without the leading v
}
public enum UpdateMode { OFF, NOTIFY, AUTO }
@ConfigSerializable public record UpdateSettings(@Nullable String mode, int checkIntervalHours,
                                                    @Nullable String pinnedVersion) {
    public UpdateMode updateMode();   // null or unknown -> NOTIFY; "off" or "false" -> OFF
    boolean hasUnknownMode();         // lets the updater log a warning
    public Duration checkInterval();  // 0 (missing) -> 6h; negative -> 1h
    boolean isPinned();               // false when null or blank
    Optional<ReleaseVersion> pin();   // empty when not pinned or not a version
}
public record UpdateSource(String repository, String pluginAsset, Map<String, String> moduleAssets) {
    String pluginAssetName(ReleaseVersion v);
    String moduleAssetName(String module, ReleaseVersion v);
}
public record UpdateStatus(State state, String installedVersion, @Nullable String newVersion,
                           @Nullable String releaseUrl, @Nullable String message) {
    public enum State { UNKNOWN, UP_TO_DATE, AVAILABLE, STAGED, FAILED }
}
```

`mode` is a `String` because an enum component fails to deserialize `false` and would break the plugin's whole settings file.

- [ ] **Step 1: Write the failing tests**
  - `ReleaseVersion`: `v1.5.0` prints `1.5.0`; `1.10.0 > 1.9.9`; `2.0` compares equal to `2.0.0` and is `equals`, with equal hash codes; `2.7.1-SNAPSHOT < 2.7.1` and `> 2.7.0`; `isSnapshot()` true only for the snapshot; empty results for `latest`, `""`, `1..2`, `1.0/../../x`, `99999999999999999999.0`.
  - `UpdateSettings`, loaded through `YamlConfigurationLoader` so the real YAML types are exercised: `mode: off` and `mode: 'off'` give `OFF`; `mode: AUTO` gives `AUTO`; `{}` gives `NOTIFY` and 6 hours; `mode: sometimes` gives `NOTIFY` with `hasUnknownMode()` true; interval `-3` gives 1 hour; a missing or blank `pinned-version` is not pinned, `"v2.8.0"` pins 2.8.0, and `newest` is pinned with an empty `pin()`.
  - `UpdateSource`: `realty-paper-{version}-all.jar` with 2.8.0 gives `realty-paper-2.8.0-all.jar`. `IllegalArgumentException` for repository `realty`, a pattern without `{version}`, one not ending `.jar`, and one containing `/` or `\`.
- [ ] **Step 2: Run** `./gradlew test --tests '*updater*'`. Expected: compilation failure.
- [ ] **Step 3: Implement the types.** Reject numeric parts longer than 9 digits. Case folding uses `Locale.ROOT`.
- [ ] **Step 4: Run** `./gradlew build`. Expected: success.
- [ ] **Step 5: Commit** `feat(updater): add version, settings and source types`

---

### Task 2: GitHub client

**Files:** create `Release.java`, `GitHubReleases.java`; test `GitHubReleasesTest` against `com.sun.net.httpserver.HttpServer` on a loopback port.

**Interfaces**
- Consumes: `ReleaseVersion.parse`.
- Produces:

```java
record Release(ReleaseVersion version, String url, Map<String, Asset> assets) {
    record Asset(String name, long size, @Nullable String sha256, URI downloadUrl) {}
}
final class GitHubReleases implements AutoCloseable {
    GitHubReleases();                                           // https://api.github.com, 10 min per file
    GitHubReleases(URI apiBase, Duration downloadLimit);        // tests
    List<Release> list(String repository) throws IOException, InterruptedException;
    void download(Release.Asset asset, Path target) throws IOException, InterruptedException;
    void close();                                               // HttpClient.shutdownNow()
}
```

- [ ] **Step 1: Write the failing tests**
  - `list` requests `/repos/o/r/releases?per_page=100` with a `User-Agent` of `plugin-infrastructure-updater`; returns version, `html_url` and assets; strips the `sha256:` prefix; a null digest or another algorithm gives null `sha256`; drafts, pre-releases and tag `nightly` are left out.
  - `list` throws `IOException` for status 403 and 500 (message contains the status), an HTML body, and a JSON object where an array is expected.
  - `download` writes the exact bytes, and follows a redirect.
  - `download` throws `IOException` and leaves no target file for: a wrong hash, a short body, a body longer than `size`, and status 404.
  - `download` with a 500 ms limit, against a handler that sends one byte and then waits, throws `IOException` within 5 seconds.
  - A download URL whose scheme differs from the API base's is refused. In production that means HTTPS only.
- [ ] **Step 2: Run** `./gradlew test --tests '*GitHubReleasesTest'`. Expected: compilation failure.
- [ ] **Step 3: Implement.** Parse with Gson, turning every `JsonParseException`, `IllegalStateException` and similar shape error into `IOException`. Connect timeout 10 s, request timeout 30 s, `Redirect.NORMAL`. A request timeout does not cover the body, so close the body stream at the limit through `CompletableFuture.delayedExecutor`. Hash while writing; stop as soon as the count passes `size`.
- [ ] **Step 4: Run** `./gradlew build`. Expected: success.
- [ ] **Step 5: Commit** `feat(updater): list releases and download verified assets`

---

### Task 3: Release selection

**Files:** create `ReleaseSelector.java`; test `ReleaseSelectorTest`.

**Interfaces**
- Consumes: `Release`, `UpdateSource`, `ReleaseVersion`.
- Produces:

```java
final class ReleaseSelector {
    record Selection(@Nullable Release release, Map<ReleaseVersion, List<String>> incomplete) {}
    static Selection select(List<Release> releases, ReleaseVersion running, UpdateSource source,
                            Set<String> installedModules, @Nullable ReleaseVersion pin);
}
```

`incomplete` maps each newer release that was passed over to its missing file names, newest first. With a pin, only that version is considered, and only if it is newer than `running`.

- [ ] **Step 1: Write the failing tests**, with running version 2.7.0
  - Picks 2.9.0 from an unordered 2.8.0, 2.9.0, 2.6.0. Picks nothing when only 2.7.0 and older exist.
  - 2.9.0 without the plugin jar: picks 2.8.0, and `incomplete` is `{2.9.0=[realty-paper-2.9.0-all.jar]}`.
  - An asset with a null `sha256` counts as missing.
  - A missing `chat-adapter` jar matters only when `chat-adapter` is installed.
  - Pin 2.8.0 with 2.9.0 available picks 2.8.0. Pins 2.7.0 and 2.6.0 pick nothing. An incomplete 2.8.0 pin picks nothing and is the only entry in `incomplete`.
  - Installed module `third-party`, absent from the source, has no effect.
- [ ] **Step 2: Run** `./gradlew test --tests '*ReleaseSelectorTest'`. Expected: compilation failure.
- [ ] **Step 3: Implement `select`.**
- [ ] **Step 4: Run** `./gradlew build`. Expected: success.
- [ ] **Step 5: Commit** `feat(updater): choose the newest complete release`

---

### Task 4: Reading jars

**Files:** create `PluginJar.java`; modify `ModuleManifest.java` and `ModuleLoader.java` (`extractManifest`); test `PluginJarTest`, `ModuleManifestTest` and the helper `TestJars`.

**Interfaces (produces):**

```java
// ModuleManifest, public with Javadoc because it is used across packages
public static Optional<ModuleManifest> readFrom(Path jar) throws IOException;  // empty: no manifest entry

record PluginJar(String name, String version, @Nullable String apiVersion) {
    static PluginJar read(Path jar) throws IOException;   // paper-plugin.yml first, then plugin.yml
    boolean supports(String serverVersion);
}
// test helper
static Path plugin(Path file, String name, String version, String apiVersion);
static Path module(Path file, String moduleName, String hostClass, String contentMarker);
```

- [ ] **Step 1: Write the failing tests**
  - `PluginJar.read` handles both descriptor files and prefers `paper-plugin.yml`. A jar with neither, or a file that is not a zip, throws `IOException`.
  - An unquoted `api-version: 1.20` reads as text that `supports("1.20.4")`.
  - `supports`: api `26.1.2` on server `26.3` is true; api `26.3` on `26.1.2` is false; a null or unparseable api-version is true.
  - `ModuleManifest.readFrom` returns the manifest, is empty without an entry, and throws `IOException` for a broken zip.
- [ ] **Step 2: Run** `./gradlew test --tests '*PluginJarTest' --tests '*ModuleManifestTest'`. Expected: compilation failure.
- [ ] **Step 3: Implement.** Move the reading code out of `ModuleLoader.extractManifest`, which keeps its two existing warnings and calls `readFrom`.
- [ ] **Step 4: Run** `./gradlew build`. Expected: success, with the existing module tests unchanged.
- [ ] **Step 5: Commit** `feat(updater): read plugin and module descriptors from jars`

---

### Task 5: Staging and applying files

**Files:** create `StagingArea.java`; test `StagingAreaTest`.

**Interfaces**
- Consumes: `UpdateSource`, `ReleaseVersion`, `PluginJar.read`, `ModuleManifest.readFrom`.
- Produces:

```java
final class StagingArea {
    StagingArea(Path updatesDir, Path moduleDir, @Nullable Path updateFolder, String pluginName,
                String pluginClass, UpdateSource source, Logger logger);
    Set<String> installedModules() throws IOException;     // declared in source and matching pluginClass
    Path emptyWorkFolder() throws IOException;             // updates/.partial, emptied
    boolean isStaged(ReleaseVersion version);              // its folder and its plugin jar both exist
    void stage(ReleaseVersion version, Path pluginJar, Map<String, Path> modules) throws IOException;
    void applyModules(ReleaseVersion running);             // never throws for file errors
}
```

`installedModules` walks `moduleDir` recursively, as `ModuleLoader` does, skips unreadable jars, and is empty when the folder is missing.

`stage` runs in this order: refuse if `updateFolder` is null (message names `settings.update-folder` in `bukkit.yml`) or holds a jar for this plugin that is not ours; delete our older plugin jar, then older version folders; move modules into `updates/<version>/`; move the plugin jar into the update folder last. When an atomic move is unsupported, copy to a hidden temporary file **beside** the update folder and rename from there. Paper opens every file in the update folder whatever its extension, so a temporary file inside it could be installed.

- [ ] **Step 1: Write the failing staging tests**
  - After `stage`, both jars are at the spec's paths and `isStaged` is true. With no modules, `updates/<version>/` still exists.
  - Staging 2.9.0 over 2.8.0 leaves only 2.9.0's files.
  - An admin's jar for this plugin blocks staging and is untouched, even when it uses our asset name but has no version folder. Another plugin's jar does not block.
  - A null update folder throws `IOException` naming `settings.update-folder`.
  - When the plugin jar move fails (the update folder path is a regular file), `isStaged` is false.
- [ ] **Step 2: Write the failing apply tests**
  - `chat-adapter-2.7.0-all.jar` and an admin-renamed `chat-adapter.jar` are both replaced by `chat-adapter-2.8.0-all.jar` with the new content.
  - An installed jar that already has the asset name gets the new content and is not deleted.
  - A module removed while waiting is not installed. A third-party module is untouched.
  - Files staged for 2.8.0 while 2.7.0 runs are not applied. They are kept if 2.8.0's plugin jar is still in the update folder, and removed otherwise. `.partial` is always removed.
  - Rerun after an interruption: with both the new and old jars in `modules/` and the staged copy present, one jar with the new content remains.
  - A failed swap (the asset name is taken by a non-empty directory) does not throw, logs `SEVERE`, and keeps both the staged copy and the old module.
- [ ] **Step 3: Run** `./gradlew test --tests '*StagingAreaTest'`. Expected: compilation failure.
- [ ] **Step 4: Implement.** Swap one module by copying to `<asset name>.tmp`, renaming over the asset name, then deleting every other jar with that module name. Compare with `Files.isSameFile` so a name differing only in case is not deleted on Windows.
- [ ] **Step 5: Run** `./gradlew build`. Expected: success.
- [ ] **Step 6: Commit** `feat(updater): stage updates and apply modules at startup`

---

### Task 6: PluginUpdater

**Files:** create `PluginUpdater.java`; test `PluginUpdaterTest` using a local `HttpServer`, `TestJars` and real temporary folders.

**Interfaces**
- Consumes: everything above.
- Produces:

```java
public final class PluginUpdater implements AutoCloseable {
    public PluginUpdater(Plugin plugin, UpdateSource source, UpdateSettings settings, Path moduleDir,
                         Consumer<UpdateStatus> listener);
    PluginUpdater(Host host, UpdateSource source, UpdateSettings settings, Path moduleDir,
                  Consumer<UpdateStatus> listener, GitHubReleases releases, Duration firstCheckDelay);
    public void applyStagedModules();
    public void start();
    public CompletableFuture<UpdateStatus> checkNow();
    public CompletableFuture<UpdateStatus> stage();
    public UpdateStatus status();
    public void close();

    record Host(String pluginName, String pluginVersion, String pluginClass, Path dataFolder,
                @Nullable Path updateFolder, String serverVersion, Logger logger, Executor mainThread) {}
}
```

Decisions:
- One daemon thread runs every check and download, so they never overlap. First check after 1 minute, then a fixed delay of the interval.
- `checkNow()` only checks, in every mode. `stage()` checks, then downloads; if that version is already staged it returns `STAGED` without downloading.
- A scheduled run in `AUTO` checks, then stages, unless the running version is a snapshot. It announces `AVAILABLE` only if staging fails, so success gives one message.
- Problems with GitHub or a file are returned as a `FAILED` status, not an exceptional future. `status()` keeps the last non-failed state, so a failure neither hides an available update nor causes a repeat.
- The listener and log get a status only when its state and new version differ from the last announced, and a failure only when its message differs from the last failure. A successful check clears the last failure.
- An incomplete newer release is logged once per version. An unknown mode is logged once by `start()`.
- An unparseable running version: `start()` warns and schedules nothing; `checkNow()` and `stage()` return `FAILED`.
- Pinned: running the pin is `UP_TO_DATE`; running something newer is `UP_TO_DATE` with a message, logged once by `start()`. An invalid pin, one not in the list, or an incomplete one is `FAILED` naming the pin; an invalid pin makes no request.
- A blank `Server#getUpdateFolder()` becomes a null update folder. The main-thread executor uses the plugin's scheduler and drops the task if the plugin is disabled.
- `close()` stops the thread, closes `GitHubReleases`, waits at most 2 seconds, and completes outstanding futures with `CancellationException`. Calls after it return such a future. The listener re-checks the closed flag on the main thread.

- [ ] **Step 1: Write the failing tests**
  - Notify: an available 2.8.0 gives one `AVAILABLE` callback with installed `2.7.0`, new `2.8.0` and the release URL. Three checks still give one callback, and no download request is made.
  - Available, then status 500, then available: one `AVAILABLE` and one `FAILED` callback, and `status()` stays `AVAILABLE` throughout.
  - An HTML response gives `FAILED`, and the next check works.
  - `stage()` ends `STAGED` with both files in place; calling it again downloads nothing.
  - Rejected with nothing staged and installed modules untouched: wrong plugin name, wrong plugin version, api-version newer than the server, wrong module name, wrong module host class.
  - Auto: `start()` with a zero first delay ends `STAGED` with exactly one callback. Running `2.7.1-SNAPSHOT` ends `AVAILABLE` with no download.
  - Pinned to 2.8.0 with 2.9.0 available: `stage()` stages 2.8.0. Pinned to 2.7.0 while running it: `UP_TO_DATE`, no callback about 2.8.0. Pinned to 2.6.0: `UP_TO_DATE` with a message and nothing staged. Pinned to `newest` or to an absent 3.0.0: `FAILED`, nothing staged.
  - Off: `start()` makes no request; `checkNow()` still works.
  - Running version `dev-build`: `checkNow()` gives `FAILED` and makes no request.
  - `close()` during a stalled download returns within 5 seconds, completes the future exceptionally, and delivers no callback. A second `close()` does nothing.
  - Full round: stage 2.8.0, build a second updater as running 2.8.0 after moving the plugin jar out of the update folder, call `applyStagedModules()`; the module is the new one and `updates/` holds no version folder.
- [ ] **Step 2: Run** `./gradlew test --tests '*PluginUpdaterTest'`. Expected: compilation failure.
- [ ] **Step 3: Implement.** Catch `RuntimeException` as well as `IOException` around each run; an exception escaping a scheduled task would silently cancel all later checks.
- [ ] **Step 4: Run** `./gradlew build`. Expected: success.
- [ ] **Step 5: Commit** `feat(updater): add PluginUpdater`

---

### Task 7: Documentation, final check and PR

**Files:** modify `README.md` (package table, new "Updater" section) and `AGENTS.md` (project shape, domain notes).

- [ ] **Step 1: README.** Cover: the wiring example from the spec with calls in the right order; the config block and what each mode does; asset naming and that every declared jar must be attached to the release; that updates apply at the next restart and the first version must be installed by hand; that checks compare SHA-256 but `auto` trusts whoever can publish a release; back up the database before using `auto`; pinning, its quoting, and deleting a waiting jar; rolling back by reinstalling the old jars and pinning that version; companion plugins are not updated and the host should warn.
- [ ] **Step 2: AGENTS.md domain notes.** Add: the plugin jar is staged last because it is the commit point; `applyStagedModules()` must run before `load()`; nothing temporary goes inside Paper's update folder; waiting jars never go under `modules/`; `mode` is a `String` because YAML reads `off` as `false`.
- [ ] **Step 3: Run** `./gradlew build publishToMavenLocal`. Expected: success. Check the published POM lists no new dependency.
- [ ] **Step 4: Commit** `docs: document the release updater`
- [ ] **Step 5: Final review of the whole branch**, then fix what it finds.
- [ ] **Step 6: Push `feat/github-release-updater` and open a PR to `main`.** The description states that the live-server test on Paper 26.x, including Windows, has not been done and is required before the first plugin release that uses this.
