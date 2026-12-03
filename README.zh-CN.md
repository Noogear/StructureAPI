# StructureAPI

**[English](README.md)** · **Paper / Folia**

Paper / Folia 区块结构操作库，支持零落盘临时覆盖与热/冷自动分流持久化修改，直接影响原版生物刷新与结构位置判定。仅操作区块结构元数据，不自动生成或修改建筑方块。

## 快速接入

```bash
./gradlew build
```

- **方式 A（推荐，共享插件）**：服务端放入 `structure-plugin.jar`，业务插件仅 `compileOnly` 依赖 `structure-api`，并在 `plugin.yml` 声明 `depend: [StructureAPI]`。
- **方式 B（嵌入式 / Shade）**：将 `structure-moonrise` 一并打包进插件，启用与卸载时调用：

```java
// onEnable：优先复用已有共享实例，被 relocate 时自动接入 JVM 共享分发器
MoonriseStructureEngine.acquireOrCreate(this);

// onDisable：自动回收本插件规则并递减引用计数（最后一个使用方退出时还原原版 StructureManager）
MoonriseStructureEngine.release(this);
```

## 核心原理速览

StructureAPI 提供**临时覆盖（Overlay）**与**永久修改（Edit）**两种模式，后者按区块当前是否驻留内存自动分为**热（HOT）**与**冷（COLD）**两条通道：

| 模式 / 通道 | 数据存放位置 | 是否触发区块加载 | 区块卸载重载后 | 关服重启后 | 适用场景 |
|---|---|---|---|---|---|
| **临时模式 (`overlay`)** | 世界级 `ServerLevel.structureManager` 的单层 ASM 代理内存空间索引 | 否 | **继续生效**（规则绑在世界代理上） | 自动清空、零残留 | 临时活动区、无怪安全区、高空海底神殿（`Y > 61`）、多插件重叠区 |
| **永久模式 · 热区块 (`HOT`)** | 内存中的 `ChunkAccess`（标记未保存，随原版落盘） | 已在内存中 | **永久生效** | **永久生效** | 在线玩家附近或已加载区域的永久结构改造 |
| **永久模式 · 冷区块 (`COLD`)** | 磁盘 `.mca` 区域文件（经 `MoonriseRegionFileIO` 非阻塞异步读写 NBT） | **否** | **永久生效** | **永久生效** | 大范围无人区批改，不触发区块加载 |

- **冷热自动分流与区域聚簇**：永久模式下通过 Moonrise `ChunkHolderManager` 判定区块状态——热区块派发至所属 `RegionScheduler` 安全修改，冷区块提交前自动按 `.mca` 区域（`ChunkCoord.REGION_ORDER`）排序进入非阻塞异步 IO 队列，同区块自动串行防覆盖；也可通过 `.memoryOnly()` / `.diskOnly()` 手动限定通道。
- **冷热竞争晋升（Race Promotion）**：若冷区块在异步 IO 期间恰好被加载进内存，引擎会自动将本次修改晋升到该区块的 `RegionScheduler` 线程完成热写入，避免内存与磁盘状态撕裂。
- **多插件单层共享代理**：独立部署或被多个插件 Shade + relocate 时，均通过三级探测（`Provider` → `ServicesManager` → JVM 共享分发器）保证每个世界仅挂载 **1 层 ASM 代理**，无覆盖区块 O(1) 快速返回。

## 基本用法

### 1. 构造目标 (`StructureTarget`)

```java
StructureTarget worldTarget  = StructureAPI.of(world);
StructureTarget regionTarget = StructureAPI.of(pos1, pos2);          // 两个 Location（自动排序）
StructureTarget boxTarget    = StructureAPI.of(world, box);          // StructureBox
StructureTarget singleChunk  = StructureAPI.of(chunk);               // 单个 Chunk
StructureTarget multiChunks  = StructureAPI.of(chunk1, chunk2);      // 多个 Chunk
StructureTarget chunkList    = StructureAPI.of(chunks);              // Collection<Chunk>
StructureTarget byCoords     = StructureAPI.of(world, 5, 5);         // 区块坐标（冷/热皆可）
StructureTarget coordList    = StructureAPI.of(world, chunkCoords);  // Collection<ChunkCoord>
```

### 2. 临时覆盖（零落盘）

```java
NamespacedKey outpost  = NamespacedKey.minecraft("pillager_outpost");
NamespacedKey swampHut = NamespacedKey.minecraft("swamp_hut");

OverlayHandle handle = StructureAPI.of(world, box)
    .overlay()
    .visibleToBukkitApi()       // 可选：默认关闭；开启后 Chunk#getStructures() 也能查到
    .replace(outpost, swampHut);

handle.revoke();                // O(1) 撤销（也支持 try-with-resources）

// 一键还原：
int removed      = StructureAPI.of(world, box).overlay().clearScope(); // 撤回该区域内规则，返回撤销条数
boolean restored = StructureAPI.of(world).overlay().restoreVanilla();  // 清空该世界规则并卸载 ASM 代理
int worlds       = StructureAPI.Provider.get().overlays().uninstallAll();
```

