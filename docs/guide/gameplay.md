# 玩法与生成机制指南

## 1. 创造模式树苗使用方法

1. 从创造模式物品栏 **「功能方块」** 中获取 **黄金树苗（创造模式专属）**（`plaincraft_erdtree_sapling:golden_erdtree_sapling`）。
2. 在需要作为树干基座的位置放置树苗（非创造模式玩家尝试放置或催熟时会收到提示并被拦截）。
3. **按住潜行键（Shift）并使用骨粉（`minecraft:bone_meal`）** 右键点击该树苗确认启动生成。
   - 若未潜行，模组会提示先潜行确认。
   - 若启动成功，树苗将被移除，随后分帧放置巨树；生成过程中可随时退出世界，重新启动服务器/进入存档后将自动读取进度续传。

### 常见提示与拦截原因

| 提示场景 | 原因与处理方式 |
|---|---|
| `creative_only` | 非创造模式无法放置或催熟该树苗 |
| `already_running` | 当前已有正在运行的分帧生成任务，需等待完成 |
| `height_too_low` | `放置位置 Y + 索引 maxY >= 世界最高建造高度`，需更换更低处或确认世界高度数据包 |
| `multiple_packs` | `config/tanshugetrees/custom_packs/` 中存在多个含 `erdtree_chunked_v1.idx` 的黄金树包，请只保留一个并重启游戏 |
| `pack_missing` | 未找到带分区索引的黄金树 ZIP 树包 |

---

## 2. 树包目录、索引缓存与存档状态

本模组**没有独立的 `.properties` / `.json` 配置文件，也不注册任何游戏内命令**，运行时读写以下路径：

| 路径 | 用途 |
|---|---|
| `config/tanshugetrees/custom_packs/*Golden-Erdtree*.zip` | 扫描含 `erdtree_chunked_v1.idx` 的黄金树自定义树包（仅允许存在 1 个） |
| `config/plaincraft_erdtree_sapling/erdtree_chunked_v1-<crc>-<size>.idx` | 解压后的分块索引缓存 |
| `<worldRoot>/plaincraft_erdtree_generation.json` | 树苗主动分帧生成的断点续传状态（完成后自动删除） |
| `<worldRoot>/plaincraft_erdtree_lazy_generation.json` | 圣域调用 `activateLazy` 后的懒生成状态（含 Base64 完成位图 `completedRegions` 与未完成区块字节偏移 `partialOffsets`） |

---

## 3. 生成参数与方块调色板

### Tick 预算限制

- 单 tick 最大放置方块数：`25,000`（`MAX_BLOCKS_PER_TICK`）
- 单 tick 最大耗时：`30 ms`（`MAX_NANOS_PER_TICK`）
- 单 tick 最大完成区域数：主动分帧模式 `1`（`MAX_REGIONS_PER_TICK`）；懒生成模式 `16`（`LAZY_MAX_REGIONS_PER_TICK`）
- 状态落盘频率：每完成 `8` 个区域保存一次（`SAVE_EVERY_CHUNKS`），并在服务器关闭（`SERVER_STOPPING`）时统一保存

### 索引方块映射（`BLOCKS`）

索引数据每条记录为 6 字节（`localX`、`localZ`、`relativeY`、`type`），涵盖方解石（Calcite）、平滑砂岩（Smooth Sandstone）、去皮白桦木（Stripped Birch Wood，Y 轴）、平滑石英（Smooth Quartz）、金块（Gold Block）、珠光/赭黄蛙明灯（Froglight，Y 轴）、黄/橙色染色玻璃与蜜脾块（Honeycomb Block）。其中类型 `1193`、`1201`、`1202` 仅在目标位置为空气时放置（`isKeep`）。

---

## 4. Chunky 预生成桥接接口

`ErdtreeGenerationManager` 对外暴露了供 Chunky 预生成适配模组调用的静态方法：

- `onChunkyChunkAvailable(ServerLevel, int chunkX, int chunkZ)`：若该区块属于当前懒生成树区块且尚未完成，则添加 `CHUNKY_COMPAT_TICKET`（`plaincraft_erdtree_chunky`）并优先入队，在切片写入完成后移除票据并完成 `CompletableFuture<Boolean>`。
- `isChunkyTreeChunk(ServerLevel, int chunkX, int chunkZ)`：查询区块是否位于当前懒生成树范围内。
- `prebakeBounds(ServerLevel)` / `lazyProgress(ServerLevel)` / `finishLazyIfComplete(ServerLevel)`：查询树区块包围盒、完成进度并在全部树区块与异步 Future 完成后清理状态文件。
