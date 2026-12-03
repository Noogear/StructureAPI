package com.aether.structure.moonrise;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.entity.SpawnCategory;
import org.bukkit.generator.structure.Structure;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Package-private startup-cached MethodHandle & reflection bindings for Paper & Folia (1.21.4 - 26.3). */
final class MoonriseHandles {

    final boolean isFolia;
    final boolean isLegacyPaperIo;

    final MethodHandle mhWorldHandle;
    final MethodHandle mhGetScheduler;
    final MethodHandle mhGetHolderMgr;
    final MethodHandle mhGetChunkHolder;
    final MethodHandle mhHolderCurrentChunk;
    final MethodHandle mhChunkStartsField;
    final MethodHandle mhChunkRefsField;
    final MethodHandle mhChunkPdcField;
    final MethodHandle mhChunkMarkUnsaved;
    final MethodHandle mhBukkitToNmsStruct;
    final MethodHandle mhNmsToBukkitStruct;
    final MethodHandle mhLevelStructMgr;
    final MethodHandle mhLevelSeed;
    final MethodHandle mhLevelChunkSource;
    final MethodHandle mhChunkSourceGen;
    final MethodHandle mhChunkSourceGenState;
    final MethodHandle mhChunkSourceScanner;
    final MethodHandle mhLevelRegistryAccess;
    final MethodHandle mhLevelDimension;

    final MethodHandle mhLoadDataAsync;
    final MethodHandle mhScheduleSave;
    final MethodHandle mhGetPendingWrite;
    final Object regionTypeChunkData;

    final MethodHandle mhNewChunkPos;
    final MethodHandle mhNewBlockPos;
    final MethodHandle mhNewCompoundTag;
    final MethodHandle mhNewListTag;
    final MethodHandle mhNewSwampHutPiece;
    final MethodHandle mhNewPiecesContainer;
    final MethodHandle mhNewStructureStart;

    // Exact-typed fastutil LongSet / LongIterator handles (zero-boxing, JIT-inlinable invokeExact)
    final MethodHandle mhNewLongOpenHashSetExact; // ()Object
    final MethodHandle mhLongSetAddExact;         // (Object, long)boolean
    final MethodHandle mhLongSetIsEmptyExact;     // (Object)boolean
    final MethodHandle mhLongSetIteratorExact;    // (Object)Object
    final MethodHandle mhLongIterHasNextExact;    // (Object)boolean
    final MethodHandle mhLongIterNextLongExact;   // (Object)long
    final MethodHandle mhLongSetToArray;
    final MethodHandle mhLongSetRemove;
    final MethodHandle mhLongArrayTagGet;

    final Class<?> clsCompoundTag;
    final Class<?> clsByteArrayTag;
    final Class<?> clsLongArrayTag;
    final Class<?> clsMobCategory;
    final Class<?> clsFieldSelector;

    final MethodHandle mhTagGet;
    final MethodHandle mhTagPut;
    final MethodHandle mhTagPutString;
    final MethodHandle mhTagPutInt;
    final MethodHandle mhTagPutIntArray;
    final MethodHandle mhTagPutLongArray;
    final MethodHandle mhTagPutByteArray;
    final MethodHandle mhTagPutBoolean;
    final MethodHandle mhTagRemove;
    final MethodHandle mhTagKeySet;
    final MethodHandle mhByteArrayGetBytes;

    final MethodHandle mhStartCreateTag;
    final MethodHandle mhStartLoadStatic;
    final MethodHandle mhCtxFromLevel;
    final MethodHandle mhCtxTplMgr;
    final MethodHandle mhNbtWriteCompressed;
    final MethodHandle mhNbtReadCompressed;
    final MethodHandle mhNbtUnlimited;
    final MethodHandle mhCreateStructures;
    final boolean createStructuresHasDimension;
    final MethodHandle mhGetMobsAt;
    final MethodHandle mhLevelGetBiome;
    final boolean getMobsAtUsesLevel;

    final Field fStructureCheck, fLoadedChunksSafe, fChunksWithoutStarts;
    final MethodHandle mhStructureCheckOnLoad;
    final MethodHandle mhSyncMapCompute;

    final MethodHandle mhScanChunk;
    final MethodHandle mhNewCollectFields;
    final Object structuresFieldSelectorArray;
    final MethodHandle mhCollectFieldsResult;

    final MethodHandle mhWeightedUnwrap;
    final EnumMap<SpawnCategory, Object> mobCategoryMap = new EnumMap<>(SpawnCategory.class);

