package com.aether.structure.api;

import org.bukkit.NamespacedKey;

/**
 * Zero-disk temporary overlay actions scoped to a {@link StructureTarget}.
 *
 * <p>Each call registers one rule and returns a {@link OverlayHandle}; the rule stays active until
 * the handle is revoked, so nothing is written to {@code ChunkAccess} or the region files.</p>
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
     * Revokes every overlay rule registered for the target's world.
     *
     * <p>Unlike {@link OverlayHandle#revoke()} this is world-wide, not scope-limited.</p>
     */
    void clearAll();

    /**
     * Revokes all overlay rules intersecting this target scope without touching rules elsewhere
     * in the world or uninstalling the ASM proxy.
     *
     * @return number of overlay rules revoked
     */
    int clearScope();

    /**
     * Clears all overlay rules for the target's world and uninstalls the ASM proxy, restoring
     * the original vanilla {@code StructureManager}.
     *
     * @return {@code true} if an active proxy was uninstalled, {@code false} if none was installed
     */
    boolean restoreVanilla();
}
