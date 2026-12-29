package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import com.minecraftcitiesnetwork.pluginInfrastructure.modules.ModuleLifecycleManager;
import com.minecraftcitiesnetwork.pluginInfrastructure.modules.ModuleManifest;
import com.minecraftcitiesnetwork.pluginInfrastructure.updater.UpdateStatus.State;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps a plugin and its installed modules up to date from the plugin's GitHub releases.
 *
 * <p>A new release is downloaded and checked while the server runs, and used from the next restart:
 * Paper swaps in the plugin jar, then {@link #applyStagedModules()} swaps in the modules released
 * with it. Nothing changes under a running server, and the server is never restarted. Plugin and
 * modules always move together; a release that lacks a file this server needs is passed over.
 *
 * <pre>{@code
 * updater.applyStagedModules();  // before any module is loaded
 * lifecycle.start();
 * updater.start();
 * // onDisable
 * updater.close();
 * }</pre>
 *
 * <p><strong>Threading:</strong> call {@link #applyStagedModules()}, {@link #start()} and
 * {@link #close()} from the server main thread. The other methods are safe from any thread. The
 * listener runs on the main thread; futures complete on a background thread, so a callback that
 * uses the server API must switch to the main thread first.
 */
public final class PluginUpdater implements AutoCloseable {

    private static final Duration FIRST_CHECK_DELAY = Duration.ofMinutes(1);
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(2);

    private final Host host;
    private final UpdateSource source;
    private final UpdateSettings settings;
    private final Consumer<UpdateStatus> listener;
    private final GitHubReleases releases;
    private final Duration firstCheckDelay;
    private final StagingArea staging;
    /** Null if the plugin's version is not one that can be compared, which rules out updates. */
    private final @Nullable ReleaseVersion running;

    /** One thread, so checks and downloads never overlap. */
    private final ScheduledExecutorService worker;
    private final Set<CompletableFuture<UpdateStatus>> outstanding = ConcurrentHashMap.newKeySet();
    private volatile UpdateStatus status;
    private volatile boolean closed;
    private boolean started;

    // Used by the worker thread only.
    private final Set<ReleaseVersion> reportedIncomplete = new HashSet<>();
    private @Nullable UpdateStatus lastAnnounced;
    private @Nullable String lastFailure;

    /**
     * What the updater needs to know about the plugin and its server.
     *
     * @param updateFolder Paper's update folder, or {@code null} if disabled
     * @param mainThread   runs tasks on the server main thread, or drops them if it no longer can
     */
    record Host(
            @NotNull String pluginName,
            @NotNull String pluginVersion,
            @NotNull String pluginClass,
            @NotNull Path dataFolder,
            @Nullable Path updateFolder,
            @NotNull String serverVersion,
            @NotNull Logger logger,
            @NotNull Executor mainThread
    ) {

        static @NotNull Host of(@NotNull Plugin plugin) {
            // Blank is how bukkit.yml disables the update folder.
            boolean disabled = plugin.getServer().getUpdateFolder().isBlank();
            return new Host(
                    plugin.getPluginMeta().getName(),
                    plugin.getPluginMeta().getVersion(),
                    plugin.getClass().getName(),
                    plugin.getDataFolder().toPath(),
                    disabled ? null : plugin.getServer().getUpdateFolderFile().toPath(),
                    plugin.getServer().getMinecraftVersion(),
                    plugin.getLogger(),
                    task -> {
                        try {
                            plugin.getServer().getScheduler().runTask(plugin, task);
                        } catch (IllegalPluginAccessException e) {
                            // The plugin was disabled meanwhile; nobody is left to tell.
                        }
                    });
        }
    }

    /** The outcome of a check, with what a download needs to follow it. */
    private record Check(@NotNull UpdateStatus status, @Nullable Release release, @NotNull Set<String> modules) {
    }

    /**
     * @param plugin    the plugin to keep up to date
     * @param source    where its releases are
     * @param settings  the operator's settings; a change takes effect with a new updater
     * @param moduleDir the folder its modules are loaded from
     * @param listener  told on the main thread when the status changes and when a new kind of failure
     *                  occurs; the same news is never repeated, and is also logged
     */
    public PluginUpdater(
            @NotNull Plugin plugin,
            @NotNull UpdateSource source,
            @NotNull UpdateSettings settings,
            @NotNull Path moduleDir,
            @NotNull Consumer<UpdateStatus> listener
    ) {
        this(Host.of(plugin), source, settings, moduleDir, listener, new GitHubReleases(), FIRST_CHECK_DELAY);
    }

    PluginUpdater(
            @NotNull Host host,
            @NotNull UpdateSource source,
            @NotNull UpdateSettings settings,
            @NotNull Path moduleDir,
            @NotNull Consumer<UpdateStatus> listener,
            @NotNull GitHubReleases releases,
            @NotNull Duration firstCheckDelay
    ) {
        this.host = host;
        this.source = source;
        this.settings = settings;
        this.listener = listener;
        this.releases = releases;
        this.firstCheckDelay = firstCheckDelay;
        this.staging = new StagingArea(host.dataFolder().resolve("updates"), moduleDir, host.updateFolder(),
                host.pluginName(), host.pluginClass(), source, host.logger());
        this.running = ReleaseVersion.parse(host.pluginVersion()).orElse(null);
        this.status = new UpdateStatus(State.UNKNOWN, host.pluginVersion(), null, null, null);
        this.worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, host.pluginName() + "-updater");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Swaps in the modules that were downloaded with the version now running, and clears updates that
     * can no longer apply. Call it before {@link ModuleLifecycleManager#load()} or
     * {@link ModuleLifecycleManager#start()}, whatever the configured mode. It only touches local
     * files and never throws for a file error: a module that cannot be swapped is logged, keeps its
     * old version and is tried again at the next start.
     */
    public void applyStagedModules() {
        if (this.running != null) {
            this.staging.applyModules(this.running);
        }
    }

    /**
     * Begins checking in the background, unless the mode is {@link UpdateMode#OFF}.
     *
     * @throws IllegalStateException if already started
     */
    public void start() {
        if (this.started) {
            throw new IllegalStateException("Updater already started");
        }
        this.started = true;
        Logger logger = this.host.logger();
        if (this.settings.hasUnknownMode()) {
            logger.warning("Unknown update mode '" + this.settings.mode() + "'; using notify. Use off, notify or auto");
        }
        if (this.settings.updateMode() == UpdateMode.OFF || this.closed) {
            return;
        }
        if (this.running == null) {
            logger.warning(unversionedMessage());
            return;
        }
        this.worker.scheduleWithFixedDelay(this::runScheduledCheck, this.firstCheckDelay.toMillis(),
                this.settings.checkInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Looks for a new release, in any mode, without downloading it.
     *
     * @return the outcome; a problem is a {@link State#FAILED} status, and only {@link #close()} makes
     *         the future fail
     */
    public @NotNull CompletableFuture<UpdateStatus> checkNow() {
        return submit(() -> finish(check()));
    }

    /**
     * Looks for a new release and downloads it for the next restart, in any mode. Does nothing more
     * if there is none or if it is already waiting.
     *
     * @return the outcome, as for {@link #checkNow()}
     */
    public @NotNull CompletableFuture<UpdateStatus> stage() {
        return submit(() -> finish(download(check())));
    }

    /**
     * The last known state. A failure does not replace it, so an available update stays visible while
     * GitHub cannot be reached.
     */
    public @NotNull UpdateStatus status() {
        return this.status;
    }

    /**
     * Stops checking and abandons a download in progress. Outstanding futures fail with a
     * {@link CancellationException} and the listener is not called again. An update that is already
     * waiting still applies at the next restart.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.worker.shutdownNow();
        this.releases.close();
        this.outstanding.forEach(future -> future.completeExceptionally(new CancellationException("Updater closed")));
        try {
            // Gives a file move in progress the chance to finish.
            this.worker.awaitTermination(CLOSE_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** What the schedule runs. */
    @NotNull CompletableFuture<UpdateStatus> runScheduledCheck() {
        return submit(() -> {
            Check check = check();
            // A snapshot is a development build, which must not be replaced behind the developer's back.
            boolean download = this.settings.updateMode() == UpdateMode.AUTO
                    && this.running != null && !this.running.isSnapshot();
            return finish(download ? download(check) : check);
        });
    }

    private @NotNull CompletableFuture<UpdateStatus> submit(@NotNull Supplier<UpdateStatus> task) {
        CompletableFuture<UpdateStatus> future = new CompletableFuture<>();
        this.outstanding.add(future);
        future.whenComplete((result, failure) -> this.outstanding.remove(future));
        try {
            this.worker.execute(() -> {
                try {
                    future.complete(task.get());
                } catch (Throwable e) {
                    // Expected failures are statuses by now. Log this one: a scheduled run has no caller.
                    if (!this.closed) {
                        this.host.logger().log(Level.SEVERE, "The updater failed unexpectedly", e);
                    }
                    future.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(new CancellationException("Updater closed"));
        }
        return future;
    }

    private @NotNull Check check() {
        if (this.running == null) {
            return failedCheck(unversionedMessage());
        }
        ReleaseVersion pin = this.settings.pin().orElse(null);
        if (this.settings.isPinned()) {
            if (pin == null) {
                return failedCheck("Pinned version '" + this.settings.pinnedVersion() + "' is not a version");
            }
            int order = this.running.compareTo(pin);
            if (order >= 0) {
                return new Check(new UpdateStatus(State.UP_TO_DATE, this.host.pluginVersion(), null, null,
                        order > 0 ? newerThanPinMessage(pin) : null), null, Set.of());
            }
        }
        try {
            Set<String> modules = this.staging.installedModules();
            ReleaseSelector.Selection selection = ReleaseSelector.select(
                    this.releases.list(this.source.repository()), this.running, this.source, modules, pin);
            selection.incomplete().forEach(this::reportIncomplete);
            Release release = selection.release();
            if (release != null) {
                State state = this.staging.isStaged(release.version(), modules) ? State.STAGED : State.AVAILABLE;
                return new Check(statusFor(state, release, null), release, modules);
            }
            if (pin != null) {
                List<String> missing = selection.incomplete().get(pin);
                return failedCheck("Pinned version " + pin + (missing == null
                        ? " is not among the recent releases of " + this.source.repository()
                        : " lacks " + String.join(", ", missing)));
            }
            String withdrawn = this.staging.waitingVersion().map(this::stillWaitingMessage).orElse(null);
            return new Check(new UpdateStatus(State.UP_TO_DATE, this.host.pluginVersion(), null, null, withdrawn),
                    null, modules);
        } catch (IOException | RuntimeException e) {
            return failedCheck("Could not check for updates: " + describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failedCheck("The update check was interrupted");
        }
    }

    /** Follows a check that found a release by downloading it; returns any other check unchanged. */
    private @NotNull Check download(@NotNull Check check) {
        Release release = check.release();
        if (release == null || check.status().state() != State.AVAILABLE) {
            return check;
        }
        String failure;
        try {
            try {
                downloadAndStage(release, check.modules());
            } finally {
                this.staging.deleteWorkFolder();
            }
            return new Check(statusFor(State.STAGED, release, null), release, check.modules());
        } catch (IOException | RuntimeException e) {
            failure = describe(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = "interrupted";
        }
        // The release is still available; only the download failed.
        publish(check.status());
        return new Check(statusFor(State.FAILED, release,
                "Could not download " + release.version() + ": " + failure), release, check.modules());
    }

    private void downloadAndStage(@NotNull Release release, @NotNull Set<String> modules)
            throws IOException, InterruptedException {
        this.staging.requireStageable();
        ReleaseVersion version = release.version();
        Path work = this.staging.emptyWorkFolder();

        Path pluginJar = fetch(release, this.source.pluginAssetName(version), work);
        requireUsable(PluginJar.read(pluginJar), version);
        Map<String, Path> moduleJars = new HashMap<>();
        for (String module : modules) {
            Path jar = fetch(release, this.source.moduleAssetName(module, version), work);
            requireUsable(jar, module);
            moduleJars.put(module, jar);
        }
        this.staging.stage(version, pluginJar, moduleJars);
    }

    private @NotNull Path fetch(@NotNull Release release, @NotNull String name, @NotNull Path folder)
            throws IOException, InterruptedException {
        Path target = folder.resolve(name);
        this.releases.download(release.assets().get(name), target);
        return target;
    }

    private void requireUsable(@NotNull PluginJar jar, @NotNull ReleaseVersion version) throws IOException {
        if (!jar.name().equals(this.host.pluginName())) {
            throw new IOException("its jar is for the plugin " + jar.name());
        }
        // With another version inside, the same release would look new again after every restart.
        if (!ReleaseVersion.parse(jar.version()).equals(Optional.of(version))) {
            throw new IOException("its jar says it is version " + jar.version());
        }
        if (!jar.supports(this.host.serverVersion())) {
            throw new IOException("it needs Minecraft " + jar.apiVersion() + " or newer, and this server runs "
                    + this.host.serverVersion());
        }
    }

    private void requireUsable(@NotNull Path jar, @NotNull String module) throws IOException {
        boolean matches = ModuleManifest.readFrom(jar)
                .filter(manifest -> manifest.moduleName().equals(module)
                        && manifest.expectedPluginClass().equals(this.host.pluginClass()))
                .isPresent();
        if (!matches) {
            throw new IOException(jar.getFileName() + " is not the module " + module + " for this plugin");
        }
    }

    /** Publishes a run's final outcome and returns it. */
    private @NotNull UpdateStatus finish(@NotNull Check check) {
        UpdateStatus result = check.status();
        if (result.state() == State.FAILED) {
            if (!result.message().equals(this.lastFailure)) {
                this.lastFailure = result.message();
                announce(result);
            }
        } else {
            this.lastFailure = null;
            publish(result);
        }
        return result;
    }

    /** Makes a state current and announces it if it is news. Not for failures. */
    private void publish(@NotNull UpdateStatus current) {
        this.status = current;
        UpdateStatus last = this.lastAnnounced;
        if (last == null || last.state() != current.state()
                || !Objects.equals(last.newVersion(), current.newVersion())) {
            this.lastAnnounced = current;
            announce(current);
        }
    }

    private void announce(@NotNull UpdateStatus news) {
        if (this.closed) {
            return;
        }
        Logger logger = this.host.logger();
        switch (news.state()) {
            case AVAILABLE -> logger.info("Version " + news.newVersion() + " is available (installed: "
                    + news.installedVersion() + "): " + news.releaseUrl());
            case STAGED -> logger.info("Version " + news.newVersion() + " is downloaded and will be used after the "
                    + "next restart (installed: " + news.installedVersion() + "): " + news.releaseUrl());
            case FAILED -> logger.warning(news.message());
            case UP_TO_DATE, UNKNOWN -> {
                if (news.message() != null) {
                    logger.warning(news.message());
                }
            }
        }
        this.host.mainThread().execute(() -> {
            if (!this.closed) {
                this.listener.accept(news);
            }
        });
    }

    private void reportIncomplete(@NotNull ReleaseVersion version, @NotNull List<String> missing) {
        if (!this.closed && this.reportedIncomplete.add(version)) {
            this.host.logger().info("Not using version " + version + " yet: its release lacks "
                    + String.join(", ", missing));
        }
    }

    private @NotNull UpdateStatus statusFor(@NotNull State state, @NotNull Release release, @Nullable String message) {
        return new UpdateStatus(state, this.host.pluginVersion(), release.version().toString(), release.url(), message);
    }

    private @NotNull Check failedCheck(@NotNull String message) {
        return new Check(new UpdateStatus(State.FAILED, this.host.pluginVersion(), null, null, message), null, Set.of());
    }

    private @NotNull String unversionedMessage() {
        return "Cannot look for updates: the installed version '" + this.host.pluginVersion()
                + "' cannot be compared with a release";
    }

    private @NotNull String stillWaitingMessage(@NotNull ReleaseVersion version) {
        return "Version " + version + " is no longer offered but is still waiting, and will be used after the next "
                + "restart. To prevent that, delete " + this.source.pluginAssetName(version)
                + " from the server's update folder";
    }

    private @NotNull String newerThanPinMessage(@NotNull ReleaseVersion pin) {
        return "Staying on " + this.host.pluginVersion() + ", which is newer than the pinned version " + pin
                + "; the updater does not downgrade";
    }

    private static @NotNull String describe(@NotNull Exception e) {
        // Some network exceptions have no message.
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
