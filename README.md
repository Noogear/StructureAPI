# StructureAPI

[**简体中文**](README.zh-CN.md) · **Paper / Folia**

Chunk-structure manipulation library for Paper & Folia. Supports zero-disk temporary overlays and automatic HOT/COLD permanent edits that drive vanilla mob spawning and structure location checks. Edits structure metadata only — it does not place or modify building blocks automatically.

## Quick Start

```bash
./gradlew build
```

* **Option A (Recommended, shared plugin)**: drop `structure-plugin.jar` into `plugins/`, depend on `structure-api` as `compileOnly`, and declare `depend: [StructureAPI]` in `plugin.yml`.

* **Option B (Embedded / Shaded)**: bundle `structure-moonrise` and call:

```java
// onEnable: reuses existing shared service, or attaches to the JVM shared dispatcher if relocated
MoonriseStructureEngine.acquireOrCreate(this);

// onDisable: reclaims this plugin's rules and decrements refCount (restores vanilla when last user exits)
MoonriseStructureEngine.release(this);
```

## How It Works

StructureAPI provides two modes — **Temporary Overlay** (`overlay`) and **Permanent Edit** (`edit`) — with permanent edits automatically routed across **HOT** (in-memory) and **COLD** (on-disk) paths:

| Mode / Path | Where state lives | Loads chunk? | Survives chunk unload/reload? | Survives restart? | Best for | 
| ----- | ----- | ----- | ----- | ----- | ----- | 
| **Temporary (`overlay`)** | Single world-level `ServerLevel.structureManager` ASM proxy spatial index | No | **Yes** (bound to the world proxy) | No (zero disk writes) | Temporary events, mob-free zones, sky Ocean Monuments (`Y > 61`), multi-plugin overlap | 
| **Permanent · HOT** | Live `ChunkAccess` in memory (`markUnsaved()` flushes via vanilla save) | Already loaded | **Yes** | **Yes** | Active areas near players | 
| **Permanent · COLD** | `.mca` region files via non-blocking async `MoonriseRegionFileIO` NBT IO | **No** | **Yes** | **Yes** | Large-scale unloaded edits without loading chunks | 

* **Automatic HOT/COLD routing & region locality**: Moonrise's `ChunkHolderManager` classifies each chunk in O(1) — HOT chunks run on their owning `RegionScheduler`, while COLD chunks are automatically sorted by `.mca` region (`ChunkCoord.REGION_ORDER`) before entering the non-blocking async IO queue and serialized per chunk to prevent lost updates. Use `.memoryOnly()` or `.diskOnly()` to restrict routing explicitly.

* **Race promotion**: if a COLD chunk is loaded into memory while its disk IO is in flight, the engine automatically promotes the mutation onto the chunk's `RegionScheduler` thread to keep memory and disk consistent.

* **Single shared ASM proxy across plugins**: whether deployed via `structure-plugin` or shaded + relocated by multiple plugins, 3-tier discovery (`Provider` → `ServicesManager` → JVM shared dispatcher) guarantees at most **one** ASM proxy per world, with O(1) fast return on chunks that have no overlays.

## Basic Usage

### 1. Building a target (`StructureTarget`)

```java
StructureTarget worldTarget  = StructureAPI.of(world);
StructureTarget regionTarget = StructureAPI.of(pos1, pos2);          // two Locations (auto-ordered)
StructureTarget boxTarget    = StructureAPI.of(world, box);          // StructureBox
StructureTarget singleChunk  = StructureAPI.of(chunk);               // single Chunk
StructureTarget multiChunks  = StructureAPI.of(chunk1, chunk2);      // several Chunks
StructureTarget chunkList    = StructureAPI.of(chunks);              // Collection<Chunk>
StructureTarget byCoords     = StructureAPI.of(world, 5, 5);         // chunk coords (HOT or COLD)
StructureTarget coordList    = StructureAPI.of(world, chunkCoords);  // Collection<ChunkCoord>
```

### 2. Temporary overlay (zero disk writes)

```java
NamespacedKey outpost  = NamespacedKey.minecraft("pillager_outpost");
NamespacedKey swampHut = NamespacedKey.minecraft("swamp_hut");

OverlayHandle handle = StructureAPI.of(world, box)
    .overlay()
    .visibleToBukkitApi()       // optional: off by default; exposes overlay to Chunk#getStructures()
    .replace(outpost, swampHut);

handle.revoke();                // O(1) revoke (also supports try-with-resources)

// One-click restore:
int removed      = StructureAPI.of(world, box).overlay().clearScope(); // revokes rules intersecting box
boolean restored = StructureAPI.of(world).overlay().restoreVanilla();  // clears world rules & uninstalls ASM proxy
int worlds       = StructureAPI.Provider.get().overlays().uninstallAll();
```

Available actions: `inject(key)`, `hide(key)`, `replace(from, to)`, `clearScope()`, `clearAll()`, `restoreVanilla()`.

### 3. Permanent edit (automatic HOT/COLD routing)

