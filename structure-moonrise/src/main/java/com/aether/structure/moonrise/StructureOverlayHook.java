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
 * Uses chunk-keyed spatial indexing, pre-built singleton result sets/maps, exact-typed
 * MethodHandles, owner isolation, and idempotent named-key replacement.
 */
public final class StructureOverlayHook {

    static final String GLOBAL_OWNER = "__global__";
    private static final long SYN_Z_MASK = ((long) Integer.MIN_VALUE) << 32;
    private static final int SPATIAL_INDEX_MAX_CHUNKS = 64;

    record AddRule(long id, String owner, String compositeKey, Object nmsStructure, Object structureStart,
                   StructureBox box, long syntheticKey, Object singletonKeySet, Map<Object, Object> singletonResultMap,
                   boolean indexed, boolean bukkitVisible) {
        boolean contains(int x, int y, int z) { return box == null || box.contains(x, y, z); }
        boolean intersectsChunk(int cx, int cz) { return box == null || (cx >= box.minChunkX() && cx <= box.maxChunkX() && cz >= box.minChunkZ() && cz <= box.maxChunkZ()); }
    }
    record HideRule(long id, String owner, String compositeKey, Object nmsStructure, StructureBox boxOrNull,
                    boolean indexed, boolean bukkitVisible) {
        boolean contains(int x, int y, int z) { return boxOrNull == null || boxOrNull.contains(x, y, z); }
        boolean intersectsChunk(int cx, int cz) { return boxOrNull == null || (cx >= boxOrNull.minChunkX() && cx <= boxOrNull.maxChunkX() && cz >= boxOrNull.minChunkZ() && cz <= boxOrNull.maxChunkZ()); }
    }

    // Spatial chunk-keyed indexes for bounded boxes (<= 64 chunks) + global fallback lists
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<AddRule>> addByChunk = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<HideRule>> hideByChunk = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<AddRule> globalAddRules = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<HideRule> globalHideRules = new CopyOnWriteArrayList<>();

    // Rule ID, owner, and named-key registries (never touched on hot query path!)
    private final ConcurrentHashMap<Long, AddRule> addById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, HideRule> hideById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AddRule> synKeyToRule = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Long>> ruleIdsByOwner = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> ruleIdByCompositeKey = new ConcurrentHashMap<>();
    private final Object namedKeyLock = new Object();

    private final AtomicLong nextRuleId = new AtomicLong(1);
    private final AtomicInteger nextSynSeq = new AtomicInteger(1);
    private final AtomicInteger activeAddCount = new AtomicInteger(0);
    private final AtomicInteger activeHideCount = new AtomicInteger(0);
    private final AtomicInteger bukkitVisibleCount = new AtomicInteger(0);
    private volatile boolean everEmittedSynKey = false;

