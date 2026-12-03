package com.aether.structure.moonrise;

import com.aether.structure.api.model.ChunkCoord;
import com.aether.structure.api.model.StructureBox;

import java.lang.invoke.MethodHandle;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * In-memory overlay hook invoked by the ASM-generated StructureManager proxy.
 * Uses chunk-keyed spatial indexing, exact-typed MethodHandles, and zero-allocation fast paths.
 */
public final class StructureOverlayHook {

    private static final long SYN_Z_MASK = ((long) Integer.MIN_VALUE) << 32;
    private static final int SPATIAL_INDEX_MAX_CHUNKS = 64;

    record AddRule(long id, Object nmsStructure, Object structureStart, StructureBox box, long syntheticKey, boolean indexed, boolean bukkitVisible) {
        boolean intersectsChunk(int cx, int cz) { return box == null || (cx >= box.minChunkX() && cx <= box.maxChunkX() && cz >= box.minChunkZ() && cz <= box.maxChunkZ()); }
        boolean contains(int x, int y, int z) { return box == null || box.contains(x, y, z); }
    }
    record HideRule(long id, Object nmsStructure, StructureBox boxOrNull, boolean indexed, boolean bukkitVisible) {
        boolean intersectsChunk(int cx, int cz) { return boxOrNull == null || (cx >= boxOrNull.minChunkX() && cx <= boxOrNull.maxChunkX() && cz >= boxOrNull.minChunkZ() && cz <= boxOrNull.maxChunkZ()); }
        boolean contains(int x, int y, int z) { return boxOrNull == null || boxOrNull.contains(x, y, z); }
    }

    // Spatial chunk-keyed indexes for bounded boxes (<= 64 chunks) + global fallback lists
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<AddRule>> addByChunk = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<HideRule>> hideByChunk = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<AddRule> globalAddRules = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<HideRule> globalHideRules = new CopyOnWriteArrayList<>();

    // Per-structure indexes for O(1) onGetStructureAt lookups
    private final ConcurrentHashMap<Object, CopyOnWriteArrayList<AddRule>> addByStruct = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, CopyOnWriteArrayList<HideRule>> hideByStruct = new ConcurrentHashMap<>();

    // Rule ID registry for O(1) revocation
    private final ConcurrentHashMap<Long, AddRule> addById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, HideRule> hideById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AddRule> synKeyToRule = new ConcurrentHashMap<>();

    private final AtomicLong nextRuleId = new AtomicLong(1);
    private final AtomicInteger nextSynSeq = new AtomicInteger(1);
    private volatile boolean everEmittedSynKey = false;
    private final AtomicInteger bukkitVisibleCount = new AtomicInteger(0);

    private final MethodHandle mhNewLongOpenHashSetExact;
    private final MethodHandle mhLongSetAddExact;
    private final MethodHandle mhLongSetIsEmptyExact;
    private final MethodHandle mhLongSetIteratorExact;
    private final MethodHandle mhLongIterHasNextExact;
    private final MethodHandle mhLongIterNextLongExact;
    private final MethodHandle mhBlockPosGetXExact, mhBlockPosGetYExact, mhBlockPosGetZExact;
    private final MethodHandle mhStartGetStructureExact;
    private final Object invalidStart;

    StructureOverlayHook(MoonriseHandles h) {
        this.mhNewLongOpenHashSetExact = h.mhNewLongOpenHashSetExact;
        this.mhLongSetAddExact = h.mhLongSetAddExact;
        this.mhLongSetIsEmptyExact = h.mhLongSetIsEmptyExact;
        this.mhLongSetIteratorExact = h.mhLongSetIteratorExact;
        this.mhLongIterHasNextExact = h.mhLongIterHasNextExact;
        this.mhLongIterNextLongExact = h.mhLongIterNextLongExact;
        this.mhBlockPosGetXExact = h.mhBlockPosGetXExact;
        this.mhBlockPosGetYExact = h.mhBlockPosGetYExact;
        this.mhBlockPosGetZExact = h.mhBlockPosGetZExact;
        this.mhStartGetStructureExact = h.mhStartGetStructureExact;
        this.invalidStart = h.invalidStart;
    }