```java
StructureAPI.of(chunk1, chunk2)
    .edit()
    .hybrid()                       // default; also .memoryOnly() or .diskOnly()
    .generateMissingChunks(false)   // optional: default false skips ungenerated chunks; true generates async under limiter
    .replace(outpost, swampHut)
    .apply()
    .thenAccept(handle -> plugin.getLogger().info("Done: " + handle.report()));
```

Available actions: `inject(key)`, `replace(from, to)`, `remove(key)`, `clear()`. Ungenerated chunks can be targeted directly with `overlay()` (activates automatically on first load), are safely skipped by default in `edit()`, and are also skipped by `reset()` without forcing terrain generation.

### 4. Snapshots, handle serialization & resetting structure data

```java
// Export / restore snapshots (byte[] or Base64; store in DB, file, Redis, or PDC)
target.snapshot().thenAccept(snapshot -> {
    byte[] snapBytes = snapshot.toBytes(); // or snapshot.toBase64()
    target.restore(StructureSnapshot.fromBytes(snapBytes));
});

// Restore handle across restarts and reset to seed-native structure metadata (does not restore blocks)
byte[] handleBytes = handle.toBytes();
StructureHandle restored = StructureAPI.handleFromBytes(handleBytes);
restored.reset(); // equivalent to StructureAPI.of(world, box).reset()
```

### 5. Scanning structures & querying spawn tables

```java
// Scan persisted structures (HOT chunks dispatch to RegionScheduler; COLD chunks use streaming ChunkScanAccess)
target.scan().thenAccept(structures -> { /* Map<ChunkCoord, Set<NamespacedKey>> */ });

// Query the actual mob list vanilla's NaturalSpawner produces at a position
StructureAPI.spawnsAt(location, SpawnCategory.MONSTER).thenAccept(mobs -> { /* List<String> */ });
```

### 6. Custom assembly

Use instead of `acquireOrCreate` only when running standalone and customizing cold IO concurrency or plugging in a custom `BlockMutationBackend`:

```java
StructureAPI api = MoonriseStructureEngine.builder(plugin, 128)
    .blocks(customBlockBackend)
    .build();
StructureAPI.Provider.register(api);
```

## Thread Safety & Multi-Plugin Cheat Sheet

### 1. Never call `.join()` on the main thread or a `RegionScheduler` thread

```java
// ❌ WRONG: blocking inside an event/command/RegionScheduler thread deadlocks!
@EventHandler
public void onInteract(PlayerInteractEvent event) {
    StructureAPI.of(event.getChunk()).edit().inject(swampHut).apply().join(); // DEADLOCK!
}

// ✅ RIGHT (Option A): use async callbacks (recommended on both Paper & Folia)
@EventHandler
public void onInteract(PlayerInteractEvent event) {
    Player player = event.getPlayer();
    StructureAPI.of(event.getChunk()).edit().inject(swampHut).apply()
        .thenAccept(handle -> player.getScheduler().run(plugin,
            t -> player.sendMessage("Updated: " + handle.report().hotModified()), null));
}

// ✅ RIGHT (Option B): call .join() from an async thread
Bukkit.getAsyncScheduler().runNow(plugin, task -> {
    StructureHandle handle = StructureAPI.of(world, box).edit().inject(swampHut).apply().join();
    Map<ChunkCoord, Set<NamespacedKey>> map = handle.target().scan().join();
});
```

### 2. Multi-plugin overlay isolation, named-key upsert & concurrency

```java
// ✅ Bind plugin owner + idempotent key:
//    - Safe from any thread concurrently; overlapping rules follow newest-rule-wins
//    - Re-registering the same (owner, key) atomically replaces the old rule without stacking
//    - Rules auto-reclaim on PluginDisableEvent without affecting other plugins
StructureAPI.of(world, box).overlay().owner(pluginA).key("arena_1").inject(swampHut);
StructureAPI.of(world, box).overlay().owner(pluginB).key("arena_1").inject(outpost);

// ✅ Cleans ONLY pluginA's rules (even in partially overlapping boxes, pluginB stays intact)
int removed = StructureAPI.of(world, box).overlay().owner(pluginA).clearScope();
```

### 3. Pin chunks for `MEMORY_ONLY`, or prefer the default `HYBRID`

```java
// ❌ WRONG: without a ticket, Folia or newer Paper builds may evict a chunk before MEMORY_ONLY runs
world.getChunkAtAsync(cx, cz, true).thenAccept(c ->
    StructureAPI.of(world, coords).edit().memoryOnly().inject(swampHut).apply()
);

// ✅ RIGHT (Option A): use .hybrid() (default) — handles HOT & COLD safely with per-chunk cold serialization
StructureAPI.of(world, coords).edit().hybrid().inject(swampHut).apply();

// ✅ RIGHT (Option B): if you specifically need .memoryOnly(), hold a plugin chunk ticket
Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
    world.addPluginChunkTicket(cx, cz, plugin);
    StructureAPI.of(world, cx, cz).edit().memoryOnly().inject(swampHut).apply()
        .whenComplete((h, err) -> Bukkit.getRegionScheduler().execute(plugin, world, cx, cz,
            () -> world.removePluginChunkTicket(cx, cz, plugin)));
});
```

