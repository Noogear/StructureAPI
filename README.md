# StructureAPI

**v1.0.0** · **[简体中文](README.zh-CN.md)**

A chunk-structure manipulation library for Paper / Folia (1.21.4 – 26.3). It edits structure data in memory
and on disk directly, and makes vanilla mob spawning work in the modified structures. No WorldEdit / FAWE
dependency, compiled for Java 21.

## Modules

- `structure-api` — public interfaces, depends only on `paper-api`, no NMS / ASM.
- `structure-moonrise` — Paper / Folia implementation built on Moonrise plus runtime ASM; outside code only
  needs `MoonriseStructureEngine`.
- `structure-plugin` — standalone plugin wrapper that registers `StructureAPI.Provider` on enable.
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

Available actions: `inject(key)`, `hide(key)`, `replace(from, to)`, `clearAll()`.

### 3. Permanent edit (automatic HOT/COLD routing)

Loaded chunks are mutated directly on their `RegionScheduler` thread; unloaded chunks are read and written
through `MoonriseRegionFileIO` without ever being loaded.

```java
StructureHandle handle = StructureAPI.of(chunk1, chunk2)
    .edit()
    .hybrid() // default; also .memoryOnly() or .diskOnly()
    .replace(outpost, swampHut)
    .apply()
    .join();

OperationReport report = handle.report();
```

Available edits: `inject(key)`, `replace(from, to)`, `remove(key)`, `clear()`.

### 4. Snapshots and handle serialization

The library deliberately ships no storage backend. To roll back, or to keep state across restarts, export the
bytes and store them yourself (file, SQL, Redis, PDC, …):

```java
// export / restore a structure snapshot
StructureSnapshot snapshot = target.snapshot().join();
byte[] snapBytes = snapshot.toBytes(); // or snapshot.toBase64()

// ... apply your changes ...

target.restore(StructureSnapshot.fromBytes(snapBytes)).join();
```

A `StructureHandle` is serializable as well, so the same targets can be operated on again after a restart:

```java
byte[] handleBytes = handle.toBytes(); // or handle.toBase64()

// after restart
StructureHandle restored = StructureAPI.handleFromBytes(handleBytes);
restored.reset().join();
StructureTarget targetAgain = restored.target();
```

### 5. Resetting to vanilla structure layout

Clears custom structures and re-runs `ChunkGenerator#createStructures` with the current world seed:

```java
StructureAPI.of(world).reset().join();
StructureAPI.of(world, box).reset().join();
StructureAPI.of(chunk1, chunk2).reset().join();
```

### 6. Scanning structures and inspecting spawn tables

```java
// scan existing structures in the target (cold chunks use streaming ChunkScanAccess, skipping block/light data)
Map<ChunkCoord, Set<NamespacedKey>> structures = target.scan().join();

// query the actual mob list vanilla's NaturalSpawner would produce at a position
List<String> mobs = StructureAPI.spawnsAt(location, SpawnCategory.MONSTER).join();
```

### 7. Custom assembly

To change the cold-chunk IO concurrency limit, or to plug in your own block pasting implementation
(e.g. FAWE on Paper, a region-aware writer on Folia):

```java
StructureAPI api = MoonriseStructureEngine.builder(plugin, 128)
    .blocks(customBlockBackend)
    .build();
```

## Caveats

- **Ocean monument (`minecraft:monument`)**: when reloading `OceanMonumentStructure` from disk, vanilla recomputes
  the pieces and pins the height to `Y = 39..61`; keep the edited box inside that range.
- **Nether fortress (`minecraft:fortress`)**: vanilla's spawn logic additionally requires nether bricks below the
  spawn position when testing the outer bounding box (not the child pieces).
- **Offline batch editing**: with the server stopped you can edit `.mca` files directly (note the 26.1+ path
  `world/dimensions/minecraft/overworld/region`):

```bash
python3 tools/mca_structure_tool.py inject \
  --region-dir world/dimensions/minecraft/overworld/region \
  --structure minecraft:monument \
  --box 64,39,64,79,61,79
```

---

**[简体中文](README.zh-CN.md)**
