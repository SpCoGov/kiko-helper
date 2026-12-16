# Kiko Helper

Kiko Helper 是用于 Minecraft Java 26.3 的纯服务端 Fabric 模组，无需客户端安装。启用后，「麦泽（Kiko）」可以常驻服务器，也可以仅在执行任务时上线。玩家在公屏提及「麦泽」或 `Kiko`，或通过 `/kiko` 命令即可交互，处理寻路移动、仓库盘点、潜影盒存取、配方计算与物品合成、投影缺料核对及 Carpet 假人控制等工作。

模型接口同时兼容 OpenAI Responses API、Anthropic Messages API 与 Google Gemini API。

## 功能特性

- **玩家实体与自动寻路** 独立 UUID 与 Mojang 签名皮肤，具备死亡自动重生、断线重连及防刷屏豁免机制；内置服务端异步 A\* 寻路，支持单目标前往与多节点按顺序连续途经（后台跨节点预拼接不间断过弯），涵盖开门、爬梯、涉水、跨沟跳跃，主动规避岩浆与敌对生物，并对远距离目标自动分段寻路。
- **仓库管理与物品流转**：可将单箱或复合三维区域（多选区合并与扣减）登记为仓库并绑定多组别名与可用工作台（支持按坐标配置或自动扫描仓库选区），自动校验重名与选区重叠；提供整仓盘点、容器存取、免放置读写潜影盒、容器与潜影盒批量互转，以及按原版抛物线物理模型将物品投掷至指定坐标或玩家脚边。
- **种子世界生成搜索（免区块加载）**：直接复用本服世界生成器与种子在后台线程纯数学计算结构坐标（涵盖全维度原版及数据包结构、下界要塞与堡垒遗迹同网格权重竞争、筛选带鞘翅船的末地城 / 带地下室的雪屋 / 多十字路口下界要塞、搜索 128 格挂机球多联女巫小屋/神殿中心）、生物群系（含地表预估高度与跨维度坐标换算）、史莱姆区块（周围区块字符图、2×2 / 3×3 连片方阵与 128 格最佳挂机中心）及装饰地物（按独立特征种子秒算紫水晶洞与多联紫水晶洞中心、含钻/含煤化石、沙漠水井及刷怪笼高概率候选点），全程零区块生成、零存档膨胀且不向外泄露原始数字种子。
- **世界状态读取、村民交易与合成**：提供区域方块扫描、方块状态与方块实体批量读取（告示牌正反面文本、讲台书页、熔炉/漏斗/合成器状态、比较器信号等），以及周围实体扫描与详情查询；支持按区域列出村民、按买卖商品/附魔/价格精准筛选村民交易项、严格复用原版机制与村民/流浪商人交易（同步占用 `isTrading` 状态、完整触发折扣、断货补货与升级经验），以及对未交易村民透视 1–5 级交易并在校验职业交易表范围后连续刷新（类 Visible Traders + Trade Cycling）；支持获取可用工作台与切石机列表、递归折算备料清单，并消耗麦泽自身背包材料完成工作台合成或切石机制作。
- **共享投影**：通过 Syncmatica 查找图纸和共享者（`find_schematics`），用放置 UUID 查询旋转、镜像、原始尺寸、放置后的世界范围、非空气方块范围、方块和实体数量及子区域明细（`get_schematic_info`）。按放置后的世界坐标读取分层图或坐标映射（`read_schematic_blocks`），查询方块状态、告示牌、合成器和容器逐槽物品（`read_schematic_block_data`）。这些查询无需加载施工区块，库存仅反映图纸记录。用 `read_schematic_entities` 查图纸保存的实体坐标、朝向和属性。现场缺料统计（`get_missing_materials`）需要加载施工范围。
- **投影验收** 用 `compare_schematic` 核对已加载范围的方块类型、状态、方块实体、容器槽位以及实体位置、类型和朝向。与 `read_schematic_entities` 共用 `axis` 和 `layers`，默认沿 Y 轴从放置后包围盒的最低层开始编号。`{"axis":"x","layers":[0,2]}` 只选最小 X 和最小 X 加 2 两个平面，`{"layers":[0,1,2,3,4]}` 选底部五层，`[]` 选全部。区块未加载、容器库存未知等情况会列入 `unverified_counts`。
- **Carpet 与服务端命令**：控制假人上下线、移动及双向物品交接。代执行服务端命令时严格继承提问玩家自身的权限等级。
- **进食和饮用** 游戏内可让麦泽或工作分身一次吃或喝一份物品。先用 `get_kiko_inventory` 核对物品和药水种类，再用 `logistics_action` 中的 `consume_item` 指定物品 ID 和槽位，例如 `{"slot":12,"item":"minecraft:bread"}`。支持背包 0–35 和副手 40。工具等待原版使用结束后返回物品、饥饿值变化和当前状态效果，使用中断时不会报告成功。喷溅和滞留药水不能饮用。
- **装备和副手** 在游戏内可让麦泽或工作分身穿脱、替换自己的头部、胸部、腿部和脚部装备，或把背包物品整叠放入副手、取回及交换主副手。先用 `get_kiko_inventory` 查看物品的 `slot`，再调用 `logistics_action` 中的 `manage_special_slot`。例如 `{"action":"put","slot":"offhand","inventory_slot":12}` 将背包第 12 号格的物品放入副手，`{"action":"swap_hands","slot":"offhand","inventory_slot":-1}` 等同按 F，`{"action":"take","slot":"chest","inventory_slot":-1}` 自动收回胸部装备。穿戴和取下由原版背包槽位判定，生存模式无法取下或替换带绑定诅咒的装备。旧物无法放回背包时取消整次操作。
- **会话调度与模型路由**：按玩家隔离对话历史、待办队列与中途引导（Steer）通道，任务执行期间补充的说明会在下一轮自动并入当前任务；多人并发请求控制麦泽实体移动或存取合成物品时按 FIFO 租约自动排队（纯查询请求完全并行）；超长上下文按阈值自动归纳为中文摘要；任务模型默认从基础档起步，仅由模型根据客观任务复杂度在首轮或执行中途自主决定是否升档；内置纯 Java 多语言 Minecraft Wiki 查询工具（默认中文，支持英文、文言等分站）及模型端联网搜索开关。
- **Web 管理面板**：内置后台管理页面，供管理员查看实时运行任务、全服对话与工具调用记录、Token 用量趋势、本地单价估算与官方账单对账、Skill 状态及数据库占用。
- **阶段耗时诊断**：对话调用轨迹展示 Token 计数、模型请求、工具执行、实体排队、服务器调度、世界动作等待和结果保存的起止时间与耗时，进行中的阶段随自动刷新更新。阶段记录写入对话数据库。「麦泽计时」起止日志仅在 DEBUG 级别输出，默认控制台保留网络重试等告警。嵌套或并行阶段不可直接相加；模型请求无法进一步区分服务商内部排队与推理耗时，旧记录也无法补出未采集的阶段。
- **读取指定会话**：所有玩家（含聊天桥用户）可向麦泽提供完整玩家名和会话 ID，例如「麦泽，读取 SpCo 的会话 #123」。麦泽通过 `assistant_ext` 工具包中的 `read_chat` 校验两者匹配后分页读取提问与回复（每页 5 轮，第一页最新），不需要管理员权限，也不会切换或修改原会话。历史内容仅作参考资料。

## 构建与部署

构建依赖 **Java 25**（仓库内附 Gradle 9.5.0 Wrapper）：

```sh
./fabric/gradlew -p fabric build
```