    static boolean isSyntheticKey(long k) {
        return (int) (k >>> 32) == Integer.MIN_VALUE;
    }

    long addInjectRule(Object nmsStructure, Object start, StructureBox box, boolean bukkitVisible) {
        long id = nextRuleId.getAndIncrement();
        int seq = nextSynSeq.getAndIncrement();
        long synKey = SYN_Z_MASK | (seq & 0xFFFFFFFFL);
        boolean indexed = box != null && box.chunkCount() <= SPATIAL_INDEX_MAX_CHUNKS;
        AddRule r = new AddRule(id, nmsStructure, start, box, synKey, indexed, bukkitVisible);
        if (bukkitVisible) bukkitVisibleCount.incrementAndGet();

        synKeyToRule.put(synKey, r);
        everEmittedSynKey = true;
        addById.put(id, r);
        addByStruct.computeIfAbsent(nmsStructure, k -> new CopyOnWriteArrayList<>()).add(r);
        if (indexed) {
            for (int cx = box.minChunkX(); cx <= box.maxChunkX(); cx++) {
                for (int cz = box.minChunkZ(); cz <= box.maxChunkZ(); cz++) {
                    addByChunk.computeIfAbsent(ChunkCoord.pack(cx, cz), k -> new CopyOnWriteArrayList<>()).add(r);
                }
            }
        } else {
            globalAddRules.add(r);
        }
        return id;
    }

    long addHideRule(Object nmsStructure, StructureBox boxOrNull, boolean bukkitVisible) {
        long id = nextRuleId.getAndIncrement();
        boolean indexed = boxOrNull != null && boxOrNull.chunkCount() <= SPATIAL_INDEX_MAX_CHUNKS;
        HideRule r = new HideRule(id, nmsStructure, boxOrNull, indexed, bukkitVisible);
        if (bukkitVisible) bukkitVisibleCount.incrementAndGet();

        hideById.put(id, r);
        hideByStruct.computeIfAbsent(nmsStructure, k -> new CopyOnWriteArrayList<>()).add(r);
        if (indexed) {
            for (int cx = boxOrNull.minChunkX(); cx <= boxOrNull.maxChunkX(); cx++) {
                for (int cz = boxOrNull.minChunkZ(); cz <= boxOrNull.maxChunkZ(); cz++) {
                    hideByChunk.computeIfAbsent(ChunkCoord.pack(cx, cz), k -> new CopyOnWriteArrayList<>()).add(r);
                }
            }
        } else {
            globalHideRules.add(r);
        }
        return id;
    }

    void removeRuleById(long id) {
        AddRule ar = addById.remove(id);
        if (ar != null) {
            if (ar.bukkitVisible()) bukkitVisibleCount.decrementAndGet();
            synKeyToRule.remove(ar.syntheticKey());
            CopyOnWriteArrayList<AddRule> sList = addByStruct.get(ar.nmsStructure());
            if (sList != null) sList.remove(ar);
            if (ar.indexed()) {
                StructureBox b = ar.box();
                for (int cx = b.minChunkX(); cx <= b.maxChunkX(); cx++) {
                    for (int cz = b.minChunkZ(); cz <= b.maxChunkZ(); cz++) {
                        long ck = ChunkCoord.pack(cx, cz);
                        CopyOnWriteArrayList<AddRule> cList = addByChunk.get(ck);
                        if (cList != null) {
                            cList.remove(ar);
                            if (cList.isEmpty()) addByChunk.remove(ck, cList);
                        }
                    }
                }
            } else {
                globalAddRules.remove(ar);
            }
        }
        HideRule hr = hideById.remove(id);
        if (hr != null) {
            if (hr.bukkitVisible()) bukkitVisibleCount.decrementAndGet();
            CopyOnWriteArrayList<HideRule> sList = hideByStruct.get(hr.nmsStructure());
            if (sList != null) sList.remove(hr);
            if (hr.indexed()) {
                StructureBox b = hr.boxOrNull();
                for (int cx = b.minChunkX(); cx <= b.maxChunkX(); cx++) {
                    for (int cz = b.minChunkZ(); cz <= b.maxChunkZ(); cz++) {
                        long ck = ChunkCoord.pack(cx, cz);
                        CopyOnWriteArrayList<HideRule> cList = hideByChunk.get(ck);
                        if (cList != null) {
                            cList.remove(hr);
                            if (cList.isEmpty()) hideByChunk.remove(ck, cList);
                        }
                    }
                }
            } else {
                globalHideRules.remove(hr);
            }
        }
    }