### 4. Custom `BlockMutationBackend` must hop to `RegionScheduler` before touching blocks

```java
// ✅ applyBlocks may be called from async/IO threads — dispatch block writes per chunk
BlockMutationBackend safeBlocks = new BlockMutationBackend() {
    @Override
    public CompletableFuture<Void> applyBlocks(World world, StructureScope scope, NamespacedKey key) {
        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        for (ChunkCoord cc : scope.chunks()) {
            CompletableFuture<Void> f = new CompletableFuture<>();
            tasks.add(f);
            Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                try { /* safe to mutate blocks in (cc.x(), cc.z()) here */ f.complete(null); }
                catch (Throwable t) { f.completeExceptionally(t); }
            });
        }
        return CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0]));
    }
    @Override
    public CompletableFuture<Void> restoreBlocks(World world, StructureScope scope) {
        return CompletableFuture.completedFuture(null);
    }
};
```

### 5. Multi-threaded batch pre-generation / bulk edits: built-in spatial clustering + backpressure

```java
// ❌ WRONG: submitting tens of thousands of ungenerated chunks in one apply() spikes ProtoChunk memory,
//          and hitting overlapping chunks from multiple threads serializes per chunk with zero speedup

// ✅ RIGHT: partition with ChunkCoord.splitByGrid(..., 3) (8x8) or splitByRegion(...) (32x32)
//          and bound in-flight batches with a Semaphore
List<List<ChunkCoord>> batches = ChunkCoord.splitByGrid(allTargetChunks, 3);
Semaphore inflight = new Semaphore(2); // ~128 chunks in flight at once

Bukkit.getAsyncScheduler().runNow(plugin, task -> {
    for (List<ChunkCoord> batch : batches) {
        inflight.acquireUninterruptibly();
        StructureAPI.of(world, batch)
            .edit()
            .hybrid()
            .generateMissingChunks(true) // fans out across Moonrise Chunk Workers & RegionScheduler
            .inject(swampHut)
            .apply()
            .whenComplete((h, err) -> inflight.release());
    }
});
```

## Structure-Specific Notes & Caveats

Not all vanilla structures modify `NaturalSpawner` spawn tables. Verified behavior across Paper & Folia:

| Structure | Natural Spawning Effect | Caveats | 
| ----- | ----- | ----- | 
| **Ocean Monument** (`monument`) | Monsters become Guardians; suppresses Glow Squids & Axolotls | **Permanent edit height limit**: on disk reload, vanilla recomputes pieces and pins height to **`Y = 39..61`**. For sky guardian farms (e.g. `Y = 100..120`), use **Overlay** mode | 
| **Nether Fortress** (`fortress`) | Monsters become Blazes, Zombified Piglins, Wither Skeletons, Skeletons, Magma Cubes | Synthetic child piece covers the entire `StructureBox`, matching vanilla's `structureHasPieceAt` **without requiring Nether Bricks below**. Works in Overworld & Nether | 
| **Swamp Hut** (`swamp_hut`) | Monsters become Witches; Animals become Cats | Works across Overworld, Nether, and The End; exact 1×1×1 block bounds | 
| **Pillager Outpost** (`pillager_outpost`) | Monsters become Pillagers | Replaces normal monster spawns immediately inside the box | 
| **Ancient City** (`ancient_city`) | Empty monster table (blocks all natural monster spawns) | Useful for creating mob-free safe zones | 
| **Trial Chambers** (`trial_chambers`) | Empty monster & animal tables (blocks natural spawns) | Breezes and trial mobs come from Trial Spawner blocks, not `NaturalSpawner` | 
| **Worldgen-only structures** (`mansion`, `bastion_remnant`, `end_city`, `stronghold`, `igloo`, `village_*`, `mineshaft*`, `abandoned_camp_*`, etc.) | No `NaturalSpawner` override (falls back to biome spawns) | Signature mobs (evokers, vindicators, piglin brutes, shulkers, etc.) spawn once during worldgen; `scan()` and `Chunk#getStructures()` (in permanent mode or with `visibleToBukkitApi()`) still recognize injected structures normally | 

## Modules & Offline Tool

* `structure-api` — public interfaces, depends only on `paper-api`, no NMS / ASM.

* `structure-moonrise` — Paper / Folia implementation built on Moonrise and runtime ASM; outside code only needs `MoonriseStructureEngine`.

* `structure-plugin` — standalone plugin wrapper (`./gradlew build` bundles `structure-api` and `structure-moonrise` into a ready-to-drop JAR) that registers the shared service on enable.

* `tools/mca_structure_tool.py` — offline Python script for batch editing `.mca` files while the server is down.

### Offline `.mca` batch editing

With the server stopped you can inject `.mca` files directly (newer worlds use `world/dimensions/minecraft/overworld/region`, older worlds use `world/region`):

```bash
python3 tools/mca_structure_tool.py inject \
  --region-dir world/dimensions/minecraft/overworld/region \
  --structure minecraft:monument \
  --box 64,39,64,79,61,79
```

[**简体中文**](README.zh-CN.md)
