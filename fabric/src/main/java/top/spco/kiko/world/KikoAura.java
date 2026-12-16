package top.spco.kiko.world;

import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoPlayer;

import java.util.Set;
import java.util.UUID;

/** 仅在服务端主线程执行。每刻重新选取可见目标，不跨刻保留实体引用。 */
public final class KikoAura {
    static final double REACH = 4.5;
    // 这些生物的敌意由普通目标或大脑控制，没有实现持久愤怒接口。
    private static final Set<EntityType<?>> CONDITIONAL = Set.of(EntityTypes.PIGLIN, EntityTypes.SPIDER,
        EntityTypes.CAVE_SPIDER, EntityTypes.DOLPHIN, EntityTypes.PANDA, EntityTypes.FOX, EntityTypes.GOAT, EntityTypes.LLAMA,
        EntityTypes.TRADER_LLAMA, EntityTypes.NAUTILUS, EntityTypes.ZOMBIE_NAUTILUS);

    private final KikoPlayer actor;
    private WeaponChange change;
    private boolean attacking;

    public KikoAura(KikoPlayer actor) {
        this.actor = actor;
    }

    public boolean attacking() {
        return attacking;
    }

    public void tick(AuraRules rules, Set<UUID> attackers) {
        if (rules == null || (rules.retaliating() && attackers.isEmpty())
            || actor.isWorker() || !actor.isAlive() || !actor.hasSession()
            || actor.isSpectator() || actor.isSleeping() || actor.isUsingItem() || actor.isAutoSpinAttack()
            || actor.isFallFlying() || KikoElytra.active(actor) || KikoConsume.active(actor)
            || KikoBlockInteract.active(actor) || KikoVillagers.active(actor)) {
            restore();
            return;
        }
        if (change != null && (!rules.auto_weapon() || change.weapon != actor.getMainHandItem())) {
            restore();
            return; // 留一刻让原版更新主手属性和攻击冷却。
        }
        if (!rules.switch_back()) change = null;
        Target target = nearest(rules, attackers);
        if (target == null) {
            restore();
            return;
        }
        if (rules.auto_weapon() && change == null && equipWeapon(rules)) return;
        var held = actor.getMainHandItem();
        // 穿刺攻击走另一套多目标判定，不能作为单体普通攻击发出。
        if (held.has(DataComponents.PIERCING_WEAPON) || !held.isItemEnabled(actor.level().enabledFeatures())
            || actor.getCooldowns().isOnCooldown(held) || actor.cannotAttackWithItem(held, 0)
            || actor.getAttackStrengthScale(0) < 1 || target.recovering()) return;

        actor.lookAt(EntityAnchorArgument.Anchor.EYES, target.point);
        // 导航下一刻可能重设朝向，先向跟踪者同步本次攻击的视角，再播放挥手。
        var tracking = actor.level().getChunkSource();
        tracking.sendToTrackingPlayers(actor, new ClientboundMoveEntityPacket.Rot(actor.getId(),
            Mth.packDegrees(actor.getYRot()), Mth.packDegrees(actor.getXRot()), actor.onGround()));
        tracking.sendToTrackingPlayers(actor, new ClientboundRotateHeadPacket(actor, Mth.packDegrees(actor.getYHeadRot())));
        if (!actor.swing(InteractionHand.MAIN_HAND, held.getAttackAnimation(), true)) return;
        attacking = true;
        try {
            actor.attack(target.entity);
        } finally {
            attacking = false;
        }
        // 击杀后由下一刻重新选敌，避免在连续战斗中反复切回导致攻击冷却重置。
        if (held.isEmpty()) restore();
    }

    private record Target(LivingEntity entity, Vec3 point, double distanceSqr) {
        boolean recovering() {
            return entity.hurtTime > 0;
        }

        boolean preferredOver(LivingEntity other, double distance) {
            if (recovering() != (other.hurtTime > 0)) return !recovering();
            return distanceSqr <= distance;
        }
    }

    private Target nearest(AuraRules rules, Set<UUID> attackers) {
        var eye = actor.getEyePosition();
        var level = actor.level();
        var area = actor.getBoundingBox().inflate(REACH);
        Target best = null;
        for (var entity : level.getEntitiesOfClass(LivingEntity.class, area)) {
            var box = entity.getBoundingBox();
            double distance = box.distanceToSqr(eye);
            // 优先瞄准能立即受伤的实体，只有受击保护中的目标时仍保留武器。
            if (distance > REACH * REACH || (best != null && best.preferredOver(entity, distance))
                || !eligible(entity, rules, attackers)) continue;
            var point = aimPoint(eye, box);
            if (level.clip(new ClipContext(eye, point, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, actor))
                    .getType() != HitResult.Type.MISS) continue;
            best = new Target(entity, point, distance);
        }
        return best;
    }

