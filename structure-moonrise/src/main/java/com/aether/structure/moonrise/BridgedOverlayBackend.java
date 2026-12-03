package com.aether.structure.moonrise;

import com.aether.structure.api.OverlayHandle;
import com.aether.structure.api.model.StructureBox;
import com.aether.structure.api.spi.OverlayBackend;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight client {@link OverlayBackend} that delegates to an already-installed host
 * {@link MoonriseOverlayBackend} via pure JDK/Bukkit {@link MethodHandle}s published in
 * {@code System.getProperties()}. Guarantees a single ASM proxy across shaded/relocated plugins.
 */
final class BridgedOverlayBackend implements OverlayBackend {

    private final String defaultOwner;
    private final MethodHandle mhAddInject, mhAddHide, mhAddReplace;
    private final MethodHandle mhRemoveById, mhIsRuleActive;
    private final MethodHandle mhClearWorld, mhClearAll, mhClearBox;
    private final MethodHandle mhClearOwnerWorld, mhClearOwnerBox, mhClearOwnerAll;
    private final MethodHandle mhUninstall, mhUninstallAll;
    private final MethodHandle mhRetain, mhRelease;
    private final AtomicBoolean released = new AtomicBoolean(false);

    @SuppressWarnings("unchecked")
    BridgedOverlayBackend(Plugin plugin, Map<?, ?> bridge) {
        this.defaultOwner = Objects.requireNonNull(plugin).getName();
        Map<String, MethodHandle> m = (Map<String, MethodHandle>) bridge;
        this.mhAddInject = Objects.requireNonNull(m.get("addInject"));
        this.mhAddHide = Objects.requireNonNull(m.get("addHide"));
        this.mhAddReplace = Objects.requireNonNull(m.get("addReplace"));
        this.mhRemoveById = Objects.requireNonNull(m.get("removeById"));
        this.mhIsRuleActive = Objects.requireNonNull(m.get("isRuleActive"));
        this.mhClearWorld = Objects.requireNonNull(m.get("clearWorld"));
        this.mhClearAll = Objects.requireNonNull(m.get("clearAll"));
        this.mhClearBox = Objects.requireNonNull(m.get("clearBox"));
        this.mhClearOwnerWorld = Objects.requireNonNull(m.get("clearOwnerWorld"));
        this.mhClearOwnerBox = Objects.requireNonNull(m.get("clearOwnerBox"));
        this.mhClearOwnerAll = Objects.requireNonNull(m.get("clearOwnerAll"));
        this.mhUninstall = Objects.requireNonNull(m.get("uninstall"));
        this.mhUninstallAll = Objects.requireNonNull(m.get("uninstallAll"));
        this.mhRetain = Objects.requireNonNull(m.get("retain"));
        this.mhRelease = Objects.requireNonNull(m.get("release"));
        try {
            int ignored = (int) mhRetain.invokeExact();
        } catch (Throwable t) { throw new RuntimeException("Failed to retain shared overlay bridge", t); }
    }

    private static int[] toIntBox(StructureBox b) {
        return b == null ? null : new int[]{b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()};
    }

    private String effOwner(String owner) {
        return (owner == null || owner.isBlank()) ? defaultOwner : owner;
    }

