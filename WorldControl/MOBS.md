# 生物规则（Paper 1.21.11）

将 examples/mobs.yml 合并进插件的 rules.yml。主城只要停止牛羊等陆生动物自然生成，可仅复制 lobby 下的 no-natural-animals，再把 lobby 改为真实世界名。此规则保留已有动物、繁殖和刷怪蛋。章鱼、鱼、蝙蝠等有独立类别。

| 配置 | 用法 |
| --- | --- |
| entity / entities | 目标生物 ID 或列表。省略时匹配所有非玩家生物。 |
| category | 读取 1.21.11 服务端注册的 ANIMAL、MONSTER、WATER_ANIMAL、WATER_AMBIENT、WATER_UNDERGROUND_CREATURE、AXOLOTL、AMBIENT 或 MISC。可与 ID 取交集。 |
| reasons | Paper 的 SpawnReason 名称，例如 NATURAL、SPAWNER、TRIAL_SPAWNER、SPAWNER_EGG（玩家刷怪蛋）、DISPENSE_EGG、COMMAND、BREEDING、CURED、DROWNED、PIGLIN_ZOMBIFIED、CUSTOM。CHUNK_GEN 匹配新区块随地形载入的生物。STRUCTURE 匹配生成时由结构实体转换器记录了来源的生物。 |
| region | [x1, y1, z1, x2, y2, z2]，含边界，可以把 /wc wand 选出的坐标填入。 |
| biomes / exclude-biomes | 生物群系 ID 列表。min-y / max-y、min-light / max-light 支持闭区间。 |
| structures | 限定所在位置的结构 ID 列表。与 reasons: [STRUCTURE] 合用匹配新区块结构内自带生物。 |
| near-player | 附近存在满足条件的玩家才命中。支持 radius、permission、team、game-mode、op。也可使用附近真实在线玩家范围 nearby-player-radius。 |
| exclusive | 同一层遇到第一条匹配且 exclusive 为 true 的规则即采用该条。否则采用最后定义的匹配规则。配置生物规则时先按区域、群系、世界/来源、全局决定优先级。相同范围内世界专属优先于继承，指定来源优先于任意来源。 |

## 生成与数量

- kind: spawn 使用 allow。Paper 自然生成和普通刷怪笼会优先经过 PreCreatureSpawnEvent。最终生成事件覆盖刷怪蛋、命令、繁殖、试炼和插件来源，也兜底 Paper 未发送预事件的路径。预事件没有命中的规则不会读取磁盘。后台预事件可根据世界、来源、目标、坐标或附近玩家快照提前拒绝；若更高优先级候选依赖实际光照、群系、非零数量或结构现场条件，交给主线程最终事件检查。区块原生动物直接随区块加载，插件只在首次生成的区块处理实体，不会加载远处旧区块。启用结构来源规则后，结构生成时会给原生及结构替代实体标明结构 ID。已有旧实体缺少这项标记时，插件不会根据当前位置猜测其结构来源。
- kind: limit 以本规则选中的所有实体类型合计，per-world 使用当前已加载世界实体数，per-chunk 是目标区块里的同时存在数。每种最多命中一条数量规则，可在同一条中同时使用两个上限。区块计数只查询已经加载的实体集合。开启世界上限或重载后分批建立计数，建立过程中暂缓命中该世界上限的新增生物。
- kind: summon 用于玩家直接输入的 /summon 和 /minecraft:summon，也识别服务端直接命令。可附 permission、op，或用 min-permission-level / max-permission-level 按执行者的原版权限等级 0–4 筛选，allow 决定能否执行。嵌套 /execute、函数和插件自建命令会丢失原始操作者，使用 kind: spawn 配合 reasons: [COMMAND] 对这些来源统一限制。服务器自身仍控制命令授权。
- 生物规则的 allow: true 放行这一次检查。地形、原版游戏规则和其他插件仍可取消生成。不同种类的规则是独立机制，放行 spawn 后仍要满足数量上限。

## 生成时的属性和存活规则

