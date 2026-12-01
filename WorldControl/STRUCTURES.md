# 遗迹控制

将 [完整示例](examples/structures.yml) 中所需规则合并到 rules.yml，然后执行 `/wc reload`。主城全禁只需要一条规则。

```yaml
worlds:
  lobby:
    structures:
      no-structures:
        kind: placement
        structure: '*'
        enabled: false
```

把 `lobby` 改为世界名。只想禁止海底神殿时，把星号改为 `minecraft:monument`。沙漠神殿使用 `minecraft:desert_pyramid`，林地府邸使用 `minecraft:mansion`。平原村庄与沙漠村庄有不同的 ID。原版 `/locate structure` 的自动补全可查当前核心和数据包注册的名称。

## 自然生成

`kind: placement` 监听可取消的 AsyncStructureSpawnEvent，作用于尚未决定起点的新遗迹。已经有结构起点的旧区块可能在周围新生成区块继续放置剩余部分。人工执行原版 `/place structure` 的起点由管理员决定。

| 字段 | 含义 |
| --- | --- |
| structure | 注册表 ID 或带引号的星号 |
| enabled | true 允许筛选、false 禁止、inherit 继续匹配下一个有效条目。同名世界条目使用核心的 inherit: true 可直接恢复全局定义 |
| allowed-worlds、blocked-worlds | 世界名列表。在 global.structures 下设置可对多世界统一限制 |
| biomes、blocked-biomes | 白名单、黑名单。按起点区块中心和边界框最低 Y 采样世界的生成用 BiomeProvider |
| min-y、max-y | 边界框最低 Y 的闭区间 |
| minimum-distance | 同类型结构起点的最小欧氏距离，单位为区块。默认 0 |
| salt、chance | 与种子、结构 ID、坐标一起计算确定性抽样。chance 从 0 到 1 |
| check-worldguard | 接入 WorldGuard 7，在结构边界与命名保护区重叠时拦截。已安装的接口不可用时暂停生成 |
| protected-boxes | 配置坐标保护范围，每项含 min-x/min-y/min-z/max-x/max-y/max-z |
| near-player | 按半径、权限、计分板队伍、模式和 OP 状态筛选附近玩家。启用时，结果还取决于生成时的在线玩家 |

对同一目标与行为，优先应用世界规则。同层优先采用最后定义的匹配项；exclusive: true 可锁定本层较早命中的规则。仅指定 `blocked-worlds` 作为限制时，名单外的世界继续匹配其他遗迹规则。

间距基于 Paper 1.21.11 的原版生成器候选点，以确定性的优先值淘汰近邻。稀疏而相距足够远的原版候选点可以通过。未知类型的放置算法及特别大的搜索半径使用保守网格，生成密度会更低。这个功能筛选原版已经提议的起点；被数据包或超平坦预设完全关掉的结构仍需要在地图生成器中开启。异步结构选择与变换在生成线程完成，期间不加载区块、不等待主线程。自然结构随 Paper 的区块生成推进；主线程的回放另有按 tick 的队列预算。

## 管理员排队放置

`/wc structure place resource minecraft:desert_pyramid 160 74 0` 将请求加入主线程队列。X/Z 决定起点区块，Y 用于验证坐标；生成器按原版规则选择实际地面高度。插件预先构造原版 StructureStart，用同一个实例得到完整边界并放置。起点、覆盖的每个区块必须已经加载，并再次应用当前生效的 placement 条件、世界名单、保护区域与间距。每种结构可在 placement 中配置 `structures-per-tick: 1` 至 16；所有世界合计每 tick 最多开始 4 个请求，任一放置耗时达到 2 毫秒后将剩余请求留待下一 tick。此预算控制启动数量，单个大型原版结构的 CPU 时间取决于实际规模。管理员放置会在原地写方块。

## 结构内容

`kind: block` 处理结构实际放置的方块。设置 source、target、可选 chance。例如海底神殿中的 `minecraft:prismarine` 可换为 `minecraft:sea_lantern`。不遍历边界框内的玩家建筑。转换器也适用于 Paper 支持的 `/place structure`。

`kind: encounter` 处理结构生成的实体，填写 source、target、min-count、max-count、glowing 和 scale-with-difficulty。两个数量都填 0 可取消对应遭遇。难度倍率按和平/简单/普通/困难分别为 0.5/0.75/1/1.25，四舍五入。新实体在 Paper 的 LimitedRegion 内加入。

