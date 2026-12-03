# StructureAPI

**v1.0.0** · **[简体中文](README.zh-CN.md)**

A chunk-structure manipulation library for Paper / Folia (1.21.4 – 26.3). It edits structure data in memory
and on disk directly, and makes vanilla mob spawning work in the modified structures. No WorldEdit / FAWE
dependency, compiled for Java 21 (compatible with Java 25 runtimes).

## Modules

- `structure-api` — public interfaces, depends only on `paper-api`, no NMS / ASM.
- `structure-moonrise` — Paper / Folia implementation built on Moonrise plus runtime ASM; outside code only
  needs `MoonriseStructureEngine`.
- `structure-plugin` — standalone plugin wrapper (`./gradlew build` bundles `structure-api` and
  `structure-moonrise` into a ready-to-drop JAR) that registers `StructureAPI.Provider` on enable.
- `tools/mca_structure_tool.py` — offline Python script for batch editing `.mca` files while the server is down.

## Building and depending on it

```bash
./gradlew build
```

A consumer plugin only needs `structure-api` (the implementation is provided at runtime by `structure-plugin`),
or it can bundle `structure-moonrise` into itself and register the engine manually:

```java
StructureAPI.Provider.register(MoonriseStructureEngine.createDefault(plugin));
```

## How It Works

StructureAPI supports two modes — **Temporary Overlay** (`overlay`) and **Permanent Edit** (`edit`) — with
permanent edits automatically routed across **HOT** (in-memory) and **COLD** (on-disk) paths:

| Mode / Path | Where state lives | Loads chunk? | Survives chunk unload/reload? | Survives restart? | Best for |
|---|---|---|---|---|---|
| **Temporary (`overlay`)** | In-memory spatial index inside the world-level `ServerLevel.structureManager` ASM proxy | No | **Yes** (bound to the world proxy) | No (zero disk writes) | Temporary events, mob-free zones, sky Ocean Monuments (`Y > 61`) |
| **Permanent · HOT** | Live `ChunkAccess` in memory (`markUnsaved()` flushes via vanilla save) | Already loaded | **Yes** | **Yes** | Active areas near players |
| **Permanent · COLD** | `.mca` region files via async `MoonriseRegionFileIO` NBT read/write | **No** | **Yes** | **Yes** | Large-scale offline/unloaded edits with zero chunk-load cost |

- **Automatic HOT/COLD routing**: Moonrise's `ChunkHolderManager` classifies each chunk in O(1) — HOT chunks run on
  their owning `RegionScheduler`, while COLD chunks use a non-blocking async IO queue serialized per chunk to
  prevent concurrent lost updates. Use `.memoryOnly()` or `.diskOnly()` to restrict routing explicitly.
- **Race promotion**: if a COLD chunk is loaded into memory while its disk IO is in flight, the engine
  automatically promotes the mutation onto the chunk's `RegionScheduler` thread to keep memory and disk consistent.

## Basic usage

### 1. Building a target (`StructureTarget`)

Every operation starts by selecting a scope through `StructureAPI.of(...)`:

```java
StructureTarget worldTarget  = StructureAPI.of(world);
StructureTarget regionTarget = StructureAPI.of(pos1, pos2);          // two Locations
StructureTarget boxTarget    = StructureAPI.of(world, box);          // StructureBox
StructureTarget singleChunk  = StructureAPI.of(chunk);               // single Chunk
StructureTarget multiChunks  = StructureAPI.of(chunk1, chunk2);      // several Chunks
StructureTarget chunkList    = StructureAPI.of(chunks);              // Collection<Chunk>
StructureTarget byCoords     = StructureAPI.of(world, 5, 5);         // chunk coordinates
StructureTarget coordList    = StructureAPI.of(world, chunkCoords);  // Collection<ChunkCoord>
```

### 2. Temporary overlay (no disk writes)

Implemented by proxying `ServerLevel.structureManager` rather than editing `ChunkAccess`, so neither auto-save
nor a crash can leak temporary structures into the save file.

```java
NamespacedKey outpost  = NamespacedKey.minecraft("pillager_outpost");
NamespacedKey swampHut = NamespacedKey.minecraft("swamp_hut");

OverlayHandle handle = StructureAPI.of(world, box)
    .overlay()
    .replace(outpost, swampHut);

// revoke at any time
handle.revoke();
```

