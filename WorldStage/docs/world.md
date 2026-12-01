# 世界规则与验收

世界范围取自总配置。边界、矿物及野外农业在 `blocks.yml`，生物和 BOSS 在 `mobs.yml`，建筑、守卫、箱子和定时遗迹在 `structures.yml`。所有坐标模板均随 JAR 释放至插件数据目录的 `structures/`。已有同名模板会保留，服主可直接替换后重载。

## 边界

每阶段填写半径，世界可设置中心和半径比例。普通推进、回退和管理调节保留已扩大的边界。第一次接管原版默认大小时设置初始半径。赛季重置或管理员还原快照可收缩，控制台会报告相交的 WorldGuard 区域、额外注册的领地和配置保护区。可在 `guard-reset-commands` 中使用 `{world}`、`{claim}`、`{radius}` 执行迁移或补偿。领地制度和补偿金额由服主填写。

`damage` 使用配置伤害和缓冲距离，`vanilla` 使用原版参数，`teleport` 会在已载入的边界内、按配置搜索半径选择距越界位置最近的安全落脚点；附近无候选时检查世界出生点。扩张支持 BossBar 和首次开拓奖励。原版客户端固定绘制边界墙；可调颜色、可视密度、粒子大小作用于额外粒子。开启预生成后，有可用 Chunky 服务时申请 square 扩张任务，否则内置游标跳过旧环带，按节拍调用 Paper 异步区块 API。内置限速由 `pregen-interval-ticks` 控制，Chunky 自己负责其限速。Chunky 同世界已有任务时保留当前任务。

## 生物

`unlock` 分阶段累计。白名单模式只接收已经解锁的种类，黑名单模式按禁用表拒绝。自然、袭击、刷怪笼及召唤等来源可以分开指定。群系权重、环带密度与禁刷种类、天气及自然尝试保留率依次作用于原版尝试。动物与怪物可分别填入解锁表和 SpawnCategory 上限。`per-player` 对附近最近玩家管理的已加载生物数量限流。世界或自然函数没有凭空增加原版尝试次数；当需要额外实体时，可通过 `weather-spawns` 的配置命令产生。

血月倍率会进入刷怪和精英判定。精英有按环带的上限、时间窗、品质权重、词条数范围和血量/攻击倍率。需要战斗插件对接时可读 BYTE 类型的 `worldstage:horde_exempt`（须在调用 CreatureSpawnEvent 前写入），以及 `worldstage:level` INT、`worldstage:quality` STRING、`worldstage:affixes` INT。配置自定义命令可以调用其他怪物插件。BOSS 支持管理员生成和每周/每日五段 cron、固定位置、血条、存活期限、击杀和伤害排名命令。例如在铜器时代执行 `/ws boss spawn wilderness_champion`。伤害榜保留在本次插件运行内。

## 矿脉、农业与保护

普通新区块通过 BlockPopulator 处理，压缩记录原矿与伪装材质后再在 LimitedRegion 中封印。旧区块在加载时从不可变 ChunkSnapshot 异步查找，主线程复核当前位置后按预算改动。自定义矿脉表允许重写指定矿物的高度、尝试次数、矿脉大小和环带倍率，配置空表时保留原版矿脉分布。阶段推进只唤醒仍是原伪装的矿格。玩家挖掘、放置、爆炸、活塞操作会令相应伪装失效。玩家放下的矿物有标志，不能作为原生矿反复再生。

每个矿区可指定长方体和中心环带、恢复周期、备选矿石、热点周期/半径/加速倍率。只在原位置仍是空气、没有领地保护且当前阶段允许时回填。区块卸载会挂起，重载后补办。`/ws regen <矿区>` 提前到期当前已加载矿区记录。开启野外农业后在在线玩家附近的已载入区块按配置选择植株、季节、地面和刷新周期。也可在主线程调用 `worldModule().refreshPlant(id,location,season)`。

