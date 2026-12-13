package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.result;

import top.spco.kiko.KikoMessages;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.world.KikoWarehouseStations.ConfiguredTable;
import top.spco.kiko.world.KikoWarehouseStations.StationKind;
import top.spco.kiko.world.KikoWarehouseVisualizer.PointKind;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.sqlite.JDBC;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 仓库 CSG 空间建模、重名与重叠审计、工作台/切石机工位管理及粒子可视化测试。
 */
public final class KikoWarehousesChecks {
    private KikoWarehousesChecks() {}

    public static void check(Path dir) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkWarehouses(dir);
        checkWarehouseVisualizer(dir);
    }

    private static void checkWarehouses(Path dir) throws Exception {
        // CSG 布尔体素运算：并集 + 挖空差集 + 孔洞内局部补回
        var csg = List.of(
            KikoWarehouses.RegionBox.normalized("add", 0, 64, 0, 9, 65, 9),
            KikoWarehouses.RegionBox.normalized("subtract", 3, 64, 3, 6, 65, 6),
            KikoWarehouses.RegionBox.normalized("add", 4, 64, 4, 4, 64, 4));
        assert KikoWarehouses.effectiveBlocks(csg) == 10L * 2 * 10 - 4L * 2 * 4 + 1L;
        assert KikoWarehouses.contains(csg, 1, 64, 1);
        assert !KikoWarehouses.contains(csg, 3, 64, 3);
        assert KikoWarehouses.contains(csg, 4, 64, 4);
        assert !KikoWarehouses.contains(csg, 4, 65, 4);
        // 完全掏空或首项为 subtract 均应拒绝
        assert KikoWarehouses.validateRegions(List.of(
            KikoWarehouses.RegionBox.normalized("add", 0, 64, 0, 5, 65, 5),
            KikoWarehouses.RegionBox.normalized("subtract", -1, 63, -1, 6, 66, 6))) != null;
        assert KikoWarehouses.validateRegions(List.of(
            KikoWarehouses.RegionBox.normalized("subtract", 0, 64, 0, 5, 65, 5))) != null;

        // 按物品 ID 过滤的区域容器聚合仅保留匹配物品与容器
        var stack64 = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        var ironBox = new SimpleContainer(27);
        ironBox.setItem(0, new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 32));
        ironBox.setItem(1, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 64));
        var logBox = new SimpleContainer(27);
        logBox.setItem(0, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 16));
        var filteredAgg = result(KikoWorld.Containers.aggregate("minecraft:overworld", 0, 64, 0, 10, 65, 10, "details",
            List.of(
                new KikoWorld.Containers.Entry(new BlockPos(1, 64, 1), null, "chest", ironBox, null),
                new KikoWorld.Containers.Entry(new BlockPos(2, 64, 1), null, "barrel", logBox, null)),
            "minecraft:iron_ingot"));
        assert filteredAgg.getAsJsonObject("totals").size() == 1
            && filteredAgg.getAsJsonObject("totals").get("minecraft:iron_ingot").getAsInt() == 32;
        assert filteredAgg.getAsJsonArray("containers").size() == 1;

        Path dbFile = dir.resolve("warehouses.sqlite3");
        try {
            var readWarehouseArgs = new ArrayList<JsonObject>();
            try (var tools = new KikoTools(dbFile, AI, (name, input) -> {
                assert name.equals("read_warehouse");
                readWarehouseArgs.add(input);
                return Map.of("warehouse", input.get("name").getAsString(), "regions_count", input.getAsJsonArray("regions").size());
            }, true)) {
                // 1. 创建带多别名与挖空区域的复合仓库
                var created = result(tools.call("warehouse_create", """
                    {"name":"一号主仓库","aliases":["多物品","杂物仓"],"dimension":"minecraft:overworld",
                     "description":"存放常用建筑方块和红石元件",
                     "regions":[
                       {"op":"add","x1":0,"y1":64,"z1":0,"x2":9,"y2":65,"z2":9},
                       {"op":"subtract","x1":3,"y1":64,"z1":3,"x2":6,"y2":65,"z2":6}
                     ]}"""));
                assert !created.has("error") && !created.has("region_overlaps");
                assert created.getAsJsonObject("created").get("effective_blocks").getAsLong() == 168L;

                // 忽略大小写的名称或别名冲突拒绝创建
                assert result(tools.call("warehouse_create", """
                    {"name":"多物品","aliases":[],"dimension":"minecraft:overworld","description":"",
                     "regions":[{"op":"add","x1":50,"y1":64,"z1":50,"x2":55,"y2":65,"z2":55}]}""")).has("error");

                // 2. 在一号主仓库挖空孔洞内嵌入第二座仓库，实现零体素重叠
                var insideHole = result(tools.call("warehouse_create", """
                    {"name":"红石材料仓库","aliases":["Redstone"],"dimension":"minecraft:overworld",
                     "description":"活塞、漏斗与比较器",
                     "regions":[{"op":"add","x1":3,"y1":64,"z1":3,"x2":6,"y2":65,"z2":6}]}"""));
                assert !insideHole.has("error") && !insideHole.has("region_overlaps");

                // 3. 智能检索：匹配别名、复合词、中文模糊简称及简介关键词
                var byCompound = result(tools.call("find_warehouses", "{\"query\":\"多物品仓库\",\"offset\":0}"));
                assert byCompound.get("total").getAsInt() >= 1
                    && byCompound.getAsJsonArray("warehouses").get(0).getAsJsonObject().get("name").getAsString().equals("一号主仓库");
                var byFuzzy = result(tools.call("find_warehouses", "{\"query\":\"红石仓\",\"offset\":0}"));
                assert byFuzzy.get("total").getAsInt() >= 1
                    && byFuzzy.getAsJsonArray("warehouses").get(0).getAsJsonObject().get("name").getAsString().equals("红石材料仓库");
                var byDesc = result(tools.call("find_warehouses", "{\"query\":\"比较器\",\"offset\":0}"));
                assert byDesc.get("total").getAsInt() == 1
                    && byDesc.getAsJsonArray("warehouses").get(0).getAsJsonObject().get("name").getAsString().equals("红石材料仓库");

                // 4. 重名与体素重叠预检
                var auditClean = result(tools.call("check_warehouse_duplicates",
                    "{\"name\":\"\",\"dimension\":\"\",\"aliases\":[],\"regions\":[]}"));
                assert !auditClean.get("has_conflicts").getAsBoolean() && auditClean.get("checked_warehouses").getAsInt() == 2;

                var precheck = result(tools.call("check_warehouse_duplicates", """
                    {"name":"redstone","dimension":"minecraft:overworld","aliases":["杂物仓"],
                     "regions":[{"op":"add","x1":0,"y1":64,"z1":0,"x2":4,"y2":64,"z2":4}]}"""));
                assert precheck.get("has_conflicts").getAsBoolean();
                assert precheck.getAsJsonArray("name_conflicts").size() == 2;
                var overlaps = precheck.getAsJsonArray("region_overlaps");
                assert overlaps.size() == 2;
                long sumOverlap = overlaps.get(0).getAsJsonObject().get("overlap_blocks").getAsLong()
                    + overlaps.get(1).getAsJsonObject().get("overlap_blocks").getAsLong();
                assert sumOverlap == 25L;

                // 5. 重命名（保留旧名为别名）、增删别名与冲突防护
                var renamed = result(tools.call("warehouse_update_meta", """
                    {"name":"多物品","action":"rename","new_name":"总仓库","keep_old_as_alias":true,"aliases":[],"description":""}"""));
                assert renamed.get("renamed").getAsBoolean()
                    && renamed.getAsJsonObject("warehouse").get("name").getAsString().equals("总仓库")
                    && renamed.getAsJsonObject("warehouse").getAsJsonArray("aliases").toString().contains("一号主仓库");

                var added = result(tools.call("warehouse_update_meta", """
                    {"name":"总仓库","action":"add_aliases","new_name":"","keep_old_as_alias":false,
                     "aliases":["仓库","多物品"],"description":""}"""));
                assert added.getAsJsonArray("added").size() == 1
                    && added.getAsJsonArray("already_present").size() == 1;
                assert result(tools.call("warehouse_update_meta", """
                    {"name":"总仓库","action":"add_aliases","new_name":"","keep_old_as_alias":false,
                     "aliases":["REDSTONE"],"description":""}""")).has("error");

                var removedAlias = result(tools.call("warehouse_update_meta", """
                    {"name":"仓库","action":"remove_aliases","new_name":"","keep_old_as_alias":false,
                     "aliases":["杂物仓","不存在"],"description":""}"""));
                assert removedAlias.getAsJsonArray("removed").size() == 1
                    && removedAlias.getAsJsonArray("not_found").size() == 1;

                // 6. 区域编辑：追加扩建翼、移除挖空层并汇报与相邻仓库的体素重叠
                var appended = result(tools.call("warehouse_edit_regions", """
                    {"name":"总仓库","action":"append","index":0,
                     "regions":[{"op":"add","x1":10,"y1":64,"z1":0,"x2":11,"y2":65,"z2":9}]}"""));
                assert appended.getAsJsonObject("warehouse").get("effective_blocks").getAsLong() == 168L + 40L;
                assert result(tools.call("warehouse_edit_regions", """
                    {"name":"总仓库","action":"remove_at","index":0,"regions":[]}""")).has("error");
                var removedHole = result(tools.call("warehouse_edit_regions", """
                    {"name":"总仓库","action":"remove_at","index":1,"regions":[]}"""));
                assert removedHole.getAsJsonArray("region_overlaps").size() == 1
                    && removedHole.getAsJsonArray("region_overlaps").get(0).getAsJsonObject().get("overlap_blocks").getAsLong() == 32L;

                // 7. 按别名读取仓库自动解析规范名与完整区域列表
                var pulled = result(tools.call("read_warehouse",
                    "{\"name\":\"多物品\",\"mode\":\"details\",\"item\":\"minecraft:redstone_block\"}"));
                assert pulled.get("warehouse").getAsString().equals("总仓库") && pulled.get("regions_count").getAsInt() == 2;
                assert readWarehouseArgs.size() == 1
                    && readWarehouseArgs.getFirst().get("item").getAsString().equals("minecraft:redstone_block");

                // 8. 按别名删除仓库并释放名称占用
                var deleted = result(tools.call("warehouse_update_meta", """
                    {"name":"多物品","action":"delete","new_name":"","keep_old_as_alias":false,"aliases":[],"description":""}"""));
                assert deleted.get("removed").getAsBoolean() && deleted.get("name").getAsString().equals("总仓库");
                assert result(tools.call("read_warehouse",
                    "{\"name\":\"总仓库\",\"mode\":\"summary\",\"item\":\"\"}")).has("error");
            }

            // 9. 仓库工作台与切石机登记、现场校验、区域扫描、就近排序与级联清理
            assert KikoCrafting.isWithinCraftingReach(new Vec3(0.5, 65.62, 0.5), new BlockPos(0, 63, 0));
            assert !KikoCrafting.isWithinCraftingReach(new Vec3(0.5, 65.62, 0.5), new BlockPos(10, 63, 0));

            try (var tableTools = new KikoTools(dbFile, AI, (name, input) -> switch (name) {
                case "validate_crafting_tables" -> {
                    for (var elem : input.getAsJsonArray("positions")) {
                        var pos = elem.getAsJsonObject();
                        if (pos.get("y").getAsInt() == 65) {
                            yield Map.of("error", "坐标 (4, 65, 4) 当前方块为 minecraft:air，不是工作台（注：其正下方 (4, 64, 4) 是工作台方块，请确认是否应填下方坐标）。");
                        }
                    }
                    yield Map.of("valid", true, "unverified_unloaded", List.of(List.of(100, 64, 100)));
                }
                case "scan_warehouse_crafting_tables" -> Map.of(
                    "positions", List.of(Map.of("x", 4, "y", 64, "z", 4), Map.of("x", 5, "y", 64, "z", 5)),
                    "scanned_found", 2,
                    "unloaded_chunks", 0,
                    "truncated", false,
                    "pruned_invalid", List.of(List.of(9, 64, 9))
                );
                case "inspect_crafting_tables" -> {
                    var entries = new ArrayList<ConfiguredTable>();
                    for (var elem : input.getAsJsonArray("entries")) {
                        var r = elem.getAsJsonObject();
                        int x = r.get("x").getAsInt(), y = r.get("y").getAsInt(), z = r.get("z").getAsInt();
                        String status = (x == 5 && y == 64 && z == 5) ? "missing_block"
                            : (x >= 80 ? "unloaded" : "available");
                        String blockId = "missing_block".equals(status) ? "minecraft:air"
                            : ("available".equals(status) ? "minecraft:crafting_table" : null);
                        boolean withinReach = (x == 20 && y == 64 && z == 20);
                        entries.add(new ConfiguredTable(
                            r.get("warehouse").getAsString(), r.get("dimension").getAsString(),
                            x, y, z, status, blockId, withinReach));
                    }
                    String dim = input.get("dimension").getAsString();
                    String refDim = dim.isEmpty() ? "minecraft:overworld" : dim;
                    var refPos = new Vec3(
                        input.get("x").getAsInt() + 0.5,
                        input.get("y").getAsInt() + 0.5,
                        input.get("z").getAsInt() + 0.5);
                    yield KikoCrafting.Tables.query(
                        input.get("mode").getAsString(),
                        input.get("warehouse").getAsString(),
                        "list".equals(input.get("mode").getAsString()) ? dim : "",
                        input.get("center").getAsString(),
                        refDim, refPos, entries);
                }
                case "validate_stonecutters" -> {
                    for (var elem : input.getAsJsonArray("positions")) {
                        var pos = elem.getAsJsonObject();
                        if (pos.get("y").getAsInt() == 65) {
                            yield Map.of("error", "坐标 (6, 65, 6) 当前方块为 minecraft:air，不是切石机（注：其正下方 (6, 64, 6) 是切石机方块，请确认是否应填下方坐标）。");
                        }
                    }
                    yield Map.of("valid", true, "unverified_unloaded", List.of(List.of(120, 64, 120)));
                }
                case "scan_warehouse_stonecutters" -> Map.of(
                    "positions", List.of(Map.of("x", 6, "y", 64, "z", 6), Map.of("x", 7, "y", 64, "z", 7)),
                    "scanned_found", 2,
                    "unloaded_chunks", 0,
                    "truncated", false,
                    "pruned_invalid", List.of(List.of(11, 64, 11))
                );
                case "inspect_stonecutters" -> {
                    var entries = new ArrayList<ConfiguredTable>();
                    for (var elem : input.getAsJsonArray("entries")) {
                        var r = elem.getAsJsonObject();
                        int x = r.get("x").getAsInt(), y = r.get("y").getAsInt(), z = r.get("z").getAsInt();
                        String status = (x == 7 && y == 64 && z == 7) ? "missing_block"
                            : (x >= 80 ? "unloaded" : "available");
                        String blockId = "missing_block".equals(status) ? "minecraft:stone"
                            : ("available".equals(status) ? "minecraft:stonecutter" : null);
                        boolean withinReach = (x == 22 && y == 64 && z == 22);
                        entries.add(new ConfiguredTable(
                            r.get("warehouse").getAsString(), r.get("dimension").getAsString(),
                            x, y, z, status, blockId, withinReach));
                    }
                    String dim = input.get("dimension").getAsString();
                    String refDim = dim.isEmpty() ? "minecraft:overworld" : dim;
                    var refPos = new Vec3(
                        input.get("x").getAsInt() + 0.5,
                        input.get("y").getAsInt() + 0.5,
                        input.get("z").getAsInt() + 0.5);
                    yield KikoCrafting.Tables.query(
                        StationKind.STONECUTTER,
                        input.get("mode").getAsString(),
                        input.get("warehouse").getAsString(),
                        "list".equals(input.get("mode").getAsString()) ? dim : "",
                        input.get("center").getAsString(),
                        refDim, refPos, entries);
                }
                default -> throw new AssertionError("unexpected live tool: " + name);
            }, true)) {
                var badBlock = result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"Redstone","action":"add","positions":[{"x":4,"y":65,"z":4}]}"""));
                assert badBlock.has("error") && badBlock.get("error").getAsString().contains("正下方");
                var afterBad = result(tableTools.call("find_warehouses", "{\"query\":\"红石材料仓库\",\"offset\":0}"));
                assert afterBad.getAsJsonArray("warehouses").get(0).getAsJsonObject()
                    .getAsJsonArray("crafting_tables").isEmpty();

                var addedTables = result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"Redstone","action":"add","positions":[
                      {"x":4,"y":64,"z":4},{"x":4,"y":64,"z":4},{"x":100,"y":64,"z":100}
                    ]}"""));
                assert !addedTables.has("error");
                assert addedTables.getAsJsonArray("added").size() == 2;
                assert addedTables.getAsJsonArray("unverified_unloaded").size() == 1;
                var secondAdd = result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"红石材料仓库","action":"add","positions":[{"x":4,"y":64,"z":4},{"x":20,"y":64,"z":20}]}"""));
                assert secondAdd.getAsJsonArray("added").size() == 1
                    && secondAdd.getAsJsonArray("already_present").size() == 1
                    && secondAdd.getAsJsonObject("warehouse").getAsJsonArray("crafting_tables").size() == 3;

                var removedOne = result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"Redstone","action":"remove","positions":[{"x":100,"y":64,"z":100},{"x":999,"y":64,"z":999}]}"""));
                assert removedOne.getAsJsonArray("removed").size() == 1
                    && removedOne.getAsJsonArray("not_found").size() == 1;

                var scanned = result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"Redstone","action":"scan_region","positions":[]}"""));
                assert scanned.get("action").getAsString().equals("scan_region")
                    && scanned.get("scanned_found").getAsInt() == 2
                    && scanned.getAsJsonArray("pruned_invalid").size() == 1
                    && scanned.getAsJsonObject("warehouse").getAsJsonArray("crafting_tables").size() == 2;

                assert !result(tableTools.call("warehouse_create", """
                    {"name":"二号建材仓","aliases":["建材"],"dimension":"minecraft:overworld","description":"石材与木材",
                     "regions":[{"op":"add","x1":20,"y1":64,"z1":20,"x2":25,"y2":65,"z2":25}]}""")).has("error");
                assert !result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"建材","action":"set","positions":[
                      {"x":4,"y":64,"z":4},{"x":20,"y":64,"z":20},{"x":90,"y":64,"z":90}
                    ]}""")).has("error");
                assert !result(tableTools.call("warehouse_create", """
                    {"name":"下界仓库","aliases":[],"dimension":"minecraft:the_nether","description":"石英与萤石",
                     "regions":[{"op":"add","x1":0,"y1":64,"z1":0,"x2":5,"y2":65,"z2":5}]}""")).has("error");
                assert !result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"下界仓库","action":"set","positions":[{"x":2,"y":64,"z":2}]}""")).has("error");

                var listed = result(tableTools.call("find_crafting_tables", """
                    {"mode":"list","warehouse":"","center":"coords","player":"","dimension":"","x":5,"y":64,"z":5}"""));
                assert listed.get("total_configured").getAsInt() == 6;
                assert listed.get("available_count").getAsInt() == 5;
                assert listed.getAsJsonArray("invalid_tables").size() == 1
                    && listed.getAsJsonArray("invalid_tables").get(0).getAsJsonObject()
                        .get("actual_block").getAsString().equals("minecraft:air");
                assert listed.getAsJsonArray("tables").get(0).getAsJsonObject().get("kiko_within_reach").getAsBoolean();

                var nearestCoords = result(tableTools.call("find_crafting_tables", """
                    {"mode":"nearest","warehouse":"","center":"coords","player":"","dimension":"minecraft:overworld","x":5,"y":64,"z":5}"""));
                assert nearestCoords.get("found").getAsBoolean();
                assert nearestCoords.get("total_available").getAsInt() == 3;
                var best = nearestCoords.getAsJsonObject("nearest");
                assert best.getAsJsonArray("position").toString().equals("[4,64,4]");
                assert best.getAsJsonArray("warehouses").size() == 2;
                assert nearestCoords.getAsJsonArray("invalid_tables").size() == 1;

                var nearestKiko = result(tableTools.call("find_crafting_tables", """
                    {"mode":"nearest","warehouse":"","center":"kiko","player":"","dimension":"","x":5,"y":64,"z":5}"""));
                assert nearestKiko.get("found").getAsBoolean()
                    && nearestKiko.getAsJsonObject("nearest").getAsJsonArray("position").toString().equals("[20,64,20]");

                assert !result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"建材","action":"set","positions":[{"x":90,"y":64,"z":90}]}""")).has("error");
                var nearestUnloaded = result(tableTools.call("find_crafting_tables", """
                    {"mode":"nearest","warehouse":"建材","center":"coords","player":"","dimension":"minecraft:overworld","x":0,"y":64,"z":0}"""));
                assert nearestUnloaded.get("found").getAsBoolean()
                    && nearestUnloaded.getAsJsonObject("nearest").get("status").getAsString().equals("unloaded");

                var cleared = result(tableTools.call("warehouse_set_crafting_tables", """
                    {"name":"建材","action":"clear","positions":[]}"""));
                assert cleared.get("cleared_count").getAsInt() == 1;
                var emptyNearest = result(tableTools.call("find_crafting_tables", """
                    {"mode":"nearest","warehouse":"建材","center":"coords","player":"","dimension":"minecraft:overworld","x":0,"y":64,"z":0}"""));
                assert !emptyNearest.get("found").getAsBoolean() && emptyNearest.has("message");

                // 切石机工位管理与就近查找校验
                var badSc = result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"Redstone","action":"add","positions":[{"x":6,"y":65,"z":6}]}"""));
                assert badSc.has("error") && badSc.get("error").getAsString().contains("正下方");
                assert result(tableTools.call("find_warehouses", "{\"query\":\"红石材料仓库\",\"offset\":0}"))
                    .getAsJsonArray("warehouses").get(0).getAsJsonObject().getAsJsonArray("stonecutters").isEmpty();

                var addedSc = result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"Redstone","action":"add","positions":[
                      {"x":6,"y":64,"z":6},{"x":6,"y":64,"z":6},{"x":120,"y":64,"z":120}
                    ]}"""));
                assert !addedSc.has("error")
                    && addedSc.getAsJsonArray("added").size() == 2
                    && addedSc.getAsJsonArray("unverified_unloaded").size() == 1;
                var removedSc = result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"Redstone","action":"remove","positions":[{"x":120,"y":64,"z":120},{"x":888,"y":64,"z":888}]}"""));
                assert removedSc.getAsJsonArray("removed").size() == 1
                    && removedSc.getAsJsonArray("not_found").size() == 1;
                var scannedSc = result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"Redstone","action":"scan_region","positions":[]}"""));
                assert scannedSc.get("action").getAsString().equals("scan_region")
                    && scannedSc.get("scanned_found").getAsInt() == 2
                    && scannedSc.getAsJsonArray("pruned_invalid").size() == 1
                    && scannedSc.getAsJsonObject("warehouse").getAsJsonArray("stonecutters").size() == 2;

                assert !result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"建材","action":"set","positions":[
                      {"x":6,"y":64,"z":6},{"x":22,"y":64,"z":22},{"x":95,"y":64,"z":95}
                    ]}""")).has("error");

                var listedSc = result(tableTools.call("find_stonecutters", """
                    {"mode":"list","warehouse":"","center":"coords","player":"","dimension":"","x":7,"y":64,"z":7}"""));
                assert listedSc.get("total_configured").getAsInt() == 5;
                assert listedSc.get("available_count").getAsInt() == 4;
                assert listedSc.getAsJsonArray("invalid_stonecutters").size() == 1
                    && listedSc.getAsJsonArray("invalid_stonecutters").get(0).getAsJsonObject()
                        .get("actual_block").getAsString().equals("minecraft:stone");
                assert listedSc.getAsJsonArray("stonecutters").get(0).getAsJsonObject().get("kiko_within_reach").getAsBoolean();

                var nearestScCoords = result(tableTools.call("find_stonecutters", """
                    {"mode":"nearest","warehouse":"","center":"coords","player":"","dimension":"minecraft:overworld","x":7,"y":64,"z":7}"""));
                assert nearestScCoords.get("found").getAsBoolean();
                assert nearestScCoords.getAsJsonObject("nearest").getAsJsonArray("position").toString().equals("[6,64,6]");
                assert nearestScCoords.getAsJsonObject("nearest").getAsJsonArray("warehouses").size() == 2;
                assert nearestScCoords.getAsJsonArray("invalid_stonecutters").size() == 1;

                var nearestScKiko = result(tableTools.call("find_stonecutters", """
                    {"mode":"nearest","warehouse":"","center":"kiko","player":"","dimension":"","x":7,"y":64,"z":7}"""));
                assert nearestScKiko.get("found").getAsBoolean()
                    && nearestScKiko.getAsJsonObject("nearest").getAsJsonArray("position").toString().equals("[22,64,22]");

                var clearedSc = result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"建材","action":"clear","positions":[]}"""));
                assert clearedSc.get("cleared_count").getAsInt() == 3;
                var emptyScNearest = result(tableTools.call("find_stonecutters", """
                    {"mode":"nearest","warehouse":"建材","center":"coords","player":"","dimension":"minecraft:overworld","x":0,"y":64,"z":0}"""));
                assert !emptyScNearest.get("found").getAsBoolean()
                    && emptyScNearest.get("message").getAsString().contains("warehouse_set_stonecutters");

                assert !result(tableTools.call("warehouse_set_stonecutters", """
                    {"name":"下界仓库","action":"set","positions":[{"x":3,"y":64,"z":3}]}""")).has("error");

                assert result(tableTools.call("warehouse_update_meta", """
                    {"name":"下界仓库","action":"delete","new_name":"","keep_old_as_alias":false,"aliases":[],"description":""}"""))
                    .get("removed").getAsBoolean();
                var netherAfterDelete = result(tableTools.call("find_crafting_tables", """
                    {"mode":"list","warehouse":"","center":"coords","player":"","dimension":"minecraft:the_nether","x":0,"y":64,"z":0}"""));
                assert netherAfterDelete.get("available_count").getAsInt() == 0;
                var netherScAfterDelete = result(tableTools.call("find_stonecutters", """
                    {"mode":"list","warehouse":"","center":"coords","player":"","dimension":"minecraft:the_nether","x":0,"y":64,"z":0}"""));
                assert netherScAfterDelete.get("available_count").getAsInt() == 0;
            }

            // 离线模式（live == null）同样支持基于坐标的工位就近查询
            try (var offlineTools = new KikoTools(dbFile, AI, null, true)) {
                var offNearest = result(offlineTools.call("find_crafting_tables", """
                    {"mode":"nearest","warehouse":"","center":"coords","player":"","dimension":"minecraft:overworld","x":0,"y":64,"z":0}"""));
                assert offNearest.get("found").getAsBoolean()
                    && offNearest.getAsJsonObject("nearest").getAsJsonArray("position").toString().equals("[4,64,4]");
                var offScNearest = result(offlineTools.call("find_stonecutters", """
                    {"mode":"nearest","warehouse":"","center":"coords","player":"","dimension":"minecraft:overworld","x":0,"y":64,"z":0}"""));
                assert offScNearest.get("found").getAsBoolean()
                    && offScNearest.getAsJsonObject("nearest").getAsJsonArray("position").toString().equals("[6,64,6]");
            }

            // 只读子代理仅暴露仓库及工位查询工具，隐藏所有写操作工具
            try (var subTools = new KikoTools(dbFile, AI, (name, input) -> Map.of(), false)) {
                var names = subTools.definitions(null).stream().map(d -> d.get("name").getAsString()).toList();
                assert names.contains("find_warehouses") && names.contains("find_crafting_tables")
                    && names.contains("find_stonecutters")
                    && names.contains("check_warehouse_duplicates") && names.contains("read_warehouse");
                assert !names.contains("warehouse_create") && !names.contains("warehouse_update_meta")
                    && !names.contains("warehouse_edit_regions") && !names.contains("warehouse_set_crafting_tables")
                    && !names.contains("warehouse_set_stonecutters");
            }
        } finally {
            Files.deleteIfExists(dbFile);
        }
    }

    private static void checkWarehouseVisualizer(Path dir) throws Exception {
        Path whDb = dir.resolve("wh-vis.sqlite3");
        try {
            try (var conn = new JDBC().connect("jdbc:sqlite:" + whDb.toAbsolutePath(), new Properties())) {
                KikoWarehouses.init(conn);
                KikoWarehouses.create(conn, "东仓", List.of("多物品"), "minecraft:overworld",
                    "主力建材与红石",
                    List.of(
                        KikoWarehouses.RegionBox.normalized("add", 10, 64, 20, 18, 68, 26),
                        KikoWarehouses.RegionBox.normalized("subtract", 12, 64, 22, 14, 66, 24)
                    ));
                KikoWarehouses.editCraftingTables(conn, "东仓", "set",
                    List.of(new KikoWarehouses.TablePos(11, 64, 21),
                            new KikoWarehouses.TablePos(15, 64, 25)));
                KikoWarehouses.editStonecutters(conn, "东仓", "set",
                    List.of(new KikoWarehouses.TablePos(12, 64, 21),
                            new KikoWarehouses.TablePos(16, 64, 25)));
                KikoWarehouses.create(conn, "备用 2", List.of(), "minecraft:the_nether",
                    "", List.of(KikoWarehouses.RegionBox.normalized("add", 0, 70, 0, 4, 72, 4)));
            }

            var loaded = KikoWarehouseVisualizer.loadWarehouses(whDb);
            assert loaded.size() == 2;
            var entries = KikoWarehouseVisualizer.inspectWarehouses(null, loaded);
            assert entries.size() == 2;

            // 普通玩家面板展示仓库及工作台/切石机详情，不含管理员粒子按钮
            String playerView = KikoMessages.warehouseListPanel(entries, false, false).getString();
            assert playerView.contains("共 2 座 · 含工作台 1 座 · 含切石机 1 座")
                && playerView.contains("东仓 [多物品]")
                && playerView.contains("有（2 个） (11, 64, 21)、(15, 64, 25)")
                && playerView.contains("切石机：有（2 个） (12, 64, 21)、(16, 64, 25)")
                && playerView.contains("备用 2")
                && playerView.contains("工作台：无")
                && playerView.contains("切石机：无")
                && !playerView.contains("播放粒子")
                && !playerView.contains("展示全部粒子");

            // 管理员面板包含粒子展示与停止快捷徽章
            String adminView = KikoMessages.warehouseListPanel(entries, true, true).getString();
            assert adminView.contains("[✦ 展示全部粒子]")
                && adminView.contains("[停止粒子]")
                && adminView.contains("[播放粒子]");

            // 目标参数解析兼容带空格名称（"备用 2"）、名称+秒数及通配符
            var exactNumberedName = KikoWarehouseVisualizer.parseShowTarget("备用 2", loaded);
            assert !exactNumberedName.all() && exactNumberedName.nameQuery().equals("备用 2")
                && exactNumberedName.durationSeconds() == KikoWarehouseVisualizer.DEFAULT_DURATION_SECONDS;
            var withDuration = KikoWarehouseVisualizer.parseShowTarget("备用 2 45", loaded);
            assert !withDuration.all() && withDuration.nameQuery().equals("备用 2") && withDuration.durationSeconds() == 45;
            var wildcardDur = KikoWarehouseVisualizer.parseShowTarget("* 60", loaded);
            assert wildcardDur.all() && wildcardDur.durationSeconds() == 60;

            // 粒子渲染计划覆盖顶角、并集边、挖空边、工作台与切石机信标并遵守单脉冲上限
            var points = KikoWarehouseVisualizer.buildRenderPlan(loaded,
                (dim, pos) -> pos.x() == 15 && pos.z() == 25,
                (dim, pos) -> pos.x() == 16 && pos.z() == 25,
                KikoWarehouseVisualizer.MAX_PARTICLES_PER_PULSE);
            assert !points.isEmpty() && points.size() <= KikoWarehouseVisualizer.MAX_PARTICLES_PER_PULSE;
            assert points.stream().anyMatch(p -> p.kind() == PointKind.REGION_CORNER);
            assert points.stream().anyMatch(p -> p.kind() == PointKind.REGION_EDGE);
            assert points.stream().anyMatch(p -> p.kind() == PointKind.SUBTRACT_EDGE
                && p.rgb() == KikoWarehouseVisualizer.COLOR_SUBTRACT);
            assert points.stream().anyMatch(p -> p.kind() == PointKind.TABLE_BEACON
                && p.rgb() == KikoWarehouseVisualizer.COLOR_TABLE_OK);
            assert points.stream().anyMatch(p -> p.kind() == PointKind.TABLE_BEACON
                && p.rgb() == KikoWarehouseVisualizer.COLOR_TABLE_MISSING);
            assert points.stream().anyMatch(p -> p.kind() == PointKind.STONECUTTER_BEACON
                && p.rgb() == KikoWarehouseVisualizer.COLOR_STONECUTTER_OK);
            assert points.stream().anyMatch(p -> p.kind() == PointKind.STONECUTTER_BEACON
                && p.rgb() == KikoWarehouseVisualizer.COLOR_STONECUTTER_MISSING);

            var capped = KikoWarehouseVisualizer.buildRenderPlan(loaded, null, 80);
            assert capped.size() == 80;
        } finally {
            Files.deleteIfExists(whDb);
            Files.deleteIfExists(Path.of(whDb + "-wal"));
            Files.deleteIfExists(Path.of(whDb + "-shm"));
        }
    }
}
