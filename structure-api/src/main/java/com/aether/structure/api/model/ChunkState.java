package com.aether.structure.api.model;

/**
 * Whether a chunk is currently resident in memory.
 *
 * <p>Resolved through Moonrise's {@code ChunkHolderManager}: a present chunk holder means the
 * chunk is loaded (or loading) and can be mutated in memory, otherwise it only exists on disk
 * and must be reached through asynchronous region-file IO.</p>
 */
public enum ChunkState {
    /** The chunk is held in memory; mutations can touch {@code ChunkAccess} directly. */
    HOT,
    /** The chunk is not in memory; mutations must go through async disk NBT IO. */
    COLD
}