可用动作：`inject(key)`、`hide(key)`、`replace(from, to)`、`clearScope()`、`clearAll()`、`restoreVanilla()`。

### 3. 永久修改（热/冷自动分流）

```java
StructureAPI.of(chunk1, chunk2)
    .edit()
    .hybrid()                       // 默认；也可选 .memoryOnly() 或 .diskOnly()
    .generateMissingChunks(false)   // 可选：默认 false 跳过未生成区块；true 则在限流下异步预生成并写入
    .replace(outpost, swampHut)
    .apply()
    .thenAccept(handle -> plugin.getLogger().info("Done: " + handle.report()));
```

可用动作：`inject(key)`、`replace(from, to)`、`remove(key)`、`clear()`。未生成区块在 `overlay()` 下可直接预注册并在首次加载时自动生效；在 `edit()` 默认模式下安全跳过，`reset()` 同样跳过未生成区块而不强制生成地图。

### 4. 快照、句柄序列化与重置结构数据

```java
// 导出 / 还原快照（字节数组或 Base64，自行存数据库/文件/PDC）
target.snapshot().thenAccept(snapshot -> {
    byte[] snapBytes = snapshot.toBytes(); // 或 snapshot.toBase64()
    target.restore(StructureSnapshot.fromBytes(snapBytes));
});

// 跨重启恢复句柄并重置为原版种子结构数据（仅重置结构元数据，不还原方块）
byte[] handleBytes = handle.toBytes();
StructureHandle restored = StructureAPI.handleFromBytes(handleBytes);
restored.reset(); // 等价于 StructureAPI.of(world, box).reset()
```

### 5. 扫描结构与查询刷怪表

```java
// 扫描目标内持久化结构（热区块切 RegionScheduler，冷区块走流式 ChunkScanAccess）
target.scan().thenAccept(structures -> { /* Map<ChunkCoord, Set<NamespacedKey>> */ });

// 查询原版 NaturalSpawner 在指定坐标的实际生物刷新列表
StructureAPI.spawnsAt(location, SpawnCategory.MONSTER).thenAccept(mobs -> { /* List<String> */ });
```

### 6. 自定义组装

仅在独立部署需要调整冷区块并发 IO 上限，或接入自定义方块写入器（`BlockMutationBackend`）时替代 `acquireOrCreate` 使用：

```java
StructureAPI api = MoonriseStructureEngine.builder(plugin, 128)
    .blocks(customBlockBackend)
    .build();
StructureAPI.Provider.register(api);
```

## 线程安全与多插件代码速查

### 1. 严禁在主线程或 `RegionScheduler` 线程上调用 `.join()`

```java
// ❌ 错误：事件/命令/区域线程内同步阻塞等待会死锁！
@EventHandler
public void onInteract(PlayerInteractEvent event) {
    StructureAPI.of(event.getChunk()).edit().inject(swampHut).apply().join(); // DEADLOCK!
}

// ✅ 正确方式 A：使用异步回调（Paper & Folia 通用，推荐）
@EventHandler
public void onInteract(PlayerInteractEvent event) {
    Player player = event.getPlayer();
    StructureAPI.of(event.getChunk()).edit().inject(swampHut).apply()
        .thenAccept(handle -> player.getScheduler().run(plugin,
            t -> player.sendMessage("修改完成: " + handle.report().hotModified()), null));
}

// ✅ 正确方式 B：在异步线程里调用 .join()
Bukkit.getAsyncScheduler().runNow(plugin, task -> {
    StructureHandle handle = StructureAPI.of(world, box).edit().inject(swampHut).apply().join();
    Map<ChunkCoord, Set<NamespacedKey>> map = handle.target().scan().join();
});
```

### 2. 多插件 Overlay 隔离、具名去重与并发安全

```java
// ✅ 绑定插件 owner + 具名 key：
//    - 任意线程并发 inject / revoke 安全，重叠区严格遵循后注册优先
//    - 同 owner + 同 key 重复注入自动替换旧规则，不堆积内存
//    - 插件卸载时（PluginDisableEvent）自动回收该插件全部规则，不误伤其他插件
StructureAPI.of(world, box).overlay().owner(pluginA).key("arena_1").inject(swampHut);
StructureAPI.of(world, box).overlay().owner(pluginB).key("arena_1").inject(outpost);

// ✅ 仅清理 pluginA 自己的规则（即使与 pluginB 部分重叠，也绝不影响 pluginB）
int removed = StructureAPI.of(world, box).overlay().owner(pluginA).clearScope();
```

### 3. `MEMORY_ONLY` 必须先固定区块，否则用默认的 `HYBRID`

