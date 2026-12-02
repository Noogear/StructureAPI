package com.aether.structure.moonrise;

import com.aether.structure.api.model.StructureBox;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Package-private in-memory overlay hook invoked by the ASM-generated StructureManager proxy.
 * Supports local 3D box inject, local 3D box hide, global hide, and atomic O(1) removal by handle ID.
 */
public final class StructureOverlayHook {

    record AddRule(long id, Object nmsStructure, Object structureStart, StructureBox box, long syntheticKey) {}
    record HideRule(long id, Object nmsStructure, StructureBox boxOrNull) {
        boolean matches(Object s, int x, int y, int z) {
            return nmsStructure.equals(s) && (boxOrNull == null || boxOrNull.contains(x, y, z));
        }
    }

    private final List<AddRule> addRules = new CopyOnWriteArrayList<>();
    private final List<HideRule> hideRules = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<Long, AddRule> synKeyToRule = new ConcurrentHashMap<>();
    private final AtomicLong nextRuleId = new AtomicLong(1);
    private final AtomicLong nextSynKey = new AtomicLong(-9_000_000_000_000L);

    private final java.lang.reflect.Constructor<?> ctorLongOpenHashSet;
    private final java.lang.reflect.Method mLongSetAdd;
    private final java.lang.reflect.Method mBlockPosGetX, mBlockPosGetY, mBlockPosGetZ;
    private final Object invalidStart;

    StructureOverlayHook() throws Exception {
        Class<?> clsLongSet = Class.forName("it.unimi.dsi.fastutil.longs.LongOpenHashSet");
        this.ctorLongOpenHashSet = clsLongSet.getConstructor();
        this.mLongSetAdd = clsLongSet.getMethod("add", long.class);
        Class<?> clsBP = Class.forName("net.minecraft.core.BlockPos");
        this.mBlockPosGetX = clsBP.getMethod("getX");
        this.mBlockPosGetY = clsBP.getMethod("getY");
        this.mBlockPosGetZ = clsBP.getMethod("getZ");
        this.invalidStart = Class.forName("net.minecraft.world.level.levelgen.structure.StructureStart")
                .getField("INVALID_START").get(null);
    }

    long addInjectRule(Object nmsStructure, Object start, StructureBox box) {
        long id = nextRuleId.getAndIncrement();
        long synKey = nextSynKey.decrementAndGet();
        AddRule r = new AddRule(id, nmsStructure, start, box, synKey);
        synKeyToRule.put(synKey, r);
        addRules.add(r);
        return id;
    }

    long addHideRule(Object nmsStructure, StructureBox boxOrNull) {
        long id = nextRuleId.getAndIncrement();
        hideRules.add(new HideRule(id, nmsStructure, boxOrNull));
        return id;
    }

    void removeRuleById(long id) {
        addRules.removeIf(r -> {
            if (r.id() == id) { synKeyToRule.remove(r.syntheticKey()); return true; }
            return false;
        });
        hideRules.removeIf(r -> r.id() == id);
    }

    void clearAll() {
        addRules.clear();
        hideRules.clear();
        synKeyToRule.clear();
    }

    // --- ASM Proxy Callbacks (public so ASM-generated subclass can invoke cleanly) ---

    /**
     * Proxy callback: merges overlay rules into the vanilla {@code getAllStructuresAt(BlockPos)} result.
     *
     * @param base     vanilla result map from the super implementation
     * @param blockPos {@code BlockPos} being queried
     * @return the vanilla map, or a merged copy when any overlay rule applies
     */
    public Map<Object, Object> onGetAllStructuresAt(Map<Object, Object> base, Object blockPos) {
        if (addRules.isEmpty() && hideRules.isEmpty()) return base;
        try {
            return mergeAt(base, (int) mBlockPosGetX.invoke(blockPos), (int) mBlockPosGetY.invoke(blockPos), (int) mBlockPosGetZ.invoke(blockPos));
        } catch (Throwable t) { return base; }
    }