    @Override public OverlayHandle inject(World w, NamespacedKey k, StructureBox b) { return inject(w, k, b, false, null, null); }
    @Override public OverlayHandle inject(World w, NamespacedKey k, StructureBox b, boolean vis) { return inject(w, k, b, vis, null, null); }
    @Override public OverlayHandle inject(World w, NamespacedKey k, StructureBox b, boolean vis, String owner, String key) {
        try {
            long id = (long) mhAddInject.invokeExact(w, k, toIntBox(b), vis, effOwner(owner), key);
            return singleHandle(w, id, b != null ? b : MoonriseOverlayBackend.worldBounds(w));
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public OverlayHandle hide(World w, NamespacedKey k, StructureBox b) { return hide(w, k, b, false, null, null); }
    @Override public OverlayHandle hide(World w, NamespacedKey k, StructureBox b, boolean vis) { return hide(w, k, b, vis, null, null); }
    @Override public OverlayHandle hide(World w, NamespacedKey k, StructureBox b, boolean vis, String owner, String key) {
        try {
            long id = (long) mhAddHide.invokeExact(w, k, toIntBox(b), vis, effOwner(owner), key);
            return singleHandle(w, id, b != null ? b : MoonriseOverlayBackend.worldBounds(w));
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    @Override public OverlayHandle replace(World w, NamespacedKey from, NamespacedKey to, StructureBox b) { return replace(w, from, to, b, false, null, null); }
    @Override public OverlayHandle replace(World w, NamespacedKey from, NamespacedKey to, StructureBox b, boolean vis) { return replace(w, from, to, b, vis, null, null); }
    @Override public OverlayHandle replace(World w, NamespacedKey from, NamespacedKey to, StructureBox b, boolean vis, String owner, String key) {
        try {
            long[] ids = (long[]) mhAddReplace.invokeExact(w, from, to, toIntBox(b), vis, effOwner(owner), key);
            long addId = ids[0], hideId = ids[1];
            StructureBox box = b != null ? b : MoonriseOverlayBackend.worldBounds(w);
            AtomicBoolean active = new AtomicBoolean(true);
            return new OverlayHandle() {
                @Override public long id() { return addId; }
                @Override public World world() { return w; }
                @Override public StructureBox bounds() { return box; }
                @Override public boolean isActive() {
                    if (!active.get()) return false;
                    try { return (boolean) mhIsRuleActive.invokeExact(w, addId); } catch (Throwable t) { return false; }
                }
                @Override public void revoke() {
                    if (active.compareAndSet(true, false)) {
                        try {
                            boolean ig1 = (boolean) mhRemoveById.invokeExact(w, addId);
                            if (hideId >= 0) { boolean ig2 = (boolean) mhRemoveById.invokeExact(w, hideId); }
                        } catch (Throwable ignored) {}
                    }
                }
            };
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    private OverlayHandle singleHandle(World w, long id, StructureBox box) {
        AtomicBoolean active = new AtomicBoolean(true);
        return new OverlayHandle() {
            @Override public long id() { return id; }
            @Override public World world() { return w; }
            @Override public StructureBox bounds() { return box; }
            @Override public boolean isActive() {
                if (!active.get()) return false;
                try { return (boolean) mhIsRuleActive.invokeExact(w, id); } catch (Throwable t) { return false; }
            }
            @Override public void revoke() {
                if (active.compareAndSet(true, false)) {
                    try { boolean ignored = (boolean) mhRemoveById.invokeExact(w, id); } catch (Throwable ignored) {}
                }
            }
        };
    }

    @Override public void clearWorld(World w) { try { mhClearWorld.invokeExact(w); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public void clearAll() { try { mhClearAll.invokeExact(); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public int clearBox(World w, StructureBox b) { try { return (int) mhClearBox.invokeExact(w, toIntBox(b)); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public int clearOwnerWorld(World w, String owner) { try { return (int) mhClearOwnerWorld.invokeExact(w, effOwner(owner)); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public int clearOwnerBox(World w, StructureBox b, String owner) { try { return (int) mhClearOwnerBox.invokeExact(w, toIntBox(b), effOwner(owner)); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public int clearOwnerAllWorlds(String owner) { try { return (int) mhClearOwnerAll.invokeExact(effOwner(owner)); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public boolean uninstall(World w) { try { return (boolean) mhUninstall.invokeExact(w); } catch (Throwable t) { throw new RuntimeException(t); } }
    @Override public int uninstallAll() { try { return (int) mhUninstallAll.invokeExact(); } catch (Throwable t) { throw new RuntimeException(t); } }

    int releaseShared() {
        if (released.compareAndSet(false, true)) {
            try {
                clearOwnerAllWorlds(defaultOwner);
                return (int) mhRelease.invokeExact();
            } catch (Throwable ignored) {}
        }
        return 0;
    }
}
