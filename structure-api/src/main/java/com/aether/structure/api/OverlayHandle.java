package com.aether.structure.api;

import com.aether.structure.api.model.StructureBox;
import org.bukkit.World;

/**
 * Live handle for a zero-disk, crash-proof temporary overlay.
 *
 * <p>Call {@link #revoke()} or {@code close()} to undo the rule in O(1) time. Revocation is
 * idempotent, and the handle can be used with {@code try-with-resources}.</p>
 */
public interface OverlayHandle extends AutoCloseable {

    /**
     * Identifier of the rule behind this handle.
     *
     * <p>For a handle produced by {@code replace(from, to)} this is the id of the added rule; the
     * paired hide-rule is revoked together with it.</p>
     *
     * @return the internal rule id
     */
    long id();

    /**
     * World the rule applies to.
     *
     * @return the target world
     */
    World world();

    /**
     * Bounds the rule is restricted to.
     *
     * <p>Never {@code null}: a rule registered without an explicit box reports the full world
     * bounds rather than {@code null}.</p>
     *
     * @return the effective block box, covering the whole world for unscoped rules
     */
    StructureBox bounds();

    /**
     * Whether the rule is still applied.
     *
     * @return {@code true} until {@link #revoke()} is called or the underlying rule was removed
     *         by a scope/owner cleanup
     */
    boolean isActive();

    /** Immediately revokes this overlay rule in O(1) time. Idempotent. */
    void revoke();

    /** {@inheritDoc} */
    @Override default void close() { revoke(); }
}