    private final MethodHandle mhNewLongOpenHashSetExact;
    private final MethodHandle mhLongSetAddExact;
    private final MethodHandle mhLongSetIsEmptyExact;
    private final MethodHandle mhLongSetIteratorExact;
    private final MethodHandle mhLongIterHasNextExact;
    private final MethodHandle mhLongIterNextLongExact;
    private final MethodHandle mhBlockPosGetXExact, mhBlockPosGetYExact, mhBlockPosGetZExact;
    private final MethodHandle mhStartGetStructureExact;
    private final Object invalidStart;
    private final Object emptyLongSet;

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
        Object empty;
        try { empty = h.mhNewLongOpenHashSetExact.invokeExact(); } catch (Throwable t) { throw new RuntimeException(t); }
        this.emptyLongSet = empty;
    }

    static boolean isSyntheticKey(long k) {
        return (int) (k >>> 32) == Integer.MIN_VALUE;
    }

    static String normalizeOwner(String owner) {
        return (owner == null || owner.isBlank()) ? GLOBAL_OWNER : owner;
    }

    private static String buildCompositeKey(String owner, String ruleKey) {
        return (ruleKey == null || ruleKey.isBlank()) ? null : (owner + "\0" + ruleKey);
    }

    private Object buildSingletonKeySet(long synKey) {
        try {
            Object set = mhNewLongOpenHashSetExact.invokeExact();
            boolean ignored = (boolean) mhLongSetAddExact.invokeExact(set, synKey);
            return set;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    long addInjectRule(Object nmsStructure, Object start, StructureBox box, boolean bukkitVisible, String owner, String ruleKey) {
        String normOwner = normalizeOwner(owner);
        String cKey = buildCompositeKey(normOwner, ruleKey);
        if (cKey != null) {
            synchronized (namedKeyLock) {
                Long oldId = ruleIdByCompositeKey.remove(cKey);
                if (oldId != null) removeRuleById(oldId);
                return insertAddRule(normOwner, cKey, nmsStructure, start, box, bukkitVisible);
            }
        }
        return insertAddRule(normOwner, null, nmsStructure, start, box, bukkitVisible);
    }

    private long insertAddRule(String normOwner, String cKey, Object nmsStructure, Object start, StructureBox box, boolean bukkitVisible) {
        long id = nextRuleId.getAndIncrement();
        int seq = nextSynSeq.getAndIncrement();
        long synKey = SYN_Z_MASK | (seq & 0xFFFFFFFFL);
        Object singletonKeySet = buildSingletonKeySet(synKey);
        Map<Object, Object> singletonResultMap = Map.of(nmsStructure, singletonKeySet);
        boolean indexed = box != null && box.chunkCount() <= SPATIAL_INDEX_MAX_CHUNKS;
        AddRule r = new AddRule(id, normOwner, cKey, nmsStructure, start, box, synKey, singletonKeySet, singletonResultMap, indexed, bukkitVisible);

        synKeyToRule.put(synKey, r);
        everEmittedSynKey = true;
        addById.put(id, r);
        activeAddCount.incrementAndGet();
        if (bukkitVisible) bukkitVisibleCount.incrementAndGet();
        ruleIdsByOwner.computeIfAbsent(normOwner, k -> ConcurrentHashMap.newKeySet()).add(id);
        if (cKey != null) ruleIdByCompositeKey.put(cKey, id);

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

    long addHideRule(Object nmsStructure, StructureBox boxOrNull, boolean bukkitVisible, String owner, String ruleKey) {
        String normOwner = normalizeOwner(owner);
        String cKey = buildCompositeKey(normOwner, ruleKey);
        if (cKey != null) {
            synchronized (namedKeyLock) {
                Long oldId = ruleIdByCompositeKey.remove(cKey);
                if (oldId != null) removeRuleById(oldId);
                return insertHideRule(normOwner, cKey, nmsStructure, boxOrNull, bukkitVisible);
            }
        }
        return insertHideRule(normOwner, null, nmsStructure, boxOrNull, bukkitVisible);
    }

    private long insertHideRule(String normOwner, String cKey, Object nmsStructure, StructureBox boxOrNull, boolean bukkitVisible) {
        long id = nextRuleId.getAndIncrement();
        boolean indexed = boxOrNull != null && boxOrNull.chunkCount() <= SPATIAL_INDEX_MAX_CHUNKS;
        HideRule r = new HideRule(id, normOwner, cKey, nmsStructure, boxOrNull, indexed, bukkitVisible);

        hideById.put(id, r);
        activeHideCount.incrementAndGet();
        if (bukkitVisible) bukkitVisibleCount.incrementAndGet();
        ruleIdsByOwner.computeIfAbsent(normOwner, k -> ConcurrentHashMap.newKeySet()).add(id);
        if (cKey != null) ruleIdByCompositeKey.put(cKey, id);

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

    boolean removeRuleById(long id) {
        boolean removed = false;
        AddRule ar = addById.remove(id);
        if (ar != null) {
            removed = true;
            activeAddCount.decrementAndGet();
            if (ar.bukkitVisible()) bukkitVisibleCount.decrementAndGet();
            synKeyToRule.remove(ar.syntheticKey());
            if (ar.compositeKey() != null) ruleIdByCompositeKey.remove(ar.compositeKey(), id);
            Set<Long> ownSet = ruleIdsByOwner.get(ar.owner());
            if (ownSet != null) {
                ownSet.remove(id);
                if (ownSet.isEmpty()) ruleIdsByOwner.remove(ar.owner(), ownSet);
            }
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
            removed = true;
            activeHideCount.decrementAndGet();
            if (hr.bukkitVisible()) bukkitVisibleCount.decrementAndGet();
            if (hr.compositeKey() != null) ruleIdByCompositeKey.remove(hr.compositeKey(), id);
            Set<Long> ownSet = ruleIdsByOwner.get(hr.owner());
            if (ownSet != null) {
                ownSet.remove(id);
                if (ownSet.isEmpty()) ruleIdsByOwner.remove(hr.owner(), ownSet);
            }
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
        return removed;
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
            if (removeRuleById(id)) removed++;
        }
        return removed;
    }

    int removeByOwner(String owner, StructureBox boxOrNull) {
        String normOwner = normalizeOwner(owner);
        Set<Long> ids = ruleIdsByOwner.get(normOwner);
        if (ids == null || ids.isEmpty()) return 0;
        int removed = 0;
        for (Long id : new ArrayList<>(ids)) {
            AddRule ar = addById.get(id);
            if (ar != null) {
                if (boxesIntersect(ar.box(), boxOrNull) && removeRuleById(id)) removed++;
                continue;
            }
            HideRule hr = hideById.get(id);
            if (hr != null) {
                if (boxesIntersect(hr.boxOrNull(), boxOrNull) && removeRuleById(id)) removed++;
            }
        }
        return removed;
    }

    void clearAll() {
        for (Long id : new ArrayList<>(addById.keySet())) {
            removeRuleById(id);
        }
        for (Long id : new ArrayList<>(hideById.keySet())) {
            removeRuleById(id);
        }
    }

    private long maxMatchingHideId(Object nmsStructure, int x, int y, int z,
                                   List<HideRule> localHides, List<HideRule> globalHides) {
        long maxId = -1L;
        if (localHides != null) {
            for (int i = localHides.size() - 1; i >= 0; i--) {
                HideRule hr = localHides.get(i);
                if (hr.id() > maxId && hr.nmsStructure().equals(nmsStructure) && hr.contains(x, y, z)) {
                    maxId = hr.id();
                }
            }
        }
        if (globalHides != null) {
            for (int i = globalHides.size() - 1; i >= 0; i--) {
                HideRule hr = globalHides.get(i);
                if (hr.id() > maxId && hr.nmsStructure().equals(nmsStructure) && hr.contains(x, y, z)) {
                    maxId = hr.id();
                }
            }
        }
        return maxId;
    }

    // --- ASM Proxy Callbacks (hot path: zero owner/key map access!) ---

    /**
     * Proxy callback: merges overlay rules into the vanilla {@code getAllStructuresAt(BlockPos)} result.
     *
     * @param base     vanilla result map produced by the super implementation
     * @param blockPos {@code BlockPos} being queried
     * @return the vanilla map, or a merged copy when at least one overlay rule applies
     */
    public Map<Object, Object> onGetAllStructuresAt(Map<Object, Object> base, Object blockPos) {
        if (activeAddCount.get() <= 0 && activeHideCount.get() <= 0) return base;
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
        boolean anyAdd = activeAddCount.get() > 0;
        boolean anyHide = activeHideCount.get() > 0;
        if (!anyAdd && !anyHide) return base;

        long ck = ChunkCoord.pack(x >> 4, z >> 4);
        CopyOnWriteArrayList<AddRule> localAdds = anyAdd ? addByChunk.get(ck) : null;
        CopyOnWriteArrayList<HideRule> localHides = anyHide ? hideByChunk.get(ck) : null;
        boolean hasLocalAdd = localAdds != null && !localAdds.isEmpty();
        boolean hasGlobalAdd = anyAdd && !globalAddRules.isEmpty();
        boolean hasLocalHide = localHides != null && !localHides.isEmpty();
        boolean hasGlobalHide = anyHide && !globalHideRules.isEmpty();
        if (!hasLocalAdd && !hasGlobalAdd && !hasLocalHide && !hasGlobalHide) return base;

        try {
            Map<Object, Object> merged = null;
            if (!base.isEmpty()) {
                if (hasLocalHide) merged = applyHides(base, merged, localHides, x, y, z);
                if (hasGlobalHide) merged = applyHides(base, merged, globalHideRules, x, y, z);
            }
            if (hasLocalAdd || hasGlobalAdd) {
                merged = applyAddsNewestFirst(
                        base, merged,
                        hasLocalAdd ? localAdds : null,
                        hasGlobalAdd ? globalAddRules : null,
                        hasLocalHide ? localHides : null,
                        hasGlobalHide ? globalHideRules : null,
                        x, y, z);
            }
            return merged != null ? merged : base;
        } catch (Throwable t) { return base; }
    }

    private Map<Object, Object> applyHides(Map<Object, Object> base, Map<Object, Object> merged,
                                           List<HideRule> rules, int x, int y, int z) {
        for (int i = 0, n = rules.size(); i < n; i++) {
            HideRule hr = rules.get(i);
            if (hr.contains(x, y, z) && (merged != null ? merged.containsKey(hr.nmsStructure()) : base.containsKey(hr.nmsStructure()))) {
                if (merged == null) merged = new LinkedHashMap<>(base);
                merged.remove(hr.nmsStructure());
            }
        }
        return merged;
    }

    private Map<Object, Object> applyAddsNewestFirst(Map<Object, Object> base, Map<Object, Object> hiddenBase,
                                                     List<AddRule> localAdds, List<AddRule> globalAdds,
                                                     List<HideRule> localHides, List<HideRule> globalHides,
                                                     int x, int y, int z) throws Throwable {
        boolean checkHide = localHides != null || globalHides != null;
        AddRule firstMatch = null;
        List<AddRule> matching = null;

        if (localAdds != null) {
            for (int i = localAdds.size() - 1; i >= 0; i--) {
                AddRule ar = localAdds.get(i);
                if (ar.contains(x, y, z) && (!checkHide || maxMatchingHideId(ar.nmsStructure(), x, y, z, localHides, globalHides) < ar.id())) {
                    if (firstMatch == null) firstMatch = ar;
                    else {
                        if (matching == null) { matching = new ArrayList<>(4); matching.add(firstMatch); }
                        matching.add(ar);
                    }
                }
            }
        }
        if (globalAdds != null) {
            for (int i = globalAdds.size() - 1; i >= 0; i--) {
                AddRule ar = globalAdds.get(i);
                if (ar.contains(x, y, z) && (!checkHide || maxMatchingHideId(ar.nmsStructure(), x, y, z, localHides, globalHides) < ar.id())) {
                    if (firstMatch == null) firstMatch = ar;
                    else {
                        if (matching == null) { matching = new ArrayList<>(4); matching.add(firstMatch); }
                        matching.add(ar);
                    }
                }
            }
        }
        if (firstMatch == null) return hiddenBase;

        Map<Object, Object> src = (hiddenBase != null) ? hiddenBase : base;
        // Zero-allocation fast path: single matching rule and no vanilla structures at this position
        if (matching == null && src.isEmpty()) {
            return firstMatch.singletonResultMap();
        }

        if (matching != null && matching.size() > 1) {
            matching.sort((a, b) -> Long.compare(b.id(), a.id())); // newest rule ID first
        }

        int addCount = (matching != null) ? matching.size() : 1;
        Map<Object, Object> merged = new LinkedHashMap<>(src.size() + addCount);
        if (matching == null) {
            putRuleIntoMerged(merged, src, firstMatch);
        } else {
            for (int i = 0; i < addCount; i++) {
                putRuleIntoMerged(merged, src, matching.get(i));
            }
        }
        for (Map.Entry<Object, Object> e : src.entrySet()) {
            merged.putIfAbsent(e.getKey(), e.getValue());
        }
        return merged;
    }

    private void putRuleIntoMerged(Map<Object, Object> merged, Map<Object, Object> src, AddRule ar) throws Throwable {
        Object existing = merged.containsKey(ar.nmsStructure()) ? merged.get(ar.nmsStructure()) : src.get(ar.nmsStructure());
        if (existing == null || (boolean) mhLongSetIsEmptyExact.invokeExact(existing)) {
            merged.put(ar.nmsStructure(), ar.singletonKeySet());
            return;
        }
        Object copy = mhNewLongOpenHashSetExact.invokeExact();
        Object it = mhLongSetIteratorExact.invokeExact(existing);
        while ((boolean) mhLongIterHasNextExact.invokeExact(it)) {
            boolean ignored = (boolean) mhLongSetAddExact.invokeExact(copy, (long) mhLongIterNextLongExact.invokeExact(it));
        }
        boolean ignored = (boolean) mhLongSetAddExact.invokeExact(copy, ar.syntheticKey());
        merged.put(ar.nmsStructure(), copy);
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
            Object it1 = mhLongSetIteratorExact.invokeExact(longSet);
            boolean hasSyn = false;
            while ((boolean) mhLongIterHasNextExact.invokeExact(it1)) {
                if (isSyntheticKey((long) mhLongIterNextLongExact.invokeExact(it1))) {
                    hasSyn = true;
                    break;
                }
            }
            if (!hasSyn) return longSet;

            Object realOnly = null;
            Object it2 = mhLongSetIteratorExact.invokeExact(longSet);
            while ((boolean) mhLongIterHasNextExact.invokeExact(it2)) {
                long k = (long) mhLongIterNextLongExact.invokeExact(it2);
                if (isSyntheticKey(k)) {
                    AddRule syn = synKeyToRule.get(k);
                    if (syn != null && syn.nmsStructure().equals(nmsStructure)) {
                        consumer.accept(syn.structureStart());
                    }
                } else {
                    if (realOnly == null) realOnly = mhNewLongOpenHashSetExact.invokeExact();
                    boolean ignored = (boolean) mhLongSetAddExact.invokeExact(realOnly, k);
                }
            }
            return realOnly != null ? realOnly : emptyLongSet;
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
        if (activeAddCount.get() <= 0 && activeHideCount.get() <= 0) return baseStart;
        try {
            int x = (int) mhBlockPosGetXExact.invokeExact(blockPos);
            int y = (int) mhBlockPosGetYExact.invokeExact(blockPos);
            int z = (int) mhBlockPosGetZExact.invokeExact(blockPos);
            return onGetStructureAtCoords(baseStart, x, y, z, nmsStructure);
        } catch (Throwable ignored) { return baseStart; }
    }

    /**
     * Proxy callback: coordinate overload of {@link #onGetStructureAt} using O(1) chunk-keyed
     * spatial indexing and exact-typed handles.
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
        boolean anyAdd = activeAddCount.get() > 0;
        boolean anyHide = activeHideCount.get() > 0;
        if (!anyAdd && !anyHide) return baseStart;

        long ck = ChunkCoord.pack(x >> 4, z >> 4);
        AddRule bestAdd = null;
        if (anyAdd) {
            CopyOnWriteArrayList<AddRule> localAdds = addByChunk.get(ck);
            if (localAdds != null) {
                for (int i = localAdds.size() - 1; i >= 0; i--) {
                    AddRule ar = localAdds.get(i);
                    if ((bestAdd == null || ar.id() > bestAdd.id()) && ar.nmsStructure().equals(nmsStructure) && ar.contains(x, y, z)) {
                        bestAdd = ar;
                    }
                }
            }
            if (!globalAddRules.isEmpty()) {
                for (int i = globalAddRules.size() - 1; i >= 0; i--) {
                    AddRule ar = globalAddRules.get(i);
                    if ((bestAdd == null || ar.id() > bestAdd.id()) && ar.nmsStructure().equals(nmsStructure) && ar.contains(x, y, z)) {
                        bestAdd = ar;
                    }
                }
            }
        }
        long bestHideId = anyHide
                ? maxMatchingHideId(nmsStructure, x, y, z, hideByChunk.get(ck), globalHideRules.isEmpty() ? null : globalHideRules)
                : -1L;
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
