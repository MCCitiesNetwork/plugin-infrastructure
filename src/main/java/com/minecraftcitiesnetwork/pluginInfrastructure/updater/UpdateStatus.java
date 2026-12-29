package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * What the updater knows about a plugin's releases.
 *
 * @param state            the outcome
 * @param installedVersion the running plugin's version
 * @param newVersion       the release that is available or staged, if any
 * @param releaseUrl       that release's page, if any
 * @param message          an explanation for an admin, always present for {@link State#FAILED}
 */
public record UpdateStatus(
        @NotNull State state,
        @NotNull String installedVersion,
        @Nullable String newVersion,
        @Nullable String releaseUrl,
        @Nullable String message
) {

    public enum State {
        /** No check has succeeded yet. */
        UNKNOWN,
        UP_TO_DATE,
        /** A newer release can be downloaded. */
        AVAILABLE,
        /** A newer release is downloaded and applies at the next restart. */
        STAGED,
        /** A check or download failed; the installed files are unchanged. */
        FAILED
    }
}
