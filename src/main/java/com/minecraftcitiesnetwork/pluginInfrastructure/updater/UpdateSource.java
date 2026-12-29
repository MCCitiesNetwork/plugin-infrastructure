package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Where a plugin's releases are published and what their files are called. In each file name,
 * <code>{version}</code> stands for the release's version without a leading {@code v}.
 *
 * @param repository   the public GitHub repository, as {@code owner/name}
 * @param pluginAsset  the plugin jar's file name, such as <code>realty-paper-{version}-all.jar</code>
 * @param moduleAssets file names of the modules published with the plugin, keyed by the
 *                     {@code module-name} in their manifests. Every release must have all of them:
 *                     a release without a file that a server needs is not installed there
 */
public record UpdateSource(
        @NotNull String repository,
        @NotNull String pluginAsset,
        @NotNull Map<String, String> moduleAssets
) {

    private static final String VERSION = "{version}";
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");

    /** @throws IllegalArgumentException if the repository or a file name is malformed */
    public UpdateSource {
        if (!REPOSITORY.matcher(repository).matches()) {
            throw new IllegalArgumentException("Repository must be owner/name, was: " + repository);
        }
        moduleAssets = Map.copyOf(moduleAssets);
        requireAssetPattern(pluginAsset);
        moduleAssets.values().forEach(UpdateSource::requireAssetPattern);
    }

    @NotNull String pluginAssetName(@NotNull ReleaseVersion version) {
        return this.pluginAsset.replace(VERSION, version.toString());
    }

    @NotNull String moduleAssetName(@NotNull String module, @NotNull ReleaseVersion version) {
        return this.moduleAssets.get(module).replace(VERSION, version.toString());
    }

    private static void requireAssetPattern(@NotNull String pattern) {
        if (!pattern.contains(VERSION) || !pattern.endsWith(".jar")
                || pattern.contains("/") || pattern.contains("\\")) {
            throw new IllegalArgumentException(
                    "Asset must be a .jar file name containing " + VERSION + ", was: " + pattern);
        }
    }
}
