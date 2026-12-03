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
 *
 * <p>Instances are obtained from the {@code StructureAPI.of(...)} factories and carry the scope every
 * subsequent operation applies to. Targets are immutable and safe to reuse.</p>
 */
public interface StructureTarget {

    /**
     * World this target belongs to.
     *
     * @return the target world, never {@code null}
     */
    World world();

    /**
     * Starts a zero-disk, crash-proof temporary overlay on this target.
     *
     * @return a builder that registers overlay rules without touching the save file
     */
    OverlayBuilder overlay();

    /**
     * Starts a fluent permanent edit session on this target.
     *
     * @return a builder that queues mutations and commits them on {@code apply()}
     */
    StructureEditBuilder edit();

    /**
     * Exports this target's structure data into an immutable, serializable {@link StructureSnapshot}.
     *
     * @return a future completing with the snapshot of the target's chunks
     */
    CompletableFuture<StructureSnapshot> snapshot();

    /**
     * Restores a previously exported {@link StructureSnapshot} back onto this target.
     *
     * <p>Safe for both HOT (in-memory) and COLD (on-disk) chunks.</p>
     *
     * @param snapshot snapshot to apply
     * @return a future completing with per-batch metrics
     */
    CompletableFuture<OperationReport> restore(StructureSnapshot snapshot);

    /**
     * Resets this target back to vanilla seed-native structures via {@code ChunkGenerator#createStructures}.
     *
     * @return a future completing with per-batch metrics
     */
    CompletableFuture<OperationReport> reset();

    /**
     * Scans all existing structure keys inside this target.
     *
     * <p>HOT chunks are read from memory, COLD chunks use streaming NBT access. Chunks without any
     * structure are omitted from the returned map.</p>
     *
     * @return a future completing with the structure keys found per chunk
     */
    CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> scan();
}
