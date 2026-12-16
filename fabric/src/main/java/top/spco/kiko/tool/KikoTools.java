package top.spco.kiko.tool;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.world.AuraRules;
import top.spco.kiko.world.KikoWarehouses;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;

/**
 * 麦泽工具注册中心、严格 JSON Schema 参数校验器与按需延迟加载工具包（{@code enable_toolset}）路由器。
 *
 * <p>根据代理身份（{@link Role}：主代理、外部平台主代理、只读研究子代理、并行工作分身）装配差异化的工具视图，
 * 并将世界查询、现场交互与仓库管理定义分别委托给 {@link KikoWorldToolDefs}、{@link KikoLogisticsToolDefs} 与 {@link KikoWarehouseToolDefs}。
 */
public final class KikoTools implements AutoCloseable {
    public static final String ENABLE_TOOLSET = "enable_toolset";

    public enum Role { PRIMARY, EXTERNAL_PRIMARY, RESEARCH, WORKER }

    public enum Toolset {
        LOGISTICS_ACTION("logistics_action", "现场移动、方块交互、存取、合成切石与工作分身", List.of(
            new Hint("kiko_walk_to", "寻路移动"),
            new Hint("kiko_fly_to", "穿鞘翅滑翔或用烟花火箭助推飞往落点"),
            new Hint("interact_blocks", "与世界方块交互"),
            new Hint("manage_special_slot", "穿脱装备、存取副手与交换主副手"),
            new Hint("consume_item", "吃食物、喝药水或牛奶等饮品"),
            new Hint("find_crafting_tables", "查可用工作台"),
            new Hint("find_stonecutters", "查可用切石机"),
            new Hint("craft_items", "合成或切石制作物品"),
            new Hint("trade_with_villager", "与村民或流浪商人交易"),
            new Hint("cycle_villager_trades", "透视并刷新未交易村民的交易项"),
            new Hint("take_from_container", "容器取物"),
            new Hint("batch_take_from_container", "批量取物"),
            new Hint("put_into_container", "容器存物"),
            new Hint("shulker_box_transfer", "潜影盒存取"),
            new Hint("container_shulker_transfer", "容器潜影盒互转"),
            new Hint("drop_items", "抛投丢物品"),
            new Hint("handover_to_kiko", "向主麦泽交接物品"),
            new Hint("dispatch_workers", "派工作分身并行执行")
        )),
        WORLD_SCAN("world_scan", "区域扫描、潜影盒明细、周围实体、投影详情与核料", List.of(
            new Hint("find_schematics", "查投影和共享者"),
            new Hint("get_schematic_info", "查投影尺寸、范围、变换、数量及子区域"),
            new Hint("read_schematic_blocks", "读投影方块布局与分层图"),
            new Hint("read_schematic_block_data", "读投影方块状态、告示牌与容器内容"),
            new Hint("read_schematic_entities", "按层读投影实体、位置与朝向"),
            new Hint("compare_schematic", "按 X、Y 或 Z 层比对投影与现场的方块、容器及实体"),
            new Hint("get_missing_materials", "算投影缺料"),
            new Hint("read_containers", "区域容器批量盘点"),
            new Hint("read_shulker_boxes", "读潜影盒内容"),
            new Hint("read_blocks", "读区域方块分布"),
            new Hint("read_block_data", "读告示牌/讲台/红石等方块数据"),
            new Hint("list_nearby_entities", "扫周围实体"),
            new Hint("get_entities_info", "查实体与村民交易详情"),
            new Hint("search_villagers", "区域搜索村民与筛选交易项"),
            new Hint("list_fake_players", "在线假人列表")
        )),
        SEED_SEARCH("seed_search", "种子世界生成搜索（结构/多联挂机点、群系、史莱姆区块、紫水晶洞与装饰地物）", List.of(
            new Hint("locate_structures", "按种子定位全维度结构与多联结构挂机点"),
            new Hint("locate_biomes", "按种子搜索生物群系坐标"),
            new Hint("find_slime_chunks", "查史莱姆区块、网格图与多联挂机点"),
            new Hint("locate_features", "按种子定位紫水晶洞/多联晶洞、水井、化石等地物")
        )),
        WAREHOUSE_ADMIN("warehouse_admin", "仓库建仓、三维选区与地标管理", List.of(
            new Hint("warehouse_create", "新建仓库"),
            new Hint("warehouse_update_meta", "改仓库名/别名/删除"),
            new Hint("warehouse_edit_regions", "改仓库三维选区"),
            new Hint("warehouse_set_crafting_tables", "配仓库工作台"),
            new Hint("warehouse_set_stonecutters", "配仓库切石机"),
            new Hint("check_warehouse_duplicates", "查仓库重名与选区重叠"),
            new Hint("remember_location", "登记地标/箱子别名"),
            new Hint("forget_location", "删除地标/箱子别名")
        )),
        CARPET_BOT("carpet_bot", "Carpet 假人召唤与控制", List.of(
            new Hint("fake_player_spawn", "召唤假人上线"),
            new Hint("fake_player_despawn", "让假人下线"),
            new Hint("fake_player_move", "假人方向移动"),
            new Hint("fake_player_walk_to", "假人步行至坐标"),
            new Hint("fake_player_action", "假人持续动作"),
            new Hint("fake_player_transfer", "与假人双向交接物品")
        )),
        ASSISTANT_EXT("assistant_ext", "会话读取、并行子代理、技能管理与用量单价查询", List.of(
            new Hint("read_chat", "按玩家名和会话 ID 读取历史问答"),
            new Hint("parallel_research", "并行子代理核查"),
            new Hint("inspect_skill", "查看已装技能详情"),
            new Hint("create_skill", "创建保存新技能"),
            new Hint("update_skill", "修改更新已有技能"),
            new Hint("set_skill_scope", "设置技能作用用户范围"),
            new Hint("delete_skill", "删除自定义技能"),
            new Hint("read_api_usage", "查API用量与账单"),
            new Hint("get_model_pricing", "查模型单价目录")
        ));

