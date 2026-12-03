# StructureAPI

**v1.0.0** · **[English](README.md)**

Paper / Folia (1.21.4 – 26.3) 的区块结构操作库，支持直接修改内存和磁盘中的结构数据并触发原版生物刷新。
不依赖 WorldEdit / FAWE，编译目标 Java 21（兼容 Java 25 运行时）。

## 模块

- `structure-api`：公共接口，只依赖 `paper-api`，不含 NMS / ASM。
- `structure-moonrise`：基于 Moonrise 与运行时 ASM 的 Paper / Folia 实现，外部只需要接触 `MoonriseStructureEngine`。
- `structure-plugin`：独立插件包装（`./gradlew build` 会自动合入 `structure-api` 与 `structure-moonrise` 生成独立 JAR），启用后自动注册 `StructureAPI.Provider`。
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

## 核心原理速览

StructureAPI 提供**临时覆盖（Overlay）**与**永久修改（Edit）**两种工作模式，后者内部再按区块状态自动分为**热（HOT）**与**冷（COLD）**两条通道：

| 模式 / 通道 | 数据存放位置 | 是否触发区块加载 | 区块卸载重载后 | 关服重启后 | 适用场景 |
|---|---|---|---|---|---|
| **临时模式 (`overlay`)** | 世界级 `ServerLevel.structureManager` 的 ASM 代理内存表 | 否 | **继续生效**（规则绑在世界代理上） | 自动清空、零残留 | 临时活动区、无怪安全区、高空海底神殿（`Y > 61`） |
| **永久模式 · 热区块 (`HOT`)** | 内存中的 `ChunkAccess`（标记未保存，随原版落盘） | 已在内存中 | **永久生效** | **永久生效** | 在线玩家附近或已加载区域的永久结构改造 |
| **永久模式 · 冷区块 (`COLD`)** | 磁盘 `.mca` 区域文件（经 `MoonriseRegionFileIO` 异步读写 NBT） | **否** | **永久生效** | **永久生效** | 大范围无人区批改，零加载开销 |

- **冷热自动分流**：永久模式下通过 Moonrise `ChunkHolderManager` 判定区块是否驻留内存——热区块派发至对应 `RegionScheduler` 线程安全修改，冷区块走非阻塞异步 IO 队列且同区块自动串行防覆盖；也可通过 `.memoryOnly()` / `.diskOnly()` 手动限定通道。
- **冷热竞争晋升（Race Promotion）**：若冷区块在异步 IO 读写期间恰好被玩家或插件加载进内存，引擎会自动将本次修改晋升到该区块的 `RegionScheduler` 线程执行热写入，避免磁盘与内存状态撕裂。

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

可用方法：`inject(key)`、`hide(key)`、`replace(from, to)`、`clearAll()`，以及可选开关 `visibleToBukkitApi()`（默认关闭；开启后 `Chunk#getStructures()` 与 `World#getStructures(...)` 也能查到/隐藏该临时覆盖）：

```java
// 一键还原临时覆盖：
int removed = StructureAPI.of(world, box).overlay().clearScope();    // 仅撤回该区域内规则，返回撤销条数
boolean restored = StructureAPI.of(world).overlay().restoreVanilla(); // 清空该世界规则并卸载 ASM 代理，还原原版 StructureManager
int worlds = StructureAPI.Provider.get().overlays().uninstallAll();   // 一键卸载所有世界的 ASM 代理，返回还原世界数

// 可选：让 Paper/Bukkit 的 chunk.getStructures() 也能查到该临时结构
OverlayHandle visible = StructureAPI.of(world, box)
    .overlay()
    .visibleToBukkitApi()
    .inject(swampHut);
```

### 3. 永久修改（热/冷区块自动分流）

已加载区块在对应 `RegionScheduler` 线程直接改 `ChunkAccess`；未加载区块通过 `MoonriseRegionFileIO`
异步读写 NBT，不触发区块加载。

```java
StructureAPI.of(chunk1, chunk2)
    .edit()
    .hybrid() // 默认；也可选 .memoryOnly() 或 .diskOnly()
    .replace(outpost, swampHut)
    .apply()
    .thenAccept(handle -> {
        OperationReport report = handle.report();
        plugin.getLogger().info("Done: " + report);
    });
```

