package com.aether.structure.api.model;

import java.util.*;

/**
 * Composable target scope: 3D box, single chunk, chunk radius, or explicit chunk set.
 *
 * <p>A scope always carries both the block bounding box used for structure placement and the exact
 * set of chunks that should be visited, so non-rectangular chunk selections never force the engine
 * to touch neighbouring chunks.</p>
 */
public final class StructureScope {
    private final StructureBox boundingBox;
    private final List<ChunkCoord> chunks;

    private StructureScope(StructureBox boundingBox, List<ChunkCoord> chunks) {
        this.boundingBox = Objects.requireNonNull(boundingBox);
        this.chunks = List.copyOf(chunks);
    }

    /**
     * Block bounding box of this scope, used as the synthetic structure's bounding box.
     *
     * @return the inclusive block bounds
     */
    public StructureBox boundingBox() { return boundingBox; }

    /**
     * Exact chunk set to visit.
     *
     * @return an immutable list of chunk coordinates, without duplicates
     */
    public List<ChunkCoord> chunks() { return chunks; }

    /**
     * Number of chunks to visit.
     *
     * @return the size of {@link #chunks()}
     */
    public int chunkCount() { return chunks.size(); }

    /**
     * Partitions this scope's chunks into non-overlapping {@code (2^gridShift) x (2^gridShift)}
     * spatially local batches (e.g. {@code 3} = 8x8, {@code 4} = 16x16, {@code 5} = 32x32).
     *
     * @param gridShift bit shift defining grid cell width ({@code 0..16})
     * @return immutable list of clustered chunk batches
     */
    public List<List<ChunkCoord>> splitByGrid(int gridShift) {
        return ChunkCoord.splitByGrid(chunks, gridShift);
    }

    /**
     * Partitions this scope's chunks into 32x32 {@code .mca} region-aligned batches.
     *
     * @return immutable list of region-clustered chunk batches
     */
    public List<List<ChunkCoord>> splitByRegion() {
        return ChunkCoord.splitByRegion(chunks);
    }

    /**
     * Splits this scope into spatially local sub-scopes aligned to a
     * {@code (2^gridShift) x (2^gridShift)} chunk grid, preserving this scope's Y bounds.
     *
     * @param gridShift bit shift defining grid cell width ({@code 0..16})
     * @return immutable list of sub-scopes
     */
    public List<StructureScope> splitScopesByGrid(int gridShift) {
        List<List<ChunkCoord>> batches = splitByGrid(gridShift);
        List<StructureScope> scopes = new ArrayList<>(batches.size());
        for (List<ChunkCoord> batch : batches) {
            scopes.add(chunks(batch, boundingBox.minY(), boundingBox.maxY()));
        }
        return List.copyOf(scopes);
    }

    /**
     * Scope covering a rectangular block region.
     *
     * @param minX minimum block X (inclusive)
     * @param minY minimum block Y (inclusive)
     * @param minZ minimum block Z (inclusive)
     * @param maxX maximum block X (inclusive)
     * @param maxY maximum block Y (inclusive)
     * @param maxZ maximum block Z (inclusive)
     * @return a scope over every chunk the box intersects
     * @throws IllegalArgumentException if the bounds are inverted on any axis
     */
    public static StructureScope box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        StructureBox b = new StructureBox(minX, minY, minZ, maxX, maxY, maxZ);
        return new StructureScope(b, b.intersectingChunks());
    }

    /**
     * Scope covering an existing bounding box.
     *
     * @param box block bounds to cover
     * @return a scope over every chunk the box intersects
     */
    public static StructureScope box(StructureBox box) {
        return new StructureScope(box, box.intersectingChunks());
    }

    /**
     * Scope covering a single chunk column.
     *
     * @param cx   chunk X
     * @param cz   chunk Z
     * @param minY lowest block Y (inclusive)
     * @param maxY highest block Y (inclusive)
     * @return a scope containing exactly one chunk
     */
    public static StructureScope chunk(int cx, int cz, int minY, int maxY) {
        return new StructureScope(StructureBox.ofChunk(cx, cz, minY, maxY), List.of(new ChunkCoord(cx, cz)));
    }

    /**
     * Scope covering a square block of chunks around a centre chunk.
     *
     * @param centerCx centre chunk X
     * @param centerCz centre chunk Z
     * @param radius   chunk radius; {@code 0} yields the centre chunk only
     * @param minY     lowest block Y (inclusive)
     * @param maxY     highest block Y (inclusive)
     * @return a scope over the {@code (2 * radius + 1)^2} chunks in the square
     * @throws IllegalArgumentException if {@code radius} is negative
     */
    public static StructureScope chunkRadius(int centerCx, int centerCz, int radius, int minY, int maxY) {
        if (radius < 0) throw new IllegalArgumentException("radius must be >= 0");
        return box((centerCx - radius) << 4, minY, (centerCz - radius) << 4,
                ((centerCx + radius) << 4) + 15, maxY, ((centerCz + radius) << 4) + 15);
    }

    /**
     * Scope covering an explicit set of chunks.
     *
     * <p>Duplicates are removed while preserving iteration order, so the bounding box may cover
     * chunks that are not themselves in the returned set.</p>
     *
     * @param coords chunk coordinates to visit; must not be empty
     * @param minY   lowest block Y (inclusive)
     * @param maxY   highest block Y (inclusive)
     * @return a scope over exactly the supplied chunks
     * @throws IllegalArgumentException if {@code coords} is null or empty
     */
    public static StructureScope chunks(Collection<ChunkCoord> coords, int minY, int maxY) {
        if (coords == null || coords.isEmpty()) throw new IllegalArgumentException("chunks must not be empty");
        Set<ChunkCoord> dedup = new LinkedHashSet<>(coords);
        int minCx = Integer.MAX_VALUE, maxCx = Integer.MIN_VALUE;
        int minCz = Integer.MAX_VALUE, maxCz = Integer.MIN_VALUE;
        for (ChunkCoord c : dedup) {
            minCx = Math.min(minCx, c.x()); maxCx = Math.max(maxCx, c.x());
            minCz = Math.min(minCz, c.z()); maxCz = Math.max(maxCz, c.z());
        }
        return new StructureScope(
                new StructureBox(minCx << 4, minY, minCz << 4, (maxCx << 4) + 15, maxY, (maxCz << 4) + 15),
                List.copyOf(dedup));
    }
}
