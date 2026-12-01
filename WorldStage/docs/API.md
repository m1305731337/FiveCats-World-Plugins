# WorldStage 开发接口

插件声明 `softdepend: [WorldStage]` 或 `depend: [WorldStage]`，编译时将发行 JAR 作为 provided/compileOnly 依赖。运行时从 Bukkit 服务管理器获取 `cn.fivecats.worldstage.api.WorldStageApi`。涉及玩家、世界、配置与其它插件回调的调用均在 Paper 主线程执行。

```java
var api = Bukkit.getServicesManager().load(WorldStageApi.class);
if (api != null) {
    Stage worldStage = api.current();
    Stage playerStage = api.personal(player);
    double progress = api.progress("supplies");
    boolean unlocked = api.mayObtain(player, resultStack);
    api.record("custom", "tower_clear", 1, player.getUniqueId());
}
```

`stages()` 按序返回不可变的阶段定义。`Stage` 提供 ID、显示名、上限、最低等级、半径、标签、条件及仪式命令。个人阶段取世界进度与玩家等级门槛允许的较低档。`record` 把事件增量写到所有匹配类型与目标的条件。也可注册 `WorldStageApi.ConditionProvider`，通过 `value(target,stage)` 返回外部系统已有的绝对进度。

## 提供方接口

| 服务或挂钩 | 契约 |
|---|---|
| WorldStageApi.LevelProvider | `int level(Player)`。也支持填入等级插件发布的整型 PAPI 变量。 |
| WorldStageApi.EconomyProvider | `boolean withdraw(Player,double)`、`boolean deposit(Player,double)`。成功才返回 true，失败应保持余额。可配置 Vault 与服务优先次序。 |
| play.CustomItemResolver | `String id(ItemStack)`。CloudItems 使用公开的 `CloudItemsApi.itemId`，其他引擎可自行注册标识服务。 |
| world.WildernessProtection | `isClaimed(Location)` 判断保护区域，`outside(World,x,z,radius)` 返回新边界之外的领地 ID，给换季扫描和补偿命令使用。 |
| CloudForge | 配置 `forge-recipes` 将实际 recipeId 映射至阶段解锁标签，插件监听可取消的锻造尝试与材料入槽事件。 |
| Dynmap、BlueMap | 可独立打开，按各自公开的 Marker API 维护世界边界和已发现的遗迹。默认标记层 ID 为 `fivecats_worldstage`。 |

库中的 CloudCoins 对当前开发者公开的是掉落和命令入口；金币捐献通过 Vault 经济服务或上述 EconomyProvider。CloudWorlds 的公开 API 提供 world metadata，坐标级保护由 WorldGuard 或已注册的保护服务提供。升级第三方插件后应核对相应 API 签名和联动。[BlueMap 标记 API](https://github.com/BlueMap-Minecraft/BlueMapAPI) · [Dynmap 标记说明](https://github.com/webbukkit/dynmap/wiki/Using-markers)

## Bukkit 事件

核心事件位于 `cn.fivecats.worldstage.api`。使用 `WorldStageChangeEvent.Pre` 可在发起变更的子服取消推进。`WorldStageChangeEvent.Post` 在数据库确认且本地进入对应阶段后发出，同一子服同时发布 `LevelCapChangeEvent`。单个条件满足时发出 `StageConditionCompleteEvent`。条件完成通知允许在重启后重报，经济奖励请使用持久的唯一领取键。

玩家事件位于 `cn.fivecats.worldstage.play`，包括 `PersonalStageChangeEvent` 和 `MilestoneEvent`。世界事件位于 `cn.fivecats.worldstage.world`，包括 `BorderExpandEvent`、`OreAwakenEvent`、`StructureSpawnEvent`、`StructureFirstLootEvent`、`StructureResetEvent`、`WorldBossSpawnEvent`、`WorldBossDeathEvent`。各事件有独立的 HandlerList。原版结构门禁使用 Paper 的异步可取消生成事件。[Paper 1.21.11 AsyncStructureSpawnEvent](https://jd.papermc.io/paper/1.21.11/org/bukkit/event/world/AsyncStructureSpawnEvent.html)

尸潮插件可以从 `WorldStagePlugin.worldModule().getStageMobTable(序号)` 读取解锁表。生成豁免与精英属性使用 `worldstage` 命名空间，见 `docs/world.md` 的 PDC 说明。资源包、称号和礼包由服主配置的命令或对应提供方执行。

## PlaceholderAPI

| 占位符 | 返回值 |
|---|---|
| %ws_stage_id%、%ws_stage_name%、%ws_next_stage_name% | 当前 ID、当前名、下一阶段名 |
| %ws_level_cap%、%ws_personal_stage% | 世界等级上限、在线玩家的个人阶段 ID |
| %ws_progress_percent%、%ws_condition_supplies% | 满足组合所需的进度、指定条件数值。可将 supplies 换成条件 ID |
| %ws_fallback_days%、%ws_border_radius% | 距离兜底的天数、当前阶段基准半径 |
| %ws_donate_total%、%ws_donate_rank% | 在线玩家本阶段累计捐献及名次 |
| %ws_season_days_left% | 距配置截止日期的天数；未设置日期返回 -1 |

读取当前已提交的进度可能滞后一个同步周期。异步计分板读取周期缓存，个人变量以在线玩家为范围。原版命令、任意第三方发奖命令和 Vault 扣款均无法与 WorldStage 数据库共用事务，建议经济提供方支持幂等业务号；未确定结算结果的捐献进入核对流水。