可用编辑动作：`inject(key)`、`replace(from, to)`、`remove(key)`、`clear()`。

### 4. 快照与句柄序列化

库本身不做持久化存储，需要撤回或跨重启保留状态时，直接导出字节数组自己存
（文件、SQL、Redis、PDC 等均可）：

```java
// 导出 / 还原结构快照（在异步线程或回调中使用）
target.snapshot().thenAccept(snapshot -> {
    byte[] snapBytes = snapshot.toBytes(); // 或 snapshot.toBase64()
    // ... 存盘后随时还原 ...
    target.restore(StructureSnapshot.fromBytes(snapBytes));
});
```

`StructureHandle` 同样支持序列化，重启后反序列化即可继续对同一批目标执行操作：

```java
byte[] handleBytes = handle.toBytes(); // 或 handle.toBase64()

// 重启后
StructureHandle restored = StructureAPI.handleFromBytes(handleBytes);
restored.reset();
StructureTarget targetAgain = restored.target();
```

### 5. 恢复为原版初始结构

清空自定义结构并按当前世界种子重新运行 `ChunkGenerator#createStructures`：

```java
StructureAPI.of(world).reset();
StructureAPI.of(world, box).reset();
StructureAPI.of(chunk1, chunk2).reset();
```

### 6. 扫描结构与检查刷怪表

```java
// 扫描目标内已有结构（热区块自动切到 RegionScheduler，冷区块走流式 ChunkScanAccess）
target.scan().thenAccept(structures -> { /* Map<ChunkCoord, Set<NamespacedKey>> */ });

// 查询原版 NaturalSpawner 在指定位置的实际生物刷新列表
StructureAPI.spawnsAt(location, SpawnCategory.MONSTER).thenAccept(mobs -> { /* List<String> */ });
```

### 7. 自定义组装

如需调整冷区块并发 IO 上限，或挂接自己的方块粘贴实现（例如 Paper 上接 FAWE、Folia 上接分块写入器）：

```java
StructureAPI api = MoonriseStructureEngine.builder(plugin, 128)
    .blocks(customBlockBackend)
    .build();
```

---

## 线程安全代码速查（Paper & Folia）

### 1. 不要在主线程 / `RegionScheduler` 线程上调用 `.join()`

```java
// ❌ 错误：在命令、事件监听或 RegionScheduler 回调中直接 .join() 会死锁！
@EventHandler
public void onInteract(PlayerInteractEvent event) {
    StructureAPI.of(event.getChunk()).edit().inject(swampHut).apply().join(); // DEADLOCK!
}

// ✅ 正确方式 A：直接用异步回调（推荐，Paper & Folia 通用）
@EventHandler
public void onInteract(PlayerInteractEvent event) {
    Player player = event.getPlayer();
    StructureAPI.of(event.getChunk())
        .edit()
        .inject(swampHut)
        .apply()
        .thenAccept(handle ->
            player.getScheduler().run(plugin, t ->
                player.sendMessage("修改完成: " + handle.report().hotModified()), null)
        );
}

// ✅ 正确方式 B：在异步线程里使用 .join()
Bukkit.getAsyncScheduler().runNow(plugin, task -> {
    StructureHandle handle = StructureAPI.of(world, box).edit().inject(swampHut).apply().join();
    Map<ChunkCoord, Set<NamespacedKey>> map = handle.target().scan().join();
});
```

### 2. Overlay 可在任意线程并发调用，后注册规则覆盖先注册规则

```java
// ✅ 任意线程安全：多线程同时 inject / revoke 不会泄漏合成键，也不会触发 Folia TickThread 报错
OverlayHandle h1 = StructureAPI.of(world, box).overlay().inject(swampHut);
OverlayHandle h2 = StructureAPI.of(world, box).overlay().replace(swampHut, outpost);
// 此时箱内刷怪表为 pillager（后注册的 h2 覆盖了 h1）

h2.revoke(); // 撤销 h2 后自动恢复 h1（女巫）；重复 revoke() 幂等安全
h1.revoke();
```

### 3. `MEMORY_ONLY` 必须先固定区块，否则建议直接用默认的 `HYBRID`

