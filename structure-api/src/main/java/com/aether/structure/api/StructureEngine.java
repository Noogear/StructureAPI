package com.aether.structure.api;

import com.aether.structure.api.model.*;
import com.aether.structure.api.spi.*;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.io.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Backend-agnostic {@link StructureAPI} implementation assembled from three SPI components.
 *
 * <p>This class owns no platform code: it validates inputs, resolves {@link StructureScope} values,
 * sequences queued mutations, and (de)serializes {@link StructureHandle}s. Everything that actually
 * touches a server — overlays, chunk data, blocks — is delegated to the injected backends, which is
 * what lets the same engine drive Paper, Folia or a test double.</p>
 *
 * <p>Instances are created through {@link #builder()}; the {@code structure-moonrise} module supplies
 * ready-made factories such as {@code MoonriseStructureEngine#createDefault(Plugin)}.</p>
 */
public final class StructureEngine implements StructureAPI {

    private static final int HANDLE_MAGIC = 0x53544844; // "STHD"
    private static final int HANDLE_VERSION = 1;
    private static final byte KIND_WORLD = 1, KIND_REGION = 2, KIND_CHUNKS = 3;

    private final OverlayBackend overlays;
    private final PersistenceBackend persistence;
    private final BlockMutationBackend blocks;

    private StructureEngine(Builder b) {
        this.overlays = Objects.requireNonNull(b.overlays, "overlays required");
        this.persistence = Objects.requireNonNull(b.persistence, "persistence required");
        this.blocks = b.blocks != null ? b.blocks : NoOpBlockBackend.INSTANCE;
    }

    /**
     * Starts assembling an engine.
     *
     * @return a fresh builder; overlays and persistence must be supplied before {@link Builder#build()}
     */
    public static Builder builder() { return new Builder(); }

    /** {@inheritDoc} */
    @Override public StructureTarget targetWorld(World world) {
        Objects.requireNonNull(world);
        return new TargetImpl(world, KIND_WORLD, null, null);
    }

    /** {@inheritDoc} */
    @Override public StructureTarget targetRegion(World world, StructureBox box) {
        Objects.requireNonNull(world); Objects.requireNonNull(box);
        return new TargetImpl(world, KIND_REGION, box, null);
    }

    /** {@inheritDoc} */
    @Override public StructureTarget targetChunks(World world, Collection<ChunkCoord> coords) {
        Objects.requireNonNull(world);
        if (coords == null || coords.isEmpty()) throw new IllegalArgumentException("coords must not be empty");
        List<ChunkCoord> list = List.copyOf(new LinkedHashSet<>(coords));
        StructureBox bounds = StructureScope.chunks(list, world.getMinHeight(), world.getMaxHeight() - 1).boundingBox();
        return new TargetImpl(world, KIND_CHUNKS, bounds, list);
    }

    /** {@inheritDoc} */
    @Override public StructureHandle deserializeHandle(byte[] bytes) {
        Objects.requireNonNull(bytes);
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes)))) {
            if (in.readInt() != HANDLE_MAGIC) throw new IllegalArgumentException("Invalid StructureHandle header");
            if (in.readInt() != HANDLE_VERSION) throw new IllegalArgumentException("Unsupported StructureHandle version");
            String worldName = in.readUTF();
            byte kind = in.readByte();
            ExecutionStrategy strategy = ExecutionStrategy.values()[in.readByte()];
            StructureBox box = null;
            List<ChunkCoord> coords = null;
            if (kind == KIND_REGION) {
                box = new StructureBox(in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt());
            } else if (kind == KIND_CHUNKS) {
                int n = in.readInt();
                List<ChunkCoord> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) list.add(new ChunkCoord(in.readInt(), in.readInt()));
                coords = List.copyOf(list);
                box = new StructureBox(in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt());
            }
            return new HandleImpl(worldName, kind, box, coords, strategy, OperationReport.empty(), blocks);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to deserialize StructureHandle", e);
        }
    }

    /** {@inheritDoc} */
    @Override public OverlayBackend overlays() { return overlays; }
    /** {@inheritDoc} */
    @Override public PersistenceBackend persistence() { return persistence; }
    /** {@inheritDoc} */
    @Override public BlockMutationBackend blocks() { return blocks; }

    private StructureScope resolveScope(World world, byte kind, StructureBox box, List<ChunkCoord> coords) {
        return switch (kind) {
            case KIND_WORLD -> {
                List<ChunkCoord> all = persistence.listWorldChunks(world);
                yield all.isEmpty() ? null : StructureScope.chunks(all, world.getMinHeight(), world.getMaxHeight() - 1);
            }
            case KIND_REGION -> StructureScope.box(box);
            case KIND_CHUNKS -> StructureScope.chunks(coords, world.getMinHeight(), world.getMaxHeight() - 1);
            default -> throw new IllegalStateException("Unknown target kind: " + kind);
        };
    }

    private final class TargetImpl implements StructureTarget {
        private final World world;
        private final byte kind;
        private final StructureBox boxOrNull;
        private final List<ChunkCoord> coordsOrNull;

        TargetImpl(World world, byte kind, StructureBox boxOrNull, List<ChunkCoord> coordsOrNull) {
            this.world = world; this.kind = kind; this.boxOrNull = boxOrNull; this.coordsOrNull = coordsOrNull;
        }

        @Override public World world() { return world; }

        @Override public OverlayBuilder overlay() {
            StructureBox overlayBox = (kind == KIND_WORLD) ? null : boxOrNull;
            return new OverlayBuilder() {
                private boolean bukkitVisible = false;
                private String ownerName = null;
                private String ruleKey = null;
                @Override public OverlayBuilder visibleToBukkitApi(boolean visible) { this.bukkitVisible = visible; return this; }
                @Override public OverlayBuilder owner(String owner) { this.ownerName = (owner != null && !owner.isBlank()) ? owner : null; return this; }
                @Override public OverlayBuilder key(String key) { this.ruleKey = (key != null && !key.isBlank()) ? key : null; return this; }
                @Override public OverlayHandle inject(NamespacedKey k) { return overlays.inject(world, k, overlayBox, bukkitVisible, ownerName, ruleKey); }
                @Override public OverlayHandle hide(NamespacedKey k) { return overlays.hide(world, k, overlayBox, bukkitVisible, ownerName, ruleKey); }
                @Override public OverlayHandle replace(NamespacedKey f, NamespacedKey t) { return overlays.replace(world, f, t, overlayBox, bukkitVisible, ownerName, ruleKey); }
                @Override public void clearAll() {
                    if (ownerName != null) overlays.clearOwnerWorld(world, ownerName);
                    else overlays.clearWorld(world);
                }
                @Override public int clearScope() {
                    if (ownerName != null) return overlays.clearOwnerBox(world, overlayBox, ownerName);
                    return overlays.clearBox(world, overlayBox);
                }
                @Override public boolean restoreVanilla() { return overlays.uninstall(world); }
            };
        }

        @Override public StructureEditBuilder edit() {
            return new EditBuilderImpl(world, kind, boxOrNull, coordsOrNull);
        }

        @Override public CompletableFuture<StructureSnapshot> snapshot() {
            StructureScope scope = resolveScope(world, kind, boxOrNull, coordsOrNull);
            if (scope == null) return CompletableFuture.completedFuture(new StructureSnapshot(world.getName(), Map.of()));
            return persistence.exportSnapshot(world, scope);
        }

        @Override public CompletableFuture<OperationReport> restore(StructureSnapshot snapshot) {
            return persistence.importSnapshot(world, snapshot);
        }

        @Override public CompletableFuture<OperationReport> reset() {
            StructureScope scope = resolveScope(world, kind, boxOrNull, coordsOrNull);
            if (scope == null) return CompletableFuture.completedFuture(OperationReport.empty());
            return persistence.execute(world, scope, new MutationOp.ResetVanilla(), ExecutionStrategy.HYBRID)
                    .thenCompose(rep -> blocks.restoreBlocks(world, scope).thenApply(v -> rep));
        }

        @Override public CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> scan() {
            StructureScope scope = resolveScope(world, kind, boxOrNull, coordsOrNull);
            if (scope == null) return CompletableFuture.completedFuture(Map.of());
            return persistence.scan(world, scope);
        }
    }

    private final class EditBuilderImpl implements StructureEditBuilder {
        private final World world; private final byte kind;
        private final StructureBox boxOrNull; private final List<ChunkCoord> coordsOrNull;
        private final List<MutationOp> ops = new ArrayList<>();
        private ExecutionStrategy strategy = ExecutionStrategy.HYBRID;
        private boolean generateMissingChunks = false;
        private BlockMutationBackend blockOverride;

        EditBuilderImpl(World world, byte kind, StructureBox boxOrNull, List<ChunkCoord> coordsOrNull) {
            this.world = world; this.kind = kind; this.boxOrNull = boxOrNull; this.coordsOrNull = coordsOrNull;
        }
        @Override public StructureEditBuilder strategy(ExecutionStrategy s) { this.strategy = Objects.requireNonNull(s); return this; }
        @Override public StructureEditBuilder generateMissingChunks(boolean generate) { this.generateMissingChunks = generate; return this; }
        @Override public StructureEditBuilder withBlocks(BlockMutationBackend b) { this.blockOverride = b; return this; }
        @Override public StructureEditBuilder inject(NamespacedKey k) { ops.add(new MutationOp.Inject(Objects.requireNonNull(k))); return this; }
        @Override public StructureEditBuilder replace(NamespacedKey f, NamespacedKey t) { ops.add(new MutationOp.Replace(f, Objects.requireNonNull(t))); return this; }
        @Override public StructureEditBuilder remove(NamespacedKey k) { ops.add(new MutationOp.Remove(k)); return this; }

        @Override public CompletableFuture<StructureHandle> apply() {
            StructureScope scope = resolveScope(world, kind, boxOrNull, coordsOrNull);
            BlockMutationBackend effBlocks = blockOverride != null ? blockOverride : blocks;
            if (scope == null || ops.isEmpty()) {
                return CompletableFuture.completedFuture(new HandleImpl(world.getName(), kind, boxOrNull, coordsOrNull, strategy, OperationReport.empty(), effBlocks));
            }
            CompletableFuture<OperationReport> chain = CompletableFuture.completedFuture(OperationReport.empty());
            for (MutationOp op : ops) {
                chain = chain.thenCompose(acc ->
                    persistence.execute(world, scope, op, strategy, generateMissingChunks).thenCompose(rep -> {
                        CompletableFuture<Void> blk = switch (op) {
                            case MutationOp.Inject inj -> effBlocks.applyBlocks(world, scope, inj.structureKey());
                            case MutationOp.Replace r -> effBlocks.applyBlocks(world, scope, r.toKey());
                            case MutationOp.Remove rm -> effBlocks.applyBlocks(world, scope, null);
                            case MutationOp.ResetVanilla rv -> effBlocks.restoreBlocks(world, scope);
                        };
                        return blk.thenApply(v -> acc.merge(rep));
                    })
                );
            }
            return chain.thenApply(rep -> new HandleImpl(world.getName(), kind, boxOrNull, coordsOrNull, strategy, rep, effBlocks));
        }
    }

    private final class HandleImpl implements StructureHandle {
        private final String worldName;
        private final byte kind;
        private final StructureBox boxOrNull;
        private final List<ChunkCoord> coordsOrNull;
        private final ExecutionStrategy strategy;
        private final OperationReport report;
        private final BlockMutationBackend effBlocks;

        HandleImpl(String worldName, byte kind, StructureBox boxOrNull, List<ChunkCoord> coordsOrNull,
                   ExecutionStrategy strategy, OperationReport report, BlockMutationBackend effBlocks) {
            this.worldName = worldName; this.kind = kind; this.boxOrNull = boxOrNull;
            this.coordsOrNull = coordsOrNull; this.strategy = strategy; this.report = report; this.effBlocks = effBlocks;
        }

        @Override public String worldName() { return worldName; }
        @Override public World world() { return Bukkit.getWorld(worldName); }
        @Override public OperationReport report() { return report; }

        @Override public StructureTarget target() {
            World w = world();
            if (w == null) throw new IllegalStateException("World is not loaded: " + worldName);
            return new TargetImpl(w, kind, boxOrNull, coordsOrNull);
        }

        @Override public CompletableFuture<OperationReport> reset() {
            World w = world();
            if (w == null) return CompletableFuture.failedFuture(new IllegalStateException("World not loaded: " + worldName));
            StructureScope scope = resolveScope(w, kind, boxOrNull, coordsOrNull);
            if (scope == null) return CompletableFuture.completedFuture(OperationReport.empty());
            return persistence.execute(w, scope, new MutationOp.ResetVanilla(), strategy)
                    .thenCompose(rep -> effBlocks.restoreBlocks(w, scope).thenApply(v -> rep));
        }

        @Override public byte[] toBytes() {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(baos))) {
                    out.writeInt(HANDLE_MAGIC);
                    out.writeInt(HANDLE_VERSION);
                    out.writeUTF(worldName);
                    out.writeByte(kind);
                    out.writeByte(strategy.ordinal());
                    if (kind == KIND_REGION) {
                        out.writeInt(boxOrNull.minX()); out.writeInt(boxOrNull.minY()); out.writeInt(boxOrNull.minZ());
                        out.writeInt(boxOrNull.maxX()); out.writeInt(boxOrNull.maxY()); out.writeInt(boxOrNull.maxZ());
                    } else if (kind == KIND_CHUNKS) {
                        out.writeInt(coordsOrNull.size());
                        for (ChunkCoord c : coordsOrNull) { out.writeInt(c.x()); out.writeInt(c.z()); }
                        out.writeInt(boxOrNull.minX()); out.writeInt(boxOrNull.minY()); out.writeInt(boxOrNull.minZ());
                        out.writeInt(boxOrNull.maxX()); out.writeInt(boxOrNull.maxY()); out.writeInt(boxOrNull.maxZ());
                    }
                }
                return baos.toByteArray();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to serialize StructureHandle", e);
            }
        }
    }

    /**
     * Assembles a {@link StructureEngine} from its SPI components.
     *
     * <p>{@link #overlays(OverlayBackend)} and {@link #persistence(PersistenceBackend)} are
     * mandatory; {@link #blocks(BlockMutationBackend)} defaults to
     * {@link com.aether.structure.api.spi.NoOpBlockBackend#INSTANCE}.</p>
     */
    public static final class Builder {
        private OverlayBackend overlays;
        private PersistenceBackend persistence;
        private BlockMutationBackend blocks;

        /** Creates an empty builder; obtain one from {@link StructureEngine#builder()}. */
        public Builder() {}

        /**
         * Sets the temporary overlay backend.
         *
         * @param o overlay backend to use
         * @return this builder
         */
        public Builder overlays(OverlayBackend o) { this.overlays = o; return this; }

        /**
         * Sets the structure data backend.
         *
         * @param p persistence backend to use
         * @return this builder
         */
        public Builder persistence(PersistenceBackend p) { this.persistence = p; return this; }

        /**
         * Sets the optional block backend.
         *
         * @param b block backend, or {@code null} to leave blocks untouched
         * @return this builder
         */
        public Builder blocks(BlockMutationBackend b) { this.blocks = b; return this; }

        /**
         * Builds the engine.
         *
         * @return a ready engine
         * @throws NullPointerException if the overlay or persistence backend was not supplied
         */
        public StructureEngine build() { return new StructureEngine(this); }
    }
}
