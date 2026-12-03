package com.aether.structure.api.model;

import java.util.*;

/**
 * Immutable chunk coordinate pair with Minecraft 64-bit packing and spatial clustering helpers.
 *
 * @param x chunk X coordinate (block X {@code >> 4})
 * @param z chunk Z coordinate (block Z {@code >> 4})
 */
public record ChunkCoord(int x, int z) {

    /**
     * Comparator ordering chunks by {@code .mca} region ({@code x >> 5}, {@code z >> 5}) first,
     * then by chunk coordinates ({@code x}, {@code z}) for optimal disk and {@code ProtoChunk} locality.
     */
    public static final Comparator<ChunkCoord> REGION_ORDER = Comparator
            .comparingInt(ChunkCoord::regionX)
            .thenComparingInt(ChunkCoord::regionZ)
            .thenComparingInt(ChunkCoord::x)
            .thenComparingInt(ChunkCoord::z);

    /**
     * Returns this coordinate packed into a single 64-bit key.
     *
     * @return the packed key combining {@link #x()} and {@link #z()}
     */
    public long packed() { return pack(x, z); }

    /**
     * Returns the {@code .mca} region X coordinate ({@code x >> 5}).
     *
     * @return region X
     */
    public int regionX() { return x >> 5; }

    /**
     * Returns the {@code .mca} region Z coordinate ({@code z >> 5}).
     *
     * @return region Z
     */
    public int regionZ() { return z >> 5; }

    /**
     * Returns the packed 64-bit key of the owning {@code .mca} region.
     *
     * @return packed region key
     */
    public long regionKey() { return pack(regionX(), regionZ()); }

    /**
     * Packs a chunk coordinate pair into the vanilla 64-bit chunk key layout.
     *
     * @param cx chunk X coordinate
     * @param cz chunk Z coordinate
     * @return the packed key
     */
    public static long pack(int cx, int cz) { return ((long) cx & 0xFFFFFFFFL) | (((long) cz & 0xFFFFFFFFL) << 32); }

    /**
     * Extracts the chunk X coordinate from a packed key.
     *
     * @param packed key produced by {@link #pack(int, int)}
     * @return the chunk X coordinate
     */
    public static int unpackX(long packed) { return (int) (packed & 0xFFFFFFFFL); }

    /**
     * Extracts the chunk Z coordinate from a packed key.
     *
     * @param packed key produced by {@link #pack(int, int)}
     * @return the chunk Z coordinate
     */
    public static int unpackZ(long packed) { return (int) (packed >>> 32); }

    /**
     * Returns a deduplicated copy of {@code coords} sorted by {@link #REGION_ORDER}.
     *
     * @param coords chunk coordinates to sort
     * @return immutable list ordered by {@code .mca} region locality
     */
    public static List<ChunkCoord> sortByRegion(Collection<ChunkCoord> coords) {
        if (coords == null || coords.isEmpty()) return List.of();
        List<ChunkCoord> list = new ArrayList<>(new LinkedHashSet<>(coords));
        list.sort(REGION_ORDER);
        return List.copyOf(list);
    }

    /**
     * Partitions {@code coords} into non-overlapping spatially local batches aligned to a
     * {@code (2^gridShift) x (2^gridShift)} chunk grid.
     *
     * <p>Common values: {@code 3} (8x8 = 64 chunks), {@code 4} (16x16 = 256 chunks),
     * {@code 5} (32x32 = 1024 chunks, matching a single {@code .mca} region file). Duplicates are
     * removed and each batch is sorted internally by {@link #REGION_ORDER}.</p>
     *
     * @param coords    chunk coordinates to partition
     * @param gridShift bit shift defining grid cell width ({@code 0..16})
     * @return immutable list of non-empty spatially clustered batches
     * @throws IllegalArgumentException if {@code gridShift} is outside {@code 0..16}
     */
    public static List<List<ChunkCoord>> splitByGrid(Collection<ChunkCoord> coords, int gridShift) {
        if (gridShift < 0 || gridShift > 16) {
            throw new IllegalArgumentException("gridShift must be in [0, 16], got: " + gridShift);
        }
        if (coords == null || coords.isEmpty()) return List.of();
        List<ChunkCoord> sorted = sortByRegion(coords);
        Map<Long, List<ChunkCoord>> buckets = new LinkedHashMap<>();
        for (ChunkCoord cc : sorted) {
            long cellKey = pack(cc.x() >> gridShift, cc.z() >> gridShift);
            buckets.computeIfAbsent(cellKey, k -> new ArrayList<>()).add(cc);
        }
        List<List<ChunkCoord>> out = new ArrayList<>(buckets.size());
        for (List<ChunkCoord> bucket : buckets.values()) {
            out.add(List.copyOf(bucket));
        }
        return List.copyOf(out);
    }

    /**
     * Partitions {@code coords} into 32x32 {@code .mca} region-aligned batches.
     *
     * @param coords chunk coordinates to partition
     * @return immutable list of region-clustered batches
     */
    public static List<List<ChunkCoord>> splitByRegion(Collection<ChunkCoord> coords) {
        return splitByGrid(coords, 5);
    }
}
