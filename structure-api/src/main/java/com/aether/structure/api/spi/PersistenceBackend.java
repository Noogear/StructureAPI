package com.aether.structure.api.spi;

import com.aether.structure.api.StructureSnapshot;
import com.aether.structure.api.model.*;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.SpawnCategory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Structure data access layer: chunk classification, mutation, snapshot, scan and spawn queries.
 *
 * <p>The Moonrise implementation routes each chunk automatically — HOT chunks are mutated on their
 * owning region thread, COLD chunks are rewritten through asynchronous region-file IO without ever
 * loading them.</p>
 */
public interface PersistenceBackend {

    /**
     * Classifies one chunk as in-memory or on-disk.
     *
     * @param world target world
     * @param chunkX chunk X
     * @param chunkZ chunk Z
     * @return {@link ChunkState#HOT} when the chunk is held in memory, otherwise
     *         {@link ChunkState#COLD}
     */
    ChunkState resolveChunkState(World world, int chunkX, int chunkZ);

    /**
     * Lists every chunk that currently holds structure data in a world.
     *
     * <p>Combines loaded chunks with a header scan of the region files, so chunks that exist only
     * on disk are included without loading them.</p>
     *
     * @param world target world
     * @return the chunk coordinates, without duplicates
     */
    List<ChunkCoord> listWorldChunks(World world);

    /**
     * Replays one mutation across a scope.
     *
     * @param world    target world
     * @param scope    chunks and bounds to mutate
     * @param op       operation to apply
     * @param strategy routing strategy for HOT/COLD chunks
     * @return a future completing with per-batch metrics
     */
    CompletableFuture<OperationReport> execute(World world, StructureScope scope, MutationOp op, ExecutionStrategy strategy);

    /**
     * Replays one mutation across a scope, optionally generating chunks that do not yet exist on disk.
     *
     * @param world                 target world
     * @param scope                 chunks and bounds to mutate
     * @param op                    operation to apply
     * @param strategy              routing strategy for HOT/COLD chunks
     * @param generateMissingChunks whether to generate ungenerated chunks instead of skipping them
     * @return a future completing with per-batch metrics
     */
    default CompletableFuture<OperationReport> execute(World world, StructureScope scope, MutationOp op,
                                                       ExecutionStrategy strategy, boolean generateMissingChunks) {
        return execute(world, scope, op, strategy);
    }

    /**
     * Exports the structure data of a scope into an immutable snapshot.
     *
     * @param world target world
     * @param scope chunks to export
     * @return a future completing with the snapshot
     */
    CompletableFuture<StructureSnapshot> exportSnapshot(World world, StructureScope scope);

    /**
     * Imports a snapshot back onto the chunks it records.
     *
     * @param world    target world
     * @param snapshot snapshot produced by {@link #exportSnapshot(World, StructureScope)}
     * @return a future completing with per-batch metrics
     */
    CompletableFuture<OperationReport> importSnapshot(World world, StructureSnapshot snapshot);

    /**
     * Scans the structure keys present in every chunk of a scope.
     *
     * @param world target world
     * @param scope chunks to scan
     * @return a future completing with the non-empty keys per chunk
     */
    CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> scan(World world, StructureScope scope);

    /**
     * Queries the vanilla {@code NaturalSpawner} spawn table at one block position.
     *
     * @param world    target world
     * @param x        block X
     * @param y        block Y
     * @param z        block Z
     * @param category spawn category to query
     * @return a future completing with the entity type ids vanilla would consider spawning
     */
    CompletableFuture<List<String>> queryNaturalSpawns(World world, int x, int y, int z, SpawnCategory category);
}
