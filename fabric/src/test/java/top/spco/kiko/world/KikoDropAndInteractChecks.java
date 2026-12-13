package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.world.KikoLogisticsChecks.countItem;
import static top.spco.kiko.world.KikoLogisticsChecks.id;
import static top.spco.kiko.world.KikoLogisticsChecks.named;
import static top.spco.kiko.world.KikoLogisticsChecks.redShulkerItem;
import static top.spco.kiko.world.KikoLogisticsChecks.shulker;
import static top.spco.kiko.world.KikoLogisticsChecks.stack1;
import static top.spco.kiko.world.KikoLogisticsChecks.stack16;
import static top.spco.kiko.world.KikoLogisticsChecks.stack64;

import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 物品抛投弹道解算、方块交互规范解析及物流动作工具严格模式参数校验测试。
 */
public final class KikoDropAndInteractChecks {
    private KikoDropAndInteractChecks() {}

    public static void check(Path memory, KikoAiConfig ai) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        assert KikoItemDrop.MAX_BATCH_ITEMS == 36;
        assert KikoItemDrop.MAX_DROP_STACKS == 36;

        checkItemDropLogic();
        checkBlockInteract(memory, ai);
        checkToolSchemas(memory, ai);
    }

    private static void checkItemDropLogic() {
        // 1. 跨主背包与副手提取物品组，严格保护护甲栏 36..39
        var inv = new SimpleContainer(41);
        inv.setItem(0, stack16(Items.ENDER_PEARL, 16));
        inv.setItem(1, stack16(Items.ENDER_PEARL, 10));
        inv.setItem(2, named(stack64(Items.IRON_INGOT, 10), "精铁"));
        inv.setItem(3, stack1(Items.DIAMOND_SWORD, 1));
        inv.setItem(4, stack1(Items.DIAMOND_SWORD, 1));
        inv.setItem(36, stack64(Items.IRON_INGOT, 64));
        inv.setItem(37, stack16(Items.ENDER_PEARL, 16));
        inv.setItem(38, stack1(Items.DIAMOND_SWORD, 1));
        inv.setItem(39, stack64(Items.GOLD_INGOT, 64));
        inv.setItem(40, stack64(Items.IRON_INGOT, 20));

        var extracted = KikoItemDrop.Logic.extractStacks(inv, 36, 40, List.of(
            new KikoItemDrop.Logic.DropRequest(id("minecraft:ender_pearl"), 20),
            new KikoItemDrop.Logic.DropRequest(id("minecraft:iron_ingot"), 50),
            new KikoItemDrop.Logic.DropRequest(id("minecraft:diamond_sword"), 2),
            new KikoItemDrop.Logic.DropRequest(id("minecraft:gold_ingot"), 10)
        ), KikoItemDrop.MAX_DROP_STACKS);

        assert !extracted.stackLimitReached();
        assert extracted.totalRequested() == 82 && extracted.totalDropped() == 52 && extracted.totalRemaining() == 30;
        assert extracted.outcomes().size() == 4;
        assert extracted.outcomes().get(0).equals(new KikoItemDrop.Logic.DropOutcome("minecraft:ender_pearl", 20, 20, 0));
        assert extracted.outcomes().get(1).equals(new KikoItemDrop.Logic.DropOutcome("minecraft:iron_ingot", 50, 30, 20));
        assert extracted.outcomes().get(2).equals(new KikoItemDrop.Logic.DropOutcome("minecraft:diamond_sword", 2, 2, 0));
        assert extracted.outcomes().get(3).equals(new KikoItemDrop.Logic.DropOutcome("minecraft:gold_ingot", 10, 0, 10));
        assert extracted.outcomes().get(1).toMap().equals(Map.of(
            "item", "minecraft:iron_ingot", "requested", 50, "dropped", 30, "remaining", 20));

        assert extracted.stacks().size() == 6;
        for (ItemStack s : extracted.stacks()) {
            assert !s.isEmpty() && s.getCount() <= s.getMaxStackSize();
        }
        assert extracted.stacks().get(0).getItem() == Items.ENDER_PEARL && extracted.stacks().get(0).getCount() == 16;
        assert extracted.stacks().get(1).getItem() == Items.ENDER_PEARL && extracted.stacks().get(1).getCount() == 4;
        assert extracted.stacks().get(2).getItem() == Items.IRON_INGOT && extracted.stacks().get(2).getCount() == 10
            && extracted.stacks().get(2).get(DataComponents.CUSTOM_NAME).getString().equals("精铁");
        assert extracted.stacks().get(3).getItem() == Items.IRON_INGOT && extracted.stacks().get(3).getCount() == 20
            && extracted.stacks().get(3).get(DataComponents.CUSTOM_NAME) == null;
        assert extracted.stacks().get(4).getItem() == Items.DIAMOND_SWORD && extracted.stacks().get(4).getCount() == 1;
        assert extracted.stacks().get(5).getItem() == Items.DIAMOND_SWORD && extracted.stacks().get(5).getCount() == 1;

        assert inv.getItem(0).isEmpty() && inv.getItem(1).getCount() == 6;
        assert inv.getItem(2).isEmpty() && inv.getItem(3).isEmpty() && inv.getItem(4).isEmpty() && inv.getItem(40).isEmpty();
        assert inv.getItem(36).getItem() == Items.IRON_INGOT && inv.getItem(36).getCount() == 64;
        assert inv.getItem(37).getItem() == Items.ENDER_PEARL && inv.getItem(37).getCount() == 16;
        assert inv.getItem(38).getItem() == Items.DIAMOND_SWORD && inv.getItem(38).getCount() == 1;
        assert inv.getItem(39).getItem() == Items.GOLD_INGOT && inv.getItem(39).getCount() == 64;

        // 2. 单次丢出堆叠组数上限截断与刚好触顶边界
        var swordInv = new SimpleContainer(41);
        for (int i = 0; i < 5; i++) {
            swordInv.setItem(i, stack1(Items.DIAMOND_SWORD, 1));
        }
        var capped = KikoItemDrop.Logic.extractStacks(swordInv, 36, 40, List.of(
            new KikoItemDrop.Logic.DropRequest(id("minecraft:diamond_sword"), 5)
        ), 3);
        assert capped.stackLimitReached();
        assert capped.stacks().size() == 3;
        assert capped.totalRequested() == 5 && capped.totalDropped() == 3 && capped.totalRemaining() == 2;
        assert capped.outcomes().get(0).equals(new KikoItemDrop.Logic.DropOutcome("minecraft:diamond_sword", 5, 3, 2));
        assert countItem(swordInv, 0, 36, Items.DIAMOND_SWORD) == 2;

        var exactInv = new SimpleContainer(41);
        exactInv.setItem(0, stack1(Items.DIAMOND_SWORD, 1));
        exactInv.setItem(1, stack1(Items.DIAMOND_SWORD, 1));
        var exact = KikoItemDrop.Logic.extractStacks(exactInv, 36, 40, List.of(
            new KikoItemDrop.Logic.DropRequest(id("minecraft:diamond_sword"), 2)
        ), 2);
        assert !exact.stackLimitReached();
        assert exact.stacks().size() == 2 && exact.totalDropped() == 2 && exact.totalRemaining() == 0;
        assert countItem(exactInv, 0, 36, Items.DIAMOND_SWORD) == 0;

        // 3. 批次中途达到组数上限时保留后续物品不动
        var midBatchInv = new SimpleContainer(41);
        midBatchInv.setItem(0, stack1(Items.DIAMOND_SWORD, 1));
        midBatchInv.setItem(1, stack1(Items.DIAMOND_SWORD, 1));
        midBatchInv.setItem(2, stack64(Items.IRON_INGOT, 32));
        var midCapped = KikoItemDrop.Logic.extractStacks(midBatchInv, 36, 40, List.of(
            new KikoItemDrop.Logic.DropRequest(id("minecraft:diamond_sword"), 2),
            new KikoItemDrop.Logic.DropRequest(id("minecraft:iron_ingot"), 32)
        ), 2);
        assert midCapped.stackLimitReached();
        assert midCapped.stacks().size() == 2 && midCapped.totalDropped() == 2 && midCapped.totalRemaining() == 32;
        assert midCapped.outcomes().get(1).equals(new KikoItemDrop.Logic.DropOutcome("minecraft:iron_ingot", 32, 0, 32));
        assert midBatchInv.getItem(2).getCount() == 32;

        // 4. 指定槽位丢出：仅丢出目标槽位，忽略前置同名槽位与护甲栏
        var selectiveDropInv = new SimpleContainer(41);
        selectiveDropInv.setItem(0, named(shulker(redShulkerItem(), 1), "保留红盒"));
        selectiveDropInv.setItem(3, named(shulker(redShulkerItem(), 1), "丢出黑盒"));
        selectiveDropInv.setItem(36, stack1(Items.DIAMOND_SWORD, 1));
        selectiveDropInv.setItem(40, stack64(Items.IRON_INGOT, 10));
        var selectiveDropped = KikoItemDrop.Logic.extractStacks(selectiveDropInv, 36, 40, List.of(
            new KikoItemDrop.Logic.DropRequest(id("minecraft:red_shulker_box"), 1, List.of(3)),
            new KikoItemDrop.Logic.DropRequest(null, 4, List.of(40)),
            new KikoItemDrop.Logic.DropRequest(null, 1, List.of(36))
        ), 36);
        assert selectiveDropped.totalDropped() == 5 && !selectiveDropInv.getItem(0).isEmpty()
            && selectiveDropInv.getItem(3).isEmpty() && !selectiveDropInv.getItem(36).isEmpty()
            && selectiveDropInv.getItem(40).getCount() == 6;
        assert selectiveDropped.stacks().get(0).get(DataComponents.CUSTOM_NAME).getString().equals("丢出黑盒");
        assert selectiveDropped.stacks().get(1).getItem() == Items.IRON_INGOT && selectiveDropped.stacks().get(1).getCount() == 4;

        // 5. 视线偏航角/俯仰角计算（四正方向、仰俯角及零向量）
        var origin = new Vec3(10.5, 65.62, -3.5);
        var south = KikoItemDrop.Logic.aimAngles(origin, origin.add(0, 0, 5));
        assert approx(south.yRot(), 0.0F) && approx(south.xRot(), 0.0F);
        var west = KikoItemDrop.Logic.aimAngles(origin, origin.add(-5, 0, 0));
        assert approx(west.yRot(), 90.0F) && approx(west.xRot(), 0.0F);
        var east = KikoItemDrop.Logic.aimAngles(origin, origin.add(5, 0, 0));
        assert approx(east.yRot(), -90.0F) && approx(east.xRot(), 0.0F);
        var north = KikoItemDrop.Logic.aimAngles(origin, origin.add(0, 0, -5));
        assert approx(Math.abs(north.yRot()), 180.0F) && approx(north.xRot(), 0.0F);
        var higher = KikoItemDrop.Logic.aimAngles(origin, origin.add(0, 5, 5));
        assert higher.xRot() < 0.0F && approx(higher.xRot(), -45.0F) && approx(higher.yRot(), 0.0F);
        var lower = KikoItemDrop.Logic.aimAngles(origin, origin.add(0, -5, 5));
        assert lower.xRot() > 0.0F && approx(lower.xRot(), 45.0F) && approx(lower.yRot(), 0.0F);
        var straightUp = KikoItemDrop.Logic.aimAngles(origin, origin.add(0, 5, 0));
        assert Float.isFinite(straightUp.yRot()) && approx(straightUp.xRot(), -90.0F);
        var straightDown = KikoItemDrop.Logic.aimAngles(origin, origin.add(0, -5, 0));
        assert Float.isFinite(straightDown.yRot()) && approx(straightDown.xRot(), 90.0F);
        var samePoint = KikoItemDrop.Logic.aimAngles(origin, origin);
        assert Float.isFinite(samePoint.yRot()) && Float.isFinite(samePoint.xRot());
        assert approx(samePoint.yRot(), 0.0F) && approx(samePoint.xRot(), 0.0F);

        // 6. 抛物线物理模拟与反解投掷角（脚下直落、近处下俯、远处微仰及超出射程判定）
        double flatDeltaY = -1.32;
        double distDown = KikoItemDrop.Logic.simulateLandingDistance(90.0F, flatDeltaY);
        double distSteep = KikoItemDrop.Logic.simulateLandingDistance(45.0F, flatDeltaY);
        double distLevel = KikoItemDrop.Logic.simulateLandingDistance(0.0F, flatDeltaY);
        double distFar = KikoItemDrop.Logic.simulateLandingDistance(-30.0F, flatDeltaY);
        double distUp = KikoItemDrop.Logic.simulateLandingDistance(-90.0F, flatDeltaY);
        assert distDown >= 0.0 && distDown < 0.05;
        assert distSteep > 0.8 && distSteep < 1.8;
        assert distLevel > 2.5 && distLevel < 3.3;
        assert distFar > distLevel && distFar > 3.4 && distFar < 3.9;
        assert distUp >= 0.0 && distUp < 0.05;

        var levelRange = KikoItemDrop.Logic.landingRange(0.0F, flatDeltaY);
        assert levelRange.minDistance() < levelRange.nominalDistance()
            && levelRange.nominalDistance() < levelRange.maxDistance();
        var feetRange = KikoItemDrop.Logic.landingRange(90.0F, flatDeltaY);
        assert feetRange.minDistance() == 0.0 && feetRange.maxDistance() > 0.0 && feetRange.maxDistance() < 0.3;

        double maxFlat = KikoItemDrop.Logic.maxReachableDistance(flatDeltaY);
        double maxLower = KikoItemDrop.Logic.maxReachableDistance(flatDeltaY - 3.0);
        double maxHigher = KikoItemDrop.Logic.maxReachableDistance(0.5);
        double maxTooHigh = KikoItemDrop.Logic.maxReachableDistance(2.5);
        assert maxFlat > 3.4 && maxFlat < 3.9;
        assert maxLower > maxFlat + 1.0;
        assert maxHigher > 0.5 && maxHigher < maxFlat;
        assert maxTooHigh < 0.0;
        assert KikoItemDrop.Logic.maxApexHeightAboveSpawn() > 1.5 && KikoItemDrop.Logic.maxApexHeightAboveSpawn() < 1.75;

        var spawnPos = new Vec3(0.5, 65.32, 0.5);
        var feetSol = KikoItemDrop.Logic.solveThrow(spawnPos, new Vec3(0.5, 64.2, 0.5));
        assert feetSol.withinRange() && feetSol.xRot() > 80.0F && feetSol.estimatedLandDistance() < 0.1;

        var nearSouth = KikoItemDrop.Logic.solveThrow(spawnPos, new Vec3(0.5, 64.2, 1.5));
        assert nearSouth.withinRange() && approx(nearSouth.yRot(), 0.0F)
            && nearSouth.xRot() > 35.0F && Math.abs(nearSouth.estimatedLandDistance() - 1.0) < 0.15;

        var farEast = KikoItemDrop.Logic.solveThrow(spawnPos, new Vec3(4.0, 64.0, 0.5));
        assert farEast.withinRange() && approx(farEast.yRot(), -90.0F)
            && farEast.xRot() < -10.0F && Math.abs(farEast.estimatedLandDistance() - 3.5) < 0.2;

        var tooFarWest = KikoItemDrop.Logic.solveThrow(spawnPos, new Vec3(-7.5, 64.0, 0.5));
        assert !tooFarWest.withinRange() && approx(tooFarWest.yRot(), 90.0F)
            && tooFarWest.estimatedLandDistance() > 3.4;

        var elevatedNorth = KikoItemDrop.Logic.solveThrow(spawnPos, new Vec3(0.5, 65.8, -1.0));
        assert elevatedNorth.withinRange() && approx(Math.abs(elevatedNorth.yRot()), 180.0F)
            && elevatedNorth.xRot() < -35.0F;

        assert KikoItemDrop.Logic.cardinalFacing(0.0F).startsWith("south");
        assert KikoItemDrop.Logic.cardinalFacing(90.0F).startsWith("west");
        assert KikoItemDrop.Logic.cardinalFacing(-90.0F).startsWith("east");
        assert KikoItemDrop.Logic.cardinalFacing(180.0F).startsWith("north");
        assert KikoItemDrop.Logic.cardinalFacing(-180.0F).startsWith("north");
    }

    private static void checkBlockInteract(Path memory, KikoAiConfig ai) throws Exception {
        // 1. 根据眼睛相对方块中心方位自动选择点击面，支持显式朝向覆盖
        BlockPos block = new BlockPos(10, 64, 20);
        assert KikoBlockInteract.Logic.resolveFace(null, new Vec3(8.5, 65.0, 20.5), block) == Direction.WEST;
        assert KikoBlockInteract.Logic.resolveFace(null, new Vec3(12.5, 65.0, 20.5), block) == Direction.EAST;
        assert KikoBlockInteract.Logic.resolveFace(null, new Vec3(10.5, 65.0, 18.5), block) == Direction.NORTH;
        assert KikoBlockInteract.Logic.resolveFace(null, new Vec3(10.5, 65.0, 22.5), block) == Direction.SOUTH;
        assert KikoBlockInteract.Logic.resolveFace(null, new Vec3(10.5, 67.0, 20.5), block) == Direction.UP;
        assert KikoBlockInteract.Logic.resolveFace(null, new Vec3(10.5, 62.0, 20.5), block) == Direction.DOWN;
        assert KikoBlockInteract.Logic.resolveFace(Direction.NORTH, new Vec3(10.5, 67.0, 20.5), block) == Direction.NORTH;

        // 2. 完整方块与下半砖命中点坐标及 4.0 格触达距离校验
        Vec3 eastFull = KikoBlockInteract.Logic.faceHitPoint(block, Direction.EAST);
        assert eastFull.equals(new Vec3(11.0, 64.5, 20.5));
        Vec3 eastSlab = KikoBlockInteract.Logic.faceHitPoint(block, Direction.EAST, new AABB(0, 0, 0, 1, 0.5, 1));
        assert eastSlab.equals(new Vec3(11.0, 64.25, 20.5));
        assert KikoBlockInteract.Logic.isWithinReach(new Vec3(15.0, 64.5, 20.5), eastFull);
        assert !KikoBlockInteract.Logic.isWithinReach(new Vec3(15.01, 64.5, 20.5), eastFull);

        // 3. 长方体展开顺序：右键自底向上、左键自顶向下，层内蛇形遍历
        var rightBox = KikoBlockInteract.Logic.expandBox(0, 10, 0, 1, 11, 1, false);
        assert rightBox.size() == 8 && rightBox.getFirst().getY() == 10 && rightBox.getLast().getY() == 11;
        assert new HashSet<>(rightBox).size() == 8;
        var leftBox = KikoBlockInteract.Logic.expandBox(0, 10, 0, 1, 11, 1, true);
        assert leftBox.size() == 8 && leftBox.getFirst().getY() == 11 && leftBox.getLast().getY() == 10;

        // 4. 手持物品准备：固定快捷栏、已有快捷栏切换、主背包补货、满快捷栏置换、腾出空手及护甲保护
        var inv = new SimpleContainer(41);
        inv.setItem(0, stack64(Items.DIRT, 16));
        inv.setItem(4, stack1(Items.WATER_BUCKET, 1));
        inv.setItem(12, stack1(Items.WATER_BUCKET, 1));
        inv.setItem(36, stack1(Items.DIAMOND_PICKAXE, 1));

        var fixedRes = KikoBlockInteract.Logic.ensureHeldItem(inv, 36, 0, KikoBlockInteract.HandMode.SLOT, null, 7);
        assert fixedRes.ok() && fixedRes.selectedSlot() == 7 && fixedRes.switched() && !fixedRes.pulledFromBag();
        assert !KikoBlockInteract.Logic.ensureHeldItem(inv, 36, 0, KikoBlockInteract.HandMode.SLOT, null, 9).ok();

        var hotbarSwitch = KikoBlockInteract.Logic.ensureHeldItem(inv, 36, 0, KikoBlockInteract.HandMode.ITEM, id("minecraft:water_bucket"), 0);
        assert hotbarSwitch.ok() && hotbarSwitch.selectedSlot() == 4 && hotbarSwitch.switched() && !hotbarSwitch.pulledFromBag();

        inv.setItem(4, stack16(Items.BUCKET, 1));
        var pullEmpty = KikoBlockInteract.Logic.ensureHeldItem(inv, 36, 4, KikoBlockInteract.HandMode.ITEM, id("minecraft:water_bucket"), 0);
        assert pullEmpty.ok() && pullEmpty.selectedSlot() == 1 && pullEmpty.pulledFromBag();
        assert inv.getItem(1).getItem() == Items.WATER_BUCKET && inv.getItem(12).isEmpty();

        var fullBar = new SimpleContainer(36);
        for (int s = 0; s < 9; s++) fullBar.setItem(s, stack64(Items.COBBLESTONE, s + 1));
        fullBar.setItem(20, stack1(Items.DIAMOND_PICKAXE, 1));
        var swapPull = KikoBlockInteract.Logic.ensureHeldItem(fullBar, 36, 2, KikoBlockInteract.HandMode.ITEM, id("minecraft:diamond_pickaxe"), 0);
        assert swapPull.ok() && swapPull.selectedSlot() == 2 && swapPull.pulledFromBag();
        assert fullBar.getItem(2).getItem() == Items.DIAMOND_PICKAXE;
        assert fullBar.getItem(20).getItem() == Items.COBBLESTONE && fullBar.getItem(20).getCount() == 3;

        var emptyHandFullBar = KikoBlockInteract.Logic.ensureHeldItem(fullBar, 36, 0, KikoBlockInteract.HandMode.ITEM, null, 0);
        assert emptyHandFullBar.ok() && emptyHandFullBar.selectedSlot() == 0 && emptyHandFullBar.pulledFromBag();
        assert fullBar.getItem(0).isEmpty() && fullBar.getItem(9).getItem() == Items.COBBLESTONE && fullBar.getItem(9).getCount() == 1;

        var totallyFull = new SimpleContainer(36);
        for (int s = 0; s < 36; s++) totallyFull.setItem(s, stack64(Items.DIRT, 1));
        assert !KikoBlockInteract.Logic.ensureHeldItem(totallyFull, 36, 0, KikoBlockInteract.HandMode.ITEM, null, 0).ok();
        assert !KikoBlockInteract.Logic.ensureHeldItem(inv, 36, 0, KikoBlockInteract.HandMode.ITEM, id("minecraft:diamond_pickaxe"), 0).ok();

        // 5. 交互参数解析与边界拒绝校验
        String waterlogList = """
            {"dimension":"minecraft:overworld","target_mode":"list",
             "positions":[{"x":10,"y":64,"z":20},{"x":11,"y":64,"z":20}],
             "x1":0,"y1":0,"z1":0,"x2":0,"y2":0,"z2":0,
             "face":"auto","hand_mode":"item","item":"minecraft:water_bucket","hotbar_slot":0,
             "button":"right","press_mode":"click","clicks":0,"interval_ticks":4,"hold_ticks":0,
             "stop_on":"state_change","sneak":false}
            """;
        var parsedList = KikoBlockInteract.Logic.parse(JsonParser.parseString(waterlogList).getAsJsonObject());
        assert parsedList.error() == null && parsedList.targets().size() == 2
            && parsedList.explicitFace() == null && parsedList.stopOn() == KikoBlockInteract.StopOn.STATE_CHANGE;

        String mineBox = """
            {"dimension":"","target_mode":"box","positions":[],
             "x1":0,"y1":64,"z1":0,"x2":2,"y2":65,"z2":1,
             "face":"auto","hand_mode":"item","item":"minecraft:diamond_pickaxe","hotbar_slot":0,
             "button":"left","press_mode":"hold","clicks":0,"interval_ticks":0,"hold_ticks":0,
             "stop_on":"block_change","sneak":false}
            """;
        var parsedBox = KikoBlockInteract.Logic.parse(JsonParser.parseString(mineBox).getAsJsonObject());
        assert parsedBox.error() == null && parsedBox.targets().size() == 12
            && parsedBox.targets().getFirst().getY() == 65;

        assert KikoBlockInteract.Logic.parse(JsonParser.parseString(
            waterlogList.replace("\"state_change\"", "\"none\"")).getAsJsonObject()).error() != null;
        assert KikoBlockInteract.Logic.parse(JsonParser.parseString(
            mineBox.replace("\"block_change\"", "\"none\"")).getAsJsonObject()).error() != null;
        assert KikoBlockInteract.Logic.parse(JsonParser.parseString(
            mineBox.replace("\"x2\":2", "\"x2\":200")).getAsJsonObject()).error() != null;
        assert KikoBlockInteract.Logic.parse(JsonParser.parseString(
            waterlogList.replace("[{\"x\":10,\"y\":64,\"z\":20},{\"x\":11,\"y\":64,\"z\":20}]", "[]")).getAsJsonObject()).error() != null;

        // 6. 实体租约、只读分类、中断回执汇总及主代理/分身/只读子代理权限边界
        assert KikoEntityLease.requiresBodyLease("interact_blocks");
        assert !KikoAgent.isReadOnlyTool("interact_blocks");

        var job = new KikoJob<>("player", "含水楼梯", null);
        job.telemetry.recordTool("test", "interact_blocks", "ok", 50, waterlogList,
            "{\"button\":\"right\",\"press_mode\":\"click\",\"targets_total\":2,\"processed\":2,\"states_changed\":2}");
        assert job.formatInterruptedAnswer("请求失败：中断").contains("右键点按交互方块 2/2 格（状态变化 2 格）");

        try (var primaryTools = new KikoTools(memory, ai, (name, input) -> Map.of("ok", true, "tool", name), true);
             var workerTools = KikoTools.forWorker(memory, ai, (name, input) -> Map.of("ok", true, "tool", name), SkillCatalog.load(null), "Kiko_build");
             var researchTools = new KikoTools(memory, ai, (name, input) -> Map.of("ok", true), false)) {
            for (var ts : List.of(primaryTools, workerTools)) {
                var def = ts.definitions(null).stream().filter(d -> "interact_blocks".equals(d.get("name").getAsString())).findFirst().orElse(null);
                assert def != null && def.get("strict").getAsBoolean();
                assert result(ts.call("interact_blocks", waterlogList)).get("ok").getAsBoolean();
                assert result(ts.call("interact_blocks", mineBox)).get("ok").getAsBoolean();
                assert result(ts.call("interact_blocks", waterlogList.replace("\"hotbar_slot\":0", "\"hotbar_slot\":9"))).has("error");
                assert result(ts.call("interact_blocks", mineBox.replace("\"face\":\"auto\"", "\"face\":\"diagonal\""))).has("error");
            }
            assert researchTools.definitions(null).stream().noneMatch(d -> "interact_blocks".equals(d.get("name").getAsString()));
            assert result(researchTools.call("interact_blocks", waterlogList)).has("error");
        }
    }

    private static void checkToolSchemas(Path memory, KikoAiConfig ai) throws Exception {
        var logisticsNames = List.of(
            "put_into_container",
            "batch_take_from_container",
            "container_shulker_transfer",
            "drop_items"
        );

        // 1. 主代理注册全部 4 项物流写工具并执行严格 Schema 校验
        var recordedCalls = new ArrayList<Map.Entry<String, JsonObject>>();
        try (var tools = new KikoTools(memory, ai, (name, input) -> {
            recordedCalls.add(Map.entry(name, input.deepCopy()));
            return Map.of("ok", true, "tool", name);
        }, true)) {
            var defs = tools.definitions(null);
            for (String toolName : logisticsNames) {
                var def = defs.stream()
                    .filter(d -> d.get("name").getAsString().equals(toolName))
                    .findFirst()
                    .orElse(null);
                assert def != null : "missing tool definition: " + toolName;
                assert def.get("strict").getAsBoolean() : "expected strict schema for: " + toolName;
            }

            String validPut = """
                {"dimension": "", "x": 10, "y": 64, "z": -5, "items": [{"item": "minecraft:iron_ingot", "count": 32, "slots": []}]}
                """;
            assert result(tools.call("put_into_container", validPut)).get("ok").getAsBoolean();
            assert recordedCalls.size() == 1 && recordedCalls.getLast().getKey().equals("put_into_container");
            assert recordedCalls.getLast().getValue().get("x").getAsInt() == 10
                && recordedCalls.getLast().getValue().get("z").getAsInt() == -5
                && recordedCalls.getLast().getValue().getAsJsonArray("items").size() == 1;

            String validBatchTake = """
                {"dimension": "", "x": 10, "y": 64, "z": -5, "items": [{"item": "minecraft:iron_ingot", "count": 32, "slots": []}, {"item": "minecraft:redstone", "count": 64, "slots": [18, 19]}]}
                """;
            assert result(tools.call("batch_take_from_container", validBatchTake)).get("ok").getAsBoolean();
            assert recordedCalls.size() == 2 && recordedCalls.getLast().getKey().equals("batch_take_from_container");
            assert recordedCalls.getLast().getValue().getAsJsonArray("items").size() == 2;

            String validShulkerPack = """
                {"direction": "container_to_shulker", "dimension": "", "container_x": 10, "container_y": 64, "container_z": -5, "shulker_location": "kiko_inventory", "shulker_x": 0, "shulker_y": 0, "shulker_z": 0, "shulker_slot": 0, "items": [{"item": "minecraft:iron_ingot", "count": 64, "slots": []}]}
                """;
            assert result(tools.call("container_shulker_transfer", validShulkerPack)).get("ok").getAsBoolean();
            assert recordedCalls.size() == 3 && recordedCalls.getLast().getKey().equals("container_shulker_transfer");
            assert recordedCalls.getLast().getValue().get("direction").getAsString().equals("container_to_shulker")
                && recordedCalls.getLast().getValue().get("shulker_location").getAsString().equals("kiko_inventory")
                && recordedCalls.getLast().getValue().get("shulker_slot").getAsInt() == 0;

            String validShulkerUnpack = """
                {"direction": "shulker_to_container", "dimension": "minecraft:overworld", "container_x": 10, "container_y": 64, "container_z": -5, "shulker_location": "container", "shulker_x": 12, "shulker_y": 64, "shulker_z": -5, "shulker_slot": 3, "items": [{"item": "minecraft:iron_ingot", "count": 32, "slots": [0, 1]}]}
                """;
            assert result(tools.call("container_shulker_transfer", validShulkerUnpack)).get("ok").getAsBoolean();
            assert recordedCalls.size() == 4 && recordedCalls.getLast().getValue().get("shulker_slot").getAsInt() == 3;

            String validDropPlayer = """
                {"items": [{"item": "minecraft:iron_ingot", "count": 16, "slots": []}], "aim_mode": "player", "toward_player": "@s", "target_x": 0, "target_y": 0, "target_z": 0, "yaw": 0, "pitch": 0}
                """;
            assert result(tools.call("drop_items", validDropPlayer)).get("ok").getAsBoolean();
            assert recordedCalls.size() == 5 && recordedCalls.getLast().getKey().equals("drop_items");
            assert recordedCalls.getLast().getValue().get("aim_mode").getAsString().equals("player")
                && recordedCalls.getLast().getValue().get("toward_player").getAsString().equals("@s");

            String validDropCurrent = """
                {"items": [{"item": "minecraft:iron_ingot", "count": 1, "slots": [2]}], "aim_mode": "current", "toward_player": "", "target_x": 0, "target_y": 0, "target_z": 0, "yaw": 0, "pitch": 0}
                """;
            assert result(tools.call("drop_items", validDropCurrent)).get("ok").getAsBoolean();

            String validDropAngles = """
                {"items": [{"item": "minecraft:iron_ingot", "count": 8, "slots": []}], "aim_mode": "angles", "toward_player": "", "target_x": 0, "target_y": 0, "target_z": 0, "yaw": -90.5, "pitch": 45.25}
                """;
            assert result(tools.call("drop_items", validDropAngles)).get("ok").getAsBoolean();

            String validDropPosition = """
                {"items": [{"item": "minecraft:cobblestone", "count": 64, "slots": []}], "aim_mode": "position", "toward_player": "", "target_x": 10, "target_y": 64, "target_z": -5, "yaw": 0, "pitch": 0}
                """;
            assert result(tools.call("drop_items", validDropPosition)).get("ok").getAsBoolean();
            assert recordedCalls.size() == 8;

            // 非法参数必须在进入现场回调前全部拦截
            int beforeInvalid = recordedCalls.size();
            assert result(tools.call("container_shulker_transfer",
                validShulkerPack.replace("\"container_to_shulker\"", "\"swap\""))).has("error");
            assert result(tools.call("container_shulker_transfer",
                validShulkerPack.replace("\"kiko_inventory\"", "\"ender_chest\""))).has("error");
            assert result(tools.call("drop_items",
                validDropPlayer.replace("\"player\"", "\"random\""))).has("error");

            assert result(tools.call("drop_items", validDropAngles.replace("-90.5", "181"))).has("error");
            assert result(tools.call("drop_items", validDropAngles.replace("45.25", "-91"))).has("error");

            assert result(tools.call("put_into_container", validPut.replace("\"count\": 32", "\"count\": 0"))).has("error");
            assert result(tools.call("batch_take_from_container", validBatchTake.replace("\"count\": 32", "\"count\": 0"))).has("error");
            assert result(tools.call("batch_take_from_container", validBatchTake.replace("\"slots\": [18, 19]", "\"slots\": [-1]"))).has("error");
            assert result(tools.call("container_shulker_transfer", validShulkerPack.replace("\"count\": 64", "\"count\": 0"))).has("error");
            assert result(tools.call("drop_items", validDropPlayer.replace("\"count\": 16", "\"count\": 0"))).has("error");

            assert result(tools.call("container_shulker_transfer", validShulkerPack.replace("\"shulker_slot\": 0", "\"shulker_slot\": -1"))).has("error");

            assert result(tools.call("put_into_container",
                "{\"dimension\": \"\", \"x\": 10, \"y\": 64, \"z\": -5, \"items\": [{\"item\": \"minecraft:iron_ingot\", \"count\": 32, \"slots\": []}], \"extra\": true}")).has("error");
            assert result(tools.call("drop_items", validDropPlayer.replace("\"count\": 16", "\"count\": 16, \"slot\": 0"))).has("error");
            assert result(tools.call("put_into_container", validPut.replace("\"slots\": []", "\"slots\": [-1]"))).has("error");
            assert result(tools.call("drop_items", validDropPlayer.replace("\"slots\": []", "\"slots\": [-1]"))).has("error");
            assert result(tools.call("container_shulker_transfer", validShulkerPack.replace("\"shulker_slot\": 0", "\"shulker_slot\": 0, \"extra\": 1"))).has("error");

            assert result(tools.call("put_into_container",
                "{\"x\": 10, \"y\": 64, \"z\": -5, \"items\": [{\"item\": \"minecraft:iron_ingot\", \"count\": 32}]}")).has("error");
            assert result(tools.call("batch_take_from_container",
                "{\"dimension\": \"\", \"x\": 10, \"y\": 64, \"z\": -5, \"items\": [{\"item\": \"minecraft:iron_ingot\"}]}")).has("error");
            assert result(tools.call("drop_items",
                "{\"items\": [{\"item\": \"minecraft:iron_ingot\", \"count\": 16}]}")).has("error");
            assert result(tools.call("container_shulker_transfer",
                "{\"direction\": \"container_to_shulker\", \"dimension\": \"\", \"container_x\": 10, \"container_y\": 64, \"container_z\": -5, \"shulker_location\": \"kiko_inventory\", \"shulker_x\": 0, \"shulker_y\": 0, \"shulker_z\": 0, \"items\": [{\"item\": \"minecraft:iron_ingot\", \"count\": 64}]}")).has("error");

            assert result(tools.call("put_into_container", validPut.replace("\"x\": 10", "\"x\": 10.5"))).has("error");
            assert result(tools.call("drop_items", validDropPosition.replace("\"target_x\": 10", "\"target_x\": 10.5"))).has("error");
            assert result(tools.call("batch_take_from_container",
                "{\"dimension\": \"\", \"x\": 10, \"y\": 64, \"z\": -5, \"items\": \"minecraft:iron_ingot\"}")).has("error");

            assert recordedCalls.size() == beforeInvalid;
        }

        // 2. 只读子代理（primaryAgent = false）绝不暴露或响应写操作工具
        try (var subTools = new KikoTools(memory, ai, (name, input) -> Map.of("ok", true), false)) {
            var subDefs = subTools.definitions(null);
            for (String toolName : logisticsNames) {
                assert subDefs.stream().noneMatch(d -> d.get("name").getAsString().equals(toolName))
                    : "write tool leaked to subagent: " + toolName;
                assert result(subTools.call(toolName, "{}")).has("error");
            }
        }
    }

    private static boolean approx(float actual, float expected) {
        return Float.isFinite(actual) && Math.abs(actual - expected) < 1.0E-3F;
    }
}
