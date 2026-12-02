package com.aether.structure.moonrise;

import org.bukkit.generator.structure.Structure;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Package-private startup-cached MethodHandle & reflection bindings for Paper & Folia (1.21.4 - 26.3). */
final class MoonriseHandles {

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
    final Object regionTypeChunkData;

    final Constructor<?> ctorChunkPos;
    final Constructor<?> ctorBlockPos;
    final Constructor<?> ctorCompoundTag;
    final Constructor<?> ctorListTag;
    final Constructor<?> ctorSwampHutPiece;
    final Constructor<?> ctorPiecesContainer;
    final Constructor<?> ctorStructureStart;
    final Constructor<?> ctorLongOpenHashSet;

    final Class<?> clsCompoundTag;
    final Class<?> clsByteArrayTag;
    final Class<?> clsMobCategory;
    final Method mTagGet, mTagPut, mTagPutString, mTagPutInt, mTagPutIntArray, mTagPutLongArray, mTagPutByteArray, mTagPutBoolean, mTagRemove;
    final Method mByteArrayGetBytes;
    final Method mStartCreateTag, mStartLoadStatic, mCtxFromLevel, mCtxTplMgr;
    final Method mNbtWriteCompressed, mNbtReadCompressed, mNbtUnlimited;
    final Method mCreateStructures, mGetMobsAt, mLevelGetBiome;
    final boolean getMobsAtUsesLevel;

    final Field fStructureCheck, fLoadedChunksSafe, fChunksWithoutStarts;
    final Method mStructureCheckOnLoad, mSyncMapCompute;

    final Method mScanChunk;
    final Constructor<?> ctorFieldSelector;
    final Constructor<?> ctorCollectFields;
    final Object compoundTagType;
    final Method mCollectFieldsResult;