Windows PowerShell：

```powershell
.\fabric\gradlew.bat -p fabric build
```

构建会自动执行标准 JUnit 测试。原有 `javaChecks` 命令仍可用。分组结果见 `fabric/build/reports/tests/test/index.html`。构建完成后，将 `fabric/build/libs/kiko-helper-0.3.0.jar` 放入服务端 `mods/`，同一台服务端只保留一个版本的 Kiko。

| 测试范围 | 在仓库根目录执行 |
|---|---|
| 运行 Java 用例 | `./fabric/gradlew -p fabric test` |
| 生成任务与记忆模块的 Javadoc 并检查注释和链接 | `./fabric/gradlew -p fabric agentJavadoc` |
| 检查桌面和移动布局、跨页编辑、回答、记忆与聊天滚动 | `./fabric/gradlew -p fabric webChecks` |
| 在新建的 Fabric 测试世界中验证容器预留、对话切换、按需上线与停服权限 | `./fabric/gradlew -p fabric agentGameTest` |
| 构建并运行全部检查，包含 Javadoc 校验 | `./fabric/gradlew -p fabric build agentJavadoc -PwebChecks -PgameTests --rerun-tasks` |

浏览器检查需要 Node.js、可通过 `require("playwright")` 加载的 Playwright，以及 Edge、Chrome 或 Chromium。游戏检查加载打包后的模组，使用本机模拟模型。每次在 `fabric/build/gametest/server-*/` 下新建独立世界，报告位于该目录的 `reports/agent.xml`。

**服务端前置依赖**：
- Fabric Loader `>= 0.19.5`、Fabric API `0.165.2+26.3`
- Syncmatica `>= 0.3.20`
- Carpet `26.3`

SQLite JDBC 驱动、Forge Config API Port `26.3.1` 以及默认 Skill 均已内嵌至模组 JAR，无需额外部署。

## 配置说明

首次启动服务端后，将在 `config/kiko/` 下生成 `ai.toml` 与 `service.toml`（若存在旧版 `.properties` 配置文件会自动迁移并保留原文件备份）。

管理员登录网页后，打开 **系统配置**。在对应文件内编辑并点击 **保存并应用**。网页会校验设置并写回服务端的 TOML 文件，无需重启 Minecraft。

| 页面 | 同步文件 | 生效时间 |
|---|---|---|
| 服务与事件 | `config/kiko/service.toml` | 服务启停、按需上线、事件订阅和新事件的工具权限在保存后生效。修改出生点后，下次上线或重生时使用新位置。 |
| 模型与接口 | `config/kiko/ai.toml` | 新任务自动使用保存的供应商、密钥、模型、代理、搜索、限额及上下文设置。已在执行的任务沿用启动时的参数。 |

在“模型与接口”中，用“正在编辑”选择顶层或任一供应商配置组，用“保存后启用”选择实际使用的组。已有密钥只显示设置状态，留空保留原值，勾选“清除已保存的密钥”才会移除。开启自动刷新后，网页会检测文件或游戏命令造成的变化。未保存的改动不会被自动刷新覆盖。出现版本冲突时，请先记下改动，重新读取后再编辑。

### 1. 模型与接口配置（`config/kiko/ai.toml`）

`ai.toml` 保存后将在下一项任务直接生效，无需重启服务端（兼容读取旧版驼峰键名 `compactThresholdTokens`、`historyTurns`、`conversationIdleMinutes`、`subagentModels`）：

```toml
# 可选：当前启用的供应商配置组名称（如 "openai_main"、"claude"、"gemini"）；留空则直接使用顶层配置
active_profile = ""

# 接口协议：openai、anthropic 或 gemini
provider = "openai"
base_url = "https://api.openai.com/v1/"
# 可选 HTTP 代理：留空自动读取 HTTPS_PROXY / HTTP_PROXY 环境变量与系统代理；填 direct 强制直连；或填如 "http://127.0.0.1:7890"
proxy = ""
api_key = ""
default_model = ""

# 模型端联网搜索与内置 Minecraft Wiki 查询开关（默认中文，支持其他语言分站）
web_search = true
mcw_wiki = true

# 推理强度（留空使用模型默认值；可选 none/minimal/low/medium/high/xhigh/max，视模型而定）
reasoning_effort = ""
# 单次模型回复输出上限（包含推理 token；0 表示不限制，默认 0）
max_output_tokens = 0
# 单次任务工具调用上限（0 表示不限制）
max_tool_calls = 0
# 允许同时调度的工作分身（Kiko_xxx）上限（0 表示停用，默认 4）
max_workers = 4

# 触发上下文压缩的输入 Token 阈值、附带的近期原文轮数（0-50）、空闲自动新开对话间隔（分钟）
compact_threshold_tokens = 90000
history_turns = 5
conversation_idle_minutes = 10

# 模型梯队（按能力由低到高排列，default_model 自动排在首位；用于首轮路由与中途升档）
models = []
# 并行只读子代理使用的两个模型 ID（留空则沿用主模型）
subagent_models = []

# 可选：OpenAI 官方用量与账单查询凭据，或本地快照路径
openai_project_id = ""
openai_admin_key = ""
quota_snapshot = ""

[context_window_tokens]
# 可选，仅用于侧栏与 /kiko context 计算总窗口占比，例如：
# "gpt-5" = 128000
```

**多供应商配置组切换（可选）**：可在同一个 `ai.toml` 中定义多个 `[组名]`（或 `[profiles.组名]`）段落，仅需修改顶层 `active_profile` 即可一键切换供应商，保存后下一项任务立即生效：

```toml
active_profile = "claude"
proxy = "http://127.0.0.1:7890"
compact_threshold_tokens = 90000
history_turns = 5

[openai_main]
provider = "openai"
base_url = "https://api.openai.com/v1/"
api_key = "sk-..."
default_model = "gpt-5-mini"
models = ["gpt-5-mini", "gpt-5"]

[claude]
provider = "anthropic"
api_key = "sk-ant-..."
default_model = "claude-sonnet-4-5"
models = ["claude-haiku-4-5", "claude-sonnet-4-5"]
subagent_models = ["claude-haiku-4-5", "claude-haiku-4-5"]

[gemini_proxy]
provider = "gemini"
base_url = "http://127.0.0.1:8045"
api_key = "proxy-key"
default_model = "gemini-2.5-pro"
```

> 启用配置组时，`provider`、`base_url`（省略时按组内 `provider` 自动采用官方默认地址）、`api_key`、`default_model`、`models`、`subagent_models`、`reasoning_effort` 与 OpenAI 账单凭据按组严格隔离，互不串用；`proxy`、`web_search`、`mcw_wiki`、`max_*` 与上下文压缩参数默认继承顶层全局值，也可在组内单独覆盖。

**接入 Anthropic（Claude）时**，将 `provider` 设为 `"anthropic"`，`base_url` 填写 `"https://api.anthropic.com/v1/"`（省略时自动默认此地址；若使用反向代理或第三方网关，需保留 `/v1` 路径前缀），并将 `default_model`、`models`、`subagent_models` 替换为对应的 Claude 模型 ID。Anthropic 协议不支持 `none` 与 `minimal` 两档 `reasoning_effort`。

**接入 Google Gemini 时**，将 `provider` 设为 `"gemini"`：
- 官方接口：`base_url = "https://generativelanguage.googleapis.com/v1beta/"`（省略 `base_url` 时默认采用此地址）。
- 反向代理或第三方网关：将 `base_url` 填为对应地址（不带 `/v1beta` 时会自动补全），并填写密钥与模型 ID。模组会自动对工具 Schema 做兼容清洗、完整保留多轮 `thoughtSignature` 思维签名，并将 `web_search` 拆分为独立的 Google Search Grounding 子请求以避免与本地函数工具冲突。

