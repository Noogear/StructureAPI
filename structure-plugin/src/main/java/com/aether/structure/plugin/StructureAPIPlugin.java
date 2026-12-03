package com.aether.structure.plugin;

import com.aether.structure.moonrise.MoonriseStructureEngine;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

/**
 * Standalone wrapper plugin that publishes a shared {@link com.aether.structure.api.StructureAPI} instance.
 *
 * <p>Installing this plugin is the zero-code way to let other plugins call
 * {@link com.aether.structure.api.StructureAPI#of(org.bukkit.World)} without bundling
 * {@code structure-moonrise} themselves. On enable it acquires (or creates and publishes) the
 * shared engine through {@link MoonriseStructureEngine#acquireOrCreate(org.bukkit.plugin.Plugin)},
 * so a single ASM proxy is reused across every plugin on the server.</p>
 */
public final class StructureAPIPlugin extends JavaPlugin {

    /** Creates the plugin instance; Bukkit instantiates it from {@code plugin.yml}. */
    public StructureAPIPlugin() {}

    /**
     * Acquires the shared engine, or creates and publishes one when this plugin is the first to
     * enable. A failure is logged and leaves the API unregistered, which happens when the server
     * is not a compatible Paper/Folia build.
     */
    @Override public void onEnable() {
        try {
            MoonriseStructureEngine.acquireOrCreate(this);
            getLogger().info("[StructureAPI 1.0.0] Enabled on " + Bukkit.getName() + " " + Bukkit.getMinecraftVersion());
        } catch (Throwable t) { getLogger().log(Level.SEVERE, "[StructureAPI 1.0.0] Init failed", t); }
    }

    /**
     * Releases everything this plugin holds: its owned overlay rules, its reference on the shared
     * proxy (uninstalling it when the last user exits) and its Bukkit service registration.
     */
    @Override public void onDisable() {
        MoonriseStructureEngine.release(this);
    }
}
