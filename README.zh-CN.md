# StructureAPI

**v1.0.0** · **[English](README.md)**

Paper / Folia (1.21.4 – 26.3) 的区块结构操作库，支持直接修改内存和磁盘中的结构数据并触发原版生物刷新。
不依赖 WorldEdit / FAWE，编译目标 Java 21。

## 模块

- `structure-api`：公共接口，只依赖 `paper-api`，不含 NMS / ASM。
- `structure-moonrise`：基于 Moonrise 与运行时 ASM 的 Paper / Folia 实现，外部只需要接触 `MoonriseStructureEngine`。
- `structure-plugin`：独立插件包装，启用后自动注册 `StructureAPI.Provider`。
- `tools/mca_structure_tool.py`：关服离线批处理 `.mca` 用的 Python 脚本。

## 引入与构建

```bash
./gradlew build
```

业务插件只需依赖 `structure-api`（运行期由 `structure-plugin` 提供实现），或者把 `structure-moonrise`
一起打进自己的插件并手动注册：

```java
StructureAPI.Provider.register(MoonriseStructureEngine.createDefault(plugin));
```

## 基本用法

### 1. 构造目标 (`StructureTarget`)

所有操作先通过 `StructureAPI.of(...)` 选定作用域：

```java
StructureTarget worldTarget  = StructureAPI.of(world);
StructureTarget regionTarget = StructureAPI.of(pos1, pos2);          // 两个 Location
StructureTarget boxTarget    = StructureAPI.of(world, box);          // StructureBox
StructureTarget singleChunk  = StructureAPI.of(chunk);               // 单个 Chunk
StructureTarget multiChunks  = StructureAPI.of(chunk1, chunk2);      // 多个 Chunk
StructureTarget chunkList    = StructureAPI.of(chunks);              // Collection<Chunk>
StructureTarget byCoords     = StructureAPI.of(world, 5, 5);         // 区块坐标
StructureTarget coordList    = StructureAPI.of(world, chunkCoords);  // Collection<ChunkCoord>
```

### 2. 临时覆盖（不写盘）

通过代理 `ServerLevel.structureManager` 实现，不改 `ChunkAccess`，即使发生 auto-save 或进程异常退出
也不会把临时结构写进存档。

```java
NamespacedKey outpost  = NamespacedKey.minecraft("pillager_outpost");
NamespacedKey swampHut = NamespacedKey.minecraft("swamp_hut");

OverlayHandle handle = StructureAPI.of(world, box)
    .overlay()
    .replace(outpost, swampHut);

// 随时撤销
handle.revoke();
```

`OverlayHandle` 实现了 `AutoCloseable`，也可以用 `try-with-resources`：

```java
try (OverlayHandle h = StructureAPI.of(chunk).overlay().inject(swampHut)) {
    // ...
}
```

可用方法：`inject(key)`、`hide(key)`、`replace(from, to)`、`clearAll()`。

### 3. 永久修改（热/冷区块自动分流）

已加载区块在对应 `RegionScheduler` 线程直接改 `ChunkAccess`；未加载区块通过 `MoonriseRegionFileIO`
异步读写 NBT，不触发区块加载。

```java
StructureHandle handle = StructureAPI.of(chunk1, chunk2)
    .edit()
    .hybrid() // 默认；也可选 .memoryOnly() 或 .diskOnly()
    .replace(outpost, swampHut)
    .apply()
    .join();

OperationReport report = handle.report();
```

可用编辑动作：`inject(key)`、`replace(from, to)`、`remove(key)`、`clear()`。

### 4. 快照与句柄序列化

库本身不做持久化存储，需要撤回或跨重启保留状态时，直接导出字节数组自己存
（文件、SQL、Redis、PDC 等均可）：

```java
// 导出 / 还原结构快照
StructureSnapshot snapshot = target.snapshot().join();
byte[] snapBytes = snapshot.toBytes(); // 或 snapshot.toBase64()

// ... 执行覆盖修改 ...

target.restore(StructureSnapshot.fromBytes(snapBytes)).join();
```

`StructureHandle` 同样支持序列化，重启后反序列化即可继续对同一批目标执行操作：

```java
byte[] handleBytes = handle.toBytes(); // 或 handle.toBase64()

// 重启后
StructureHandle restored = StructureAPI.handleFromBytes(handleBytes);
restored.reset().join();
StructureTarget targetAgain = restored.target();
```

### 5. 恢复为原版初始结构

清空自定义结构并按当前世界种子重新运行 `ChunkGenerator#createStructures`：

```java
StructureAPI.of(world).reset().join();
StructureAPI.of(world, box).reset().join();
StructureAPI.of(chunk1, chunk2).reset().join();
```

### 6. 扫描结构与检查刷怪表

```java
// 扫描目标内已有结构（冷区块走 ChunkScanAccess 流式读取，跳过方块和光照段）
Map<ChunkCoord, Set<NamespacedKey>> structures = target.scan().join();

// 查询原版 NaturalSpawner 在指定位置的实际生物刷新列表
List<String> mobs = StructureAPI.spawnsAt(location, SpawnCategory.MONSTER).join();
```

### 7. 自定义组装

如需调整冷区块并发 IO 上限，或挂接自己的方块粘贴实现（例如 Paper 上接 FAWE、Folia 上接分块写入器）：

```java
StructureAPI api = MoonriseStructureEngine.builder(plugin, 128)
    .blocks(customBlockBackend)
    .build();
```

## 注意事项

- **海底神殿 (`minecraft:monument`)**：原版在从磁盘重载 `OceanMonumentStructure` 时会重算结构片，
  高度会被固定在 `Y = 39..61`，覆盖区域尽量落在这个区间内。
- **下界要塞 (`minecraft:fortress`)**：原版刷怪逻辑在大包围盒（非子片）判定时额外要求生成点下方为下界砖。
- **离线批处理**：停服状态下可直接用脚本改 `.mca`（26.1+ 路径在 `world/dimensions/minecraft/overworld/region`）：

```bash
python3 tools/mca_structure_tool.py inject \
  --region-dir world/dimensions/minecraft/overworld/region \
  --structure minecraft:monument \
  --box 64,39,64,79,61,79
```

---

**[English](README.md)**
