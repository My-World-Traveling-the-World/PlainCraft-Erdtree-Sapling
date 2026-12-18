# 已知问题与维护说明

本文档记录 `plaincraft-erdtree-sapling`（`1.5.0`）当前仓库的构建限制、元数据缺失与遗留辅助脚本情况。

## 1. `build.gradle` 默认硬编码本地整合包路径

`build.gradle` 第 16–20 行优先读取 Gradle 属性 `instanceModsDir` 与 `hugeTreesJar`，但当未传入属性时，默认回退到特定本地整合包路径：

```groovy
def instanceMods = file(providers.gradleProperty('instanceModsDir').orElse(
        '<local-instance>/mods').get())
```

**构建建议**：在未配置该路径的环境中构建，可通过 Gradle 参数显式传入巨树前置 JAR 或目录：

```bash
./gradlew build -PhugeTreesJar=/path/to/tanshugetrees-fabric-rebuild.jar
# 或
./gradlew build -PinstanceModsDir=/path/to/mods
```

## 2. `fabric.mod.json` 缺少 `license` 字段

`src/main/resources/fabric.mod.json` 未设置 `"license"` 字段。虽然不会影响游戏运行或 Loom 编译，但建议在后续版本发布前补充准确的开源协议字段。

## 3. 根目录辅助 Python 脚本含本地路径与历史版本引用

仓库根目录保留了两个本地构建/核验脚本：

- `deploy_chunky_compat.py`：包含原作者本机绝对路径（指向历史本地整合包与归档目录），仅适用于本地打包环境。
- `verify_release_1_2_0.py`：为 `1.2.0` 时期的历史校验脚本，内部硬编码了 `1.2.0` 版本号与本机目录路径，已落后于当前 `1.5.0` 版本（当前清单 `plaincraft-golden-erdtree-sapling-manifest.json` 已更新至 `1.5.0`）。

在公开或团队协作环境中请勿直接执行上述两个本地部署脚本，应以 `gradlew` 标准构建为准。
