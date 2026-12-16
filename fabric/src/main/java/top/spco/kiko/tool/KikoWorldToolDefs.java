package top.spco.kiko.tool;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.world.KikoBlockData;
import top.spco.kiko.world.KikoEntities;
import top.spco.kiko.world.KikoRecipes;
import top.spco.kiko.world.KikoSeedSearch;
import top.spco.kiko.world.KikoVillagers;
import top.spco.kiko.world.KikoWarehouses;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static top.spco.kiko.tool.KikoTools.error;
import static top.spco.kiko.tool.KikoTools.schema;

/**
 * 世界只读查询、区域扫描、种子数学定位与服务端配方工具定义注册器。
 */
final class KikoWorldToolDefs {
    private record Owner(String name, String uuid) {}
    private record Placement(String id, String name, String dimension, List<Integer> position, Owner owner) {}

    private KikoWorldToolDefs() {}

    static void schematicDefaults(String name, JsonObject input) {
        if (!name.equals("read_schematic_entities") && !name.equals("compare_schematic")) return;
        if (!input.has("axis")) input.addProperty("axis", "y");
        if (!input.has("layers")) input.add("layers", new JsonArray());
        if (!input.has("offset")) input.addProperty("offset", 0);
        if (!input.has("limit")) input.addProperty("limit", 32);
        if (name.equals("compare_schematic")) {
            if (!input.has("mode")) input.addProperty("mode", "strict");
            if (!input.has("position_tolerance")) input.addProperty("position_tolerance", 0.1);
            if (!input.has("rotation_tolerance")) input.addProperty("rotation_tolerance", 5);
            if (!input.has("filter_errors")) input.add("filter_errors", new JsonArray());
        } else if (!input.has("filter_types")) input.add("filter_types", new JsonArray());
    }

