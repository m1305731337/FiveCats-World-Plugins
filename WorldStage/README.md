# WorldStage · 方界求生世界阶段

适用 Paper 1.21.11、Java 21。默认从木器时代开始，六个时代共用一条阶段进度线。服主可以增删阶段、换推进条件、调物品获取限制和地图规则。配置内的部分数值是演示用初值，原需求书引用的完整数值附件未随文提供。

## 开一张测试地图

1. 停止准备安装的 Paper 实例，将发行包中的 `WorldStage-1.0.0.jar` 放进它的 `plugins` 目录。已有地图应先备份世界与数据库。初次启动会处理列为受控的世界，建议在启动前从发行包复制示例配置到 `plugins/WorldStage/`。
2. 打开 `config.yml` 设置 `worlds`。默认是 `world`、`world_nether`、`world_the_end`。首次管理原版默认边界时，初始半径为 1500，默认下界按 1/8 换算。矿物生成封印、旧区块扫描及领地豁免在 `blocks.yml` 中设置。
3. 本地单服默认 SQLite，数据文件为 `plugins/WorldStage/worldstage.db`。多服改用 MySQL 8，先建一个专用空库和能在该库建表、读写的账号，修改 `database.mode/url/user`，通过启动进程环境变量 `WORLDSTAGE_DB_PASSWORD` 传入密码。每个子服使用唯一 `server-id`，各服同步部署相同阶段文件。数据库类型、连接和子服标识变更后须重新启动。SQLite 与 MySQL 分别保存进度，切换数据源不会自动搬运历史记录。
4. 启动后检查控制台的 `WorldStage ready`。输入 `ws status` 查看当前时代、进度和兜底时间。玩家以 `/ws altar` 打开祭坛，主手拿橡木原木输入 `/ws donate item 3`，再用 `/ws codex` 查看时代图鉴。金币捐献依赖已注册的经济服务。实体祭坛需先在 `ui.yml` 设置所在世界、坐标及放置开关。
5. 在一次性测试地图上，把木器示例中的 `notice-seconds` 调为 8，重载后输入 `ws condition supplies set 256` 和 `ws condition hunters set 80`。观察预告，执行 `ws pause`，等待超过倒计时时间后再 `ws resume`。进入石器时代后核对等级上限 20、边界目标半径 3000、煤和铜解锁。样例终焉阶段需管理员手动开启。

## 配置入口

| 文件 | 可调整内容 |
|---|---|
| config.yml | 世界范围、数据库、子服同步、经济服务、捐献限额、先锋奖励、提醒、可选挂钩 |
| stages/*.yml | 阶段顺序、等级、半径、标签、条件组合、兜底、预告、入场命令与游戏规则 |
| gameplay.yml | 共用物品封锁表、途径开关、装备、附魔、铁砧、维度门禁、回退策略 |
| blocks.yml | 边界、粒子、矿物封印、伪装、地形分布、再生、工具许可和保护区域 |
| mobs.yml | 分阶段刷新、生态、环带、精英、词条、袭击、世界 BOSS |
| structures.yml | 原版结构解锁、自定义营地与模板、守卫、掉落、限时和重置 |
| events.yml | 追赶机制、仪式、首达、血月、腐化、共建、补给、陨石与赛季结束 |
| ui.yml、messages.yml | 祭坛位置和按钮、图鉴、常驻提示、播报文案与渠道 |

修改后执行 `/ws reload`。YAML 本身的语法错误和多数核心字段错误会指明文件或配置项。删除阶段文件可减少阶段数量，已进入的阶段 ID 不能在运行中重排。

## 命令

普通玩家默认拥有 `worldstage.use`，可使用 `status`、`altar`、`codex`、`donate coin|item <整数>`、`vote` 和 `history`。票数仅在阶段设置为投票兜底且已到期时累计。

管理权限为 `worldstage.admin`，默认 OP。使用 `/ws next` 强制推进，`/ws set <ID或序号>` 跳转，`/ws condition <id> add|set <值>` 调试进度，`/ws border <世界> <半径> [格/秒]` 扩大边界。可用 `/ws structure spawn <id> <世界> <x> <y> <z>`、`/ws boss spawn <id> <世界> <x> <y> <z>`、`/ws regen <矿区>` 检查配置实例。`/ws debug` 给出队列、TPS 门槛及待核对的捐献流水。

`/ws season reset` 要求在确认时间内重复输入，先保存数据库快照，再开启新赛季并清理旧世界记录。控制台打印快照 ID。`/ws season restore <快照ID>` 同样需要双确认。换季应配套备份和更换地图。数据库快照保存插件记录，世界目录中的玩家建筑、已开过的箱子和其他插件的余额需各自备份。详细恢复流程见 `docs/storage.md`。

阶段入场、先锋奖励和仪式礼包逐条建立持久的发奖流水，重启后可继续发送。若崩溃恰好发生在第三方命令执行与记账之间，先用 `/ws rewards list` 查流水，在对应经济或物品插件核查到账情况，然后用 `/ws rewards ack <流水号>` 确认已到账，或 `/ws rewards retry <流水号>` 重试。两项操作均需二次确认。对于能按业务号去重的发奖指令，可在命令中传入 `{receipt}`，启动时自动用原流水号重投。仅对实际实现幂等接口的命令启用该写法。快照恢复会同步恢复可发放指令的清单；已完成的外部奖励保留送达记录。

## 构建

在本目录用 JDK 21 执行 `mvn package`。源码位于 `src/main/java`，配置位于 `src/main/resources`。部署配置见 `config-example/`。
