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

    /** Names of the installed modules that the source publishes. */
    @NotNull Set<String> installedModules() throws IOException {
        return Set.copyOf(installedModuleJars().keySet());
    }

    /** An empty folder for downloads, on the same disk as the staged modules. */
    @NotNull Path emptyWorkFolder() throws IOException {
        deleteWorkFolder();
        return Files.createDirectories(this.updatesDir.resolve(WORK_FOLDER));
    }

    void deleteWorkFolder() throws IOException {
        deleteTree(this.updatesDir.resolve(WORK_FOLDER));
    }

    /** True if this version was staged here and Paper has not installed it yet. */
    boolean isStaged(@NotNull ReleaseVersion version) {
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
        String name = this.source.pluginAssetName(version);
        // Paper opens every file in its update folder whatever the extension, so a partly copied file
        // must wait beside the folder and not in it.
        moveInOneStep(pluginJar, this.updateFolder.resolve(name), this.updateFolder.resolveSibling("." + name + ".tmp"));
    }

    /**
     * Swaps in the modules staged with the running version and clears updates that can no longer
     * apply. Must run before any module is loaded. File errors are logged, never thrown: a module
     * that cannot be swapped stays as it is and is tried again at the next start.
     */
    void applyModules(@NotNull ReleaseVersion running) {
        try {
            deleteWorkFolder();
            for (Map.Entry<ReleaseVersion, Path> staged : versionFolders().entrySet()) {
                boolean finished = staged.getKey().equals(running)
                        ? swapModules(staged.getKey(), staged.getValue())
                        : !isStaged(staged.getKey());
                if (finished) {
                    deleteTree(staged.getValue());
                }
            }
        } catch (IOException | RuntimeException e) {
            this.logger.log(Level.SEVERE, "Could not finish applying an update from " + this.updatesDir, e);
        }
    }

    private boolean swapModules(@NotNull ReleaseVersion version, @NotNull Path folder) throws IOException {
        Map<String, List<Path>> installed = installedModuleJars();
        boolean complete = true;
        for (String module : this.source.moduleAssets().keySet()) {
            Path staged = folder.resolve(this.source.moduleAssetName(module, version));
            List<Path> current = installed.get(module);
            if (current == null || !Files.isRegularFile(staged)) {
                continue; // Removed by the admin while the update waited, or never part of it.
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

    private @NotNull Map<String, List<Path>> installedModuleJars() throws IOException {
        Map<String, List<Path>> found = new HashMap<>();
        if (!Files.isDirectory(this.moduleDir)) {
            return found;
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
                continue; // The module loader reports it.
            }
            manifest.filter(m -> m.expectedPluginClass().equals(this.pluginClass)
                            && this.source.moduleAssets().containsKey(m.moduleName()))
                    .ifPresent(m -> found.computeIfAbsent(m.moduleName(), name -> new ArrayList<>()).add(jar));
        }
        return found;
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

    private static void moveInOneStep(@NotNull Path from, @NotNull Path to, @NotNull Path temporary)
            throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            try {
                Files.copy(from, temporary, StandardCopyOption.REPLACE_EXISTING);
                Files.move(temporary, to, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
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
