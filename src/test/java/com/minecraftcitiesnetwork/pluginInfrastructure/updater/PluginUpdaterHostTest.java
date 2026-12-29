package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import io.papermc.paper.plugin.configuration.PluginMeta;
import org.bukkit.Server;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** How the updater reads its surroundings from a real plugin. */
class PluginUpdaterHostTest {

    private Plugin plugin;
    private Server server;
    private BukkitScheduler scheduler;

    @BeforeEach
    void setUp() {
        this.plugin = mock(Plugin.class);
        this.server = mock(Server.class);
        this.scheduler = mock(BukkitScheduler.class);
        PluginMeta meta = mock(PluginMeta.class);
        when(meta.getName()).thenReturn("Realty");
        when(meta.getVersion()).thenReturn("2.7.0");
        when(this.plugin.getPluginMeta()).thenReturn(meta);
        when(this.plugin.getServer()).thenReturn(this.server);
        when(this.plugin.getDataFolder()).thenReturn(new File("plugins/Realty"));
        when(this.server.getScheduler()).thenReturn(this.scheduler);
        when(this.server.getMinecraftVersion()).thenReturn("26.3");
        when(this.server.getUpdateFolder()).thenReturn("update");
        when(this.server.getUpdateFolderFile()).thenReturn(new File("plugins/update"));
    }

    @Test
    void usesPapersUpdateFolder() {
        assertEquals(Path.of("plugins/update"), PluginUpdater.Host.of(this.plugin).updateFolder());
    }

    @Test
    @DisplayName("a blank update folder is disabled; its file would otherwise be the plugins folder itself")
    void hasNoUpdateFolderWhenDisabled() {
        when(this.server.getUpdateFolder()).thenReturn("");
        when(this.server.getUpdateFolderFile()).thenReturn(new File("plugins"));
        assertNull(PluginUpdater.Host.of(this.plugin).updateFolder());
    }

    @Test
    void dropsMainThreadTasksOnceThePluginIsDisabled() {
        when(this.scheduler.runTask(eq(this.plugin), any(Runnable.class)))
                .thenThrow(new IllegalPluginAccessException("disabled"));
        assertDoesNotThrow(() -> PluginUpdater.Host.of(this.plugin).mainThread().execute(() -> { }));
    }
}
