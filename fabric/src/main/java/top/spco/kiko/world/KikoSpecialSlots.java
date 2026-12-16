package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import top.spco.kiko.KikoPlayer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 只通过执行体自己的原版背包菜单操作装备和副手。 */
public final class KikoSpecialSlots {
    public static final List<String> SLOTS = List.of("head", "chest", "legs", "feet", "offhand");

    private KikoSpecialSlots() {}

    public static Map<String, Object> manage(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        var players = source.getServer().getPlayerList();
        var requester = source.getPlayer();
        if (requester != null && players.getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (actor == null || !actor.isAlive() || players.getPlayer(actor.getUUID()) != actor || !actor.hasSession()) {
            return Map.of("error", "麦泽尚未就位。");
        }
        if (actor.isSpectator()) return Map.of("error", "旁观模式无法调整装备或副手。");

        String action = KikoWorldJson.stringArg(args, "action", "");
        String name = KikoWorldJson.stringArg(args, "slot", "");
        Integer index = KikoWorldJson.intArg(args, "inventory_slot");
        if (!SLOTS.contains(name)) return Map.of("error", "未知特殊槽位。");
        if (index == null || index < -1 || index >= Inventory.INVENTORY_SIZE) {
            return Map.of("error", "inventory_slot 必须是 -1 或 0–35 的整数。");
        }

        // 菜单下标和玩家背包槽号不同。保留菜单中真实的 ArmorSlot，交给它判定可穿戴性和绑定限制。
        var inv = actor.getInventory();
        var storage = new Slot[Inventory.INVENTORY_SIZE];
        Slot special = null;
        for (Slot slot : actor.inventoryMenu.slots) {
            if (slot.container != inv) continue;
            int id = slot.getContainerSlot();
            if (id >= 0 && id < storage.length) storage[id] = slot;
            var equipment = Inventory.EQUIPMENT_SLOT_MAPPING.get(id);
            if (equipment != null && name.equals(equipment.getName())) special = slot;
        }
        if (special == null || !special.isActive()) return Map.of("error", "当前无法使用该特殊槽位。");

        int slotId = special.getContainerSlot();
        ItemStack before = special.getItem().copy();
        if ("swap_hands".equals(action)) {
            if (slotId != Inventory.SLOT_OFFHAND || index != -1) {
                return Map.of("error", "交换主副手须选择 offhand，inventory_slot 填 -1。");
            }
            var main = actor.getMainHandItem().copy();
            actor.connection.handlePlayerAction(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN));
            if (!ItemStack.matches(main, special.getItem()) || !ItemStack.matches(before, actor.getMainHandItem())) {
                return Map.of("error", "主副手交换未生效，请重新核对背包。");
            }
        } else {
            if (!"put".equals(action) && !"take".equals(action)) return Map.of("error", "未知特殊槽位操作。");
            String error = transfer(actor, special, storage, "put".equals(action), index);
            if (error != null) return Map.of("error", error);
        }
        inv.setChanged();
        actor.inventoryMenu.broadcastChanges();
        if (actor.containerMenu != actor.inventoryMenu) actor.containerMenu.broadcastChanges();
        return Map.of("actor", actor.getGameProfile().name(), "action", action, "slot", name,
            "before", KikoWorld.describeSlotItem(slotId, before),
            "after", KikoWorld.describeSlotItem(slotId, special.getItem()),
            "main_hand", KikoWorld.describeSlotItem(inv.getSelectedSlot(), actor.getMainHandItem()));
    }

    /** 先在副本上安排来源格余量和旧物去向，所有检查通过后才写入真实槽位。 */
    static String transfer(Player actor, Slot special, Slot[] storage, boolean put, int index) {
        if (index < (put ? 0 : -1) || index >= storage.length) return "请指定有效的背包格 0–35。";
        ItemStack old = special.getItem();
        if (!put && old.isEmpty()) return "该特殊槽位为空。";
        if (!old.isEmpty() && !special.mayPickup(actor)) {
            return "原版规则不允许取下或替换该物品（例如绑定诅咒）。";
        }
        var pending = new LinkedHashMap<Slot, ItemStack>();
        ItemStack incoming = ItemStack.EMPTY;
        int destination = index;
        if (put) {
            Slot from = storage[index];
            if (from == null || !from.isActive() || !from.hasItem() || !from.mayPickup(actor)) {
                return "来源背包格为空或无法取出物品。";
            }
            ItemStack remaining = from.getItem().copy();
            if (!special.mayPlace(remaining)) return "原版规则不允许将该物品放入指定槽位。";
            incoming = remaining.split(special.getMaxStackSize(remaining));
            if (incoming.isEmpty()) return "该槽位无法容纳物品。";
            pending.put(from, remaining.isEmpty() ? ItemStack.EMPTY : remaining);
            // 整叠移走时原格直接接收旧物。只穿一件后仍有余量时，另外寻找收纳空间。
            if (!remaining.isEmpty()) destination = -1;
        }
        if (!old.isEmpty() && !planReturn(old, storage, destination, pending)) {
            return "背包或指定目标格空间不足，未移动任何物品。";
        }

        pending.forEach(Slot::setByPlayer);
        special.setByPlayer(incoming);
        if (!old.isEmpty()) special.onTake(actor, old);
        if (put) storage[index].onTake(actor, incoming);
        return null;
    }

    private static boolean planReturn(ItemStack old, Slot[] storage, int destination, Map<Slot, ItemStack> pending) {
        int left = old.getCount();
        // 自动收纳先合并同组件物品，再用空格。定向收纳只尝试目标格。
        for (int pass = 0; pass < 2; pass++) {
            for (Slot slot : storage) {
                if (slot == null || !slot.isActive() || (destination >= 0 && slot.getContainerSlot() != destination)) continue;
                ItemStack existing = pending.getOrDefault(slot, slot.getItem());
                if (existing.isEmpty() != (pass == 1) || !slot.mayPlace(old)) continue;
                if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, old)) continue;
                int moved = Math.min(left, slot.getMaxStackSize(old) - existing.getCount());
                if (moved <= 0) continue;
                pending.put(slot, old.copyWithCount(existing.getCount() + moved));
                left -= moved;
                if (left == 0) return true;
            }
        }
        return false;
    }
}
