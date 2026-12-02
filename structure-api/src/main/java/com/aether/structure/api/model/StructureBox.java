package com.aether.structure.api.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Inclusive 3D block-coordinate bounding box.
 *
 * <p>All bounds are inclusive block coordinates, so a box covering exactly one block has
 * {@code minX == maxX}. Chunk statistics are derived by shifting block coordinates right by 4.</p>
 *
 * @param minX minimum block X (inclusive)
 * @param minY minimum block Y (inclusive)
 * @param minZ minimum block Z (inclusive)
 * @param maxX maximum block X (inclusive)
 * @param maxY maximum block Y (inclusive)
 * @param maxZ maximum block Z (inclusive)
 */
public record StructureBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {

    /**
     * Validates that every minimum bound is less than or equal to its maximum bound.
     *
     * @throws IllegalArgumentException if the bounds are inverted on any axis
     */
    public StructureBox {
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            throw new IllegalArgumentException("Invalid StructureBox bounds");
        }
    }

    /**
     * Chunk X containing {@link #minX()}.
     *
     * @return the minimum chunk X covered by this box
     */
    public int minChunkX() { return minX >> 4; }

    /**
     * Chunk X containing {@link #maxX()}.
     *
     * @return the maximum chunk X covered by this box
     */
    public int maxChunkX() { return maxX >> 4; }

    /**
     * Chunk Z containing {@link #minZ()}.
     *
     * @return the minimum chunk Z covered by this box
     */
    public int minChunkZ() { return minZ >> 4; }

    /**
     * Chunk Z containing {@link #maxZ()}.
     *
     * @return the maximum chunk Z covered by this box
     */
    public int maxChunkZ() { return maxZ >> 4; }

    /**
     * Number of chunks this box intersects in the horizontal plane, ignoring the Y span.
     *
     * @return the 2D chunk count
     */
    public int chunkCount() { return (maxChunkX() - minChunkX() + 1) * (maxChunkZ() - minChunkZ() + 1); }

    /**
     * Tests whether a block coordinate lies inside this box.
     *
     * @param x block X
     * @param y block Y
     * @param z block Z
     * @return {@code true} when the coordinate is within all six bounds
     */
    public boolean contains(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    /**
     * Enumerates every chunk intersected by this box, row-major over X then Z.
     *
     * @return a mutable list of the intersecting chunk coordinates
     */
    public List<ChunkCoord> intersectingChunks() {
        List<ChunkCoord> list = new ArrayList<>(chunkCount());
        for (int cx = minChunkX(); cx <= maxChunkX(); cx++) {
            for (int cz = minChunkZ(); cz <= maxChunkZ(); cz++) {
                list.add(new ChunkCoord(cx, cz));
            }
        }
        return list;
    }

    /**
     * Builds a box covering one full chunk column between two heights.
     *
     * @param cx   chunk X
     * @param cz   chunk Z
     * @param minY lowest block Y (inclusive)
     * @param maxY highest block Y (inclusive)
     * @return a box spanning the entire horizontal extent of that chunk
     */
    public static StructureBox ofChunk(int cx, int cz, int minY, int maxY) {
        return new StructureBox(cx << 4, minY, cz << 4, (cx << 4) + 15, maxY, (cz << 4) + 15);
    }
}
