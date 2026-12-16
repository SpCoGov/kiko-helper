package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.item.ThrowablePotionItem;
import net.minecraft.world.item.component.Consumable;
import top.spco.kiko.KikoPlayer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 每次只对指定的一格发起一次原版使用。食物、药效和容器返还由服务器的实体刻处理。 */
public final class KikoConsume {
    private static final Map<KikoPlayer, KikoConsume> ACTIVE = new HashMap<>();

    private final KikoPlayer actor;
    private final int slot;
    private final int selected;
    private final InteractionHand hand;
    private final ItemStack before;
    private final int usesBefore;
    private final int foodBefore;
    private final CompletableFuture<Object> result = new CompletableFuture<>();
    private long ticksLeft;

    private KikoConsume(KikoPlayer actor, int slot, ItemStack stack) {
        this.actor = actor;
        this.slot = slot;
        selected = actor.getInventory().getSelectedSlot();
        hand = slot == Inventory.SLOT_OFFHAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        before = stack.copy();
        usesBefore = actor.getStats().getValue(Stats.ITEM_USED, stack.getItem());
        foodBefore = actor.getFoodData().getFoodLevel();
        ticksLeft = stack.getUseDuration(actor) + 20L;
    }

    public static boolean active(KikoPlayer actor) {
        return ACTIVE.containsKey(actor);
    }

    static boolean validSlot(int slot) {
        return slot >= 0 && slot < Inventory.INVENTORY_SIZE || slot == Inventory.SLOT_OFFHAND;
    }

    static Consumable consumable(ItemStack stack) {
        if (stack.isEmpty() || stack.getItem() instanceof ThrowablePotionItem) return null;
        var use = stack.get(DataComponents.CONSUMABLE);
        if (use == null || (use.animation() != ItemUseAnimation.EAT && use.animation() != ItemUseAnimation.DRINK)) return null;
        return use;
    }

    public static Object start(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        var server = source.getServer();
        var players = server.getPlayerList();
        var requester = source.getPlayer();
        if (requester != null && players.getPlayer(requester.getUUID()) == null) return Map.of("error", "提问者已离线。");
        if (actor == null || !actor.isAlive() || !actor.hasSession() || players.getPlayer(actor.getUUID()) != actor) {
            return Map.of("error", "麦泽尚未就位。");
        }
        if (actor.isSpectator()) return Map.of("error", "旁观模式无法进食或饮用。");
        if (active(actor) || actor.isUsingItem()) return Map.of("error", "当前正在使用其他物品。");

        Integer slot = KikoWorldJson.intArg(args, "slot");
        if (slot == null || !validSlot(slot)) return Map.of("error", "请选择背包格 0–35 或副手 40。");
        var inv = actor.getInventory();
        ItemStack stack = inv.getItem(slot);
        var id = Identifier.tryParse(KikoWorldJson.stringArg(args, "item", ""));
        if (stack.isEmpty() || !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(id)) {
            return Map.of("error", "该格为空或物品不符，请用 get_kiko_inventory 重新核对。");
        }
        var use = consumable(stack);
        if (use == null || !stack.isItemEnabled(actor.level().enabledFeatures())) {
            return Map.of("error", "该物品不能直接吃或喝。");
        }
        if (!use.canConsume(actor, stack)) {
            return Map.of("error", "当前已吃饱，原版不允许食用该物品。", "food_level", actor.getFoodData().getFoodLevel());
        }
        if (actor.getCooldowns().isOnCooldown(stack)) return Map.of("error", "该物品正在冷却。");
        var remainder = stack.get(DataComponents.USE_REMAINDER);
        if (remainder != null && stack.getCount() > 1 && !actor.hasInfiniteMaterials()
            && inv.getFreeSlot() < 0 && inv.getSlotWithRemainingSpace(remainder.convertInto().create()) < 0) {
            return Map.of("error", "背包放不下使用后返还的容器，请先腾出空间。");
        }

        KikoBlockInteract.cancel(actor);
        KikoVillagers.cancel(actor);
        KikoNavigator.cancel(actor);
        var session = new KikoConsume(actor, slot, stack);
        ACTIVE.put(actor, session);
        session.result.whenComplete((value, failure) -> {
            if (!session.result.isCancelled()) return;
            Runnable stop = () -> {
                if (ACTIVE.get(actor) == session) cancel(actor);
            };
            if (server.isSameThread()) stop.run();
            else server.execute(stop);
        });
        try {
            if (Inventory.isHotbarSlot(slot)) inv.setSelectedSlot(slot);
            else if (slot != Inventory.SLOT_OFFHAND) swap(inv, slot, session.selected);
            actor.inventoryMenu.broadcastChanges();
            actor.gameMode.useItem(actor, actor.level(), actor.getItemInHand(session.hand), session.hand);
            // 零时长消耗品可以在 useItem 内完成。未进入使用状态也必须核实实际结果。
            if (!actor.isUsingItem()) session.finish("原版未完成进食或饮用。");
        } catch (RuntimeException failure) {
            cancel(actor);
            throw failure;
        }
        return session.result;
    }

