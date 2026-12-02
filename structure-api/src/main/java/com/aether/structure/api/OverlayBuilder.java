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
     * Revokes every overlay rule registered for the target's world.
     *
     * <p>Unlike {@link OverlayHandle#revoke()} this is world-wide, not scope-limited.</p>
     */
    void clearAll();
}