    boolean isRuleActive(long id) {
        return addById.containsKey(id) || hideById.containsKey(id);
    }

    private static boolean boxesIntersect(StructureBox a, StructureBox b) {
        if (a == null || b == null) return true;
        return a.minX() <= b.maxX() && a.maxX() >= b.minX()
                && a.minY() <= b.maxY() && a.maxY() >= b.minY()
                && a.minZ() <= b.maxZ() && a.maxZ() >= b.minZ();
    }

    int removeRulesIntersecting(StructureBox boxOrNull) {
        List<Long> toRemove = new ArrayList<>();
        for (AddRule ar : addById.values()) {
            if (boxesIntersect(ar.box(), boxOrNull)) toRemove.add(ar.id());
        }
        for (HideRule hr : hideById.values()) {
            if (boxesIntersect(hr.boxOrNull(), boxOrNull)) toRemove.add(hr.id());
        }
        int removed = 0;
        for (Long id : toRemove) {
            boolean existed = addById.containsKey(id) || hideById.containsKey(id);
            removeRuleById(id);
            if (existed) removed++;
        }
        return removed;
    }

    void clearAll() {
        addById.clear();
        hideById.clear();
        addByChunk.clear();
        hideByChunk.clear();
        globalAddRules.clear();
        globalHideRules.clear();
        addByStruct.clear();
        hideByStruct.clear();
        synKeyToRule.clear();
        bukkitVisibleCount.set(0);
    }

    private long maxMatchingHideId(Object nmsStructure, int x, int y, int z) {
        CopyOnWriteArrayList<HideRule> list = hideByStruct.get(nmsStructure);
        if (list == null || list.isEmpty()) return -1L;
        long maxId = -1L;
        for (HideRule hr : list) {
            if (hr.contains(x, y, z) && hr.id() > maxId) maxId = hr.id();
        }
        return maxId;
    }

    // --- ASM Proxy Callbacks ---

    /**
     * Proxy callback: merges overlay rules into the vanilla {@code getAllStructuresAt(BlockPos)} result.
     *
     * @param base     vanilla result map produced by the super implementation
     * @param blockPos {@code BlockPos} being queried
     * @return the vanilla map, or a merged copy when at least one overlay rule applies
     */
    public Map<Object, Object> onGetAllStructuresAt(Map<Object, Object> base, Object blockPos) {
        if (addById.isEmpty() && hideById.isEmpty()) return base;
        try {
            int x = (int) mhBlockPosGetXExact.invokeExact(blockPos);
            int y = (int) mhBlockPosGetYExact.invokeExact(blockPos);
            int z = (int) mhBlockPosGetZExact.invokeExact(blockPos);
            return onGetAllStructuresAtCoords(base, x, y, z);
        } catch (Throwable t) { return base; }
    }