    static Vec3 aimPoint(Vec3 eye, AABB box) {
        var center = box.getCenter();
        if (eye.distanceToSqr(center) <= REACH * REACH) return center;
        return new Vec3(Mth.clamp(eye.x, box.minX, box.maxX), Mth.clamp(eye.y, box.minY, box.maxY),
            Mth.clamp(eye.z, box.minZ, box.maxZ));
    }

    private boolean eligible(LivingEntity target, AuraRules rules, Set<UUID> attackers) {
        if (target instanceof KikoPlayer || !target.isAlive()
            || !rules.matches(target.getType(), target.getUUID(), attackers)
            || target.isRemoved() || target.isSpectator() || !target.isPickable() || !target.isAttackable()
            || !target.attackable() || !actor.canAttack(target) || actor.isAlliedTo(target)
            || !actor.doTeamsAllowDamage(target) || actor.isPassengerOfSameVehicle(target)
            || !actor.level().getWorldBorder().isWithinBounds(target.blockPosition())) return false;
        if (target instanceof Player player && (player.isCreative() || !actor.canHarmPlayer(player))) return false;
        if (target instanceof WitherBoss wither && wither.getInvulnerableTicks() > 0
            || target instanceof Creaking creaking && creaking.isHeartBound()) return false;
        var exclude = rules.exclude();
        if ((exclude.contains("named") && target.hasCustomName())
            || (exclude.contains("passenger") && target.isPassenger())
            || (exclude.contains("baby") && target.isBaby())
            || (exclude.contains("neutral") && calm(target))) return false;
        if (exclude.contains("armored")) {
            for (var slot : EquipmentSlot.VALUES) {
                if (slot.isArmor() && target.hasItemInSlot(slot)) return false;
            }
        }
        return !target.isInvulnerableTo(actor.level(), actor.getMainHandItem().getDamageSource(actor))
            && !target.skipAttackInteraction(actor);
    }

    private static boolean calm(LivingEntity target) {
        if (target instanceof NeutralMob neutral) return !neutral.isAngry() && neutral.getTarget() == null;
        return CONDITIONAL.contains(target.getType()) && target instanceof Mob mob && mob.getTarget() == null;
    }

    static double weaponScore(ItemStack stack, boolean swordsOnly) {
        if (stack.isEmpty() || stack.isBroken() || stack.has(DataComponents.PIERCING_WEAPON)
            || (swordsOnly && !stack.is(ItemTags.SWORDS))) return 0;
        if (!stack.is(ItemTags.SWORDS) && !stack.is(ItemTags.AXES) && !stack.is(Items.TRIDENT) && !stack.is(Items.MACE)
            && !(stack.has(DataComponents.WEAPON) && !stack.has(DataComponents.TOOL))) return 0;
        var attributes = stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        return attributes.compute(Attributes.ATTACK_DAMAGE, 1, EquipmentSlot.MAINHAND)
            * attributes.compute(Attributes.ATTACK_SPEED, 4, EquipmentSlot.MAINHAND);
    }

    private record WeaponChange(int selected, int source, ItemStack original, ItemStack weapon) {}

    private boolean equipWeapon(AuraRules rules) {
        var inv = actor.getInventory();
        int selected = inv.getSelectedSlot(), best = selected;
        // 预设只借用剑，即使主手的斧伤害更高。没有可用剑时保持主手。
        double score = weaponScore(inv.getItem(selected), rules.swordsOnly());
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            var stack = inv.getItem(i);
            double value = weaponScore(stack, rules.swordsOnly());
            if (value > score && stack.isItemEnabled(actor.level().enabledFeatures()) && !actor.getCooldowns().isOnCooldown(stack)) {
                best = i;
                score = value;
            }
        }
        if (best == selected) return false;
        if (rules.switch_back()) change = new WeaponChange(selected, best, inv.getItem(selected), inv.getItem(best));
        if (Inventory.isHotbarSlot(best)) inv.setSelectedSlot(best);
        else swap(inv, selected, best);
        syncInventory();
        return true;
    }

    /** 只归还仍由光环占用的格子，不用旧副本覆盖外部改动或复原耐久。 */
    public void restore() {
        var saved = change;
        change = null;
        if (saved == null) return;
        var inv = actor.getInventory();
        if (Inventory.isHotbarSlot(saved.source)) {
            if (inv.getSelectedSlot() != saved.source) return;
            inv.setSelectedSlot(saved.selected);
        } else {
            var held = inv.getItem(saved.selected);
            if (inv.getItem(saved.source) != saved.original || (held != saved.weapon && !held.isEmpty())) return;
            swap(inv, saved.selected, saved.source);
        }
        syncInventory();
    }

    private static void swap(Inventory inv, int first, int second) {
        var original = inv.getItem(first);
        inv.setItem(first, inv.getItem(second));
        inv.setItem(second, original);
    }

    private void syncInventory() {
        actor.getInventory().setChanged();
        actor.inventoryMenu.broadcastChanges();
        if (actor.containerMenu != actor.inventoryMenu) actor.containerMenu.broadcastChanges();
    }
}