`kind: spawner` 修改结构内普通刷怪笼的 entity、min-delay、max-delay、count 和 range，后续刷怪仍受该世界的生物模块控制。试炼刷怪笼使用生物模块里的试炼规则。

`kind: loot` 可填写已注册的 table，或填写插件的 items 权重表与 rolls。每个条目支持 item、weight、min、max 和 enchantments。按世界和箱子坐标稳定抽签。per-player: true 时，每个玩家第一次打开后直接将奖励放入背包，领取标记与玩家存档一起保存。背包放不下可稍后重试。请在测试服验证目标插件的开箱保护及双箱行为。结构内已建好的旧箱子须已有本插件的生成标记才能套用。 原本没有战利品表的共享容器在玩家首次打开时生成奖励；关闭规则后会保留原内容。

## 结构记录、移除和再生

`kind: journal` 开启后，新的自然结构起点、实际收到的方块变更前后快照、实体 UUID/类型与玩家改动坐标进入插件目录下的 structures.sqlite。大型结构会占用更多空间，建议只为准备管理的遗迹类型启用。首次打开现有存档不会回填历史快照。

1. 执行 `/wc structure list resource` 查看世界内记录的结构 ID 和起点区块 X/Z。
2. 执行 `/wc structure info resource minecraft:desert_pyramid 12 -8` 查看边界、已记录方块和实体数量。
3. 管理员位于目标区块附近并使其加载后，执行 `/wc structure remove resource minecraft:desert_pyramid 12 -8`。插件对照每格当前完整状态，吻合且未记录玩家改动才恢复生成前状态。
4. 执行 `/wc structure regen resource minecraft:desert_pyramid 12 -8`，只回放之前成功移除且当前仍吻合的格子。未加载的区块会跳过，加载后可重试。

数据库 IO 在独立线程批处理。所有世界共用一个主线程回放队列，structures-per-tick 指每 tick 最多处理多少个结构分片；每片最多 128 格，并在分片间检查 2 毫秒预算。方块实体保留完整快照；无法识别的快照自动跳过。备份时请包含 structures.sqlite 和同目录 WAL 文件，或先正常停服再复制。

回放覆盖 Paper 转换器实际观察到的区块内方块。原版部分结构的 afterPlace 额外操作、其他插件直接写入及模板边界外扩展不一定经过转换器。对方块的常见玩家放置/破坏、液桶、告示牌、活塞动作有持久标记；服务器命令和其他插件的直接改动根据回放时的状态校验判断。开启 journal 后，生成时记录的生物会保存来源标记和状态指纹。移除时只处理仍在原边界、已加载且单体状态吻合的生物，先持久化其完整快照。玩家互动、交易、改名、驯服、牵引、乘载、玩家造成的伤害，以及装备等受跟踪状态变化，均会使它被保留。再生时只恢复插件成功移除的实体，沿用原 UUID 和移除前的位置。死亡、走出边界、仅有旧版 UUID 记录及无法可靠识别的实体都会跳过。每次移除和再生都有唯一操作号，插件完成实体变更后立即在来源区块写入回执。若数据库进程在最后一次提交前中断，加载原区块后再次执行 remove 或 regen，会比对原 UUID、结构归属和回执修复中间状态。证据不一致时，info 会显示待核对 UUID、REMOVING / SPAWNING 及坐标，末尾加页码可查看更多。在服主已经核实单个实体实际去向后，可执行 `/wc structure resolve <世界> <结构ID> <起点区块X> <起点区块Z> <UUID> present` 结束该实体的待再生状态，或把最后一个参数改为 `confirm-removed` 标记为已移除，再执行 regen。确认移除前请检查实体可能迁往的其他区块和世界。该命令本身仅更新数据库，插件会拒绝把仍能找到的 UUID 确认为已移除。原版结构注册表的起点仍可用于 /locate。没有生成前记录的旧建筑无法据此重建原地形。

[Paper 结构起点事件](https://jd.papermc.io/paper/1.21.11/org/bukkit/event/world/AsyncStructureSpawnEvent.html) · [Paper 结构变换事件](https://jd.papermc.io/paper/1.21.11/org/bukkit/event/world/AsyncStructureGenerateEvent.html) · [WorldGuard 并发区域查询](https://worldguard.enginehub.org/en/latest/developer/regions/)
