# WorldStage 与 WorldControl

适用 Minecraft Java 版 **Paper 1.21.11、Java 21**。两个插件均为 **1.0.0**，可以独立安装。

**[下载两个插件、完整运行源码和中文说明](https://raw.githubusercontent.com/m1305731337/FiveCats-World-Plugins/main/downloads/WorldStage-WorldControl-1.0.0-Paper-1.21.11.zip)**

| 插件 | 适用场景 | 验证入口 |
|---|---|---|
| WorldStage | 生存服按时代解锁矿物、装备和遗迹，玩家通过祭坛捐献推进世界阶段 | `/ws status`、`/ws altar`、`/ws codex` |
| WorldControl | 服主按世界配置方块、生物、原版结构与游戏规则，可通过 GUI 查看和切换规则 | `/wc gui`、`/wc status <世界名>` |

## 安装

1. 下载并解压分享包。`plugins/` 下提供两个可安装的 JAR，按需选择。
2. 先备份要测试的世界并停服。WorldStage 用户请先把 `WorldStage/config-example/` 的内容复制到服务器的 `plugins/WorldStage/`，在 `config.yml` 中设置受控世界。初次加载就会应用边界和矿物规则；单服默认 SQLite。
3. 把选定的 JAR 放入服务器的 `plugins/` 后启动。WorldControl 首次启动会生成 `plugins/WorldControl/rules.yml`，其中的 `lobby` 可改成实际的世界名。
4. 如果两个插件一起使用，可以让 WorldStage 管理生存世界，WorldControl 管理主城。在同一个世界启用两者时，方块替换、生物刷新、遗迹和 gamerule 各由一个插件负责，以免规则相互覆盖。

## 文档和源码

- [WorldStage 部署与命令](WorldStage/README.md) · [开发接口](WorldStage/docs/API.md)
- [WorldControl 安装与配置](WorldControl/README.md) · [方块规则](WorldControl/BLOCKS.md) · [生物规则](WorldControl/MOBS.md) · [遗迹规则](WorldControl/STRUCTURES.md)

每个项目目录都有独立的 Maven 工程。安装 JDK 21 与 Maven 后，在对应目录运行 `mvn package` 即可构建，输出在该目录的 `target/` 中。压缩包根目录的 `SHA256SUMS.txt` 可用来核对文件完整性。