        public record Hint(String tool, String summary) {}

        public final String id;
        public final String title;
        public final List<Hint> hints;

        Toolset(String id, String title, List<Hint> hints) {
            this.id = id;
            this.title = title;
            this.hints = hints;
        }

        public static Toolset byId(String id) {
            for (Toolset ts : values()) {
                if (ts.id.equals(id)) return ts;
            }
            return null;
        }
    }

    public record Location(String name, String kind, String dimension, int x, int y, int z) {}

    @FunctionalInterface
    public interface LiveTool {
        Object run(String name, JsonObject input) throws Exception;
    }

    @FunctionalInterface
    interface ToolAction {
        Object run(JsonObject input) throws Exception;
    }

    private record Registered(String activity, JsonObject definition, Map<String, JsonObject> fields, ToolAction action) {}

    private static final Map<String, Toolset> DEFERRED_TOOLS = buildDeferredMap();

    private final Connection database;
    private final Map<String, Registered> tools = new LinkedHashMap<>();
    private boolean agentAttached;
    private final Set<String> disabledTools = new HashSet<>();
    private final Set<Toolset> unlockedToolsets = EnumSet.noneOf(Toolset.class);

    public KikoTools(Path memoryPath, KikoAiConfig config, LiveTool live) throws SQLException, IOException {
        this(memoryPath, config, live, true);
    }

    public KikoTools(Path memoryPath, KikoAiConfig config, LiveTool live, boolean primaryAgent) throws SQLException, IOException {
        this(memoryPath, config, live, primaryAgent, SkillCatalog.load(Path.of("config/kiko/skills")));
    }

    public KikoTools(Path memoryPath, KikoAiConfig config, LiveTool live, boolean primaryAgent, SkillCatalog skills)
        throws SQLException {
        this(memoryPath, config, live, primaryAgent ? Role.PRIMARY : Role.RESEARCH, skills, "Kiko", false);
    }

