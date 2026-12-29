package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

/** How much of an update happens without an admin asking for it. */
public enum UpdateMode {
    /** No scheduled checks. Checks and downloads an admin asks for still work. */
    OFF,
    /** Scheduled checks report new releases; an admin decides whether to download. */
    NOTIFY,
    /** Scheduled checks also download new releases, which apply at the next restart. */
    AUTO
}
