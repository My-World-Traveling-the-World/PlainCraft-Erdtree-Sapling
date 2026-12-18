# 贡献指南（Contributing Guide）

欢迎参与 **PlainCraft Golden Erdtree Sapling (`plaincraft_erdtree_sapling` `1.5.0`)** 的开发与文档维护。

## 开发环境与构建

- **JDK**：Java 21
- **Minecraft / Fabric**：`1.21.1` · Fabric Loader `>=0.16.0`（开发编译 `0.19.3`）· Fabric API `0.116.12+1.21.1`
- **巨树前置依赖**：通过 `-PhugeTreesJar` 或 `-PinstanceModsDir` 传入 `tanshugetrees-fabric-rebuild` JAR 后构建（详见 [已知问题与维护说明](docs/maintenance/known-issues.md)）：

```bash
./gradlew build -PhugeTreesJar=/path/to/tanshugetrees-fabric-rebuild.jar
```

## 设计与兼容性约束

1. **懒加载不强载原则**：`activateLazy` / `tickLazy` 路径严禁对未加载区块主动强载（仅 `onChunkyChunkAvailable` 可在区块未完成时使用有限期的 `CHUNKY_COMPAT_TICKET`）。
2. **下游契约稳定性**：`ErdtreeGenerationManager` 中的 `start`、`activateLazy`、`onChunkyChunkAvailable`、`isChunkyTreeChunk`、`prebakeBounds`、`lazyProgress` 与 `finishLazyIfComplete` 同时被 `plaincraft_erdtree_sanctuary` 与 Chunky 桥接模组调用，修改签名需同步评估下游兼容。
3. **Tick 预算保护**：保持 `MAX_BLOCKS_PER_TICK` 与 `MAX_NANOS_PER_TICK` 上限，避免主线程卡顿或状态未及时落盘。
4. **隐私与卫生**：请勿在提交或文档中引入本机路径或运行目录缓存。
