package com.aether.structure.api.model;

/**
 * Immutable chunk coordinate pair with Minecraft 64-bit packing.
 *
 * @param x chunk X coordinate (block X {@code >> 4})
 * @param z chunk Z coordinate (block Z {@code >> 4})
 */
public record ChunkCoord(int x, int z) {

    /**
     * Returns this coordinate packed into a single 64-bit key.
     *
     * @return the packed key combining {@link #x()} and {@link #z()}
     */
    public long packed() { return pack(x, z); }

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
}
