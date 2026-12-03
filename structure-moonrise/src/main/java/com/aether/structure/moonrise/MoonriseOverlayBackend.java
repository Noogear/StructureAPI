package com.aether.structure.moonrise;

import com.aether.structure.api.model.StructureBox;
import com.aether.structure.api.spi.OverlayBackend;
import com.aether.structure.api.OverlayHandle;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

final class MoonriseOverlayBackend implements OverlayBackend, Listener, Opcodes {
    private static volatile Class<?> generatedProxyClass;
    private static volatile Field cachedServerLevelStructMgrField;
    private record InstalledProxy(Object serverLevel, Object originalManager, StructureOverlayHook hook) {}
    private final MoonriseHandles h;
    private final Map<String, InstalledProxy> installedByWorld = new ConcurrentHashMap<>();

    MoonriseOverlayBackend(Plugin plugin, MoonriseHandles handles) {
        this.h = Objects.requireNonNull(handles);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler public void onWorldUnload(WorldUnloadEvent event) { uninstall(event.getWorld()); }

    @Override public OverlayHandle inject(World world, NamespacedKey key, StructureBox boxOrNull) {
        return inject(world, key, boxOrNull, false);
    }

    @Override public OverlayHandle inject(World world, NamespacedKey key, StructureBox boxOrNull, boolean visibleToBukkitApi) {
        try {
            StructureOverlayHook hook = installOrGet(world);
            Object nms = resolveNms(key);
            StructureBox startBox = boxOrNull != null ? boxOrNull : worldBounds(world);
            long id = hook.addInjectRule(nms, buildSyntheticStart(nms, startBox), boxOrNull, visibleToBukkitApi);
            return singleHandle(world, hook, id, startBox);
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public OverlayHandle hide(World world, NamespacedKey key, StructureBox boxOrNull) {
        return hide(world, key, boxOrNull, false);
    }

    @Override public OverlayHandle hide(World world, NamespacedKey key, StructureBox boxOrNull, boolean visibleToBukkitApi) {
        try {
            StructureOverlayHook hook = installOrGet(world);
            long id = hook.addHideRule(resolveNms(key), boxOrNull, visibleToBukkitApi);
            return singleHandle(world, hook, id, boxOrNull != null ? boxOrNull : worldBounds(world));
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNull) {
        return replace(world, fromKey, toKey, boxOrNull, false);
    }

    @Override public OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNull, boolean visibleToBukkitApi) {
        try {
            StructureOverlayHook hook = installOrGet(world);
            long hideId = fromKey != null ? hook.addHideRule(resolveNms(fromKey), boxOrNull, visibleToBukkitApi) : -1L;
            Object nmsTo = resolveNms(toKey);
            StructureBox startBox = boxOrNull != null ? boxOrNull : worldBounds(world);
            long addId = hook.addInjectRule(nmsTo, buildSyntheticStart(nmsTo, startBox), boxOrNull, visibleToBukkitApi);
            AtomicBoolean active = new AtomicBoolean(true);
            return new OverlayHandle() {
                @Override public long id() { return addId; }
                @Override public World world() { return world; }
                @Override public StructureBox bounds() { return startBox; }
                @Override public boolean isActive() { return active.get() && hook.isRuleActive(addId); }
                @Override public void revoke() {
                    if (active.compareAndSet(true, false)) {
                        hook.removeRuleById(addId);
                        if (hideId >= 0) hook.removeRuleById(hideId);
                    }
                }
            };
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public void clearWorld(World world) {
        InstalledProxy p = installedByWorld.get(world.getName());
        if (p != null) p.hook().clearAll();
    }

    @Override public void clearAll() {
        installedByWorld.values().forEach(p -> p.hook().clearAll());
    }

    @Override public int clearBox(World world, StructureBox boxOrNull) {
        InstalledProxy p = installedByWorld.get(world.getName());
        if (p == null) return 0;
        return p.hook().removeRulesIntersecting(boxOrNull);
    }

    @Override public boolean uninstall(World world) {
        InstalledProxy p = installedByWorld.remove(world.getName());
        if (p == null) return false;
        p.hook().clearAll();
        try {
            Field f = getServerLevelStructMgrField();
            f.set(p.serverLevel(), p.originalManager());
        } catch (Throwable ignored) {}
        return true;
    }

    @Override public int uninstallAll() {
        int count = 0;
        for (String name : new ArrayList<>(installedByWorld.keySet())) {
            InstalledProxy p = installedByWorld.remove(name);
            if (p != null) {
                p.hook().clearAll();
                try {
                    Field f = getServerLevelStructMgrField();
                    f.set(p.serverLevel(), p.originalManager());
                } catch (Throwable ignored) {}
                count++;
            }
        }
        return count;
    }

    private static Field getServerLevelStructMgrField() throws Exception {
        Field f = cachedServerLevelStructMgrField;
        if (f != null) return f;
        f = Class.forName("net.minecraft.server.level.ServerLevel").getDeclaredField("structureManager");
        f.setAccessible(true);
        cachedServerLevelStructMgrField = f;
        return f;
    }

    private static StructureBox worldBounds(World w) { return new StructureBox(-30_000_000, w.getMinHeight(), -30_000_000, 30_000_000, w.getMaxHeight() - 1, 30_000_000); }

    private OverlayHandle singleHandle(World world, StructureOverlayHook hook, long id, StructureBox box) {
        AtomicBoolean active = new AtomicBoolean(true);
        return new OverlayHandle() {
            @Override public long id() { return id; }
            @Override public World world() { return world; }
            @Override public StructureBox bounds() { return box; }
            @Override public boolean isActive() { return active.get() && hook.isRuleActive(id); }
            @Override public void revoke() { if (active.compareAndSet(true, false)) hook.removeRuleById(id); }
        };
    }

    private StructureOverlayHook installOrGet(World world) {
        return installedByWorld.computeIfAbsent(world.getName(), name -> {
            try {
                Object serverLevel = h.mhWorldHandle.invoke(world);
                Field fStructMgr = getServerLevelStructMgrField();
                Object origMgr = fStructMgr.get(serverLevel);
                Class<?> clsStructMgr = Class.forName("net.minecraft.world.level.StructureManager");
                Field fLevel = clsStructMgr.getDeclaredField("level"), fWorldOpts = clsStructMgr.getDeclaredField("worldOptions"), fStructCheck = clsStructMgr.getDeclaredField("structureCheck");
                fLevel.setAccessible(true); fWorldOpts.setAccessible(true); fStructCheck.setAccessible(true);
                Class<?> proxyCls = getOrGenerateProxyClass(clsStructMgr);
                StructureOverlayHook hook = new StructureOverlayHook(h);
                Constructor<?> ctor = proxyCls.getConstructor(Class.forName("net.minecraft.world.level.LevelAccessor"), Class.forName("net.minecraft.world.level.levelgen.WorldOptions"), Class.forName("net.minecraft.world.level.levelgen.structure.StructureCheck"), StructureOverlayHook.class);
                fStructMgr.set(serverLevel, ctor.newInstance(fLevel.get(origMgr), fWorldOpts.get(origMgr), fStructCheck.get(origMgr), hook));
                return new InstalledProxy(serverLevel, origMgr, hook);
            } catch (Throwable t) { throw new RuntimeException("Failed to install overlay on " + name, t); }
        }).hook();
    }

    private static synchronized Class<?> getOrGenerateProxyClass(Class<?> clsStructMgr) throws Exception {
        if (generatedProxyClass != null) return generatedProxyClass;
        boolean hasIntCoords = false;
        try { clsStructMgr.getMethod("getAllStructuresAt", int.class, int.class, int.class); hasIntCoords = true; } catch (NoSuchMethodException ignored) {}
        String superName = "net/minecraft/world/level/StructureManager", genName = "com/aether/structure/moonrise/GeneratedOverlayStructureManager", hookName = "com/aether/structure/moonrise/StructureOverlayHook", hookDesc = "L" + hookName + ";";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL, genName, null, superName, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "hook", hookDesc, null, null).visitEnd();
        String ctorDesc = "(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/world/level/levelgen/WorldOptions;Lnet/minecraft/world/level/levelgen/structure/StructureCheck;" + hookDesc + ")V";
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", ctorDesc, null, null);
        mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, 1); mv.visitVarInsn(ALOAD, 2); mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/world/level/levelgen/WorldOptions;Lnet/minecraft/world/level/levelgen/structure/StructureCheck;)V", false);
        mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, 4); mv.visitFieldInsn(PUTFIELD, genName, "hook", hookDesc); mv.visitInsn(RETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        mv = cw.visitMethod(ACC_PUBLIC, "getAllStructuresAt", "(Lnet/minecraft/core/BlockPos;)Ljava/util/Map;", null, null);
        mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, genName, "hook", hookDesc); mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESPECIAL, superName, "getAllStructuresAt", "(Lnet/minecraft/core/BlockPos;)Ljava/util/Map;", false);
        mv.visitVarInsn(ALOAD, 1); mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/core/BlockPos", "getX", "()I", false);
        mv.visitVarInsn(ALOAD, 1); mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/core/BlockPos", "getY", "()I", false);
        mv.visitVarInsn(ALOAD, 1); mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/core/BlockPos", "getZ", "()I", false);
        mv.visitMethodInsn(INVOKEVIRTUAL, hookName, "onGetAllStructuresAtCoords", "(Ljava/util/Map;III)Ljava/util/Map;", false); mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        if (hasIntCoords) {
            mv = cw.visitMethod(ACC_PUBLIC, "getAllStructuresAt", "(III)Ljava/util/Map;", null, null);
            mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, genName, "hook", hookDesc); mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ILOAD, 1); mv.visitVarInsn(ILOAD, 2); mv.visitVarInsn(ILOAD, 3);
            mv.visitMethodInsn(INVOKESPECIAL, superName, "getAllStructuresAt", "(III)Ljava/util/Map;", false);
            mv.visitVarInsn(ILOAD, 1); mv.visitVarInsn(ILOAD, 2); mv.visitVarInsn(ILOAD, 3); mv.visitMethodInsn(INVOKEVIRTUAL, hookName, "onGetAllStructuresAtCoords", "(Ljava/util/Map;III)Ljava/util/Map;", false); mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        }
        String fillDesc = "(Lnet/minecraft/world/level/levelgen/structure/Structure;Lit/unimi/dsi/fastutil/longs/LongSet;Ljava/util/function/Consumer;)V";
        mv = cw.visitMethod(ACC_PUBLIC, "fillStartsForStructure", fillDesc, null, null);
        mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, genName, "hook", hookDesc); mv.visitVarInsn(ALOAD, 1); mv.visitVarInsn(ALOAD, 2); mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKEVIRTUAL, hookName, "filterAndEmitOverlayStarts", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/util/function/Consumer;)Ljava/lang/Object;", false);
        mv.visitTypeInsn(CHECKCAST, "it/unimi/dsi/fastutil/longs/LongSet"); mv.visitVarInsn(ASTORE, 4);
        mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, 1); mv.visitVarInsn(ALOAD, 4); mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKESPECIAL, superName, "fillStartsForStructure", fillDesc, false); mv.visitInsn(RETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        String getAtDesc = "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/levelgen/structure/Structure;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;";
        mv = cw.visitMethod(ACC_PUBLIC, "getStructureAt", getAtDesc, null, null);
        mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, genName, "hook", hookDesc); mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, 1); mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(INVOKESPECIAL, superName, "getStructureAt", getAtDesc, false);
        mv.visitVarInsn(ALOAD, 1); mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/core/BlockPos", "getX", "()I", false);
        mv.visitVarInsn(ALOAD, 1); mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/core/BlockPos", "getY", "()I", false);
        mv.visitVarInsn(ALOAD, 1); mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/core/BlockPos", "getZ", "()I", false);
        mv.visitVarInsn(ALOAD, 2); mv.visitMethodInsn(INVOKEVIRTUAL, hookName, "onGetStructureAtCoords", "(Ljava/lang/Object;IIILjava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitTypeInsn(CHECKCAST, "net/minecraft/world/level/levelgen/structure/StructureStart"); mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        boolean hasIntStarts = false;
        try { clsStructMgr.getMethod("startsForStructure", int.class, int.class, java.util.function.Predicate.class); hasIntStarts = true; } catch (NoSuchMethodException ignored) {}
        if (hasIntStarts) {
            String startsIntDesc = "(IILjava/util/function/Predicate;)Ljava/util/List;";
            mv = cw.visitMethod(ACC_PUBLIC, "startsForStructure", startsIntDesc, null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, genName, "hook", hookDesc);
            mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ILOAD, 1); mv.visitVarInsn(ILOAD, 2); mv.visitVarInsn(ALOAD, 3);
            mv.visitMethodInsn(INVOKESPECIAL, superName, "startsForStructure", startsIntDesc, false);
            mv.visitVarInsn(ILOAD, 1); mv.visitVarInsn(ILOAD, 2); mv.visitVarInsn(ALOAD, 3);
            mv.visitMethodInsn(INVOKEVIRTUAL, hookName, "onStartsForStructure", "(Ljava/util/List;IILjava/util/function/Predicate;)Ljava/util/List;", false);
            mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        } else {
            boolean chunkPosIsRecord = false;
            try { Class.forName("net.minecraft.world.level.ChunkPos").getMethod("x"); chunkPosIsRecord = true; } catch (NoSuchMethodException ignored) {}
            String startsDesc = "(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Predicate;)Ljava/util/List;";
            mv = cw.visitMethod(ACC_PUBLIC, "startsForStructure", startsDesc, null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0); mv.visitFieldInsn(GETFIELD, genName, "hook", hookDesc);
            mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, 1); mv.visitVarInsn(ALOAD, 2);
            mv.visitMethodInsn(INVOKESPECIAL, superName, "startsForStructure", startsDesc, false);
            mv.visitVarInsn(ALOAD, 1);
            if (chunkPosIsRecord) {
                mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/world/level/ChunkPos", "x", "()I", false);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/world/level/ChunkPos", "z", "()I", false);
            } else {
                mv.visitFieldInsn(GETFIELD, "net/minecraft/world/level/ChunkPos", "x", "I");
                mv.visitVarInsn(ALOAD, 1);
                mv.visitFieldInsn(GETFIELD, "net/minecraft/world/level/ChunkPos", "z", "I");
            }
            mv.visitVarInsn(ALOAD, 2);
            mv.visitMethodInsn(INVOKEVIRTUAL, hookName, "onStartsForStructure", "(Ljava/util/List;IILjava/util/function/Predicate;)Ljava/util/List;", false);
            mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        }
        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        ClassLoader cl = new ClassLoader(MoonriseOverlayBackend.class.getClassLoader()) { Class<?> define() { return defineClass("com.aether.structure.moonrise.GeneratedOverlayStructureManager", bytes, 0, bytes.length); } };
        Method mDef = cl.getClass().getDeclaredMethod("define"); mDef.setAccessible(true);
        generatedProxyClass = (Class<?>) mDef.invoke(cl);
        return generatedProxyClass;
    }

    private Object resolveNms(NamespacedKey key) throws Throwable {
        Object nms = h.resolveNms(key);
        if (nms == null) throw new IllegalArgumentException("Unknown structure: " + key);
        return nms;
    }

    private Object buildSyntheticStart(Object nmsStruct, StructureBox b) throws Throwable {
        Object tag = h.mhNewCompoundTag.invoke();
        h.mhTagPutInt.invoke(tag, "GD", 0);
        h.mhTagPutIntArray.invoke(tag, "BB", new int[]{b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()});
        h.mhTagPutInt.invoke(tag, "O", 0);
        h.mhTagPutInt.invoke(tag, "Width", Math.max(1, b.maxX() - b.minX() + 1));
        h.mhTagPutInt.invoke(tag, "Height", Math.max(1, b.maxY() - b.minY() + 1));
        h.mhTagPutInt.invoke(tag, "Depth", Math.max(1, b.maxZ() - b.minZ() + 1));
        h.mhTagPutInt.invoke(tag, "HPos", b.minY());
        h.mhTagPutBoolean.invoke(tag, "Witch", true);
        h.mhTagPutBoolean.invoke(tag, "Cat", true);
        Object piece = h.mhNewSwampHutPiece.invoke(tag);
        Object container = h.mhNewPiecesContainer.invoke(List.of(piece));
        return h.mhNewStructureStart.invoke(nmsStruct, h.mhNewChunkPos.invoke(b.minChunkX(), b.minChunkZ()), 0, container);
    }
}