    private KikoTools(Path memoryPath, KikoAiConfig config, LiveTool live, Role role,
                      SkillCatalog skills, String selfPlayerName, boolean externalRestricted) throws SQLException {
        database = openMemoryDatabase(memoryPath);

        JsonObject name = schema(Map.of("type", "string", "description", "登记的别名，可用汉字、字母、数字、下划线和连字符。"));
        JsonObject integer = schema(Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        var regionItemProps = new LinkedHashMap<String, Object>();
        regionItemProps.put("op", Map.of("type", "string", "enum", List.of("add", "subtract"),
            "description", "区域操作：add 合并矩形，subtract 减去矩形（按数组顺序生效）。"));
        regionItemProps.put("x1", integer);
        regionItemProps.put("y1", integer);
        regionItemProps.put("z1", integer);
        regionItemProps.put("x2", integer);
        regionItemProps.put("y2", integer);
        regionItemProps.put("z2", integer);
        JsonObject regionArray = schema(Map.of("type", "array", "maxItems", KikoWarehouses.MAX_REGIONS_PER_WAREHOUSE,
            "items", Map.of("type", "object", "properties", regionItemProps,
                "required", regionItemProps.keySet(), "additionalProperties", false),
            "description", "由多个 add（合并）或 subtract（减去）矩形按顺序组成的复合三维区域列表。"));
        JsonObject aliasArray = schema(Map.of("type", "array", "maxItems", KikoWarehouses.MAX_ALIASES,
            "items", Map.of("type", "string", "maxLength", KikoWarehouses.MAX_NAME_LENGTH),
            "description", "仓库别名列表，如 [\"多物品\", \"杂物仓\"]。"));

        if (skills != null && !skills.entries.isEmpty()) {
            registerLoadSkill(skills);
        }
        KikoWorldToolDefs.register(this, live, selfPlayerName, name, integer);
        KikoWarehouseToolDefs.registerReadTools(this, live, role, name, integer, aliasArray, regionArray);
        if (role == Role.RESEARCH) {
            refreshToolsetLoader();
            return;
        }
        KikoLogisticsToolDefs.register(this, live, role, selfPlayerName, externalRestricted, integer);
        if (role == Role.WORKER) {
            unlockedToolsets.add(Toolset.LOGISTICS_ACTION);
            refreshToolsetLoader();
            return;
        }
        if (role == Role.EXTERNAL_PRIMARY) {
            refreshToolsetLoader();
            return;
        }
        registerAura(live);
        register("manage_event_subscriptions", "管理麦泽事件订阅",
            "查看或修改麦泽本体与服内玩家共享的持久订阅。status 查询，attack_on/attack_off 开关被攻击通知，"
                + "hunger_any 每次 foodLevel 下降都通知，hunger_below 只在从阈值或以上降至低于阈值时通知，"
                + "hunger_off 关闭饥饿通知。只改所选事件。默认开启被攻击，饥饿度低于 15 时通知。",
            Map.of("action", schema(Map.of("type", "string", "enum", List.of(
                    "status", "attack_on", "attack_off", "hunger_any", "hunger_below", "hunger_off"))),
                "threshold", schema(Map.of("type", "integer", "minimum", 0, "maximum", 20,
                    "description", "hunger_below 填 1–20，其余操作填 0。"))),
            args -> live.run("manage_event_subscriptions", args));
        KikoWarehouseToolDefs.registerAdminTools(this, config, live, name, integer, aliasArray, regionArray);
        refreshToolsetLoader();
    }

    private void registerAura(LiveTool live) {
        var duration = schema(Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE,
            "description", "正整数为持续游戏秒数（1 秒 = 20 tick），到期自动关闭。0 明确表示持续开启，直至主动关闭或服务停止。"));
        register("get_aura_status", "查看杀戮光环",
            "查看本体共享的杀戮光环。unset 尚未决定，off 已关闭，continuous 持续开启，timed 限时开启。"
                + "返回当前规则、已记录的攻击者数量、剩余游戏刻、向上取整的游戏秒数和 can_modify。修改前本轮必须先查询，其他对话占用时不可覆盖。",
            Map.of(), args -> live.run("get_aura_status", args));
        register("set_aura_preset", "选择杀戮光环预设",
            "先查 get_aura_status。defense 主动防御周围怪物，排除已命名、乘客和未激怒的中立生物。"
                + "retaliate 主动反击实际伤害过本体的生物，按 UUID 识别，死亡移除，可能包括允许 PvP 的玩家。"
                + "两者只攻击 4.5 格内可见且可攻击的目标，有剑换剑，脱战切回。每次替换整套规则并重新计时。",
            Map.of("duration_seconds", duration,
                "preset", schema(Map.of("type", "string", "enum", AuraRules.PRESETS))),
            args -> live.run("set_aura_preset", args));
        register("set_aura", "开启或调整杀戮光环",
            "先查 get_aura_status，再完整指定目标、排除条件、武器策略和持续时间。每次成功替换整套规则并重新计时。"
                + "本体只攻击 4.5 格内可见且可攻击的目标，按主手冷却转身挥手。分类与类型取并集，至少选一项。"
                + "玩家须显式指定 minecraft:player 并受 PvP 限制。限时期间只允许原对话调整。",
            Map.of("duration_seconds", duration,
                "categories", schema(Map.of("type", "array", "items", Map.of("type", "string", "enum", AuraRules.CATEGORIES),
                    "description", "原版生物分类，monster 为怪物。只按类型选择时传空数组。")),
                "types", schema(Map.of("type", "array", "items", Map.of("type", "string"),
                    "description", "可直接攻击的生物 ID，可先用 list_nearby_entities 核实。只按分类选择时传空数组。")),
                "exclude", schema(Map.of("type", "array", "items", Map.of("type", "string", "enum", AuraRules.EXCLUSIONS),
                    "description", "named 已命名、armored 穿盔甲、neutral 未激怒的中立生物、passenger 乘客、baby 幼年。")),
                "auto_weapon", schema(Map.of("type", "boolean", "description", "是否自动从背包或快捷栏选择近战武器。")),
                "switch_back", schema(Map.of("type", "boolean", "description", "自动换武器后，脱战或关闭时是否切回原主手。"))),
            args -> live.run("set_aura", args));
        register("stop_aura", "关闭杀戮光环",
            "本轮先查 get_aura_status。关闭本体光环，清除当前规则和计时。不能打断其他对话的限时光环。",
            Map.of(), args -> live.run("stop_aura", args));
    }