OpenAI、Anthropic 或 Gemini 中转站的输入 Token 计数接口返回 404 或 405 时，同一地址、协议和模型的任务及侧栏会共享这一结果一小时。期间使用本地估算判断是否达到压缩阈值，达到阈值时照常整理可压缩的历史记录。一小时后，下次计数会重新尝试该接口。

### 2. 服务状态与 Web 面板配置（`config/kiko/service.toml`）

首次安装默认停用麦泽服务。管理员进服后可通过 `/kiko spawnpoint` 设置出生点，再执行 `/kiko start` 启用服务。

#### 麦泽按需上线

在 Web 管理面板的 **系统配置 → 服务与事件 → 麦泽服务** 中勾选 **仅在执行任务时上线**，或在 `service.toml` 中设置 `task_only_online = true`。保存后生效。

| 配置项 | 默认值 | 作用 |
| --- | --- | --- |
| `enabled` | `false` | 启用麦泽服务，等同于执行 `/kiko start`。停用时中断正在执行的任务。 |
| `task_only_online` | `false` | 服务开启时，默认保持麦泽在线。设为 `true` 后，空闲时实体下线，服务保持运行。 |

按需模式下，游戏、QQ 和 Discord 仍可发起任务。对话、到期且可执行的后台步骤、管理员寻路和需要本体的现场核对会唤醒麦泽。并发任务共用一个本体，最后一项工作和公屏回复完成后才下线。等待定时、玩家答复或前置任务时不需要常驻。空闲时侧栏和面板显示“待命（按需上线）”。

同一次服务运行中，麦泽按需上线时会接着上次待命的位置继续。重启服务、调整出生点或原位置失效后使用配置的出生点。实体离线期间无法触发受击、饥饿事件，也不会执行杀戮光环。希望麦泽持续在场时请保留默认值。

#### 一次性空服停机

有原版 `/stop` 权限的管理员或控制台可执行 `/kiko autostop`。如果只剩 Carpet 假人、Fabric 假人、麦泽本体或工作分身，或者玩家列表已空，服务器会等当前工作结束，随后自动保存并停服。已经无人时也可直接预约。没有额外倒计时。

- 执行 `/kiko autostop status` 可查询预约，`/kiko autostop off` 可取消。
- 有真人在线或正在登录时不会停服。收尾期间有人重新加入，预约保留，等下次无人时再检查。
- 预约期间，最后一名真人离线时，正在处理的普通对话会完成本轮并写入历史，未开始的个人待办会清空。离线后不会继续代玩家执行命令。长期任务和会话续接仍遵循各自的离线授权和在线要求。
- 无人时不再领取新的后台步骤，不会等未来的定时任务。已保存的任务仍在存档中。
- 预约只在本次服务器运行期间有效，重复开启只预约一次。重启后需重新执行命令。预约不写入配置，麦泽服务停用时也可用。

#### 世界事件

麦泽本体可以接收被攻击和饥饿度变化通知。所有服内玩家与麦泽共用一份订阅，修改后立即保存到 `config/kiko/service.toml`，重启后保留。默认值如下。

```toml
event_attack = true
event_hunger = "below"
event_hunger_threshold = 15
event_attack_disabled_tools = []
event_hunger_disabled_tools = []
```

- **被攻击** 只在实体造成实际伤害时触发。通知包含攻击者 UUID（`attacker_uuid`）、实体类型（`attacker_type`）、玩家名（`attacker_name`，仅玩家）、实际损失的生命与吸收值之和（`damage`）和伤害类型（`damage_type`）。远程攻击优先记录发射者，同时保留直接命中的实体信息。摔落、饥饿等无攻击者伤害和完全格挡不会触发。
- **饥饿度** 每个服务器刻末检查一次 `foodLevel`。默认从 15 或更高降到 15 以下时通知，恢复至 15 或更高后可再次触发。`any` 模式下，每次下降都会记录变化前后的数值。首次上线、重生、恢复饥饿度都不会产生下降通知。
- **自主反应** 服务开启且模型可用时，通知唤起独立的模型任务，可能产生模型调用费用。麦泽可以选择行动、开口或保持安静。它通过 `send_public_chat` 以自己的身份向全服发言，经过原有聊天过滤流程。最终任务记录不会自动广播。
- **事件工具** 默认开放服内主会话的全部可用工具，包括移动、读聊天记录、技能、分身和执行命令。继续遵守服务端功能开关、模型配置与 Kiko 自己的游戏权限。事件不自动带入玩家的对话上下文，使用本体时遵守现有排队机制。工作分身不会触发本体订阅。
- **通知队列** 同一时间只运行一个事件任务，两批至少间隔 40 个服务器刻。两类事件的禁用列表不同时会分批处理，各自遵守本批启动时的设置。等待期间最多保留 64 条明细，溢出时优先淘汰最早的受击记录并报告省略数量。
- **麦泽自主管理** 工具 `manage_event_subscriptions` 可查询或更改订阅。例如 `{"action":"hunger_below","threshold":12}`。其余操作 `status`、`attack_on`、`attack_off`、`hunger_any`、`hunger_off` 将 `threshold` 填为 0。每次只修改所选事件。

管理员可在网页 **世界事件** 页面查看受击和饥饿度记录。点 **管理订阅** 可调整触发条件和两类事件各自禁用的工具。**保存订阅** 会写回 `service.toml` 并应用到后续通知。

- **查看对话** 会跳到对应轮次，与普通用户对话共用同一查看器。可以查看原始通知、麦泽的内部回复、提交到公屏的消息，以及模型请求、工具参数、返回结果和耗时。公屏消息仍可能被服务器过滤。选 **全部事件对话** 可在 `kiko:events` 会话中搜索和翻阅历史。
- 统计按通知登记时间归集。触发次数来自已登记的事件明细和队列溢出计数，不含仍在等待或派发前被取消的事件。多次触发可以合为一轮通知，配置无效导致未发送的轮次单独标注。旧记录缺少发生时间时只显示通知时间。
- 主动响应按成功调用操作或公屏发言工具的轮次统计。混合通知单列，API 请求、Token 与预估费用只计算一次。切换模型时只统计匹配模型的请求，未计价的请求不计入费用。

各事件可以单独按工具 ID 禁用功能。比如要让麦泽被攻击时仍能说话，但不能执行命令或读取对话，饥饿时不主动发公屏，可以将上面的两行列表改为

```toml
event_attack_disabled_tools = ["execute_command", "read_chat"]
event_hunger_disabled_tools = ["send_public_chat", "execute_command"]
```

空列表 `[]` 表示不额外禁用任何工具。名单同样作用于该事件派出的分身和调查子代理。禁用某个工具仅阻止调用该工具，例如需要同时限制通过命令发言时，应一并禁用 `execute_command`。普通玩家对话不受这些名单影响。`/kiko events` 和麦泽的订阅管理工具不会覆盖名单。

#### Web 管理面板

Web 管理面板的监听参数同样位于 `service.toml`。修改地址或端口后，面板会自动切换到新地址，请稍后重新登录。修改固定密钥会使现有登录失效。关闭面板后，将文件中的 `web_enabled` 改回 `true` 即可重新开启。

```toml
web_enabled = true
web_host = "0.0.0.0"
web_port = 9910
web_admin_token = ""
```

