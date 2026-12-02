package com.aether.structure.api.spi;

import org.bukkit.NamespacedKey;

/**
 * A single reversible structure mutation queued by {@link com.aether.structure.api.StructureEditBuilder}.
 *
 * <p>The same operation is replayed against HOT chunks (in-memory {@code ChunkAccess}) and COLD
 * chunks (disk NBT), so every implementation must be expressible in both worlds.</p>
 */
public sealed interface MutationOp permits MutationOp.Inject, MutationOp.Replace, MutationOp.Remove, MutationOp.ResetVanilla {

    /**
     * Adds a structure to every chunk in the scope, synthesising a start in the origin chunk.
     *
     * @param structureKey structure to add
     */
    record Inject(NamespacedKey structureKey) implements MutationOp {}

    /**
     * Removes {@code fromKey} and adds {@code toKey} across the whole scope.
     *
     * @param fromKey structure to remove, or {@code null} to clear every structure first
     * @param toKey   structure to add
     */
    record Replace(NamespacedKey fromKey, NamespacedKey toKey) implements MutationOp {}

    /**
     * Removes one structure, or every structure when the key is {@code null}.
     *
     * @param structureKeyOrNull structure to remove, or {@code null} to clear all
     */
    record Remove(NamespacedKey structureKeyOrNull) implements MutationOp {}

    /** Clears all structure data and re-runs vanilla {@code ChunkGenerator#createStructures}. */
    record ResetVanilla() implements MutationOp {}
}