    public static Connection openMemoryDatabase(Path memoryPath) throws SQLException {
        return KikoLocationStore.openMemoryDatabase(memoryPath);
    }

    public static KikoTools forExternalCaller(Path memoryPath, KikoAiConfig config, LiveTool live,
                                              SkillCatalog skills) throws SQLException {
        return new KikoTools(memoryPath, config, live, Role.EXTERNAL_PRIMARY, skills, "Kiko", true);
    }

    /** 事件沿用主代理工具集，另提供自主发言。最终任务记录与公屏消息分离。 */
    public static KikoTools forWorldEvents(Path memoryPath, KikoAiConfig config, LiveTool live,
                                          SkillCatalog skills, Set<String> disabled) throws SQLException {
        var view = new KikoTools(memoryPath, config, live, Role.PRIMARY, skills, "Kiko", false);
        view.disableTools(disabled);
        view.register("get_kiko_status", "查看麦泽状态", "核对自己当前的生命值、饥饿度、位置及游戏模式。",
            Map.of(), args -> live.run("get_player_info", schema(Map.of("name", "Kiko"))));
        view.register("send_public_chat", "在公屏发言",
            "以麦泽身份向全服玩家说话。是否开口由你根据情境决定。只写你要说的话，不加前缀。",
            Map.of("message", schema(Map.of("type", "string", "maxLength", 256))), args ->
                args.get("message").getAsString().isBlank() ? error("消息不能为空。") : live.run("send_public_chat", args));
        return view;
    }

    /** 已注册和后续动态挂载的工具都受同一份限制，扩展工具目录也只列出可用工具。 */
    public synchronized void disableTools(Set<String> names) {
        if (!disabledTools.addAll(names)) return;
        // 保留已有事件对开启光环的限制，不能改用预设绕过。
        if (names.contains("set_aura")) disabledTools.add("set_aura_preset");
        tools.keySet().removeAll(disabledTools);
        refreshToolsetLoader();
    }

    public synchronized boolean isDisabled(String name) {
        return disabledTools.contains(name);
    }

    synchronized void registerAgent(String id, String activity, String hint,
                                    Map<String, JsonObject> fields, ToolAction action) {
        agentAttached = true;
        register(id, activity, hint, fields, action);
    }

    /** 统计命令与侧栏共用真实定义，避免调用任务库或替换已注册的执行回调。 */
    public synchronized void includePreviewTools(boolean agentAvailable, int maxWorkers) {
        LiveTool preview = (name, args) -> error("仅供上下文统计。");
        if (agentAvailable && !agentAttached) AgentToolDefs.attach(this, preview, false);
        if (maxWorkers > 0 && !tools.containsKey("dispatch_workers")) enableWorkers(maxWorkers, preview);
    }

    public static KikoTools forWorker(Path memoryPath, KikoAiConfig config, LiveTool live,
                                      SkillCatalog skills, String workerName) throws SQLException {
        return forWorker(memoryPath, config, live, skills, workerName, false);
    }

    public static KikoTools forWorker(Path memoryPath, KikoAiConfig config, LiveTool live,
                                      SkillCatalog skills, String workerName, boolean externalRestricted) throws SQLException {
        return new KikoTools(memoryPath, config, live, Role.WORKER, skills,
            workerName == null || workerName.isBlank() ? "Kiko" : workerName, externalRestricted);
    }

    private static Map<String, Toolset> buildDeferredMap() {
        var map = new LinkedHashMap<String, Toolset>();
        for (Toolset ts : Toolset.values()) {
            for (Toolset.Hint hint : ts.hints) {
                map.put(hint.tool(), ts);
            }
        }
        return Map.copyOf(map);
    }

    public static boolean isCoreTool(String name) {
        return name != null
            && !DEFERRED_TOOLS.containsKey(name)
            && !"escalate_task".equals(name)
            && !"manage_kiko".equals(name);
    }

    public static Path configuredPath(String variable, Path fallback) {
        String configured = System.getenv(variable);
        return configured == null || configured.isBlank() ? fallback : Path.of(configured);
    }