`hooks.worldguard` 控制 WorldGuard 查询。`hooks.cloudworlds` 控制实测 API 签名所对应的世界元数据查询；`cloudworlds-protection.meta-key/meta-value` 指定整世界保护标记。自有领地系统可通过 Bukkit ServicesManager 注册 `cn.fivecats.worldstage.world.WildernessProtection` 进行坐标判定及返回缩界影响清单。保护插件自身先取消的事件会被跳过。配置保护长方体覆盖的区块不会在生成线程改地形。有活动坐标保护提供器、WorldGuard 已定义区域或 CloudWorlds 保护标记的世界会转到区块加载后的主线程坐标复核流程。此时老矿封印/苏醒仍生效，生成期的自定义分布不在该保护世界写入。

矿区支持直接填坐标；WorldEdit 选区可由服主将两角写入配置。工具表支持原版材料、PDC key 和 `cloud:<物品ID>`。使用 CloudItems API 时按总配置开关读取。

## 遗迹

原版遗迹在 AsyncStructureSpawnEvent 阶段按注册名取消。木器时代的废弃村庄由随包的双屋废墟 NBT 生成，默认没有村民、铁傀儡或高阶段战利品。还提供废弃营地、陨石、奇观、补给和限时军械库。自然生成仅在新区块内按定义顺序尝试，限制全世界同类实例数、每区块一处、跨遗迹最小间距。名额由数据库串行事务保留，最终放置前再次检查位置。文件可导入原生 NBT；安装 WorldEdit 后可使用 `.schem` / `.schematic`。单模板最多 16×32×16，必须落在一个已经加载的区块内，且足迹有地基。模板可在地表、地下天然空腔或海底定位。方形模板可旋转四向，长方形随机 0°/180°。内置模板和玩法使用原生 NBT，无额外插件依赖。

默认距出生点至少 96 格、距祭坛配置坐标至少 24 格，也可另设主城缓冲区。奇观模板默认允许设在祭坛和出生点附近，仍检查其他保护和建筑占用。手动尝试可用 `/ws structure spawn camp world 248 65 248`，应选择本地图实际平坦的位置。未清守卫前，开箱、破坏、爆破、漏斗抽取均受限。首次发现进入图鉴，有地图服务时通知标记，没有时可发坐标纸。全服首次打开已清守卫的箱子通过同一数据库唯一键结算。

周期重置从数据库内的结构方块状态快照按 tick 分帧恢复。默认保留玩家放置/挖改位置，且不清玩家有物品的容器；野外空箱可重新分配当前阶段战利品并重刷守卫。限时遗迹使用 cron 预约，过期清理在区块再次加载后继续。过期清理只触及结构快照记录的、仍保持原状的方块。区域成为领地后，自动复原和清理暂停。快照包括建筑的方块状态，模板中的特殊方块实体附加数据仅在初次原生 NBT/WorldEdit 放置时完整导入。

## 可验收范围

- 独立开发者接口有 `getStageMobTable(int)`、`stageRadius(World,int)`、`siteIds()`、`spawn(String,Location)` 和 `refreshPlant(String,Location,String)`。spawn 返回 true 表示已申请，实际生成以 StructureSpawnEvent 为准。
- 同名包的事件有 BorderExpandEvent、OreAwakenEvent、StructureSpawnEvent、StructureFirstLootEvent、StructureResetEvent、WorldBossSpawnEvent 与 WorldBossDeathEvent。
- 首次人工测试宜在新建普通地形测试图进行。先在木器尝试用木镐开采煤、观察生物与遗迹，再推进到铜器验证旧区块铁矿苏醒、领取首次探索、旧营地周期补货，以及有玩家改建的格子被跳过。
- 尚需按服主实际插件和地图库实测 WorldGuard / CloudWorlds、CloudItems 自定义工具、Chunky、WorldEdit 模板、保护优先级及 TPS / 内存。回滚数据库不包含世界 region 文件，赛季换图时应同时保存世界、数据库和插件配置。
