package com.aether.structure.api;

import org.bukkit.NamespacedKey;
import org.bukkit.plugin.Plugin;

/**
 * Zero-disk temporary overlay actions scoped to a {@link StructureTarget}.
 *
 * <p>Each call registers one rule and returns a {@link OverlayHandle}; the rule stays active until
 * the handle is revoked, so nothing is written to {@code ChunkAccess} or the region files.</p>
 *
 * <p>Configuration methods ({@link #visibleToBukkitApi(boolean)}, {@link #owner(String)},
 * {@link #key(String)}) affect only rules created <em>after</em> the call on this builder instance.</p>
 */
public interface OverlayBuilder {

    /**
     * Presents a structure inside the target scope.
     *
     * @param structureKey structure to present
     * @return the live handle for the new rule
     */
    OverlayHandle inject(NamespacedKey structureKey);

    /**
     * Hides a structure inside the target scope.
     *
     * @param structureKey structure to hide
     * @return the live handle for the new rule
     */
    OverlayHandle hide(NamespacedKey structureKey);

    /**
     * Atomically presents {@code toKey} in place of {@code fromKey} inside the target scope.
     *
     * @param fromKey structure to hide
     * @param toKey   structure to present
     * @return the live handle for the new rule
     */
    OverlayHandle replace(NamespacedKey fromKey, NamespacedKey toKey);

    /**
     * Exposes rules created by this builder to Paper's {@code Chunk#getStructures()} and
     * {@code World#getStructures(...)} APIs (disabled by default).
     *
     * @return this builder
     */
    default OverlayBuilder visibleToBukkitApi() { return visibleToBukkitApi(true); }

    /**
     * Controls whether rules created by this builder are visible to Paper's
     * {@code Chunk#getStructures()} and {@code World#getStructures(...)} APIs.
     *
     * <p>The setting only affects rules created after this call; rules already registered keep the
     * visibility they were created with.</p>
     *
     * @param visible {@code true} to expose overlays to Bukkit/Paper structure queries
     * @return this builder
     */
    OverlayBuilder visibleToBukkitApi(boolean visible);

    /**
     * Binds rules and cleanup actions created by this builder to a specific plugin owner.
     * Rules owned by a plugin are automatically reclaimed when that plugin disables, and
     * {@link #clearScope()} / {@link #clearAll()} only touch that owner's rules.
     *
     * @param plugin owning plugin, or {@code null} for the global namespace
     * @return this builder
     */
    default OverlayBuilder owner(Plugin plugin) { return owner(plugin != null ? plugin.getName() : null); }

    /**
     * Binds rules and cleanup actions created by this builder to a named owner namespace.
     *
     * <p>Once an owner is set, {@link #clearScope()} and {@link #clearAll()} are narrowed to that
     * owner's rules instead of touching every rule in the world.</p>
     *
     * @param ownerName owner identifier, or {@code null} for the global namespace
     * @return this builder
     */
    OverlayBuilder owner(String ownerName);

    /**
     * Assigns an idempotent rule key within the current owner namespace. Re-registering the same
     * {@code (owner, key)} atomically replaces the previous rule instead of stacking duplicates.
     *
     * @param ruleKey unique key within the owner namespace, or {@code null} for an anonymous rule
     * @return this builder
     */
    OverlayBuilder key(String ruleKey);

    /**
     * Revokes overlay rules registered for the target's world.
     *
     * <p>Scope depends on {@link #owner(String)}: with an owner set only that owner's rules in the
     * world are revoked, otherwise every rule in the world is revoked. Either way this is
     * world-wide, not limited to the target's scope, and the ASM proxy stays installed.</p>
     */
    void clearAll();

    /**
     * Revokes all overlay rules intersecting this target scope without touching rules elsewhere
     * in the world or uninstalling the ASM proxy.
     *
     * <p>With an owner set via {@link #owner(String)} only that owner's rules are revoked.</p>
     *
     * @return number of overlay rules revoked
     */
    int clearScope();

    /**
     * Clears all overlay rules for the target's world and uninstalls the ASM proxy, restoring
     * the original vanilla {@code StructureManager}.
     *
     * <p>This is always world-wide and ignores any owner set via {@link #owner(String)}.</p>
     *
     * @return {@code true} if an active proxy was uninstalled, {@code false} if none was installed
     */
    boolean restoreVanilla();
}
