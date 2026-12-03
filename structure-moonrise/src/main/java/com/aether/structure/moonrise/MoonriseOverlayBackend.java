package com.aether.structure.moonrise;

import com.aether.structure.api.OverlayHandle;
import com.aether.structure.api.model.StructureBox;
import com.aether.structure.api.spi.OverlayBackend;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class MoonriseOverlayBackend implements OverlayBackend, Listener, Opcodes {
    static final String SHARED_BRIDGE_KEY = "com.aether.structureapi.shared.overlay.v1";

    private static volatile Class<?> generatedProxyClass;
    private static volatile Field cachedServerLevelStructMgrField;
    private record InstalledProxy(Object serverLevel, Object originalManager, StructureOverlayHook hook) {}

    private final MoonriseHandles h;
    private final Map<String, InstalledProxy> installedByWorld = new ConcurrentHashMap<>();
    private final AtomicInteger refCount = new AtomicInteger(1);
    private volatile Map<String, MethodHandle> exportedBridge;

    MoonriseOverlayBackend(Plugin plugin, MoonriseHandles handles) {
        this.h = Objects.requireNonNull(handles);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler public void onWorldUnload(WorldUnloadEvent event) { uninstall(event.getWorld()); }

    @EventHandler public void onPluginDisable(PluginDisableEvent event) {
        clearOwnerAllWorlds(event.getPlugin().getName());
    }

    @Override public OverlayHandle inject(World world, NamespacedKey key, StructureBox boxOrNull) {
        return inject(world, key, boxOrNull, false, null, null);
    }

    @Override public OverlayHandle inject(World world, NamespacedKey key, StructureBox boxOrNull, boolean visibleToBukkitApi) {
        return inject(world, key, boxOrNull, visibleToBukkitApi, null, null);
    }

    @Override public OverlayHandle inject(World world, NamespacedKey key, StructureBox boxOrNull, boolean visibleToBukkitApi, String owner, String ruleKey) {
        try {
            StructureOverlayHook hook = installOrGet(world);
            Object nms = resolveNms(key);
            StructureBox startBox = boxOrNull != null ? boxOrNull : worldBounds(world);
            long id = hook.addInjectRule(nms, buildSyntheticStart(nms, startBox), boxOrNull, visibleToBukkitApi, owner, ruleKey);
            return singleHandle(world, hook, id, startBox);
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public OverlayHandle hide(World world, NamespacedKey key, StructureBox boxOrNull) {
        return hide(world, key, boxOrNull, false, null, null);
    }

    @Override public OverlayHandle hide(World world, NamespacedKey key, StructureBox boxOrNull, boolean visibleToBukkitApi) {
        return hide(world, key, boxOrNull, visibleToBukkitApi, null, null);
    }

    @Override public OverlayHandle hide(World world, NamespacedKey key, StructureBox boxOrNull, boolean visibleToBukkitApi, String owner, String ruleKey) {
        try {
            StructureOverlayHook hook = installOrGet(world);
            long id = hook.addHideRule(resolveNms(key), boxOrNull, visibleToBukkitApi, owner, ruleKey);
            return singleHandle(world, hook, id, boxOrNull != null ? boxOrNull : worldBounds(world));
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNull) {
        return replace(world, fromKey, toKey, boxOrNull, false, null, null);
    }

    @Override public OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNull, boolean visibleToBukkitApi) {
        return replace(world, fromKey, toKey, boxOrNull, visibleToBukkitApi, null, null);
    }

    @Override public OverlayHandle replace(World world, NamespacedKey fromKey, NamespacedKey toKey, StructureBox boxOrNull, boolean visibleToBukkitApi, String owner, String ruleKey) {
        try {
            StructureOverlayHook hook = installOrGet(world);
            String hideKey = (ruleKey != null && !ruleKey.isBlank()) ? (ruleKey + "#hide") : null;
            String addKey = (ruleKey != null && !ruleKey.isBlank()) ? (ruleKey + "#add") : null;
            long hideId = fromKey != null ? hook.addHideRule(resolveNms(fromKey), boxOrNull, visibleToBukkitApi, owner, hideKey) : -1L;
            Object nmsTo = resolveNms(toKey);
            StructureBox startBox = boxOrNull != null ? boxOrNull : worldBounds(world);
            long addId = hook.addInjectRule(nmsTo, buildSyntheticStart(nmsTo, startBox), boxOrNull, visibleToBukkitApi, owner, addKey);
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

    @Override public int clearOwnerWorld(World world, String owner) {
        InstalledProxy p = installedByWorld.get(world.getName());
        if (p == null) return 0;
        return p.hook().removeByOwner(owner, null);
    }

    @Override public int clearOwnerBox(World world, StructureBox boxOrNull, String owner) {
        InstalledProxy p = installedByWorld.get(world.getName());
        if (p == null) return 0;
        return p.hook().removeByOwner(owner, boxOrNull);
    }

    @Override public int clearOwnerAllWorlds(String owner) {
        int total = 0;
        for (InstalledProxy p : installedByWorld.values()) {
            total += p.hook().removeByOwner(owner, null);
        }
        return total;
    }

    @Override public boolean uninstall(World world) {
        InstalledProxy p = installedByWorld.remove(world.getName());
        if (p == null) return false;
        p.hook().clearAll();
        try {
            getServerLevelStructMgrField().set(p.serverLevel(), p.originalManager());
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
                    getServerLevelStructMgrField().set(p.serverLevel(), p.originalManager());
                } catch (Throwable ignored) {}
                count++;
            }
        }
        return count;
    }

    // --- JVM Shared Bridge (pure JDK + Bukkit signatures for cross-ClassLoader shaded clients) ---

    int retainShared() { return refCount.incrementAndGet(); }

    int releaseShared() {
        int rem = refCount.decrementAndGet();
        if (rem <= 0) {
            uninstallAll();
            Map<String, MethodHandle> b = this.exportedBridge;
            if (b != null) System.getProperties().remove(SHARED_BRIDGE_KEY, b);
        }
        return Math.max(0, rem);
    }

    private static StructureBox fromIntBox(int[] b) {
        return (b == null || b.length != 6) ? null : new StructureBox(b[0], b[1], b[2], b[3], b[4], b[5]);
    }

    private long bridgeAddInject(World w, NamespacedKey k, int[] b, boolean vis, String owner, String key) {
        return inject(w, k, fromIntBox(b), vis, owner, key).id();
    }

    private long bridgeAddHide(World w, NamespacedKey k, int[] b, boolean vis, String owner, String key) {
        return hide(w, k, fromIntBox(b), vis, owner, key).id();
    }

    private long[] bridgeAddReplace(World w, NamespacedKey from, NamespacedKey to, int[] b, boolean vis, String owner, String key) {
        try {
            StructureBox box = fromIntBox(b);
            StructureOverlayHook hook = installOrGet(w);
            String hideKey = (key != null && !key.isBlank()) ? (key + "#hide") : null;
            String addKey = (key != null && !key.isBlank()) ? (key + "#add") : null;
            long hideId = from != null ? hook.addHideRule(resolveNms(from), box, vis, owner, hideKey) : -1L;
            Object nmsTo = resolveNms(to);
            StructureBox startBox = box != null ? box : worldBounds(w);
            long addId = hook.addInjectRule(nmsTo, buildSyntheticStart(nmsTo, startBox), box, vis, owner, addKey);
            return new long[]{addId, hideId};
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    private boolean bridgeRemoveById(World w, long id) {
        InstalledProxy p = installedByWorld.get(w.getName());
        return p != null && p.hook().removeRuleById(id);
    }

    private boolean bridgeIsRuleActive(World w, long id) {
        InstalledProxy p = installedByWorld.get(w.getName());
        return p != null && p.hook().isRuleActive(id);
    }

    private int bridgeClearBox(World w, int[] b) { return clearBox(w, fromIntBox(b)); }
    private int bridgeClearOwnerBox(World w, int[] b, String owner) { return clearOwnerBox(w, fromIntBox(b), owner); }

    Map<String, MethodHandle> exportSharedBridge() {
        if (exportedBridge != null) return exportedBridge;
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            Map<String, MethodHandle> m = new HashMap<>();
            m.put("addInject", l.findVirtual(MoonriseOverlayBackend.class, "bridgeAddInject",
                    MethodType.methodType(long.class, World.class, NamespacedKey.class, int[].class, boolean.class, String.class, String.class)).bindTo(this));
            m.put("addHide", l.findVirtual(MoonriseOverlayBackend.class, "bridgeAddHide",
                    MethodType.methodType(long.class, World.class, NamespacedKey.class, int[].class, boolean.class, String.class, String.class)).bindTo(this));
            m.put("addReplace", l.findVirtual(MoonriseOverlayBackend.class, "bridgeAddReplace",
                    MethodType.methodType(long[].class, World.class, NamespacedKey.class, NamespacedKey.class, int[].class, boolean.class, String.class, String.class)).bindTo(this));
            m.put("removeById", l.findVirtual(MoonriseOverlayBackend.class, "bridgeRemoveById",
                    MethodType.methodType(boolean.class, World.class, long.class)).bindTo(this));
            m.put("isRuleActive", l.findVirtual(MoonriseOverlayBackend.class, "bridgeIsRuleActive",
                    MethodType.methodType(boolean.class, World.class, long.class)).bindTo(this));
            m.put("clearWorld", l.findVirtual(MoonriseOverlayBackend.class, "clearWorld",
                    MethodType.methodType(void.class, World.class)).bindTo(this));
            m.put("clearAll", l.findVirtual(MoonriseOverlayBackend.class, "clearAll",
                    MethodType.methodType(void.class)).bindTo(this));
            m.put("clearBox", l.findVirtual(MoonriseOverlayBackend.class, "bridgeClearBox",
                    MethodType.methodType(int.class, World.class, int[].class)).bindTo(this));
            m.put("clearOwnerWorld", l.findVirtual(MoonriseOverlayBackend.class, "clearOwnerWorld",
                    MethodType.methodType(int.class, World.class, String.class)).bindTo(this));
            m.put("clearOwnerBox", l.findVirtual(MoonriseOverlayBackend.class, "bridgeClearOwnerBox",
                    MethodType.methodType(int.class, World.class, int[].class, String.class)).bindTo(this));
            m.put("clearOwnerAll", l.findVirtual(MoonriseOverlayBackend.class, "clearOwnerAllWorlds",
                    MethodType.methodType(int.class, String.class)).bindTo(this));
            m.put("uninstall", l.findVirtual(MoonriseOverlayBackend.class, "uninstall",
                    MethodType.methodType(boolean.class, World.class)).bindTo(this));
            m.put("uninstallAll", l.findVirtual(MoonriseOverlayBackend.class, "uninstallAll",
                    MethodType.methodType(int.class)).bindTo(this));
            m.put("retain", l.findVirtual(MoonriseOverlayBackend.class, "retainShared",
                    MethodType.methodType(int.class)).bindTo(this));
            m.put("release", l.findVirtual(MoonriseOverlayBackend.class, "releaseShared",
                    MethodType.methodType(int.class)).bindTo(this));
            this.exportedBridge = Collections.unmodifiableMap(m);
            return this.exportedBridge;
        } catch (Throwable t) { throw new RuntimeException("Failed to export shared overlay bridge", t); }
    }

    private static Field getServerLevelStructMgrField() throws Exception {
        Field f = cachedServerLevelStructMgrField;
        if (f != null) return f;
        f = Class.forName("net.minecraft.server.level.ServerLevel").getDeclaredField("structureManager");
        f.setAccessible(true);
        cachedServerLevelStructMgrField = f;
        return f;
    }

    static StructureBox worldBounds(World w) { return new StructureBox(-30_000_000, w.getMinHeight(), -30_000_000, 30_000_000, w.getMaxHeight() - 1, 30_000_000); }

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
                if (!origMgr.getClass().equals(clsStructMgr)) {
                    throw new IllegalStateException("ServerLevel.structureManager on " + name + " is already proxied by "
                            + origMgr.getClass().getName() + "; use MoonriseStructureEngine.acquireOrCreate(plugin) to share the proxy.");
                }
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