    /**
     * Proxy callback: same as {@link #onGetAllStructuresAt} for builds exposing int-coordinate overloads.
     *
     * @param base vanilla result map from the super implementation
     * @param x    block X
     * @param y    block Y
     * @param z    block Z
     * @return the vanilla map, or a merged copy when any overlay rule applies
     */
    public Map<Object, Object> onGetAllStructuresAtCoords(Map<Object, Object> base, int x, int y, int z) {
        if (addRules.isEmpty() && hideRules.isEmpty()) return base;
        try { return mergeAt(base, x, y, z); } catch (Throwable t) { return base; }
    }

    @SuppressWarnings("unchecked")
    private Map<Object, Object> mergeAt(Map<Object, Object> base, int x, int y, int z) throws Exception {
        Map<Object, Object> merged = null;
        if (!hideRules.isEmpty() && !base.isEmpty()) {
            for (HideRule hr : hideRules) {
                if (hr.boxOrNull() == null || hr.boxOrNull().contains(x, y, z)) {
                    if (base.containsKey(hr.nmsStructure())) {
                        if (merged == null) merged = new HashMap<>(base);
                        merged.remove(hr.nmsStructure());
                    }
                }
            }
        }
        for (AddRule ar : addRules) {
            if (ar.box() != null && !ar.box().contains(x, y, z)) continue;
            if (merged == null) merged = new HashMap<>(base);
            Object existing = merged.get(ar.nmsStructure());
            Object copy = ctorLongOpenHashSet.newInstance();
            if (existing != null) {
                for (Long v : (Collection<Long>) existing) mLongSetAdd.invoke(copy, v.longValue());
            }
            mLongSetAdd.invoke(copy, ar.syntheticKey());
            merged.put(ar.nmsStructure(), copy);
        }
        return merged != null ? merged : base;
    }

    /**
     * Proxy callback: splits synthetic overlay keys out of a chunk's structure reference set.
     *
     * <p>Synthetic keys never reach the vanilla implementation; the starts they stand for are
     * emitted to {@code consumer} instead, while real keys are copied into a filtered set.</p>
     *
     * @param nmsStructure NMS structure whose starts are being collected
     * @param longSet      the chunk's packed reference keys, possibly containing synthetic entries
     * @param consumer     sink receiving the synthetic {@code StructureStart} objects
     * @return a set without synthetic keys, or the original set when nothing was synthetic
     */
    @SuppressWarnings("unchecked")
    public Object filterAndEmitOverlayStarts(Object nmsStructure, Object longSet, Consumer<Object> consumer) {
        if (synKeyToRule.isEmpty()) return longSet;
        try {
            Object realOnly = ctorLongOpenHashSet.newInstance();
            boolean hadSyn = false;
            for (Long keyObj : (Collection<Long>) longSet) {
                long k = keyObj.longValue();
                AddRule syn = synKeyToRule.get(k);
                if (syn != null) {
                    hadSyn = true;
                    if (syn.nmsStructure().equals(nmsStructure)) consumer.accept(syn.structureStart());
                } else {
                    mLongSetAdd.invoke(realOnly, k);
                }
            }
            return hadSyn ? realOnly : longSet;
        } catch (Throwable t) { return longSet; }
    }

    /**
     * Proxy callback: resolves an injected or hidden structure start for one position.
     *
     * @param baseStart   vanilla {@code StructureStart} that was already resolved
     * @param blockPos     {@code BlockPos} being queried
     * @param nmsStructure NMS structure being looked up
     * @return the injected start, {@code INVALID_START} when hidden, otherwise {@code baseStart}
     */
    public Object onGetStructureAt(Object baseStart, Object blockPos, Object nmsStructure) {
        if (addRules.isEmpty() && hideRules.isEmpty()) return baseStart;
        try {
            int x = (int) mBlockPosGetX.invoke(blockPos);
            int y = (int) mBlockPosGetY.invoke(blockPos);
            int z = (int) mBlockPosGetZ.invoke(blockPos);
            for (AddRule ar : addRules) {
                if (ar.nmsStructure().equals(nmsStructure) && (ar.box() == null || ar.box().contains(x, y, z))) return ar.structureStart();
            }
            for (HideRule hr : hideRules) {
                if (hr.matches(nmsStructure, x, y, z)) return invalidStart;
            }
        } catch (Throwable ignored) {}
        return baseStart;
    }
}
