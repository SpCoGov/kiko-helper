package top.spco.kiko.mixin;

import com.mojang.serialization.Codec;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.item.trading.TradeSet;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.spco.kiko.world.KikoVillagerAccess;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 为未交易村民提供 1–5 级交易预生成锁定缓存（类 Visible Traders 机制）：
 * <ul>
 *   <li>首次查询时按职业生成并缓存尚未解锁等级的交易列表，持久化到实体 NBT；</li>
 *   <li>当村民切换职业（如拆放讲台刷书）时自动清空缓存，保证重新随机；</li>
 *   <li>当村民实际升级触发 {@code updateTrades} 时，优先取出预生成缓存填入交易栏并跳过原版重随。</li>
 * </ul>
 */
@Mixin(Villager.class)
abstract class VillagerMixin extends AbstractVillager implements KikoVillagerAccess {
    @Unique
    private static final String KIKO_LOCKED_OFFERS_TAG = "KikoLockedOffers";
    @Unique
    private static final String KIKO_LOCKED_PROFESSION_TAG = "KikoLockedProfession";
    @Unique
    private static final Codec<Map<String, MerchantOffers>> KIKO_LOCKED_CODEC =
        Codec.unboundedMap(Codec.STRING, MerchantOffers.CODEC);

    @Unique
    private final Map<Integer, MerchantOffers> kiko$lockedTiers = new LinkedHashMap<>();
    @Unique
    private String kiko$lockedProfession = "";

    protected VillagerMixin(EntityType<? extends AbstractVillager> entityType, Level level) {
        super(entityType, level);
    }

    @Shadow
    public abstract VillagerData getVillagerData();

    @Shadow
    private void increaseMerchantCareer(ServerLevel level) {}

    @Shadow
    private void updateSpecialPrices(Player player) {}

    @Shadow
    private void resetSpecialPrices() {}

    @Override
    public Map<Integer, MerchantOffers> kiko$getLockedTiers() {
        return kiko$lockedTiers;
    }

    @Override
    public void kiko$clearLockedTiers() {
        kiko$lockedTiers.clear();
        kiko$lockedProfession = "";
    }

    @Override
    public void kiko$generateOffersForTier(ServerLevel level, int tier, MerchantOffers out) {
        ResourceKey<TradeSet> key = this.getVillagerData().profession().value().getTrades(tier);
        if (key != null) {
            this.addOffersFromTradeSet(level, out, key);
            this.kiko$lockedProfession = this.getVillagerData().profession().getRegisteredName();
        }
    }

    @Override
    public void kiko$applySpecialPrices(Player player) {
        if (player != null) {
            this.updateSpecialPrices(player);
        }
    }

    @Override
    public void kiko$clearSpecialPrices() {
        this.resetSpecialPrices();
    }

    /**
     * 村民职业变更（如失去或重新绑定工作站点）时清空已锁定的各级预览交易。
     */
    @Inject(method = "setVillagerData", at = @At("HEAD"))
    private void kiko$onSetVillagerData(VillagerData newData, CallbackInfo ci) {
        if (!this.getVillagerData().profession().equals(newData.profession())) {
            this.kiko$lockedTiers.clear();
            this.kiko$lockedProfession = "";
        }
    }

    /**
     * 村民升级解锁新交易时，若当前等级已有预生成缓存则直接兑现并取消原版随机生成。
     */
    @Inject(method = "updateTrades", at = @At("HEAD"), cancellable = true)
    private void kiko$onUpdateTrades(ServerLevel level, CallbackInfo ci) {
        String currentProf = this.getVillagerData().profession().getRegisteredName();
        if (!this.kiko$lockedProfession.isEmpty() && !this.kiko$lockedProfession.equals(currentProf)) {
            this.kiko$lockedTiers.clear();
            this.kiko$lockedProfession = "";
            return;
        }
        int currentTier = this.getVillagerData().level();
        MerchantOffers preGenerated = this.kiko$lockedTiers.remove(currentTier);
        if (preGenerated != null && !preGenerated.isEmpty()) {
            this.getOffers().addAll(preGenerated);
            if (SharedConstants.DEBUG_UNLOCK_ALL_TRADES && currentTier < VillagerData.MAX_VILLAGER_LEVEL) {
                this.increaseMerchantCareer(level);
            }
            Player trading = this.getTradingPlayer();
            if (trading != null) {
                this.updateSpecialPrices(trading);
            }
            ci.cancel();
        }
    }

    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void kiko$saveLockedOffers(ValueOutput output, CallbackInfo ci) {
        if (this.kiko$lockedTiers.isEmpty()) return;
        String currentProf = this.getVillagerData().profession().getRegisteredName();
        if (!this.kiko$lockedProfession.isEmpty() && !this.kiko$lockedProfession.equals(currentProf)) {
            return;
        }
        Map<String, MerchantOffers> encoded = new LinkedHashMap<>();
        for (var entry : this.kiko$lockedTiers.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                encoded.put(Integer.toString(entry.getKey()), entry.getValue());
            }
        }
        if (!encoded.isEmpty()) {
            output.putString(KIKO_LOCKED_PROFESSION_TAG, currentProf);
            output.store(KIKO_LOCKED_OFFERS_TAG, KIKO_LOCKED_CODEC, encoded);
        }
    }

    @Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
    private void kiko$loadLockedOffers(ValueInput input, CallbackInfo ci) {
        this.kiko$lockedTiers.clear();
        this.kiko$lockedProfession = "";
        String currentProf = this.getVillagerData().profession().getRegisteredName();
        String savedProf = input.getStringOr(KIKO_LOCKED_PROFESSION_TAG, "");
        if (!savedProf.isEmpty() && !savedProf.equals(currentProf)) {
            return;
        }
        input.read(KIKO_LOCKED_OFFERS_TAG, KIKO_LOCKED_CODEC).ifPresent(decoded -> {
            for (var entry : decoded.entrySet()) {
                try {
                    int tier = Integer.parseInt(entry.getKey());
                    if (tier >= 1 && tier <= VillagerData.MAX_VILLAGER_LEVEL
                        && entry.getValue() != null && !entry.getValue().isEmpty()) {
                        this.kiko$lockedTiers.put(tier, entry.getValue().copy());
                    }
                } catch (NumberFormatException _) {
                }
            }
            if (!this.kiko$lockedTiers.isEmpty()) {
                this.kiko$lockedProfession = currentProf;
            }
        });
    }
}