    MoonriseHandles() throws Exception {
        MethodHandles.Lookup lookup = MethodHandles.lookup();

        Class<?> clsCraftWorld = Class.forName("org.bukkit.craftbukkit.CraftWorld");
        Class<?> clsCraftStruct = Class.forName("org.bukkit.craftbukkit.generator.structure.CraftStructure");
        Class<?> clsServerLevel = Class.forName("net.minecraft.server.level.ServerLevel");
        Class<?> clsScheduler = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler");
        Class<?> clsHolderMgr = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager");
        Class<?> clsNewHolder = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder");
        Class<?> clsChunkAccess = Class.forName("net.minecraft.world.level.chunk.ChunkAccess");
        Class<?> clsStructure = Class.forName("net.minecraft.world.level.levelgen.structure.Structure");
        Class<?> clsStructureStart = Class.forName("net.minecraft.world.level.levelgen.structure.StructureStart");
        Class<?> clsPiecesContainer = Class.forName("net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer");
        Class<?> clsSwampHutPiece = Class.forName("net.minecraft.world.level.levelgen.structure.structures.SwampHutPiece");
        Class<?> clsChunkPos = Class.forName("net.minecraft.world.level.ChunkPos");
        Class<?> clsBlockPos = Class.forName("net.minecraft.core.BlockPos");
        Class<?> clsServerChunkCache = Class.forName("net.minecraft.server.level.ServerChunkCache");
        Class<?> clsRegionIO = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO");
        Class<?> clsRegionType = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO$RegionFileType");
        this.clsCompoundTag = Class.forName("net.minecraft.nbt.CompoundTag");
        this.clsByteArrayTag = Class.forName("net.minecraft.nbt.ByteArrayTag");
        Class<?> clsTag = Class.forName("net.minecraft.nbt.Tag");
        Class<?> clsListTag = Class.forName("net.minecraft.nbt.ListTag");
        this.clsMobCategory = Class.forName("net.minecraft.world.entity.MobCategory");

        this.mhWorldHandle = lookup.unreflect(clsCraftWorld.getMethod("getHandle"));
        this.mhGetScheduler = lookup.unreflect(clsServerLevel.getMethod("moonrise$getChunkTaskScheduler"));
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
        this.mhChunkMarkUnsaved = lookup.unreflect(clsChunkAccess.getMethod("markUnsaved"));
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

        this.ctorChunkPos = clsChunkPos.getConstructor(int.class, int.class);
        this.ctorBlockPos = clsBlockPos.getConstructor(int.class, int.class, int.class);
        this.ctorCompoundTag = clsCompoundTag.getConstructor();
        this.ctorListTag = clsListTag.getConstructor();
        this.ctorSwampHutPiece = clsSwampHutPiece.getConstructor(clsCompoundTag);
        this.ctorPiecesContainer = clsPiecesContainer.getConstructor(List.class);
        this.ctorStructureStart = clsStructureStart.getConstructor(clsStructure, clsChunkPos, int.class, clsPiecesContainer);
        this.ctorLongOpenHashSet = Class.forName("it.unimi.dsi.fastutil.longs.LongOpenHashSet").getConstructor();

        this.mTagGet = clsCompoundTag.getMethod("get", String.class);
        this.mTagPut = clsCompoundTag.getMethod("put", String.class, clsTag);
        this.mTagPutString = clsCompoundTag.getMethod("putString", String.class, String.class);
        this.mTagPutInt = clsCompoundTag.getMethod("putInt", String.class, int.class);
        this.mTagPutIntArray = clsCompoundTag.getMethod("putIntArray", String.class, int[].class);
        this.mTagPutLongArray = clsCompoundTag.getMethod("putLongArray", String.class, long[].class);
        this.mTagPutByteArray = clsCompoundTag.getMethod("putByteArray", String.class, byte[].class);
        this.mTagPutBoolean = clsCompoundTag.getMethod("putBoolean", String.class, boolean.class);
        this.mTagRemove = clsCompoundTag.getMethod("remove", String.class);
        this.mByteArrayGetBytes = clsByteArrayTag.getMethod("getAsByteArray");

        Class<?> clsSerCtx = Class.forName("net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext");
        this.mCtxFromLevel = clsSerCtx.getMethod("fromLevel", clsServerLevel);
        this.mCtxTplMgr = clsSerCtx.getMethod("structureTemplateManager");
        this.mStartCreateTag = clsStructureStart.getMethod("createTag", clsSerCtx, clsChunkPos);
        this.mStartLoadStatic = clsStructureStart.getMethod("loadStaticStart", clsSerCtx, clsCompoundTag, long.class);

        Class<?> clsNbtIo = Class.forName("net.minecraft.nbt.NbtIo");
        Class<?> clsNbtAcc = Class.forName("net.minecraft.nbt.NbtAccounter");
        this.mNbtWriteCompressed = clsNbtIo.getMethod("writeCompressed", clsCompoundTag, java.io.OutputStream.class);
        this.mNbtReadCompressed = clsNbtIo.getMethod("readCompressed", java.io.InputStream.class, clsNbtAcc);
        this.mNbtUnlimited = clsNbtAcc.getMethod("unlimitedHeap");

        Class<?> clsStructMgr = Class.forName("net.minecraft.world.level.StructureManager");
        this.fStructureCheck = clsStructMgr.getDeclaredField("structureCheck");
        this.fStructureCheck.setAccessible(true);
        Class<?> clsStructCheck = Class.forName("net.minecraft.world.level.levelgen.structure.StructureCheck");
        this.mStructureCheckOnLoad = clsStructCheck.getMethod("onStructureLoad", clsChunkPos, Map.class);
        this.fLoadedChunksSafe = clsStructCheck.getDeclaredField("loadedChunksSafe");
        this.fLoadedChunksSafe.setAccessible(true);
        this.mSyncMapCompute = Class.forName("ca.spottedleaf.moonrise.common.map.SynchronisedLong2ObjectMap")
                .getMethod("compute", long.class, BiFunction.class);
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
        this.mGetMobsAt = tmpGetMobs;
        this.getMobsAtUsesLevel = usesLvl;
        this.mLevelGetBiome = clsServerLevel.getMethod("getBiome", clsBlockPos);
        this.mCreateStructures = clsChunkGen.getMethod("createStructures",
                Class.forName("net.minecraft.core.RegistryAccess"),
                Class.forName("net.minecraft.world.level.chunk.ChunkGeneratorStructureState"),
                clsStructMgr, clsChunkAccess,
                Class.forName("net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager"),
                Class.forName("net.minecraft.resources.ResourceKey"));

        Class<?> clsScanAccess = Class.forName("net.minecraft.world.level.chunk.storage.ChunkScanAccess");
        Class<?> clsStreamVisitor = Class.forName("net.minecraft.nbt.StreamTagVisitor");
        this.mScanChunk = clsScanAccess.getMethod("scanChunk", clsChunkPos, clsStreamVisitor);
        Class<?> clsFieldSelector = Class.forName("net.minecraft.nbt.visitors.FieldSelector");
        Class<?> clsTagType = Class.forName("net.minecraft.nbt.TagType");
        this.ctorFieldSelector = clsFieldSelector.getConstructor(clsTagType, String.class);
        Class<?> clsCollectFields = Class.forName("net.minecraft.nbt.visitors.CollectFields");
        this.ctorCollectFields = clsCollectFields.getConstructor(Array.newInstance(clsFieldSelector, 0).getClass());
        this.compoundTagType = clsCompoundTag.getField("TYPE").get(null);
        this.mCollectFieldsResult = clsCollectFields.getMethod("getResult");
    }
}
