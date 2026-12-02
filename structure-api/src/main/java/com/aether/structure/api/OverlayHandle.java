package com.aether.structure.api;

import com.aether.structure.api.model.StructureBox;
import org.bukkit.World;

/** Live handle for a zero-disk, crash-proof temporary overlay. Call {@link #revoke()} or close() to undo in O(1). */
public interface OverlayHandle extends AutoCloseable {

    /**
     * Unique identifier of the rule behind this handle.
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
     * @return the block box, or {@code null} when the rule covers the whole world
     */
    StructureBox bounds();

    /**
     * Whether the rule is still applied.
     *
     * @return {@code true} until {@link #revoke()} is called
     */
    boolean isActive();

    /** Immediately revokes this overlay rule in O(1) time. Idempotent. */
    void revoke();

    /** {@inheritDoc} */
    @Override default void close() { revoke(); }
}