- 管理员在游戏内执行 `/kiko web` 可查看面板访问地址并生成 **5 分钟有效的一次性登录码**。
- 如需启用固定密码登录，可在 `web_admin_token` 中填写不少于 16 位的可见 ASCII 字符串；留空则仅允许一次性登录码登录（连续输错 5 次按 IP 临时限流）。

### 3. 数据存储位置

- **对话历史、压缩摘要与调用遥测**：保存在当前世界存档目录下的 `kiko-chats.sqlite3`。
- **持久化任务与长期记忆**保存在当前世界存档目录下的 `kiko-agent.sqlite3`。切换存档时分别加载，和会话历史、仓库数据库独立。
- **共享地标、容器别名与仓库区域**：默认保存在服务端工作目录的 `kiko-memory.sqlite3`（可通过环境变量 `KIKO_MEMORY_DB` 自定义路径）。

## 持久化任务与长期记忆

用 `/kiko task create 复查东站玻璃库存 | 记录目标箱中玻璃的实际数量` 建立任务。也可以直接对麦泽说「帮我长期跟踪东站的库存，每小时复查一次」。切换、关闭或删除对话会保留任务，之后可凭同一个编号查看和修改。普通聊天仍走个人消息队列。

管理员用 `/kiko web` 登录，在「任务与记忆」里按委托人、状态、关键词或编号（例如 `#42`）查找。任务详情可以编辑目标、验收条件和步骤，设置延迟、周期和离线授权，管理协作者，查看物资预留、回执和进度。记忆详情支持新建、更正、确认候选、设置有效期、查看来源和遗忘。

| 常用操作 | 示例 |
|---|---|
| 查看自己、指定用户或所有人的任务 | `/kiko task list`、`/kiko task user Steve`、`/kiko task all` |
| 查看详情、暂停、继续或取消 | `/kiko task show 42`、`/kiko task pause 42`、`/kiko task resume 42`、`/kiko task cancel 42` |
| 处理待核实的操作或人工验收 | `/kiko task retry 42 复查后确认尚未交付`、`/kiko task complete 42 目标箱已有640个玻璃` |
| 授予协作权限 | `/kiko task share 42 <UUID或平台身份> plan` 可提交步骤由委托人核实，`control` 可暂停、恢复和取消，`none` 撤销 |
| 写入、查阅和更正个人偏好 | `/kiko memory remember 默认收货地 北仓`、`/kiko memory list`、`/kiko memory correct 17 南仓` |
| 查看其他人的资料、麦泽经验或世界知识 | `/kiko memory user Steve`、`/kiko memory self`、`/kiko memory world` |
| 追溯记录、确认候选或遗忘 | `/kiko memory show 17`、`/kiko memory confirm 17`、`/kiko memory forget 17` |

**谁可以读取和修改。** 所有人都能按需查询聊天历史、任务和记忆，包括通过私有命令记录的内容。请勿写入敏感信息。系统按 UUID、`qq:<账号>` 或 `discord:<账号>` 区分个人，自动召回本人的相关偏好、麦泽经验及当前世界知识。其他人的偏好须主动查询。本人和管理员可管理个人记录，任务还支持指定协作者。麦泽的身份为 `kiko:events`。同一记录被多个对话或面板同时修改时，旧版本会被拒绝。

**执行条件。** 手动管理和服务端条件检查无需模型。由麦泽规划和执行时，需要启用服务并配置可用的默认模型。按需模式会在选中可执行步骤后自动上线。玩家离线时保留委托，只有授权离线执行的独立工作才会继续。聊天桥身份没有对应的游戏在线状态，独立执行也需要该授权。按间隔重复从上次完成起算，最短 60 游戏秒（1200 tick）。按日历重复固定在指定时刻。后台最多同时推进两项，允许不同委托人或同一任务树中互不依赖的分支并行。本体动作依次执行，世界事件优先。

**中断处理。** 后台记录动作意图、回执及现场复查结果。设置自动验收条件后，服务器在收到完成请求时独立检查现场。未设置时，麦泽需要在最后一次操作后重新查询并看到回执才能提交完成。重启后，缺失回执的任务转入「待核实」，核实后填写依据再重试。暂停、取消和更改目标会使旧执行权失效，不会撤销已经发生的物品流转。

**记忆的使用。** 临时要求保留在任务里，明确的长期偏好可跨会话使用。麦泽从任务中提炼的经验先作为候选，确认后才自动召回。重复提取相同内容不会缩短已确认记忆的期限。要改仍生效的期限，打开最新记录选择「更正记忆」。已过期的同一条记忆可以明确指定新期限重新保存，填 0 表示长期。过期和已遗忘的记忆不参与召回。遗忘会清除这条记忆的内容和修订记录，保留主题防止自动重新写入。原始聊天仍可单独查询。

### 子任务、条件等待和自动验收

可以直接说「麦泽，帮我把东站指定箱子的玻璃补到 640 个。先核对库存和目标箱，缺多少送多少。北仓没货就查南仓，送完复查。」麦泽可把盘点和查箱拆成两个分支，等两边有结果再交付。原路线受阻时可调整剩余计划，已经完成的分支保留编号和回执。

| 要做的事 | 示例 |
|---|---|
| 等条件满足后继续原对话 | `/kiko until furnace 12 64 -4 glass 8 --timeout 600 \| 复查这炉玻璃` |
| 新建暂停的草稿 | `/kiko task draft 给东站补齐玻璃 \| 到货后查箱` |
| 为草稿 #42 设置依赖 | `/kiko task plan 42 a 盘点北仓 \| b 检查东站目标箱 \| c<a,b 按差额交付` |
| 设置验收和重试 | `/kiko task check 42 container 10 64 -5 glass >= 640`、`/kiko task retries 42 2 30 北仓不足时查南仓` |
| 启动和查看进度 | `/kiko task resume 42`、`/kiko task show 42` |

管理员可在「任务与记忆」筛选「仅顶层任务」，打开「子任务计划」「设置等待条件」「验收与重试」，查看各分支的前置关系、实测值、目标和差额。QQ、Discord 可用 `Kiko task` 与 `Kiko until`。完整语法、支持的 11 类条件、超时与失败处理见[任务执行指南](docs/kiko-task-workflows.md)。

开发与维护可参阅[任务库与状态管理](docs/kiko-agent-storage.md)。从 [AgentStore](fabric/src/main/java/top/spco/kiko/session/AgentStore.java) 查看工具入口，从 [AgentTaskState](fabric/src/main/java/top/spco/kiko/session/AgentTaskState.java) 和 [AgentTaskTransitions](fabric/src/main/java/top/spco/kiko/session/AgentTaskTransitions.java) 查看暂停恢复、执行权和持久化规则。

在仓库根目录运行 `./fabric/gradlew -p fabric agentJavadoc`，Windows PowerShell 可用 `.\fabric\gradlew.bat -p fabric agentJavadoc`。打开 `fabric/build/docs/agent/index.html` 可查阅这部分代码的内部方法、参数、返回值、异常和事务约束。

### 主动提问与回答

遇到需要委托人决定的问题，麦泽可调用 `ask_user`。一次能提 1 至 5 题，支持单选、多选、自由回答和确认。推荐选项只作建议。所有问题答完后，系统恢复原对话或原任务。等待期间不占用麦泽，不轮询模型，重启后未答的问题仍会保留。