`OverlayHandle` implements `AutoCloseable`, so `try-with-resources` works too:

```java
try (OverlayHandle h = StructureAPI.of(chunk).overlay().inject(swampHut)) {
    // ...
}
```

Available actions: `inject(key)`, `hide(key)`, `replace(from, to)`, `clearAll()`, plus the optional
`visibleToBukkitApi()` toggle (off by default; when enabled, Paper's `Chunk#getStructures()` and
`World#getStructures(...)` also reflect the temporary overlay):

```java
// One-click temporary restore:
int removed = StructureAPI.of(world, box).overlay().clearScope();     // revokes rules intersecting box, returns count
boolean restored = StructureAPI.of(world).overlay().restoreVanilla(); // clears world rules and uninstalls the ASM proxy
int worlds = StructureAPI.Provider.get().overlays().uninstallAll();   // uninstalls ASM proxies across all worlds

// Optional: expose this temporary overlay to Paper's chunk.getStructures() API
OverlayHandle visible = StructureAPI.of(world, box)
    .overlay()
    .visibleToBukkitApi()
    .inject(swampHut);
```

### 3. Permanent edit (automatic HOT/COLD routing)

Loaded chunks are mutated directly on their `RegionScheduler` thread; unloaded chunks are read and written
through `MoonriseRegionFileIO` without ever being loaded.

```java
StructureAPI.of(chunk1, chunk2)
    .edit()
    .hybrid() // default; also .memoryOnly() or .diskOnly()
    .replace(outpost, swampHut)
    .apply()
    .thenAccept(handle -> {
        OperationReport report = handle.report();
        plugin.getLogger().info("Done: " + report);
    });
```

Available edits: `inject(key)`, `replace(from, to)`, `remove(key)`, `clear()`.

### 4. Snapshots and handle serialization

The library deliberately ships no storage backend. To roll back, or to keep state across restarts, export the
bytes and store them yourself (file, SQL, Redis, PDC, …):

```java
// export / restore a structure snapshot (use callback or async thread)
target.snapshot().thenAccept(snapshot -> {
    byte[] snapBytes = snapshot.toBytes(); // or snapshot.toBase64()
    // ... persist and restore later ...
    target.restore(StructureSnapshot.fromBytes(snapBytes));
});
```

A `StructureHandle` is serializable as well, so the same targets can be operated on again after a restart:

```java
byte[] handleBytes = handle.toBytes(); // or handle.toBase64()

// after restart
StructureHandle restored = StructureAPI.handleFromBytes(handleBytes);
restored.reset();
StructureTarget targetAgain = restored.target();
```

### 5. Resetting to vanilla structure layout

Clears custom structures and re-runs `ChunkGenerator#createStructures` with the current world seed:

```java
StructureAPI.of(world).reset();
StructureAPI.of(world, box).reset();
StructureAPI.of(chunk1, chunk2).reset();
```

### 6. Scanning structures and inspecting spawn tables

```java
// scan existing structures (HOT chunks dispatch to RegionScheduler; COLD chunks use streaming ChunkScanAccess)
target.scan().thenAccept(structures -> { /* Map<ChunkCoord, Set<NamespacedKey>> */ });

// query the actual mob list vanilla's NaturalSpawner would produce at a position
StructureAPI.spawnsAt(location, SpawnCategory.MONSTER).thenAccept(mobs -> { /* List<String> */ });
```

### 7. Custom assembly

To change the cold-chunk IO concurrency limit, or to plug in your own block pasting implementation
(e.g. FAWE on Paper, a region-aware writer on Folia):

```java
StructureAPI api = MoonriseStructureEngine.builder(plugin, 128)
    .blocks(customBlockBackend)
    .build();
```

---

## Thread Safety Cheat Sheet (Paper & Folia)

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
    StructureAPI.of(event.getChunk())
        .edit()
        .inject(swampHut)
        .apply()
        .thenAccept(handle ->
            player.getScheduler().run(plugin, t ->
                player.sendMessage("Updated: " + handle.report().hotModified()), null)
        );
}