    /**
     * Proxy callback: coordinate overload of {@link #onGetAllStructuresAt}, consulting only the
     * chunk-keyed and global indexes for the queried position.
     *
     * @param base vanilla result map produced by the super implementation
     * @param x    block X
     * @param y    block Y
     * @param z    block Z
     * @return the vanilla map, or a merged copy when at least one overlay rule applies
     */
    public Map<Object, Object> onGetAllStructuresAtCoords(Map<Object, Object> base, int x, int y, int z) {
        if (addById.isEmpty() && hideById.isEmpty()) return base;
        long ck = ChunkCoord.pack(x >> 4, z >> 4);
        CopyOnWriteArrayList<AddRule> localAdds = addByChunk.get(ck);
        CopyOnWriteArrayList<HideRule> localHides = hideByChunk.get(ck);
        boolean hasLocalAdd = localAdds != null && !localAdds.isEmpty();
        boolean hasGlobalAdd = !globalAddRules.isEmpty();
        boolean hasLocalHide = localHides != null && !localHides.isEmpty();
        boolean hasGlobalHide = !globalHideRules.isEmpty();
        if (!hasLocalAdd && !hasGlobalAdd && !hasLocalHide && !hasGlobalHide) return base;

        try {
            Map<Object, Object> merged = null;
            if (!base.isEmpty()) {
                if (hasLocalHide) merged = applyHides(base, merged, localHides, x, y, z);
                if (hasGlobalHide) merged = applyHides(base, merged, globalHideRules, x, y, z);
            }
            if (hasLocalAdd) merged = applyAdds(base, merged, localAdds, x, y, z);
            if (hasGlobalAdd) merged = applyAdds(base, merged, globalAddRules, x, y, z);
            return merged != null ? merged : base;
        } catch (Throwable t) { return base; }
    }

    private Map<Object, Object> applyHides(Map<Object, Object> base, Map<Object, Object> merged,
                                           List<HideRule> rules, int x, int y, int z) {
        for (HideRule hr : rules) {
            if (hr.contains(x, y, z) && (merged != null ? merged.containsKey(hr.nmsStructure()) : base.containsKey(hr.nmsStructure()))) {
                if (merged == null) merged = new LinkedHashMap<>(base);
                merged.remove(hr.nmsStructure());
            }
        }
        return merged;
    }

    private Map<Object, Object> applyAdds(Map<Object, Object> base, Map<Object, Object> merged,
                                          List<AddRule> rules, int x, int y, int z) throws Throwable {
        for (AddRule ar : rules) {
            if (!ar.contains(x, y, z)) continue;
            if (maxMatchingHideId(ar.nmsStructure(), x, y, z) > ar.id()) continue;
            if (merged == null) merged = new LinkedHashMap<>(base);
            Object existing = merged.get(ar.nmsStructure());
            Object copy = mhNewLongOpenHashSetExact.invokeExact();
            if (existing != null && !(boolean) mhLongSetIsEmptyExact.invokeExact(existing)) {
                Object it = mhLongSetIteratorExact.invokeExact(existing);
                while ((boolean) mhLongIterHasNextExact.invokeExact(it)) {
                    boolean ignored = (boolean) mhLongSetAddExact.invokeExact(copy, (long) mhLongIterNextLongExact.invokeExact(it));
                }
            }
            boolean ignored = (boolean) mhLongSetAddExact.invokeExact(copy, ar.syntheticKey());
            merged.put(ar.nmsStructure(), copy);
        }
        return merged;
    }

    /**
     * Proxy callback: splits synthetic overlay keys out of a chunk's structure reference set.
     *
     * <p>Synthetic keys must never reach the vanilla implementation, so they are removed from the
     * returned set and the starts they stand for are emitted to {@code consumer} instead.</p>
     *
     * @param nmsStructure NMS structure whose starts are being collected
     * @param longSet      the chunk's packed reference keys, possibly containing synthetic entries
     * @param consumer     sink receiving synthetic {@code StructureStart} objects
     * @return a set without synthetic keys, or the original set when nothing was synthetic
     */
    public Object filterAndEmitOverlayStarts(Object nmsStructure, Object longSet, Consumer<Object> consumer) {
        if (!everEmittedSynKey) return longSet;
        try {
            if ((boolean) mhLongSetIsEmptyExact.invokeExact(longSet)) return longSet;
            // Pass 1: zero-allocation LongIterator check
            Object it1 = mhLongSetIteratorExact.invokeExact(longSet);
            boolean hasSyn = false;
            while ((boolean) mhLongIterHasNextExact.invokeExact(it1)) {
                if (isSyntheticKey((long) mhLongIterNextLongExact.invokeExact(it1))) {
                    hasSyn = true;
                    break;
                }
            }
            if (!hasSyn) return longSet;

            // Pass 2: split synthetic keys out without boxing
            Object realOnly = mhNewLongOpenHashSetExact.invokeExact();
            Object it2 = mhLongSetIteratorExact.invokeExact(longSet);
            while ((boolean) mhLongIterHasNextExact.invokeExact(it2)) {
                long k = (long) mhLongIterNextLongExact.invokeExact(it2);
                if (isSyntheticKey(k)) {
                    AddRule syn = synKeyToRule.get(k);
                    if (syn != null && syn.nmsStructure().equals(nmsStructure)) {
                        consumer.accept(syn.structureStart());
                    }
                } else {
                    boolean ignored = (boolean) mhLongSetAddExact.invokeExact(realOnly, k);
                }
            }
            return realOnly;
        } catch (Throwable t) { return longSet; }
    }

