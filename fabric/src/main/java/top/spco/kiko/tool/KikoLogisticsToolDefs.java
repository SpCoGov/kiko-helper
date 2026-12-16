package top.spco.kiko.tool;

import top.spco.kiko.world.KikoBlockInteract;
import top.spco.kiko.world.KikoContainerOps;
import top.spco.kiko.world.KikoCrafting;
import top.spco.kiko.world.KikoItemDrop;
import top.spco.kiko.world.KikoNavigator;
import top.spco.kiko.world.KikoSpecialSlots;
import top.spco.kiko.world.KikoVillagers;
import top.spco.kiko.world.KikoWorld;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static top.spco.kiko.tool.KikoTools.schema;

/**
 * 现场物理动作工具定义注册器（涵盖 Carpet 假人、容器潜影盒存取、抛投合成、村民交易刷新、寻路方块交互、分身交接及命令执行）。
 */
final class KikoLogisticsToolDefs {
    private KikoLogisticsToolDefs() {}

    static void register(KikoTools registry, KikoTools.LiveTool live, KikoTools.Role role,
                         String selfPlayerName, boolean externalRestricted, JsonObject integer) {
        if (live == null) return;

        var slotItemProps = new LinkedHashMap<String, Object>();
        slotItemProps.put("item", Map.of("type", "string",
            "description", "物品注册 ID，如 minecraft:iron_ingot；若已通过 slots 指定来源槽位，也可留空串不限物品类型直接按槽位操作。"));
        slotItemProps.put("count", Map.of("type", "integer", "minimum", 1, "description", "要转移或丢出的正整数数量。"));
        slotItemProps.put("slots", Map.of("type", "array", "maxItems", KikoWorld.Containers.MAX_TAKE_SLOTS,
            "items", Map.of("type", "integer", "minimum", 0),
            "description", "可选限定来源槽位编号列表（0 基，可从 read_container / read_shulker_boxes / get_kiko_inventory / get_player_inventory 获取；玩家背包仅允许 0–35 与副手 40），如 [18, 19]；传 [] 表示不限槽位按顺序扫描。"));
        Map<String, Object> slotItemSchema = Map.of("type", "object", "properties", slotItemProps,
            "required", slotItemProps.keySet(), "additionalProperties", false);

        if (role == KikoTools.Role.PRIMARY) {
            registerCarpetBotTools(registry, live, integer, slotItemSchema);
        }
        registerContainerAndCraftTools(registry, live, role, externalRestricted, integer, slotItemSchema);
        registerVillagerActionTools(registry, live);
        registerNavigationAndBlockTools(registry, live, role, selfPlayerName, externalRestricted, integer, slotItemSchema);
    }