// ✅ RIGHT (Option B): call .join() from an async thread
Bukkit.getAsyncScheduler().runNow(plugin, task -> {
    StructureHandle handle = StructureAPI.of(world, box).edit().inject(swampHut).apply().join();
    Map<ChunkCoord, Set<NamespacedKey>> map = handle.target().scan().join();
});
```

### 2. Overlays are thread-safe; newer rules override older rules

```java
// ✅ Safe from any thread concurrently (reserved synthetic keyspace prevents chunk-load leaks on revoke)
OverlayHandle h1 = StructureAPI.of(world, box).overlay().inject(swampHut);
OverlayHandle h2 = StructureAPI.of(world, box).overlay().replace(swampHut, outpost);
// Spawns pillagers here because h2 was registered after h1

h2.revoke(); // automatically falls back to h1 (witches); double revoke() is idempotent
h1.revoke();
```

### 3. Pin chunks for `MEMORY_ONLY`, or prefer the default `HYBRID`

```java
// ❌ WRONG: without a ticket, Folia / 26.3 may evict a chunk before MEMORY_ONLY runs
world.getChunkAtAsync(cx, cz, true).thenAccept(chunk ->
    StructureAPI.of(world, List.of(new ChunkCoord(cx, cz), new ChunkCoord(cx + 1, cz - 1)))
        .edit().memoryOnly().inject(swampHut).apply()
);

// ✅ RIGHT (Option A): use .hybrid() (default) — handles HOT & COLD safely with per-chunk cold serialization
StructureAPI.of(world, coords).edit().hybrid().inject(swampHut).apply();

// ✅ RIGHT (Option B): if you specifically need .memoryOnly(), hold a plugin chunk ticket
Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
    world.addPluginChunkTicket(cx, cz, plugin);
    StructureAPI.of(world, cx, cz).edit().memoryOnly().inject(swampHut).apply()
        .whenComplete((h, err) ->
            Bukkit.getRegionScheduler().execute(plugin, world, cx, cz,
                () -> world.removePluginChunkTicket(cx, cz, plugin)));
});
```

### 4. Custom `BlockMutationBackend` must hop to `RegionScheduler` before touching blocks

```java
// ✅ RIGHT: applyBlocks may be called from async/IO threads — dispatch block writes per chunk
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

---

## Structure-Specific Notes & Caveats

Not all vanilla structures modify `NaturalSpawner` spawn tables. Verified behavior across Paper & Folia (1.21.4 and 26.3):

| Structure | Natural Spawning Effect | Caveats |
|---|---|---|
| **Ocean Monument** (`monument`) | Monsters become Guardians; suppresses Glow Squids & Axolotls | **Permanent edit height limit**: on disk reload, vanilla recomputes pieces and pins height to **`Y = 39..61`**. For sky guardian farms (e.g. `Y = 100..120`), use **Overlay** mode |
| **Nether Fortress** (`fortress`) | Monsters become Blazes, Zombified Piglins, Wither Skeletons, Skeletons, Magma Cubes | StructureAPI's synthetic piece covers the entire `StructureBox`, matching vanilla's `structureHasPieceAt` **without requiring Nether Bricks below**. Works in Overworld & Nether |
| **Swamp Hut** (`swamp_hut`) | Monsters become Witches; Animals become Cats | Works across Overworld, Nether, and The End; exact 1×1×1 block bounds |
| **Pillager Outpost** (`pillager_outpost`) | Monsters become Pillagers | Replaces normal monster spawns immediately inside the box |
| **Ancient City** (`ancient_city`) | Empty monster table (blocks all natural monster spawns) | Useful for creating mob-free safe zones |
| **Trial Chambers** (`trial_chambers`) | Empty monster & animal tables (blocks natural spawns) | Breezes and trial mobs come from Trial Spawner blocks, not `NaturalSpawner` |
| **Worldgen-only structures** (`mansion`, `bastion_remnant`, `end_city`, `stronghold`, `igloo`, `village_*`, `mineshaft*`, and the 18 `abandoned_camp_*` variants in 26.3) | No `NaturalSpawner` override (falls back to biome spawns) | Their signature mobs (evokers, vindicators, piglin brutes, shulkers, etc.) spawn once during worldgen; `scan()` and `/locate` still recognize injected structures normally |

### Offline `.mca` batch editing

With the server stopped you can edit `.mca` files directly (26.1+ path `world/dimensions/minecraft/overworld/region`,
1.21.x path `world/region`):

```bash
python3 tools/mca_structure_tool.py inject \
  --region-dir world/dimensions/minecraft/overworld/region \
  --structure minecraft:monument \
  --box 64,39,64,79,61,79
```

---

**[简体中文](README.zh-CN.md)**