    static void register(KikoTools registry, KikoTools.LiveTool live, String selfPlayerName,
                         JsonObject nameSchema, JsonObject integer) {
        if (live == null) return;

        registry.register("find_schematics", "查找共享投影", "按名称、文件名或放置 UUID 查 Syncmatica 图纸，返回放置 ID、名称、维度、原点和共享者 owner（玩家名、UUID，未知时为 null）。空字符串列出全部，首次 offset 为 0。",
            Map.of("query", schema(Map.of("type", "string")), "offset", schema(Map.of("type", "integer", "minimum", 0))), args -> {
                JsonObject document = OpenAi.JSON.toJsonTree(live.run("syncmatica_placements", new JsonObject())).getAsJsonObject();
                return findPlacements(document, args.get("query").getAsString(), args.get("offset").getAsInt());
            });
        var placementFields = Map.of("placement_id", schema(Map.of("type", "string", "maxLength", 36)));
        registry.register("get_schematic_info", "读取投影详情",
            "用 find_schematics 返回的放置 UUID 查旋转、镜像、图纸方块和实体总数、原始尺寸 size、放置后的世界范围 world_bounds、非空气方块范围 occupied_bounds 和子区域名称及数量。坐标和尺寸按 [X,Y,Z]，范围含两端，无需加载现场区块。",
            placementFields, args -> live.run("get_schematic_info", args));
        registry.register("get_missing_materials", "统计投影缺少材料", "用 find_schematics 返回的放置 UUID 查询现场尚未摆对的方块。结果是按物品注册 ID 汇总的数量，例如 {\"minecraft:stone\":12}。",
            placementFields, args -> live.run("get_missing_materials", args));
        registry.register("get_player_info", "查询玩家信息", "查询在线玩家的维度、坐标、朝向（yaw/pitch/facing）、着地与鞘翅滑翔状态、游戏模式、生命、饱食、经验等级和主手物品。name 传玩家名，空串或 @s 指提问者。",
            Map.of("name", schema(Map.of("type", "string"))), args -> live.run("get_player_info", args));
        registry.register("get_player_inventory", "查看玩家背包", "直接读取在线玩家的快捷栏、主背包、装备和副手，返回每个非空格的 0 基数字槽位（slot，可直接用于存取/交接/丢出工具）、物品 ID、数量、自定义名称、附魔/附魔书、药水、耐久、潜影盒内物品汇总，以及按物品 ID 的总汇总。查询提问玩家传空串或 @s，查询其他玩家传玩家名；查看麦泽（Kiko）自身背包请用 get_kiko_inventory。",
            Map.of("name", schema(Map.of("type", "string"))), args -> live.run("get_player_inventory", args));
        registry.register("get_kiko_inventory", "查看自身背包",
            "直接读取当前执行体（" + selfPlayerName + "）自己的快捷栏、主背包、装备和副手，返回每个非空格的 0 基数字槽位（slot，可直接用于存取/交接/丢出工具）、物品 ID、数量、自定义名称、附魔/附魔书、药水、耐久、潜影盒内物品汇总及总汇总（不是提问玩家的背包）。",
            Map.of(), args -> live.run("get_player_inventory", schema(Map.of("name", selfPlayerName))));
        registry.register("get_world_info", "查询世界信息", "查询维度、时间、天气、难度、世界出生点及全服在线名单。dimension 传维度 ID，空串指提问所在维度。",
            Map.of("dimension", schema(Map.of("type", "string"))), args -> live.run("get_world_info", args));

        var readBlocksFields = new LinkedHashMap<String, JsonObject>();
        readBlocksFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指提问所在维度。")));
        readBlocksFields.put("x1", integer);
        readBlocksFields.put("y1", integer);
        readBlocksFields.put("z1", integer);
        readBlocksFields.put("x2", integer);
        readBlocksFields.put("y2", integer);
        readBlocksFields.put("z2", integer);
        readBlocksFields.put("filter_mode", schema(Map.of("type", "string", "enum", List.of("none", "include", "exclude"),
            "description", "过滤模式：none 不过滤，include 只获取 blocks 中的方块，exclude 排除 blocks 中的方块。")));
        readBlocksFields.put("blocks", schema(Map.of("type", "array", "items", Map.of("type", "string"),
            "description", "用于过滤的方块注册 ID 列表，如 [\"minecraft:chest\"]；filter_mode 为 none 时传 []。")));
        readBlocksFields.put("format", schema(Map.of("type", "string", "enum", List.of("map", "grid"),
            "description", "返回格式：map 返回方块编号表 palette 与 坐标->编号 的映射；grid 返回按 Y 分层的三维空间字符图和图例。")));
        registry.register("read_blocks", "读取世界方块", "读取指定立方体范围 (x1,y1,z1) 到 (x2,y2,z2) 内已加载区块的方块类型（不含方块状态和实体数据，minecraft: 命名空间前缀会省略），坐标顺序不限。"
            + "支持按方块 ID 列表过滤（include/exclude），支持返回编号映射（map）或三维字符图（grid）。",
            readBlocksFields, args -> live.run("read_blocks", args));
        var schematicBlocks = new LinkedHashMap<>(placementFields);
        schematicBlocks.putAll(readBlocksFields);
        schematicBlocks.remove("dimension");
        registry.register("read_schematic_blocks", "读取投影方块布局",
            "读取共享投影的方块布局。placement_id 来自 find_schematics，用 get_schematic_info 的世界坐标选区（含两端，最多 32768 格）。"
            + "支持 map、按 Y 分层的 grid 及方块过滤。未覆盖位置在 map 省略，grid 用 ? 表示。查方块状态和容器用 read_schematic_block_data。",
            schematicBlocks, args -> live.run("read_schematic_blocks", args));

        var posEntryProps = new LinkedHashMap<String, Object>();
        posEntryProps.put("x", integer);
        posEntryProps.put("y", integer);
        posEntryProps.put("z", integer);
        var readBlockDataFields = new LinkedHashMap<String, JsonObject>();
        readBlockDataFields.put("dimension", schema(Map.of("type", "string",
            "description", "维度 ID，如 minecraft:overworld，空串指提问所在维度。")));
        readBlockDataFields.put("mode", schema(Map.of("type", "string", "enum", List.of("positions", "region"),
            "description", "查询模式：positions 按 positions 列表批量读取指定坐标；region 按 (x1,y1,z1)-(x2,y2,z2) 区域批量扫描。")));
        readBlockDataFields.put("positions", schema(Map.of("type", "array", "maxItems", KikoBlockData.MAX_POSITIONS,
            "items", Map.of("type", "object", "properties", posEntryProps, "required", posEntryProps.keySet(), "additionalProperties", false),
            "description", "mode 为 positions 时的方块坐标列表（最多 64 个）；region 模式传 []。")));
        readBlockDataFields.put("x1", integer);
        readBlockDataFields.put("y1", integer);
        readBlockDataFields.put("z1", integer);
        readBlockDataFields.put("x2", integer);
        readBlockDataFields.put("y2", integer);
        readBlockDataFields.put("z2", integer);
        readBlockDataFields.put("only_block_entities", schema(Map.of("type", "boolean",
            "description", "mode 为 region 时：true 仅扫描带方块实体的方块（单轴最大 128 格，读整片区域告示牌/熔炉/讲台极快）；false 扫描非空气方块状态（单次最多 32768 格，适合查红石/中继器/作物/门）；positions 模式传 false。")));
        readBlockDataFields.put("filter_blocks", schema(Map.of("type", "array", "maxItems", KikoBlockData.MAX_FILTER_BLOCKS,
            "items", Map.of("type", "string"),
            "description", "可选方块注册 ID 过滤列表，如 [\"minecraft:oak_wall_sign\", \"minecraft:repeater\"]；空数组 [] 不过滤。")));
        readBlockDataFields.put("limit", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoBlockData.MAX_LIMIT,
            "description", "最多返回的方块明细条数（1 到 150）。")));
        registry.register("read_block_data", "批量读取方块数据",
            "【优先使用专用工具】如果有针对特定方块的专用工具，必须优先使用专用工具，不要使用本通用工具：查地形/方块分布用 read_blocks；读箱子/大箱子/木桶/潜影盒库存用 read_container / read_containers / read_warehouse；读潜影盒物品内容用 read_shulker_boxes。"
                + "本工具仅用于批量读取方块状态属性（如朝向、红石信号、中继器延迟、开关、含水、作物生长阶段）及其他方块实体数据（如告示牌正反面文字/颜色/发光/涂蜡、讲台书页、熔炉/漏斗/发射器/合成器/酿造台、刷怪笼、信标、蜂箱、唱片机、营火、饰纹陶罐、雕纹书架、旗帜、比较器输出信号等）。",
            readBlockDataFields, args -> live.run("read_block_data", args));
        var schematicData = new LinkedHashMap<>(placementFields);
        schematicData.putAll(readBlockDataFields);
        schematicData.remove("dimension");
        registry.register("read_schematic_block_data", "读取投影方块状态与方块实体",
            "按共享投影放置 UUID 和放置后的世界坐标查图纸目标状态、告示牌、讲台、箱子、漏斗、潜影盒等方块实体，含容器逐槽物品和汇总。"
            + "positions 模式下区域坐标填 0。仅反映图纸保存的数据，库存缺失或记录为空均不能证明原建筑库存为空。查现场请用世界工具。",
            schematicData, args -> live.run("read_schematic_block_data", args));

        var layerFields = new LinkedHashMap<>(placementFields);
        layerFields.put("axis", schema(Map.of("type", "string", "enum", List.of("x", "y", "z"),
            "description", "沿放置后的世界轴切层，默认 y（自下向上）。")));
        layerFields.put("layers", schema(Map.of("type", "array", "maxItems", 1024,
            "items", Map.of("type", "integer", "minimum", 0),
            "description", "从 world_bounds.min 对应轴开始编号。[] 全部，[0] 第一层，[0,1,2,3,4] 前五层，允许不连续。")));
        layerFields.put("offset", schema(Map.of("type", "integer", "minimum", 0, "description", "首次为 0，翻页用 next_offset。")));
        layerFields.put("limit", schema(Map.of("type", "integer", "minimum", 1, "maximum", 64, "description", "每页明细数，默认 32。")));
        var entities = new LinkedHashMap<>(layerFields);
        entities.put("filter_types", schema(Map.of("type", "array", "items", Map.of("type", "string"),
            "description", "实体 ID 列表，[] 全部。")));
        registry.register("read_schematic_entities", "读取投影实体",
            "按共享投影放置 UUID 读取图纸保存的实体类型、变换后的精确世界坐标、朝向、子区域与部分属性。按实体位置向下取整选层。无需加载区块，没记录不代表原建筑没有实体。",
            entities, args -> live.run("read_schematic_entities", args));
        var comparison = new LinkedHashMap<>(layerFields);
        comparison.put("mode", schema(Map.of("type", "string", "enum", List.of("strict", "construction"),
            "description", "默认 strict 检查全部方块状态。construction 忽略部分动态状态，如红石信号、点亮和生长阶段。")));
        comparison.put("position_tolerance", schema(Map.of("type", "number", "minimum", 0, "maximum", 4,
            "description", "实体位置容差，单位格，默认 0.1。")));
        comparison.put("rotation_tolerance", schema(Map.of("type", "number", "minimum", 0, "maximum", 180,
            "description", "实体角度容差，单位度，默认 5。")));
        comparison.put("filter_errors", schema(Map.of("type", "array", "description", "只筛选差异明细，[] 全部。",
            "items", Map.of("type", "string", "enum", List.of("missing_block", "extra_block", "wrong_block", "wrong_state",
                "wrong_block_entity", "wrong_inventory", "missing_entity", "extra_entity", "wrong_entity_type",
                "wrong_entity_position", "wrong_entity_rotation", "wrong_entity_data")))));
        registry.register("compare_schematic", "比对投影与现场",
            "按放置 UUID 和层号比对已加载现场的方块、状态、方块实体、容器逐槽内容、实体类型、位置和朝向。最多 100 万格（含空气）。"
            + "error_counts 统计选区所有已确认差异，differences 含坐标及预期与实际值。必须说明 unverified_counts 中未加载或数据不足等无法核实的部分。",
            comparison, args -> live.run("compare_schematic", args));

        registry.register("list_fake_players", "查询在线假人", "列出在线的 Carpet 假人及其当前维度和坐标。", Map.of(),
            args -> live.run("list_fake_players", args));

        var nearbyEntitiesFields = new LinkedHashMap<String, JsonObject>();
        nearbyEntitiesFields.put("center", schema(Map.of("type", "string", "enum", List.of("kiko", "player", "coords"),
            "description", "搜索中心类型：kiko 以麦泽当前位置为中心（不含麦泽自身）；player 以指定在线玩家为中心（不含该玩家自身）；coords 以指定坐标为中心。")));
        nearbyEntitiesFields.put("player", schema(Map.of("type", "string",
            "description", "center 为 player 时的在线玩家名（空串或 @s 指提问玩家）；其他情况传空串。")));
        nearbyEntitiesFields.put("dimension", schema(Map.of("type", "string",
            "description", "center 为 coords 时的维度 ID（如 minecraft:overworld，空串指提问所在维度）；其他情况传空串。")));
        nearbyEntitiesFields.put("x", integer);
        nearbyEntitiesFields.put("y", integer);
        nearbyEntitiesFields.put("z", integer);
        nearbyEntitiesFields.put("radius", schema(Map.of("type", "number", "minimum", 1, "maximum", KikoEntities.MAX_RADIUS,
            "description", "球形搜索半径（格，1 到 128）。")));
        nearbyEntitiesFields.put("filter_ids", schema(Map.of("type", "array", "maxItems", KikoEntities.MAX_FILTER_IDS,
            "items", Map.of("type", "string"),
            "description", "可选的实体类型注册 ID 过滤列表，如 [\"minecraft:villager\", \"minecraft:item\"]；空数组 [] 表示不过滤，返回全部类型实体。")));
        nearbyEntitiesFields.put("limit", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoEntities.MAX_LIST_LIMIT,
            "description", "最多返回的实体明细条数（1 到 150，按距离从近到远排序；type_counts 始终统计全部命中数量）。")));
        registry.register("list_nearby_entities", "扫描周围实体", "按球形半径获取指定中心周围已加载区块内的实体列表，返回每个实体的 uuid、实体注册 id、坐标与距离，以及按类型汇总的 type_counts。配合 get_entities_info 可按 uuid 批量读取详细属性（如村民交易、掉落物、装备、血量、矿车库存等）。",
            nearbyEntitiesFields, args -> live.run("list_nearby_entities", args));

        var entitiesInfoFields = new LinkedHashMap<String, JsonObject>();
        entitiesInfoFields.put("dimension", schema(Map.of("type", "string",
            "description", "维度 ID（如 minecraft:overworld）；传空串时会自动在当前维度及全部已加载维度中按 UUID 查找。")));
        entitiesInfoFields.put("uuids", schema(Map.of("type", "array", "maxItems", KikoEntities.MAX_BATCH_UUIDS,
            "items", Map.of("type", "string", "maxLength", 64),
            "description", "要批量查询的实体 UUID 列表（最多 50 个，可来自 list_nearby_entities）。")));
        registry.register("get_entities_info", "批量查询实体详情", "按实体 UUID 列表批量读取已加载实体的详细信息：包含位置、朝向、状态标记、血量/护甲/装备/药水效果、掉落物内容（含盒内物品与附魔）、村民职业/等级与交易表（含未交易村民的 2–5 级后续透视交易项）、流浪商人交易、马匹速度与跳跃力、驯服与主人、容器矿车/运输船库存、展示框物品、TNT 引信等。",
            entitiesInfoFields, args -> live.run("get_entities_info", args));

        registerVillagerSearch(registry, live, integer);
        registerSeedSearchTools(registry, live, integer);
        registerContainerAndRecipeReads(registry, live, nameSchema, integer);
    }

    private static void registerVillagerSearch(KikoTools registry, KikoTools.LiveTool live, JsonObject integer) {
        var enchantFilterItemProps = new LinkedHashMap<String, Object>();
        enchantFilterItemProps.put("id", Map.of("type", "string",
            "description", "附魔注册 ID，如 minecraft:mending、minecraft:unbreaking、minecraft:sharpness。"));
        enchantFilterItemProps.put("min_level", Map.of("type", "integer", "minimum", 0, "maximum", 10,
            "description", "最低附魔等级（传 1 表示任意等级均可，传 5 表示至少 V 级）。"));
        enchantFilterItemProps.put("max_level", Map.of("type", "integer", "minimum", 0, "maximum", 10,
            "description", "最高附魔等级（传 0 表示不限制上限）。"));
        JsonObject enchantFilterArray = schema(Map.of("type", "array", "maxItems", 8,
            "items", Map.of("type", "object", "properties", enchantFilterItemProps,
                "required", enchantFilterItemProps.keySet(), "additionalProperties", false),
            "description", "可选附魔筛选列表；传 [] 表示不筛选附魔（如查所有卖钻石剑的交易项时传 []）。"));

        var searchVillagersFields = new LinkedHashMap<String, JsonObject>();
        searchVillagersFields.put("area_mode", schema(Map.of("type", "string", "enum", List.of("box", "radius"),
            "description", "搜索范围模式：box 按 (x1,y1,z1)-(x2,y2,z2) 立方体区域搜索（单轴最大 " + KikoVillagers.MAX_BOX_AXIS + " 格）；radius 按球形半径搜索。")));
        searchVillagersFields.put("dimension", schema(Map.of("type", "string",
            "description", "维度 ID，如 minecraft:overworld，空串默认当前所在维度。")));
        searchVillagersFields.put("center", schema(Map.of("type", "string", "enum", List.of("kiko", "player", "coords"),
            "description", "area_mode 为 radius 时的中心类型（coords 时中心填在 x1,y1,z1）；box 模式传 kiko。")));
        searchVillagersFields.put("player", schema(Map.of("type", "string",
            "description", "center 为 player 时的在线玩家名（空串或 @s 指提问玩家）；其他模式传空串。")));
        searchVillagersFields.put("radius", schema(Map.of("type", "number", "minimum", 1, "maximum", KikoVillagers.MAX_RADIUS,
            "description", "area_mode 为 radius 时的搜索半径（1 到 128 格）；box 模式传 1。")));
        searchVillagersFields.put("x1", integer);
        searchVillagersFields.put("y1", integer);
        searchVillagersFields.put("z1", integer);
        searchVillagersFields.put("x2", integer);
        searchVillagersFields.put("y2", integer);
        searchVillagersFields.put("z2", integer);
        searchVillagersFields.put("profession", schema(Map.of("type", "string",
            "description", "可选限定村民职业 ID（如 minecraft:librarian、minecraft:farmer）；传空串不限职业。")));
        searchVillagersFields.put("include_wandering_traders", schema(Map.of("type", "boolean",
            "description", "是否同时包含流浪商人。")));
        searchVillagersFields.put("trade_filter", schema(Map.of("type", "string", "enum", List.of("none", "buy", "sell"),
            "description", "筛选模式：none 列出区域内全部村民信息及完整交易表；buy 筛选麦泽向村民买入某商品（即村民出售 item，如买入经验修补附魔书或买入钻石剑）；sell 筛选麦泽向村民卖出某商品（即村民收购 item，如卖出 iron_ingot 换绿宝石）。")));
        searchVillagersFields.put("item", schema(Map.of("type", "string",
            "description", "trade_filter 为 buy/sell 时的目标商品注册 ID（如 minecraft:iron_ingot、minecraft:enchanted_book、minecraft:diamond_sword）；trade_filter 为 none 时传空串。")));
        searchVillagersFields.put("min_count", schema(Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "可选最小单次商品数量（0 表示不限）。")));
        searchVillagersFields.put("max_count", schema(Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "可选最大单次商品数量（0 表示不限）。")));
        searchVillagersFields.put("payment_item", schema(Map.of("type", "string",
            "description", "可选限定另一侧交换物 ID（如 minecraft:emerald）；空串表示不限。")));
        searchVillagersFields.put("min_price", schema(Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "可选最低价格数量（0 表示不限）。")));
        searchVillagersFields.put("max_price", schema(Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "可选最高价格数量（0 表示不限；buy 时指支付货币数上限，sell 时指所需卖出物品数上限）。")));
        searchVillagersFields.put("use_base_price", schema(Map.of("type", "boolean",
            "description", "true 按村民未打折基础原价筛选，false 按麦泽当前声望/英雄效果折算后的实际成交价筛选。")));
        searchVillagersFields.put("max_tier", schema(Map.of("type", "integer", "minimum", 0, "maximum", 5,
            "description", "可选最高村民交易等级（1–5；传 0 表示不限等级）。")));
        searchVillagersFields.put("enchantments", enchantFilterArray);
        searchVillagersFields.put("potion", schema(Map.of("type", "string",
            "description", "可选药水 ID 筛选（如药水箭 minecraft:healing）；空串不限。")));
        searchVillagersFields.put("suspicious_stew_effect", schema(Map.of("type", "string",
            "description", "可选迷之炖菜药水效果 ID 筛选（如 minecraft:saturation）；空串不限。")));
        searchVillagersFields.put("include_locked", schema(Map.of("type", "boolean",
            "description", "是否包含未交易村民尚未解锁的 2–5 级后续透视交易项（返回结果中 unlocked=false 标识未解锁）。")));
        searchVillagersFields.put("exclude_out_of_stock", schema(Map.of("type", "boolean",
            "description", "是否排除当前已断货（out_of_stock=true）的交易项。")));
        searchVillagersFields.put("limit", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoVillagers.MAX_SEARCH_LIMIT,
            "description", "最多返回的村民或匹配交易条数（1 到 " + KikoVillagers.MAX_SEARCH_LIMIT + "）。")));
        registry.register("search_villagers", "搜索区域村民与筛选交易项",
            "支持两种模式：(1) trade_filter=\"none\" 按立方体区域（box）或球形半径（radius）列出所有村民的 UUID、职业、等级、坐标、是否可刷新及 1–5 级交易表（对未交易村民自动透视未解锁的 2–5 级后续交易）；"
                + "(2) trade_filter=\"buy\" 或 \"sell\" 按商品精准筛选区域内所有符合条件的交易项、所属村民 UUID、坐标与实时价格（例如 sell + item=\"minecraft:iron_ingot\" 找所有收铁锭的村民；buy + item=\"minecraft:enchanted_book\" + enchantments=[{\"id\":\"minecraft:mending\",\"min_level\":1,\"max_level\":0}] 找所有卖经验修补附魔书的村民；buy + item=\"minecraft:diamond_sword\" + enchantments=[] 找所有卖钻石剑的村民且不限附魔）。",
            searchVillagersFields, args -> live.run("search_villagers", args));
    }

    /**
     * 注册基于世界种子的纯数学定位工具组（后台异步推演，不加载且不生成任何区块）。
     */
    private static void registerSeedSearchTools(KikoTools registry, KikoTools.LiveTool live, JsonObject integer) {
        var locateStructFields = new LinkedHashMap<String, JsonObject>();
        locateStructFields.put("mode", schema(Map.of("type", "string", "enum", List.of("nearest", "cluster", "list_types"),
            "description", "查询模式：nearest 按距离由近到远查找单个或多个目标结构；cluster 搜索多联结构挂机中心（如双联/三联/四联女巫小屋、多联海底神殿，在 cluster_radius 球体内同时覆盖 >= min_cluster_size 座结构）；list_types 列出当前维度支持的所有结构 ID 与标签。")));
        locateStructFields.put("dimension", schema(Map.of("type", "string",
            "description", "目标维度 ID（如 minecraft:overworld、minecraft:the_nether、minecraft:the_end；空串默认提问者所在维度，查下界要塞/堡垒遗迹请传 minecraft:the_nether，查末地城请传 minecraft:the_end）。")));
        locateStructFields.put("structure", schema(Map.of("type", "string",
            "description", "要查找的结构 ID、别名或标签（支持逗号分隔多个）：如 village、ancient_city、trial_chambers、mansion、monument、swamp_hut（女巫小屋）、pillager_outpost、stronghold、fortress、bastion_remnant、end_city、desert_pyramid、jungle_pyramid、igloo、trail_ruins、abandoned_camp、shipwreck、buried_treasure、ocean_ruin、ruined_portal、mineshaft、#minecraft:village；list_types 时传 \"\"。")));
        locateStructFields.put("use_custom_center", schema(Map.of("type", "boolean",
            "description", "false 自动以提问玩家/麦泽/跨维度折算坐标或世界出生点为中心；true 使用下方 center_x / center_y / center_z。")));
        locateStructFields.put("center_x", integer);
        locateStructFields.put("center_y", integer);
        locateStructFields.put("center_z", integer);
        locateStructFields.put("radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_STRUCTURE_RADIUS,
            "description", "搜索半径（格，64 到 " + KikoSeedSearch.MAX_STRUCTURE_RADIUS + "；nearest 常规填 8000–20000，多联 cluster 或林地府邸等稀有结构可填 20000–50000；list_types 时可传 0）。")));
        locateStructFields.put("limit", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_RESULTS,
            "description", "最多返回的结果条数（1–32；list_types 时可传 0）。")));
        locateStructFields.put("require_end_ship", schema(Map.of("type", "boolean",
            "description", "查 end_city 时设为 true 可只筛选带鞘翅末地船的末地城并返回末地船精确坐标 ship_position；其他结构传 false。")));
        locateStructFields.put("require_igloo_basement", schema(Map.of("type", "boolean",
            "description", "查 igloo 时设为 true 可只筛选带地下室的雪屋；其他结构传 false。")));
        locateStructFields.put("min_fortress_crossings", schema(Map.of("type", "integer", "minimum", 0, "maximum", 12,
            "description", "查下界要塞 fortress 时要求的最小露天十字路口数量（凋灵骷髅刷怪塔常用，如双十字填 2；不限制填 0）。")));
        locateStructFields.put("min_cluster_size", schema(Map.of("type", "integer", "minimum", 0, "maximum", 8,
            "description", "mode 为 cluster 时单团至少包含的结构座数（如双联填 2、三联填 3、四联填 4；其他模式可传 0 或 2）。")));
        locateStructFields.put("cluster_radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", 512,
            "description", "mode 为 cluster 时以挂机中心（afk_center）为球心的最大覆盖半径（默认填 128 即原版怪物刷怪球半径；其他模式可传 0 或 128）。")));
        registry.register("locate_structures", "种子定位结构与多联挂机点",
            "直接基于本服种子与世界生成器在后台纯数学计算结构坐标（不加载/不生成任何区块，完整模拟下界要塞与堡垒遗迹同网格权重竞争、前哨站避开村庄等原版规则，并附带方位与主世界↔下界折算坐标）："
                + "支持查最近 1～32 座结构、筛选带鞘翅船的末地城（has_end_ship / ship_position）、带地下室的雪屋（has_basement）、多露天十字路口的下界要塞（open_crossings），以及搜索 128 格挂机球内多联女巫小屋/海底神殿等生电挂机中心。",
            locateStructFields, args -> live.run("locate_structures", args));

        var locateBiomeFields = new LinkedHashMap<String, JsonObject>();
        locateBiomeFields.put("mode", schema(Map.of("type", "string", "enum", List.of("nearest", "list_types"),
            "description", "nearest 搜索最近或周围多片不同方位的目标群系；list_types 列出该维度可生成的全部群系 ID。")));
        locateBiomeFields.put("dimension", schema(Map.of("type", "string",
            "description", "目标维度 ID（如 minecraft:overworld、minecraft:the_nether、minecraft:the_end；空串默认当前维度）。")));
        locateBiomeFields.put("biome", schema(Map.of("type", "string",
            "description", "目标生物群系 ID 或标签（支持逗号分隔多个）：如 cherry_grove、mushroom_fields、pale_garden、dappled_forest、deep_dark、lush_caves、badlands、warm_ocean、ice_spikes、warped_forest、#minecraft:is_jungle；list_types 时传 \"\"。")));
        locateBiomeFields.put("use_custom_center", schema(Map.of("type", "boolean",
            "description", "false 自动使用玩家/麦泽/出生点中心；true 使用下方 center_x / center_y / center_z。")));
        locateBiomeFields.put("center_x", integer);
        locateBiomeFields.put("center_y", integer);
        locateBiomeFields.put("center_z", integer);
        locateBiomeFields.put("radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_BIOME_RADIUS,
            "description", "搜索半径（格，64 到 " + KikoSeedSearch.MAX_BIOME_RADIUS + "，常规填 8000–16000；list_types 时可传 0）。")));
        locateBiomeFields.put("step", schema(Map.of("type", "integer", "minimum", 0, "maximum", 128,
            "description", "水平采样步长（格，默认填 32；搜极小群系如蘑菇岛边缘或精细边界可填 16；list_types 时可传 0）。")));
        locateBiomeFields.put("limit", schema(Map.of("type", "integer", "minimum", 0, "maximum", 16,
            "description", "返回的目标群系点数量（1–16；list_types 时可传 0）。")));
        locateBiomeFields.put("min_separation", schema(Map.of("type", "integer", "minimum", 0, "maximum", 4096,
            "description", "当 limit > 1 时各结果点之间的最小水平间距（格，如填 256–512 可找出不同方位的独立群系斑块；limit=1 时填 0）。")));
        registry.register("locate_biomes", "种子搜索生物群系",
            "直接基于本服种子气候噪声采样查找主世界、下界、末地的地表或地下洞穴群系（不加载/不生成任何区块），自动给出地表预估高度 Y、方向与下界交通坐标。",
            locateBiomeFields, args -> live.run("locate_biomes", args));

        var slimeFields = new LinkedHashMap<String, JsonObject>();
        slimeFields.put("mode", schema(Map.of("type", "string", "enum", List.of("check", "nearest", "cluster"),
            "description", "check 检查中心点及周围 (2*grid_radius+1)^2 区块是否为史莱姆区块并输出字符网格图；nearest 查找最近的若干个史莱姆区块；cluster 搜索多联史莱姆区块或最佳 128 格挂机中心。")));
        slimeFields.put("dimension", schema(Map.of("type", "string",
            "description", "维度 ID（史莱姆区块仅主世界有效，传 \"\" 或 minecraft:overworld）。")));
        slimeFields.put("use_custom_center", schema(Map.of("type", "boolean",
            "description", "false 自动使用玩家/麦泽/主世界出生点中心；true 使用下方 center_x / center_y / center_z。")));
        slimeFields.put("center_x", integer);
        slimeFields.put("center_y", integer);
        slimeFields.put("center_z", integer);
        slimeFields.put("radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_SLIME_RADIUS,
            "description", "nearest 或 cluster 模式的搜索半径（格，16 到 " + KikoSeedSearch.MAX_SLIME_RADIUS + "；2x2 连片填 4000、3x3 九联可填 16000–32000、afk_sphere 填 4000–8000；check 模式可传 0）。")));
        slimeFields.put("limit", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_RESULTS,
            "description", "最多返回结果数（1–32；check 模式可传 0）。")));
        slimeFields.put("grid_radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", 8,
            "description", "mode 为 check 时的周围区块网格半径（0–8，填 4 输出 9×9 区块分布图）。")));
        slimeFields.put("cluster_type", schema(Map.of("type", "string", "enum", List.of("contiguous_box", "afk_sphere"),
            "description", "mode 为 cluster 时的聚合方式：contiguous_box 找 box_size×box_size 严丝合缝连片的方形史莱姆区块阵（如 2×2 四联、3×3 九联）；afk_sphere 找 128 格刷怪球内史莱姆区块总数最多的最佳挂机中心。")));
        slimeFields.put("box_size", schema(Map.of("type", "integer", "minimum", 0, "maximum", 4,
            "description", "cluster_type 为 contiguous_box 时的连片边长（2=2×2 四联，3=3×3 九联，4=4×4 十六联；其他模式可传 0 或 2）。")));
        slimeFields.put("min_slime_chunks", schema(Map.of("type", "integer", "minimum", 0, "maximum", 64,
            "description", "cluster_type 为 afk_sphere 时要求 128 格球内最少包含的史莱姆区块数（常规填 16–24；其他模式可传 0）。")));
        registry.register("find_slime_chunks", "搜索史莱姆区块与多联挂机点",
            "使用原版 WorldgenRandom.seedSlimeChunk 毫秒级判定史莱姆区块、绘制周围区块分布图、查找最近史莱姆区块，或搜索 2×2 / 3×3 连片史莱姆区块及 128 格刷怪半径内史莱姆区块最密集的挂机点。",
            slimeFields, args -> live.run("find_slime_chunks", args));

        var locateFeatureFields = new LinkedHashMap<String, JsonObject>();
        locateFeatureFields.put("mode", schema(Map.of("type", "string", "enum", List.of("nearest", "cluster", "list_types"),
            "description", "nearest 按距离查找最近的地物精确坐标；cluster 搜索多联地物挂机中心（如多联紫水晶洞，单人挂机同时随机刻催熟多座母岩）；list_types 列出当前维度可搜索的装饰地物 ID。")));
        locateFeatureFields.put("dimension", schema(Map.of("type", "string",
            "description", "目标维度 ID（空串默认当前维度）。")));
        locateFeatureFields.put("feature", schema(Map.of("type", "string",
            "description", "装饰地物 PlacedFeature ID 或别名：如 amethyst_geode（紫水晶洞）、desert_well（沙漠水井）、fossil_lower（深板岩含钻石化石）、fossil_upper（浅层含煤化石）、fossil（全部化石）、monster_room / monster_room_deep（刷怪笼高概率候选点）、end_island_decorated、blue_ice；list_types 时传 \"\"。")));
        locateFeatureFields.put("use_custom_center", schema(Map.of("type", "boolean",
            "description", "false 自动使用玩家/麦泽/出生点中心；true 使用下方 center_x / center_y / center_z。")));
        locateFeatureFields.put("center_x", integer);
        locateFeatureFields.put("center_y", integer);
        locateFeatureFields.put("center_z", integer);
        locateFeatureFields.put("radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_FEATURE_RADIUS,
            "description", "搜索半径（格，32 到 " + KikoSeedSearch.MAX_FEATURE_RADIUS + "；紫水晶洞 nearest 填 1024–2048、多联紫水晶洞 cluster 填 3000–6000、沙漠水井填 6000–12000；list_types 时可传 0）。")));
        locateFeatureFields.put("limit", schema(Map.of("type", "integer", "minimum", 0, "maximum", KikoSeedSearch.MAX_RESULTS,
            "description", "最多返回结果数（1–32；list_types 时可传 0）。")));
        locateFeatureFields.put("min_cluster_size", schema(Map.of("type", "integer", "minimum", 0, "maximum", 12,
            "description", "mode 为 cluster 时单团至少包含的地物数量（如 3 联紫水晶洞填 3、4 联填 4；其他模式可传 0）。")));
        locateFeatureFields.put("cluster_radius", schema(Map.of("type", "integer", "minimum", 0, "maximum", 128,
            "description", "mode 为 cluster 时挂机中心最大覆盖半径（格，紫水晶母岩受玩家 128 格随机刻控制，填 64–110 便于挂机或集中收集；其他模式可传 0）。")));
        registry.register("locate_features", "种子定位紫水晶洞与装饰地物",
            "按 1.18+/26.3 原版独立特征种子（setDecorationSeed + setFeatureSeed）与群系/基础地形柱在后台微秒级回放 PlacedFeature 修饰器，无需生成区块即可秒算紫水晶洞（及多联紫水晶洞挂机中心）、深层含钻化石、浅层化石、沙漠水井及刷怪笼候选点的精确 (x, y, z) 坐标。",
            locateFeatureFields, args -> live.run("locate_features", args));
    }

    private static void registerContainerAndRecipeReads(KikoTools registry, KikoTools.LiveTool live,
                                                        JsonObject nameSchema, JsonObject integer) {
        var readContainerFields = new LinkedHashMap<String, JsonObject>();
        readContainerFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指提问所在维度。")));
        readContainerFields.put("x", integer);
        readContainerFields.put("y", integer);
        readContainerFields.put("z", integer);
        registry.register("read_container", "读取容器库存", "按坐标直接读取已加载区块内的潜影盒、木桶或箱子（含双箱、陷阱箱、铜箱子）库存：返回按物品 ID 汇总（items/nested_items）以及逐个非空槽位明细（slots，含 0 基 slot 编号、自定义名称、附魔/附魔书、药水、耐久与盒内摘要，可直接配合各存取工具的 slots 参数精准拿取）。",
            readContainerFields, args -> live.run("read_container", args));

        var readContainersFields = new LinkedHashMap<String, JsonObject>();
        readContainersFields.put("dimension", schema(Map.of("type", "string", "description", "维度 ID，如 minecraft:overworld，空串指提问所在维度。")));
        readContainersFields.put("x1", integer);
        readContainersFields.put("y1", integer);
        readContainersFields.put("z1", integer);
        readContainersFields.put("x2", integer);
        readContainersFields.put("y2", integer);
        readContainersFields.put("z2", integer);
        readContainersFields.put("mode", schema(Map.of("type", "string", "enum", List.of("summary", "details"),
            "description", "返回模式：summary 只返回整片区域的物品总汇总与容器数量统计；details 额外列出每个非空容器的坐标与库存明细。")));
        registry.register("read_containers", "批量读取区域容器", "一键批量读取指定立方体范围 (x1,y1,z1) 到 (x2,y2,z2) 内已加载区块中的所有箱子（自动合并去重大箱子、含陷阱箱和铜箱子）、木桶和潜影盒库存（遵循原版开箱/开潜影盒阻挡判定）。统计整片仓库或区域总物品时优先使用此工具，无需逐个调用 read_container。",
            readContainersFields, args -> live.run("read_containers", args));

        var readShulkerFields = new LinkedHashMap<String, JsonObject>();
        readShulkerFields.put("source", schema(Map.of("type", "string", "enum", List.of("kiko", "player", "container"),
            "description", "潜影盒所在位置：kiko 为麦泽背包，player 为指定在线玩家背包，container 为世界中的容器方块。")));
        readShulkerFields.put("player", schema(Map.of("type", "string",
            "description", "source 为 player 时的玩家名（空串或 @s 指提问玩家）；其他情况传空串。")));
        readShulkerFields.put("dimension", schema(Map.of("type", "string",
            "description", "source 为 container 时的维度 ID（空串指提问所在维度）；其他情况传空串。")));
        readShulkerFields.put("x", integer);
        readShulkerFields.put("y", integer);
        readShulkerFields.put("z", integer);
        readShulkerFields.put("slot", schema(Map.of("type", "integer", "minimum", -1,
            "description", "指定槽位编号（从 0 开始）；传 -1 列出该背包或容器内全部潜影盒物品的槽位与内容，无需放下或打开潜影盒。")));
        registry.register("read_shulker_boxes", "读取潜影盒物品内容", "直接读取麦泽背包、在线玩家背包或世界容器（箱子/大箱子/木桶等）内潜影盒物品的槽位编号、自定义名称、占用格数、内部汇总与逐格明细（slots，含 0–26 盒内槽位编号与附魔/名称/药水），无需放下或打开潜影盒。",
            readShulkerFields, args -> live.run("read_shulker_boxes", args));

        registry.register("read_chest", "核对箱子库存", "按已登记的箱子别名读取当前库存（支持箱子、双箱、木桶和潜影盒），返回汇总及非空槽位明细（含 0 基 slot、附魔、自定义名称与盒内摘要）。",
            Map.of("name", nameSchema), args -> {
                KikoTools.Location chest = KikoLocationStore.findLocation(registry.database(), args.get("name").getAsString());
                if (chest == null || !chest.kind().equals("chest")) return error("没找到这个已登记的箱子。");
                return live.run("read_chest", OpenAi.JSON.toJsonTree(chest).getAsJsonObject());
            });

        var readWarehouseFields = new LinkedHashMap<String, JsonObject>();
        readWarehouseFields.put("name", schema(Map.of("type", "string", "maxLength", KikoWarehouses.MAX_NAME_LENGTH,
            "description", "仓库主名称或任意已登记别名；不确定名称时请先用 find_warehouses 搜索。")));
        readWarehouseFields.put("mode", schema(Map.of("type", "string", "enum", List.of("summary", "details"),
            "description", "summary 只返回仓库总汇总与容器统计；details 额外返回每个命中容器的坐标与明细。")));
        readWarehouseFields.put("item", schema(Map.of("type", "string",
            "description", "可选物品 ID 过滤，如 minecraft:iron_ingot；留空串读取仓库内全部物品。")));
        registry.register("read_warehouse", "拉取仓库物品", "按仓库主名或任意别名一键拉取整座仓库复合区域（支持多矩形合并与减去）内的所有箱子、大箱子、木桶和潜影盒物品，自动去重双箱并遵循原版开启判定。可按 item 只筛选特定物品及所在箱子坐标。",
            readWarehouseFields, args -> {
                var warehouse = KikoWarehouses.resolve(registry.database(), args.get("name").getAsString());
                if (warehouse == null) return error("没找到名为「" + args.get("name").getAsString() + "」的仓库，可先用 find_warehouses 搜索。");
                var payload = OpenAi.JSON.toJsonTree(warehouse).getAsJsonObject();
                payload.addProperty("mode", args.get("mode").getAsString());
                payload.addProperty("item", args.get("item").getAsString());
                return live.run("read_warehouse", payload);
            });

        var lookupRecipeFields = new LinkedHashMap<String, JsonObject>();
        lookupRecipeFields.put("mode", schema(Map.of("type", "string", "enum", List.of("by_result", "by_ingredient", "by_id"),
            "description", "查询模式：by_result 查怎么合成/烧炼/酿造出该物品；by_ingredient 反查该物品能用于哪些配方（自动匹配所属物品标签）；by_id 按配方 ID 精确查询。")));
        lookupRecipeFields.put("item", schema(Map.of("type", "string",
            "description", "物品注册 ID（如 minecraft:hopper）或配方 ID（by_id 模式）。")));
        lookupRecipeFields.put("recipe_type", schema(Map.of("type", "string",
            "enum", List.of("all", "crafting", "smelting", "blasting", "smoking", "campfire", "stonecutting", "smithing", "brewing"),
            "description", "按工作站/配方类型过滤；all 表示全部类型。")));
        lookupRecipeFields.put("offset", schema(Map.of("type", "integer", "minimum", 0)));
        lookupRecipeFields.put("limit", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoRecipes.MAX_LIMIT)));
        registry.register("lookup_recipes", "查询服务端配方", "直接查询当前服务器实时加载的原版、数据包与模组配方（支持工作台有序/无序、熔炉、高炉、烟熏炉、营火、切石机、锻造台与酿造台）。查合成表、反查材料用途时优先使用本工具而非 Wiki；若遇到特殊动态配方（special_dynamic）再查 Wiki。",
            lookupRecipeFields, args -> live.run("lookup_recipes", args));

        var bomEntryProps = new LinkedHashMap<String, Object>();
        bomEntryProps.put("item", Map.of("type", "string", "description", "目标物品注册 ID，如 minecraft:hopper"));
        bomEntryProps.put("count", Map.of("type", "integer", "minimum", 1, "maximum", KikoRecipes.MAX_BOM_COUNT,
            "description", "需要制作的正整数数量。"));
        var bomFields = new LinkedHashMap<String, JsonObject>();
        bomFields.put("targets", schema(Map.of("type", "array", "maxItems", KikoRecipes.MAX_BOM_TARGETS,
            "items", Map.of("type", "object", "properties", bomEntryProps, "required", bomEntryProps.keySet(), "additionalProperties", false),
            "description", "要折算原材料清单的目标物品与数量列表（最多 20 项）。")));
        bomFields.put("max_depth", schema(Map.of("type", "integer", "minimum", 1, "maximum", KikoRecipes.MAX_DEPTH,
            "description", "递归展开配方的最大层数（1 只拆一层；4–6 可拆到基础原材料）。")));
        bomFields.put("stop_at", schema(Map.of("type", "array", "maxItems", KikoRecipes.MAX_STOP_AT,
            "items", Map.of("type", "string"),
            "description", "可选停止继续拆解的物品 ID 列表（如 [\"minecraft:chest\"] 表示把箱子留作原料不再拆成木板）；传 [] 不限制。")));
        bomFields.put("include_smelting", schema(Map.of("type", "boolean",
            "description", "是否继续按熔炉烧炼配方往下拆（如玻璃->沙子、铁锭->粗铁）；通常传 false 只拆合成配方。")));
        registry.register("calculate_crafting_materials", "折算合成备料清单", "按服务端实时配方自动递归计算批量制作目标物品所需的基础原材料清单、各步合成次数与余料复用（自动规避铁锭↔铁块等可逆压缩死循环）。算投影缺料或玩家备料清单时优先使用此工具。",
            bomFields, args -> live.run("calculate_crafting_materials", args));
    }

    private static Object findPlacements(JsonObject document, String query, int offset) {
        if (document.has("error")) return document;
        if (!(document.get("placements") instanceof JsonArray rows)) return error("Syncmatica 放置记录格式不受支持。");

        String search = query.strip().toLowerCase(Locale.ROOT);
        List<Placement> matches = new ArrayList<>();
        int skipped = 0;
        for (JsonElement entry : rows) {
            if (!(entry instanceof JsonObject row) || !(row.get("origin") instanceof JsonObject origin)
                || !(origin.get("position") instanceof JsonArray pos) || pos.size() != 3) {
                skipped++;
                continue;
            }
            String id = text(row, "id");
            String fileName = text(row, "file_name");
            String title = text(row, "display_name");
            String name = title.isBlank() ? fileName : title;
            String dimension = text(origin, "dimension");
            if (id.isBlank() || name.isBlank() || dimension.isBlank()
                || pos.asList().stream().anyMatch(value -> !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())) {
                skipped++;
                continue;
            }
            try {
                List<Integer> coordinates = pos.asList().stream().map(value -> value.getAsBigDecimal().intValueExact()).toList();
                if (name.toLowerCase(Locale.ROOT).contains(search) || id.equalsIgnoreCase(search)
                    || fileName.toLowerCase(Locale.ROOT).contains(search)) {
                    Owner owner = null;
                    if (row.get("owner") instanceof JsonObject player) {
                        String playerName = text(player, "name");
                        String uuid = text(player, "uuid");
                        if (!playerName.isBlank() || !uuid.isBlank()) {
                            owner = new Owner(playerName.isBlank() ? null : playerName, uuid.isBlank() ? null : uuid);
                        }
                    }
                    matches.add(new Placement(id, name, dimension, coordinates, owner));
                }
            } catch (NumberFormatException | ArithmeticException invalid) {
                skipped++;
            }
        }
        matches.sort(Comparator.comparing(Placement::name).thenComparing(Placement::id));
        int start = Math.min(offset, matches.size());
        int end = start + Math.min(20, matches.size() - start);
        JsonObject page = schema(Map.of("placements", matches.subList(start, end), "total", matches.size(), "skipped", skipped));
        page.add("nextOffset", OpenAi.JSON.toJsonTree(end < matches.size() ? end : null));
        return page;
    }

    private static String text(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }
}