    private static void registerCarpetBotTools(KikoTools registry, KikoTools.LiveTool live,
                                               JsonObject integer, Map<String, Object> slotItemSchema) {
        var spawnBot = schema(Map.of("type", "string",
            "description", "基础假人名（仅字母、数字、下划线）。不要自行添加 bot_、BOT_ 等前缀或后缀，服内 Carpet 规则会自动附加；后续控制再使用回执中的实际完整名称。",
            "maxLength", 16));
        var bot = schema(Map.of("type", "string", "description", "在线假人名单中的完整名称（包含服内前后缀）。", "maxLength", 16));
        var spawnFields = new LinkedHashMap<String, JsonObject>();
        spawnFields.put("name", spawnBot);
        spawnFields.put("location", schema(Map.of("type", "string", "enum", List.of("kiko", "coordinates"),
            "description", "召唤位置模式：kiko 在麦泽身旁上线；coordinates 在指定维度 dimension 与坐标 (x, y, z) 远程上线（可跨维度并自动加载目标区块）。")));
        spawnFields.put("dimension", schema(Map.of("type", "string",
            "description", "目标维度 ID，如 minecraft:overworld、minecraft:the_nether、minecraft:the_end；location 为 coordinates 且留空串时默认麦泽当前所在维度；location 为 kiko 时传空串 \"\"。")));
        spawnFields.put("x", schema(Map.of("type", "number", "minimum", -30_000_000, "maximum", 30_000_000,
            "description", "目标 X 坐标（location 为 coordinates 时生效；整数方块坐标会自动居中到 x+0.5，小数保持精确值；location 为 kiko 时传 0）。")));
        spawnFields.put("y", schema(Map.of("type", "number", "minimum", -2048, "maximum", 2048,
            "description", "目标 Y 坐标（脚底高度，location 为 coordinates 时生效；location 为 kiko 时传 0）。")));
        spawnFields.put("z", schema(Map.of("type", "number", "minimum", -30_000_000, "maximum", 30_000_000,
            "description", "目标 Z 坐标（location 为 coordinates 时生效；整数方块坐标会自动居中到 z+0.5，小数保持精确值；location 为 kiko 时传 0）。")));
        registry.register("fake_player_spawn", "召唤 Carpet 假人",
            "上线生存模式的 Carpet 假人：支持在麦泽身旁（location=\"kiko\"）或指定维度与坐标远程召唤（location=\"coordinates\"，可跨维度并随假人登录加载目标区块）。遵守全服名额并自动应用服内前后缀命名规则；上线回执会返回实际完整名称与落点坐标。",
            spawnFields, args -> live.run("fake_player_spawn", args));
        registry.register("fake_player_despawn", "让 Carpet 假人下线", "断开指定在线 Carpet 假人的连接。", Map.of("name", bot),
            args -> live.run("fake_player_despawn", args));
        registry.register("fake_player_move", "控制假人移动", "相对于假人朝向持续移动，stop 停止移动。", Map.of("name", bot,
            "direction", schema(Map.of("type", "string", "enum", List.of("forward", "backward", "left", "right", "stop")))),
            args -> live.run("fake_player_move", args));

        var botWaypointProps = new LinkedHashMap<String, Object>();
        botWaypointProps.put("x", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        botWaypointProps.put("y", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        botWaypointProps.put("z", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        botWaypointProps.put("range", Map.of("type", "integer", "minimum", -1, "maximum", KikoNavigator.MAX_RANGE,
            "description", "该节点的抵达容差半径（0–16 格；传 -1 表示沿用外层 range）。中间途经点建议传 0 或 1，终点容器/站点附近传 1–3。"));
        var botWalkFields = new LinkedHashMap<String, JsonObject>();
        botWalkFields.put("name", bot);
        botWalkFields.put("dimension", schema(Map.of("type", "string",
            "description", "维度 ID，如 minecraft:overworld，空串指该假人当前所在维度。")));
        botWalkFields.put("x", integer);
        botWalkFields.put("y", integer);
        botWalkFields.put("z", integer);
        botWalkFields.put("range", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoNavigator.MAX_RANGE,
            "description", "抵达容差半径（格，0–16）。0 表示走到精确方块；1–3 适合走到箱子、投影或玩家附近。")));
        botWalkFields.put("waypoints", schema(Map.of("type", "array", "maxItems", KikoNavigator.MAX_ROUTE_STOPS,
            "items", Map.of("type", "object", "properties", botWaypointProps,
                "required", botWaypointProps.keySet(), "additionalProperties", false),
            "description", "可选按顺序依次经过的多节点路线列表（最多 " + KikoNavigator.MAX_ROUTE_STOPS
                + " 个节点）。单目标寻路传 [] 并填写外层 x、y、z、range；多节点顺序寻路则将全部节点按先后顺序填入 waypoints（此时外层 x、y、z 填 0 即可，会被忽略）。")));
        registry.register("fake_player_walk_to", "让假人自动寻路前往目标", "让指定 Carpet 假人使用后台异步 A* 自动寻路步行前往当前维度单个目标坐标，或按顺序依次经过 waypoints 中的多个节点（支持避障、上下台阶、跑酷跳沟、安全下落、避险避怪、自动开关门、渡水爬梯、跨节点无缝预拼接与长距离分段），返回抵达或中途受阻节点状态。",
            botWalkFields, args -> live.run("fake_player_walk_to", args));
        registry.register("fake_player_action", "控制假人持续动作", "按要求开始或停止一种持续动作。stop_all 同时停止全部动作和移动。",
            Map.of("name", bot, "action", schema(Map.of("type", "string", "enum", List.of("attack", "use", "jump", "drop_item", "drop_stack", "swap_hands", "stop_all"))),
                "mode", schema(Map.of("type", "string", "enum", List.of("start", "stop")))), args -> live.run("fake_player_action", args));

        var botTransferFields = new LinkedHashMap<String, JsonObject>();
        botTransferFields.put("name", bot);
        botTransferFields.put("direction", schema(Map.of("type", "string", "enum", List.of("take", "give"),
            "description", "take 从指定 Carpet 假人背包取给麦泽；give 从麦泽背包交给假人。")));
        botTransferFields.put("items", schema(Map.of("type", "array", "maxItems", KikoContainerOps.MAX_BATCH_ITEMS,
            "items", slotItemSchema,
            "description", "批量交接的物品、数量与可选来源槽位列表（最多 36 项），如 [{\"item\":\"minecraft:magenta_shulker_box\",\"count\":5,\"slots\":[0,1,2,3,4]}]。")));
        registry.register("fake_player_transfer", "在麦泽和假人之间批量搬物品", "在麦泽和指定 Carpet 假人之间一次性批量双向转移一种或多种物品（take 从假人取给麦泽，give 从麦泽交给假人）。每项支持通过 slots 指定来源方背包的 0 基槽位（0–35 与副手 40，不脱装备栏），适合精准交接同色潜影盒或特定附魔装备；只转移实际可放下的数量并报告结果。",
            botTransferFields, args -> live.run("fake_player_transfer", args));
    }

    private static void registerContainerAndCraftTools(KikoTools registry, KikoTools.LiveTool live,
                                                       KikoTools.Role role, boolean externalRestricted,
                                                       JsonObject integer, Map<String, Object> slotItemSchema) {
        var takeSlotsField = schema(Map.of("type", "array", "maxItems", KikoWorld.Containers.MAX_TAKE_SLOTS,
            "items", Map.of("type", "integer", "minimum", 0),
            "description", "可选限定要拿取的容器槽位编号列表（从 0 开始，可先由 read_container / read_shulker_boxes 获取），如 [18, 19, 20]；传 [] 表示不限槽位，从 0 号槽按顺序扫描拿取。"));
        var takeFields = new LinkedHashMap<String, JsonObject>();
        takeFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指麦泽当前所在维度。")));
        takeFields.put("x", integer);
        takeFields.put("y", integer);
        takeFields.put("z", integer);
        takeFields.put("item", schema(Map.of("type", "string",
            "description", "物品注册 ID，如 minecraft:iron_ingot；若已通过 slots 指定槽位，也可留空串不限物品类型直接按槽位拿取。")));
        takeFields.put("count", schema(Map.of("type", "integer", "minimum", 1)));
        takeFields.put("slots", takeSlotsField);
        registry.register("take_from_container", "从容器拿取物品", "让麦泽从其半径 4 格内的箱子、大箱子、木桶或潜影盒中取出指定物品到麦泽背包（无视墙壁，遵循原版开箱/开潜影盒阻挡与锁判定）。支持用 slots 指定只从特定槽位拿取（适合精准拿取同色不同内容物的潜影盒或特定装备，无需多拿再放回）。只拿实际可放下的数量并报告结果。",
            takeFields, args -> live.run("take_from_container", args));

        JsonObject batchSlotItemsArray = schema(Map.of("type", "array", "maxItems", KikoContainerOps.MAX_BATCH_ITEMS,
            "items", slotItemSchema,
            "description", "物品、数量与可选槽位列表，如 [{\"item\":\"minecraft:magenta_shulker_box\",\"count\":2,\"slots\":[18,19]}]；传 [] 表示不限槽位顺序扫描。"));
        var batchTakeFields = new LinkedHashMap<String, JsonObject>();
        batchTakeFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指麦泽当前所在维度。")));
        batchTakeFields.put("x", integer);
        batchTakeFields.put("y", integer);
        batchTakeFields.put("z", integer);
        batchTakeFields.put("items", batchSlotItemsArray);
        registry.register("batch_take_from_container", "批量从容器拿取物品", "一次性从麦泽半径 4 格内的箱子、大箱子、木桶或潜影盒中批量取出多种物品到麦泽背包（无视墙壁，遵循原版开箱/开潜影盒阻挡与锁判定）。每项均支持通过 slots 指定精确容器槽位（适合一次从混装同色潜影盒的箱子精准取出所需盒子，无需多拿再放回）。返回每项的实拿与剩余数量。",
            batchTakeFields, args -> live.run("batch_take_from_container", args));

        var putFields = new LinkedHashMap<String, JsonObject>();
        putFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指麦泽当前所在维度。")));
        putFields.put("x", integer);
        putFields.put("y", integer);
        putFields.put("z", integer);
        putFields.put("items", batchSlotItemsArray);
        registry.register("put_into_container", "向容器存入物品", "将麦泽背包（主背包、快捷栏 0–35 与副手 40，不脱装备栏）中的一种或多种物品存入半径 4 格内的箱子、大箱子、木桶或潜影盒方块（无视墙壁，遵循原版开箱/开潜影盒阻挡、锁及禁止潜影盒套娃规则）。每项均支持通过 slots 指定麦泽背包的精确槽位，只存入实际可放下的数量并报告结果。",
            putFields, args -> live.run("put_into_container", args));

        var shulkerTransferFields = new LinkedHashMap<String, JsonObject>();
        shulkerTransferFields.put("location", schema(Map.of("type", "string", "enum", List.of("kiko_inventory", "container"),
            "description", "目标潜影盒所在位置：kiko_inventory 为麦泽背包内，container 为麦泽半径 4 格内的世界容器方块内。")));
        shulkerTransferFields.put("dimension", schema(Map.of("type", "string",
            "description", "location 为 container 时的维度 ID（空串指麦泽当前维度）；kiko_inventory 时传空串。")));
        shulkerTransferFields.put("x", integer);
        shulkerTransferFields.put("y", integer);
        shulkerTransferFields.put("z", integer);
        shulkerTransferFields.put("slot", schema(Map.of("type", "integer", "minimum", 0,
            "description", "目标潜影盒在麦泽背包或容器中的槽位编号（可先通过 read_shulker_boxes / get_kiko_inventory / read_container 获取）。")));
        shulkerTransferFields.put("action", schema(Map.of("type", "string", "enum", List.of("take", "put"),
            "description", "take 从该潜影盒取出物品到麦泽背包；put 将麦泽背包中的物品存入该潜影盒。")));
        shulkerTransferFields.put("item", schema(Map.of("type", "string",
            "description", "物品注册 ID，如 minecraft:iron_ingot；若已通过 source_slots 指定来源槽位，也可留空串不限物品类型。")));
        shulkerTransferFields.put("count", schema(Map.of("type", "integer", "minimum", 1)));
        shulkerTransferFields.put("source_slots", schema(Map.of("type", "array", "maxItems", KikoWorld.Containers.MAX_TAKE_SLOTS,
            "items", Map.of("type", "integer", "minimum", 0),
            "description", "可选限定来源槽位列表：action 为 take 时指该潜影盒内部槽位（0–26），action 为 put 时指麦泽背包槽位（0–35 或副手 40）；传 [] 表示不限槽位顺序扫描。")));
        registry.register("shulker_box_transfer", "存取潜影盒物品", "无需放下或打开潜影盒，直接对麦泽背包或半径 4 格内世界容器里的潜影盒物品执行拿取（take）或存入（put），并支持通过 source_slots 精确指定来源槽位。严格遵循原版潜影盒规则：禁止将潜影盒存入潜影盒、遵守 27 格与物品原版堆叠上限、保留附魔与数据组件，并遵守容器与潜影盒上锁/战利品判定。",
            shulkerTransferFields, args -> live.run("shulker_box_transfer", args));

        var containerShulkerFields = new LinkedHashMap<String, JsonObject>();
        containerShulkerFields.put("direction", schema(Map.of("type", "string", "enum", List.of("container_to_shulker", "shulker_to_container"),
            "description", "搬运方向：container_to_shulker 从世界容器批量装入潜影盒；shulker_to_container 从潜影盒批量卸入世界容器。")));
        containerShulkerFields.put("dimension", schema(Map.of("type", "string",
            "description", "维度 ID，如 minecraft:overworld，空串指麦泽当前所在维度。")));
        containerShulkerFields.put("container_x", integer);
        containerShulkerFields.put("container_y", integer);
        containerShulkerFields.put("container_z", integer);
        containerShulkerFields.put("shulker_location", schema(Map.of("type", "string", "enum", List.of("kiko_inventory", "container"),
            "description", "目标潜影盒物品所在位置：kiko_inventory 为麦泽背包内，container 为麦泽半径 4 格内的世界容器方块内（可与搬运容器为同一容器）。")));
        containerShulkerFields.put("shulker_x", integer);
        containerShulkerFields.put("shulker_y", integer);
        containerShulkerFields.put("shulker_z", integer);
        containerShulkerFields.put("shulker_slot", schema(Map.of("type", "integer", "minimum", 0,
            "description", "目标潜影盒在麦泽背包或宿主容器中的槽位编号（可先通过 read_shulker_boxes / get_kiko_inventory / read_container 获取）。")));
        containerShulkerFields.put("items", schema(Map.of("type", "array", "maxItems", KikoContainerOps.MAX_SHULKER_TRANSFER_ITEMS,
            "items", slotItemSchema,
            "description", "要批量搬运的物品、数量与可选来源槽位列表（最多 27 条；container_to_shulker 时 slots 指世界容器槽位，shulker_to_container 时指潜影盒内部 0–26 槽位）。")));
        registry.register("container_shulker_transfer", "容器与潜影盒批量搬运", "无需放下潜影盒也不经过麦泽背包中转，直接在麦泽半径 4 格内的世界容器与潜影盒物品（位于麦泽背包或半径 4 格内的世界容器中）之间批量装箱（container_to_shulker）或卸货（shulker_to_container），每项支持通过 slots 精准指定来源槽位。严格遵循原版潜影盒 27 格上限、禁止潜影盒套娃、锁与战利品判定，并安全防复制。",
            containerShulkerFields, args -> live.run("container_shulker_transfer", args));

        if (role != KikoTools.Role.EXTERNAL_PRIMARY && !externalRestricted) {
            registry.register("kiko_fly_to", "鞘翅飞行",
                "用已穿好的鞘翅飞向同维度的目标，坐标为落地后脚所在的方块。先读 elytra_flight 技能。"
                    + "直接传最终目的地，无固定航程上限。低处受阻时会尝试垂直起飞再转向高处出口，或寻找附近可达的起飞点，入水后会尝试上浮续飞。"
                    + "平地和液面起飞需在快捷栏或副手放置不含爆炸效果的烟花火箭。"
                    + "自动分段规划、避障、恢复航线、按需助推和减速降落。下界和低顶洞穴会沿通道上下绕行，撞顶后尝试恢复。地形危险、耐久或燃料不足时可备降，核对实际落点、消耗和受伤情况。",
                Map.of("dimension", schema(Map.of("type", "string", "description", "当前维度 ID 或空串。")),
                    "x", integer, "y", integer, "z", integer,
                    "max_rockets", schema(Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE,
                        "description", "整趟行程的点火次数上限，包含绕行和重新起飞。0 表示只滑翔，需要足够高度差。"))),
                args -> live.run("kiko_fly_to", args));

            registry.register("consume_item", "进食或饮用",
                "让当前执行体按原版规则吃或喝一份自己持有的物品，无需点击方块。先用 get_kiko_inventory 核对物品、药水种类与槽位。"
                    + "可用快捷栏、主背包或副手。自动等到使用结束，返回使用前后的物品、饥饿值和当前效果。"
                    + "吃饱时普通食物会被拒绝。不可用来投掷喷溅或滞留药水。",
                Map.of("slot", schema(Map.of("type", "integer", "minimum", 0, "maximum", 40,
                        "description", "物品所在的 0 基 slot，背包 0–35 或副手 40，不能用装备栏 36–39。")),
                    "item", schema(Map.of("type", "string", "description",
                        "核对该格的物品注册 ID，如 minecraft:bread、minecraft:potion 或 minecraft:milk_bucket。"))),
                args -> live.run("consume_item", args));

            registry.register("manage_special_slot", "管理装备栏与副手",
                "操作当前执行体自己的四个装备栏和副手。先用 get_kiko_inventory 核对 0 基 slot。"
                    + "put 从指定背包格放入或换装（护甲取一件，副手取整叠），旧物放回背包。take 取回背包。"
                    + "装备必须符合原版槽位规则，不能取下时也不能替换。空间不足会拒绝，物品不会掉落。"
                    + "swap_hands 像按 F 一样交换当前主手与副手，可有一手为空。返回操作前后的特殊槽位和操作后的主手。",
                Map.of("action", schema(Map.of("type", "string", "enum", List.of("put", "take", "swap_hands"))),
                    "slot", schema(Map.of("type", "string", "enum", KikoSpecialSlots.SLOTS,
                        "description", "head 头部、chest 胸部、legs 腿部、feet 脚部、offhand 副手。swap_hands 只能选 offhand。")),
                    "inventory_slot", schema(Map.of("type", "integer", "minimum", -1, "maximum", 35,
                        "description", "put 必填来源格 0–35（含快捷栏 0–8）。take 填目标格 0–35 或 -1 自动收纳。swap_hands 填 -1。"))),
                args -> live.run("manage_special_slot", args));

            var dropFields = new LinkedHashMap<String, JsonObject>();
            dropFields.put("items", schema(Map.of("type", "array", "maxItems", KikoItemDrop.MAX_BATCH_ITEMS,
                "items", slotItemSchema,
                "description", "要从麦泽背包丢出的物品、数量与可选麦泽背包槽位列表（0–35 与副手 40），如 [{\"item\":\"minecraft:magenta_shulker_box\",\"count\":1,\"slots\":[2]}]；传 [] 表示不限槽位按顺序丢出。")));
            dropFields.put("aim_mode", schema(Map.of("type", "string",
                "enum", List.of("current", "angles", "player", "position"),
                "description", "丢出朝向与抛距控制模式：current 保持麦泽当前朝向和俯仰角；angles 直接指定水平偏航角 yaw 与俯仰角 pitch 控制方向与抛距；player 朝向同维度在线玩家并按原版抛物线自动解算俯仰角落在对方脚边；position 朝向目标方块坐标（如漏斗/水道/岩浆）并按原版抛物线自动解算俯仰角。")));
            dropFields.put("toward_player", schema(Map.of("type", "string",
                "description", "aim_mode 为 player 时的同维度在线玩家名（@s 指提问玩家）；其他模式传空串。")));
            dropFields.put("target_x", integer);
            dropFields.put("target_y", integer);
            dropFields.put("target_z", integer);
            dropFields.put("yaw", schema(Map.of("type", "number", "minimum", -180, "maximum", 180,
                "description", "aim_mode 为 angles 时的水平朝向角（-180 到 180：0=南+Z，90=西-X，±180=北-Z，-90=东+X）；其他模式传 0。")));
            dropFields.put("pitch", schema(Map.of("type", "number", "minimum", -90, "maximum", 90,
                "description", "aim_mode 为 angles 时的俯仰角（-90 到 90：+90 垂直朝下丢在脚下约 0 格，+45 约 1.2 格，0 平视约 3.0 格，-30 仰抛最远约 3.6 格，-90 垂直朝天落回脚下）；其他模式传 0。")));
            registry.register("drop_items", "向地面丢出物品", "让麦泽从自身背包（主背包、快捷栏与副手，不脱装备栏）将指定物品以原版实体掉落物方式丢出，严格遵循原版朝向与俯仰角抛投物理：水平朝向（yaw）决定丢出方向，俯仰角（pitch）决定抛投距离。"
                + "支持 4 种模式：position 提交目标落点方块坐标（自动反算 yaw 与 pitch 瞄准方块中心）、player 朝向同维度在线玩家（自动反算 yaw 与 pitch 落在对方脚边）、angles 手动指定 yaw/pitch、current 保持当前朝向。"
                + "【落点物理范围】同高度平地水平落点范围约 0.0~3.6 格（受原版抛投随机散布影响约 ±0.3~0.7 格）；高于麦泽脚底约 1 格时水平约 0~2.7 格、高 2 格时约 0~1.5 格（高于抛点约 1.6 格即高于脚底约 2.9 格以上无法抛达）；向低处抛投时水平范围更远。使用 player/position 模式若落点超范围会直接拦截并回报该高度的实际可抛范围，请先用 kiko_walk_to 靠近后再丢。回执包含实际 yaw/pitch/facing 与落点散布区间 landing_range；单次最多丢出 "
                + KikoItemDrop.MAX_DROP_STACKS + " 组以防卡服。",
                dropFields, args -> live.run("drop_items", args));
        }

        var craftFields = new LinkedHashMap<String, JsonObject>();
        craftFields.put("item", schema(Map.of("type", "string",
            "description", "要合成或切石制作的目标物品注册 ID（如 minecraft:hopper、minecraft:stone_brick_stairs）；若已传 recipe_id 可留空。")));
        craftFields.put("recipe_id", schema(Map.of("type", "string",
            "description", "可选，精确指定服务端配方 ID（如 minecraft:oak_planks 或切石机配方 minecraft:stone_brick_stairs_from_stone_bricks_stonecutting）；留空时自动匹配麦泽背包材料与附近站点（工作台/切石机）可制作且产出率最高的配方。")));
        craftFields.put("times", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoCrafting.MAX_CRAFT_TIMES,
            "description", "执行合成或切石的次数（注意是执行次数而非产物个数，如木棍 1 次产出 4 根、切石机切台阶 1 次产出 2 块；最多 " + KikoCrafting.MAX_CRAFT_TIMES + " 次）。")));
        registry.register("craft_items", "合成或切石制作物品", "让麦泽消耗自身背包（36 格存储 + 副手，不脱装备栏）中的材料，严格按服务端 RecipeManager 真实执行工作台合成（2×2/3×3）或切石机切石（minecraft:stonecutter），并返还容器剩余物（如空桶）。普通消耗型配方自动保护附魔装备与非空容器不被误毁；潜影盒染色、收纳袋染色等保留组件的变形配方（TransmuteRecipe）支持直接对装有物品或带命名的非空潜影盒/收纳袋合成染色，盒内全部物品与自定义名称会完整保留。2×2 配方（含潜影盒/收纳袋染色）可随地徒手合成；3×3 配方要求半径 4 格内有工作台（可用 find_crafting_tables 的 nearest 模式查找）；切石机配方要求半径 4 格内有切石机（可用 find_stonecutters 的 nearest 模式查找并用 kiko_walk_to 靠近；建议先用 lookup_recipes 的 recipe_type=\"stonecutting\" 获取精确 recipe_id）。每次执行前校验背包剩余空间，装不下自动停止不吞物品。",
            craftFields, args -> live.run("craft_items", args));
    }

    private static void registerVillagerActionTools(KikoTools registry, KikoTools.LiveTool live) {
        var tradeVillagerFields = new LinkedHashMap<String, JsonObject>();
        tradeVillagerFields.put("uuid", schema(Map.of("type", "string", "maxLength", 64,
            "description", "目标村民或流浪商人的实体 UUID（可先通过 search_villagers 或 list_nearby_entities 获取）。")));
        tradeVillagerFields.put("offer_index", schema(Map.of("type", "integer", "minimum", -1, "maximum", 64,
            "description", "已解锁交易槽位的 0 基序号（从 search_villagers 或 get_entities_info 的 offer_index 获取）；传 -1 则按下方 result_item / cost_item 自动匹配未断货槽位。")));
        tradeVillagerFields.put("result_item", schema(Map.of("type", "string",
            "description", "offer_index 为 -1 时要买入的产物物品 ID（如 minecraft:emerald、minecraft:enchanted_book）；已指定 offer_index 时可留空或填写以做二次校验。")));
        tradeVillagerFields.put("cost_item", schema(Map.of("type", "string",
            "description", "可选限定的付出物品 ID（如卖出铁锭时填 minecraft:iron_ingot）；空串不限。")));
        tradeVillagerFields.put("times", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoVillagers.MAX_TRADE_TIMES,
            "description", "期望交易次数（1 到 " + KikoVillagers.MAX_TRADE_TIMES + "；遇到断货、材料不足或背包满时自动停在最大可成交次数）。")));
        tradeVillagerFields.put("auto_walk", schema(Map.of("type", "boolean",
            "description", "若当前距离超过 4 格，是否自动 A* 寻路走到该村民身旁再开始交易。")));
        registry.register("trade_with_villager", "与村民或流浪商人交易",
            "让当前执行体与同维度的村民或流浪商人执行真实原版交易：若对方已处于 merchant.isTrading() 状态则拒绝抢占，麦泽交易期间同样全程占用 merchant.isTrading() 状态并在结束或取消时自动释放（确保村民后续正常去工作站点补货）。"
                + "完整复用原版声望/治愈打折/供需涨价/村庄英雄售价计算、交易库存扣减（uses/max_uses）、村民职业经验升级与解锁后续锁定交易、原版交易经验球掉落及珍贵附魔/命名物品防误卖保护。",
            tradeVillagerFields, args -> live.run("trade_with_villager", args));

        var cycleEnchantItemProps = new LinkedHashMap<String, Object>();
        cycleEnchantItemProps.put("id", Map.of("type", "string", "description", "附魔注册 ID，如 minecraft:mending。"));
        cycleEnchantItemProps.put("min_level", Map.of("type", "integer", "minimum", 0, "maximum", 10,
            "description", "最低附魔等级（1 表示任意等级，5 表示至少 V 级）。"));
        cycleEnchantItemProps.put("max_level", Map.of("type", "integer", "minimum", 0, "maximum", 10,
            "description", "最高附魔等级（0 表示不限上限）。"));
        var cycleExprProps = new LinkedHashMap<String, Object>();
        cycleExprProps.put("direction", Map.of("type", "string", "enum", List.of("buy", "sell"),
            "description", "buy 表示麦泽向村民买入 item（村民出售）；sell 表示麦泽向村民卖出 item（村民收购）。"));
        cycleExprProps.put("item", Map.of("type", "string",
            "description", "目标商品注册 ID，如 minecraft:enchanted_book、minecraft:diamond_sword、minecraft:iron_ingot。"));
        cycleExprProps.put("min_count", Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "单次商品数量下限（0 不限）。"));
        cycleExprProps.put("max_count", Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "单次商品数量上限（0 不限）。"));
        cycleExprProps.put("payment_item", Map.of("type", "string",
            "description", "可选另一侧交换物 ID（如 minecraft:emerald，空串不限）。"));
        cycleExprProps.put("min_price", Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "预期价格下限（0 不限）。"));
        cycleExprProps.put("max_price", Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "预期价格上限（0 不限；buy 时指支付绿宝石/货币上限，sell 时指卖出材料数量上限）。"));
        cycleExprProps.put("use_base_price", Map.of("type", "boolean",
            "description", "true 按未打折基础原价判断价格范围，false 按麦泽当前实际成交价判断。"));
        cycleExprProps.put("max_tier", Map.of("type", "integer", "minimum", 0, "maximum", 5,
            "description", "允许出现在村民的第几级交易槽（1–5；传 1 表示必须出现在第 1 级新手槽位可直接购买，传 0 表示 1–5 级任意槽位均可，刷出后升级会自动锁定该透视交易）。"));
        cycleExprProps.put("enchantments", Map.of("type", "array", "maxItems", 8,
            "items", Map.of("type", "object", "properties", cycleEnchantItemProps,
                "required", cycleEnchantItemProps.keySet(), "additionalProperties", false),
            "description", "期望附魔列表（传 [] 不限附魔）。"));
        cycleExprProps.put("potion", Map.of("type", "string",
            "description", "可选药水 ID（如药水箭 minecraft:strong_healing，空串不限）。"));
        cycleExprProps.put("suspicious_stew_effect", Map.of("type", "string",
            "description", "可选迷之炖菜效果 ID（如 minecraft:saturation，空串不限）。"));
        var cycleVillagerFields = new LinkedHashMap<String, JsonObject>();
        cycleVillagerFields.put("uuid", schema(Map.of("type", "string", "maxLength", 64,
            "description", "未交易过的目标村民 UUID。")));
        cycleVillagerFields.put("expressions", schema(Map.of("type", "array", "maxItems", KikoVillagers.MAX_EXPRESSIONS,
            "items", Map.of("type", "object", "properties", cycleExprProps,
                "required", cycleExprProps.keySet(), "additionalProperties", false),
            "description", "单个或多个期望交易项表达式列表（最多 " + KikoVillagers.MAX_EXPRESSIONS + " 项；传 [] 表示手动刷新 1 次全部 1–5 级交易）。")));
        cycleVillagerFields.put("match_mode", schema(Map.of("type", "string", "enum", List.of("any", "all"),
            "description", "any 满足任意一条表达式即停手；all 同一个村民的 1–5 级交易同时满足全部表达式才停手。")));
        cycleVillagerFields.put("max_attempts", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoVillagers.MAX_CYCLE_ATTEMPTS,
            "description", "最大连续刷新次数上限（1 到 " + KikoVillagers.MAX_CYCLE_ATTEMPTS + "）。")));
        cycleVillagerFields.put("auto_walk", schema(Map.of("type", "boolean",
            "description", "超出 4 格交互半径时是否自动 A* 寻路走到该村民身旁再开始刷新。")));
        registry.register("cycle_villager_trades", "刷新未交易村民交易项",
            "对尚未交易过的村民（等级 1 且经验 0），像 Visible Traders + Trade Cycling 一样透视并连续刷新其 1–5 级全部交易项（刷出后后续升级会严格解锁所透视的交易）。"
                + "传入 expressions 时会先严格校验每条表达式（物品、附魔池与等级、药水、群系限制及可能的价格上下界）是否在该村民职业的真实交易表范围内，不可能刷出时立即报错；校验通过后连续刷新直至命中或达到 max_attempts 上限。",
            cycleVillagerFields, args -> live.run("cycle_villager_trades", args));
    }

    private static void registerNavigationAndBlockTools(KikoTools registry, KikoTools.LiveTool live,
                                                        KikoTools.Role role, String selfPlayerName,
                                                        boolean externalRestricted, JsonObject integer,
                                                        Map<String, Object> slotItemSchema) {
        var walkWaypointProps = new LinkedHashMap<String, Object>();
        walkWaypointProps.put("x", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        walkWaypointProps.put("y", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        walkWaypointProps.put("z", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
        walkWaypointProps.put("range", Map.of("type", "integer", "minimum", -1, "maximum", KikoNavigator.MAX_RANGE,
            "description", "该节点的抵达容差半径（0–16 格；传 -1 表示沿用外层 range）。中间途经拐点建议传 0 或 1，终点容器/工作台附近传 1–3。"));
        var walkFields = new LinkedHashMap<String, JsonObject>();
        walkFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指麦泽当前所在维度。")));
        walkFields.put("x", integer);
        walkFields.put("y", integer);
        walkFields.put("z", integer);
        walkFields.put("range", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoNavigator.MAX_RANGE,
            "description", "抵达容差半径（格，0–16）。0 表示走到精确方块；1–3 适合走到箱子、木桶、潜影盒或玩家附近（如配合 take_from_container 使用）。")));
        walkFields.put("waypoints", schema(Map.of("type", "array", "maxItems", KikoNavigator.MAX_ROUTE_STOPS,
            "items", Map.of("type", "object", "properties", walkWaypointProps,
                "required", walkWaypointProps.keySet(), "additionalProperties", false),
            "description", "可选按顺序依次经过的多节点路线列表（最多 " + KikoNavigator.MAX_ROUTE_STOPS
                + " 个节点）。单目标寻路传 [] 并填写外层 x、y、z、range；若需按指定路线依次经过多个途经点/巡检点，将全部节点按先后顺序填入 waypoints（此时外层 x、y、z 填 0 即可，会被忽略）。")));
        registry.register("kiko_walk_to", "自动寻路前往目标", "让当前执行体使用后台异步 A* 自动寻路步行前往当前维度单个目标坐标，或按顺序连续经过 waypoints 中的多个节点（不破坏也不放置方块）：支持避障、上下台阶、跑酷跳沟（跨越 1–3 格空隙或跳上 1 格）、安全下落（至多 3 格或落水）、避开岩浆/火/仙人掌/深坑与敌对生物、自动开关木门与栅栏门、渡水与攀爬梯子、跨节点后台预拼接不间断过弯、长距离无缝分段，以及卡住重算和中途打断。",
            walkFields, args -> live.run("kiko_walk_to", args));

        if (role != KikoTools.Role.EXTERNAL_PRIMARY && !externalRestricted) {
            var interactPosProps = new LinkedHashMap<String, Object>();
            interactPosProps.put("x", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
            interactPosProps.put("y", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
            interactPosProps.put("z", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE));
            var interactPositionsArray = schema(Map.of(
                "type", "array",
                "maxItems", KikoBlockInteract.MAX_TARGETS,
                "items", Map.of("type", "object", "properties", interactPosProps,
                    "required", interactPosProps.keySet(), "additionalProperties", false),
                "description", "target_mode 为 list 时的目标方块坐标列表（1 到 " + KikoBlockInteract.MAX_TARGETS
                    + " 个，单方块传 1 项如 [{\"x\":10,\"y\":64,\"z\":20}]，按列表顺序逐个执行）；target_mode 为 box 时传 []。"
            ));
            var interactFields = new LinkedHashMap<String, JsonObject>();
            interactFields.put("dimension", schema(Map.of("type", "string",
                "description", "目标维度 ID，如 minecraft:overworld，空串默认当前执行体所在维度（须与当前维度一致）。")));
            interactFields.put("target_mode", schema(Map.of("type", "string", "enum", List.of("list", "box"),
                "description", "目标范围模式：list 按 positions 列表逐个交互；box 对 (x1,y1,z1) 到 (x2,y2,z2) 闭区间矩形范围内全部方块交互（最多 "
                    + KikoBlockInteract.MAX_TARGETS + " 格）。")));
            interactFields.put("positions", interactPositionsArray);
            interactFields.put("x1", integer);
            interactFields.put("y1", integer);
            interactFields.put("z1", integer);
            interactFields.put("x2", integer);
            interactFields.put("y2", integer);
            interactFields.put("z2", integer);
            interactFields.put("face", schema(Map.of("type", "string",
                "enum", List.of("auto", "up", "down", "north", "south", "east", "west"),
                "description", "点击的方块面：auto 自动根据执行体相对方块的方位点击朝向自己的面（如站在西侧就点西面、站在上方就点顶面）；也可明确指定六个面之一。")));
            interactFields.put("hand_mode", schema(Map.of("type", "string", "enum", List.of("item", "slot"),
                "description", "手持物品方式：item 按物品类型自动选择快捷栏格子，用光后自动切换同类物品并可从主背包（9–35 格）调入快捷栏（item 传 \"\" 或 minecraft:air 表示空手）；slot 始终固定使用 hotbar_slot 指定的快捷栏格子（0–8）不切换不补充。")));
            interactFields.put("item", schema(Map.of("type", "string",
                "description", "hand_mode 为 item 时的物品注册 ID（如 minecraft:water_bucket、minecraft:diamond_pickaxe、minecraft:oak_planks；空串 \"\" 或 minecraft:air 表示空手）；hand_mode 为 slot 时传 \"\"。")));
            interactFields.put("hotbar_slot", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoBlockInteract.HOTBAR_SIZE - 1,
                "description", "hand_mode 为 slot 时固定使用的快捷栏槽位（0–8，0 基）；hand_mode 为 item 时传 0。")));
            interactFields.put("button", schema(Map.of("type", "string", "enum", List.of("left", "right"),
                "description", "鼠标按键：left 左键（敲击/挖掘破坏方块）；right 右键（使用物品/放置方块/水桶含水/耕地/去皮/拨动拉杆按钮/骨粉催熟等）。")));
            interactFields.put("press_mode", schema(Map.of("type", "string", "enum", List.of("click", "hold"),
                "description", "按键方式：click 点按（按 interval_ticks 间隔点击 clicks 次）；hold 长按住（按住 hold_ticks 游戏刻；左键持续挖掘破坏，右键持续使用物品或每 4 刻连点）。")));
            interactFields.put("clicks", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoBlockInteract.MAX_CLICKS,
                "description", "press_mode 为 click 时的点击次数：stop_on 为 none 时须 >= 1；stop_on 为 state_change/block_change 时可传 0 表示持续点击直到变化（单方块上限 "
                    + KikoBlockInteract.MAX_UNTIL_CLICKS_PER_BLOCK + " 次），或传正整数作为最大次数上限；press_mode 为 hold 时传 0。")));
            interactFields.put("interval_ticks", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoBlockInteract.MAX_INTERVAL_TICKS,
                "description", "press_mode 为 click 时两次点击间隔的游戏刻（20 刻 = 1 秒，0 按 1 刻处理）；press_mode 为 hold 时传 0。")));
            interactFields.put("hold_ticks", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoBlockInteract.MAX_HOLD_TICKS,
                "description", "press_mode 为 hold 时的按住时长（游戏刻，20 刻 = 1 秒）：stop_on 为 none 时须 >= 1；stop_on 为 state_change/block_change 时可传 0 表示一直按住直到方块状态/类型变化（单方块上限 "
                    + KikoBlockInteract.MAX_UNTIL_TICKS_PER_BLOCK + " 刻），或传正整数作为最大按住时长上限；press_mode 为 click 时传 0。")));
            interactFields.put("stop_on", schema(Map.of("type", "string", "enum", List.of("none", "state_change", "block_change"),
                "description", "单方块结束条件：none 完整执行设定次数/时长；state_change 一旦该方块任意状态属性变化（如楼梯从不含水变为含水、拉杆拨动、作物成长）或方块类型变化立即进入下一个方块；block_change 一旦该方块类型变更（如草方块变为空气、原木变去皮原木）立即进入下一个方块；未变化前会持续交互。")));
            interactFields.put("sneak", schema(Map.of("type", "boolean",
                "description", "交互时是否按住潜行（Shift）。对箱子、漏斗、活板门、工作台等可打开方块放置方块或倒水含水时传 true，普通交互传 false。")));
            registry.register("interact_blocks", "与世界方块交互",
                "让当前执行体手持指定物品/空手或固定快捷栏格子，对当前维度的单个、列表或矩形范围内的方块（固定 4 格交互距离，超出距离时自动后台 A* 寻路靠近后再操作）执行左键或右键的点按/长按交互。一次调用即可自动完成寻路与多方块连续交互：支持按物品类型自动选格、用完自动切换并从主背包（9–35 格）调入快捷栏；支持自动选面或指定面；支持按方块状态变更（state_change）或方块类型变更（block_change）自动切下一个方块，未变化则持续交互至满足或达上限。",
                interactFields, args -> live.run("interact_blocks", args));
        }

        if (role == KikoTools.Role.WORKER) {
            var handoverItemsField = schema(Map.of("type", "array", "maxItems", KikoContainerOps.MAX_BATCH_ITEMS,
                "items", slotItemSchema,
                "description", "要交接给主麦泽（Kiko）的物品、数量与可选来源槽位列表；传空数组 [] 表示把分身背包与副手中的全部物品一次性移交给主麦泽。"));
            registry.register("handover_to_kiko", "向主麦泽交接物品",
                "将工作分身（" + selfPlayerName + "）背包中的物品直接移交给同维度 4 格内的主麦泽（Kiko）存储背包（不放入主麦泽护甲栏）。传 {\"items\":[]} 可一键交接身上全部物品；若距离超过 4 格请先用 kiko_walk_to 走到主麦泽身边。",
                Map.of("items", handoverItemsField), args -> live.run("handover_to_kiko", args));
        }

        if (role == KikoTools.Role.PRIMARY) {
            registry.register("execute_command", "执行游戏命令", "按当前玩家的明确要求和游戏权限执行一条 Minecraft 命令。feedback 是游戏反馈，results 是各分支回报的 success 和 value。空数组表示没有对应回报，truncated 表示回执被截短。",
                Map.of("command", schema(Map.of("type", "string", "maxLength", 2048))), args -> live.run("execute_command", args));
        }
    }
}
