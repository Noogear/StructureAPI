package com.aether.structure.moonrise;

import com.aether.structure.api.StructureSnapshot;
import com.aether.structure.api.model.*;
import com.aether.structure.api.spi.MutationOp;
import com.aether.structure.api.spi.PersistenceBackend;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.SpawnCategory;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.generator.structure.Structure;
import org.bukkit.plugin.Plugin;

import java.io.*;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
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
    private record InFlightCold(StructureScope scope, MutationOp op) {}
    private final ConcurrentHashMap<String, InFlightCold> inFlightCold = new ConcurrentHashMap<>();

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
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(regionDir, "r.*.*.mca")) {
                byte[] header = new byte[4096];
                for (Path file : ds) {
                    Matcher m = MCA_NAME.matcher(file.getFileName().toString());
                    if (!m.matches()) continue;
                    int rx = Integer.parseInt(m.group(1)), rz = Integer.parseInt(m.group(2));
                    try (InputStream in = Files.newInputStream(file)) {
                        if (in.readNBytes(header, 0, 4096) < 4096) continue;
                        ByteBuffer bb = ByteBuffer.wrap(header);
                        for (int idx = 0; idx < 1024; idx++) {
                            if (bb.getInt(idx * 4) != 0) coords.add(new ChunkCoord((rx << 5) | (idx & 31), (rz << 5) | ((idx >> 5) & 31)));
                        }
                    } catch (IOException ignored) {}
                }
            } catch (IOException ignored) {}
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

    @Override public CompletableFuture<OperationReport> execute(World world, StructureScope scope, MutationOp op, ExecutionStrategy strategy) {
        long startNs = System.nanoTime();
        List<ChunkCoord> targets = scope.chunks();
        if (targets.isEmpty()) return CompletableFuture.completedFuture(OperationReport.empty());
        AtomicInteger hotCount = new AtomicInteger(), coldCount = new AtomicInteger(), raceCount = new AtomicInteger(), skippedCount = new AtomicInteger();
        AtomicInteger remaining = new AtomicInteger(targets.size());
        CompletableFuture<OperationReport> done = new CompletableFuture<>();
        Runnable tickDone = () -> { if (remaining.decrementAndGet() == 0) done.complete(new OperationReport(targets.size(), hotCount.get(), coldCount.get(), raceCount.get(), skippedCount.get(), (System.nanoTime() - startNs) / 1_000_000L)); };

        try {
            Object serverLevel = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(serverLevel));
            StructureBox box = scope.boundingBox();
            long originKey = ChunkCoord.pack(box.minChunkX(), box.minChunkZ());
            Map<Long, List<ChunkCoord>> hotByRegion = new HashMap<>();
            List<ChunkCoord> coldChunks = new ArrayList<>();

            for (ChunkCoord cc : targets) {
                boolean isHot = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z()) != null;
                if (isHot) {
                    if (strategy == ExecutionStrategy.DISK_ONLY) { skippedCount.incrementAndGet(); tickDone.run(); }
                    else hotByRegion.computeIfAbsent(ChunkCoord.pack(cc.x() >> 4, cc.z() >> 4), k -> new ArrayList<>()).add(cc);
                } else {
                    if (strategy == ExecutionStrategy.MEMORY_ONLY) { skippedCount.incrementAndGet(); tickDone.run(); }
                    else if (op instanceof MutationOp.ResetVanilla) {
                        world.getChunkAtAsync(cc.x(), cc.z(), true).thenAccept(chunk ->
                            Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                try {
                                    Object holder = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                    Object ca = holder != null ? h.mhHolderCurrentChunk.invoke(holder) : null;
                                    if (ca != null) { applyHotOp(serverLevel, ca, cc.x(), cc.z(), scope, op); hotCount.incrementAndGet(); }
                                    else skippedCount.incrementAndGet();
                                } catch (Throwable t) { skippedCount.incrementAndGet(); } finally { tickDone.run(); }
                            })
                        );
                    } else coldChunks.add(cc);
                }
            }

            for (List<ChunkCoord> batch : hotByRegion.values()) {
                ChunkCoord rep = batch.get(0);
                Bukkit.getRegionScheduler().execute(plugin, world, rep.x(), rep.z(), () -> {
                    for (ChunkCoord cc : batch) {
                        boolean handled = false;
                        try {
                            Object holder = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = holder != null ? h.mhHolderCurrentChunk.invoke(holder) : null;
                            if (ca != null) { applyHotOp(serverLevel, ca, cc.x(), cc.z(), scope, op); hotCount.incrementAndGet(); handled = true; }
                            else if (strategy == ExecutionStrategy.HYBRID && !(op instanceof MutationOp.ResetVanilla)) {
                                BiConsumer<Object, Throwable> fb = (tag, err) -> {
                                    try {
                                        if (err == null && tag != null && applyColdOp(tag, cc.x(), cc.z(), originKey, box, op)) {
                                            h.mhScheduleSave.invoke(serverLevel, cc.x(), cc.z(), tag, h.regionTypeChunkData);
                                            if (cc.x() == box.minChunkX() && cc.z() == box.minChunkZ()) invalidateStructureCheckCache(serverLevel, originKey);
                                            coldCount.incrementAndGet();
                                        } else skippedCount.incrementAndGet();
                                    } catch (Throwable ignored) { skippedCount.incrementAndGet(); } finally { tickDone.run(); }
                                };
                                h.mhLoadDataAsync.invoke(serverLevel, cc.x(), cc.z(), h.regionTypeChunkData, fb, false);
                                continue;
                            } else if (op instanceof MutationOp.ResetVanilla) {
                                world.getChunkAtAsync(cc.x(), cc.z(), true).thenAccept(chunk ->
                                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                        try {
                                            Object h2 = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                            Object ca2 = h2 != null ? h.mhHolderCurrentChunk.invoke(h2) : null;
                                            if (ca2 != null) { applyHotOp(serverLevel, ca2, cc.x(), cc.z(), scope, op); hotCount.incrementAndGet(); }
                                            else skippedCount.incrementAndGet();
                                        } catch (Throwable ignored) { skippedCount.incrementAndGet(); } finally { tickDone.run(); }
                                    })
                                );
                                continue;
                            } else { skippedCount.incrementAndGet(); handled = true; }
                        } catch (Throwable t) { skippedCount.incrementAndGet(); handled = true; }
                        if (handled) tickDone.run();
                    }
                });
            }

            if (!coldChunks.isEmpty()) {
                Semaphore ioSem = new Semaphore(maxConcurrentColdIo);
                for (ChunkCoord cc : coldChunks) {
                    String fkey = world.getName() + ":" + cc.x() + ":" + cc.z();
                    inFlightCold.put(fkey, new InFlightCold(scope, op));
                    ioSem.acquireUninterruptibly();
                    try {
                        BiConsumer<Object, Throwable> cb = (tag, err) -> {
                            try {
                                if (err != null || tag == null) { inFlightCold.remove(fkey); skippedCount.incrementAndGet(); tickDone.run(); return; }
                                Object holderNow = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                                if (holderNow != null) {
                                    if (inFlightCold.remove(fkey) != null) {
                                        raceCount.incrementAndGet();
                                        Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                                            try { Object ca = h.mhHolderCurrentChunk.invoke(holderNow); if (ca != null) applyHotOp(serverLevel, ca, cc.x(), cc.z(), scope, op); }
                                            catch (Throwable ignored) {} finally { tickDone.run(); }
                                        });
                                    } else { raceCount.incrementAndGet(); tickDone.run(); }
                                    return;
                                }
                                if (applyColdOp(tag, cc.x(), cc.z(), originKey, box, op)) {
                                    h.mhScheduleSave.invoke(serverLevel, cc.x(), cc.z(), tag, h.regionTypeChunkData);
                                    if (cc.x() == box.minChunkX() && cc.z() == box.minChunkZ()) invalidateStructureCheckCache(serverLevel, originKey);
                                    coldCount.incrementAndGet();
                                } else skippedCount.incrementAndGet();
                                inFlightCold.remove(fkey); tickDone.run();
                            } catch (Throwable t) { inFlightCold.remove(fkey); skippedCount.incrementAndGet(); tickDone.run(); } finally { ioSem.release(); }
                        };
                        h.mhLoadDataAsync.invoke(serverLevel, cc.x(), cc.z(), h.regionTypeChunkData, cb, false);
                    } catch (Throwable t) { ioSem.release(); inFlightCold.remove(fkey); skippedCount.incrementAndGet(); tickDone.run(); }
                }
            }
        } catch (Throwable t) { done.completeExceptionally(t); }
        return done;
    }

    @Override public CompletableFuture<StructureSnapshot> exportSnapshot(World world, StructureScope scope) {
        Map<ChunkCoord, byte[]> out = new ConcurrentHashMap<>();
        List<ChunkCoord> chunks = scope.chunks();
        if (chunks.isEmpty()) return CompletableFuture.completedFuture(new StructureSnapshot(world.getName(), Map.of()));
        List<CompletableFuture<Void>> fs = new ArrayList<>(chunks.size());
        for (ChunkCoord cc : chunks) {
            CompletableFuture<Void> f = new CompletableFuture<>();
            fs.add(f);
            try {
                Object level = h.mhWorldHandle.invoke(world);
                Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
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
            } catch (Throwable t) { f.complete(null); }
        }
        return CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).thenApply(v -> new StructureSnapshot(world.getName(), out));
    }

    @Override public CompletableFuture<OperationReport> importSnapshot(World world, StructureSnapshot snapshot) {
        long t0 = System.nanoTime();
        if (snapshot == null || snapshot.isEmpty()) return CompletableFuture.completedFuture(OperationReport.empty());
        Map<ChunkCoord, byte[]> entries = snapshot.entries();
        AtomicInteger hot = new AtomicInteger(), cold = new AtomicInteger(), skipped = new AtomicInteger();
        List<CompletableFuture<Void>> fs = new ArrayList<>(entries.size());
        for (Map.Entry<ChunkCoord, byte[]> e : entries.entrySet()) {
            ChunkCoord cc = e.getKey(); byte[] data = e.getValue();
            CompletableFuture<Void> f = new CompletableFuture<>();
            fs.add(f);
            try {
                Object level = h.mhWorldHandle.invoke(world);
                Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
                if (h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z()) != null) {
                    Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                        try {
                            Object hNow = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                            Object ca = hNow != null ? h.mhHolderCurrentChunk.invoke(hNow) : null;
                            if (ca != null) { deserializeHot(level, ca, cc.x(), cc.z(), data); hot.incrementAndGet(); f.complete(null); }
                            else importColdSingle(level, cc, data, cold, skipped, f);
                        } catch (Throwable t) { skipped.incrementAndGet(); f.complete(null); }
                    });
                } else importColdSingle(level, cc, data, cold, skipped, f);
            } catch (Throwable t) { skipped.incrementAndGet(); f.complete(null); }
        }
        return CompletableFuture.allOf(fs.toArray(new CompletableFuture[0]))
                .thenApply(v -> new OperationReport(entries.size(), hot.get(), cold.get(), 0, skipped.get(), (System.nanoTime() - t0) / 1_000_000L));
    }

    @Override public CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> scan(World world, StructureScope scope) {
        Map<ChunkCoord, Set<NamespacedKey>> out = new ConcurrentHashMap<>();
        List<ChunkCoord> targets = scope.chunks();
        if (targets.isEmpty()) return CompletableFuture.completedFuture(out);
        AtomicInteger rem = new AtomicInteger(targets.size());
        CompletableFuture<Map<ChunkCoord, Set<NamespacedKey>>> cf = new CompletableFuture<>();
        try {
            Object level = h.mhWorldHandle.invoke(world);
            Object holderMgr = h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level));
            Object scanner = h.mhChunkSourceScanner.invoke(h.mhLevelChunkSource.invoke(level));
            for (ChunkCoord cc : targets) {
                Object holder = h.mhGetChunkHolder.invoke(holderMgr, cc.x(), cc.z());
                if (holder != null) {
                    Object ca = h.mhHolderCurrentChunk.invoke(holder);
                    if (ca != null) {
                        @SuppressWarnings("unchecked")
                        Map<Object, Object> refs = (Map<Object, Object>) h.mhChunkRefsField.invoke(ca);
                        Set<NamespacedKey> keys = new HashSet<>();
                        for (Object nmsStruct : refs.keySet()) {
                            NamespacedKey nk = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).getKey((Structure) h.mhNmsToBukkitStruct.invoke(nmsStruct));
                            if (nk != null) keys.add(nk);
                        }
                        if (!keys.isEmpty()) out.put(cc, keys);
                    }
                    if (rem.decrementAndGet() == 0) cf.complete(out);
                } else {
                    Object selector = h.ctorFieldSelector.newInstance(h.compoundTagType, "structures");
                    Object arr = Array.newInstance(h.ctorFieldSelector.getDeclaringClass(), 1);
                    Array.set(arr, 0, selector);
                    Object collector = h.ctorCollectFields.newInstance(arr);
                    @SuppressWarnings("unchecked")
                    CompletableFuture<Void> sf = (CompletableFuture<Void>) h.mScanChunk.invoke(scanner, h.ctorChunkPos.newInstance(cc.x(), cc.z()), collector);
                    sf.whenComplete((v, err) -> {
                        try {
                            Object res = h.mCollectFieldsResult.invoke(collector);
                            if (h.clsCompoundTag.isInstance(res)) {
                                Object st = h.mTagGet.invoke(res, "structures");
                                if (h.clsCompoundTag.isInstance(st)) {
                                    Object refs = h.mTagGet.invoke(st, "References");
                                    if (h.clsCompoundTag.isInstance(refs)) {
                                        @SuppressWarnings("unchecked")
                                        Set<String> allKeys = (Set<String>) refs.getClass().getMethod("keySet").invoke(refs);
                                        Set<NamespacedKey> parsed = new HashSet<>();
                                        for (String s : allKeys) { NamespacedKey nk = NamespacedKey.fromString(s); if (nk != null) parsed.add(nk); }
                                        if (!parsed.isEmpty()) out.put(cc, parsed);
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        finally { if (rem.decrementAndGet() == 0) cf.complete(out); }
                    });
                }
            }
        } catch (Throwable t) { cf.completeExceptionally(t); }
        return cf;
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
                    Object bp = h.ctorBlockPos.newInstance(x, y, z);
                    String mcCat = switch (category) {
                        case MONSTER -> "MONSTER"; case ANIMAL -> "CREATURE"; case AMBIENT -> "AMBIENT";
                        case AXOLOTL -> "AXOLOTLS"; case WATER_ANIMAL -> "WATER_CREATURE";
                        case WATER_AMBIENT -> "WATER_AMBIENT"; case WATER_UNDERGROUND_CREATURE -> "UNDERGROUND_WATER_CREATURE";
                        default -> "MISC";
                    };
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object mobCat = Enum.valueOf((Class<Enum>) h.clsMobCategory, mcCat);
                    Object weighted = h.getMobsAtUsesLevel
                            ? h.mGetMobsAt.invoke(gen, level, sm, mobCat, bp)
                            : h.mGetMobsAt.invoke(gen, h.mLevelGetBiome.invoke(level, bp), sm, mobCat, bp);
                    Collection<?> entries = (Collection<?>) weighted.getClass().getMethod("unwrap").invoke(weighted);
                    List<String> mobs = new ArrayList<>();
                    for (Object item : entries) {
                        Object sd = item;
                        try { sd = item.getClass().getMethod("value").invoke(item); } catch (NoSuchMethodException ignored) {}
                        Object et;
                        try { et = sd.getClass().getMethod("type").invoke(sd); }
                        catch (NoSuchMethodException e) { et = sd.getClass().getField("type").get(sd); }
                        mobs.add(et.toString());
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
                    Object st = h.mTagGet.invoke(root, "structures");
                    if (h.clsCompoundTag.isInstance(st)) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        h.mNbtWriteCompressed.invoke(null, st, baos);
                        out.put(cc, baos.toByteArray());
                    }
                }
            } catch (Throwable ignored) {} finally { f.complete(null); }
        };
        h.mhLoadDataAsync.invoke(level, cc.x(), cc.z(), h.regionTypeChunkData, cb, false);
    }

    private void importColdSingle(Object level, ChunkCoord cc, byte[] data, AtomicInteger cold, AtomicInteger skipped, CompletableFuture<Void> f) throws Throwable {
        BiConsumer<Object, Throwable> cb = (root, err) -> {
            try {
                if (err != null || root == null) { skipped.incrementAndGet(); return; }
                Object st = h.mNbtReadCompressed.invoke(null, new ByteArrayInputStream(data), h.mNbtUnlimited.invoke(null));
                h.mTagPut.invoke(root, "structures", st);
                h.mhScheduleSave.invoke(level, cc.x(), cc.z(), root, h.regionTypeChunkData);
                invalidateStructureCheckCache(level, cc.packed());
                cold.incrementAndGet();
            } catch (Throwable ignored) { skipped.incrementAndGet(); } finally { f.complete(null); }
        };
        h.mhLoadDataAsync.invoke(level, cc.x(), cc.z(), h.regionTypeChunkData, cb, false);
    }

    @SuppressWarnings("unchecked")
    private byte[] serializeHot(Object serverLevel, Object chunkAccess, int cx, int cz) throws Throwable {
        Object ctx = h.mCtxFromLevel.invoke(null, serverLevel), pos = h.ctorChunkPos.newInstance(cx, cz);
        Object root = h.ctorCompoundTag.newInstance(), stTag = h.ctorCompoundTag.newInstance(), rfTag = h.ctorCompoundTag.newInstance();
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) h.mhChunkStartsField.invoke(chunkAccess)).entrySet()) {
            NamespacedKey nk = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).getKey((Structure) h.mhNmsToBukkitStruct.invoke(e.getKey()));
            if (nk != null) h.mTagPut.invoke(stTag, nk.toString(), h.mStartCreateTag.invoke(e.getValue(), ctx, pos));
        }
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) h.mhChunkRefsField.invoke(chunkAccess)).entrySet()) {
            NamespacedKey nk = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).getKey((Structure) h.mhNmsToBukkitStruct.invoke(e.getKey()));
            if (nk == null) continue;
            Collection<Long> set = (Collection<Long>) e.getValue();
            long[] arr = new long[set.size()]; int i = 0; for (Long v : set) arr[i++] = v;
            h.mTagPutLongArray.invoke(rfTag, nk.toString(), arr);
        }
        h.mTagPut.invoke(root, "starts", stTag); h.mTagPut.invoke(root, "References", rfTag);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(); h.mNbtWriteCompressed.invoke(null, root, baos); return baos.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private void deserializeHot(Object serverLevel, Object chunkAccess, int cx, int cz, byte[] data) throws Throwable {
        Object root = h.mNbtReadCompressed.invoke(null, new ByteArrayInputStream(data), h.mNbtUnlimited.invoke(null));
        Object ctx = h.mCtxFromLevel.invoke(null, serverLevel); long seed = (long) h.mhLevelSeed.invoke(serverLevel);
        Map<Object, Object> starts = (Map<Object, Object>) h.mhChunkStartsField.invoke(chunkAccess);
        Map<Object, Object> refs = (Map<Object, Object>) h.mhChunkRefsField.invoke(chunkAccess);
        starts.clear(); refs.clear();
        Object stTag = h.mTagGet.invoke(root, "starts");
        if (h.clsCompoundTag.isInstance(stTag)) {
            for (String k : (Set<String>) stTag.getClass().getMethod("keySet").invoke(stTag)) {
                NamespacedKey nk = NamespacedKey.fromString(k);
                Structure b = nk != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).get(nk) : null;
                Object v = h.mTagGet.invoke(stTag, k);
                if (b != null && h.clsCompoundTag.isInstance(v)) { Object st = h.mStartLoadStatic.invoke(null, ctx, v, seed); if (st != null) starts.put(h.mhBukkitToNmsStruct.invoke(b), st); }
            }
        }
        Object rfTag = h.mTagGet.invoke(root, "References");
        if (h.clsCompoundTag.isInstance(rfTag)) {
            for (String k : (Set<String>) rfTag.getClass().getMethod("keySet").invoke(rfTag)) {
                NamespacedKey nk = NamespacedKey.fromString(k);
                Structure b = nk != null ? RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).get(nk) : null;
                Object v = h.mTagGet.invoke(rfTag, k);
                if (b != null && v != null) {
                    long[] arr = (long[]) v.getClass().getMethod("getAsLongArray").invoke(v);
                    Object ls = h.ctorLongOpenHashSet.newInstance(); Method mAdd = ls.getClass().getMethod("add", long.class);
                    for (long val : arr) mAdd.invoke(ls, val);
                    refs.put(h.mhBukkitToNmsStruct.invoke(b), ls);
                }
            }
        }
        Object sc = h.fStructureCheck.get(h.mhLevelStructMgr.invoke(serverLevel));
        h.mStructureCheckOnLoad.invoke(sc, h.ctorChunkPos.newInstance(cx, cz), starts);
        h.mhChunkMarkUnsaved.invoke(chunkAccess);
    }

    @SuppressWarnings("unchecked")
    private void applyHotOp(Object serverLevel, Object chunkAccess, int cx, int cz, StructureScope scope, MutationOp op) throws Throwable {
        Map<Object, Object> starts = (Map<Object, Object>) h.mhChunkStartsField.invoke(chunkAccess);
        Map<Object, Object> refs = (Map<Object, Object>) h.mhChunkRefsField.invoke(chunkAccess);
        StructureBox box = scope.boundingBox();
        switch (op) {
            case MutationOp.ResetVanilla rv -> {
                starts.clear(); refs.clear();
                Object cs = h.mhLevelChunkSource.invoke(serverLevel), ctx = h.mCtxFromLevel.invoke(null, serverLevel);
                h.mCreateStructures.invoke(h.mhChunkSourceGen.invoke(cs), h.mhLevelRegistryAccess.invoke(serverLevel), h.mhChunkSourceGenState.invoke(cs), h.mhLevelStructMgr.invoke(serverLevel), chunkAccess, h.mCtxTplMgr.invoke(ctx), h.mhLevelDimension.invoke(serverLevel));
            }
            case MutationOp.Inject inj -> putInPlace(starts, refs, resolveNms(inj.structureKey()), box, cx, cz);
            case MutationOp.Replace rep -> {
                if (rep.fromKey() != null) { Object o = resolveNms(rep.fromKey()); if (o != null) { starts.remove(o); refs.remove(o); } }
                else { starts.clear(); refs.clear(); }
                putInPlace(starts, refs, resolveNms(rep.toKey()), box, cx, cz);
            }
            case MutationOp.Remove rem -> {
                if (rem.structureKeyOrNull() != null) { Object o = resolveNms(rem.structureKeyOrNull()); if (o != null) { starts.remove(o); refs.remove(o); } }
                else { starts.clear(); refs.clear(); }
            }
        }
        Object sc = h.fStructureCheck.get(h.mhLevelStructMgr.invoke(serverLevel));
        h.mStructureCheckOnLoad.invoke(sc, h.ctorChunkPos.newInstance(cx, cz), starts);
        h.mhChunkMarkUnsaved.invoke(chunkAccess);
    }

    private boolean applyColdOp(Object rootTag, int cx, int cz, long originKey, StructureBox box, MutationOp op) throws Exception {
        Object structures = getOrCreateCompound(rootTag, "structures");
        Object starts = getOrCreateCompound(structures, "starts");
        Object refs = getOrCreateCompound(structures, "References");
        switch (op) {
            case MutationOp.Inject inj -> { putRawNbt(starts, refs, inj.structureKey().toString(), box, cx, cz, originKey); return true; }
            case MutationOp.Replace rep -> {
                if (rep.fromKey() != null) { h.mTagRemove.invoke(starts, rep.fromKey().toString()); h.mTagRemove.invoke(refs, rep.fromKey().toString()); }
                else { starts = h.ctorCompoundTag.newInstance(); refs = h.ctorCompoundTag.newInstance(); h.mTagPut.invoke(structures, "starts", starts); h.mTagPut.invoke(structures, "References", refs); }
                putRawNbt(starts, refs, rep.toKey().toString(), box, cx, cz, originKey); return true;
            }
            case MutationOp.Remove rem -> {
                if (rem.structureKeyOrNull() != null) { h.mTagRemove.invoke(starts, rem.structureKeyOrNull().toString()); h.mTagRemove.invoke(refs, rem.structureKeyOrNull().toString()); }
                else { h.mTagPut.invoke(structures, "starts", h.ctorCompoundTag.newInstance()); h.mTagPut.invoke(structures, "References", h.ctorCompoundTag.newInstance()); }
                return true;
            }
            default -> { return false; }
        }
    }

    @EventHandler public void onChunkLoad(ChunkLoadEvent event) {
        Chunk c = event.getChunk();
        InFlightCold pending = inFlightCold.remove(event.getWorld().getName() + ":" + c.getX() + ":" + c.getZ());
        if (pending != null) {
            try {
                Object level = h.mhWorldHandle.invoke(event.getWorld());
                Object holder = h.mhGetChunkHolder.invoke(h.mhGetHolderMgr.invoke(h.mhGetScheduler.invoke(level)), c.getX(), c.getZ());
                if (holder != null) { Object ca = h.mhHolderCurrentChunk.invoke(holder); if (ca != null) applyHotOp(level, ca, c.getX(), c.getZ(), pending.scope(), pending.op()); }
            } catch (Throwable ignored) {}
        }
    }

    private void putInPlace(Map<Object, Object> starts, Map<Object, Object> refs, Object nms, StructureBox box, int cx, int cz) throws Exception {
        if (nms == null) return;
        int ox = box.minChunkX(), oz = box.minChunkZ(); long ok = ChunkCoord.pack(ox, oz);
        if (cx == ox && cz == oz) starts.put(nms, buildSyntheticStart(nms, ox, oz, box));
        Object ls = refs.get(nms); if (ls == null) { ls = h.ctorLongOpenHashSet.newInstance(); refs.put(nms, ls); }
        ls.getClass().getMethod("add", long.class).invoke(ls, ok);
    }

    @SuppressWarnings("unchecked")
    private void putRawNbt(Object starts, Object refs, String keyStr, StructureBox b, int cx, int cz, long ok) throws Exception {
        if (cx == b.minChunkX() && cz == b.minChunkZ()) {
            Object piece = h.ctorCompoundTag.newInstance();
            h.mTagPutString.invoke(piece, "id", "minecraft:tesh"); h.mTagPutInt.invoke(piece, "GD", 0);
            h.mTagPutIntArray.invoke(piece, "BB", new int[]{b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()});
            h.mTagPutInt.invoke(piece, "O", 0); h.mTagPutInt.invoke(piece, "Width", Math.max(1, b.maxX() - b.minX() + 1));
            h.mTagPutInt.invoke(piece, "Height", Math.max(1, b.maxY() - b.minY() + 1)); h.mTagPutInt.invoke(piece, "Depth", Math.max(1, b.maxZ() - b.minZ() + 1));
            h.mTagPutInt.invoke(piece, "HPos", b.minY()); h.mTagPutBoolean.invoke(piece, "Witch", true); h.mTagPutBoolean.invoke(piece, "Cat", true);
            List<Object> children = (List<Object>) h.ctorListTag.newInstance(); children.add(piece);
            Object st = h.ctorCompoundTag.newInstance(); h.mTagPutString.invoke(st, "id", keyStr); h.mTagPutInt.invoke(st, "ChunkX", b.minChunkX());
            h.mTagPutInt.invoke(st, "ChunkZ", b.minChunkZ()); h.mTagPutInt.invoke(st, "references", 0); h.mTagPut.invoke(st, "Children", children);
            h.mTagPut.invoke(starts, keyStr, st);
        }
        h.mTagPutLongArray.invoke(refs, keyStr, new long[]{ok});
    }

    private Object resolveNms(NamespacedKey key) throws Throwable {
        Structure b = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).get(key);
        return b != null ? h.mhBukkitToNmsStruct.invoke(b) : null;
    }

    private Object buildSyntheticStart(Object nms, int ox, int oz, StructureBox b) throws Exception {
        Object tag = h.ctorCompoundTag.newInstance();
        h.mTagPutInt.invoke(tag, "GD", 0); h.mTagPutIntArray.invoke(tag, "BB", new int[]{b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()});
        h.mTagPutInt.invoke(tag, "O", 0); h.mTagPutInt.invoke(tag, "Width", Math.max(1, b.maxX() - b.minX() + 1));
        h.mTagPutInt.invoke(tag, "Height", Math.max(1, b.maxY() - b.minY() + 1)); h.mTagPutInt.invoke(tag, "Depth", Math.max(1, b.maxZ() - b.minZ() + 1));
        h.mTagPutInt.invoke(tag, "HPos", b.minY()); h.mTagPutBoolean.invoke(tag, "Witch", true); h.mTagPutBoolean.invoke(tag, "Cat", true);
        return h.ctorStructureStart.newInstance(nms, h.ctorChunkPos.newInstance(ox, oz), 0, h.ctorPiecesContainer.newInstance(List.of(h.ctorSwampHutPiece.newInstance(tag))));
    }

    private void invalidateStructureCheckCache(Object serverLevel, long chunkKey) {
        try {
            Object sc = h.fStructureCheck.get(h.mhLevelStructMgr.invoke(serverLevel));
            h.mSyncMapCompute.invoke(h.fLoadedChunksSafe.get(sc), chunkKey, (BiFunction<Long, Object, Object>) (k, v) -> null);
            if (h.fChunksWithoutStarts != null) { Object ns = h.fChunksWithoutStarts.get(sc); if (ns != null) synchronized (ns) { ns.getClass().getMethod("remove", long.class).invoke(ns, chunkKey); } }
        } catch (Throwable ignored) {}
    }

    private Object getOrCreateCompound(Object parent, String key) throws Exception {
        Object existing = h.mTagGet.invoke(parent, key);
        if (h.clsCompoundTag.isInstance(existing)) return existing;
        Object created = h.ctorCompoundTag.newInstance(); h.mTagPut.invoke(parent, key, created); return created;
    }
}
