# 方块规则

将 [examples/blocks.yml](examples/blocks.yml) 的规则复制到 `plugins/WorldControl/rules.yml` 的 `worlds.<实际世界名>.blocks`。规则名是管理员自定的稳定 ID，`active: false` 关闭该规则。全局规则写在 `global.blocks`。

## 生成阶段

| kind | 作用 | 主要配置 |
|---|---|---|
| `replace` | 扫描新装饰的区块，按概率一次替换匹配方块 | `source`、`target`、`chance`，可用 `min-height`、`max-height` 缩小扫描。例如概率 0.8 表示其余 20% 保留原方块 |
| `vein` | 在新装饰区块放置自定义连通簇 | `hosts` 是可替换母岩，`target` 为矿石、砂砾、黏土或流体等方块。可填 `count`、`size`、`distribution` 和 `discard-chance-on-air-exposure` |
| `retro` | 对启动任务时已加载的区块作一次性替换 | 见下方「追溯已加载区块」 |

三个类型都可按包含端点的高度、`environment: NORMAL/NETHER/THE_END`、`biomes` 允许列表、`exclude-biomes` 排除列表进一步过滤。材料 ID 使用方块 ID，例如 `minecraft:deepslate_diamond_ore`。生物群系使用带命名空间的 ID。区块装饰时通过 Paper 的 `LimitedRegion` 读取和写入，只有存在 `replace` 规则才按其 Y 范围扫描。

矿脉的 `count` 是每区块尝试数，`size` 是每次成功尝试的最大方块数。母岩不足、靠近区块边缘、空气暴露丢弃和群系过滤都会减小簇。分布有均匀 `UNIFORM`、中间较密的 `TRIANGLE`、分段的 `CUSTOM`。CUSTOM 使用 `bands: [{min: 0, max: 12, weight: 2}]`，权重按每一层计算，重叠区间权重相加。插件用世界种子、规则 ID、区块坐标派生矿簇，簇边界限制在当前区块内。它额外添加矿簇，若需替代原版分布，可以先用一条 `replace` 移除对应的原版矿，再用 `vein` 添加新簇。结构内部特定方块由遗迹模块按结构 ID 配置。

## 更新、交互与单项优先级

`kind: update` 以 `allow` 决定允许还是拦截，默认拦截。用 `source: '*'` 表示所有方块，或用方块 ID / 列表写例外。允许仅表示本插件放行。底座豁免使用 `whitelist-above` 列表，事件方块上面一格有表内材料时放行该次更新。

| action | source 的对象 | 包含的行为 |
|---|---|---|
| `physics` | 接受物理更新的方块 | 物理通知，亦作为红石和下落大类的后备规则 |
| `falling`、`redstone` | 掉落方块的材料、红石组件 | 下落方块变更、红石电流变化 |
| `fluid-flow` | 水或岩浆 | 通过 `direction: horizontal/vertical/any` 区分水平扩散和竖向流动 |
| `fluid-source` | 生成的液态源方块 | 流动液体转成源方块 |
| `fluid-mix` | 流体反应生成的方块 | 石头、圆石、黑曜石和玄武岩 |
| `growth` | 即将长成的材料，树苗用起点材料 | 自然生长，也是蔓延、树叶衰败的后备规则 |
| `spread` | 蔓延源方块 | 如草方块、菌丝、藤蔓、萌芽紫水晶 |
| `leaves-decay` | 树叶材料 | 树叶自然消失 |
| `formation` | 即将形成的材料 | 雪、冰、各级紫水晶芽等 |

对同一具体动作，世界规则优先，其次选择限定了群系的规则，再选具体材料。相同优先级通常采用配置中后写的第一条匹配项。`exclusive: true` 会优先采用该层最早命中的独占规则。细动作（如 `redstone`）先查自己的规则，再查大类（如 `physics`）。Paper 的物理事件通常只报告连锁反应的起点，装置整体是否冻结取决于服务端实际触发的事件。方块由命令或其他插件直接写入时，可能绕开玩家操作事件。

