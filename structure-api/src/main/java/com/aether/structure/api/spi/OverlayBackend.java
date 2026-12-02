package com.aether.structure.api.spi;

import com.aether.structure.api.OverlayHandle;
import com.aether.structure.api.model.StructureBox;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

/**
 * Backend for zero-disk temporary structure overlays.
 *
 * <p>Overlays never touch {@code ChunkAccess} or the region files; they are consulted at query time
 * through a {@code StructureManager} proxy, so an auto-save or a hard crash cannot leak temporary
 * structures into the world. Every rule is removable in O(1) through its {@link OverlayHandle}.</p>
 */
public interface OverlayBackend {

    /**
     * Adds a structure inside a box.
     *
     * @param world               target world
     * @param structureKey        structure to present
     * @param boxOrNullForWorld   block box to restrict the rule to, or {@code null} for the whole world
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    OverlayHandle inject(World world, NamespacedKey structureKey, StructureBox boxOrNullForWorld);

    /**
     * Hides a structure inside a box.
     *
     * @param world             target world
     * @param structureKey      structure to hide
     * @param boxOrNullForWorld block box to restrict the rule to, or {@code null} for the whole world
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    OverlayHandle hide(World world, NamespacedKey structureKey, StructureBox boxOrNullForWorld);

    /**
     * Atomically hides {@code fromKey} and presents {@code toKey} inside a box.
     *
     * @param world             target world
     * @param fromKey           structure to hide
     * @param toKey             structure to present
     * @param boxOrNullForWorld block box to restrict the rule to, or {@code null} for the whole world
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNullForWorld);

    /**
     * Drops every overlay rule registered for one world.
     *
     * @param world world whose rules should be cleared
     */
    void clearWorld(World world);

    /**
     * Drops every overlay rule for every world.
     *
     * <p>Called on plugin shutdown to guarantee no overlay survives a reload.</p>
     */
    void clearAll();
}
