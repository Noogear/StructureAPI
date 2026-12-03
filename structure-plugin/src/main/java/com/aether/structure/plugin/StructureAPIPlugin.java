package com.aether.structure.plugin;

import com.aether.structure.api.StructureAPI;
import com.aether.structure.moonrise.MoonriseStructureEngine;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

/**
 * Standalone wrapper plugin that publishes a ready-made {@link StructureAPI} instance.
 *
 * <p>Installing this plugin is the zero-code way to let other plugins call
 * {@link StructureAPI#of(org.bukkit.World)} without bundling {@code structure-moonrise} themselves.
 * On enable it registers the default Moonrise engine; on disable it drops every temporary overlay
 * before unregistering, so no overlay rule survives a reload.</p>
 */
public final class StructureAPIPlugin extends JavaPlugin {

    /**
     * Registers the default engine, or logs the failure and leaves the API unregistered when the
     * server is not a compatible Paper/Folia build.
     */
    @Override public void onEnable() {
        try {
            StructureAPI.Provider.register(MoonriseStructureEngine.createDefault(this));
            getLogger().info("[StructureAPI 1.0.0] Enabled on " + Bukkit.getName() + " " + Bukkit.getMinecraftVersion());
        } catch (Throwable t) { getLogger().log(Level.SEVERE, "[StructureAPI 1.0.0] Init failed", t); }
    }

    /** Clears every overlay rule and unregisters the API. */
    @Override public void onDisable() {
        try { StructureAPI.Provider.get().overlays().uninstallAll(); } catch (Throwable ignored) {}
        StructureAPI.Provider.unregister();
    }
}
