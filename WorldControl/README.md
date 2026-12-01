# WorldControl 1.0.0

适用于 Minecraft Java 版 **Paper 1.21.11、Java 21**。插件按世界控制方块、生物和遗迹。所有复杂参数写在 YAML 中，GUI 可以浏览、搜索和切换规则。

## 主城服主从这里开始

1. 将 `WorldControl.jar` 放进服务器的 `plugins` 文件夹，正常重启服务器。首次启动会生成 `plugins/WorldControl/rules.yml` 和 `examples` 配置示例。
2. 用 OP 执行 `/wc gui` 查看世界列表，把配置中的 **lobby** 改成主城实际的世界名。默认示例关闭这个世界的新自然陆生动物和新遗迹。在已有超平坦主城上使用时，可以保留建筑。
3. 如果还要禁止某种方块自然生成，在 `blocks.replace-diamond` 规则里把 `source` 改为目标 ID，`target` 改为替代方块。把 `active` 设为 `true`，`chance: 1.0` 代表全部替换。默认示例的 Y 范围是 −64 到 32，若要处理地表方块，请把 `max-height` 改到合适高度或删除高度限制。
4. 保存后执行 `/wc reload`，等聊天或控制台出现“规则已生效”。用 `/wc status 主城世界名` 核对，再从另一个世界运行同一命令核对隔离。已有动物会继续存在，新遗迹和矿物规则请到新生成区块验证。

示例的动物分类为 Paper 的 `ANIMAL`。水生动物、鱼和蝙蝠分别使用其他生成类别。刷怪蛋和繁殖可以单独设规则。配置中的世界名匹配区分大小写，GUI 会同时列出已加载世界和已配置的世界。

## 配置与继承

`global.blocks`、`global.mobs`、`global.structures` 是各世界继承的规则。世界规则放在 `worlds.实际世界名` 对应的同名分组里。每一条规则都有管理 ID、`kind` 和可选的 `active`。示例分成三份，可按需复制到同一份 rules.yml 中。更新配置时应在已有 `worlds` 或世界名之下合并，保持同一层内的键唯一。

| 配置 | 含义 |
| --- | --- |
| `active: false` | 暂停整条规则，继续判断其他适用规则 |
| `allow: false` | 命中对应生物或玩家行为规则时拦截 |
| `enabled: false` | 命中遗迹 placement 规则时禁止生成 |
| `inherit: true` | 在世界中引用同 ID 的全局规则 |
| `exclusive: true` | 同层较早命中的独占规则拥有优先权 |
| `near-player` | 附近应有满足条件的玩家，支持 radius、permission、team、game-mode、op |

相同管理 ID 的世界定义会完整覆盖全局定义。作用域内默认由后定义的匹配规则优先。生物生成按区域、群系、世界及全局分层。各模块的适用条件和示例见下列说明。

- [方块规则](BLOCKS.md) 和 [方块配置](examples/blocks.yml)
- [生物与刷怪笼](MOBS.md) 和 [生物配置](examples/mobs.yml)
- [遗迹与安全回放](STRUCTURES.md) 和 [遗迹配置](examples/structures.yml)

`near-player` 使用世界内每 20 tick 更新的在线玩家位置、权限和队伍快照。一个满足全部条件的玩家即可使条件通过。生成线程只读该快照。附近玩家、权限和保护区发生变化时，相同种子和坐标的生成结果也可能随条件变化。

## 世界游戏规则

在世界的 `gamerules` 下填入以下任意设置。它们使用 Paper 的世界级游戏规则接口。配置撤销时，插件会恢复接管前的值。如果管理员在接管后又手动改过该值，撤销时会保留管理员的新值。

```yaml
version: 1
worlds:
  resource:
    gamerules:
      spawn_mobs: true
      spawn_patrols: false
      spawn_wandering_traders: false
      random_tick_speed: 3
      mob_griefing: true
      fire_spread_radius_around_player: 0
      spread_vines: false
```

1.21.11 用 `fire_spread_radius_around_player: 0` 关闭火焰蔓延。插件也接受旧版 doFireTick 布尔写法，true 映射到半径 128。只要单独关闭动物自然刷新，保留 `spawn_mobs` 的原值即可。若要让个别生物仍能改变方块，请开启世界 `mob_griefing`，再用 `block-change` 指定默认限制和例外。

## 管理命令

| 命令 | 用法 |
| --- | --- |
| `/wc gui [世界]` | 打开世界列表或规则面板。点击标签分类，点击望远镜后在聊天输入 ID 过滤 |
| `/wc status <世界>` | 各模块显示启用条数 / 配置条数 |
| `/wc reload` | 异步读取 YAML 并编译索引，成功后整体切换；解析失败继续沿用原有规则 |
| `/wc wand` | 获取区域法杖，左键和右键点两个方块，再点击聊天结果复制六个坐标 |
| `/wc debug [on\|off]` | 开关命中日志。控制台限制每秒 20 条，内存保留最近 1,024 条 |
| `/wc debug <世界> <x> <y> <z>` | 查看已加载位置的候选条件和调试期间实际记录到的匹配 |
| `/wc debug entity <UUID>` | 检查已加载实体的位置、类型、生成原因和适用规则 |
| `/wc retro <世界> <规则ID\|all\|status\|cancel>` | 执行、查看或停止已加载区块的追溯 |
| `/wc structure` | 查看结构管理命令及参数，详见遗迹说明 |

权限为 `worldcontrol.admin`，默认仅 OP。若服务器有其他插件占用 wc，可用 `/worldcontrol:wc`。GUI 左键切换规则，Shift + 右键恢复 YAML 值。开关单独保存在 `switches.yml`，只对当前世界有效。磁盘有未加载的编辑时，请先重载，再从 GUI 切换。

## 世界数据和性能

新生成、已加载区块追溯和结构回放是三个独立操作。默认配置只影响新生成。追溯必须配置目标材料、范围和规则；可以查询进度，取消后保留已提交的格子。没有安装后放置记录的旧地图无法区分所有同材质的玩家方块与天然方块。

遗迹生成前的记录需显式开启 journal。结构移除与再生能使用已经记录的方块前后状态。出现玩家改动、状态不一致或区块未加载时会跳过对应格子。使用前请按通常方式备份待处理世界，并一同保留插件目录中的 SQLite 记录。记录范围、实体和原版定位行为见遗迹说明。

高频事件从已编译的世界与目标 ID 索引读取规则。单一目标上叠加多条不同条件时，仍需要按优先级匹配这条候选链。区块快照异步分析，世界写入按预算回到主线程。发放奖励、实体属性和库存操作遵循 Paper 的主线程要求。实际 TPS 取决于世界生成量、规则密度和其他插件。

## 构建

在本目录用 JDK 21 执行 `mvn package`。构建文件为 `target/WorldControl.jar`。
