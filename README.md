<div align="center">

# 🌱 云游四海 · 黄金树树苗

### PlainCraft Golden Erdtree Sapling

创造模式专属黄金树苗与分块流式黄金树生成器：支持 `erdtree_chunked_v1.idx` 分帧放置、按玩家区块加载流式懒生成（`activateLazy`）及 Chunky 异步预生成桥接。

[![Version](https://img.shields.io/badge/Version-1.5.0-gold?style=flat-square)](gradle.properties)
[![Mod ID](https://img.shields.io/badge/Mod%20ID-plaincraft__erdtree__sapling-4a90e2?style=flat-square)](src/main/resources/fabric.mod.json)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-62b47a?style=flat-square)](https://www.minecraft.net/)
[![Fabric Loader](https://img.shields.io/badge/Fabric%20Loader-%3E%3D0.16.0-dbd0b4?style=flat-square)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-21-orange?style=flat-square)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-%E6%9C%AA%E5%A3%B0%E6%98%8E-lightgrey?style=flat-square)](docs/maintenance/known-issues.md)
[![GitHub Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-Erdtree-Sapling?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Erdtree-Sapling/stargazers)
[![GitHub Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-Erdtree-Sapling?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Erdtree-Sapling/issues)

[文档中心](docs/README.md) · [玩法机制](docs/guide/gameplay.md) · [已知问题](docs/maintenance/known-issues.md) · [云游四海主页](https://github.com/My-World-Traveling-the-World)

</div>

---

## ✨ 核心特性

- **创造模式专属树苗（`GoldenErdtreeSaplingMod`）**
  - 注册方块与物品 `plaincraft_erdtree_sapling:golden_erdtree_sapling`（位于创造模式「功能方块」栏），使用 `RenderType.cutout()` 渲染。
  - 仅允许**创造模式**玩家放置与催熟，且必须**按住潜行键（Shift）并使用骨粉**右键确认，防止误触触发超大型巨树生成。
- **单树包校验与二进制分块索引（`ErdtreeGenerationManager`）**
  - 自动扫描 `config/tanshugetrees/custom_packs/` 中文件名包含 `Golden-Erdtree` 且内含 `erdtree_chunked_v1.idx`（魔数 `PCERDIDX` v1）的 `.zip` 树包。
  - 内置**多树包冲突拦截**（检测到多个带索引的黄金树包时拒绝启动并提示只保留一个）与**世界建造高度校验**（`origin.getY() + index.maxY < maxBuildHeight`）。
  - 自动解压并缓存索引至 `config/plaincraft_erdtree_sapling/erdtree_chunked_v1-<crc>-<size>.idx`。
- **双模式流式生成引擎**
  1. **分帧主动生成（`start` / `tickStaged`）**：通过树苗催熟启动；每 tick 最多处理 `25,000` 个方块、`1` 个区域条目、耗时上限 `30 ms`；每完成 `8` 个区域自动保存进度至 `<worldRoot>/plaincraft_erdtree_generation.json`，服务器重启后可自动续传。
  2. **按区块加载懒生成（`activateLazy` / `tickLazy`）**：供 `plaincraft_erdtree_sanctuary` 在无 `.mca` 快照时调用。**绝不强制加载未加载的树区块**，随玩家视野与 `ServerChunkEvents.CHUNK_LOAD` 入队、随 `CHUNK_UNLOAD` 暂停，每 tick 最多处理 `16` 个已加载区块条目（仍受 `25,000` 方块 / `30 ms` 上限保护），并使用 Base64 `BitSet` 与字节偏移量持久化到 `<worldRoot>/plaincraft_erdtree_lazy_generation.json`。
- **Chunky 预生成兼容桥（`onChunkyChunkAvailable`）**
  - 为 Chunky 提供 `isChunkyTreeChunk`、`prebakeBounds`、`lazyProgress`、`finishLazyIfComplete` 与 `onChunkyChunkAvailable` 接口。
  - 仅在某树区块尚未完成时临时添加 `plaincraft_erdtree_chunky` 区域票据（`CHUNKY_COMPAT_TICKET`），并在该区块切片写入完毕后释放票据并完成返回的 `CompletableFuture<Boolean>`。

---

## 🧭 双模式生成流程

```mermaid
flowchart LR
    A["config/tanshugetrees/custom_packs/*Golden-Erdtree*.zip"] --> B["提取并缓存 erdtree_chunked_v1.idx"]
    B --> C{"触发方式"}
    C -->|"创造模式潜行+骨粉催熟树苗"| D["start(): 分帧主动生成 (1 region/tick, 25k blocks/tick)"]
    C -->|"黄金树圣域无快照退路"| E["activateLazy(): 仅响应已加载区块 (16 regions/tick)"]
    E --> F["玩家区块加载 CHUNK_LOAD / 视野扫描"]
    E --> G["Chunky 通知 onChunkyChunkAvailable() -> 返回 Future"]
    D --> H["保存 plaincraft_erdtree_generation.json 支持重启续传"]
    E --> I["保存 plaincraft_erdtree_lazy_generation.json (BitSet + 偏移)"]
```

---

## 🔗 依赖与环境

| 模组 | 关系 | 版本要求 |
|---|---|---|
| Minecraft | 必需 | `1.21.1` |
| Fabric Loader | 必需 | `>=0.16.0`（构建使用 `0.19.3`） |
| Fabric API | 必需 | `*`（构建使用 `0.116.12+1.21.1`） |
| Java | 必需 | `>=21` |
| Tan's Huge Trees (`tanshugetrees`) | 必需 | `*`（提供自定义树包目录与前置环境） |
| PlainCraft Golden Erdtree Sanctuary | 下游调用方（可选） | `>=0.7.x`（需要 `plaincraft_erdtree_sapling >= 1.5.0`） |

---

## 📚 文档导航

- [文档中心](docs/README.md)
- [玩法、树包准备、生成机制与 Chunky 桥接](docs/guide/gameplay.md)
- [已知问题与构建说明](docs/maintenance/known-issues.md)
- [贡献指南](CONTRIBUTING.md)
---

## 🧩 云游四海生态

本项目属于 **[云游四海（PlainCraft）](https://github.com/My-World-Traveling-the-World)** Minecraft 1.21.1 Fabric 开源模组生态：

- 🌏 **[云游四海组织主页](https://github.com/My-World-Traveling-the-World)** — 全生态 44 个公开模组/组件索引与世界生成架构总览
- 🔌 **[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)** — 公共世界生成与负载协同前置契约（`roadweaver_api`）
- 🌊 **[Streams-Reflowing](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)** → 🏯 **[PlainCraft-Great-Wall](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)** → 🛤️ **[Roadweaver-Remastered](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered)** — 主世界严格串行生成核心三部曲