    /**
     * Proxy callback: resolves an injected or hidden structure start for one position.
     *
     * @param baseStart    vanilla {@code StructureStart} already resolved at this position
     * @param blockPos     {@code BlockPos} being queried
     * @param nmsStructure NMS structure being looked up
     * @return the injected start, {@code INVALID_START} when hidden, otherwise {@code baseStart}
     */
    public Object onGetStructureAt(Object baseStart, Object blockPos, Object nmsStructure) {
        CopyOnWriteArrayList<AddRule> adds = addByStruct.get(nmsStructure);
        CopyOnWriteArrayList<HideRule> hides = hideByStruct.get(nmsStructure);
        if ((adds == null || adds.isEmpty()) && (hides == null || hides.isEmpty())) return baseStart;
        try {
            int x = (int) mhBlockPosGetXExact.invokeExact(blockPos);
            int y = (int) mhBlockPosGetYExact.invokeExact(blockPos);
            int z = (int) mhBlockPosGetZExact.invokeExact(blockPos);
            return onGetStructureAtCoords(baseStart, x, y, z, nmsStructure);
        } catch (Throwable ignored) { return baseStart; }
    }

    /**
     * Proxy callback: coordinate overload of {@link #onGetStructureAt} using exact-typed handles.
     *
     * <p>The most recently registered rule wins: a newer add shadows an older hide and vice versa.</p>
     *
     * @param baseStart    vanilla {@code StructureStart} already resolved at this position
     * @param x            block X
     * @param y            block Y
     * @param z            block Z
     * @param nmsStructure NMS structure being looked up
     * @return the injected start, {@code INVALID_START} when hidden, otherwise {@code baseStart}
     */
    public Object onGetStructureAtCoords(Object baseStart, int x, int y, int z, Object nmsStructure) {
        CopyOnWriteArrayList<AddRule> adds = addByStruct.get(nmsStructure);
        CopyOnWriteArrayList<HideRule> hides = hideByStruct.get(nmsStructure);
        if ((adds == null || adds.isEmpty()) && (hides == null || hides.isEmpty())) return baseStart;

        AddRule bestAdd = null;
        if (adds != null) {
            for (AddRule ar : adds) {
                if (ar.contains(x, y, z) && (bestAdd == null || ar.id() > bestAdd.id())) bestAdd = ar;
            }
        }
        long bestHideId = -1L;
        if (hides != null) {
            for (HideRule hr : hides) {
                if (hr.contains(x, y, z) && hr.id() > bestHideId) bestHideId = hr.id();
            }
        }
        if (bestAdd != null && bestAdd.id() > bestHideId) return bestAdd.structureStart();
        if (bestHideId > 0) return invalidStart;
        return baseStart;
    }

