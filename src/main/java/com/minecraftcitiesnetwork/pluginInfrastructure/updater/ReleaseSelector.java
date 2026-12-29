package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Decides which release a server should move to. */
final class ReleaseSelector {

    /**
     * @param release    the release to move to, or {@code null} for none
     * @param incomplete newer releases that were passed over, newest first, with the files each lacks
     */
    record Selection(@Nullable Release release, @NotNull Map<ReleaseVersion, List<String>> incomplete) {
    }

    private ReleaseSelector() {
    }

    /**
     * Picks the newest release above {@code running} that has a verifiable file for the plugin and
     * for every installed module the source publishes. With a pin, only that version is considered.
     */
    static @NotNull Selection select(
            @NotNull List<Release> releases,
            @NotNull ReleaseVersion running,
            @NotNull UpdateSource source,
            @NotNull Set<String> installedModules,
            @Nullable ReleaseVersion pin
    ) {
        List<Release> newer = releases.stream()
                .filter(release -> release.version().compareTo(running) > 0)
                .filter(release -> pin == null || release.version().equals(pin))
                .sorted(Comparator.comparing(Release::version).reversed())
                .toList();
        Map<ReleaseVersion, List<String>> incomplete = new LinkedHashMap<>();
        for (Release release : newer) {
            List<String> missing = missingFiles(release, source, installedModules);
            if (missing.isEmpty()) {
                return new Selection(release, incomplete);
            }
            incomplete.put(release.version(), missing);
        }
        return new Selection(null, incomplete);
    }

    private static @NotNull List<String> missingFiles(
            @NotNull Release release,
            @NotNull UpdateSource source,
            @NotNull Set<String> installedModules
    ) {
        List<String> needed = new ArrayList<>();
        needed.add(source.pluginAssetName(release.version()));
        source.moduleAssets().keySet().stream()
                .filter(installedModules::contains)
                .sorted()
                .forEach(module -> needed.add(source.moduleAssetName(module, release.version())));
        needed.removeIf(name -> {
            Release.Asset asset = release.assets().get(name);
            return asset != null && asset.sha256() != null;
        });
        return needed;
    }
}
