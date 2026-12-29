package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/**
 * The operator's updater settings, meant to be nested in the host plugin's own config. Every value
 * may be missing.
 *
 * @param mode               {@code off}, {@code notify} (the default) or {@code auto}. A string rather
 *                           than an {@link UpdateMode} because YAML reads an unquoted {@code off} as
 *                           {@code false}, which would fail to load as an enum and take the host's
 *                           whole config with it; use {@link #updateMode()}
 * @param checkIntervalHours hours between checks; missing or 0 means 6, and the minimum is 1
 * @param pinnedVersion      the only version to offer or download, or blank for the newest
 */
@ConfigSerializable
public record UpdateSettings(@Nullable String mode, int checkIntervalHours, @Nullable String pinnedVersion) {

    private static final int DEFAULT_INTERVAL_HOURS = 6;

    /** The configured mode, or {@link UpdateMode#NOTIFY} when it is missing or not recognised. */
    public @NotNull UpdateMode updateMode() {
        return parseMode().orElse(UpdateMode.NOTIFY);
    }

    /** The time between scheduled checks, at least one hour. */
    public @NotNull Duration checkInterval() {
        int hours = this.checkIntervalHours == 0 ? DEFAULT_INTERVAL_HOURS : this.checkIntervalHours;
        return Duration.ofHours(Math.max(1, hours));
    }

    boolean hasUnknownMode() {
        return this.mode != null && !this.mode.isBlank() && parseMode().isEmpty();
    }

    /** True for an invalid pin too, so that it stops updates instead of being ignored. */
    boolean isPinned() {
        return this.pinnedVersion != null && !this.pinnedVersion.isBlank();
    }

    @NotNull Optional<ReleaseVersion> pin() {
        return this.pinnedVersion == null ? Optional.empty() : ReleaseVersion.parse(this.pinnedVersion);
    }

    private @NotNull Optional<UpdateMode> parseMode() {
        if (this.mode == null) {
            return Optional.empty();
        }
        return switch (this.mode.trim().toLowerCase(Locale.ROOT)) {
            case "off", "false" -> Optional.of(UpdateMode.OFF);
            case "notify" -> Optional.of(UpdateMode.NOTIFY);
            case "auto" -> Optional.of(UpdateMode.AUTO);
            default -> Optional.empty();
        };
    }
}
