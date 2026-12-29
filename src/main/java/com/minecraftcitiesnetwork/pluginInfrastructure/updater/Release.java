package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.util.Map;

/**
 * A published GitHub release.
 *
 * @param assets the release's files, keyed by file name
 */
record Release(@NotNull ReleaseVersion version, @NotNull String url, @NotNull Map<String, Asset> assets) {

    /**
     * @param sha256 the file's hash in hex, or {@code null} if GitHub lists none
     */
    record Asset(@NotNull String name, long size, @Nullable String sha256, @NotNull URI downloadUrl) {
    }
}
