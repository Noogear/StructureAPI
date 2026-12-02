package com.aether.structure.moonrise;

import com.aether.structure.api.StructureAPI;
import com.aether.structure.api.StructureEngine;
import com.aether.structure.api.spi.NoOpBlockBackend;
import org.bukkit.plugin.Plugin;

/**
 * Public entry point of the Paper/Folia implementation.
 *
 * <p>This is the only class an embedding plugin needs to touch: it wires the Moonrise-backed
 * overlay and persistence SPIs into a {@link StructureEngine}. Either register the result manually
 * with {@link StructureAPI.Provider#register(StructureAPI)} or rely on the {@code structure-plugin}
 * wrapper, which does it on enable.</p>
 */
public final class MoonriseStructureEngine {

    private MoonriseStructureEngine() {}

    /**
     * Builds an engine with default settings (64 concurrent cold chunk IO operations).
     *
     * @param plugin owning plugin, used for scheduling and event registration
     * @return a ready-to-register API instance, not yet registered
     * @throws Exception if the runtime Moonrise/NMS handles cannot be resolved
     */
    public static StructureAPI createDefault(Plugin plugin) throws Exception { return builder(plugin, 64).build(); }

    /**
     * Starts a customised engine assembly using the default cold IO limit.
     *
     * @param plugin owning plugin, used for scheduling and event registration
     * @return a builder pre-populated with the Moonrise backends
     * @throws Exception if the runtime Moonrise/NMS handles cannot be resolved
     */
    public static StructureEngine.Builder builder(Plugin plugin) throws Exception { return builder(plugin, 64); }

    /**
     * Starts a customised engine assembly.
     *
     * @param plugin              owning plugin, used for scheduling and event registration
     * @param maxConcurrentColdIo maximum simultaneous cold chunk region-file operations; values
     *                            below 8 are raised to 8
     * @return a builder pre-populated with the Moonrise backends
     * @throws Exception if the runtime Moonrise/NMS handles cannot be resolved
     */
    public static StructureEngine.Builder builder(Plugin plugin, int maxConcurrentColdIo) throws Exception {
        MoonriseHandles handles = new MoonriseHandles();
        return StructureEngine.builder()
                .overlays(new MoonriseOverlayBackend(plugin, handles))
                .persistence(new MoonrisePersistenceBackend(plugin, handles, maxConcurrentColdIo))
                .blocks(NoOpBlockBackend.INSTANCE);
    }
}