```java
// ❌ 错误：区块加载后未加票据，Folia 或高版本服务端可能在执行前将其卸载导致被 MEMORY_ONLY 跳过
world.getChunkAtAsync(cx, cz, true).thenAccept(c ->
    StructureAPI.of(world, coords).edit().memoryOnly().inject(swampHut).apply()
);

// ✅ 正确方式 A：直接用 .hybrid()（默认），冷写按区块自动串行防并发覆盖
StructureAPI.of(world, coords).edit().hybrid().inject(swampHut).apply();

// ✅ 正确方式 B：确需 .memoryOnly() 时先加插件票据固定区块
Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, () -> {
    world.addPluginChunkTicket(cx, cz, plugin);
    StructureAPI.of(world, cx, cz).edit().memoryOnly().inject(swampHut).apply()
        .whenComplete((h, err) -> Bukkit.getRegionScheduler().execute(plugin, world, cx, cz,
            () -> world.removePluginChunkTicket(cx, cz, plugin)));
});
```

### 4. 自定义 `BlockMutationBackend` 必须切回 `RegionScheduler` 写方块

```java
// ✅ applyBlocks 可能在 IO/异步线程被回调，写方块前必须逐区块切回 RegionScheduler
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

### 5. 多线程批量预生成 / 批改：内置空间聚簇切分 + 滑窗限流

```java
// ❌ 错误：把几万个未生成区块一次塞进单次 apply() 会推高 ProtoChunk 内存；
//         多个线程重复提交重叠区块会触发同区块串行，无加速收益

// ✅ 正确：用内置 ChunkCoord.splitByGrid(..., 3)（8×8）或 splitByRegion(...)（32×32）切分互不重叠簇，
//         配合信号量控制同时在飞的批次数
List<List<ChunkCoord>> batches = ChunkCoord.splitByGrid(allTargetChunks, 3);
Semaphore inflight = new Semaphore(2); // 每批 64 区块，最多约 128 区块并发在飞

Bukkit.getAsyncScheduler().runNow(plugin, task -> {
    for (List<ChunkCoord> batch : batches) {
        inflight.acquireUninterruptibly();
        StructureAPI.of(world, batch)
            .edit()
            .hybrid()
            .generateMissingChunks(true) // 内部已并行派发到 Moonrise Chunk Worker + RegionScheduler
            .inject(swampHut)
            .apply()
            .whenComplete((h, err) -> inflight.release());
    }
});
```

## 不同结构刷怪与注意事项

原版 Minecraft 并非所有结构都会修改自然刷怪表（`NaturalSpawner`）。以下是在 Paper / Folia 实测后的行为说明：

| 结构 | 自然刷怪效果 | 注意事项 |
|---|---|---|
| **海底神殿** (`monument`) | 怪物变为守卫者；同时抑制发光鱿鱼与美西螈 | **永久写入限制**：区块卸载重载后原版会重算结构片并将高度锁定到 **`Y = 39..61`**；若要在高空（如 `Y = 100..120`）刷守卫者，必须使用 **Overlay** 模式 |
| **下界要塞** (`fortress`) | 怪物变为烈焰人、僵尸猪灵、凋灵骷髅、骷髅、岩浆怪 | 合成结构片覆盖整个 `StructureBox`，盒内任意位置均命中子结构片判定，**无需脚下铺设下界砖**；主世界与下界均生效 |
| **女巫小屋** (`swamp_hut`) | 怪物变为女巫；动物变为猫 | 主世界、下界、末地跨维度注入均生效，包围盒精确到 1×1×1 |
| **掠夺者前哨站** (`pillager_outpost`) | 怪物变为掠夺者 | 注入即生效，覆盖区域内常规怪物刷新表 |
| **远古城市** (`ancient_city`) | 怪物表为空（完全屏蔽自然刷怪） | 适合快速划定无怪安全区 |
| **试炼密室** (`trial_chambers`) | 怪物与动物表均为空（屏蔽自然刷怪） | 旋风人等试炼生物由试炼刷怪笼方块生成，不由自然刷怪表控制 |
| **世界生成类结构**（林地府邸、猪灵堡垒、末地城、要塞、雪屋、村庄、废弃矿井、`abandoned_camp_*` 等） | 不改变自然刷怪表（回退当前群系刷怪） | 特色生物（唤魔者、卫道士、猪灵蛮兵、潜影贝等）仅在世界生成阶段一次性生成；注入后 `scan()` 与 `Chunk#getStructures()`（永久模式或开启 `visibleToBukkitApi()`）可正常识别 |

## 模块结构与离线工具

- `structure-api`：公共接口，仅依赖 `paper-api`，不含 NMS / ASM。
- `structure-moonrise`：基于 Moonrise 与运行时 ASM 的 Paper / Folia 实现，外部只需接触 `MoonriseStructureEngine`。
- `structure-plugin`：独立插件包装（`./gradlew build` 自动合入 `structure-api` 与 `structure-moonrise` 生成独立 JAR），启用后自动注册共享服务。
- `tools/mca_structure_tool.py`：关服离线批处理 `.mca` 区域文件的 Python 脚本。

### 离线批处理 `.mca`

停服状态下可直接用脚本注入 `.mca`（新存档路径在 `world/dimensions/minecraft/overworld/region`，旧存档在 `world/region`）：

```bash
python3 tools/mca_structure_tool.py inject \
  --region-dir world/dimensions/minecraft/overworld/region \
  --structure minecraft:monument \
  --box 64,39,64,79,61,79
```

**[English](README.md)**
