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
 *
 * <p>Implementations that support owner scoping or Bukkit visibility override the corresponding
 * default methods; the defaults here simply drop the extra arguments so that a minimal backend only
 * has to implement the three basic rule methods plus {@link #clearWorld(World)} and
 * {@link #clearAll()}.</p>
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
     * Adds a structure and optionally exposes it to Paper's structure query APIs.
     *
     * <p>Default implementation drops {@code visibleToBukkitApi} and delegates to the three-argument
     * {@link #inject(World, NamespacedKey, StructureBox)}; override it to make the flag effective.</p>
     *
     * @param world               target world
     * @param structureKey        structure to present
     * @param boxOrNullForWorld   block box to restrict the rule to, or {@code null} for the whole world
     * @param visibleToBukkitApi  {@code true} to also expose the rule to
     *                            {@code Chunk#getStructures()} and {@code World#getStructures(...)}
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    default OverlayHandle inject(World world, NamespacedKey structureKey, StructureBox boxOrNullForWorld, boolean visibleToBukkitApi) {
        return inject(world, structureKey, boxOrNullForWorld);
    }

    /**
     * Hides a structure and optionally exposes the rule to Paper's structure query APIs.
     *
     * <p>Default implementation drops {@code visibleToBukkitApi} and delegates to the three-argument
     * {@link #hide(World, NamespacedKey, StructureBox)}; override it to make the flag effective.</p>
     *
     * @param world              target world
     * @param structureKey       structure to hide
     * @param boxOrNullForWorld  block box to restrict the rule to, or {@code null} for the whole world
     * @param visibleToBukkitApi {@code true} to also expose the rule to Paper's structure queries
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    default OverlayHandle hide(World world, NamespacedKey structureKey, StructureBox boxOrNullForWorld, boolean visibleToBukkitApi) {
        return hide(world, structureKey, boxOrNullForWorld);
    }

    /**
     * Swaps one structure for another and optionally exposes the rule to Paper's structure query APIs.
     *
     * <p>Default implementation drops {@code visibleToBukkitApi} and delegates to the four-argument
     * {@link #replace(World, NamespacedKey, NamespacedKey, StructureBox)}.</p>
     *
     * @param world              target world
     * @param fromKey            structure to hide
     * @param toKey              structure to present
     * @param boxOrNullForWorld  block box to restrict the rule to, or {@code null} for the whole world
     * @param visibleToBukkitApi {@code true} to also expose the rule to Paper's structure queries
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    default OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNullForWorld, boolean visibleToBukkitApi) {
        return replace(world, fromKey, toKey, boxOrNullForWorld);
    }

    /**
     * Adds an owned structure rule, optionally visible to Paper's structure query APIs.
     *
     * <p>Default implementation drops {@code owner} and {@code ruleKey} and delegates to the
     * four-argument {@link #inject(World, NamespacedKey, StructureBox, boolean)}.</p>
     *
     * @param world              target world
     * @param structureKey       structure to present
     * @param boxOrNullForWorld  block box to restrict the rule to, or {@code null} for the whole world
     * @param visibleToBukkitApi {@code true} to also expose the rule to Paper's structure queries
     * @param owner              owner namespace the rule belongs to, or {@code null} for global
     * @param ruleKey            idempotent key within {@code owner}, or {@code null} for an anonymous rule
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    default OverlayHandle inject(World world, NamespacedKey structureKey, StructureBox boxOrNullForWorld,
                                 boolean visibleToBukkitApi, String owner, String ruleKey) {
        return inject(world, structureKey, boxOrNullForWorld, visibleToBukkitApi);
    }

    /**
     * Hides a structure with an owned rule, optionally visible to Paper's structure query APIs.
     *
     * <p>Default implementation drops {@code owner} and {@code ruleKey} and delegates to the
     * four-argument {@link #hide(World, NamespacedKey, StructureBox, boolean)}.</p>
     *
     * @param world              target world
     * @param structureKey       structure to hide
     * @param boxOrNullForWorld  block box to restrict the rule to, or {@code null} for the whole world
     * @param visibleToBukkitApi {@code true} to also expose the rule to Paper's structure queries
     * @param owner              owner namespace the rule belongs to, or {@code null} for global
     * @param ruleKey            idempotent key within {@code owner}, or {@code null} for an anonymous rule
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    default OverlayHandle hide(World world, NamespacedKey structureKey, StructureBox boxOrNullForWorld,
                               boolean visibleToBukkitApi, String owner, String ruleKey) {
        return hide(world, structureKey, boxOrNullForWorld, visibleToBukkitApi);
    }

    /**
     * Swaps one structure for another with an owned rule, optionally visible to Paper's structure query APIs.
     *
     * <p>Default implementation drops {@code owner} and {@code ruleKey} and delegates to the
     * five-argument {@link #replace(World, NamespacedKey, NamespacedKey, StructureBox, boolean)}.</p>
     *
     * @param world              target world
     * @param fromKey            structure to hide
     * @param toKey              structure to present
     * @param boxOrNullForWorld  block box to restrict the rule to, or {@code null} for the whole world
     * @param visibleToBukkitApi {@code true} to also expose the rule to Paper's structure queries
     * @param owner              owner namespace the rule belongs to, or {@code null} for global
     * @param ruleKey            idempotent key within {@code owner}, or {@code null} for an anonymous rule
     * @return a handle that revokes the rule on {@link OverlayHandle#revoke()}
     */
    default OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNullForWorld,
                                  boolean visibleToBukkitApi, String owner, String ruleKey) {
        return replace(world, fromKey, toKey, boxOrNullForWorld, visibleToBukkitApi);
    }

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

    /**
     * Revokes all overlay rules intersecting {@code boxOrNullForWorld} in {@code world}.
     *
     * <p>Default implementation falls back to {@link #clearWorld(World)}, which is broader than a
     * box-limited revocation, and reports {@code 0}; override it to revoke by box.</p>
     *
     * @param world             target world
     * @param boxOrNullForWorld block box to clear, or {@code null} to clear the whole world
     * @return number of overlay rules revoked
     */
    default int clearBox(World world, StructureBox boxOrNullForWorld) {
        clearWorld(world);
        return 0;
    }

    /**
     * Revokes the rules of one owner across an entire world.
     *
     * <p>Default implementation ignores {@code owner} and delegates to
     * {@link #clearBox(World, StructureBox)} with {@code null}, which clears every rule in the world.</p>
     *
     * @param world target world
     * @param owner owner namespace whose rules should be revoked, or {@code null} for global
     * @return number of overlay rules revoked
     */
    default int clearOwnerWorld(World world, String owner) {
        return clearBox(world, null);
    }

    /**
     * Revokes the rules of one owner inside a box.
     *
     * <p>Default implementation ignores {@code owner} and delegates to
     * {@link #clearBox(World, StructureBox)}, which clears matching rules of every owner.</p>
     *
     * @param world             target world
     * @param boxOrNullForWorld block box to clear, or {@code null} to clear the whole world
     * @param owner             owner namespace whose rules should be revoked, or {@code null} for global
     * @return number of overlay rules revoked
     */
    default int clearOwnerBox(World world, StructureBox boxOrNullForWorld, String owner) {
        return clearBox(world, boxOrNullForWorld);
    }

    /**
     * Revokes the rules of one owner across every world.
     *
     * <p>Default implementation does nothing and reports {@code 0}; override it to support
     * owner-based cleanup.</p>
     *
     * @param owner owner namespace whose rules should be revoked, or {@code null} for global
     * @return number of overlay rules revoked
     */
    default int clearOwnerAllWorlds(String owner) {
        return 0;
    }

    /**
     * Clears all overlay rules on {@code world} and uninstalls the proxy, restoring vanilla {@code StructureManager}.
     *
     * <p>Default implementation clears the world's rules but cannot uninstall a proxy, so it always
     * reports {@code false}.</p>
     *
     * @param world target world
     * @return {@code true} if a proxy was installed and restored
     */
    default boolean uninstall(World world) {
        clearWorld(world);
        return false;
    }

    /**
     * Clears all overlay rules and uninstalls proxies across every world.
     *
     * <p>Default implementation clears every rule but reports {@code 0} worlds restored.</p>
     *
     * @return number of worlds restored to vanilla {@code StructureManager}
     */
    default int uninstallAll() {
        clearAll();
        return 0;
    }
}
