package com.aether.structure.api.model;

/**
 * How a permanent mutation should be dispatched across HOT (in-memory) and COLD (on-disk) chunks.
 *
 * <p>Every strategy degrades safely: chunks that fall outside the requested set are counted as
 * {@code skipped} in the returned {@link OperationReport} instead of failing the whole commit.</p>
 */
public enum ExecutionStrategy {
    /** Automatic O(1) routing: HOT chunks mutate in memory, COLD chunks mutate via async region IO. */
    HYBRID,
    /** Mutate only chunks currently in memory. */
    MEMORY_ONLY,
    /** Mutate only chunks evicted from memory via direct disk NBT. */
    DISK_ONLY
}