    private static void swap(Inventory inv, int first, int second) {
        ItemStack saved = inv.getItem(first);
        inv.setItem(first, inv.getItem(second));
        inv.setItem(second, saved);
    }

    public static void tick(MinecraftServer server) {
        if (ACTIVE.isEmpty()) return;
        for (var session : List.copyOf(ACTIVE.values())) {
            var actor = session.actor;
            if (session.result.isCancelled() || server.getPlayerList().getPlayer(actor.getUUID()) != actor
                || !actor.isAlive() || !actor.hasSession() || actor.isSpectator() || !session.usingExpectedItem()) {
                session.finish("进食或饮用被中断。");
            } else if (--session.ticksLeft <= 0) {
                session.finish("等待进食或饮用超时。");
            }
        }
    }

    private boolean usingExpectedItem() {
        return actor.isUsingItem() && actor.getUsedItemHand() == hand
            && ItemStack.isSameItemSameComponents(before, actor.getUseItem())
            && actor.getUseItem() == actor.getItemInHand(hand);
    }

    public static void cancel(KikoPlayer actor) {
        var session = ACTIVE.get(actor);
        if (session != null) session.finish("已取消进食或饮用。");
    }

    public static void close() {
        for (var session : List.copyOf(ACTIVE.values())) session.finish("服务器正在关闭。");
    }

    private void finish(String reason) {
        if (!ACTIVE.remove(actor, this)) return;
        // 原版 Consumable.onConsume 会增加 ITEM_USED。仅停止使用不能证明已吃完，创造模式也不会扣栈。
        boolean consumed = actor.getStats().getValue(Stats.ITEM_USED, before.getItem()) > usesBefore;
        if (actor.isUsingItem() && actor.getUsedItemHand() == hand
            && ItemStack.isSameItemSameComponents(before, actor.getUseItem())) actor.stopUsingItem();
        var inv = actor.getInventory();
        if (actor.isAlive() && hand == InteractionHand.MAIN_HAND) {
            if (Inventory.isHotbarSlot(slot)) {
                if (inv.getSelectedSlot() == slot) inv.setSelectedSlot(selected);
            } else if (consumed || ItemStack.isSameItemSameComponents(before, inv.getItem(selected))) {
                // 仅交换实际剩余物与原主手。不能用使用前的副本恢复已经消耗的物品。
                swap(inv, slot, selected);
            }
        }
        inv.setChanged();
        actor.inventoryMenu.broadcastChanges();
        if (actor.containerMenu != actor.inventoryMenu) actor.containerMenu.broadcastChanges();
        if (!consumed) {
            result.complete(Map.of("error", reason, "status", "interrupted"));
            return;
        }
        var effects = actor.getActiveEffects().stream().map(effect -> Map.of(
            "id", effect.getEffect().getRegisteredName(), "level", effect.getAmplifier() + 1,
            "duration_ticks", effect.getDuration())).toList();
        result.complete(Map.of("status", "consumed", "actor", actor.getGameProfile().name(),
            "action", before.get(DataComponents.CONSUMABLE).animation().getSerializedName(),
            "before", KikoWorld.describeSlotItem(slot, before), "after", KikoWorld.describeSlotItem(slot, inv.getItem(slot)),
            "food_before", foodBefore, "food_after", actor.getFoodData().getFoodLevel(),
            "saturation", actor.getFoodData().getSaturationLevel(), "effects", effects));
    }
}
