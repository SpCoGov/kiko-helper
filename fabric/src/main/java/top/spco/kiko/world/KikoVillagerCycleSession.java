package top.spco.kiko.world;

import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.component.SwingAnimation;
import top.spco.kiko.KikoPlayer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 村民交易刷新（Trade Cycling）多刻会话：自动靠近已绑定有效工作站点的未交易村民，
 * 在单刻共享时间预算内批量重掷全等级交易项并按表达式匹配目标商品。
 */
final class KikoVillagerCycleSession implements KikoVillagers.ActiveSession {
    private static final int NORMAL_CYCLES_PER_TICK = 25;
    private static final int CARTOGRAPHER_CYCLES_PER_TICK = 3;

    private final KikoPlayer actor;
    private final Villager villager;
    private final List<KikoVillagers.TradeExpression> expressions;
    private final boolean requireAll;
    private final int maxAttempts;
    private final boolean autoWalk;
    private final CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();

    private CompletableFuture<?> walkFuture;
    private boolean engaged;
    private int attemptsDone;

    KikoVillagerCycleSession(KikoPlayer actor, Villager villager,
                             List<KikoVillagers.TradeExpression> expressions, boolean requireAll,
                             int maxAttempts, boolean autoWalk) {
        this.actor = actor;
        this.villager = villager;
        this.expressions = expressions;
        this.requireAll = requireAll;
        this.maxAttempts = maxAttempts;
        this.autoWalk = autoWalk;
    }

    @Override
    public KikoPlayer actor() {
        return actor;
    }

    @Override
    public CompletableFuture<Map<String, Object>> future() {
        return future;
    }

    @Override
    public boolean tick(long deadline) {
        if (actor.isRemoved() || actor.isDeadOrDying()) {
            future.complete(Map.of("error", "麦泽已离开或死亡。"));
            return true;
        }
        if (villager.isRemoved() || !villager.isAlive() || villager.level() != actor.level()) {
            future.complete(Map.of("error", "目标村民已离开、死亡或不在同一维度。"));
            return true;
        }
        if (!KikoVillagerPreview.hasTradeableProfession(villager)
            || !KikoVillagerPreview.isUntraded(villager)
            || !KikoVillagerPreview.hasValidJobSite(actor.level(), villager)) {
            future.complete(Map.of("error", "目标村民工作站点已失效、职业已变更或已被交易锁定，无法继续刷新。"));
            return true;
        }

        if (!engaged) {
            if (!KikoVillagers.withinReach(actor, villager, KikoVillagers.INTERACT_RADIUS)) {
                if (!autoWalk) {
                    future.complete(Map.of("error", "麦泽距离目标村民超过 4 格。"));
                    return true;
                }
                if (walkFuture == null) {
                    walkFuture = KikoVillagers.startWalkToEntity(actor, villager);
                    if (walkFuture == null) {
                        future.complete(Map.of("error", "无法寻路前往该村民位置。"));
                        return true;
                    }
                }
                if (!walkFuture.isDone()) return false;
                walkFuture = null;
                if (!KikoVillagers.withinReach(actor, villager, KikoVillagers.INTERACT_RADIUS)) {
                    future.complete(Map.of("error", "自动寻路后仍未能靠近该村民 4 格以内。"));
                    return true;
                }
            }
            if (villager.isTrading()) {
                future.complete(Map.of("error", "该村民当前正处于交易状态（isTrading=true），无法刷新交易。"));
                return true;
            }
            villager.setTradingPlayer(actor);
            engaged = true;
            actor.lookAt(EntityAnchorArgument.Anchor.EYES, villager.getEyePosition());

            // 在首次重掷前先检查村民当前交易表是否已经满足筛选条件，避免误洗掉现成极品交易
            if (!expressions.isEmpty()) {
                List<KikoVillagers.OfferSnapshot> initialSnaps = KikoVillagerPreview.snapshotAllOffers(actor.level(), villager, actor, true);
                List<KikoVillagers.OfferSnapshot> hits = KikoVillagerMatcher.findMatchingSnapshots(initialSnaps, expressions, requireAll);
                if (hits != null) {
                    completeResult(true, true, initialSnaps, hits);
                    return true;
                }
            }
        }

        if (villager.getTradingPlayer() != actor) {
            engaged = false;
            future.complete(Map.of("error", "村民刷新过程被外部中断。"));
            return true;
        }
        if (!KikoVillagers.withinReach(actor, villager, KikoVillagers.ACTIVE_HOLD_RADIUS)) {
            future.complete(Map.of("error", "村民移动超出了 4 格交互范围，刷新中止（已刷 " + attemptsDone + " 次）。"));
            return true;
        }

        actor.lookAt(EntityAnchorArgument.Anchor.EYES, villager.getEyePosition());
        boolean isCartographer = villager.getVillagerData().profession().is(VillagerProfession.CARTOGRAPHER);
        int batchLimit = isCartographer ? CARTOGRAPHER_CYCLES_PER_TICK : NORMAL_CYCLES_PER_TICK;

        for (int step = 0; step < batchLimit && attemptsDone < maxAttempts; step++) {
            KikoVillagerPreview.rerollAllOffers(actor.level(), villager);
            attemptsDone++;

            List<KikoVillagers.OfferSnapshot> snaps = KikoVillagerPreview.snapshotAllOffers(actor.level(), villager, actor, true);
            if (expressions.isEmpty()) {
                playWorkFeedback();
                completeResult(true, false, snaps, List.of());
                return true;
            }

            List<KikoVillagers.OfferSnapshot> hits = KikoVillagerMatcher.findMatchingSnapshots(snaps, expressions, requireAll);
            if (hits != null) {
                playWorkFeedback();
                completeResult(true, false, snaps, hits);
                return true;
            }

            if (attemptsDone >= maxAttempts) {
                playWorkFeedback();
                completeResult(false, false, snaps, List.of());
                return true;
            }
            if (System.nanoTime() >= deadline) {
                break;
            }
        }
        return false;
    }

    private void playWorkFeedback() {
        actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        var sound = villager.getVillagerData().profession().value().workSound();
        if (sound != null) {
            villager.makeSound(sound);
        }
    }

    private void completeResult(boolean matched, boolean alreadyMatched,
                                List<KikoVillagers.OfferSnapshot> finalOffers,
                                List<KikoVillagers.OfferSnapshot> matchedOffers) {
        var out = new LinkedHashMap<String, Object>();
        out.put("matched", matched);
        if (alreadyMatched) out.put("already_matched", true);
        out.put("attempts", attemptsDone);
        out.put("max_attempts", maxAttempts);
        out.put("villager_uuid", villager.getStringUUID());
        out.put("profession", villager.getVillagerData().profession().getRegisteredName());
        out.put("villager_type", villager.getVillagerData().type().getRegisteredName());
        out.put("matched_offers", matchedOffers.stream().map(KikoVillagerPreview::formatOfferSnapshot).toList());
        out.put("offers", finalOffers.stream().map(KikoVillagerPreview::formatOfferSnapshot).toList());
        future.complete(out);
    }

    @Override
    public void cleanup(String cancelReason) {
        if (walkFuture != null && !walkFuture.isDone()) {
            walkFuture.cancel(false);
            KikoNavigator.cancel(actor);
        }
        if (engaged || villager.getTradingPlayer() == actor) {
            villager.setTradingPlayer(null);
            engaged = false;
        }
    }
}
