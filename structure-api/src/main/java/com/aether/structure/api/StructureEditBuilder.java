package com.aether.structure.api;

import com.aether.structure.api.model.ExecutionStrategy;
import com.aether.structure.api.spi.BlockMutationBackend;
import org.bukkit.NamespacedKey;

import java.util.concurrent.CompletableFuture;

/**
 * Fluent builder for permanent hybrid HOT/COLD mutations on a {@link StructureTarget}.
 *
 * <p>Operations are queued in call order and replayed in that order by {@link #apply()}; each step
 * merges its metrics into the final {@link com.aether.structure.api.model.OperationReport}.</p>
 */
public interface StructureEditBuilder {

    /**
     * Selects how HOT and COLD chunks are handled.
     *
     * @param strategy routing strategy to use
     * @return this builder
     */
    StructureEditBuilder strategy(ExecutionStrategy strategy);

    /**
     * Mutates both loaded and unloaded chunks.
     *
     * @return this builder
     */
    default StructureEditBuilder hybrid() { return strategy(ExecutionStrategy.HYBRID); }

    /**
     * Mutates only chunks that are currently loaded.
     *
     * @return this builder
     */
    default StructureEditBuilder memoryOnly() { return strategy(ExecutionStrategy.MEMORY_ONLY); }

    /**
     * Mutates only chunks that are currently unloaded.
     *
     * @return this builder
     */
    default StructureEditBuilder diskOnly() { return strategy(ExecutionStrategy.DISK_ONLY); }

    /**
     * Overrides the block backend for this edit only.
     *
     * @param blockBackend backend that places or clears the actual blocks
     * @return this builder
     */
    StructureEditBuilder withBlocks(BlockMutationBackend blockBackend);

    /**
     * Queues an injection of a structure across the target scope.
     *
     * @param structureKey structure to add
     * @return this builder
     */
    StructureEditBuilder inject(NamespacedKey structureKey);

    /**
     * Queues a swap of one structure for another across the target scope.
     *
     * @param fromKey structure to remove
     * @param toKey   structure to add
     * @return this builder
     */
    StructureEditBuilder replace(NamespacedKey fromKey, NamespacedKey toKey);

    /**
     * Queues a removal across the target scope.
     *
     * @param structureKeyOrNull structure to remove, or {@code null} to clear all structures
     * @return this builder
     */
    StructureEditBuilder remove(NamespacedKey structureKeyOrNull);

    /**
     * Queues a removal of every structure in the target scope.
     *
     * @return this builder
     */
    default StructureEditBuilder clear() { return remove(null); }

    /** Executes all queued mutations and returns a serializable {@link StructureHandle}. */
    CompletableFuture<StructureHandle> apply();
}