    // Lazily cached MethodHandles for queryNaturalSpawns item extraction (zero per-call getMethod)
    volatile MethodHandle mhWeightedItemValue; // (Object)Object or null if item is already SpawnerData
    volatile boolean weightedItemResolved = false;
    volatile MethodHandle mhSpawnerDataType;   // (Object)Object

    // Hot-path caches for structure registry resolution
    final Registry<Structure> structureRegistry;
    final ConcurrentHashMap<NamespacedKey, Object> nmsByKey = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Object, NamespacedKey> keyByNms = new ConcurrentHashMap<>();

    // Cached MethodHandles for overlay hook
    final MethodHandle mhBlockPosGetXExact, mhBlockPosGetYExact, mhBlockPosGetZExact;
    final MethodHandle mhStartGetStructureExact;
    final Object invalidStart;

    MoonriseHandles() throws Exception {
        boolean folia = false;
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            folia = true;
        } catch (ClassNotFoundException ignored) {}
        this.isFolia = folia;

        MethodHandles.Lookup lookup = MethodHandles.lookup();

        Class<?> clsCraftWorld = Class.forName("org.bukkit.craftbukkit.CraftWorld");
        Class<?> clsCraftStruct = Class.forName("org.bukkit.craftbukkit.generator.structure.CraftStructure");
        Class<?> clsServerLevel = Class.forName("net.minecraft.server.level.ServerLevel");
        Class<?> clsScheduler, clsHolderMgr, clsNewHolder;
        try {
            clsScheduler = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler");
            clsHolderMgr = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager");
            clsNewHolder = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder");
        } catch (ClassNotFoundException e) {
            clsScheduler = Class.forName("io.papermc.paper.chunk.system.scheduling.ChunkTaskScheduler");
            clsHolderMgr = Class.forName("io.papermc.paper.chunk.system.scheduling.ChunkHolderManager");
            clsNewHolder = Class.forName("io.papermc.paper.chunk.system.scheduling.NewChunkHolder");
        }
        Class<?> clsChunkAccess = Class.forName("net.minecraft.world.level.chunk.ChunkAccess");
        Class<?> clsStructure = Class.forName("net.minecraft.world.level.levelgen.structure.Structure");
        Class<?> clsStructureStart = Class.forName("net.minecraft.world.level.levelgen.structure.StructureStart");
        Class<?> clsPiecesContainer = Class.forName("net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer");
        Class<?> clsSwampHutPiece = Class.forName("net.minecraft.world.level.levelgen.structure.structures.SwampHutPiece");
        Class<?> clsChunkPos = Class.forName("net.minecraft.world.level.ChunkPos");
        Class<?> clsBlockPos = Class.forName("net.minecraft.core.BlockPos");
        Class<?> clsServerChunkCache = Class.forName("net.minecraft.server.level.ServerChunkCache");
        Class<?> clsRegionIO, clsRegionType;
        try {
            clsRegionIO = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO");
            clsRegionType = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO$RegionFileType");
        } catch (ClassNotFoundException e1) {
            try {
                clsRegionIO = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.RegionFileIOThread");
                clsRegionType = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.RegionFileIOThread$RegionFileType");
            } catch (ClassNotFoundException e2) {
                clsRegionIO = Class.forName("io.papermc.paper.chunk.system.io.RegionFileIOThread");
                clsRegionType = Class.forName("io.papermc.paper.chunk.system.io.RegionFileIOThread$RegionFileType");
            }
        }
        this.isLegacyPaperIo = clsRegionIO.getName().startsWith("io.papermc.");
        this.clsCompoundTag = Class.forName("net.minecraft.nbt.CompoundTag");
        this.clsByteArrayTag = Class.forName("net.minecraft.nbt.ByteArrayTag");
        this.clsLongArrayTag = Class.forName("net.minecraft.nbt.LongArrayTag");
        Class<?> clsTag = Class.forName("net.minecraft.nbt.Tag");
        Class<?> clsListTag = Class.forName("net.minecraft.nbt.ListTag");
        this.clsMobCategory = Class.forName("net.minecraft.world.entity.MobCategory");
        Class<?> clsLongOpenHashSet = Class.forName("it.unimi.dsi.fastutil.longs.LongOpenHashSet");
        Class<?> clsLongSet = Class.forName("it.unimi.dsi.fastutil.longs.LongSet");
        Class<?> clsLongIter = Class.forName("it.unimi.dsi.fastutil.longs.LongIterator");

