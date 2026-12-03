package com.aether.structure.api;

import com.aether.structure.api.model.ChunkCoord;
import com.aether.structure.api.model.StructureBox;
import com.aether.structure.api.spi.BlockMutationBackend;
import com.aether.structure.api.spi.OverlayBackend;
import com.aether.structure.api.spi.PersistenceBackend;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.SpawnCategory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Modern, fluent, stateless StructureAPI 1.0.0 entrypoint.
 *
 * <p>Every operation starts by choosing a scope through one of the {@code of(...)} factories, which
 * yields a {@link StructureTarget}. A target can then be mutated temporarily ({@link
 * StructureTarget#overlay()}), permanently ({@link StructureTarget#edit()}), snapshotted
 * ({@link StructureTarget#snapshot()}), restored, scanned or reset.</p>
 *
 * <p>Target factories:</p>
 * <ul>
 *   <li>{@link #of(World)}</li>
 *   <li>{@link #of(World, StructureBox)} / {@link #of(Location, Location)}</li>
 *   <li>{@link #of(Chunk)} / {@link #of(Chunk...)} / {@link #of(Collection)}</li>
 *   <li>{@link #of(World, int, int)} / {@link #of(World, Collection)}</li>
 * </ul>
 */
public interface StructureAPI {

    /**
     * Process-wide registry holding the single active {@link StructureAPI} implementation.
     *
     * <p>Populated either by the {@code structure-plugin} wrapper, or by an embedding plugin calling
     * {@code MoonriseStructureEngine#acquireOrCreate(Plugin)} (which also shares one ASM proxy) or
     * {@link #register(StructureAPI)} directly. Use {@link #registerIfAbsent(StructureAPI)} when
     * several plugins may race to install an instance.</p>
     */
    final class Provider {

        private static final AtomicReference<StructureAPI> INSTANCE = new AtomicReference<>();

        private Provider() {}

        /**
         * Installs the implementation returned by every static factory on this interface.
         *
         * @param api implementation to expose; must not be {@code null}
         */
        public static void register(StructureAPI api) { INSTANCE.set(Objects.requireNonNull(api)); }

        /**
         * Whether an implementation is currently registered.
         *
         * @return {@code true} if {@link #get()} will succeed
         */
        public static boolean isRegistered() { return INSTANCE.get() != null; }

        /**
         * Atomically registers {@code api} only if no implementation is registered yet.
         *
         * @param api implementation to install if absent
         * @return {@code true} if installed, {@code false} if one was already registered
         */
        public static boolean registerIfAbsent(StructureAPI api) {
            return INSTANCE.compareAndSet(null, Objects.requireNonNull(api));
        }

        /** Removes the current implementation, after which {@link #get()} throws. */
        public static void unregister() { INSTANCE.set(null); }

        /**
         * Returns the registered implementation.
         *
         * @return the currently registered API
         * @throws IllegalStateException if nothing has been registered yet
         */
        public static StructureAPI get() {
            StructureAPI api = INSTANCE.get();
            if (api == null) throw new IllegalStateException("StructureAPI is not registered.");
            return api;
        }
    }

    // --- Target Factories ---

    /**
     * Targets every chunk of a world that currently holds structure data.
     *
     * @param world target world
     * @return a world-wide target
     */
    static StructureTarget of(World world) { return Provider.get().targetWorld(world); }

    /**
     * Targets every chunk intersected by a box.
     *
     * @param world target world
     * @param box   block bounds to cover
     * @return a region target
     */
    static StructureTarget of(World world, StructureBox box) { return Provider.get().targetRegion(world, box); }

    /**
     * Targets every chunk between two corners, ordering them automatically.
     *
     * @param pos1 first corner
     * @param pos2 second corner, in the same world as {@code pos1}
     * @return a region target spanning both corners
     * @throws IllegalArgumentException if the locations are in different worlds, or either has no world
     */
    static StructureTarget of(Location pos1, Location pos2) {
        Objects.requireNonNull(pos1); Objects.requireNonNull(pos2);
        if (!Objects.equals(pos1.getWorld(), pos2.getWorld()) || pos1.getWorld() == null) {
            throw new IllegalArgumentException("Locations must belong to the same non-null world");
        }
        StructureBox box = new StructureBox(
                Math.min(pos1.getBlockX(), pos2.getBlockX()),
                Math.min(pos1.getBlockY(), pos2.getBlockY()),
                Math.min(pos1.getBlockZ(), pos2.getBlockZ()),
                Math.max(pos1.getBlockX(), pos2.getBlockX()),
                Math.max(pos1.getBlockY(), pos2.getBlockY()),
                Math.max(pos1.getBlockZ(), pos2.getBlockZ()));
        return Provider.get().targetRegion(pos1.getWorld(), box);
    }

    /**
     * Targets a single chunk.
     *
     * @param chunk chunk to target
     * @return a single-chunk target
     */
    static StructureTarget of(Chunk chunk) { return Provider.get().targetChunks(chunk.getWorld(), List.of(new ChunkCoord(chunk.getX(), chunk.getZ()))); }

    /**
     * Targets several chunks at once.
     *
     * @param chunks chunks to target
     * @return a chunk-set target
     * @throws IllegalArgumentException if no chunk is supplied, or they span multiple worlds
     */
    static StructureTarget of(Chunk... chunks) { return of(Arrays.asList(chunks)); }

    /**
     * Targets an arbitrary collection of chunks.
     *
     * @param chunks chunks to target; must be non-empty
     * @return a chunk-set target
     * @throws IllegalArgumentException if {@code chunks} is null or empty, or the chunks span
     *                                  multiple worlds
     */
    static StructureTarget of(Collection<Chunk> chunks) {
        if (chunks == null || chunks.isEmpty()) throw new IllegalArgumentException("chunks must not be empty");
        World world = null;
        List<ChunkCoord> coords = new ArrayList<>(chunks.size());
        for (Chunk c : chunks) {
            Objects.requireNonNull(c, "chunk element");
            if (world == null) world = c.getWorld();
            else if (!world.equals(c.getWorld())) throw new IllegalArgumentException("All chunks must belong to the same world");
            coords.add(new ChunkCoord(c.getX(), c.getZ()));
        }
        return Provider.get().targetChunks(world, coords);
    }

    /**
     * Targets a single chunk by chunk coordinate, whether or not it is loaded.
     *
     * @param world  target world
     * @param chunkX chunk X
     * @param chunkZ chunk Z
     * @return a single-chunk target
     */
    static StructureTarget of(World world, int chunkX, int chunkZ) { return Provider.get().targetChunks(world, List.of(new ChunkCoord(chunkX, chunkZ))); }

    /**
     * Targets an arbitrary set of chunk coordinates, loaded or not.
     *
     * @param world  target world
     * @param coords chunk coordinates to target
     * @return a chunk-set target
     * @throws IllegalArgumentException if {@code coords} is null or empty
     */
    static StructureTarget of(World world, Collection<ChunkCoord> coords) { return Provider.get().targetChunks(world, coords); }

    // --- Handle Deserialization ---

    /**
     * Reconstructs a handle previously produced by {@link StructureHandle#toBytes()}.
     *
     * @param bytes serialized handle
     * @return the restored handle, whose world need not be loaded yet
     * @throws IllegalArgumentException if the header or format version is not recognised
     */
    static StructureHandle handleFromBytes(byte[] bytes) { return Provider.get().deserializeHandle(bytes); }

    /**
     * Reconstructs a handle previously produced by {@link StructureHandle#toBase64()}.
     *
     * @param base64 Base64-encoded handle
     * @return the restored handle
     */
    static StructureHandle handleFromBase64(String base64) { return Provider.get().deserializeHandle(Base64.getDecoder().decode(base64)); }

    // --- Natural Spawns Query ---

    /**
     * Queries what vanilla would spawn at a location.
     *
     * @param loc      position to inspect
     * @param category spawn category to query
     * @return a future completing with the entity type ids vanilla considers
     */
    static CompletableFuture<List<String>> spawnsAt(Location loc, SpawnCategory category) {
        return Provider.get().persistence().queryNaturalSpawns(loc.getWorld(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), category);
    }

    /**
     * Queries what vanilla would spawn at a block position.
     *
     * @param world    target world
     * @param x        block X
     * @param y        block Y
     * @param z        block Z
     * @param category spawn category to query
     * @return a future completing with the entity type ids vanilla considers
     */
    static CompletableFuture<List<String>> spawnsAt(World world, int x, int y, int z, SpawnCategory category) {
        return Provider.get().persistence().queryNaturalSpawns(world, x, y, z, category);
    }

    // --- Instance Methods ---

    /**
     * Creates a world-wide target.
     *
     * @param world target world
     * @return a target covering every chunk of that world holding structure data
     */
    StructureTarget targetWorld(World world);

    /**
     * Creates a region target.
     *
     * @param world target world
     * @param box   block bounds to cover
     * @return a target covering every chunk the box intersects
     */
    StructureTarget targetRegion(World world, StructureBox box);

    /**
     * Creates a chunk-set target.
     *
     * @param world  target world
     * @param coords chunk coordinates to cover; must be non-empty
     * @return a target covering exactly those chunks
     */
    StructureTarget targetChunks(World world, Collection<ChunkCoord> coords);

    /**
     * Deserializes a handle produced by {@link StructureHandle#toBytes()}.
     *
     * @param bytes serialized handle
     * @return the restored handle
     */
    StructureHandle deserializeHandle(byte[] bytes);

    /**
     * Overlay backend used by {@link StructureTarget#overlay()}.
     *
     * @return the backend handling temporary, zero-disk rules
     */
    OverlayBackend overlays();

    /**
     * Persistence backend used by permanent edits, snapshots, scans and spawn queries.
     *
     * @return the backend handling structure data access
     */
    PersistenceBackend persistence();

    /**
     * Block backend used when a structure edit also needs the actual blocks placed or cleared.
     *
     * @return the active block backend, never {@code null}
     */
    BlockMutationBackend blocks();
}