```java
// ❌ 错误：区块刚加载完未加票据，Folia / 26.3 可能在执行前将其卸载导致被 MEMORY_ONLY 跳过
world.getChunkAtAsync(cx, cz, true).thenAccept(chunk ->
    StructureAPI.of(world, List.of(new ChunkCoord(cx, cz), new ChunkCoord(cx + 1, cz - 1)))
        .edit().memoryOnly().inject(swampHut).apply()
);

// ✅ 正确方式 A：直接用 .hybrid()（默认），无论区块热/冷都保证写入且冷写按区块自动串行防覆盖
StructureAPI.of(world, coords).edit().hybrid().inject(swampHut).apply();

// ✅ 正确方式 B：确实只需要 .memoryOnly() 时，先加插件票据固定区块
Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
    world.addPluginChunkTicket(cx, cz, plugin);
    StructureAPI.of(world, cx, cz).edit().memoryOnly().inject(swampHut).apply()
        .whenComplete((h, err) ->
            Bukkit.getRegionScheduler().execute(plugin, world, cx, cz,
                () -> world.removePluginChunkTicket(cx, cz, plugin)));
});
```

### 4. 自定义 `BlockMutationBackend` 必须切回 `RegionScheduler` 改方块

```java
// ✅ 正确：applyBlocks 可能在 IO/异步线程被回调，写方块前必须切回对应区块的 RegionScheduler
BlockMutationBackend safeBlocks = new BlockMutationBackend() {
    @Override
    public CompletableFuture<Void> applyBlocks(World world, StructureScope scope, NamespacedKey key) {
        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        for (ChunkCoord cc : scope.chunks()) {
            CompletableFuture<Void> f = new CompletableFuture<>();
            tasks.add(f);
            Bukkit.getRegionScheduler().execute(plugin, world, cc.x(), cc.z(), () -> {
                try { /* 在此处安全修改该区块方块 */ f.complete(null); }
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

## 不同结构刷怪与注意事项

原版 Minecraft 并非所有结构都会修改自然刷怪表（`NaturalSpawner`）。以下是在 Paper / Folia（1.21.4 与 26.3）全量实测后的行为说明：

| 结构 | 自然刷怪效果 | 注意事项 |
|---|---|---|
| **海底神殿** (`monument`) | 怪物变为守卫者；同时抑制发光鱿鱼与美西螈 | **永久写入限制**：区块卸载重载后原版会重算结构片并将高度锁定到 **`Y = 39..61`**；若要在高空（如 `Y = 100..120`）刷守卫者，必须使用 **Overlay** 模式 |
| **下界要塞** (`fortress`) | 怪物变为烈焰人、僵尸猪灵、凋灵骷髅、骷髅、岩浆怪 | 本库构造的合成结构片覆盖整个 `StructureBox`，盒内任意位置均命中子结构片判定，**无需脚下铺设下界砖**；主世界与下界均生效 |
| **女巫小屋** (`swamp_hut`) | 怪物变为女巫；动物变为猫 | 主世界、下界、末地跨维度注入均生效，包围盒精确到 1×1×1 |
| **掠夺者前哨站** (`pillager_outpost`) | 怪物变为掠夺者 | 注入即生效，覆盖区域内常规怪物刷新表 |
| **远古城市** (`ancient_city`) | 怪物表为空（完全屏蔽自然刷怪） | 适合快速划定无怪安全区 |
| **试炼密室** (`trial_chambers`) | 怪物与动物表均为空（屏蔽自然刷怪） | 旋风人等试炼生物由试炼刷怪笼方块生成，不由自然刷怪表控制 |
| **世界生成类结构**（林地府邸、猪灵堡垒、末地城、要塞、雪屋、村庄、废弃矿井、26.3 的 18 种 `abandoned_camp_*` 等） | 不改变自然刷怪表（回退当前群系刷怪） | 这类结构的特色生物（唤魔者、卫道士、猪灵蛮兵、潜影贝等）仅在世界生成阶段一次性生成；注入后 `scan()` 与 `/locate` 仍可正常识别 |

### 离线批处理 `.mca`

停服状态下可直接用脚本改 `.mca`（26.1+ 路径在 `world/dimensions/minecraft/overworld/region`，1.21.x 在 `world/region`）：

```bash
python3 tools/mca_structure_tool.py inject \
  --region-dir world/dimensions/minecraft/overworld/region \
  --structure minecraft:monument \
  --box 64,39,64,79,61,79
```

---

**[English](README.md)**