        this.mhWorldHandle = lookup.unreflect(clsCraftWorld.getMethod("getHandle"));
        MethodHandle tmpGetSched;
        try { tmpGetSched = lookup.unreflect(clsServerLevel.getMethod("moonrise$getChunkTaskScheduler")); }
        catch (NoSuchMethodException e) { tmpGetSched = lookup.unreflectGetter(clsServerLevel.getField("chunkTaskScheduler")); }
        this.mhGetScheduler = tmpGetSched;
        this.mhGetHolderMgr = lookup.unreflectGetter(clsScheduler.getField("chunkHolderManager"));
        this.mhGetChunkHolder = lookup.unreflect(clsHolderMgr.getMethod("getChunkHolder", int.class, int.class));
        this.mhHolderCurrentChunk = lookup.unreflect(clsNewHolder.getMethod("getCurrentChunk"));

        Field fStarts = clsChunkAccess.getDeclaredField("structureStarts");
        fStarts.setAccessible(true);
        this.mhChunkStartsField = lookup.unreflectGetter(fStarts);

        Field fRefs;
        try { fRefs = clsChunkAccess.getDeclaredField("structureReferences"); }
        catch (NoSuchFieldException e) { fRefs = clsChunkAccess.getDeclaredField("structuresRefences"); }
        fRefs.setAccessible(true);
        this.mhChunkRefsField = lookup.unreflectGetter(fRefs);

        this.mhChunkPdcField = lookup.unreflectGetter(clsChunkAccess.getField("persistentDataContainer"));
        MethodHandle tmpUnsaved;
        try { tmpUnsaved = lookup.unreflect(clsChunkAccess.getMethod("markUnsaved")); }
        catch (NoSuchMethodException e) {
            tmpUnsaved = MethodHandles.insertArguments(lookup.unreflect(clsChunkAccess.getMethod("setUnsaved", boolean.class)), 1, true);
        }
        this.mhChunkMarkUnsaved = tmpUnsaved;
        this.mhBukkitToNmsStruct = lookup.unreflect(clsCraftStruct.getMethod("bukkitToMinecraft", Structure.class));
        this.mhNmsToBukkitStruct = lookup.unreflect(clsCraftStruct.getMethod("minecraftToBukkit", clsStructure));
        this.mhLevelStructMgr = lookup.unreflect(clsServerLevel.getMethod("structureManager"));
        this.mhLevelSeed = lookup.unreflect(clsServerLevel.getMethod("getSeed"));
        this.mhLevelChunkSource = lookup.unreflect(clsServerLevel.getMethod("getChunkSource"));
        this.mhChunkSourceGen = lookup.unreflect(clsServerChunkCache.getMethod("getGenerator"));
        this.mhChunkSourceGenState = lookup.unreflect(clsServerChunkCache.getMethod("getGeneratorState"));
        this.mhChunkSourceScanner = lookup.unreflect(clsServerChunkCache.getMethod("chunkScanner"));
        this.mhLevelRegistryAccess = lookup.unreflect(clsServerLevel.getMethod("registryAccess"));
        this.mhLevelDimension = lookup.unreflect(clsServerLevel.getMethod("dimension"));

        this.regionTypeChunkData = clsRegionType.getField("CHUNK_DATA").get(null);
        this.mhLoadDataAsync = lookup.unreflect(clsRegionIO.getMethod("loadDataAsync",
                clsServerLevel, int.class, int.class, clsRegionType, BiConsumer.class, boolean.class));
        this.mhScheduleSave = lookup.unreflect(clsRegionIO.getMethod("scheduleSave",
                clsServerLevel, int.class, int.class, clsCompoundTag, clsRegionType));
        MethodHandle tmpPending = null;
        try {
            tmpPending = lookup.unreflect(clsRegionIO.getMethod("getPendingWrite",
                    clsServerLevel, int.class, int.class, clsRegionType));
        } catch (NoSuchMethodException ignored) {}
        this.mhGetPendingWrite = tmpPending;

        this.mhNewChunkPos = lookup.unreflectConstructor(clsChunkPos.getConstructor(int.class, int.class));
        this.mhNewBlockPos = lookup.unreflectConstructor(clsBlockPos.getConstructor(int.class, int.class, int.class));
        this.mhNewCompoundTag = lookup.unreflectConstructor(clsCompoundTag.getConstructor());
        this.mhNewListTag = lookup.unreflectConstructor(clsListTag.getConstructor());
        this.mhNewSwampHutPiece = lookup.unreflectConstructor(clsSwampHutPiece.getConstructor(clsCompoundTag));
        this.mhNewPiecesContainer = lookup.unreflectConstructor(clsPiecesContainer.getConstructor(List.class));
        this.mhNewStructureStart = lookup.unreflectConstructor(clsStructureStart.getConstructor(clsStructure, clsChunkPos, int.class, clsPiecesContainer));

