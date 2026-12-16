# Kiko 任务库与状态管理

这里说明存储层的维护方式。玩家命令、计划和条件的用法见[任务执行指南](kiko-task-workflows.md)。

## 一次请求如何提交

[AgentStore](../fabric/src/main/java/top/spco/kiko/session/AgentStore.java) 是命令、Web、对话和后台工作的共同入口。每个存档共用一把锁和一条 SQLite 连接。一次操作里的问题、记忆、计划、物资预留和执行记录都在同一个外层事务中提交。模型请求、世界采样和玩家答复在事务外等待。

例如选择“回答并记住”时，`AgentContinuations` 会检查身份和问题版本，再让 `AgentMemories` 写入用户记忆及其修订记录，随后登记回答。最后一个问题得到回答后，任务才会重新排队。中途出现冲突或写入失败时，整次操作回滚，原问题仍然可答。

| 要修改的内容 | 对应组件 |
| --- | --- |
| 连接、事务、通用记录和增量建表 | `AgentDatabase`、`AgentSchema` |
| 任务和记忆列表、详情、执行快照 | `AgentQueries` |
| 创建、编辑、协作权限、暂停和恢复 | `AgentTaskEditor` |
| 提问、回答、会话续接、长期记忆 | `AgentContinuations`、`AgentMemories` |
| 比对新旧计划和检查循环依赖 | `AgentPlanDiff`，只处理输入数据 |
| 应用计划、依赖解锁、父链汇总和归档 | `AgentPlans` |
| 等待条件、验收规则、采样结果 | `AgentFlow` |
| 进度、重试、完成周期、候选经验 | `AgentProgress` |
| 游戏时长换算、唤醒计划和日历周期 | `GameTicks`、`AgentWake`、`AgentSchedule` |
| 调度候选、祖先约束、库存预留 | `AgentQueue`、`AgentReservations` |
| 状态定义、暂停恢复规则和任务表写入 | `AgentTaskState`、`AgentTaskTransitions` |

## 计时与升级

服务器启动时先读取主世界的 `getGameTime()`，再打开任务库。主世界更新后、处理控制台命令前发布最新值，Web 和工作线程只读这个快照。空服暂停期间调度器仍能处理日历和服务请求，游戏刻保持不变。

| 字段 | 含义 |
| --- | --- |
| `game_tick` | 列表或详情查询时的累计游戏刻，仅随响应返回 |
| `wake_tick` | 相对等待到期的游戏刻，与 `wake` 互斥 |
| `deadline_tick`、`probe_after_tick` | 条件超时与下次检查的目标游戏刻 |
| `wake` | 指定日期或日历任务的 Unix 毫秒时间戳 |

目标为 0 表示未设置。剩余游戏秒数为 `max(0, 目标刻 - game_tick) / 20`。租约、预留、记忆有效期、日志与网络超时使用现实时间。定时任务的候选查询、父计划推进和最终领取共用到期条件。

第一次打开 0.3.0 及更早的任务库时，启动事务为相对等待和现场检查换算剩余游戏刻，保留带 `start_at` 的唤醒时间。旧版没有保存每次改期使用的时间类型，因此无日历锚点的单次日期等待也按剩余时长迁移。新版本改用独立字段，重复打开不会再次换算。降级时请恢复升级前的完整存档。

## 状态和执行权

[AgentTaskState](../fabric/src/main/java/top/spco/kiko/session/AgentTaskState.java) 定义持久化名称、游戏内显示名和允许执行者提交的检查点。SQLite、Web 和工具协议沿用原有的小写值。问题的 `pending`、`answered`、`cancelled` 是独立的答复状态。

| 任务状态 | 恢复或推进方式 |
| --- | --- |
| `queued`、`waiting` | 通过身份、依赖和父链校验后才能领取。定时等待须到期，两个唤醒字段均为零的等待需要手动处理。 |
| `running` | 由领取操作产生。执行者必须同时持有匹配的编号、版本、令牌、未过期的租约并满足祖先约束。 |
| `waiting_user` | 全部问题回答后回到队列。取消任务会关闭尚未回答的问题。 |
| `waiting_condition`、`verifying` | 采样完成后重新检查版本和父链，过期的结果直接丢弃。等待超时转到待核实。 |
| `blocked`、`waiting_children` | 等待前置任务或子计划。子任务变动时沿祖先链更新快照。 |
| `paused`、`review` | 暂存原有时间、条件等待或验收状态。存在未确认操作时须先核实，再带说明重试。 |
| `failed` | 可以人工恢复，也可由上级计划按原有重排预算处理。 |
| `completed`、`cancelled` | 终态。周期任务交付本轮后进入下一次等待，旧子计划归档。 |

[AgentTaskTransitions](../fabric/src/main/java/top/spco/kiko/session/AgentTaskTransitions.java) 集中写入 `tasks` 表。一般状态变更会同时推进版本、撤销原执行权、释放预留。领取、续租、重启恢复和成批解锁使用各自带条件的 SQL。续租不推进版本，首次补充验收规则则在提交成功后同步执行者的版本。

- 手动修改先核实权限和表单版本，再计算依赖、等待和验收约束，最后写入目标状态。历史记录保留发起的操作。
- 父任务的版本也代表整棵子计划的快照。恢复后仍需等待子任务时，状态只写入一次，汇总更新另推进一次版本，以使旧表单失效。
- 重启时，执行中断且没有未确认操作的普通任务重新排队。会话续接和缺少回执的任务转入待核实，避免重复执行。
- 条件中间读数和预留扣减不会单独推进任务版本。达到等待或验收的推进条件后，再写入相应的状态。

## 验证改动

在仓库根目录运行 `./fabric/gradlew.bat -p fabric build -PwebChecks -PgameTests`。浏览器检查需要 Node 和 Playwright。只运行标准 Java 回归可用 `./fabric/gradlew.bat -p fabric test`。

[AgentStateChecks](../fabric/src/test/java/top/spco/kiko/session/AgentStateChecks.java) 在测试库用 SQLite 触发器验证跨表回滚、执行权与预留、父任务写入次数和重启失败后的恢复，并用缺少新字段的旧库验证重复打开。并发、协作、等待与周期等场景还由 `AgentRegressionChecks` 和 `AgentFlowChecks` 覆盖。
