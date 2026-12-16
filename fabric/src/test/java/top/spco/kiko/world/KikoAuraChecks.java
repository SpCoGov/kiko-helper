package top.spco.kiko.world;

import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class KikoAuraChecks {
    private KikoAuraChecks() {}

    public static void check() {
        var attacker = UUID.randomUUID();
        var nearby = UUID.randomUUID();
        var recorded = Set.of(attacker);
        var defense = AuraRules.preset("defense");
        assert defense.matches(EntityTypes.ZOMBIE, nearby, recorded) && !defense.matches(EntityTypes.COW, attacker, recorded);
        assert defense.exclude().equals(List.of("named", "neutral", "passenger"));
        assert defense.swordsOnly() && defense.switch_back() && defense.auto_weapon();
        var retaliate = AuraRules.preset("retaliate");
        assert !retaliate.matches(EntityTypes.ZOMBIE, nearby, recorded);
        assert retaliate.matches(EntityTypes.COW, attacker, recorded) && !retaliate.matches(EntityTypes.COW, nearby, recorded);
        assert !retaliate.matches(EntityTypes.ARMOR_STAND, attacker, recorded) && retaliate.exclude().isEmpty();
        assert retaliate.swordsOnly() && retaliate.switch_back() && retaliate.auto_weapon();
        var combined = new AuraRules(false, true, List.of("monster", "misc"),
            List.of("cow", "minecraft:cow"), List.of("baby", "armored"));
        assert combined.types().equals(List.of("minecraft:cow"));
        assert !combined.swordsOnly();
        assert combined.matches(EntityTypes.COW) && combined.matches(EntityTypes.CREEPER);
        assert !combined.matches(EntityTypes.PLAYER) && !combined.matches(EntityTypes.ITEM)
            && !combined.matches(EntityTypes.ARMOR_STAND) && !combined.matches(EntityTypes.ENDER_DRAGON);
        var specific = new AuraRules(true, false, List.of(), List.of("player", "skeleton"), List.of());
        assert specific.matches(EntityTypes.PLAYER) && specific.matches(EntityTypes.SKELETON);
        assert !specific.matches(EntityTypes.ZOMBIE);

        var eye = new Vec3(0, 1.62, 0);
        var edge = new AABB(4.5, 0, -0.3, 5.1, 1.9, 0.3);
        assert KikoAura.REACH == 4.5;
        assert KikoAura.aimPoint(eye, edge).distanceTo(eye) == KikoAura.REACH;
        assert KikoAura.aimPoint(eye, edge.move(0.01, 0, 0)).distanceTo(eye) > KikoAura.REACH;
        assert KikoAura.aimPoint(eye, edge.move(0, 3, 0)).distanceTo(eye) > KikoAura.REACH;
        var near = edge.move(-2, 0, 0);
        assert KikoAura.aimPoint(eye, near).equals(near.getCenter());
        assert KikoAura.weaponScore(ItemStack.EMPTY, false) == 0;
        assert KikoAura.weaponScore(KikoLogisticsChecks.stack1(Items.STONE, 1), false) == 0;
        var trident = KikoLogisticsChecks.stack1(Items.TRIDENT, 1);
        assert KikoAura.weaponScore(trident, false) > 0;
        assert KikoAura.weaponScore(trident, true) == 0;
    }
}
