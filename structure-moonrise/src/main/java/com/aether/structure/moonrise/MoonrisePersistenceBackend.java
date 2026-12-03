package com.aether.structure.moonrise;

import com.aether.structure.api.StructureSnapshot;
import com.aether.structure.api.model.*;
import com.aether.structure.api.spi.MutationOp;
import com.aether.structure.api.spi.PersistenceBackend;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.SpawnCategory;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.Plugin;

import java.io.*;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MoonrisePersistenceBackend implements PersistenceBackend, Listener {
    private static final Pattern MCA_NAME = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");
    private final Plugin plugin;
    private final MoonriseHandles h;
    private final int maxConcurrentColdIo;

    private record InFlightCold(StructureScope scope, ChunkCoord origin, MutationOp op) {}
    private final ConcurrentHashMap<String, InFlightCold> inFlightCold = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> coldChunkChains = new ConcurrentHashMap<>();
    private record RecentColdRefs(Set<NamespacedKey> keys, long expiresAtMs) {}
    private final ConcurrentHashMap<String, RecentColdRefs> recentColdRefs = new ConcurrentHashMap<>();
    private static final long RECENT_COLD_TTL_MS = 10_000L;

    MoonrisePersistenceBackend(Plugin plugin, MoonriseHandles handles, int maxConcurrentColdIo) {
        this.plugin = Objects.requireNonNull(plugin);
        this.h = Objects.requireNonNull(handles);
        this.maxConcurrentColdIo = Math.max(8, maxConcurrentColdIo);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override public ChunkState resolveChunkState(World world, int cx, int cz) {
        try {
            Object level = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
            return h.mhGetChunkHolder.invoke(holderMgr, cx, cz) != null ? ChunkState.HOT : ChunkState.COLD;
        } catch (Throwable t) { return world.isChunkLoaded(cx, cz) ? ChunkState.HOT : ChunkState.COLD; }
    }

    @Override public List<ChunkCoord> listWorldChunks(World world) {
        Set<ChunkCoord> coords = new LinkedHashSet<>();
        for (Chunk c : world.getLoadedChunks()) coords.add(new ChunkCoord(c.getX(), c.getZ()));
        Path regionDir = resolveRegionDir(world);
        if (regionDir != null && Files.isDirectory(regionDir)) {
            List<Path> mcaFiles = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(regionDir, "r.*.*.mca")) {
                for (Path file : ds) mcaFiles.add(file);
            } catch (IOException ignored) {}
            if (!mcaFiles.isEmpty()) {
                var stream = mcaFiles.size() >= 8 ? mcaFiles.parallelStream() : mcaFiles.stream();
                List<List<ChunkCoord>> perFile = stream.map(file -> {
                    Matcher m = MCA_NAME.matcher(file.getFileName().toString());
                    if (!m.matches()) return List.<ChunkCoord>of();
                    int rx = Integer.parseInt(m.group(1)), rz = Integer.parseInt(m.group(2));
                    byte[] header = new byte[4096];
                    try (InputStream in = Files.newInputStream(file)) {
                        if (in.readNBytes(header, 0, 4096) < 4096) return List.<ChunkCoord>of();
                        ByteBuffer bb = ByteBuffer.wrap(header);
                        List<ChunkCoord> local = new ArrayList<>(256);
                        for (int idx = 0; idx < 1024; idx++) {
                            if (bb.getInt(idx * 4) != 0) local.add(new ChunkCoord((rx << 5) | (idx & 31), (rz << 5) | ((idx >> 5) & 31)));
                        }
                        return local;
                    } catch (IOException ignored) { return List.<ChunkCoord>of(); }
                }).toList();
                for (List<ChunkCoord> batch : perFile) coords.addAll(batch);
            }
        }
        return List.copyOf(coords);
    }

    private static Path resolveRegionDir(World world) {
        Path base = world.getWorldFolder().toPath();
        String dim = switch (world.getEnvironment()) { case NETHER -> "the_nether"; case THE_END -> "the_end"; default -> "overworld"; };
        Path v26 = base.resolve("dimensions").resolve("minecraft").resolve(dim).resolve("region");
        if (Files.isDirectory(v26)) return v26;
        Path legacy = switch (world.getEnvironment()) { case NETHER -> base.resolve("DIM-1").resolve("region"); case THE_END -> base.resolve("DIM1").resolve("region"); default -> base.resolve("region"); };
        return Files.isDirectory(legacy) ? legacy : null;
    }

    private static boolean isChunkGeneratedSafe(World world, ChunkCoord cc) {
        try {
            return world.isChunkGenerated(cc.x(), cc.z());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pure read-only 4-byte .mca header probe that checks whether a chunk exists on disk
     * without touching Moonrise's ChunkHolderManager (avoids spurious HOT race promotions on Folia).
     */
    private static boolean hasRegionChunkOnDisk(World world, ChunkCoord cc) {
        Path regionDir = resolveRegionDir(world);
        if (regionDir == null) return false;
        Path mca = regionDir.resolve("r." + (cc.x() >> 5) + "." + (cc.z() >> 5) + ".mca");
        if (!Files.isRegularFile(mca)) return false;
        long offset = (long) ((cc.x() & 31) | ((cc.z() & 31) << 5)) * 4L;
        try (java.nio.channels.SeekableByteChannel ch = Files.newByteChannel(mca, StandardOpenOption.READ)) {
            if (ch.size() < offset + 4L) return false;
            ByteBuffer buf = ByteBuffer.allocate(4);
            ch.position(offset);
            while (buf.hasRemaining()) {
                if (ch.read(buf) < 0) return false;
            }
            buf.flip();
            return buf.getInt() != 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static ChunkCoord resolveOriginChunk(World world, StructureScope scope,
                                                 List<ChunkCoord> hotChunks, List<ChunkCoord> coldChunks,
                                                 List<ChunkCoord> eligible, boolean generateMissingChunks) {
        StructureBox box = scope.boundingBox();
        ChunkCoord minCorner = new ChunkCoord(box.minChunkX(), box.minChunkZ());
        List<ChunkCoord> pool = (eligible != null && !eligible.isEmpty()) ? eligible : scope.chunks();
        if (pool.size() == 1) return pool.get(0);
        if (generateMissingChunks) {
            for (ChunkCoord cc : pool) {
                if (cc.equals(minCorner)) return minCorner;
            }
            return pool.get(0);
        }
        if (hotChunks != null && !hotChunks.isEmpty()) {
            for (ChunkCoord cc : hotChunks) {
                if (cc.equals(minCorner)) return minCorner;
            }
        }
        if (coldChunks != null && !coldChunks.isEmpty()) {
            for (ChunkCoord cc : coldChunks) {
                if (cc.equals(minCorner) && hasRegionChunkOnDisk(world, cc)) return minCorner;
            }
        }
        if (hotChunks != null && !hotChunks.isEmpty()) {
            return hotChunks.get(0);
        }
        if (coldChunks != null && !coldChunks.isEmpty()) {
            for (ChunkCoord cc : coldChunks) {
                if (hasRegionChunkOnDisk(world, cc)) return cc;
            }
        }
        return pool.get(0);
    }

    @Override public CompletableFuture<OperationReport> execute(World world, StructureScope scope, MutationOp op, ExecutionStrategy strategy) {
        return execute(world, scope, op, strategy, false);
    }

    @Override public CompletableFuture<OperationReport> execute(World world, StructureScope scope, MutationOp op, ExecutionStrategy strategy, boolean generateMissingChunks) {
        long startNs = System.nanoTime();
        List<ChunkCoord> targets = scope.chunks();
        if (targets.isEmpty()) return CompletableFuture.completedFuture(OperationReport.empty());
        AtomicInteger hotCount = new AtomicInteger(), coldCount = new AtomicInteger(), raceCount = new AtomicInteger(), skippedCount = new AtomicInteger();
        AtomicInteger remaining = new AtomicInteger(targets.size());
        CompletableFuture<OperationReport> done = new CompletableFuture<>();
        Runnable tickDone = () -> {
            if (remaining.decrementAndGet() == 0) {
                done.complete(new OperationReport(targets.size(), hotCount.get(), coldCount.get(), raceCount.get(), skippedCount.get(), (System.nanoTime() - startNs) / 1_000_000L));
            }
        };

        try {
            Object serverLevel = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(serverLevel));
            StructureBox box = scope.boundingBox();

            // On Folia, schedule per-chunk so we never mutate a chunk belonging to a different dynamic ThreadedRegion.
            // On Paper, batch by 16x16 bucket to minimize scheduler task overhead.
            Map<Long, List<ChunkCoord>> hotByBucket = new LinkedHashMap<>();
            List<ChunkCoord> hotChunks = new ArrayList<>();
            List<ChunkCoord> coldChunks = new ArrayList<>();
            List<ChunkCoord> resetColdChunks = new ArrayList<>();
            List<ChunkCoord> eligibleChunks = new ArrayList<>(targets.size());

            for (ChunkCoord cc : targets) {
                boolean isHot = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z()) != null;
                if (isHot) {
                    if (strategy == ExecutionStrategy.DISK_ONLY) { skippedCount.incrementAndGet(); tickDone.run(); }
                    else {
                        eligibleChunks.add(cc);
                        hotChunks.add(cc);
                        long bucketKey = h.isFolia ? cc.packed() : ChunkCoord.pack(cc.x() >> 4, cc.z() >> 4);
                        hotByBucket.computeIfAbsent(bucketKey, k -> new ArrayList<>()).add(cc);
                    }
                } else {
                    if (strategy == ExecutionStrategy.MEMORY_ONLY) { skippedCount.incrementAndGet(); tickDone.run(); }
                    else if (op instanceof MutationOp.ResetVanilla) {
                        eligibleChunks.add(cc);
                        resetColdChunks.add(cc);
                    } else {
                        eligibleChunks.add(cc);
                        coldChunks.add(cc);
                    }
                }
            }

            ChunkCoord origin = resolveOriginChunk(world, scope, hotChunks, coldChunks, eligibleChunks, generateMissingChunks);
            long originKey = origin.packed();

            for (ChunkCoord cc : resetColdChunks) {
                world.getChunkAtAsync(cc.x(), cc.z(), false).whenComplete((chunk, err) -> {
                    if (err != null || chunk == null) { skippedCount.incrementAndGet(); tickDone.run(); return; }
                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                        try {
                            Object holder = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = holder != null ? h.mhHolderCurrentChunk.invoke(holder) : null;
                            if (ca != null) { applyHotOp(serverLevel, ca, cc.x(), cc.z(), scope, origin, op); hotCount.incrementAndGet(); }
                            else skippedCount.incrementAndGet();
                        } catch (Throwable t) { skippedCount.incrementAndGet(); } finally { tickDone.run(); }
                    });
                });
            }

            for (List<ChunkCoord> batch : hotByBucket.values()) {
                ChunkCoord rep = batch.get(0);
                Bukkit.getRegionScheduler().execute(plugin, world, rep.x(), rep.z(), () -> {
                    for (ChunkCoord cc : batch) {
                        boolean handled = false;
                        try {
                            Object holder = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = holder != null ? h.mhHolderCurrentChunk.invoke(holder) : null;
                            if (ca != null) { applyHotOp(serverLevel, ca, cc.x(), cc.z(), scope, origin, op); hotCount.incrementAndGet(); handled = true; }
                            else if (strategy == ExecutionStrategy.HYBRID && !(op instanceof MutationOp.ResetVanilla)) {
                                dispatchColdSerialized(world, serverLevel, holderMgr, cc, scope, origin, originKey, box, op, generateMissingChunks, null, hotCount, coldCount, raceCount, skippedCount, tickDone);
                                continue;
                            } else if (op instanceof MutationOp.ResetVanilla) {
                                world.getChunkAtAsync(cc.x(), cc.z(), false).whenComplete((chunk, err) -> {
                                    if (err != null || chunk == null) { skippedCount.incrementAndGet(); tickDone.run(); return; }
                                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                        try {
                                            Object h2 = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                            Object ca2 = h2 != null ? h.mhHolderCurrentChunk.invoke(h2) : null;
                                            if (ca2 != null) { applyHotOp(serverLevel, ca2, cc.x(), cc.z(), scope, origin, op); hotCount.incrementAndGet(); }
                                            else skippedCount.incrementAndGet();
                                        } catch (Throwable ignored) { skippedCount.incrementAndGet(); } finally { tickDone.run(); }
                                    });
                                });
                                continue;
                            } else { skippedCount.incrementAndGet(); handled = true; }
                        } catch (Throwable t) { skippedCount.incrementAndGet(); handled = true; }
                        if (handled) tickDone.run();
                    }
                });
            }

            if (!coldChunks.isEmpty()) {
                AsyncLimiter limiter = new AsyncLimiter(maxConcurrentColdIo);
                for (ChunkCoord cc : coldChunks) {
                    dispatchColdSerialized(world, serverLevel, holderMgr, cc, scope, origin, originKey, box, op, generateMissingChunks, limiter, hotCount, coldCount, raceCount, skippedCount, tickDone);
                }
            }
        } catch (Throwable t) { done.completeExceptionally(t); }
        return done;
    }

    private static final class AsyncLimiter {
        private final int max;
        private final AtomicInteger active = new AtomicInteger();
        private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
        AsyncLimiter(int max) { this.max = max; }
        void submit(Runnable task) {
            queue.add(task);
            drain();
        }
        void release() {
            active.decrementAndGet();
            drain();
        }
        private void drain() {
            while (true) {
                int cur = active.get();
                if (cur >= max) return;
                Runnable next = queue.poll();
                if (next == null) return;
                if (active.compareAndSet(cur, cur + 1)) {
                    next.run();
                } else {
                    queue.add(next);
                }
            }
        }
    }

    private void dispatchColdSerialized(World world, Object serverLevel, Object holderMgr, ChunkCoord cc,
                                        StructureScope scope, ChunkCoord origin, long originKey, StructureBox box,
                                        MutationOp op, boolean generateMissingChunks, AsyncLimiter limiter,
                                        AtomicInteger hotCount, AtomicInteger coldCount, AtomicInteger raceCount, AtomicInteger skippedCount,
                                        Runnable tickDone) {
        String fkey = world.getName() + ":" + cc.x() + ":" + cc.z();
        CompletableFuture<Void> myTurn = new CompletableFuture<>();
        CompletableFuture<Void> prev = coldChunkChains.put(fkey, myTurn);
        Runnable startIo = () -> {
            inFlightCold.put(fkey, new InFlightCold(scope, origin, op));
            Runnable release = () -> {
                if (limiter != null) limiter.release();
                myTurn.complete(null);
                coldChunkChains.remove(fkey, myTurn);
                tickDone.run();
            };
            try {
                BiConsumer<Object, Throwable> cb = (tag, err) -> {
                    try {
                        if (err != null) { inFlightCold.remove(fkey); skippedCount.incrementAndGet(); release.run(); return; }
                        if (tag == null) {
                            boolean shouldGenerate = generateMissingChunks;
                            boolean legacyExists = !shouldGenerate && h.isLegacyPaperIo && isChunkGeneratedSafe(world, cc);
                            if (shouldGenerate || legacyExists) {
                                inFlightCold.remove(fkey);
                                world.getChunkAtAsync(cc.x(), cc.z(), shouldGenerate).whenComplete((chunk, genErr) -> {
                                    if (genErr != null || chunk == null) { skippedCount.incrementAndGet(); release.run(); return; }
                                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                        try {
                                            Object h2 = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                            Object ca2 = h2 != null ? h.mhHolderCurrentChunk.invoke(h2) : null;
                                            if (ca2 != null) {
                                                applyHotOp(serverLevel, ca2, cc.x(), cc.z(), scope, origin, op);
                                                if (shouldGenerate) hotCount.incrementAndGet();
                                                else raceCount.incrementAndGet();
                                            } else skippedCount.incrementAndGet();
                                        } catch (Throwable ignored) { skippedCount.incrementAndGet(); }
                                        finally { release.run(); }
                                    });
                                });
                                return;
                            }
                            inFlightCold.remove(fkey); skippedCount.incrementAndGet(); release.run(); return;
                        }
                        Object holderNow = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                        if (holderNow != null) {
                            if (inFlightCold.remove(fkey) != null) {
                                raceCount.incrementAndGet();
                                Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                    try {
                                        Object hCur = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                        Object ca = hCur != null ? h.mhHolderCurrentChunk.invoke(hCur) : null;
                                        if (ca != null) {
                                            applyHotOp(serverLevel, ca, cc.x(), cc.z(), scope, origin, op);
                                            release.run();
                                        } else {
                                            world.getChunkAtAsync(cc.x(), cc.z(), false).whenComplete((chunk, loadErr) -> {
                                                if (loadErr != null || chunk == null) { release.run(); return; }
                                                Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                                    try {
                                                        Object h3 = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                                        Object ca3 = h3 != null ? h.mhHolderCurrentChunk.invoke(h3) : null;
                                                        if (ca3 != null) applyHotOp(serverLevel, ca3, cc.x(), cc.z(), scope, origin, op);
                                                    } catch (Throwable ignored) {}
                                                    finally { release.run(); }
                                                });
                                            });
                                        }
                                    } catch (Throwable ignored) { release.run(); }
                                });
                            } else { raceCount.incrementAndGet(); release.run(); }
                            return;
                        }
                        if (applyColdOp(tag, cc.x(), cc.z(), origin, originKey, box, op)) {
                            h.mhScheduleSave.invoke(serverLevel, cc.x(), cc.z(), tag, h.regionTypeChunkData);
                            cacheRecentColdRefs(fkey, tag);
                            if (cc.equals(origin)) invalidateStructureCheckCache(serverLevel, originKey);
                            coldCount.incrementAndGet();
                        } else skippedCount.incrementAndGet();
                        inFlightCold.remove(fkey);
                        release.run();
                    } catch (Throwable t) { inFlightCold.remove(fkey); skippedCount.incrementAndGet(); release.run(); }
                };
                h.mhLoadDataAsync.invoke(serverLevel, cc.x(), cc.z(), h.regionTypeChunkData, cb, false);
            } catch (Throwable t) { inFlightCold.remove(fkey); skippedCount.incrementAndGet(); release.run(); }
        };
        Runnable enqueue = () -> {
            if (limiter != null) limiter.submit(startIo);
            else startIo.run();
        };
        if (prev == null || prev.isDone()) enqueue.run();
        else prev.whenComplete((v, err) -> enqueue.run());
    }

    @Override public CompletableFuture<StructureSnapshot> exportSnapshot(World world, StructureScope scope) {
        Map<ChunkCoord, byte[]> out = new ConcurrentHashMap<>();
        List<ChunkCoord> chunks = scope.chunks();
        if (chunks.isEmpty()) return CompletableFuture.completedFuture(new StructureSnapshot(world.getName(), Map.of()));
        List<CompletableFuture<Void>> fs = new ArrayList<>(chunks.size());
        try {
            Object level = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
            for (ChunkCoord cc : chunks) {
                CompletableFuture<Void> f = new CompletableFuture<>();
                fs.add(f);
                if (h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z()) != null) {
                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                        try {
                            Object hNow = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = hNow != null ? h.mhHolderCurrentChunk.invoke(hNow) : null;
                            if (ca != null) {
                                byte[] b = serializeHot(level, ca, cc.x(), cc.z());
                                if (b.length > 0) out.put(cc, b);
                                f.complete(null);
                            } else exportColdSingle(level, cc, out, f);
                        } catch (Throwable t) { f.complete(null); }
                    });
                } else exportColdSingle(level, cc, out, f);
            }
        } catch (Throwable t) { return CompletableFuture.failedFuture(t); }
        return CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).thenApply(v -> new StructureSnapshot(world.getName(), out));
    }

    @Override public CompletableFuture<OperationReport> importSnapshot(World world, StructureSnapshot snapshot) {
        long t0 = System.nanoTime();
        if (snapshot == null || snapshot.isEmpty()) return CompletableFuture.completedFuture(OperationReport.empty());
        Map<ChunkCoord, byte[]> entries = snapshot.entries();
        AtomicInteger hot = new AtomicInteger(), cold = new AtomicInteger(), skipped = new AtomicInteger();
        List<CompletableFuture<Void>> fs = new ArrayList<>(entries.size());
        try {
            Object level = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
            for (Map.Entry<ChunkCoord, byte[]> e : entries.entrySet()) {
                ChunkCoord cc = e.getKey(); byte[] data = e.getValue();
                CompletableFuture<Void> f = new CompletableFuture<>();
                fs.add(f);
                if (h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z()) != null) {
                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                        try {
                            Object hNow = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = hNow != null ? h.mhHolderCurrentChunk.invoke(hNow) : null;
                            if (ca != null) { deserializeHot(level, ca, cc.x(), cc.z(), data); hot.incrementAndGet(); f.complete(null); }
                            else importColdSingle(world, level, cc, data, cold, skipped, f);
                        } catch (Throwable t) { skipped.incrementAndGet(); f.complete(null); }
                    });
                } else importColdSingle(world, level, cc, data, cold, skipped, f);
            }
        } catch (Throwable t) { return CompletableFuture.failedFuture(t); }
        return CompletableFuture.allOf(fs.toArray(new CompletableFuture[0]))
                .thenApply(v -> new OperationReport(entries.size(), hot.get(), cold.get(), 0, skipped.get(), (System.nanoTime() - t0) / 1_000_000L));
    }

    @Override public CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> scan(World world, StructureScope scope) {
        Map<ChunkCoord, Set<NamespacedKey>> out = new ConcurrentHashMap<>();
        List<ChunkCoord> targets = scope.chunks();
        if (targets.isEmpty()) return CompletableFuture.completedFuture(out);
        AtomicInteger rem = new AtomicInteger(targets.size());
        CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> cf = new CompletableFuture<>();
        Runnable tickDone = () -> { if (rem.decrementAndGet() == 0) cf.complete(out); };

        try {
            Object level = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
            Object scanner = h.mhChunkSourceScanner.invoke(h.mhLevelChunkSource.invoke(level));

            Map<Long, List<ChunkCoord>> hotByBucket = new LinkedHashMap<>();
            List<ChunkCoord> coldList = new ArrayList<>();

            for (ChunkCoord cc : targets) {
                if (h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z()) != null) {
                    long bucketKey = h.isFolia ? cc.packed() : ChunkCoord.pack(cc.x() >> 4, cc.z() >> 4);
                    hotByBucket.computeIfAbsent(bucketKey, k -> new ArrayList<>()).add(cc);
                } else {
                    coldList.add(cc);
                }
            }

            // Thread-safe HOT scan on owning RegionScheduler thread
            for (List<ChunkCoord> batch : hotByBucket.values()) {
                ChunkCoord rep = batch.get(0);
                Bukkit.getRegionScheduler().execute(plugin, world, rep.x(), rep.z(), () -> {
                    for (ChunkCoord cc : batch) {
                        try {
                            Object holder = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = holder != null ? h.mhHolderCurrentChunk.invoke(holder) : null;
                            if (ca != null) {
                                @SuppressWarnings("unchecked")
                                Map<Object, Object> refs = (Map<Object, Object>) h.mhChunkRefsField.invoke(ca);
                                Set<NamespacedKey> keys = new HashSet<>();
                                for (Object nmsStruct : refs.keySet()) {
                                    NamespacedKey nk = h.resolveKey(nmsStruct);
                                    if (nk != null) keys.add(nk);
                                }
                                if (!keys.isEmpty()) out.put(cc, keys);
                                tickDone.run();
                            } else {
                                scanColdSingle(world, level, scanner, cc, out, tickDone);
                            }
                        } catch (Throwable ignored) { tickDone.run(); }
                    }
                });
            }

            for (ChunkCoord cc : coldList) {
                scanColdSingle(world, level, scanner, cc, out, tickDone);
            }
        } catch (Throwable t) { cf.completeExceptionally(t); }
        return cf;
    }

    @SuppressWarnings("unchecked")
    private Set<NamespacedKey> extractRefsFromRootTag(Object rootTag) throws Throwable {
        if (!h.clsCompoundTag.isInstance(rootTag)) return Set.of();
        Object st = h.mhTagGet.invoke(rootTag, "structures");
        if (!h.clsCompoundTag.isInstance(st)) return Set.of();
        Object refs = h.mhTagGet.invoke(st, "References");
        if (!h.clsCompoundTag.isInstance(refs)) return Set.of();
        Set<String> allKeys = (Set<String>) h.mhTagKeySet.invoke(refs);
        if (allKeys.isEmpty()) return Set.of();
        Set<NamespacedKey> parsed = new HashSet<>(allKeys.size());
        for (String s : allKeys) { NamespacedKey nk = NamespacedKey.fromString(s); if (nk != null) parsed.add(nk); }
        return parsed;
    }

    private void cacheRecentColdRefs(String fkey, Object rootTag) {
        try {
            Set<NamespacedKey> keys = extractRefsFromRootTag(rootTag);
            recentColdRefs.put(fkey, new RecentColdRefs(Set.copyOf(keys), System.currentTimeMillis() + RECENT_COLD_TTL_MS));
        } catch (Throwable ignored) {}
    }

    private void scanColdSingle(World world, Object serverLevel, Object scanner, ChunkCoord cc, Map<ChunkCoord, Set<NamespacedKey>> out, Runnable tickDone) {
        try {
            // Fast path 1: recently scheduled cold write still in flight (0ms read-after-write consistency, zero disk IO)
            String fkey = world.getName() + ":" + cc.x() + ":" + cc.z();
            RecentColdRefs recent = recentColdRefs.get(fkey);
            if (recent != null) {
                if (System.currentTimeMillis() <= recent.expiresAtMs()) {
                    if (!recent.keys().isEmpty()) out.put(cc, new HashSet<>(recent.keys()));
                    tickDone.run();
                    return;
                } else {
                    recentColdRefs.remove(fkey, recent);
                }
            }
            // Fast path 2: RegionFileIOThread pending write queue (1.20.6 - 1.21.1)
            if (h.mhGetPendingWrite != null) {
                Object pending = h.mhGetPendingWrite.invoke(serverLevel, cc.x(), cc.z(), h.regionTypeChunkData);
                if (h.clsCompoundTag.isInstance(pending)) {
                    Set<NamespacedKey> parsed = extractRefsFromRootTag(pending);
                    if (!parsed.isEmpty()) out.put(cc, parsed);
                    tickDone.run();
                    return;
                }
            }
            // Streaming disk scan with pre-allocated FieldSelector array (zero per-chunk reflection array allocation)
            Object collector = h.mhNewCollectFields.invoke(h.structuresFieldSelectorArray);
            @SuppressWarnings("unchecked")
            CompletableFuture<Void> sf = (CompletableFuture<Void>) h.mhScanChunk.invoke(scanner, h.mhNewChunkPos.invoke(cc.x(), cc.z()), collector);
            sf.whenComplete((v, err) -> {
                try {
                    Set<NamespacedKey> parsed = extractRefsFromRootTag(h.mhCollectFieldsResult.invoke(collector));
                    if (!parsed.isEmpty()) out.put(cc, parsed);
                } catch (Throwable ignored) {}
                finally { tickDone.run(); }
            });
        } catch (Throwable ignored) { tickDone.run(); }
    }

    @Override public CompletableFuture<List<String>> queryNaturalSpawns(World world, int x, int y, int z, SpawnCategory category) {
        CompletableFuture<List<String>> cf = new CompletableFuture<>();
        int cx = x >> 4, cz = z >> 4;
        world.getChunkAtAsync(cx, cz, false).thenAccept(chunk ->
            Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
                try {
                    Object level = h.mhWorldHandle.invoke(world);
                    Object gen = h.mhChunkSourceGen.invoke(h.mhLevelChunkSource.invoke(level));
                    Object sm = h.mhLevelStructMgr.invoke(level);
                    Object bp = h.mhNewBlockPos.invoke(x, y, z);
                    Object mobCat = h.mobCategoryMap.get(category);
                    Object weighted = h.getMobsAtUsesLevel
                            ? h.mhGetMobsAt.invoke(gen, level, sm, mobCat, bp)
                            : h.mhGetMobsAt.invoke(gen, h.mhLevelGetBiome.invoke(level, bp), sm, mobCat, bp);
                    Collection<?> entries = (Collection<?>) h.mhWeightedUnwrap.invoke(weighted);
                    List<String> mobs = new ArrayList<>(entries.size());
                    for (Object item : entries) {
                        mobs.add(h.extractEntityType(item).toString());
                    }
                    cf.complete(mobs);
                } catch (Throwable t) { cf.completeExceptionally(t); }
            })
        );
        return cf;
    }

    private void exportColdSingle(Object level, ChunkCoord cc, Map<ChunkCoord, byte[]> out, CompletableFuture<Void> f) throws Throwable {
        BiConsumer<Object, Throwable> cb = (root, err) -> {
            try {
                if (err == null && root != null) {
                    Object st = h.mhTagGet.invoke(root, "structures");
                    if (h.clsCompoundTag.isInstance(st)) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        h.mhNbtWriteCompressed.invoke(st, baos);
                        out.put(cc, baos.toByteArray());
                    }
                }
            } catch (Throwable ignored) {} finally { f.complete(null); }
        };
        h.mhLoadDataAsync.invoke(level, cc.x(), cc.z(), h.regionTypeChunkData, cb, false);
    }

    private void importColdSingle(World world, Object level, ChunkCoord cc, byte[] data, AtomicInteger cold, AtomicInteger skipped, CompletableFuture<Void> f) throws Throwable {
        BiConsumer<Object, Throwable> cb = (root, err) -> {
            try {
                if (err != null || root == null) { skipped.incrementAndGet(); return; }
                Object st = h.mhNbtReadCompressed.invoke(new ByteArrayInputStream(data), h.mhNbtUnlimited.invoke());
                h.mhTagPut.invoke(root, "structures", st);
                h.mhScheduleSave.invoke(level, cc.x(), cc.z(), root, h.regionTypeChunkData);
                cacheRecentColdRefs(world.getName() + ":" + cc.x() + ":" + cc.z(), root);
                invalidateStructureCheckCache(level, cc.packed());
                cold.incrementAndGet();
            } catch (Throwable ignored) { skipped.incrementAndGet(); } finally { f.complete(null); }
        };
        h.mhLoadDataAsync.invoke(level, cc.x(), cc.z(), h.regionTypeChunkData, cb, false);
    }

    @SuppressWarnings("unchecked")
    private byte[] serializeHot(Object serverLevel, Object chunkAccess, int cx, int cz) throws Throwable {
        Object ctx = h.mhCtxFromLevel.invoke(serverLevel), pos = h.mhNewChunkPos.invoke(cx, cz);
        Object root = h.mhNewCompoundTag.invoke(), stTag = h.mhNewCompoundTag.invoke(), rfTag = h.mhNewCompoundTag.invoke();
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) h.mhChunkStartsField.invoke(chunkAccess)).entrySet()) {
            NamespacedKey nk = h.resolveKey(e.getKey());
            if (nk != null) h.mhTagPut.invoke(stTag, nk.toString(), h.mhStartCreateTag.invoke(e.getValue(), ctx, pos));
        }
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) h.mhChunkRefsField.invoke(chunkAccess)).entrySet()) {
            NamespacedKey nk = h.resolveKey(e.getKey());
            if (nk == null) continue;
            long[] arr = (long[]) h.mhLongSetToArray.invoke(e.getValue());
            h.mhTagPutLongArray.invoke(rfTag, nk.toString(), arr);
        }
        h.mhTagPut.invoke(root, "starts", stTag);
        h.mhTagPut.invoke(root, "References", rfTag);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        h.mhNbtWriteCompressed.invoke(root, baos);
        return baos.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private void deserializeHot(Object serverLevel, Object chunkAccess, int cx, int cz, byte[] data) throws Throwable {
        Object root = h.mhNbtReadCompressed.invoke(new ByteArrayInputStream(data), h.mhNbtUnlimited.invoke());
        Object ctx = h.mhCtxFromLevel.invoke(serverLevel);
        long seed = (long) h.mhLevelSeed.invoke(serverLevel);

        // Stage into temporary maps first so an exception never wipes existing chunk structures
        Map<Object, Object> newStarts = new HashMap<>();
        Map<Object, Object> newRefs = new HashMap<>();

        Object stTag = h.mhTagGet.invoke(root, "starts");
        if (h.clsCompoundTag.isInstance(stTag)) {
            for (String k : (Set<String>) h.mhTagKeySet.invoke(stTag)) {
                NamespacedKey nk = NamespacedKey.fromString(k);
                Object nms = h.resolveNms(nk);
                Object v = h.mhTagGet.invoke(stTag, k);
                if (nms != null && h.clsCompoundTag.isInstance(v)) {
                    Object st = h.mhStartLoadStatic.invoke(ctx, v, seed);
                    if (st != null) newStarts.put(nms, st);
                }
            }
        }
        Object rfTag = h.mhTagGet.invoke(root, "References");
        if (h.clsCompoundTag.isInstance(rfTag)) {
            for (String k : (Set<String>) h.mhTagKeySet.invoke(rfTag)) {
                NamespacedKey nk = NamespacedKey.fromString(k);
                Object nms = h.resolveNms(nk);
                Object v = h.mhTagGet.invoke(rfTag, k);
                if (nms != null && h.clsLongArrayTag.isInstance(v)) {
                    long[] arr = (long[]) h.mhLongArrayTagGet.invoke(v);
                    Object ls = h.mhNewLongOpenHashSetExact.invokeExact();
                    for (long val : arr) { boolean _ig = (boolean) h.mhLongSetAddExact.invokeExact(ls, val); }
                    newRefs.put(nms, ls);
                }
            }
        }

        Map<Object, Object> starts = (Map<Object, Object>) h.mhChunkStartsField.invoke(chunkAccess);
        Map<Object, Object> refs = (Map<Object, Object>) h.mhChunkRefsField.invoke(chunkAccess);
        starts.clear(); starts.putAll(newStarts);
        refs.clear(); refs.putAll(newRefs);

        Object sc = h.fStructureCheck.get(h.mhLevelStructMgr.invoke(serverLevel));
        h.mhStructureCheckOnLoad.invoke(sc, h.mhNewChunkPos.invoke(cx, cz), starts);
        h.mhChunkMarkUnsaved.invoke(chunkAccess);
    }

    @SuppressWarnings("unchecked")
    private void applyHotOp(Object serverLevel, Object chunkAccess, int cx, int cz, StructureScope scope, ChunkCoord origin, MutationOp op) throws Throwable {
        Map<Object, Object> starts = (Map<Object, Object>) h.mhChunkStartsField.invoke(chunkAccess);
        Map<Object, Object> refs = (Map<Object, Object>) h.mhChunkRefsField.invoke(chunkAccess);
        StructureBox box = scope.boundingBox();
        switch (op) {
            case MutationOp.ResetVanilla rv -> {
                starts.clear(); refs.clear();
                Object cs = h.mhLevelChunkSource.invoke(serverLevel), ctx = h.mhCtxFromLevel.invoke(serverLevel);
                if (h.createStructuresHasDimension) {
                    h.mhCreateStructures.invoke(h.mhChunkSourceGen.invoke(cs), h.mhLevelRegistryAccess.invoke(serverLevel), h.mhChunkSourceGenState.invoke(cs), h.mhLevelStructMgr.invoke(serverLevel), chunkAccess, h.mhCtxTplMgr.invoke(ctx), h.mhLevelDimension.invoke(serverLevel));
                } else {
                    h.mhCreateStructures.invoke(h.mhChunkSourceGen.invoke(cs), h.mhLevelRegistryAccess.invoke(serverLevel), h.mhChunkSourceGenState.invoke(cs), h.mhLevelStructMgr.invoke(serverLevel), chunkAccess, h.mhCtxTplMgr.invoke(ctx));
                }
            }
            case MutationOp.Inject inj -> putInPlace(starts, refs, h.resolveNms(inj.structureKey()), box, origin, cx, cz);
            case MutationOp.Replace rep -> {
                if (rep.fromKey() != null) { Object o = h.resolveNms(rep.fromKey()); if (o != null) { starts.remove(o); refs.remove(o); } }
                else { starts.clear(); refs.clear(); }
                putInPlace(starts, refs, h.resolveNms(rep.toKey()), box, origin, cx, cz);
            }
            case MutationOp.Remove rem -> {
                if (rem.structureKeyOrNull() != null) { Object o = h.resolveNms(rem.structureKeyOrNull()); if (o != null) { starts.remove(o); refs.remove(o); } }
                else { starts.clear(); refs.clear(); }
            }
        }
        Object sc = h.fStructureCheck.get(h.mhLevelStructMgr.invoke(serverLevel));
        h.mhStructureCheckOnLoad.invoke(sc, h.mhNewChunkPos.invoke(cx, cz), starts);
        h.mhChunkMarkUnsaved.invoke(chunkAccess);
    }

    private boolean applyColdOp(Object rootTag, int cx, int cz, ChunkCoord origin, long originKey, StructureBox box, MutationOp op) throws Throwable {
        Object structures = getOrCreateCompound(rootTag, "structures");
        Object starts = getOrCreateCompound(structures, "starts");
        Object refs = getOrCreateCompound(structures, "References");
        switch (op) {
            case MutationOp.Inject inj -> {
                if (h.resolveNms(inj.structureKey()) == null) return false;
                putRawNbt(starts, refs, inj.structureKey().toString(), box, origin, cx, cz, originKey);
                return true;
            }
            case MutationOp.Replace rep -> {
                if (h.resolveNms(rep.toKey()) == null) return false;
                if (rep.fromKey() != null) { h.mhTagRemove.invoke(starts, rep.fromKey().toString()); h.mhTagRemove.invoke(refs, rep.fromKey().toString()); }
                else { starts = h.mhNewCompoundTag.invoke(); refs = h.mhNewCompoundTag.invoke(); h.mhTagPut.invoke(structures, "starts", starts); h.mhTagPut.invoke(structures, "References", refs); }
                putRawNbt(starts, refs, rep.toKey().toString(), box, origin, cx, cz, originKey);
                return true;
            }
            case MutationOp.Remove rem -> {
                if (rem.structureKeyOrNull() != null) { h.mhTagRemove.invoke(starts, rem.structureKeyOrNull().toString()); h.mhTagRemove.invoke(refs, rem.structureKeyOrNull().toString()); }
                else { h.mhTagPut.invoke(structures, "starts", h.mhNewCompoundTag.invoke()); h.mhTagPut.invoke(structures, "References", h.mhNewCompoundTag.invoke()); }
                return true;
            }
            default -> { return false; }
        }
    }

    @EventHandler public void onChunkLoad(ChunkLoadEvent event) {
        Chunk c = event.getChunk();
        String ckey = event.getWorld().getName() + ":" + c.getX() + ":" + c.getZ();
        recentColdRefs.remove(ckey);
        InFlightCold pending = inFlightCold.remove(ckey);
        if (pending != null) {
            try {
                Object level = h.mhWorldHandle.invoke(event.getWorld());
                Object holder = h.mhGetChunkHolder.invoke(h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level)), c.getX(), c.getZ());
                if (holder != null) { Object ca = h.mhHolderCurrentChunk.invoke(holder); if (ca != null) applyHotOp(level, ca, c.getX(), c.getZ(), pending.scope(), pending.origin(), pending.op()); }
            } catch (Throwable ignored) {}
        }
    }

    private void putInPlace(Map<Object, Object> starts, Map<Object, Object> refs, Object nms, StructureBox box, ChunkCoord origin, int cx, int cz) throws Throwable {
        if (nms == null) return;
        int ox = origin.x(), oz = origin.z();
        long ok = origin.packed();
        if (cx == ox && cz == oz) starts.put(nms, buildSyntheticStart(nms, ox, oz, box));
        Object ls = refs.get(nms);
        if (ls == null) { ls = h.mhNewLongOpenHashSetExact.invokeExact(); refs.put(nms, ls); }
        boolean _ig = (boolean) h.mhLongSetAddExact.invokeExact(ls, ok);
    }

    @SuppressWarnings("unchecked")
    private void putRawNbt(Object starts, Object refs, String keyStr, StructureBox b, ChunkCoord origin, int cx, int cz, long ok) throws Throwable {
        if (cx == origin.x() && cz == origin.z()) {
            Object piece = h.mhNewCompoundTag.invoke();
            h.mhTagPutString.invoke(piece, "id", "minecraft:tesh"); h.mhTagPutInt.invoke(piece, "GD", 0);
            h.mhTagPutIntArray.invoke(piece, "BB", new int[]{b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()});
            h.mhTagPutInt.invoke(piece, "O", 0); h.mhTagPutInt.invoke(piece, "Width", Math.max(1, b.maxX() - b.minX() + 1));
            h.mhTagPutInt.invoke(piece, "Height", Math.max(1, b.maxY() - b.minY() + 1)); h.mhTagPutInt.invoke(piece, "Depth", Math.max(1, b.maxZ() - b.minZ() + 1));
            h.mhTagPutInt.invoke(piece, "HPos", b.minY()); h.mhTagPutBoolean.invoke(piece, "Witch", true); h.mhTagPutBoolean.invoke(piece, "Cat", true);
            List<Object> children = (List<Object>) h.mhNewListTag.invoke(); children.add(piece);
            Object st = h.mhNewCompoundTag.invoke(); h.mhTagPutString.invoke(st, "id", keyStr); h.mhTagPutInt.invoke(st, "ChunkX", origin.x());
            h.mhTagPutInt.invoke(st, "ChunkZ", origin.z()); h.mhTagPutInt.invoke(st, "references", 0); h.mhTagPut.invoke(st, "Children", children);
            h.mhTagPut.invoke(starts, keyStr, st);
        }
        // Append originKey to existing references array instead of overwriting
        Object existing = h.mhTagGet.invoke(refs, keyStr);
        if (h.clsLongArrayTag.isInstance(existing)) {
            long[] oldArr = (long[]) h.mhLongArrayTagGet.invoke(existing);
            boolean found = false;
            for (long v : oldArr) { if (v == ok) { found = true; break; } }
            if (!found) {
                long[] merged = Arrays.copyOf(oldArr, oldArr.length + 1);
                merged[oldArr.length] = ok;
                h.mhTagPutLongArray.invoke(refs, keyStr, merged);
            }
        } else {
            h.mhTagPutLongArray.invoke(refs, keyStr, new long[]{ok});
        }
    }

    private Object buildSyntheticStart(Object nms, int ox, int oz, StructureBox b) throws Throwable {
        Object tag = h.mhNewCompoundTag.invoke();
        h.mhTagPutInt.invoke(tag, "GD", 0); h.mhTagPutIntArray.invoke(tag, "BB", new int[]{b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()});
        h.mhTagPutInt.invoke(tag, "O", 0); h.mhTagPutInt.invoke(tag, "Width", Math.max(1, b.maxX() - b.minX() + 1));
        h.mhTagPutInt.invoke(tag, "Height", Math.max(1, b.maxY() - b.minY() + 1)); h.mhTagPutInt.invoke(tag, "Depth", Math.max(1, b.maxZ() - b.minZ() + 1));
        h.mhTagPutInt.invoke(tag, "HPos", b.minY()); h.mhTagPutBoolean.invoke(tag, "Witch", true); h.mhTagPutBoolean.invoke(tag, "Cat", true);
        return h.mhNewStructureStart.invoke(nms, h.mhNewChunkPos.invoke(ox, oz), 0, h.mhNewPiecesContainer.invoke(List.of(h.mhNewSwampHutPiece.invoke(tag))));
    }

    private void invalidateStructureCheckCache(Object serverLevel, long chunkKey) {
        try {
            Object sc = h.fStructureCheck.get(h.mhLevelStructMgr.invoke(serverLevel));
            h.mhSyncMapCompute.invoke(h.fLoadedChunksSafe.get(sc), chunkKey, (BiFunction<Long, Object, Object>) (k, v) -> null);
            if (h.fChunksWithoutStarts != null) { Object ns = h.fChunksWithoutStarts.get(sc); if (ns != null) synchronized (ns) { h.mhLongSetRemove.invoke(ns, chunkKey); } }
        } catch (Throwable ignored) {}
    }

    private Object getOrCreateCompound(Object parent, String key) throws Throwable {
        Object existing = h.mhTagGet.invoke(parent, key);
        if (h.clsCompoundTag.isInstance(existing)) return existing;
        Object created = h.mhNewCompoundTag.invoke(); h.mhTagPut.invoke(parent, key, created); return created;
    }
}
