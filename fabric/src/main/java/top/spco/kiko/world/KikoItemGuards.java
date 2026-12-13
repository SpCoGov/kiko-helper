package top.spco.kiko.world;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.enchantment.ItemEnchantments;

/**
 * 物品贵重与特殊组件保护工具：统一判断物品堆是否包含自定义名称、附魔、存储附魔、
 * 药水内容、非空容器/收纳袋内容、未生成战利品表或容器锁，防止自动合成与村民交易误消耗贵重物品。
 */
final class KikoItemGuards {
    private KikoItemGuards() {}

    /**
     * 判断物品是否携带受保护的功能性组件（不含自定义名称），用于完全禁止作为普通材料消耗。
     */
    static boolean hasProtectedComponents(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ItemEnchantments enchants = stack.get(DataComponents.ENCHANTMENTS);
        if (enchants != null && !enchants.isEmpty()) return true;
        ItemEnchantments storedEnchants = stack.get(DataComponents.STORED_ENCHANTMENTS);
        if (storedEnchants != null && !storedEnchants.isEmpty()) return true;
        PotionContents potion = stack.get(DataComponents.POTION_CONTENTS);
        if (potion != null && !potion.equals(PotionContents.EMPTY)) return true;
        if (stack.has(DataComponents.CONTAINER_LOOT)) return true;
        LockCode lock = stack.get(DataComponents.LOCK);
        if (lock != null && !lock.equals(LockCode.NO_LOCK)) return true;
        var contents = stack.get(DataComponents.CONTAINER);
        if (contents != null && contents.nonEmptyItems().iterator().hasNext()) return true;
        var bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
        return bundle != null && !bundle.isEmpty();
    }

    /**
     * 判断物品是否属于应受保护的贵重物品（包含自定义名称或任意受保护功能性组件）。
     */
    static boolean isValuable(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return stack.has(DataComponents.CUSTOM_NAME) || hasProtectedComponents(stack);
    }

    /**
     * 判断变质合成（如潜影盒染色）基底槽位是否安全：禁止消耗带未生成战利品表、上锁或堆叠数大于 1 的非空容器。
     */
    static boolean isSafeToTransmuteBase(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (stack.has(DataComponents.CONTAINER_LOOT)) return false;
        LockCode lock = stack.get(DataComponents.LOCK);
        if (lock != null && !lock.equals(LockCode.NO_LOCK)) return false;
        var contents = stack.get(DataComponents.CONTAINER);
        return contents == null || !contents.nonEmptyItems().iterator().hasNext() || stack.getCount() <= 1;
    }
}
