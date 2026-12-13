package top.spco.kiko.world;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.trading.MerchantOffers;
import java.util.Map;

/**
 * 村民内部交易缓存与价格重算桥接接口（由 {@code VillagerMixin} 注入实现）：
 * 用于支持未交易村民的 1–5 级交易预生成锁定（类 Visible Traders 机制）以及玩家声望与村庄英雄特价应用。
 */
public interface KikoVillagerAccess {
    /**
     * 获取当前村民按职业等级（2–5 级）锁定的未解锁预生成交易表映射。
     */
    Map<Integer, MerchantOffers> kiko$getLockedTiers();

    /**
     * 清空已锁定的未来等级预览交易缓存。
     */
    void kiko$clearLockedTiers();

    /**
     * 为指定职业等级生成一批交易项并追加至 {@code out}。
     */
    void kiko$generateOffersForTier(ServerLevel level, int tier, MerchantOffers out);

    /**
     * 根据指定玩家的声望和状态效果计算并应用村民交易特价差值。
     */
    void kiko$applySpecialPrices(Player player);

    /**
     * 重置村民所有交易项的临时特价差值。
     */
    void kiko$clearSpecialPrices();
}
