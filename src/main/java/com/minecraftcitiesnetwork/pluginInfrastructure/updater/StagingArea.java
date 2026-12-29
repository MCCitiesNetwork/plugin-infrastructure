package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import com.minecraftcitiesnetwork.pluginInfrastructure.modules.ModuleManifest;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Owns the files of an update between download and use.
 *
 * <p>The plugin jar waits in Paper's update folder, where Paper swaps it in at the next start. The
 * modules wait in {@code updates/<version>/}, outside the module folder because the module loader
 * would load them from there. The plugin jar is placed last and so commits the update: without it
 * the old plugin starts with its old modules, and {@link #applyModules} clears the leftovers.
 */
final class StagingArea {

    private static final String WORK_FOLDER = ".partial";

    private final Path updatesDir;
    private final Path moduleDir;
    private final @Nullable Path updateFolder;
    private final String pluginName;
    private final String pluginClass;
    private final UpdateSource source;
    private final Logger logger;
    private final Set<Path> reportedUnreadable = ConcurrentHashMap.newKeySet();

    /** @param updateFolder Paper's update folder, or {@code null} if the server has it disabled */
    StagingArea(
            @NotNull Path updatesDir,
            @NotNull Path moduleDir,
            @Nullable Path updateFolder,
            @NotNull String pluginName,
            @NotNull String pluginClass,
            @NotNull UpdateSource source,
            @NotNull Logger logger
    ) {
        this.updatesDir = updatesDir;
        this.moduleDir = moduleDir;
        this.updateFolder = updateFolder;
        this.pluginName = pluginName;
        this.pluginClass = pluginClass;
        this.source = source;
        this.logger = logger;
    }

    /**
     * The jars in the module folder.
     *
     * @param modules    jars of the modules that the source publishes, keyed by module name
     * @param unreadable jars that may or may not be such a module
     */
    private record InstalledJars(@NotNull Map<String, List<Path>> modules, @NotNull List<Path> unreadable) {
    }

    /** Names of the installed modules that the source publishes. */
    @NotNull Set<String> installedModules() throws IOException {
        InstalledJars installed = installedJars();
        for (Path jar : installed.unreadable()) {
            if (this.reportedUnreadable.add(jar)) {
                this.logger.warning("Cannot read " + jar + "; if it is a module, it is left out of updates");
            }
        }
        return Set.copyOf(installed.modules().keySet());
    }

    /** An empty folder for downloads, on the same disk as the staged modules. */
    @NotNull Path emptyWorkFolder() throws IOException {
        deleteTree(this.updatesDir.resolve(WORK_FOLDER));
        return Files.createDirectories(this.updatesDir.resolve(WORK_FOLDER));
    }

    /** Failing to clean up is logged and not thrown, so it cannot turn a finished update into a failure. */
    void deleteWorkFolder() {
        cleanUp(this.updatesDir.resolve(WORK_FOLDER));
    }

    /**
     * True if this version waits for the next start with a file for each of these modules. It may
     * lack one that was installed after it was staged.
     */
    boolean isStaged(@NotNull ReleaseVersion version, @NotNull Set<String> modules) {
        Path folder = this.updatesDir.resolve(version.toString());
        return isWaiting(version) && modules.stream().allMatch(module ->
                Files.isRegularFile(folder.resolve(this.source.moduleAssetName(module, version))));
    }

    /** The version staged here that Paper installs at the next start, if any. */
    @NotNull Optional<ReleaseVersion> waitingVersion() throws IOException {
        return versionFolders().keySet().stream().filter(this::isWaiting).findFirst();
    }

    private boolean isWaiting(@NotNull ReleaseVersion version) {
        return this.updateFolder != null
                && Files.isDirectory(this.updatesDir.resolve(version.toString()))
                && Files.isRegularFile(this.updateFolder.resolve(this.source.pluginAssetName(version)));
    }

    /**
     * Fails if {@link #stage} could not succeed, so that nothing is downloaded in vain.
     *
     * @throws IOException if the server's update folder is disabled, or an admin has put their own
     *                     jar for this plugin there
     */
    void requireStageable() throws IOException {
        if (this.updateFolder == null) {
            throw new IOException("The server's update folder is disabled; set settings.update-folder in bukkit.yml");
        }
        for (Path waiting : waitingPluginJars()) {
            if (!isOurs(waiting)) {
                throw new IOException(waiting + " was not put there by the updater; remove it to allow updates");
            }
        }
    }

    /**
     * Moves verified files into place for the next start, replacing an update that is still waiting.
     *
     * @param modules downloaded module jars keyed by module name
     * @throws IOException if a file cannot be moved, or for the reasons in {@link #requireStageable}
     */
    void stage(@NotNull ReleaseVersion version, @NotNull Path pluginJar, @NotNull Map<String, Path> modules)
            throws IOException {
        requireStageable();
        Files.createDirectories(this.updateFolder);
        // Plugin jar first: an interruption must never leave it waiting without its modules.
        for (Path waiting : waitingPluginJars()) {
            Files.delete(waiting);
        }
        for (Path folder : versionFolders().values()) {
            deleteTree(folder);
        }

        Path folder = Files.createDirectories(this.updatesDir.resolve(version.toString()));
        for (Map.Entry<String, Path> module : modules.entrySet()) {
            Files.move(module.getValue(), folder.resolve(this.source.moduleAssetName(module.getKey(), version)));
        }
        moveInOneStep(pluginJar, this.updateFolder.resolve(this.source.pluginAssetName(version)));
    }

    /**
     * Swaps in the modules staged with the running version and clears updates that can no longer
     * apply. Must run before any module is loaded. File errors are logged, never thrown: a module
     * that cannot be swapped stays as it is and is tried again at the next start.
     */
    void applyModules(@NotNull ReleaseVersion running) {
        try {
            for (Map.Entry<ReleaseVersion, Path> staged : versionFolders().entrySet()) {
                boolean finished = staged.getKey().equals(running)
                        ? swapModules(staged.getKey(), staged.getValue())
                        : !isWaiting(staged.getKey());
                if (finished) {
                    cleanUp(staged.getValue());
                }
            }
            deleteWorkFolder();
        } catch (IOException | RuntimeException e) {
            this.logger.log(Level.SEVERE, "Could not finish applying an update from " + this.updatesDir, e);
        }
    }

    private boolean swapModules(@NotNull ReleaseVersion version, @NotNull Path folder) throws IOException {
        InstalledJars installed = installedJars();
        boolean complete = true;
        for (String module : this.source.moduleAssets().keySet()) {
            Path staged = folder.resolve(this.source.moduleAssetName(module, version));
            List<Path> current = installed.modules().get(module);
            if (!Files.isRegularFile(staged)) {
                if (current != null) {
                    this.logger.warning("Module " + module + " was not part of the update to " + version
                            + ". If its version is older, replace it by hand: " + current);
                }
                continue;
            }
            if (current == null) {
                if (!installed.unreadable().isEmpty()) {
                    complete = false;
                    this.logger.severe("Could not update module " + module + " to " + version
                            + ": it may be one of the jars that cannot be read, " + installed.unreadable()
                            + ". Trying again at the next start");
                }
                continue; // Otherwise the admin removed it while the update waited.
            }
            try {
                swapModule(staged, current);
                this.logger.info("Updated module " + module + " to " + version);
            } catch (IOException e) {
                complete = false;
                this.logger.log(Level.SEVERE, "Could not update module " + module + " to " + version
                        + "; its old version may not work with this plugin version. Trying again at the next start", e);
            }
        }
        return complete;
    }

    /** The new jar is in place before an old one is removed, so an interrupted swap can be repeated. */
    private void swapModule(@NotNull Path staged, @NotNull List<Path> current) throws IOException {
        Path target = this.moduleDir.resolve(staged.getFileName());
        // Not a .jar name, so the module loader ignores a leftover.
        Path temporary = this.moduleDir.resolve(staged.getFileName() + ".tmp");
        try {
            Files.copy(staged, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        for (Path old : current) {
            // Not a name comparison: on Windows, names differing only in case are the same file.
            if (Files.exists(old) && !Files.isSameFile(old, target)) {
                Files.delete(old);
            }
        }
    }

    private @NotNull InstalledJars installedJars() throws IOException {
        Map<String, List<Path>> found = new HashMap<>();
        List<Path> unreadable = new ArrayList<>();
        if (!Files.isDirectory(this.moduleDir)) {
            return new InstalledJars(found, unreadable);
        }
        List<Path> jars;
        // Recursive because ModuleLoader is.
        try (Stream<Path> files = Files.walk(this.moduleDir)) {
            jars = files.filter(file -> file.getFileName().toString().endsWith(".jar") && Files.isRegularFile(file))
                    .toList();
        }
        for (Path jar : jars) {
            Optional<ModuleManifest> manifest;
            try {
                manifest = ModuleManifest.readFrom(jar);
            } catch (IOException e) {
                unreadable.add(jar);
                continue;
            }
            manifest.filter(m -> m.expectedPluginClass().equals(this.pluginClass)
                            && this.source.moduleAssets().containsKey(m.moduleName()))
                    .ifPresent(m -> found.computeIfAbsent(m.moduleName(), name -> new ArrayList<>()).add(jar));
        }
        return new InstalledJars(found, unreadable);
    }

    private @NotNull Map<ReleaseVersion, Path> versionFolders() throws IOException {
        Map<ReleaseVersion, Path> folders = new LinkedHashMap<>();
        if (Files.isDirectory(this.updatesDir)) {
            try (Stream<Path> children = Files.list(this.updatesDir)) {
                children.filter(Files::isDirectory).forEach(folder ->
                        ReleaseVersion.parse(folder.getFileName().toString())
                                .ifPresent(version -> folders.put(version, folder)));
            }
        }
        return folders;
    }

    /** Every file Paper would install as an update of this plugin. */
    private @NotNull List<Path> waitingPluginJars() throws IOException {
        List<Path> waiting = new ArrayList<>();
        if (this.updateFolder == null || !Files.isDirectory(this.updateFolder)) {
            return waiting;
        }
        List<Path> files;
        try (Stream<Path> children = Files.list(this.updateFolder)) {
            files = children.filter(Files::isRegularFile).toList();
        }
        for (Path file : files) {
            try {
                if (PluginJar.read(file).name().equals(this.pluginName)) {
                    waiting.add(file);
                }
            } catch (IOException e) {
                // Not a plugin; Paper skips it too.
            }
        }
        return waiting;
    }

    private boolean isOurs(@NotNull Path waiting) throws IOException {
        return versionFolders().keySet().stream()
                .anyMatch(version -> waiting.getFileName().toString().equals(this.source.pluginAssetName(version)));
    }

    private void moveInOneStep(@NotNull Path from, @NotNull Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // The update folder is on another disk, so copy to that disk first and rename there. Paper
            // opens every file directly in the folder, whatever its extension, but no subfolder.
            Path folder = Files.createDirectories(to.resolveSibling(WORK_FOLDER));
            try {
                Path copy = folder.resolve(to.getFileName());
                Files.copy(from, copy, StandardCopyOption.REPLACE_EXISTING);
                Files.move(copy, to, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                cleanUp(folder);
            }
        }
    }

    private void cleanUp(@NotNull Path folder) {
        try {
            deleteTree(folder);
        } catch (IOException e) {
            this.logger.log(Level.WARNING, "Could not delete " + folder, e);
        }
    }

    private static void deleteTree(@NotNull Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public @NotNull FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attributes)
                    throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public @NotNull FileVisitResult postVisitDirectory(@NotNull Path directory, @Nullable IOException failure)
                    throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
