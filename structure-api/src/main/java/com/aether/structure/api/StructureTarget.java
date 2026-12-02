package com.aether.structure.api;

import com.aether.structure.api.model.ChunkCoord;
import com.aether.structure.api.model.OperationReport;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Unified, composable target representing a World, a 3D Region, a single Chunk, or a batch of Chunks.
 */
public interface StructureTarget {
    World world();

    /** Starts a zero-disk, crash-proof temporary overlay on this target. */
    OverlayBuilder overlay();

    /** Starts a fluent permanent edit session on this target. */
    StructureEditBuilder edit();

    /** Exports this target's structure data into an immutable, serializable {@link StructureSnapshot}. */
    CompletableFuture<StructureSnapshot> snapshot();

    /** Restores a previously exported {@link StructureSnapshot} back onto this target (HOT & COLD safe). */
    CompletableFuture<OperationReport> restore(StructureSnapshot snapshot);

    /** Resets this target back to vanilla seed-native structures via ChunkGenerator#createStructures. */
    CompletableFuture<OperationReport> reset();

    /** Scans all existing structure keys inside this target (HOT memory + COLD streaming NBT). */
    CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> scan();
}