**游戏内**点击选项会把命令填入聊天栏，按回车才发送。单选和多选可在编号后加空格补充说明。点击「自定义回答」会填好命令和问题编号，选择题还会带上「其他 」，补全内容再发送。Web 面板的自定义回答按原文保存，数字开头也不用加「其他」。确认题只接受明确的确认或拒绝。问题编号与任务编号各自独立。

| 需要做什么 | 游戏内用法 |
|---|---|
| 查看自己的待答问题、全服待答问题或指定问题 | `/kiko questions`、`/kiko questions all`、`/kiko questions 12` |
| 单选、多选或直接回答 | `/kiko answer 12 2`、`/kiko answer 12 1,3`、`/kiko answer 12 送到东站` |
| 选择后补充说明 | `/kiko answer 12 2 放门口的箱子`。若选择题的自定义回答以数字开头，可用 `/kiko answer 12 其他 1 组送到东站` |
| 沿用到原对话或写入个人长期记忆 | `/kiko answer 12 --chat 北仓`、`/kiko answer 12 --remember 北仓` |
| 放弃任务和未答问题 | `/kiko task cancel 42`，这里用任务编号 |

**QQ 和 Discord** 的聊天桥会显示可复制的文字命令。用 `Kiko questions` 查待答问题，发送 `Kiko answer 12 2` 单选、`Kiko answer 12 1,3` 多选，或发送 `Kiko answer 12 其他 1 组送到东站` 自定义回答。`/kiko questions` 和 `/kiko answer` 同样可用。引用旧消息时也请在自己写的正文里带上命令和问题编号。系统只解析本条回答，引用内容不会触发命令。QQ 和 Discord 的账号各自独立。

只有一个问题时，可直接发 `/kiko 选2` 或 `/kiko 回答 北仓`。有多题时请用问题编号。单独发送选项编号或与选项同名的普通消息不会自动作答。每题只接受一次提交。普通回答只用于本次，确认题和管理员代答不能写成长期偏好。所有人可查询，委托人或管理员可回答。管理员代答会标明身份。麦泽自己发起的长期任务可由管理员回答。

### 会话计时与定时启动

例如「麦泽，5 分钟后继续这个对话，检查熔炉里的玻璃」会使用 `wait_for`。到点后麦泽读取原对话，把答复写回原对话，即使中途切到其他对话也不会切换回来。如果原对话已删除，记录转为待核实。回复和定时记录均按用户身份关联，游戏玩家离线时等本人上线。聊天桥重启后需该账号再次联系麦泽，才能恢复回复通道。

| 需要做什么 | 游戏内用法 |
|---|---|
| 等待 5 分钟继续当前对话 | `/kiko wait 5分钟 复查熔炉`，也支持 `5m`、`300` 或指定日期时间 |
| 定时启动一次独立任务 | `/kiko task schedule once 2027-01-02T20:00 盘点东站库存` |
| 每天固定时间启动 | `/kiko task schedule daily 20:00 复查仓库`，周一至周五用 `weekdays` |
| 每周同一星期、同一时间启动 | `/kiko task schedule weekly 2027-01-04T20:00 检查东站` |
| 查询、调整或提前唤醒 | `/kiko timers`、`/kiko task reschedule 42 5m`、`/kiko task wake 42` |

**按时长等待**使用主世界累计游戏刻，1 tick = 0.05 游戏秒。输入 `/kiko wait 60` 会等待 1200 tick。服务器维持 10 TPS 时大约需要 120 秒现实时间。延迟启动、间隔重复、步骤等待、条件超时和自动重试同样按游戏刻计时。

- 停服、空服暂停和 `/tick freeze` 期间倒计时停止。恢复后接着计时，跳过夜晚或更改日夜时间不会让倒计时跳过。按需上线且空服暂停时，须等世界恢复推进才能到期。
- 仅暂停某项任务或停用麦泽服务时，只要世界继续运行，目标游戏刻就保持不变。任务恢复且已到期时可进入调度队列。
- 升级旧存档时，已保存日历锚点的任务保留日期。旧版未标明时间类型的一次性等待按首次加载时的剩余时长转为游戏刻，向上取整。升级前建议备份存档。

**指定日期和时刻**使用服务器当地的现实时间。例如 `daily 20:00` 每天在当地 20 点到期。停服错过多个日历周期只补跑一次，后续仍按原日历执行。改期只影响下一次。任务到期后，服务停用、缺少模型或执行者忙碌时可能延后执行。待答问题没有默认答案，也不能通过提前唤醒跳过。

Web 管理面板的「任务与记忆」有「待回答」和「定时与等待」两个入口。前者可代答、查看历史回答及取消关联任务。后者可新建定时任务、查看剩余游戏刻或日历倒计时、改期、立即唤醒、暂停或取消。点击筛选器的「全部状态」可查历史。

## 麦泽自主战斗

杀戮光环由麦泽本体按任务和现场情况控制。服务启动时为「尚未设置」，不会自动应用任何预设。运行状态只保存在内存中，服务停用或重启后清空。旧版 `service.toml` 的 `aura_*` 字段在加载时移除。

可以对麦泽说「接下来两分钟只打僵尸和骷髅，避开命名和穿盔甲的，自动换武器，打完切回来」，也可以说「持续防守，只打怪物，别招惹没激怒的中立生物」或「停止自动攻击」。麦泽也能在收到被攻击等世界事件时核实现场，自主决定是否采取行动。光环运行和到期无需等待下一次模型调用。

- 服内主会话和世界事件可用 `get_aura_status` 查询、`set_aura_preset` 选择预设、`set_aura` 自定义、`stop_aura` 关闭。世界事件遵守各自的工具禁用列表。工作分身、调查子代理和服外聊天桥没有这些工具。
- **主动防御**（`defense`）攻击附近的怪物，排除已命名的生物、乘客和未激怒的中立生物。穿盔甲或幼年本身不会阻止防御。
- **主动反击**（`retaliate`）只攻击实际造成过生命值或吸收生命值损失的生物。按 UUID 区分同类个体，投射物按伤害来源归属到发射者。完全格挡的攻击不会记录。攻击者死亡或怪物永久消失时移除。离开范围、区块卸载、关闭光环或切换预设仍保留记录，服务停用或重启清空。记录独立于被攻击事件通知。玩家也可能被反击，仍遵守 PvP 和队伍规则。
- 两个预设都会从背包或快捷栏选剑，没有可用的剑就保留主手，脱战或关闭后切回原物品。麦泽可以限时或持续使用预设。
- 自定义模式每次都要明确给出整套规则。可用 `categories` 选择分类（如 `monster`），用 `types` 指定生物 ID。两者取并集，至少选择一项。只打指定类型时分类传空数组。自定义规则要攻击玩家必须显式选择 `minecraft:player`，仍受 PvP 和队伍规则限制。
- `exclude` 可组合 `named` 已命名、`armored` 穿盔甲、`neutral` 未激怒的中立生物、`passenger` 乘客、`baby` 幼年。排除条件优先。工作分身、盟友、创造或旁观玩家、无敌和装饰实体不会被攻击。
- 攻击距离从眼睛到目标碰撞箱最多 **4.5 格**。每次出手前检查遮挡、转头并挥动主手，等待原版主手攻击冷却充满。每次只打一个目标，剑不会横扫周围生物。
- `auto_weapon` 控制是否自动从快捷栏和背包选近战武器，`switch_back` 控制脱战、关闭或其他任务需要背包时是否切回。没有合适武器时使用当前主手，穿刺类武器不执行单体普攻。进食、饮用、操作方块、村民交互和鞘翅飞行期间暂停。
- `duration_seconds` 为正整数时从本次设置起按游戏秒数计时（每秒 20 tick），到期自动关闭并清除规则。显式传 0 表示持续开启，任务正常结束后仍然生效，直到后续调整、关闭或服务停止。

