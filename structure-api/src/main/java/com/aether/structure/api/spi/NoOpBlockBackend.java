package com.aether.structure.api.spi;

import com.aether.structure.api.model.StructureScope;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.util.concurrent.CompletableFuture;

/**
 * Default {@link BlockMutationBackend} that never touches blocks.
 *
 * <p>Use it when only structure metadata should be edited, which is the common case for structure
 * spawning: vanilla derives spawns from structure NBT, not from the blocks themselves.</p>
 */
public final class NoOpBlockBackend implements BlockMutationBackend {

    /** Shared instance; the class is stateless and has a private constructor. */
    public static final NoOpBlockBackend INSTANCE = new NoOpBlockBackend();

    private NoOpBlockBackend() {}

    /** {@inheritDoc} */
    @Override public CompletableFuture<Void> applyBlocks(World world, StructureScope scope, NamespacedKey target) { return CompletableFuture.completedFuture(null); }

    /** {@inheritDoc} */
    @Override public CompletableFuture<Void> restoreBlocks(World world, StructureScope scope) { return CompletableFuture.completedFuture(null); }
}