        this.mhNewLongOpenHashSetExact = lookup.unreflectConstructor(clsLongOpenHashSet.getConstructor())
                .asType(MethodType.methodType(Object.class));
        this.mhLongSetAddExact = lookup.unreflect(clsLongOpenHashSet.getMethod("add", long.class))
                .asType(MethodType.methodType(boolean.class, Object.class, long.class));
        this.mhLongSetIsEmptyExact = lookup.unreflect(clsLongSet.getMethod("isEmpty"))
                .asType(MethodType.methodType(boolean.class, Object.class));
        this.mhLongSetIteratorExact = lookup.unreflect(clsLongSet.getMethod("iterator"))
                .asType(MethodType.methodType(Object.class, Object.class));
        this.mhLongIterHasNextExact = lookup.unreflect(clsLongIter.getMethod("hasNext"))
                .asType(MethodType.methodType(boolean.class, Object.class));
        this.mhLongIterNextLongExact = lookup.unreflect(clsLongIter.getMethod("nextLong"))
                .asType(MethodType.methodType(long.class, Object.class));

        this.mhLongSetToArray = lookup.unreflect(clsLongSet.getMethod("toLongArray"));
        this.mhLongSetRemove = lookup.unreflect(clsLongSet.getMethod("remove", long.class));
        this.mhLongArrayTagGet = lookup.unreflect(clsLongArrayTag.getMethod("getAsLongArray"));

        this.mhTagGet = lookup.unreflect(clsCompoundTag.getMethod("get", String.class));
        this.mhTagPut = lookup.unreflect(clsCompoundTag.getMethod("put", String.class, clsTag));
        this.mhTagPutString = lookup.unreflect(clsCompoundTag.getMethod("putString", String.class, String.class));
        this.mhTagPutInt = lookup.unreflect(clsCompoundTag.getMethod("putInt", String.class, int.class));
        this.mhTagPutIntArray = lookup.unreflect(clsCompoundTag.getMethod("putIntArray", String.class, int[].class));
        this.mhTagPutLongArray = lookup.unreflect(clsCompoundTag.getMethod("putLongArray", String.class, long[].class));
        this.mhTagPutByteArray = lookup.unreflect(clsCompoundTag.getMethod("putByteArray", String.class, byte[].class));
        this.mhTagPutBoolean = lookup.unreflect(clsCompoundTag.getMethod("putBoolean", String.class, boolean.class));
        this.mhTagRemove = lookup.unreflect(clsCompoundTag.getMethod("remove", String.class));
        Method mKeySet;
        try { mKeySet = clsCompoundTag.getMethod("keySet"); }
        catch (NoSuchMethodException e) { mKeySet = clsCompoundTag.getMethod("getAllKeys"); }
        this.mhTagKeySet = lookup.unreflect(mKeySet);
        this.mhByteArrayGetBytes = lookup.unreflect(clsByteArrayTag.getMethod("getAsByteArray"));

        Class<?> clsSerCtx = Class.forName("net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext");
        this.mhCtxFromLevel = lookup.unreflect(clsSerCtx.getMethod("fromLevel", clsServerLevel));
        this.mhCtxTplMgr = lookup.unreflect(clsSerCtx.getMethod("structureTemplateManager"));
        this.mhStartCreateTag = lookup.unreflect(clsStructureStart.getMethod("createTag", clsSerCtx, clsChunkPos));
        this.mhStartLoadStatic = lookup.unreflect(clsStructureStart.getMethod("loadStaticStart", clsSerCtx, clsCompoundTag, long.class));

        Class<?> clsNbtIo = Class.forName("net.minecraft.nbt.NbtIo");
        Class<?> clsNbtAcc = Class.forName("net.minecraft.nbt.NbtAccounter");
        this.mhNbtWriteCompressed = lookup.unreflect(clsNbtIo.getMethod("writeCompressed", clsCompoundTag, java.io.OutputStream.class));
        this.mhNbtReadCompressed = lookup.unreflect(clsNbtIo.getMethod("readCompressed", java.io.InputStream.class, clsNbtAcc));
        this.mhNbtUnlimited = lookup.unreflect(clsNbtAcc.getMethod("unlimitedHeap"));