### 多对话修改规则

同一时刻只有一套光环规则。查询不加锁，修改前当前任务要先查询。先成功写入的任务持有独立写锁，不占用移动或背包租约。其他对话可以查看，写入会收到 `busy`。已经读过旧状态的任务在版本变化后写入会收到 `stale`，必须重新查询并判断，旧请求不会排队重放。

持续模式在写入任务正常结束时解锁。限时模式在任务结束后仍由原对话控制，原对话可以提前关闭或重新设置时长。计时到期自动解锁。持锁任务被取消或失败时停止本次光环并释放锁。管理员可用 `/kiko killaura` 切换预设或关闭，立即解除写锁并使旧查询失效。命令选定的预设持续生效，麦泽重新查询后仍可按需调整。

## 游戏内命令

公屏消息包含 `麦泽` 或 `Kiko`（不区分大小写）即可触发对话并在公屏收到回复。使用 `/kiko` 系列命令（含 `/kiko <内容>` 与 `/kiko enqueue <内容>`）交互时，所有结果与状态均通过带彩色排版与点击交互的**私有系统消息**仅向命令执行者展示（后台任务实时进度同步显示在快捷栏上方 ActionBar）。服务启停、Web 登录码生成、`/kiko killaura`、`/kiko goto` 手动指派移动与 `/kiko warehouse show` 粒子展示仅限管理员。`/kiko autostop` 要求与原版 `/stop` 相同的权限。其余命令（含 `/kiko warehouse` 列表、`/kiko spawnpoint` 与 `/kiko skill`）对所有玩家开放。