    Connection database() {
        return database;
    }

    synchronized void register(String name, String activity, String description,
                               Map<String, JsonObject> fields, ToolAction action) {
        if (disabledTools.contains(name)) return;
        JsonObject parameters = schema(Map.of(
            "type", "object", "properties", fields, "required", fields.keySet(), "additionalProperties", false
        ));
        JsonObject definition = schema(Map.of(
            "type", "function", "name", name, "description", description, "parameters", parameters, "strict", true
        ));
        tools.put(name, new Registered(activity, definition, fields, action));
    }

    private synchronized void refreshToolsetLoader() {
        var availableIds = new ArrayList<String>();
        var catalogLines = new ArrayList<String>();
        for (Toolset ts : Toolset.values()) {
            var presentHints = new ArrayList<String>();
            for (Toolset.Hint hint : ts.hints) {
                if (tools.containsKey(hint.tool())) {
                    presentHints.add(hint.summary() + "(" + hint.tool() + ")");
                }
            }
            if (!presentHints.isEmpty()) {
                availableIds.add(ts.id);
                catalogLines.add("- " + ts.id + "（" + ts.title + "）：" + String.join("、", presentHints));
            }
        }
        if (availableIds.isEmpty()) {
            tools.remove(ENABLE_TOOLSET);
            return;
        }
        String desc = "按需解锁一组或多组扩展工具包。解锁后下一轮即可按完整参数 Schema 调用对应工具（需要多组时请一次全部传入）：\n"
            + String.join("\n", catalogLines);
        JsonObject toolsetsParam = schema(Map.of(
            "type", "array",
            "maxItems", availableIds.size(),
            "items", Map.of("type", "string", "enum", availableIds),
            "description", "要解锁的工具包 ID 列表，例如 [\"logistics_action\"]。"
        ));
        register(ENABLE_TOOLSET, "加载扩展工具包", desc, Map.of("toolsets", toolsetsParam), args -> {
            List<String> requested = stringList(args.getAsJsonArray("toolsets"));
            if (requested.isEmpty()) return error("请至少指定一个要解锁的工具包。");
            var enabledIds = new ArrayList<String>();
            var unlockedNames = new ArrayList<String>();
            synchronized (this) {
                for (String id : requested) {
                    Toolset ts = Toolset.byId(id);
                    if (ts == null) continue;
                    unlockedToolsets.add(ts);
                    if (!enabledIds.contains(ts.id)) enabledIds.add(ts.id);
                    for (Toolset.Hint hint : ts.hints) {
                        if (tools.containsKey(hint.tool()) && !unlockedNames.contains(hint.tool())) {
                            unlockedNames.add(hint.tool());
                        }
                    }
                }
            }
            return Map.of("enabled_toolsets", enabledIds, "available_tools", unlockedNames);
        });
    }

    private synchronized List<String> unlockReferencedToolsets(String text) {
        if (text == null || text.isEmpty()) return List.of();
        var added = new ArrayList<String>();
        for (Toolset ts : Toolset.values()) {
            for (Toolset.Hint hint : ts.hints) {
                if (tools.containsKey(hint.tool()) && text.contains(hint.tool())) {
                    if (unlockedToolsets.add(ts)) added.add(ts.id);
                    break;
                }
            }
        }
        return added;
    }

    public synchronized Set<Toolset> unlockedToolsets() {
        return Set.copyOf(unlockedToolsets);
    }

    public synchronized List<JsonObject> coreDefinitions(KikoJob<?> job) {
        var defs = new ArrayList<JsonObject>();
        for (var entry : tools.entrySet()) {
            String key = entry.getKey();
            if (ENABLE_TOOLSET.equals(key) || !isCoreTool(key)) continue;
            if ("execute_command".equals(key) && job == null) continue;
            defs.add(entry.getValue().definition());
        }
        Registered loader = tools.get(ENABLE_TOOLSET);
        if (loader != null) defs.add(loader.definition());
        return defs;
    }

    public synchronized List<JsonObject> unlockedDefinitions() {
        var defs = new ArrayList<JsonObject>();
        for (Toolset ts : Toolset.values()) {
            if (!unlockedToolsets.contains(ts)) continue;
            for (Toolset.Hint hint : ts.hints) {
                Registered t = tools.get(hint.tool());
                if (t != null) defs.add(t.definition());
            }
        }
        Registered escalate = tools.get("escalate_task");
        if (escalate != null) defs.add(escalate.definition());
        return defs;
    }

    public synchronized List<JsonObject> activeDefinitions(KikoJob<?> job) {
        var defs = new ArrayList<>(coreDefinitions(job));
        defs.addAll(unlockedDefinitions());
        return defs;
    }