        Class<?> clsStructMgr = Class.forName("net.minecraft.world.level.StructureManager");
        this.fStructureCheck = clsStructMgr.getDeclaredField("structureCheck");
        this.fStructureCheck.setAccessible(true);
        Class<?> clsStructCheck = Class.forName("net.minecraft.world.level.levelgen.structure.StructureCheck");
        this.mhStructureCheckOnLoad = lookup.unreflect(clsStructCheck.getMethod("onStructureLoad", clsChunkPos, Map.class));
        this.fLoadedChunksSafe = clsStructCheck.getDeclaredField("loadedChunksSafe");
        this.fLoadedChunksSafe.setAccessible(true);
        Class<?> clsSyncMap = this.fLoadedChunksSafe.getType();
        Method mSyncCompute = clsSyncMap.getDeclaredMethod("compute", long.class, BiFunction.class);
        mSyncCompute.setAccessible(true);
        this.mhSyncMapCompute = lookup.unreflect(mSyncCompute);
        Field tmpNoStarts = null;
        try { tmpNoStarts = clsStructCheck.getDeclaredField("chunksWithoutStartsInStorage"); tmpNoStarts.setAccessible(true); }
        catch (NoSuchFieldException ignored) {}
        this.fChunksWithoutStarts = tmpNoStarts;

        Class<?> clsChunkGen = Class.forName("net.minecraft.world.level.chunk.ChunkGenerator");
        Class<?> clsLevel = Class.forName("net.minecraft.world.level.Level");
        Class<?> clsHolder = Class.forName("net.minecraft.core.Holder");
        Method tmpGetMobs;
        boolean usesLvl;
        try { tmpGetMobs = clsChunkGen.getMethod("getMobsAt", clsLevel, clsStructMgr, clsMobCategory, clsBlockPos); usesLvl = true; }
        catch (NoSuchMethodException e) { tmpGetMobs = clsChunkGen.getMethod("getMobsAt", clsHolder, clsStructMgr, clsMobCategory, clsBlockPos); usesLvl = false; }
        this.mhGetMobsAt = lookup.unreflect(tmpGetMobs);
        this.getMobsAtUsesLevel = usesLvl;
        this.mhLevelGetBiome = lookup.unreflect(clsServerLevel.getMethod("getBiome", clsBlockPos));
        Method mCreate;
        boolean hasDim;
        try {
            mCreate = clsChunkGen.getMethod("createStructures",
                    Class.forName("net.minecraft.core.RegistryAccess"),
                    Class.forName("net.minecraft.world.level.chunk.ChunkGeneratorStructureState"),
                    clsStructMgr, clsChunkAccess,
                    Class.forName("net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager"),
                    Class.forName("net.minecraft.resources.ResourceKey"));
            hasDim = true;
        } catch (NoSuchMethodException e) {
            mCreate = clsChunkGen.getMethod("createStructures",
                    Class.forName("net.minecraft.core.RegistryAccess"),
                    Class.forName("net.minecraft.world.level.chunk.ChunkGeneratorStructureState"),
                    clsStructMgr, clsChunkAccess,
                    Class.forName("net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager"));
            hasDim = false;
        }
        this.mhCreateStructures = lookup.unreflect(mCreate);
        this.createStructuresHasDimension = hasDim;

        Class<?> clsScanAccess = Class.forName("net.minecraft.world.level.chunk.storage.ChunkScanAccess");
        Class<?> clsStreamVisitor = Class.forName("net.minecraft.nbt.StreamTagVisitor");
        this.mhScanChunk = lookup.unreflect(clsScanAccess.getMethod("scanChunk", clsChunkPos, clsStreamVisitor));
        this.clsFieldSelector = Class.forName("net.minecraft.nbt.visitors.FieldSelector");
        Class<?> clsTagType = Class.forName("net.minecraft.nbt.TagType");
        Constructor<?> ctorFS = clsFieldSelector.getConstructor(clsTagType, String.class);
        Class<?> clsCollectFields = Class.forName("net.minecraft.nbt.visitors.CollectFields");
        Object compoundType = clsCompoundTag.getField("TYPE").get(null);
        Object fsArr = Array.newInstance(clsFieldSelector, 1);
        Array.set(fsArr, 0, ctorFS.newInstance(compoundType, "structures"));
        this.structuresFieldSelectorArray = fsArr;
        this.mhNewCollectFields = lookup.unreflectConstructor(clsCollectFields.getConstructor(fsArr.getClass()));
        this.mhCollectFieldsResult = lookup.unreflect(clsCollectFields.getMethod("getResult"));