    /**
     * Proxy callback: applies overlay rules to {@code StructureManager#startsForStructure}, which backs
     * Paper's {@code Chunk#getStructures()} and {@code World#getStructures(...)} queries.
     *
     * <p>Only rules registered with {@code visibleToBukkitApi} take part; all other rules stay invisible
     * to Bukkit queries. Hidden structures are filtered out and injected ones appended when the supplied
     * predicate accepts them.</p>
     *
     * <p>Fast path: returns {@code base} untouched when no Bukkit-visible rule exists at all.</p>
     *
     * @param base      vanilla start list for this chunk
     * @param cx        chunk X
     * @param cz        chunk Z
     * @param predicate vanilla predicate a start must satisfy to be listed
     * @return the vanilla list, or a filtered and extended copy when a visible rule applies
     */
    public List<Object> onStartsForStructure(List<Object> base, int cx, int cz, Predicate<Object> predicate) {
        if (bukkitVisibleCount.get() <= 0) return base;
        long ck = ChunkCoord.pack(cx, cz);
        CopyOnWriteArrayList<AddRule> localAdds = addByChunk.get(ck);
        CopyOnWriteArrayList<HideRule> localHides = hideByChunk.get(ck);
        boolean hasLocalAdd = localAdds != null && !localAdds.isEmpty();
        boolean hasGlobalAdd = !globalAddRules.isEmpty();
        boolean hasLocalHide = localHides != null && !localHides.isEmpty();
        boolean hasGlobalHide = !globalHideRules.isEmpty();
        if (!hasLocalAdd && !hasGlobalAdd && !hasLocalHide && !hasGlobalHide) return base;

        List<Object> out = null;
        if (!base.isEmpty() && (hasLocalHide || hasGlobalHide)) {
            for (Object st : base) {
                Object nmsStruct;
                try { nmsStruct = mhStartGetStructureExact.invokeExact(st); } catch (Throwable t) { continue; }
                if (isHiddenForChunk(nmsStruct, cx, cz, localHides, globalHideRules)) {
                    if (out == null) {
                        out = new ArrayList<>(base.size());
                        for (Object prev : base) {
                            if (prev == st) break;
                            out.add(prev);
                        }
                    }
                } else if (out != null) {
                    out.add(st);
                }
            }
        }

        if (hasLocalAdd) out = appendVisibleStarts(base, out, localAdds, cx, cz, predicate, localHides, globalHideRules);
        if (hasGlobalAdd) out = appendVisibleStarts(base, out, globalAddRules, cx, cz, predicate, localHides, globalHideRules);
        return out != null ? out : base;
    }

    private boolean isHiddenForChunk(Object nmsStruct, int cx, int cz, List<HideRule> localHides, List<HideRule> globalHides) {
        if (localHides != null) {
            for (HideRule hr : localHides) {
                if (hr.bukkitVisible() && hr.nmsStructure().equals(nmsStruct) && hr.intersectsChunk(cx, cz)) return true;
            }
        }
        for (HideRule hr : globalHides) {
            if (hr.bukkitVisible() && hr.nmsStructure().equals(nmsStruct) && hr.intersectsChunk(cx, cz)) return true;
        }
        return false;
    }

    private long maxBukkitHideIdForChunk(Object nmsStruct, int cx, int cz, List<HideRule> localHides, List<HideRule> globalHides) {
        long maxId = -1L;
        if (localHides != null) {
            for (HideRule hr : localHides) {
                if (hr.bukkitVisible() && hr.nmsStructure().equals(nmsStruct) && hr.intersectsChunk(cx, cz) && hr.id() > maxId) maxId = hr.id();
            }
        }
        for (HideRule hr : globalHides) {
            if (hr.bukkitVisible() && hr.nmsStructure().equals(nmsStruct) && hr.intersectsChunk(cx, cz) && hr.id() > maxId) maxId = hr.id();
        }
        return maxId;
    }

    private List<Object> appendVisibleStarts(List<Object> base, List<Object> out, List<AddRule> adds, int cx, int cz,
                                             Predicate<Object> predicate, List<HideRule> localHides, List<HideRule> globalHides) {
        for (AddRule ar : adds) {
            if (!ar.bukkitVisible() || !ar.intersectsChunk(cx, cz)) continue;
            if (predicate != null && !predicate.test(ar.nmsStructure())) continue;
            if (maxBukkitHideIdForChunk(ar.nmsStructure(), cx, cz, localHides, globalHides) > ar.id()) continue;
            if (out == null) out = new ArrayList<>(base);
            out.add(ar.structureStart());
        }
        return out;
    }
}