`kind: place/break/interact` 分别限制玩家放置、破坏和右键方块。`allow` 可作覆盖。可组合 `op`、`game-modes`、`teams`（主记分板队伍）、`permission`（玩家具有）、`without-permission`（玩家缺少），所填条件须全部成立。多格放置有一格受限时整次取消。`kind: piston` 按被推拉的方块材料拦截整次操作。`kind: explosion` 只从爆炸破坏列表移除匹配方块；可用 `causes: [CREEPER, TNT, GHAST, WITHER]` 或其他实体类型名、床等爆炸方块材料名限定来源。

## 生长与骨粉

`kind: growth` 按材料和环境限定。作物可设 `max-age`，允许数值不超过该作物原版最高阶段。柱状植物的 `max-height-blocks` 是株高上限，`min-height/max-height` 仍表示规则生效的世界高度。`bonemeal.enabled`、`bonemeal.chance` 和 `bonemeal.max-age` 分别设置可否施肥、每次施肥成功率和施肥阶段上限。上限同时受作物的 `max-age` 限制。自然生长的 `rate: 0` 与禁用骨粉可分别配置。

`rate` 的支持范围为 0–64。低于 1 时按概率放行已经触发的生长事件。高于 1 时，在有玩家、实体刻处于活动状态的区块内，对随机选中的目标方块调用实际的 Paper 随机刻。它遵守光照等原版条件，`randomTickSpeed=0` 时暂停。每世界每 tick 默认至多抽样 2,048 个位置，多条规则采用最大的 `extra-samples-per-tick`（1–65,536）。抽样预算用尽时实际加速会低于配置倍率。可通过缩小目标植物的 Y 范围减少无效采样。对苔藓等只响应骨粉的方块，可通过骨粉成功率和允许开关调整发生频率。插件不会让原本只能用骨粉扩展的方块开始自行蔓延。

## 追溯已加载区块

1. 写一条 `kind: retro` 规则，设置 `source`、`target` 和范围。可用 `center-chunk-x/z` 加 `radius-chunks` 指定圆形，圆心和半径单位都是区块，默认原点附近 8 区块。也可同时指定 `min-chunk-x/max-chunk-x/min-chunk-z/max-chunk-z` 四个含端点的矩形边界，矩形优先。
2. 保持 `automatic: false` 时，用 `/wc retro 世界 规则ID` 执行。设为 true 后，世界加载或成功重载规则时会对当时已加载的区块启动。缺少适用规则时零写入。
3. 用 `/wc retro 世界 status` 查看进度，`/wc retro 世界 cancel` 停止余下处理，`/wc retro 世界 all` 执行所有启用的追溯规则。
4. 每次复制一份区块快照，异步扫描最多 16 层，回主线程复核旧状态后每 tick 最多提交 128 个候选，不强制加载区块。作业以区块持久化标签记录已完成的规则 ID。手动重复执行、重启或重载时会跳过已经完成的区块。更改已完成规则的参数后，可用新的规则 ID 开启新一轮。停止任务时保留已提交的修改。
5. 默认 `skip-tile-entities: true` 跳过容器、告示牌等带方块实体的目标。`placed-only: true` 只处理本插件已记录的玩家放置方块。仅在世界有启用的 placed-only 追溯规则时记录玩家放置、破坏、活塞移动和爆炸，通过区块持久化保存位置与材料。安装前的放置历史及第三方直接改世界的操作无法凭原版存档完整还原。

## 快速验收

在一次性测试世界中启用示例的一条规则，重载后用 `/wc status 世界` 核对。先试普通生存玩家与 OP 的基岩放置、岩浆的水平与竖向流动，再试骨粉封顶、甘蔗高度和活塞推动。已有农田和矿物不会触发新生成区块装饰，测试矿簇要前往新生成的测试区块。追溯测试可把范围缩到一个已加载区块、一个高度，放置已知材料后执行并连续运行两次，第二次应报告跳过。

