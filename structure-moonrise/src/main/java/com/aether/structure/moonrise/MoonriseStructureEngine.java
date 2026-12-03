package com.aether.structure.moonrise;

import com.aether.structure.api.StructureAPI;
import com.aether.structure.api.StructureEngine;
import com.aether.structure.api.spi.NoOpBlockBackend;
import com.aether.structure.api.spi.OverlayBackend;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Public entry point of the Paper/Folia implementation.
 *
 * <p>Supports 3-tier multi-plugin discovery via {@link #acquireOrCreate(Plugin)}:
 * (1) direct reuse of an already-registered {@link StructureAPI} / Bukkit {@code ServicesManager}
 * instance with zero forwarding overhead, (2) fallback to the JVM shared overlay dispatcher in
 * {@code System.getProperties()} when shaded and relocated by multiple plugins, or (3) installing
 * the single host ASM proxy and publishing the shared bridge.</p>
 */
public final class MoonriseStructureEngine {

    private static final Set<String> ACQUIRED_PLUGINS = ConcurrentHashMap.newKeySet();

    private MoonriseStructureEngine() {}

    /**
     * Acquires an existing shared {@link StructureAPI} instance if present (via {@code Provider} or
     * Bukkit {@code ServicesManager}), attaches to an existing JVM shared overlay bridge if another
     * relocated plugin installed the ASM proxy, or creates and publishes the host engine.
     *
     * @param plugin owning plugin
     * @return a ready {@link StructureAPI} instance
     * @throws Exception if runtime handles cannot be resolved
     */
    public static synchronized StructureAPI acquireOrCreate(Plugin plugin) throws Exception {
        String pluginName = plugin.getName();
        if (StructureAPI.Provider.isRegistered()) {
            StructureAPI existing = StructureAPI.Provider.get();
            if (ACQUIRED_PLUGINS.add(pluginName) && existing.overlays() instanceof MoonriseOverlayBackend host) {
                host.retainShared();
            }
            return existing;
        }
        RegisteredServiceProvider<StructureAPI> svc =
                Bukkit.getServicesManager().getRegistration(StructureAPI.class);
        if (svc != null && svc.getProvider() != null) {
            StructureAPI provider = svc.getProvider();
            StructureAPI.Provider.registerIfAbsent(provider);
            if (ACQUIRED_PLUGINS.add(pluginName) && provider.overlays() instanceof MoonriseOverlayBackend host) {
                host.retainShared();
            }
            return provider;
        }

        MoonriseHandles handles = new MoonriseHandles();
        Object existingBridge = System.getProperties().get(MoonriseOverlayBackend.SHARED_BRIDGE_KEY);
        if (existingBridge instanceof Map<?, ?> bridge) {
            OverlayBackend clientOverlay = new BridgedOverlayBackend(plugin, bridge);
            StructureAPI bridged = StructureEngine.builder()
                    .overlays(clientOverlay)
                    .persistence(new MoonrisePersistenceBackend(plugin, handles, 64))
                    .blocks(NoOpBlockBackend.INSTANCE)
                    .build();
            ACQUIRED_PLUGINS.add(pluginName);
            StructureAPI.Provider.registerIfAbsent(bridged);
            return bridged;
        }

        MoonriseOverlayBackend hostOverlay = new MoonriseOverlayBackend(plugin, handles);
        StructureAPI host = StructureEngine.builder()
                .overlays(hostOverlay)
                .persistence(new MoonrisePersistenceBackend(plugin, handles, 64))
                .blocks(NoOpBlockBackend.INSTANCE)
                .build();
        ACQUIRED_PLUGINS.add(pluginName);
        System.getProperties().putIfAbsent(MoonriseOverlayBackend.SHARED_BRIDGE_KEY, hostOverlay.exportSharedBridge());
        Bukkit.getServicesManager().register(StructureAPI.class, host, plugin, ServicePriority.Normal);
        StructureAPI.Provider.registerIfAbsent(host);
        return host;
    }

    /**
     * Releases resources held by {@code plugin} on shutdown: cleans up its owned overlay rules,
     * decrements the shared proxy reference count (uninstalling the ASM proxy and unregistering
     * {@link StructureAPI.Provider} only when the last user exits), and unregisters Bukkit services
     * owned by {@code plugin}.
     *
     * @param plugin shutting-down plugin
     */
    public static synchronized void release(Plugin plugin) {
        String pluginName = plugin.getName();
        boolean wasAcquired = ACQUIRED_PLUGINS.remove(pluginName);
        int remaining = ACQUIRED_PLUGINS.size();
        try {
            if (StructureAPI.Provider.isRegistered()) {
                StructureAPI api = StructureAPI.Provider.get();
                OverlayBackend ov = api.overlays();
                ov.clearOwnerAllWorlds(pluginName);
                if (wasAcquired) {
                    if (ov instanceof MoonriseOverlayBackend host) {
                        remaining = host.releaseShared();
                    } else if (ov instanceof BridgedOverlayBackend client) {
                        client.releaseShared();
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            Bukkit.getServicesManager().unregisterAll(plugin);
        } catch (Throwable ignored) {}
        if (ACQUIRED_PLUGINS.isEmpty() && remaining <= 0) {
            StructureAPI.Provider.unregister();
        }
    }

    /**
     * Builds a plain engine with default settings (64 concurrent cold chunk IO operations).
     *
     * <p>The result is <em>not</em> registered: pass it to
     * {@link StructureAPI.Provider#register(StructureAPI)} yourself, or use
     * {@link #acquireOrCreate(Plugin)} which also handles registration and proxy sharing.</p>
     *
     * @param plugin owning plugin, used for scheduling and event registration
     * @return an unregistered API instance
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
     * <p>The returned builder is not registered automatically; pass {@link StructureEngine.Builder#build()}
     * to {@link StructureAPI.Provider#register(StructureAPI)} yourself.</p>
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