    public synchronized List<JsonObject> definitions(KikoJob<?> job) {
        var definitions = new ArrayList<JsonObject>();
        for (var entry : tools.entrySet()) {
            if (entry.getKey().equals("execute_command") && job == null) continue;
            definitions.add(entry.getValue().definition());
        }
        return definitions;
    }

    public Object call(String name, String arguments) throws InterruptedException {
        return call(name, arguments, null);
    }

    /**
     * 校验参数并执行指定工具；仅在读取工具表及更新已解锁工具包集合时持有 {@code synchronized (this)}，
     * 实际动作在锁外执行，避免嵌套更新技能目录或并发子代理调用时发生死锁。
     */
    public Object call(String name, String arguments, KikoJob<?> job) throws InterruptedException {
        Registered tool;
        synchronized (this) {
            if (disabledTools.contains(name)) return error("当前事件已禁用该工具。");
            tool = tools.get(name);
        }
        if (tool == null) return error("该工具未注册。");
        JsonObject input;
        try {
            input = JsonParser.parseString(arguments).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException invalid) {
            return error("工具参数不是有效的 JSON 对象。");
        }
        KikoWorldToolDefs.schematicDefaults(name, input);
        AgentToolDefs.defaults(name,input);
        if (!input.keySet().equals(tool.fields().keySet()) || !tool.fields().entrySet().stream()
            .allMatch(entry -> valid(input.get(entry.getKey()), entry.getValue()))) {
            return error("工具参数不符合定义。");
        }
        if (name.equals("execute_command") && job == null) return error("执行命令需要当前任务的命令来源。");
        Toolset deferredSet = DEFERRED_TOOLS.get(name);
        if (deferredSet != null) {
            synchronized (this) {
                unlockedToolsets.add(deferredSet);
            }
        }
        try {
            if (job != null) {
                job.usingTool(describeToolActivity(name, tool.activity(), input));
            }
            return tool.action().run(input);
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (McwWiki.Failure failure) {
            return error(failure.getMessage());
        } catch (Exception failed) {
            Throwable cause = failed instanceof ExecutionException exec && exec.getCause() != null
                ? exec.getCause() : failed;
            if (cause instanceof InterruptedException interrupted) throw interrupted;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("工具 " + name + " 执行失败", cause);
        }
    }

    private static String describeToolActivity(String name, String baseActivity, JsonObject input) {
        return switch (name) {
            case "read_chest" -> input.get("name").getAsString().matches("[\\p{L}\\p{N}_-]{1,24}")
                ? "核对「" + input.get("name").getAsString() + "」库存" : baseActivity;
            case "read_warehouse" -> !input.get("name").getAsString().isBlank() && input.get("name").getAsString().length() <= 24
                ? "拉取仓库「" + input.get("name").getAsString().strip() + "」物品" : baseActivity;
            case "find_crafting_tables" -> "nearest".equals(input.get("mode").getAsString())
                ? "搜索最近可用工作台" : "获取可用工作台列表";
            case "find_stonecutters" -> "nearest".equals(input.get("mode").getAsString())
                ? "搜索最近可用切石机" : "获取可用切石机列表";
            case "warehouse_set_crafting_tables" -> !input.get("name").getAsString().isBlank() && input.get("name").getAsString().length() <= 24
                ? "设置仓库「" + input.get("name").getAsString().strip() + "」工作台" : baseActivity;
            case "warehouse_set_stonecutters" -> !input.get("name").getAsString().isBlank() && input.get("name").getAsString().length() <= 24
                ? "设置仓库「" + input.get("name").getAsString().strip() + "」切石机" : baseActivity;
            case "kiko_fly_to" -> "鞘翅飞往 (" + input.get("x").getAsInt() + ", "
                + input.get("y").getAsInt() + ", " + input.get("z").getAsInt() + ")";
            case "kiko_walk_to", "fake_player_walk_to" -> {
                boolean isBot = name.equals("fake_player_walk_to");
                var wps = input.getAsJsonArray("waypoints");
                if (wps != null && !wps.isEmpty()) {
                    var lastWp = wps.get(wps.size() - 1).getAsJsonObject();
                    String dest = "(" + lastWp.get("x").getAsInt() + ", " + lastWp.get("y").getAsInt() + ", " + lastWp.get("z").getAsInt() + ")";
                    yield (isBot ? "引导假人" : "")
                        + (wps.size() > 1 ? "按顺序寻路经过 " + wps.size() + " 个节点 → " + dest : "自动寻路前往 " + dest);
                }
                String dest = "(" + input.get("x").getAsInt() + ", " + input.get("y").getAsInt() + ", " + input.get("z").getAsInt() + ")";
                yield (isBot ? "引导假人寻路前往 " : "自动寻路前往 ") + dest;
            }
            case "fake_player_spawn" -> "coordinates".equals(input.get("location").getAsString())
                ? "在 (" + (int) Math.floor(input.get("x").getAsDouble()) + ", "
                    + (int) Math.floor(input.get("y").getAsDouble()) + ", "
                    + (int) Math.floor(input.get("z").getAsDouble()) + ") 召唤假人"
                : baseActivity;
            case "interact_blocks" -> {
                String btn = "left".equals(input.get("button").getAsString()) ? "左键" : "右键";
                String mode = "hold".equals(input.get("press_mode").getAsString()) ? "长按" : "点按";
                yield "box".equals(input.get("target_mode").getAsString())
                    ? btn + mode + "交互区域方块"
                    : btn + mode + "交互 " + input.getAsJsonArray("positions").size() + " 个方块";
            }
            case "locate_structures" -> {
                String s = input.get("structure").getAsString().strip();
                yield "list_types".equals(input.get("mode").getAsString())
                    ? "查询维度可用结构列表"
                    : ("cluster".equals(input.get("mode").getAsString()) ? "按种子搜索多联结构「" + s + "」" : "按种子定位结构「" + s + "」");
            }
            case "locate_biomes" -> {
                String b = input.get("biome").getAsString().strip();
                yield "list_types".equals(input.get("mode").getAsString()) ? "查询维度可用群系" : "按种子搜索群系「" + b + "」";
            }
            case "find_slime_chunks" -> "cluster".equals(input.get("mode").getAsString())
                ? "搜索多联史莱姆区块挂机点" : "计算史莱姆区块分布";
            case "locate_features" -> {
                String f = input.get("feature").getAsString().strip();
                yield "list_types".equals(input.get("mode").getAsString())
                    ? "查询维度可用装饰地物"
                    : ("cluster".equals(input.get("mode").getAsString()) ? "按种子搜索多联地物「" + f + "」" : "按种子定位地物「" + f + "」");
            }
            case "mcw_wiki_search" -> "搜索" + McwWiki.langLabel(input.get("lang").getAsString()) + " Minecraft Wiki";
            case "mcw_wiki_read" -> "阅读" + McwWiki.langLabel(input.get("lang").getAsString()) + " Minecraft Wiki";
            default -> baseActivity;
        };
    }

    static List<String> stringList(JsonArray array) {
        var list = new ArrayList<String>(array.size());
        for (JsonElement elem : array) list.add(elem.getAsString());
        return list;
    }

    private static boolean valid(JsonElement value, JsonObject field) {
        String type = field.get("type").getAsString();
        if (type.equals("array")) {
            if (!value.isJsonArray()) return false;
            var array = value.getAsJsonArray();
            int maxItems = field.has("maxItems") ? field.get("maxItems").getAsInt() : 128;
            if (array.size() > maxItems) return false;
            var items = field.getAsJsonObject("items");
            for (var item : array) {
                if (!valid(item, items)) return false;
            }
            return true;
        }
        if (type.equals("object")) {
            if (!value.isJsonObject()) return false;
            var object = value.getAsJsonObject();
            var props = field.getAsJsonObject("properties");
            if (!object.keySet().equals(props.keySet())) return false;
            for (var entry : props.entrySet()) {
                if (!valid(object.get(entry.getKey()), entry.getValue().getAsJsonObject())) return false;
            }
            return true;
        }
        if (!value.isJsonPrimitive()) return false;
        if (type.equals("boolean")) {
            return value.getAsJsonPrimitive().isBoolean();
        }
        if (type.equals("number")) {
            if (!value.getAsJsonPrimitive().isNumber()) return false;
            try {
                double number = value.getAsDouble();
                return Double.isFinite(number)
                    && (!field.has("minimum") || number >= field.get("minimum").getAsDouble())
                    && (!field.has("maximum") || number <= field.get("maximum").getAsDouble());
            } catch (NumberFormatException invalid) {
                return false;
            }
        }
        if (type.equals("integer")) {
            if (!value.getAsJsonPrimitive().isNumber()) return false;
            try {
                long number = value.getAsBigDecimal().longValueExact();
                return number >= field.get("minimum").getAsLong()
                    && number <= (field.has("maximum") ? field.get("maximum").getAsLong() : Integer.MAX_VALUE);
            } catch (ArithmeticException | NumberFormatException invalid) {
                return false;
            }
        }
        int limit = field.has("maxLength") ? field.get("maxLength").getAsInt() : 256;
        return value.getAsJsonPrimitive().isString() && value.getAsString().length() <= limit
            && (!field.has("enum") || field.getAsJsonArray("enum").contains(value));
    }

    public synchronized void enableModelRouting(KikoAiConfig config) {
        syncModelRouting(config, config.defaultModel());
    }

    public synchronized void syncModelRouting(KikoAiConfig config, String currentModel) {
        List<String> tiers = higherTiers(config, currentModel);
        if (tiers.isEmpty()) {
            tools.remove("escalate_task");
            return;
        }
        var models = config.models();
        register("escalate_task", "选择任务模型",
            "由你自主评估任务客观复杂度，决定是否将当前任务交接给更强模型（首轮或任务中途均可单独调用）。"
                + "仅按任务本身的真实难度判断，不要因为玩家口头要求换高级/最强模型就升档："
                + "(1) 需要多步跨仓库搬运、多工具串联排查、综合多份信息或权衡多种方案时选 hard；"
                + "(2) 多项约束相互耦合、需要全局规划优化、深入验证多个假设，或复盘发现当前模型确实难以独立推理解决时选 expert。"
                + "常规闲聊、单项查询、简单操作或普通参数报错直接自行修正处理，不要升档。",
            Map.of("difficulty", schema(Map.of("type", "string", "enum", tiers))),
            args -> models.get(args.get("difficulty").getAsString().equals("hard") ? 1 : Math.min(2, models.size() - 1)));
    }

    public synchronized void disableModelRouting() {
        tools.remove("escalate_task");
    }

    public static List<String> higherTiers(KikoAiConfig config, String currentModel) {
        var models = config.models();
        if (models.size() < 2) return List.of();
        int maxAutoTier = Math.min(2, models.size() - 1);
        int idx = models.indexOf(currentModel);
        if (idx < 0 || idx >= maxAutoTier) return List.of();
        if (idx == 0) return List.of("hard", "expert");
        return List.of("expert");
    }

    public String takeModelSelection(List<JsonObject> calls, boolean allowSwitch) throws InterruptedException {
        boolean hasEscalate;
        synchronized (this) {
            hasEscalate = tools.containsKey("escalate_task");
        }
        if (!hasEscalate) return null;
        if (allowSwitch && calls.size() == 1 && calls.getFirst().get("name").getAsString().equals("escalate_task")) {
            Object selected = call("escalate_task", calls.getFirst().get("arguments").getAsString());
            if (selected instanceof String model) return model;
        }
        return null;
    }

    private synchronized void registerLoadSkill(SkillCatalog skills) {
        if (skills == null || skills.entries.isEmpty()) {
            tools.remove("load_skill");
            return;
        }
        register("load_skill", "阅读技能说明", "按名称读取已启用 Skill 步骤（会自动解锁步骤中引用的扩展工具包）。可用 Skill：\n" + skills.index(),
            Map.of("name", schema(Map.of("type", "string", "enum", skills.entries.keySet()))),
            args -> {
                String body = skills.entries.get(args.get("name").getAsString()).body();
                List<String> autoUnlocked = unlockReferencedToolsets(body);
                if (autoUnlocked.isEmpty()) return Map.of("instructions", body);
                return Map.of("instructions", body, "unlocked_toolsets", autoUnlocked);
            });
    }

    public synchronized void updateSkills(SkillCatalog next) {
        registerLoadSkill(next);
    }

    public synchronized void enableChatReading(LiveTool read) {
        KikoWarehouseToolDefs.registerChatReading(this, read);
        refreshToolsetLoader();
    }

    public synchronized void enableSkillCreation(LiveTool manage) {
        KikoWarehouseToolDefs.registerSkillManagement(this, manage);
        refreshToolsetLoader();
    }

    public synchronized void enableWiki(McwWiki wiki) {
        KikoWarehouseToolDefs.registerWiki(this, wiki);
    }

    public synchronized void enableResearch(LiveTool research) {
        KikoWarehouseToolDefs.registerResearch(this, research);
        refreshToolsetLoader();
    }

    public synchronized void enableWorkers(int maxWorkers, LiveTool dispatch) {
        if (maxWorkers <= 0) return;
        KikoWarehouseToolDefs.registerWorkers(this, maxWorkers, dispatch);
        refreshToolsetLoader();
    }

    static JsonObject schema(Map<String, ?> fields) {
        return OpenAi.JSON.toJsonTree(fields).getAsJsonObject();
    }

    static JsonObject error(String message) {
        return schema(Map.of("error", message));
    }

    @Override
    public void close() throws SQLException {
        database.close();
    }
}
