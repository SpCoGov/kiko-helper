package top.spco.kiko.world;

import net.minecraft.SharedConstants;
import net.minecraft.advancements.predicates.DataComponentMatchers;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentExactPredicate;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.Container;
import net.minecraft.world.LockCode;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.component.SeededContainerLoot;
import java.util.List;
import java.util.Map;

/**
 * 容器批量存取与容器-潜影盒双向转运核心逻辑测试。
 */
public final class KikoLogisticsChecks {
    static final DataComponentMap STACK_64 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 64).build();
    static final DataComponentMap STACK_16 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 16).build();
    static final DataComponentMap STACK_1 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 1).build();

    private KikoLogisticsChecks() {}

    public static void check() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        assert KikoContainerOps.MAX_BATCH_ITEMS == 36;
        assert KikoContainerOps.MAX_SHULKER_TRANSFER_ITEMS == 27;

        checkPutIntoContainer();
        checkBatchTake();
        checkContainerShulkerTransfer();
    }

    private static void checkPutIntoContainer() {
        // 1. 从 41 槽玩家背包（0..35 主背包、36..39 护甲栏、40 副手）向容器批量存物
        var playerInv = new SimpleContainer(41);
        playerInv.setItem(0, stack64(Items.IRON_INGOT, 20));
        playerInv.setItem(5, named(stack64(Items.IRON_INGOT, 10), "精铁"));
        playerInv.setItem(10, stack16(Items.ENDER_PEARL, 12));
        playerInv.setItem(11, stack16(Items.ENDER_PEARL, 10));
        // 护甲栏 36..39 绝不能被脱下存入容器
        playerInv.setItem(36, stack64(Items.IRON_INGOT, 64));
        playerInv.setItem(37, stack16(Items.ENDER_PEARL, 16));
        playerInv.setItem(38, stack64(Items.DIAMOND, 64));
        playerInv.setItem(39, stack64(Items.IRON_INGOT, 32));
        // 副手槽位 40 允许参与存物
        playerInv.setItem(40, stack64(Items.IRON_INGOT, 15));

        var chest = new SimpleContainer(4);
        var putRes = KikoContainerOps.Ops.put(playerInv, 36, 40, chest, false, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 60),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:ender_pearl"), 22),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:diamond"), 10)
        ));
        assert putRes.error() == null;
        assert putRes.totalRequested() == 92 && putRes.totalMoved() == 67 && putRes.totalRemaining() == 25;
        assert putRes.results().size() == 3;
        assert putRes.results().get(0).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:iron_ingot", 60, 45, 15));
        assert putRes.results().get(0).toMap().equals(Map.of(
            "item", "minecraft:iron_ingot", "requested", 60, "moved", 45, "remaining", 15));
        assert putRes.results().get(1).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:ender_pearl", 22, 22, 0));
        assert putRes.results().get(2).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:diamond", 10, 0, 10));

        // 主背包与副手已清空，自定义名称与 16 堆叠上限（16 + 6）均完整保留
        assert playerInv.getItem(0).isEmpty() && playerInv.getItem(5).isEmpty() && playerInv.getItem(40).isEmpty();
        assert playerInv.getItem(10).isEmpty() && playerInv.getItem(11).isEmpty();
        assert countItem(chest, 0, 4, Items.IRON_INGOT) == 45;
        assert countNamedItem(chest, 0, 4, Items.IRON_INGOT, "精铁") == 10;
        assert countItem(chest, 0, 4, Items.ENDER_PEARL) == 22;
        assert chest.getItem(2).getCount() == 16 && chest.getItem(3).getCount() == 6;
        assert countItem(chest, 0, 4, Items.DIAMOND) == 0;

        assert playerInv.getItem(36).getItem() == Items.IRON_INGOT && playerInv.getItem(36).getCount() == 64;
        assert playerInv.getItem(37).getItem() == Items.ENDER_PEARL && playerInv.getItem(37).getCount() == 16;
        assert playerInv.getItem(38).getItem() == Items.DIAMOND && playerInv.getItem(38).getCount() == 64;
        assert playerInv.getItem(39).getItem() == Items.IRON_INGOT && playerInv.getItem(39).getCount() == 32;

        // 2. 目标容器满载溢出时，未搬入物品安全保留在源背包中
        var overflowSource = new SimpleContainer(41);
        overflowSource.setItem(0, stack16(Items.ENDER_PEARL, 16));
        overflowSource.setItem(1, stack16(Items.ENDER_PEARL, 16));
        overflowSource.setItem(2, stack64(Items.GOLD_INGOT, 20));
        var tinyTarget = new SimpleContainer(2);
        tinyTarget.setItem(0, stack16(Items.ENDER_PEARL, 10));

        var overflowRes = KikoContainerOps.Ops.put(overflowSource, 36, 40, tinyTarget, false, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:ender_pearl"), 30),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:gold_ingot"), 20)
        ));
        assert overflowRes.error() == null;
        assert overflowRes.totalRequested() == 50 && overflowRes.totalMoved() == 22 && overflowRes.totalRemaining() == 28;
        assert overflowRes.results().get(0).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:ender_pearl", 30, 22, 8));
        assert overflowRes.results().get(1).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:gold_ingot", 20, 0, 20));
        assert tinyTarget.getItem(0).getCount() == 16 && tinyTarget.getItem(1).getCount() == 16;
        assert countItem(overflowSource, 0, 36, Items.ENDER_PEARL) == 10;
        assert overflowSource.getItem(2).getCount() == 20;

        // 3. 目标为已放置潜影盒方块时：原子拒绝混入普通或染色潜影盒物品
        var shulkerSource = new SimpleContainer(41);
        shulkerSource.setItem(0, stack64(Items.IRON_INGOT, 32));
        shulkerSource.setItem(1, shulker(Items.SHULKER_BOX, 1));
        shulkerSource.setItem(2, shulker(redShulkerItem(), 1));
        var placedShulker = new SimpleContainer(27);

        var rejectPlain = KikoContainerOps.Ops.put(shulkerSource, 36, 40, placedShulker, true, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:shulker_box"), 1)
        ));
        assert rejectPlain.error() != null && rejectPlain.totalMoved() == 0;
        assert shulkerSource.getItem(0).getCount() == 32 && shulkerSource.getItem(1).getCount() == 1;
        assert placedShulker.isEmpty();

        var rejectDyed = KikoContainerOps.Ops.put(shulkerSource, 36, 40, placedShulker, true, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 1)
        ));
        assert rejectDyed.error() != null && rejectDyed.totalMoved() == 0;
        assert shulkerSource.getItem(0).getCount() == 32 && shulkerSource.getItem(2).getCount() == 1;
        assert placedShulker.isEmpty();

        // 普通物品可正常存入已放置潜影盒方块
        var allowNormal = KikoContainerOps.Ops.put(shulkerSource, 36, 40, placedShulker, true, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16)
        ));
        assert allowNormal.error() == null && allowNormal.totalMoved() == 16 && allowNormal.totalRemaining() == 0;
        assert shulkerSource.getItem(0).getCount() == 16 && placedShulker.getItem(0).getCount() == 16;

        assert KikoContainerOps.Ops.put(shulkerSource, 36, 40, placedShulker, false, List.of()).error() != null;
        assert KikoContainerOps.Ops.put(shulkerSource, 36, 40, placedShulker, false, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 0))).error() != null;

        // 按槽位定向存入：仅存入指定槽位潜影盒与副手物品，原子拒绝护甲槽或潜影盒套娃
        var bagWithBoxes = new SimpleContainer(41);
        bagWithBoxes.setItem(0, named(shulker(redShulkerItem(), 1), "保留红盒"));
        bagWithBoxes.setItem(4, named(shulker(redShulkerItem(), 1), "存入黑盒"));
        bagWithBoxes.setItem(40, stack64(Items.IRON_INGOT, 10));
        var destChest = new SimpleContainer(27);
        var slotPut = KikoContainerOps.Ops.put(bagWithBoxes, 36, 40, destChest, false, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 1, List.of(4)),
            new KikoContainerOps.Ops.ItemRequest(null, 6, List.of(40))
        ));
        assert slotPut.error() == null && slotPut.totalMoved() == 7 && !bagWithBoxes.getItem(0).isEmpty()
            && bagWithBoxes.getItem(4).isEmpty() && bagWithBoxes.getItem(40).getCount() == 4;
        assert destChest.getItem(0).get(DataComponents.CUSTOM_NAME).getString().equals("存入黑盒");
        assert destChest.getItem(1).getItem() == Items.IRON_INGOT && destChest.getItem(1).getCount() == 6;
        assert KikoContainerOps.Ops.put(bagWithBoxes, 36, 40, destChest, false, List.of(
            new KikoContainerOps.Ops.ItemRequest(null, 1, List.of(36))
        )).error() != null;
        assert KikoContainerOps.Ops.put(bagWithBoxes, 36, 40, placedShulker, true, List.of(
            new KikoContainerOps.Ops.ItemRequest(null, 1, List.of(0))
        )).error() != null && !bagWithBoxes.getItem(0).isEmpty();
    }

    private static void checkBatchTake() {
        var chest = new SimpleContainer(27);
        chest.setItem(0, named(stack64(Items.IRON_INGOT, 10), "精铁"));
        chest.setItem(1, stack64(Items.IRON_INGOT, 30));
        chest.setItem(2, stack64(Items.REDSTONE, 50));
        chest.setItem(3, stack16(Items.ENDER_PEARL, 16));
        chest.setItem(4, stack16(Items.ENDER_PEARL, 8));
        chest.setItem(5, stack64(Items.EMERALD, 5));

        // 目标容器共 6 槽但仅开放前 5 个存储槽（槽位 5 作为非存储栏卫兵）
        var bag = new SimpleContainer(6);
        bag.setItem(0, stack64(Items.IRON_INGOT, 50));

        var res = KikoContainerOps.Ops.batchTake(chest, bag, 5, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 40),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:emerald"), 12),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:ender_pearl"), 20),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:redstone"), 32)
        ));
        assert res.error() == null;
        assert res.totalRequested() == 104 && res.totalMoved() == 61 && res.totalRemaining() == 43;
        assert res.results().size() == 4;
        assert res.results().get(0).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:iron_ingot", 40, 40, 0));
        assert res.results().get(1).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:emerald", 12, 5, 7));
        assert res.results().get(2).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:ender_pearl", 20, 16, 4));
        assert res.results().get(3).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:redstone", 32, 0, 32));
        assert res.results().get(1).toMap().equals(Map.of(
            "item", "minecraft:emerald", "requested", 12, "moved", 5, "remaining", 7));

        assert bag.getItem(0).getCount() == 64 && bag.getItem(0).get(DataComponents.CUSTOM_NAME) == null;
        assert bag.getItem(1).getCount() == 10
            && bag.getItem(1).get(DataComponents.CUSTOM_NAME).getString().equals("精铁");
        assert bag.getItem(2).getCount() == 16;
        assert bag.getItem(3).getItem() == Items.EMERALD && bag.getItem(3).getCount() == 5;
        assert bag.getItem(4).getItem() == Items.ENDER_PEARL && bag.getItem(4).getCount() == 16;
        assert bag.getItem(5).isEmpty();

        assert countItem(chest, 0, 27, Items.IRON_INGOT) == 0;
        assert countItem(chest, 0, 27, Items.EMERALD) == 0;
        assert countItem(chest, 0, 27, Items.ENDER_PEARL) == 8;
        assert countItem(chest, 0, 27, Items.REDSTONE) == 50;

        assert KikoContainerOps.Ops.batchTake(chest, bag, 5, List.of()).error() != null;

        // 按槽位定向批量取物：挑出特定同色潜影盒并原子拒绝越界槽位
        var shulkerChest = new SimpleContainer(27);
        shulkerChest.setItem(0, named(shulker(redShulkerItem(), 1), "红A"));
        shulkerChest.setItem(1, named(shulker(redShulkerItem(), 1), "红B"));
        shulkerChest.setItem(2, named(shulker(redShulkerItem(), 1), "红C"));
        shulkerChest.setItem(10, named(shulker(redShulkerItem(), 1), "黑A"));
        shulkerChest.setItem(11, named(shulker(redShulkerItem(), 1), "黑B"));
        shulkerChest.setItem(15, stack64(Items.IRON_INGOT, 20));
        var pickBag = new SimpleContainer(6);
        var slotRes = KikoContainerOps.Ops.batchTake(shulkerChest, pickBag, 6, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 1, List.of(1)),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 2, List.of(10, 11)),
            new KikoContainerOps.Ops.ItemRequest(null, 12, List.of(15))
        ));
        assert slotRes.error() == null && slotRes.totalMoved() == 15 && slotRes.totalRemaining() == 0;
        assert !shulkerChest.getItem(0).isEmpty() && shulkerChest.getItem(1).isEmpty() && !shulkerChest.getItem(2).isEmpty();
        assert shulkerChest.getItem(10).isEmpty() && shulkerChest.getItem(11).isEmpty() && shulkerChest.getItem(15).getCount() == 8;
        assert pickBag.getItem(0).get(DataComponents.CUSTOM_NAME).getString().equals("红B");
        assert pickBag.getItem(1).get(DataComponents.CUSTOM_NAME).getString().equals("黑A");
        assert pickBag.getItem(2).get(DataComponents.CUSTOM_NAME).getString().equals("黑B");
        assert pickBag.getItem(3).getItem() == Items.IRON_INGOT && pickBag.getItem(3).getCount() == 12;

        var badSlot = KikoContainerOps.Ops.batchTake(shulkerChest, pickBag, 6, List.of(
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 1, List.of(0)),
            new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 1, List.of(27))
        ));
        assert badSlot.error() != null && badSlot.totalMoved() == 0 && !shulkerChest.getItem(0).isEmpty();
        assert KikoContainerOps.Ops.batchTake(shulkerChest, pickBag, 6, List.of(
            new KikoContainerOps.Ops.ItemRequest(null, 1, List.of())
        )).error() != null;
    }

    private static void checkContainerShulkerTransfer() {
        // A. 容器装入独立背包中的潜影盒（container_to_shulker）
        var chest = new SimpleContainer(27);
        chest.setItem(0, stack64(Items.IRON_INGOT, 40));
        chest.setItem(1, named(stack16(Items.ENDER_PEARL, 12), "回城珍珠"));
        chest.setItem(2, stack16(Items.ENDER_PEARL, 10));
        chest.setItem(3, stack1(Items.DIAMOND_SWORD, 1));
        chest.setItem(4, shulker(Items.SHULKER_BOX, 1));
        chest.setItem(5, shulker(redShulkerItem(), 1));

        var kikoBag = new SimpleContainer(36);
        kikoBag.setItem(0, shulker(Items.SHULKER_BOX, 1));

        // 批次包含普通或染色潜影盒时整批原子拒绝
        var nestedPlain = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", chest, false, kikoBag, 36, 0, false,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:shulker_box"), 1)
            ), null);
        assert nestedPlain.error() != null && nestedPlain.totalMoved() == 0;
        assert chest.getItem(0).getCount() == 40 && KikoWorld.ShulkerItems.load(kikoBag.getItem(0)).isEmpty();

        var nestedDyed = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", chest, false, kikoBag, 36, 0, false,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:red_shulker_box"), 1)
            ), null);
        assert nestedDyed.error() != null && nestedDyed.totalMoved() == 0;
        assert chest.getItem(0).getCount() == 40 && KikoWorld.ShulkerItems.load(kikoBag.getItem(0)).isEmpty();

        // 多物品混合装盒：64 堆叠 + 命名 16 堆叠 + 普通 16 堆叠 + 不可堆叠工具
        var packRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", chest, false, kikoBag, 36, 0, false,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 32),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:ender_pearl"), 20),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:diamond_sword"), 2)
            ), null);
        assert packRes.error() == null;
        assert packRes.slot() == 0 && packRes.shulkerItem().equals("minecraft:shulker_box");
        assert packRes.usedSlots() == 4;
        assert packRes.totalRequested() == 54 && packRes.totalMoved() == 53 && packRes.totalRemaining() == 1;
        assert packRes.results().get(0).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:iron_ingot", 32, 32, 0));
        assert packRes.results().get(1).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:ender_pearl", 20, 20, 0));
        assert packRes.results().get(2).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:diamond_sword", 2, 1, 1));
        assert kikoBag.getItem(0).get(DataComponents.CONTAINER) != null;

        var packedBox = KikoWorld.ShulkerItems.load(kikoBag.getItem(0));
        assert countItem(packedBox, 0, 27, Items.IRON_INGOT) == 32;
        assert countNamedItem(packedBox, 0, 27, Items.ENDER_PEARL, "回城珍珠") == 12;
        assert countItem(packedBox, 0, 27, Items.ENDER_PEARL) == 20;
        assert countItem(packedBox, 0, 27, Items.DIAMOND_SWORD) == 1;
        assert chest.getItem(0).getCount() == 8 && chest.getItem(1).isEmpty()
            && chest.getItem(2).getCount() == 2 && chest.getItem(3).isEmpty();

        // 27 槽位上限校验（不可堆叠钻石剑）
        var swordChest = new SimpleContainer(30);
        for (int i = 0; i < 30; i++) {
            swordChest.setItem(i, stack1(Items.DIAMOND_SWORD, 1));
        }
        var swordBag = new SimpleContainer(4);
        swordBag.setItem(0, shulker(Items.SHULKER_BOX, 1));
        var capRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", swordChest, false, swordBag, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:diamond_sword"), 30)), null);
        assert capRes.error() == null && capRes.usedSlots() == 27
            && capRes.totalMoved() == 27 && capRes.totalRemaining() == 3;
        assert countItem(swordChest, 0, 30, Items.DIAMOND_SWORD) == 3;

        // Carpet 空潜影盒堆叠（count = 3）装物时自动拆分出一个独立槽位，杜绝刷物品
        var stackedHost = new SimpleContainer(4);
        stackedHost.setItem(0, shulker(Items.SHULKER_BOX, 3));
        var supplyChest = new SimpleContainer(27);
        supplyChest.setItem(0, stack64(Items.IRON_INGOT, 20));
        supplyChest.setItem(1, stack64(Items.COBBLESTONE, 10));

        var splitRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", supplyChest, false, stackedHost, 4, 0, false,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 20),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:cobblestone"), 10)
            ), null);
        assert splitRes.error() == null && splitRes.slot() == 1 && splitRes.usedSlots() == 2
            && splitRes.totalMoved() == 30 && splitRes.totalRemaining() == 0;
        assert stackedHost.getItem(0).getCount() == 2 && KikoWorld.ShulkerItems.load(stackedHost.getItem(0)).isEmpty();
        assert stackedHost.getItem(1).getCount() == 1;
        var splitBox = KikoWorld.ShulkerItems.load(stackedHost.getItem(1));
        assert countItem(splitBox, 0, 27, Items.IRON_INGOT) == 20
            && countItem(splitBox, 0, 27, Items.COBBLESTONE) == 10;

        // 宿主背包无空槽可供拆分堆叠空潜影盒时安全拒绝
        var fullStackedHost = new SimpleContainer(2);
        fullStackedHost.setItem(0, shulker(Items.SHULKER_BOX, 3));
        fullStackedHost.setItem(1, stack64(Items.DIRT, 1));
        var extraChest = new SimpleContainer(9);
        extraChest.setItem(0, stack64(Items.IRON_INGOT, 16));
        var noSlotRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", extraChest, false, fullStackedHost, 2, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16)), null);
        assert noSlotRes.error() != null && noSlotRes.totalMoved() == 0;
        assert extraChest.getItem(0).getCount() == 16 && fullStackedHost.getItem(0).getCount() == 3;

        // 指定槽位容器 <-> 潜影盒双向装卸及禁止自装盒
        var namedChest = new SimpleContainer(9);
        namedChest.setItem(0, named(stack64(Items.IRON_INGOT, 5), "普通"));
        namedChest.setItem(3, named(stack64(Items.IRON_INGOT, 7), "精选"));
        namedChest.setItem(8, shulker(Items.SHULKER_BOX, 1));
        var slotPack = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", namedChest, false, namedChest, 9, 8, true,
            List.of(new KikoContainerOps.Ops.ItemRequest(null, 7, List.of(3))), null);
        assert slotPack.error() == null && slotPack.totalMoved() == 7
            && namedChest.getItem(0).getCount() == 5 && namedChest.getItem(3).isEmpty();
        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", namedChest, false, namedChest, 9, 8, true,
            List.of(new KikoContainerOps.Ops.ItemRequest(null, 1, List.of(8))), null).error() != null;
        var slotUnpack = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", namedChest, false, namedChest, 9, 8, true,
            List.of(new KikoContainerOps.Ops.ItemRequest(null, 4, List.of(0))), null);
        assert slotUnpack.error() == null && slotUnpack.totalMoved() == 4
            && countNamedItem(namedChest, 0, 8, Items.IRON_INGOT, "精选") == 4;

        // 拒绝非空潜影盒堆叠、上锁潜影盒与未开战利品表潜影盒
        var nonEmptyStackedHost = new SimpleContainer(4);
        nonEmptyStackedHost.setItem(0, shulker(Items.SHULKER_BOX, 2, stack64(Items.GOLD_INGOT, 5)));
        var nonEmptyReject = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", extraChest, false, nonEmptyStackedHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16)), null);
        assert nonEmptyReject.error() != null && nonEmptyReject.totalMoved() == 0;
        assert extraChest.getItem(0).getCount() == 16 && nonEmptyStackedHost.getItem(0).getCount() == 2;

        var lockedHost = new SimpleContainer(4);
        var lockedShulker = shulker(Items.SHULKER_BOX, 1, stack64(Items.GOLD_INGOT, 8));
        var lock = new LockCode(ItemPredicate.Builder.item()
            .withComponents(new DataComponentMatchers(
                DataComponentExactPredicate.expect(DataComponents.CUSTOM_NAME, Component.literal("密匙")),
                Map.of()))
            .build());
        assert !lock.equals(LockCode.NO_LOCK);
        lockedShulker.set(DataComponents.LOCK, lock);
        lockedHost.setItem(0, lockedShulker);

        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", extraChest, false, lockedHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 8)), null).error() != null;
        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", extraChest, false, lockedHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:gold_ingot"), 8)), null).error() != null;
        assert extraChest.getItem(0).getCount() == 16;

        var lootHost = new SimpleContainer(4);
        var lootShulker = shulker(Items.SHULKER_BOX, 1);
        lootShulker.set(DataComponents.CONTAINER_LOOT, new SeededContainerLoot(
            ResourceKey.create(Registries.LOOT_TABLE, id("minecraft:chests/simple_dungeon")), 12345L));
        lootHost.setItem(0, lootShulker);

        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", extraChest, false, lootHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 8)), null).error() != null;
        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", extraChest, false, lootHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 8)), null).error() != null;
        assert extraChest.getItem(0).getCount() == 16;

        // B. 同一容器原地装盒（sameContainer = true）及堆叠空潜影盒原地拆分
        var selfPackChest = new SimpleContainer(27);
        selfPackChest.setItem(0, shulker(Items.SHULKER_BOX, 1));
        selfPackChest.setItem(1, stack64(Items.IRON_INGOT, 32));
        selfPackChest.setItem(2, stack64(Items.COBBLESTONE, 40));

        var selfPackRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", selfPackChest, false, selfPackChest, 27, 0, true,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 20),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:cobblestone"), 40)
            ), null);
        assert selfPackRes.error() == null && selfPackRes.slot() == 0 && selfPackRes.usedSlots() == 2
            && selfPackRes.totalMoved() == 60 && selfPackRes.totalRemaining() == 0;
        assert KikoWorld.ShulkerItems.isShulkerBox(selfPackChest.getItem(0)) && selfPackChest.getItem(0).getCount() == 1;
        assert selfPackChest.getItem(1).getCount() == 12 && selfPackChest.getItem(2).isEmpty();
        var selfPackedBox = KikoWorld.ShulkerItems.load(selfPackChest.getItem(0));
        assert countItem(selfPackedBox, 0, 27, Items.IRON_INGOT) == 20
            && countItem(selfPackedBox, 0, 27, Items.COBBLESTONE) == 40;

        var selfSplitChest = new SimpleContainer(27);
        selfSplitChest.setItem(0, shulker(Items.SHULKER_BOX, 3));
        selfSplitChest.setItem(1, stack64(Items.IRON_INGOT, 10));
        selfSplitChest.setItem(3, stack64(Items.IRON_INGOT, 15));

        var selfSplitRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", selfSplitChest, false, selfSplitChest, 27, 0, true,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 25)), null);
        assert selfSplitRes.error() == null && selfSplitRes.slot() == 2 && selfSplitRes.totalMoved() == 25;
        assert selfSplitChest.getItem(0).getCount() == 2 && KikoWorld.ShulkerItems.load(selfSplitChest.getItem(0)).isEmpty();
        assert selfSplitChest.getItem(1).isEmpty() && selfSplitChest.getItem(3).isEmpty();
        assert KikoWorld.ShulkerItems.isShulkerBox(selfSplitChest.getItem(2)) && selfSplitChest.getItem(2).getCount() == 1;
        assert countItem(KikoWorld.ShulkerItems.load(selfSplitChest.getItem(2)), 0, 27, Items.IRON_INGOT) == 25;

        // C. 潜影盒卸货至独立容器（shulker_to_container）
        var unpackHost = new SimpleContainer(4);
        unpackHost.setItem(0, shulker(Items.SHULKER_BOX, 1,
            named(stack64(Items.IRON_INGOT, 10), "精铁"),
            stack64(Items.IRON_INGOT, 30),
            stack64(Items.REDSTONE, 40)));
        var smallWorldChest = new SimpleContainer(2);
        smallWorldChest.setItem(0, stack64(Items.IRON_INGOT, 50));

        var unpackRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", smallWorldChest, false, unpackHost, 4, 0, false,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 40),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:redstone"), 40)
            ), null);
        assert unpackRes.error() == null && unpackRes.slot() == 0 && unpackRes.usedSlots() == 2;
        assert unpackRes.totalRequested() == 80 && unpackRes.totalMoved() == 24 && unpackRes.totalRemaining() == 56;
        assert unpackRes.results().get(0).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:iron_ingot", 40, 24, 16));
        assert unpackRes.results().get(1).equals(new KikoContainerOps.Ops.ItemOutcome("minecraft:redstone", 40, 0, 40));
        assert smallWorldChest.getItem(0).getCount() == 64 && smallWorldChest.getItem(0).get(DataComponents.CUSTOM_NAME) == null;
        assert smallWorldChest.getItem(1).getCount() == 10
            && smallWorldChest.getItem(1).get(DataComponents.CUSTOM_NAME).getString().equals("精铁");
        var remainingBox = KikoWorld.ShulkerItems.load(unpackHost.getItem(0));
        assert countItem(remainingBox, 0, 27, Items.IRON_INGOT) == 16
            && countItem(remainingBox, 0, 27, Items.REDSTONE) == 40;

        var stackedUnpackHost = new SimpleContainer(4);
        stackedUnpackHost.setItem(0, shulker(Items.SHULKER_BOX, 2, stack64(Items.IRON_INGOT, 16)));
        var emptyChest = new SimpleContainer(27);
        var rejectStackedUnpack = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", emptyChest, false, stackedUnpackHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 16)), null);
        assert rejectStackedUnpack.error() != null && rejectStackedUnpack.totalMoved() == 0;
        assert emptyChest.isEmpty() && stackedUnpackHost.getItem(0).getCount() == 2;

        var placedTarget = new SimpleContainer(27);
        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", placedTarget, true, unpackHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:shulker_box"), 1)), null).error() != null;
        var unpackToPlaced = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", placedTarget, true, unpackHost, 4, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:redstone"), 20)), null);
        assert unpackToPlaced.error() == null && unpackToPlaced.totalMoved() == 20 && unpackToPlaced.usedSlots() == 2;
        assert countItem(placedTarget, 0, 27, Items.REDSTONE) == 20;

        // D. 同一容器内原地卸盒（sameContainer = true）绝不覆盖潜影盒自身槽位
        var selfUnpackChest = new SimpleContainer(27);
        selfUnpackChest.setItem(0, shulker(Items.SHULKER_BOX, 1,
            stack64(Items.IRON_INGOT, 32),
            stack64(Items.GOLD_INGOT, 16)));
        selfUnpackChest.setItem(1, stack64(Items.COBBLESTONE, 10));

        var selfUnpackRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", selfUnpackChest, false, selfUnpackChest, 27, 0, true,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 32),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:gold_ingot"), 16)
            ), null);
        assert selfUnpackRes.error() == null && selfUnpackRes.slot() == 0 && selfUnpackRes.usedSlots() == 0
            && selfUnpackRes.totalMoved() == 48 && selfUnpackRes.totalRemaining() == 0;
        assert KikoWorld.ShulkerItems.isShulkerBox(selfUnpackChest.getItem(0))
            && KikoWorld.ShulkerItems.load(selfUnpackChest.getItem(0)).isEmpty();
        assert selfUnpackChest.getItem(1).getItem() == Items.COBBLESTONE && selfUnpackChest.getItem(1).getCount() == 10;
        assert countItem(selfUnpackChest, 1, 27, Items.IRON_INGOT) == 32;
        assert countItem(selfUnpackChest, 1, 27, Items.GOLD_INGOT) == 16;

        var tightSelfChest = new SimpleContainer(2);
        tightSelfChest.setItem(0, shulker(Items.SHULKER_BOX, 1,
            stack64(Items.IRON_INGOT, 32),
            stack64(Items.GOLD_INGOT, 16)));
        var tightRes = KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "shulker_to_container", tightSelfChest, false, tightSelfChest, 2, 0, true,
            List.of(
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 32),
                new KikoContainerOps.Ops.ItemRequest(id("minecraft:gold_ingot"), 16)
            ), null);
        assert tightRes.error() == null && tightRes.totalMoved() == 32 && tightRes.totalRemaining() == 16
            && tightRes.usedSlots() == 1;
        assert KikoWorld.ShulkerItems.isShulkerBox(tightSelfChest.getItem(0));
        assert tightSelfChest.getItem(1).getItem() == Items.IRON_INGOT && tightSelfChest.getItem(1).getCount() == 32;
        assert countItem(KikoWorld.ShulkerItems.load(tightSelfChest.getItem(0)), 0, 27, Items.GOLD_INGOT) == 16;

        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "swap", emptyChest, false, kikoBag, 36, 0, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 1)), null).error() != null;
        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", emptyChest, false, kikoBag, 36, -1, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 1)), null).error() != null;
        assert KikoContainerOps.Ops.transferBetweenContainerAndShulker(
            "container_to_shulker", emptyChest, false, kikoBag, 36, 5, false,
            List.of(new KikoContainerOps.Ops.ItemRequest(id("minecraft:iron_ingot"), 1)), null).error() != null;
    }

    static Identifier id(String raw) {
        return Identifier.parse(raw);
    }

    static Item redShulkerItem() {
        return BuiltInRegistries.ITEM.getValue(Identifier.parse("minecraft:red_shulker_box"));
    }

    static ItemStack stack64(Item item, int count) {
        return new ItemStack(Holder.direct(item, STACK_64), count);
    }

    static ItemStack stack16(Item item, int count) {
        return new ItemStack(Holder.direct(item, STACK_16), count);
    }

    static ItemStack stack1(Item item, int count) {
        return new ItemStack(Holder.direct(item, STACK_1), count);
    }

    static ItemStack named(ItemStack stack, String name) {
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    static ItemStack shulker(Item shulkerItem, int count, ItemStack... contents) {
        var stack = new ItemStack(Holder.direct(shulkerItem, count > 1 ? STACK_64 : STACK_1), count);
        if (contents.length > 0) {
            stack.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(contents)));
        }
        return stack;
    }

    static int countItem(Container container, int start, int endExclusive, Item item) {
        int total = 0;
        for (int i = start; i < endExclusive; i++) {
            var stack = container.getItem(i);
            if (!stack.isEmpty() && stack.getItem() == item) total += stack.getCount();
        }
        return total;
    }

    static int countNamedItem(Container container, int start, int endExclusive, Item item, String customName) {
        int total = 0;
        for (int i = start; i < endExclusive; i++) {
            var stack = container.getItem(i);
            if (stack.isEmpty() || stack.getItem() != item) continue;
            var name = stack.get(DataComponents.CUSTOM_NAME);
            if (name != null && name.getString().equals(customName)) total += stack.getCount();
        }
        return total;
    }
}