| 命令 | 说明 |
| :--- | :--- |
| `/kiko start` / `/kiko stop` | 启用或停用麦泽服务（仅管理员）。停用后麦泽下线并中断正在执行的任务。 |
| `/kiko autostop` / `/kiko autostop on` | 预约一次空服停机，等待真人离线、当前工作结束后保存并停止整台服务器。重启后不再生效。 |
| `/kiko autostop status` / `/kiko autostop off` | 查看或取消本次预约。所有 `autostop` 命令均需原版 `/stop` 权限。 |
| `/kiko web` | 查看 Web 管理面板地址并生成一次性登录码（仅管理员）。 |
| `/kiko killaura` | 查看杀戮光环的运行状态、规则和剩余时间。此命令及其子命令仅限管理员。 |
| `/kiko killaura defense` | 持续开启主动防御。 |
| `/kiko killaura retaliate` | 持续开启主动反击。 |
| `/kiko killaura off` | 强制关闭并解锁。 |
| `/kiko goto <x y z> [range] [particles]` | 自动选择移动方式。水平距离达到 32 格且已穿可用鞘翅时优先飞行，起飞条件不满足时改为步行。到达半径为 0–16 格，默认 0。忙时排队，仅管理员可用。 |
| `/kiko goto fly <x y z> [range] [max_rockets] [particles]` | 指定鞘翅飞行。起飞条件不足时报告原因。`/kiko goto fly 120 65 -30 0 2 true` 最多助推 2 次并显示路径，落地后步行到指定方块。`max_rockets` 为 0 时仅滑翔。 |
| `/kiko goto walk <x y z> [range] [particles]` | 指定步行，不使用烟花。`/kiko goto walk 20 65 30 true` 使用默认到达半径并显示路径。 |
| `/kiko goto [fly或walk] route <节点列表> [particles]` | 依次前往各节点，省略移动方式时逐段自动判断。`path` 与 `route` 等效。`/kiko goto route 100 65 0 @3, 200 65 0 @2 true` 为整趟行程开启粒子。支持 `~` 相对坐标。 |
| `/kiko goto stop` | 停止移动、后续点火和剩余路线，或取消排队中的指令。空中取消不会强制收翼。 |
| `/kiko spawnpoint [x y z]` | 设置麦泽上线与死亡重生时的坐标及朝向（所有玩家可用）。 |
| `/kiko events` | 查看麦泽当前的两项订阅。 |
| `/kiko events attack on` / `off` | 开启或关闭被攻击通知。 |
| `/kiko events hunger any` / `off` | 每次饥饿度下降都通知，或关闭饥饿度通知。 |
| `/kiko events hunger below <1–20>` | 饥饿度降到指定值以下时通知。例如 `/kiko events hunger below 15`。 |
| `/kiko <内容>` | 向麦泽发送消息或交办任务。 |
| `/kiko steer <补充内容>` | 在任务执行中途补充条件或修正方向，下一轮直接并入当前任务。 |
| `/kiko task`、`/kiko memory` | 查询、管理跨对话的任务和长期记忆，详见[持久化任务与长期记忆](#持久化任务与长期记忆)。 |
| `/kiko enqueue <内容>` | 将新消息加入个人待办队列（上限 16 条）。 |
| `/kiko progress` / `/kiko queue [序号]` | 查看个人当前任务的执行状态或待办队列内容。 |
| `/kiko cancel` | 取消个人正在执行的任务并清空待办队列。 |
| `/kiko model` | 查看默认模型、当前正在使用的模型及已配置的模型梯队。 |
| `/kiko new`（或 `clear`） | 开启新对话（原对话保留在历史记录中）。 |
| `/kiko resume [编号]` | 不带编号时列出最近对话；指定编号则恢复对应历史对话。 |
| `/kiko history [关键词]` | 按关键词检索个人历史对话。 |
| `/kiko transcript [页码]` | 分页查看当前对话的完整消息记录。 |
| `/kiko delete <编号>` | 删除个人指定的历史对话。 |
| `/kiko compact` / `/kiko context` | 手动将已完成轮次归纳进摘要 / 查看基础上下文的 Token 数。统计命令和侧栏均计入可用的任务、记忆、提问和分身工具定义，不含下一条消息、实时任务及记忆召回内容。 |
| `/kiko scoreboard [gold\|blue\|pink\|green\|on\|off]` | 切换个人右侧麦泽状态侧栏的显示状态，或选择配色（金色 / 蓝色 / 粉色 / 绿色，随玩家数据持久化）。 |
| `/kiko skill list\|reload\|enable\|disable\|delete` | 查看、热重载、启用、停用或删除 `config/kiko/skills/` 下的技能。 |
| `/kiko skill scope <技能名> [玩家名\|UUID\|@s\|all]` | 查看或设置技能仅在指定用户的对话中生效（填 `@s` 设为仅自己，填 `all` 恢复对所有用户生效）。 |
| `/kiko warehouse`（或 `warehouses` / `warehouse list`） | 列出全部已登记仓库（维度、范围、有效格数、是否配置工作台及坐标，所有玩家可用；管理员额外显示快捷播放粒子按钮）。 |
| `/kiko warehouse show [仓库名\|*] [秒数]` | 在世界中持续播放仓库三维边界线框（含扣减区标识）与工作台高亮粒子（仅管理员，默认 15 秒，可用 `/kiko warehouse hide` 提前停止）。 |

## 跨平台聊天桥联动（SpCoChatBridge）

当服务端同时安装 `SpCoChatBridge` 时，两个模组会自动联动（无硬性前置依赖，单独安装任一模组均可正常运行）：

- **触发方式**：在已配置的 QQ 群或 Discord 频道/子区发送 `/kiko <内容>`（支持 `warehouse`、`progress`、`queue`、`steer`、`enqueue`、`cancel`、`new`、`history`、`resume`、`transcript`、`delete`、`compact`、`context`、`model`、`skill list` 等子命令），或直接发送提及 `麦泽` / `Kiko` 的普通消息（支持引用回复上下文）。
- **回答麦泽的问题**可用 `Kiko questions` 和 `Kiko answer 12 2`，详见[主动提问与回答](#主动提问与回答)。
- **三方消息同步**：搭配 SpCoChatBridge `0.1.20+26.3` 或更新版本，QQ 群／Discord 触发的请求与麦泽回应沿聊天桥路由同步到游戏公屏及另一平台。原平台保留原生引用回复，其他平台以「麦泽」身份展示回复并关联原请求；不会重复执行同步消息。游戏公屏对话也照常同步，游戏内 `/kiko` 私有命令保持私有。会话仍按平台账号独立。
- **独立会话与安全边界**：按平台账号（`qq:<账号>` / `discord:<账号>`）独立维护对话历史、待办队列与中途补话；开放全部世界/仓库/投影/配方/Wiki 查询以及麦泽实体跑腿存取、合成备料与 `Kiko_xxx` 工作分身调度，同时禁用服务端命令（`execute_command`）、地面丢弃物品（`drop_items`）、Carpet 假人控制及仓库增删改；`Kiko_xxx` 工作分身的进退服、死亡与进度通知在聊天桥中自动静默。
- **QQ 技能管理**支持直接让麦泽查看、创建、修改或删除服内自定义 Skill，也可使用游戏内的 `/kiko skill` 子命令启停、重载、删除或设置适用用户。例如，`/kiko skill scope hopper_stock @s` 会把该技能限定给发送命令的 QQ 账号。Discord 可用 `/kiko skill list` 查看技能列表。

## 鞘翅飞行

管理员可直接用 `/kiko goto` 指派移动，无需 AI 密钥。请预先为麦泽穿好鞘翅，在副手或快捷栏准备普通烟花。未指定点火次数时，工具按需使用可用的火箭。飞行着陆后按命令的到达半径判断是否需要步行，远处备降时报告原因并停止路线。

在命令末尾加 `true` 可显示本次行程的路径和飞行寻路过程，省略或填 `false` 时关闭。例如，`/kiko goto fly 120 65 -30 true` 显示鞘翅寻路，`/kiko goto 120 65 -30 true` 让麦泽自己选择移动方式。与麦泽同维度且距离不超过 128 格的玩家都能看到。

| 粒子颜色 | 含义 |
|---|---|
| 青绿色 | 步行路径，包括走到起飞点或着陆后补走的路段 |
| 蓝色 | 飞行搜索正在检查的候选位置，按搜索顺序抽样显示 |
| 红色 | 探测受阻的方向，包括障碍物、净空不足或区块未加载 |
| 金黄色 | 已选定的飞行航线，绕行、起飞和降落时随规划更新 |
| 紫色 | 正在沿已飞过的路线折返，到达前一个航点后重新搜索 |

即使暂时没有可飞航线，也能看到搜索过程。每批最多显示 128 个点，近处更密，远处保留转弯点。行程结束、被替换或执行 `/kiko goto stop` 后停止发送，已出现的粒子会自然消散。

在游戏中可以说「麦泽，穿好鞘翅，飞到主世界 120 65 -30，最多用两枚烟花」。内置技能 `elytra_flight` 指导麦泽检查背包、使用 `manage_special_slot` 换装、选择落点、调用 `kiko_fly_to` 并在落地后核对装备。只询问飞法时，麦泽可以直接讲解。

- `kiko_fly_to` 接收 `{"dimension":"minecraft:overworld","x":120,"y":65,"z":-30,"max_rockets":2}`。直接填写最终目的地，Y 为脚部高度，维度传空串表示当前维度。目的地须在同维度的世界边界内。没有固定的航程和总时长上限。
- 起跳空间不足或起飞方向被挡时，麦泽会在附近 32 格内分批寻找能走到或游到的起飞点。抵达后重新检查净空和航线，受阻时再试其他位置。首次起飞前找不到合适位置时，地面上的 `/kiko goto` 自动模式会尝试步行，指定 `fly` 时会报告原因。`/kiko goto stop` 也能取消前往起飞点的移动。
- 低处被围住时，麦泽会探测上方的侧向出口。确认出口能接上航线且有可用烟花后，原地起跳、展开鞘翅、朝正上方点火，接近出口时提前转向。落回原处后会避开失败地点，找不到其他出口时停止。`vertical_launches` 和 `failed_takeoffs` 分别记录垂直起飞次数和起飞后落回原处的次数。
- 从水中出发或途中落水时，麦泽会按住跳跃上浮，离开液面且悬空后展开鞘翅，再用烟花助推。水面上方有遮挡时会尝试游到出口。已经落入熔岩时会尝试从上方脱离，仍会受到原版伤害。每次液面起飞都计入原有点火预算，结果中的 `surface_launches` 和 `launch_moves` 分别记录液面起飞次数和到达备选起飞点的次数。
- 开阔处最多向前探测 128 格，选择直飞、左右绕行或爬升。只检查已加载的区块，接近未加载区域时减速等待。绕开障碍或偏离后重新朝向目标，意外提前着陆会在条件允许时重新起飞。
- 遇到山体时，麦泽会沿航向检查山坡、山脊和后方的下降空间，比较翻山与侧绕的路线。动力和净空允许时，会提前抬头爬升，越过山脊后下降。下界的大空洞也会尝试这种路线。山体太陡、上方被封或落点紧贴后坡时仍可能改为侧绕。金色粒子会显示计划的高度变化，`ridge_climbs` 记录开始翻越山脊的次数。
- 下界和低顶长通道采用三维寻路，远途通常向前规划约 112 格。麦泽会沿洞穴上下绕行，在拐角根据惯性和烟花推力调整视角。撞顶时先暂停后续点火，重新展开或保持滑翔，寻找下方或侧面的通路。
- 前方断路时先减速重算。仍找不到路时，麦泽会复查回程净空，尝试飞回上一个可达航点，重新搜索其他出口。它会短暂记住失败的通道，确认能直达后可提前重新使用。折返不重置烟花预算。地形封闭、燃料不足或速度过快时仍可能提前落地或碰撞。
- `cave_plans` 记录洞内路径计算次数，`backtracks` 记录开始折返的次数，`ceiling_hits` 记录飞行时顶到上方方块的刻数，`blocked_recoveries` 记录航线受阻后重新找到通路的次数。`/kiko goto` 在目标附近落地后会继续尝试步行到达指定范围。
- 胸部须穿有足够耐久的鞘翅。平地起飞使用副手或快捷栏中无爆炸效果的普通烟花火箭，支持飞行时间 1–3。`max_rockets` 为整趟行程的点火次数上限，包含重新起飞，传 0 表示无动力滑翔。烟花和耐久仍受原版规则约束。
- 麦泽会复查落点，寻找脚下至少 3×3 的平地，在窄平台上方提前减速并拉平。航线长期受阻、落点危险或补给不足时会尝试就近备降。突发障碍、外力或缺少安全落点仍可能造成伤害。取消会停止操控和后续点火，不会在空中强制收翼。
- 水平偏差不超过 6 格且高度偏差不超过 1 格时返回 `arrived`，提前或偏离着陆返回 `landed`，中断返回 `interrupted`。查看 `player.position` 获取实际位置，`landing_target` 表示最后选择的落点。结果还包括点火次数、火箭消耗、避障和恢复航线次数、重新起飞次数、全程伤害 `damage_taken` 与着陆伤害 `landing_damage`。

## 自定义 Skill

自定义作业流程存放在 `config/kiko/skills/<技能名>/SKILL.md`。文件头部通过 YAML Frontmatter 声明名称（须与目录名一致）和用途简述，正文编写具体步骤：

```markdown
---
name: example_skill
description: 简述该技能的适用场景与用途
# 可选：限定仅在指定用户的对话中生效（留空或省略表示全服所有用户可用；支持玩家名、UUID、console、qq:账号、discord:账号）
users: SpCo, hai_mian_du
---
具体执行步骤……
```

常规请求仅向模型提供对当前对话用户生效的技能名称与简述，命中后再按需加载正文。目录内存在 `.disabled` 空文件（或执行 `/kiko skill disable`）时视为停用；与内置技能同名时优先采用服内目录版本。也可在对话中让麦泽通过 `create_skill` / `update_skill` / `set_skill_scope` / `delete_skill` 工具、`/kiko skill scope` 命令或在 Web 管理面板中新建、修改、限定作用用户与删除技能。

## 代码包结构

源码根包为 `top.spco.kiko`：

- `top.spco.kiko`：Fabric 服务端入口、玩家实体 `KikoPlayer`、服务生命周期与计分板侧栏
- `top.spco.kiko.session`：玩家任务调度、麦泽实体并发排队租约、SQLite 对话历史、保留任务的滑动上下文窗口、中途引导与待办队列
- `top.spco.kiko.ai`：OpenAI / Anthropic / Gemini 协议收发、Agent 主循环、工作分身与并行只读子代理、上下文摘要压缩、忙时意图分流、模型单价与官方额度查询
- `top.spco.kiko.config`：TOML 多供应商配置组加载与兼容迁移、调用遥测统计、磁盘占用检查
- `top.spco.kiko.world`：世界与玩家信息、方块与方块实体读取、周围实体与村民交易、3D A\* 寻路、容器/潜影盒流转与弹道投掷、仓库管理、配方算料与合成、免区块加载种子世界生成定位、Syncmatica 与 Carpet 集成
- `top.spco.kiko.tool`：工具注册与严格 JSON Schema 校验、Skill 目录加载、多语言 Minecraft Wiki API 查询
- `top.spco.kiko.web`：Web 管理面板 HTTP 服务与鉴权
- `top.spco.kiko.mixin`：服务端聊天事件拦截、假人防刷屏豁免与重生实体保持

---

## 素材与开源许可

### 1. 麦泽（Kiko）角色与皮肤素材

麦泽（Kiko）是中文及文言 Minecraft Wiki 的吉祥物，由 **Txt** 发起设计。本模组内置的签名皮肤纹理取自中文 Minecraft Wiki，遵循 **CC BY-NC-SA 3.0** 协议：

- 署名信息：麦泽（Kiko）皮肤 `Kiko (texture) WE9.png`，设计 Txt，早期版本修改 Lakejason0，来源中文 Minecraft Wiki（CC BY-NC-SA 3.0）。
- **独立衍生声明**：本项目为社区独立开发的第三方衍生模组，与中文及文言 Minecraft Wiki 官方无隶属或背书关系。使用或发布改编素材时请标明改动并保留相同授权；商业用途需另行取得授权。
- 参考链接：[角色设定](https://zh.minecraft.wiki/w/Minecraft_Wiki:%E9%BA%A6%E6%B3%BD) · [皮肤原文件页](https://zh.minecraft.wiki/w/File:Kiko_(texture)_WE9.png) · [CC BY-NC-SA 3.0 许可条款](https://creativecommons.org/licenses/by-nc-sa/3.0/deed.zh-hans)

### 2. 模型单价快照与内嵌依赖

- **Models.dev 价格表快照**：内置于 `fabric/src/main/resources/pricing/model-prices.json`，来源 [Models.dev](https://models.dev/)，采用 **MIT License**，许可证全文见 [`fabric/src/main/resources/pricing/models-dev-LICENSE.txt`](fabric/src/main/resources/pricing/models-dev-LICENSE.txt)。
- **Forge Config API Port**：随模组内嵌分发的 JAR 包含其自身及依赖的许可文件，详见 [Forge Config API Port 仓库](https://github.com/Fuzss/forge-config-api-port/tree/v26.3.1-mc26.3.x)。

### 3. DevoxxGenie 改编代码与许可证

本项目的部分会话队列、滑动窗口与代理辅助机制改编自 [DevoxxGenie](https://github.com/devoxx/DevoxxGenieIDEAPlugin/tree/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c)（提交 `2f62709d5cffd3eaaab7753d5ae5e389f4c3914c`），对应适配关系如下：

| 本项目模块 | 上游来源 | 服务端适配改动 |
| :--- | :--- | :--- |
| 待办队列与补话队列（`top.spco.kiko.session`） | [`PendingPromptQueue`、`SteeringMessageQueue`](https://github.com/devoxx/DevoxxGenieIDEAPlugin/tree/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c/src/main/java/com/devoxx/genie/service/prompt/steering) | 迁入 `top.spco.kiko.session`，补充队列快照只读查看与待处理条数统计方法。 |
| 运行中补话注入（`top.spco.kiko.session`） | [`SteeringMessageInjector`](https://github.com/devoxx/DevoxxGenieIDEAPlugin/blob/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c/src/main/java/com/devoxx/genie/service/prompt/steering/SteeringMessageInjector.java) | 适配消息窗口结构，在每轮请求与工具回执后合并注入玩家的补充引导。 |
| 任务保留上下文窗口（`top.spco.kiko.session`） | [`TaskPreservingMessageWindowChatMemory`](https://github.com/devoxx/DevoxxGenieIDEAPlugin/blob/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c/src/main/java/com/devoxx/genie/service/prompt/memory/TaskPreservingMessageWindowChatMemory.java) | 保留初始任务与写操作记录，按输入 Token 门槛将早期只读轮次归纳为中文摘要，并在跨模型交接时剥离模型绑定的推理签名块。 |
| 工具轮数上限控制（`KikoAgent`） | [`AgentLoopTracker`](https://github.com/devoxx/DevoxxGenieIDEAPlugin/blob/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c/src/main/java/com/devoxx/genie/service/agent/AgentLoopTracker.java) | 移植调用计数与达到 `max_tool_calls` 上限后的收尾总结机制。 |
| 并行只读子代理（`KikoResearch`） | [`ParallelExploreToolExecutor`](https://github.com/devoxx/DevoxxGenieIDEAPlugin/blob/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c/src/main/java/com/devoxx/genie/service/agent/tool/ParallelExploreToolExecutor.java) | 移植双任务并发提交、按序汇总、单项容错与随父任务联动取消机制。 |
| Skill 目录合并（`SkillCatalog`） | [`SkillRegistry`](https://github.com/devoxx/DevoxxGenieIDEAPlugin/blob/2f62709d5cffd3eaaab7753d5ae5e389f4c3914c/src/main/java/com/devoxx/genie/service/skill/SkillRegistry.java) | 移植内置与服内目录同名覆盖、`.disabled` 停用过滤及任务级快照机制。 |

上述上游代码及其改编部分遵循 **MIT License**（模组 JAR 内附 [`fabric/src/main/resources/META-INF/licenses/DevoxxGenie-LICENSE.txt`](fabric/src/main/resources/META-INF/licenses/DevoxxGenie-LICENSE.txt)）：

```text
MIT License

Copyright (c) 2024 Stephan Janssen

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