每种生物可选一条 kind: modify。将需要一起生效的各项属性放在同一条配置。attributes 使用 Minecraft 属性 ID、operation 和 value 或 min/max。ADD_NUMBER 为固定增量，ADD_SCALAR 按基础值增减，MULTIPLY_SCALAR_1 按乘数增减。effects 支持永久效果、从 1 开始的 level 和 particles。equipment 可使用 hand、off_hand、head、chest、legs、feet 等 Bukkit 装备位，每个部位支持物品、数量、附魔等级和 0–1 掉落率。

name 支持 & 颜色码。name-visible、silent、ai、movement、targeting、glowing 可单独设置。burn-in-sunlight 可改变僵尸、骷髅家族及幻翼的原版日光燃烧属性。loot-table 使用原版或数据包战利品表 ID，作为该 Mob 的死亡战利品表。lifetime-ticks 按 50 毫秒折算实际时间，元数据随实体保存，下次载入时补办到期；寿命为 0 时在实体加入后的下一 tick 清除，其他寿命以 20 tick 为周期检查。health-per-nearby-player、player-radius、difficulty-health-multiplier 支持附近玩家数量和难度实时缩放，变更时保留当前血量比例。配置改动应用到之后新生成的生物。

## 行为和繁殖

| kind | 可用设置 |
| --- | --- |
| block-change | blocks 指定变化前或变化后的方块，同时覆盖实体踩踏事件。可用于末影人、村民、羊和劫掠兽。 |
| damage | causes 选 FALL、DROWNING、CACTUS 等。仙人掌按真正的伤害类型识别。 |
| target | targets 选玩家、村民等目标生物 ID。causes 可用 Bukkit TargetReason，例如 TARGET_ATTACKED_ENTITY，匹配报复与普通寻敌。 |
| transform | targets 匹配转化结果，causes 可进一步匹配 TransformReason。 |
| barter | 控制猪灵以物易物。 |
| breed | allow 控制繁殖，cooldown-ticks 控制父母成功繁殖后的冷却，foods 代替成年动物的配种饲料（允许有效的新材料）。 |

每种行为可分别配置 allow 和类型条件。原版 mobGriefing 关闭时，部分行为在 Paper 事件派发前已经跳过。若同一世界需要“多数禁止、少数允许”，开启该世界的 mobGriefing，在生物行为规则中配置默认禁止和更高优先级的特例。

## 普通刷怪笼

kind: spawner 按笼子原有生物类型选规则。allow、min-delay/max-delay、count、range、total-spawns、total-kills、allow-type-change、silk-touch、label 均可单独设置。生成计数在实体成功加入世界后记录，死亡计数关联笼子身份并跨区块跟踪。on-exhausted 可设 disable、destroy 或替换方块 ID。destroy 和替换会真实改变世界。silk-touch 只奖励本规则内使用精准采集工具成功打掉的普通刷怪笼。全息标签使用一个临时 TextDisplay，变量有 {type}、{remaining}、{spawns}、{kills} 和 {warning}。

## 试炼刷怪笼

kind: trial 使用 waves 列出每波生物和数量。列表长度即总波数。单一生物写 entity 和 count，混合波可写 composition: {minecraft:zombie: 2, minecraft:skeleton: 1}。插件按成功生成数量推进，默认上一波的追踪生物清空才放行下一波，wait-for-clear: false 可以允许两波重叠。simultaneous 限制同时存活数。试炼进程、玩家侦测和奖励投放继续由原版管理。interval、range、reward-tables（表 ID 到权重）、reward-min-players、reward-nearby-permission 可独立设置。奖励条件按发奖时笼子激活半径内的在线玩家判定。普通和不祥模式分别读取其原始实体类型并匹配同一组规则。原版刷怪笼本身的原始调参保存在方块元数据中，重载后分批重新应用，关闭规则后已加载笼子分批恢复，未加载区块在下次由运行中的插件加载时恢复。已经耗尽后被销毁的方块无法通过关闭规则找回。

## 测试

在隔离测试世界启用 no-natural-animals，开 /wc debug on，去新生成的草地等待自然尝试，用刷怪蛋、繁殖分别验证来源差异。在另一个世界重复检查世界隔离。使用示例里的 arena 测试普通笼子耗尽/重启后计数、击杀后替换、试炼奖励和分波；如装有第三方自定义刷怪器，还需用对方插件的真实生成方式验证其传递给 Paper 的原因。

