package com.aether.structure.api;

import com.aether.structure.api.model.ChunkCoord;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Immutable, self-contained, serializable snapshot of chunk structure NBT data.
 * Call {@link #toBytes()} to persist anywhere (DB, Redis, file, YAML/Base64) and {@link #fromBytes(byte[])} to reload.
 */
public final class StructureSnapshot {

    private static final int MAGIC = 0x5354534E; // "STSN"
    private static final int FORMAT_VERSION = 1;

    private final String worldName;
    private final Map<ChunkCoord, byte[]> chunkData;

    /**
     * Wraps a per-chunk payload map.
     *
     * <p>Null and empty payloads are dropped, and every array is defensively copied, so the
     * snapshot stays immutable regardless of later changes to the caller's map.</p>
     *
     * @param worldName world the payloads were captured from
     * @param chunkData structure NBT payload per chunk
     */
    public StructureSnapshot(String worldName, Map<ChunkCoord, byte[]> chunkData) {
        this.worldName = Objects.requireNonNull(worldName, "worldName");
        Map<ChunkCoord, byte[]> copy = new LinkedHashMap<>(chunkData.size());
        for (Map.Entry<ChunkCoord, byte[]> e : chunkData.entrySet()) {
            if (e.getValue() != null && e.getValue().length > 0) {
                copy.put(e.getKey(), e.getValue().clone());
            }
        }
        this.chunkData = Collections.unmodifiableMap(copy);
    }

    /**
     * World this snapshot was captured from.
     *
     * @return the source world name
     */
    public String worldName() { return worldName; }

    /**
     * Number of chunks carrying payload data.
     *
     * @return the chunk count
     */
    public int chunkCount() { return chunkData.size(); }

    /**
     * Whether this snapshot captured nothing.
     *
     * @return {@code true} when no chunk carries structure data
     */
    public boolean isEmpty() { return chunkData.isEmpty(); }

    /**
     * Chunks present in this snapshot.
     *
     * @return an immutable view of the captured chunk coordinates
     */
    public Set<ChunkCoord> chunks() { return chunkData.keySet(); }

    /**
     * Raw per-chunk payloads.
     *
     * @return an immutable map of chunk coordinate to compressed structure NBT
     */
    public Map<ChunkCoord, byte[]> entries() { return chunkData; }

    /**
     * Serializes this snapshot into a self-describing GZIP byte array.
     *
     * @return the serialized snapshot
     */
    public byte[] toBytes() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(baos))) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT_VERSION);
                out.writeUTF(worldName);
                out.writeInt(chunkData.size());
                for (Map.Entry<ChunkCoord, byte[]> e : chunkData.entrySet()) {
                    out.writeInt(e.getKey().x());
                    out.writeInt(e.getKey().z());
                    out.writeInt(e.getValue().length);
                    out.write(e.getValue());
                }
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to serialize StructureSnapshot", e);
        }
    }

    /**
     * Serializes this snapshot into a Base64 string, for storage in text formats such as YAML.
     *
     * @return the Base64-encoded snapshot
     */
    public String toBase64() {
        return Base64.getEncoder().encodeToString(toBytes());
    }

    /**
     * Rebuilds a snapshot from {@link #toBytes()} output.
     *
     * @param bytes serialized snapshot
     * @return the restored snapshot
     * @throws IllegalArgumentException if the header or format version is not recognised
     */
    public static StructureSnapshot fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes)))) {
            int magic = in.readInt();
            if (magic != MAGIC) throw new IllegalArgumentException("Invalid StructureSnapshot header");
            int ver = in.readInt();
            if (ver != FORMAT_VERSION) throw new IllegalArgumentException("Unsupported StructureSnapshot version: " + ver);
            String worldName = in.readUTF();
            int count = in.readInt();
            Map<ChunkCoord, byte[]> map = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                int cx = in.readInt();
                int cz = in.readInt();
                int len = in.readInt();
                map.put(new ChunkCoord(cx, cz), in.readNBytes(len));
            }
            return new StructureSnapshot(worldName, map);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to deserialize StructureSnapshot", e);
        }
    }

    /**
     * Rebuilds a snapshot from {@link #toBase64()} output.
     *
     * @param base64 Base64-encoded snapshot
     * @return the restored snapshot
     */
    public static StructureSnapshot fromBase64(String base64) {
        return fromBytes(Base64.getDecoder().decode(base64));
    }
}