        this.mhWeightedUnwrap = lookup.unreflect(tmpGetMobs.getReturnType().getMethod("unwrap"));
        for (SpawnCategory cat : SpawnCategory.values()) {
            String mcCat = switch (cat) {
                case MONSTER -> "MONSTER";
                case ANIMAL -> "CREATURE";
                case AMBIENT -> "AMBIENT";
                case AXOLOTL -> "AXOLOTLS";
                case WATER_ANIMAL -> "WATER_CREATURE";
                case WATER_AMBIENT -> "WATER_AMBIENT";
                case WATER_UNDERGROUND_CREATURE -> "UNDERGROUND_WATER_CREATURE";
                default -> "MISC";
            };
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object eVal = Enum.valueOf((Class<Enum>) clsMobCategory, mcCat);
            mobCategoryMap.put(cat, eVal);
        }

        this.mhBlockPosGetXExact = lookup.unreflect(clsBlockPos.getMethod("getX")).asType(MethodType.methodType(int.class, Object.class));
        this.mhBlockPosGetYExact = lookup.unreflect(clsBlockPos.getMethod("getY")).asType(MethodType.methodType(int.class, Object.class));
        this.mhBlockPosGetZExact = lookup.unreflect(clsBlockPos.getMethod("getZ")).asType(MethodType.methodType(int.class, Object.class));
        this.mhStartGetStructureExact = lookup.unreflect(clsStructureStart.getMethod("getStructure")).asType(MethodType.methodType(Object.class, Object.class));
        this.invalidStart = clsStructureStart.getField("INVALID_START").get(null);

        this.structureRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE);
        for (Structure s : structureRegistry) {
            NamespacedKey k = structureRegistry.getKey(s);
            if (k != null) {
                try {
                    Object nms = mhBukkitToNmsStruct.invoke(s);
                    if (nms != null) {
                        nmsByKey.put(k, nms);
                        keyByNms.put(nms, k);
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    Object extractEntityType(Object weightedItem) throws Throwable {
        if (!weightedItemResolved) {
            synchronized (this) {
                if (!weightedItemResolved) {
                    MethodHandles.Lookup l = MethodHandles.lookup();
                    Object sd = weightedItem;
                    try {
                        Method mv = weightedItem.getClass().getMethod("value");
                        this.mhWeightedItemValue = l.unreflect(mv).asType(MethodType.methodType(Object.class, Object.class));
                        sd = this.mhWeightedItemValue.invokeExact(weightedItem);
                    } catch (NoSuchMethodException ignored) {
                        this.mhWeightedItemValue = null;
                    }
                    try {
                        Method mt = sd.getClass().getMethod("type");
                        this.mhSpawnerDataType = l.unreflect(mt).asType(MethodType.methodType(Object.class, Object.class));
                    } catch (NoSuchMethodException e) {
                        Field ft = sd.getClass().getField("type");
                        this.mhSpawnerDataType = l.unreflectGetter(ft).asType(MethodType.methodType(Object.class, Object.class));
                    }
                    this.weightedItemResolved = true;
                }
            }
        }
        Object sd = mhWeightedItemValue != null ? mhWeightedItemValue.invokeExact(weightedItem) : weightedItem;
        return mhSpawnerDataType.invokeExact(sd);
    }

    Object resolveNms(NamespacedKey key) throws Throwable {
        if (key == null) return null;
        Object cached = nmsByKey.get(key);
        if (cached != null) return cached;
        Structure b = structureRegistry.get(key);
        if (b == null) return null;
        Object nms = mhBukkitToNmsStruct.invoke(b);
        if (nms != null) {
            nmsByKey.put(key, nms);
            keyByNms.put(nms, key);
        }
        return nms;
    }

    NamespacedKey resolveKey(Object nmsStruct) throws Throwable {
        if (nmsStruct == null) return null;
        NamespacedKey cached = keyByNms.get(nmsStruct);
        if (cached != null) return cached;
        Structure b = (Structure) mhNmsToBukkitStruct.invoke(nmsStruct);
        if (b == null) return null;
        NamespacedKey k = structureRegistry.getKey(b);
        if (k != null) {
            keyByNms.put(nmsStruct, k);
            nmsByKey.put(k, nmsStruct);
        }
        return k;
    }
}
