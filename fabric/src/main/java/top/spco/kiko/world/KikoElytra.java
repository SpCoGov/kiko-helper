package top.spco.kiko.world;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoPlayer;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 主线程按游戏刻调整输入和视角，飞行、碰撞、耐久和烟花推进均交给原版。 */
public final class KikoElytra {
    private static final int REPLAN_INTERVAL = 4;
    private static final int STALL_TICKS = 400;
    private static final int[] DIVERSION_ANGLES = {0, 25, -25, 55, -55, 90, -90, 180};
    static final int LANDING_RADIUS = 6;
    private static final Map<KikoPlayer, KikoElytra> ACTIVE = new HashMap<>();
    private final KikoPlayer actor;
    private final ServerLevel level;
    private final KikoPathfinder.WorldView view;
    private final KikoFlightPlanner planner;
    private final KikoCaveFlight cave;
    private final KikoFlightTrail trail = new KikoFlightTrail();
    private final KikoPathParticles.Search probes;
    private final BlockPos goal;
    private final int budget;
    private final boolean particles;
    private int nextParticleTick;
    private final int originalSlot;
    private final CompletableFuture<Object> result = new CompletableFuture<>();
    private int ticks, glidingTicks, boosts, consumed, nextBoost, groundTicks;
    private int selectedRocket = -1;
    private FireworkRocketEntity rocket;
    private boolean airborne;
    private BlockPos landing;
    private KikoFlightPlanner.Leg leg;
    private int launchTick, lastProgress, lastPlan, detours, recoveries, relaunches, ridgeClimbs;
    private int glideStart, lostGlideTicks;
    private int launchY, waitingTicks;
    private double bestDistance, damageTaken, landingDamage;
    private String diversion;
    private boolean approaching, narrowLanding, liftOffPlateau;
    private KikoLaunchSearch search;
    private final KikoLaunchSearch.Attempts attempts = new KikoLaunchSearch.Attempts();
    private CompletableFuture<?> launchWalk;
    private int launchMoves, failedTakeoffs, surfaceLaunches, verticalLaunches, surfaceStart;
    private boolean surfacing, noLaunchSite;
    private int blockedSince = -1, avoidCeilingUntil, ceilingHits, replansAfterBlock, blockedTicks;

    private KikoElytra(KikoPlayer actor, BlockPos goal, int budget, boolean particles) {
        this.actor = actor;
        this.goal = goal;
        this.budget = budget;
        this.particles = particles;
        level = actor.level();
        view = KikoWorldSnapshot.directView(level);
        probes = particles ? new KikoPathParticles.Search() : null;
        planner = new KikoFlightPlanner(view, probes, trail);
        cave = new KikoCaveFlight(view, probes, trail);
        landing = goal;
        bestDistance = distance();
        originalSlot = actor.getInventory().getSelectedSlot();
    }

    public static boolean active(KikoPlayer actor) {
        return ACTIVE.containsKey(actor);
    }

    static String travelAction(KikoPlayer actor) {
        var flight = ACTIVE.get(actor);
        if (flight == null) return "步行";
        if (flight.surfacing) return "上浮起飞，随后飞行";
        return flight.search == null ? "鞘翅飞行" : "寻找起飞点，随后飞行";
    }

    public static Object start(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        if (actor == null) return Map.of("error", "麦泽尚未就位。");
        String dim = KikoWorldJson.stringArg(args, "dimension");
        if (dim == null || (!dim.isEmpty() && !dim.equals(actor.level().dimension().identifier().toString()))) {
            return Map.of("error", "落点必须在当前维度。");
        }
        Integer x = KikoWorldJson.intArg(args, "x"), y = KikoWorldJson.intArg(args, "y"), z = KikoWorldJson.intArg(args, "z");
        Integer max = KikoWorldJson.intArg(args, "max_rockets");
        if (x == null || y == null || z == null || max == null || max < 0) {
            return Map.of("error", "请指定整数落点 x/y/z 和非负整数 max_rockets。");
        }
        return start(source, actor, new BlockPos(x, y, z), max, false);
    }

    static boolean equipped(KikoPlayer actor) {
        var chest = actor.getItemBySlot(EquipmentSlot.CHEST);
        return chest.getItem() == Items.ELYTRA && LivingEntity.canGlideUsing(chest, EquipmentSlot.CHEST);
    }

    static Object start(CommandSourceStack source, KikoPlayer actor, BlockPos goal, int budget, boolean particles) {
        var players = source.getServer().getPlayerList();
        if (source.getPlayer() != null && players.getPlayer(source.getPlayer().getUUID()) != source.getPlayer()) {
            return Map.of("error", "提问者已离线。");
        }
        if (actor == null || !actor.hasSession() || !actor.isAlive() || players.getPlayer(actor.getUUID()) != actor) {
            return Map.of("error", "麦泽尚未就位。");
        }
        if (active(actor) || actor.isPassenger() || actor.isSleeping() || actor.isUsingItem()
            || actor.isSpectator() || actor.getAbilities().flying
            || actor.hasEffect(MobEffects.LEVITATION)) {
            return Map.of("error", "当前状态无法开始鞘翅飞行。");
        }
        var flight = new KikoElytra(actor, goal, budget, particles);
        if (!flight.level.isInWorldBounds(flight.goal) || !flight.level.getWorldBorder().isWithinBounds(flight.goal)) {
            return Map.of("error", "落点必须位于当前世界边界和有效高度内。");
        }
        if (actor.onGround() && !flight.inLiquid() && flight.arrived()) return flight.report("arrived", "已经在目标附近。");
        String error = flight.checkRoute();
        if (error != null) return Map.of("error", error);
        KikoBlockInteract.cancel(actor);
        KikoVillagers.cancel(actor);
        KikoNavigator.cancel(actor);
        ACTIVE.put(actor, flight);
        flight.beginLaunch();
        if (particles) flight.showPath();
        return flight.result;
    }

    private String checkRoute() {
        launchY = actor.getBlockY();
        trail.reset();
        if (particles) probes.clear();
        int wear = remainingWear();
        if (wear < 5 || (wear <= 6 && distance() > 60)) return "请先穿好有足够耐久的鞘翅。";
        if (distance() <= KikoFlightPlanner.APPROACH_DISTANCE && planner.known(goal)) {
            var candidate = planner.landingNear(goal);
            if (candidate == null) return "目标附近没有可安全降落的平地。";
            landing = candidate;
        }
        boolean powered = boosts < budget && rocketSlot() >= 0;
        if (inLiquid() || !actor.onGround() && !actor.isFallFlying() && aboveLiquid()) {
            if (!powered) return surfaceFuelError();
            surfacing = true;
            surfaceStart = ticks;
            return null;
        }
        liftOffPlateau = actor.onGround() && launchY > landing.getY() && !planner.hasLedgeAhead(actor.position(), landing);
        glideStart = glidingTicks;
        if (!powered && actor.getY() - landing.getY() < 4 + distanceTo(landing) / 7 && !actor.isFallFlying()) {
            return budget == 0 ? "无动力滑翔高度不足，请从开阔高处出发或允许烟花助推。"
                : "请把不含爆炸效果的烟花火箭放在快捷栏或副手，并确认物品没有冷却。";
        }
        leg = null;
        cave.reset();
        if (actor.onGround() && (!attempts.allows(actor.position())
            || !planner.canLaunch(actor.position()) || liftOffPlateau && !powered)) {
            seekLaunch(powered);
        } else if (!plan(powered)
            || actor.onGround() && !planner.clearTakeoff(actor.position(), landing.atY(approachY()), leg, false)) {
            if (actor.onGround()) seekLaunch(powered);
            else if (actor.isFallFlying()) holdForRoute();
            else return "空中没有可用航线。";
        } else {
            search = null;
        }
        return null;
    }

    private void beginLaunch() {
        groundTicks = lostGlideTicks = 0;
        launchTick = ticks;
        if (glidingTicks == 0) lastProgress = ticks;
        airborne = !actor.onGround();
        if (surfacing) floatUp();
        else if (search != null) actor.stopNavigationInput();
        else {
            if (!airborne) attempts.launched(actor.position());
            aim(0, !airborne);
        }
    }

    private void seekLaunch(boolean powered) {
        surfacing = false;
        if (search == null) {
            search = new KikoLaunchSearch(view, planner, actor.position(), landing, powered,
                level.dimensionType().hasCeiling() || cave.longCeiling(actor.position()), attempts);
            attempts.searching(ticks);
        }
    }

    private void findLaunch() {
        if (attempts.timedOut(ticks)) {
            noLaunchSite = glidingTicks == 0;
            finish("interrupted", "寻找起飞点超时，已停止移动。");
            return;
        }
        if (launchWalk != null) {
            if (!launchWalk.isDone()) return;
            Object response = launchWalk.join();
            launchWalk = null;
            if (response instanceof Map<?, ?> out) {
                if ("interrupted".equals(out.get("status"))) {
                    finish("interrupted", "前往起飞点的移动被中断。");
                    return;
                }
                if ("arrived".equals(out.get("status"))) {
                    launchMoves++;
                    if (actor.onGround() && !inLiquid() && arrived()) {
                        finish("arrived", "寻找起飞点时已抵达目标附近。");
                        return;
                    }
                    // 以实际落脚位置重查，途中可能有方块、装备或水流变化。
                    String error = checkRoute();
                    if (error != null) finish("interrupted", error);
                    else beginLaunch();
                    return;
                }
            }
        }
        if (search.exhausted() || attempts.exhausted()) {
            noLaunchSite = glidingTicks == 0;
            finish("interrupted", failedTakeoffs == 0 ? "附近没有找到能到达且有可用航线的起飞点。"
                : "起飞后落回原处，附近没有找到其他可用的起飞点。");
            return;
        }
        var candidate = search.next();
        if (candidate == null) return;
        attempts.walking();
        Object walk = KikoNavigator.walkToLaunch(actor, candidate, particles);
        launchWalk = walk instanceof CompletableFuture<?> future ? future : CompletableFuture.completedFuture(walk);
    }

    private int remainingWear() {
        var chest = actor.getItemBySlot(EquipmentSlot.CHEST);
        if (!equipped(actor)) return 0;
        return chest.isDamageableItem() ? chest.getMaxDamage() - chest.getDamageValue() : Integer.MAX_VALUE;
    }

    private double distanceTo(BlockPos point) {
        return Math.hypot(point.getX() + .5 - actor.getX(), point.getZ() + .5 - actor.getZ());
    }

    private double distance() {
        return distanceTo(goal);
    }

    private boolean arrived() {
        return distance() <= LANDING_RADIUS && Math.abs(actor.getY() - goal.getY()) <= 1;
    }

    /** 远处目标比起点低时先维持起飞高度，提前留出缓降距离。 */
    private int approachY() {
        if (liftOffPlateau && glidingTicks - glideStart <= 10) return launchY;
        if (boosts == 0 && (budget == 0 || actor.getY() - landing.getY() >= 4 + distanceTo(landing) / 7)) return landing.getY();
        double margin = Math.max(0, (distanceTo(landing) - 85) * .22);
        return Math.max(landing.getY(), Math.min(launchY, landing.getY() + Mth.floor(margin)));
    }

    private boolean plan(boolean powered) {
        return plan(actor.position(), powered);
    }

    private boolean plan(Vec3 from, boolean powered) {
        lastPlan = ticks;
        boolean launching = actor.onGround() || surfacing;
        boolean nether = level.dimensionType().hasCeiling();
        boolean enclosed = cave.ascending() || nether
            || (launching ? cave.longCeiling(from) : cave.covered(from) || ticks < avoidCeilingUntil);
        // 下界的大空洞也可以翻越山脊。保留竖井、低顶和撞顶恢复时的洞内控制。
        boolean crossing = leg != null && (leg.climbing() || nether && !leg.confined() && leg.direct());
        boolean highCavern = enclosed && !cave.ascending() && ticks >= avoidCeilingUntil
            && cave.ceiling(from, Vec3.ZERO, 0, 18) - from.y > (crossing ? 4 : 16);
        KikoFlightPlanner.Leg next = null;
        if (!enclosed || highCavern) {
            next = planner.plan(from, actor.getDeltaMovement(), landing.atY(approachY()), leg, powered);
            if (highCavern && next != null) {
                // 越过山脊后按剩余高度下降，避免洞内寻路把高空当作另一层水平通道。
                if (next.climbing() || crossing && next.direct()) cave.reset();
                else next = null;
            }
        }
        if (next == null && (enclosed || !launching)) {
            next = cave.route(from, actor.getDeltaMovement(), landing, launching, powered, ticks);
        }
        boolean trappedBelow = next == null && !launching && enclosed && from.y + 4 < landing.getY()
            && actor.getDeltaMovement().horizontalDistance() < .45 && ticks >= nextBoost && ticks >= avoidCeilingUntil
            && ticks % 5 == 0;
        if (powered && (trappedBelow || !enclosed && launching
            && !planner.clearTakeoff(from, landing.atY(approachY()), next, surfacing))) {
            next = cave.verticalLaunch(from, landing, ticks);
        }
        if (next == null) return false;
        if (blockedSince >= 0) {
            blockedSince = -1;
            replansAfterBlock++;
        }
        if (!next.confined() && !next.direct() && !next.waiting() && (leg == null || leg.direct())) detours++;
        if (next.climbing() && (leg == null || !leg.climbing())) ridgeClimbs++;
        if (next.direct() && leg != null && !leg.confined() && !leg.direct() && !leg.waiting()) recoveries++;
        leg = next;
        return true;
    }

    private void aim(float pitch, boolean takeoff) {
        float yaw = yaw(takeoff, ticks < nextBoost - 12);
        if (cave.ascending() && !leg.waiting()) {
            // 竖井内只按跳跃。疾跑跳会带来一格以上的侧移，展开之前就可能撞墙。
            actor.applyNavigationInput(0, 0, yaw, -90, takeoff, false, false);
            return;
        }
        actor.applyNavigationInput(takeoff ? 1 : 0, 0, yaw, pitch, takeoff, takeoff && actor.getFoodData().getFoodLevel() > 6, false);
    }

    private float yaw(boolean takeoff, boolean thrust) {
        double dx = leg.x() - actor.getX(), dz = leg.z() - actor.getZ();
        var motion = actor.getDeltaMovement();
        if (!takeoff && actor.isFallFlying()) {
            // 滑翔时速度方向滞后于视角。按预计惯性位移修正转向，进场时反向消速。
            double lead = thrust ? 1.4 : 6;
            if (leg.direct() && distanceTo(landing) < 12 && actor.getY() - landing.getY() < 4) {
                lead = narrowLanding ? 5.5 : 3;
            }
            dx -= lead * motion.x;
            dz -= lead * motion.z;
        }
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    static boolean safeRocket(ItemStack stack) {
        if (stack.isEmpty() || stack.getItem() != Items.FIREWORK_ROCKET) return false;
        var data = stack.get(DataComponents.FIREWORKS);
        return data != null && data.explosions().isEmpty() && data.flightDuration() >= 1 && data.flightDuration() <= 3;
    }

    private int rocketSlot() {
        var inv = actor.getInventory();
        if (canUseRocket(actor.getOffhandItem())) return Inventory.SLOT_OFFHAND;
        if (canUseRocket(actor.getMainHandItem())) return inv.getSelectedSlot();
        for (int slot = 0; slot < Inventory.SELECTION_SIZE; slot++) {
            if (canUseRocket(inv.getItem(slot))) return slot;
        }
        return -1;
    }

    private boolean canUseRocket(ItemStack stack) {
        return safeRocket(stack) && stack.isItemEnabled(level.enabledFeatures()) && !actor.getCooldowns().isOnCooldown(stack);
    }

    private boolean rocketActive() {
        return rocket == null ? ticks < nextBoost - 12 : !rocket.isRemoved();
    }

    private void boost(int slot) {
        if (!actor.isFallFlying() || inLiquid() || actor.onGround()) return;
        var inv = actor.getInventory();
        var hand = slot == Inventory.SLOT_OFFHAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        if (hand == InteractionHand.MAIN_HAND) {
            inv.setSelectedSlot(slot);
            selectedRocket = slot;
        }
        var stack = actor.getItemInHand(hand);
        int before = stack.getCount();
        int duration = stack.get(DataComponents.FIREWORKS).flightDuration();
        if (!actor.gameMode.useItem(actor, level, stack, hand).consumesAction()) {
            nextBoost = ticks + 20;
            return;
        }
        actor.swing(hand, SwingAnimation.DEFAULT, true);
        if (cave.ascending()) verticalLaunches++;
        // 烟花的持续时间有随机偏差。洞内急转时根据实际推进状态计算惯性。
        rocket = level.getEntitiesOfClass(FireworkRocketEntity.class, actor.getBoundingBox().inflate(1),
            entity -> entity.tickCount == 0 && entity.getOwner() == actor).stream().findFirst().orElse(null);
        boosts++;
        consumed += Math.max(0, before - stack.getCount());
        // 等上一枚烟花的最长推进时间结束，避免连续点火。
        nextBoost = ticks + 10 * (1 + duration) + 14;
        actor.inventoryMenu.broadcastChanges();
    }

    /** 实际结算的生命与吸收值损失，避免同时回血掩盖落地伤害。 */
    public static void recordDamage(KikoPlayer actor, DamageSource source, float amount) {
        var flight = ACTIVE.get(actor);
        if (flight == null || amount <= 0) return;
        flight.damageTaken += amount;
        if (source.is(DamageTypes.FALL) || source.is(DamageTypes.STALAGMITE)
            || source.is(DamageTypes.FLY_INTO_WALL) && flight.distanceTo(flight.landing) < 12) {
            flight.landingDamage += amount;
        }
    }

    private void advance(MinecraftServer server) {
        if (result.isCancelled() || actor.level() != level || actor.isRemoved() || !actor.hasSession()
            || !actor.isAlive() || server.getPlayerList().getPlayer(actor.getUUID()) != actor
            || actor.isPassenger() || actor.isSpectator() || actor.getAbilities().flying) {
            finish("interrupted", "飞行被中断。");
            return;
        }
        ticks++;
        if (search != null && !surfacing) {
            findLaunch();
            return;
        }
        if (surfacing || inLiquid()) {
            surface();
            return;
        }
        if (actor.onGround()) {
            onGround();
            return;
        }
        airborne = true;
        boolean hitCeiling = actor.verticalCollision && !actor.verticalCollisionBelow;
        if (hitCeiling) {
            ceilingHits++;
            avoidCeilingUntil = ticks + 7;
            cave.reset();
        }
        if (!actor.isFallFlying()) {
            if (groundTicks > 0 && ++groundTicks < 15) return;
            if (++lostGlideTicks > 25 || remainingWear() == 0) {
                finish("interrupted", "滑翔中断或未成功展开鞘翅。");
                return;
            }
            if ((actor.getDeltaMovement().y > 0 && !hitCeiling) || !actor.tryToStartFallFlying()) {
                aim(0, false);
                return;
            }
            if (glidingTicks > glideStart) liftOffPlateau = false;
            glideStart = glidingTicks;
        }
        groundTicks = lostGlideTicks = 0;
        glidingTicks++;
        attempts.flying(actor.position());
        if (distance() + 3 < bestDistance) {
            bestDistance = distance();
            lastProgress = ticks;
        }
        if (cave.ascending() || ticks - lastPlan >= (leg.confined() ? 2 : REPLAN_INTERVAL) || actor.horizontalCollision || hitCeiling
            || leg.waiting() || glidingTicks == glideStart + 1) {
            updateRoute();
        }
        steer();
    }

    private boolean inLiquid() {
        // 本刻移动刚触水时，实体的流体标志可能要到下一刻才更新。
        if (actor.isInLiquid()) return true;
        var feet = actor.blockPosition();
        var fluid = level.getFluidState(feet);
        return !fluid.isEmpty() && actor.getY() < feet.getY() + fluid.getHeight(level, feet);
    }

    private boolean aboveLiquid() {
        var feet = actor.blockPosition();
        return !level.getFluidState(feet).isEmpty() || actor.getY() - feet.getY() < .5
            && !level.getFluidState(feet.below()).isEmpty();
    }

    private String surfaceFuelError() {
        return boosts >= budget ? "液面起飞需要烟花助推，剩余点火次数不足。"
            : "液面起飞需要在快捷栏或副手准备无爆炸效果的烟花火箭。";
    }

    private void floatUp() {
        actor.applyNavigationInput(0, 0, actor.getYRot(), -25, true, false, false);
    }

    /** 持续按跳跃上浮，原版判定已离开液面且悬空的当刻即可展开，不必等到下落。 */
    private void surface() {
        if (!surfacing) {
            surfacing = true;
            surfaceStart = ticks;
            trail.reset();
            if (particles) probes.clear();
        }
        if (ticks - surfaceStart > STALL_TICKS || remainingWear() == 0) {
            finish("interrupted", "无法浮出液面或鞘翅已失效。");
            return;
        }
        if (inLiquid()) {
            floatUp();
            // 水面被封时先游向出口，不在顶板下持续按跳跃。
            if ((ticks - surfaceStart) % 10 == 1) {
                var top = actor.blockPosition();
                while (top.getY() <= level.getMaxY() && !level.getFluidState(top).isEmpty()) top = top.above();
                if (!planner.canLaunch(Vec3.atBottomCenterOf(top))) {
                    if (actor.isInLava() || level.getFluidState(actor.blockPosition()).is(FluidTags.LAVA)) {
                        finish("interrupted", "熔岩上方被封住，无法安全起飞。");
                    } else seekLaunch(boosts < budget && rocketSlot() >= 0);
                } else if (particles) {
                    var line = new KikoPathParticles(actor.position(), true);
                    line.to(new Vec3(actor.getX(), top.getY(), actor.getZ()));
                    line.send(level);
                }
            }
            return;
        }
        if (actor.onGround()) {
            surfacing = false;
            String error = checkRoute();
            if (error != null) finish("interrupted", error);
            else beginLaunch();
            return;
        }
        if (diversion != null) {
            finish("interrupted", diversion);
            return;
        }
        if (ticks < nextBoost) {
            floatUp();
            return;
        }
        int slot = rocketSlot();
        if (boosts >= budget || slot < 0) {
            finish("interrupted", surfaceFuelError());
            return;
        }
        // 静水的液面略低于方块顶面。只把航线探测起点抬到水格上方，实体仍由原版移动。
        launchY = actor.getBlockY();
        if (!level.getFluidState(actor.blockPosition()).isEmpty()) launchY++;
        var from = new Vec3(actor.getX(), Math.max(actor.getY(), launchY), actor.getZ());
        liftOffPlateau = launchY > landing.getY();
        glideStart = glidingTicks;
        leg = null;
        cave.reset();
        if (!planner.canLaunch(from) || !plan(from, true) || !planner.clearTakeoff(from, landing.atY(approachY()), leg, true)) {
            seekLaunch(true);
            return;
        }
        if (!actor.isFallFlying() && !actor.tryToStartFallFlying()) {
            floatUp();
            return;
        }
        aim(leg.confined() ? -12 : -25, false);
        int before = boosts;
        boost(slot);
        if (boosts == before) return;
        surfaceLaunches++;
        attempts.launched(actor.position());
        search = null;
        surfacing = false;
        airborne = true;
        groundTicks = lostGlideTicks = 0;
        glidingTicks++;
        if (surfaceLaunches == 1) lastProgress = ticks;
    }

    private void onGround() {
        if (!airborne && ticks - launchTick <= 5) {
            aim(0, true);
            return;
        }
        actor.stopNavigationInput();
        if (glidingTicks == 0 || !airborne) {
            if (attempts.landed(actor.position())) failedTakeoffs++;
            seekLaunch(boosts < budget && rocketSlot() >= 0);
            return;
        }
        if (++groundTicks < 15 && (actor.isFallFlying() || actor.getDeltaMovement().horizontalDistance() > .005)) return;
        if (arrived()) {
            finish("arrived", "已在目标附近着陆。");
            return;
        }
        if (attempts.landed(actor.position())) failedTakeoffs++;
        if (blockedSince >= 0 && actor.position().distanceTo(Vec3.atBottomCenterOf(goal)) <= 24
            && Math.abs(actor.getY() - goal.getY()) <= 5 && (level.dimensionType().hasCeiling() || cave.covered(actor.position()))) {
            finish("landed", "洞内剩余航线受阻，已在附近落地。");
            return;
        }
        // 受击、擦过山脊或动力不足导致提前触地，重新检查装备、净空与剩余预算后再起跳。
        if (diversion == null && distanceTo(landing) > LANDING_RADIUS && ticks - lastProgress < STALL_TICKS) {
            if (ticks < nextBoost && boosts < budget) return;
            String error = checkRoute();
            if (error != null) {
                finish("landed", "提前着陆，" + error);
                return;
            }
            relaunches++;
            beginLaunch();
            return;
        }
        finish("landed", diversion == null ? "已着陆，尚未到达指定范围。" : diversion);
    }

    private void updateRoute() {
        boolean thrust = leg.confined() || leg.climbing() ? rocketActive() : ticks < nextBoost - 12;
        boolean fuel = boosts < budget && rocketSlot() >= 0;
        double distance = distanceTo(landing);
        if (diversion == null) {
            if (ticks - lastProgress >= STALL_TICKS) {
                divert("航线持续受阻，已改为就近降落。");
            } else if (remainingWear() <= 6 && distance > 60) {
                divert("鞘翅耐久不足，已改为就近降落。");
            } else if (!fuel && !thrust && distance > 75
                && distance > 10 * Math.max(0, actor.getY() - landing.getY()) + 40) {
                divert("烟花余量或预算不足，已改为就近降落。");
            } else if (distance <= KikoFlightPlanner.APPROACH_DISTANCE && planner.known(goal)
                && (!approaching || !planner.safeLanding(landing))) {
                approaching = true;
                var candidate = planner.landingOnApproach(actor.position(), goal);
                if (candidate != null) landing = candidate;
                else divert("目的地缺少安全落点，已改为就近降落。");
            }
        }
        if (diversion != null && ticks % 20 < REPLAN_INTERVAL && !planner.safeLanding(landing)) {
            findDiversion();
        }
        boolean powered = thrust || (fuel && diversion == null);
        trail.expire(ticks);
        if (trail.target() != null) {
            var back = trail.follow(actor.position(), cave, powered);
            if (back != null) {
                leg = back;
                lastPlan = ticks;
                return;
            }
            // 回到真实经过的航点，再从当前速度和位置重新搜索，保留原目标与烟花预算。
            cave.reset();
            leg = null;
        }
        if (!plan(powered)) {
            if (blockedSince < 0) blockedSince = ticks;
            if (diversion == null && ticks - blockedSince >= 5 && backtrack(powered)) return;
            if (diversion == null && ticks - blockedSince < 45) {
                holdForRoute();
                return;
            }
            divert("前方没有可用航线，已改为就近降落。");
            if (!plan(false)) {
                // 不朝未知区块或封闭区域继续加速，逆着当前速度转向等待空间恢复。
                holdForRoute();
            }
        } else if (diversion == null && !leg.waiting() && !cave.ascending()) {
            if (!leg.confined() && Math.abs(leg.turn()) >= 140 && backtrack(powered)) return;
            trail.remember(actor.position());
        }
        double remaining = distanceTo(landing);
        if (remaining < 40 && remaining > 7) narrowLanding = !planner.hasRunway(actor.position(), landing);
    }

    private boolean backtrack(boolean powered) {
        var back = trail.begin(actor.position(), cave, powered, ticks);
        if (back == null) return false;
        cave.reset();
        leg = back;
        lastPlan = ticks;
        if (particles) probes.clear();
        return true;
    }

    private void holdForRoute() {
        if (blockedSince < 0) blockedSince = ticks;
        var p = actor.position().subtract(actor.getDeltaMovement().scale(10));
        leg = new KikoFlightPlanner.Leg(p.x, p.z, 180, Double.NaN, true);
    }

    /** 仅在已加载的区块寻找备降点，不创建跨世界的强制加载票。 */
    private void divert(String reason) {
        if (diversion != null) return;
        trail.reset();
        diversion = reason;
        findDiversion();
    }

    private void findDiversion() {
        var motion = actor.getDeltaMovement();
        double heading = Math.atan2(motion.z, motion.x);
        boolean underground = level.dimensionType().hasCeiling() || cave.covered(actor.position());
        for (int range = 60; range >= 4; range -= 8) {
            for (int offset : DIVERSION_ANGLES) {
                double angle = heading + Math.toRadians(offset);
                int x = Mth.floor(actor.getX() + range * Math.cos(angle));
                int z = Mth.floor(actor.getZ() + range * Math.sin(angle));
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) continue;
                if (underground) {
                    // 下界高度图通常指向基岩顶层。只考虑当前洞层内能直接滑过去的地面。
                    int min = Math.max(level.getMinY() + 1, actor.getBlockY() - Math.min(26, range / 2 + 4));
                    for (int y = actor.getBlockY(); y >= min; y--) {
                        if (view.cell(x, y - 1, z) != KikoNavigator.Cell.SOLID) continue;
                        var candidate = new BlockPos(x, y, z);
                        if (planner.safeLanding(candidate) && cave.canReachLanding(actor.position(), candidate)) {
                            landing = candidate;
                            return;
                        }
                    }
                    continue;
                }
                int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15) + 1;
                var pos = new BlockPos(x, y, z);
                if (y <= actor.getY() && planner.safeLanding(pos) && planner.clearApproach(actor.position(), pos)) {
                    landing = pos;
                    return;
                }
            }
        }
    }

    private void steer() {
        if (leg.waiting()) {
            if (blockedSince >= 0) blockedTicks++;
            else waitingTicks++;
            var v = actor.getDeltaMovement();
            double room = cave.ceiling(actor.position(), v, 2, 5) - actor.getY();
            aim(room < 1.6 ? 16 : v.horizontalDistance() > .6 && room > 3 ? -16 : 0, false);
            return;
        }
        if (cave.ascending()) {
            aim(-90, false);
            if (diversion == null && boosts < budget && ticks >= nextBoost && ticks >= avoidCeilingUntil
                && !actor.isUsingItem() && !actor.horizontalCollision) {
                int slot = rocketSlot();
                if (slot >= 0) boost(slot);
            }
            return;
        }
        if (leg.confined() && (!leg.direct() || distanceTo(landing) > 24)) {
            steerCave();
            return;
        }
        int approach = approachY();
        double distance = distanceTo(landing), height = actor.getY() - approach;
        var velocity = actor.getDeltaMovement();
        double speed = velocity.horizontalDistance();
        double desired = Math.min(10, boosts == 0 ? distance * .16 : Math.max(-1, (distance - 11) * .1));
        if (leg.climbing()) desired = leg.climbTo() - approach;
        else if (leg.turn() != 0) desired = Math.max(desired, 6);
        double delta = desired - height;
        boolean needBoost = leg.climbing() ? speed < .7 || delta > 1.5 + Math.max(0, velocity.y) * 5
            : glidingTicks == glideStart + 1 ? height < 4 + distance / 7
            : distance > 36 && (speed < .78 && height < distance / 7 || delta > 5);
        if (diversion == null && boosts < budget && ticks >= nextBoost && needBoost
            && !actor.horizontalCollision && !actor.isUsingItem() && ticks >= avoidCeilingUntil) {
            int slot = rocketSlot();
            if (slot >= 0) boost(slot);
        }
        double vy = velocity.y;
        double angle = -delta * 4 + vy * 10 + (boosts > 0 ? 4 : 0);
        if (leg.climbing()) {
            // 按实测坡度调俯仰。接近山顶时逐步拉平，避免反复点火或因惯性冲过目标高度。
            double grade = Math.min(leg.ridge().grade(), Math.max(0, delta) * .22);
            if (rocketActive()) {
                angle = -Math.toDegrees(Math.atan(grade)) + (vy - speed * grade) * 4 - 1;
            } else {
                double targetVy = Math.clamp(delta * .17, -.2, Math.min(1.1, speed * grade));
                angle = -7 + (vy - targetVy) * 38;
            }
        }
        if (leg.direct() && boosts > 0 && ticks >= nextBoost - 12 && speed > .6) {
            // 无推力平飞时每刻自然下沉约 0.15 格。预留触地后滑行距离，按实测速率修正下滑角。
            double glideHeight = Math.clamp((distance - 4) * .15 / speed, 0, 10);
            double excess = height - glideHeight;
            angle = (excess > 0 ? 18 * Math.sqrt(excess) : 9 * excess) + (vy + .15) * 50;
        }
        if (narrowLanding && leg.direct() && distance < 40 && height < 8) {
            // 狭小平台按预计制动时间预留高度，越过前缘才允许下降到接触地面的高度。
            double clearance = Math.min(1.2, distance * .65) + distance * .1;
            angle = (height - clearance) * 9 + (vy + .12) * 38;
        }
        // 进场逐步拉平，预留从俯冲恢复到平飞所需的高度，避免大下降速度触地。
        if (leg.direct() && height >= 0 && vy < -.32 && height < 4 + 12 * vy * vy) {
            angle = Math.min(angle, -Math.min(35, (-vy - .2) * 55));
        }
        if (planner.descendingIntoTerrain(actor.position(), velocity, landing.getY())) angle = Math.min(angle, -15);
        if (actor.horizontalCollision) angle = leg.confined() ? 5 : -30;
        if (leg.confined() && distance < 10 && height > 3) {
            double toColumn = Math.hypot(leg.x() - actor.getX(), leg.z() - actor.getZ());
            angle = Math.clamp(28 + 45 * (vy + .25), 0, toColumn > 3.5 ? 12 : 42);
        }
        angle = avoidRoof(velocity, angle);
        float pitch = (float) Math.clamp(angle, leg.climbing() ? -58 : -36, 55);
        if (leg.confined() && (distance > 8 || height > 3) && speed > .45) {
            boolean thrust = rocketActive();
            int ahead = height > 3 ? 5 : Math.clamp(Mth.floor((distance - 5) / speed), 2, thrust ? 5 : 8);
            var look = cave.avoid(actor.position(), velocity, yaw(false, thrust), pitch, thrust, ahead);
            actor.applyNavigationInput(0, 0, look.yaw(), look.pitch(), false, false, false);
        } else aim(pitch, false);
    }

    private double avoidRoof(Vec3 velocity, double pitch) {
        int ceiling = cave.ceiling(actor.position(), velocity, 3, 8);
        double space = ceiling - actor.getY();
        if (ticks < avoidCeilingUntil && space < 2) return Math.max(16, pitch);
        if (space < .6) return pitch;
        if (space < 1.3) return Math.max(16, pitch);
        if (velocity.y > 0 && space < 1.65 + 4 * velocity.y) return Math.max(9, pitch);
        return pitch;
    }

    /** 低顶下按通道中可飞高度控速，滑翔和烟花推进分别调节俯仰。 */
    private void steerCave() {
        var velocity = actor.getDeltaMovement();
        double speed = velocity.horizontalDistance();
        double heightError = leg.climbTo() - actor.getY();
        double dx = leg.x() - actor.getX(), dz = leg.z() - actor.getZ();
        double ahead = Math.hypot(dx, dz);
        boolean corner = speed > .5 && ahead > 2 && (dx * velocity.x + dz * velocity.z) < speed * ahead * .55;
        boolean needsThrust = speed < .88 || heightError > 1.45 || corner;
        boolean aboveGoal = distanceTo(landing) < 12 && actor.getY() > landing.getY() + 3;
        int slot = !aboveGoal && diversion == null && needsThrust && boosts < budget && ticks >= nextBoost && ticks >= avoidCeilingUntil
            && !actor.horizontalCollision && !actor.isUsingItem() && ahead > 3 ? rocketSlot() : -1;
        boolean thrust = slot >= 0 || rocketActive();
        double pitch;
        if (thrust) {
            pitch = -heightError * 8 + velocity.y * 12 - 1;
        } else {
            pitch = -7 / Math.max(.55, speed) - heightError * 9 + velocity.y * 47;
        }
        pitch = avoidRoof(velocity, pitch);
        var look = cave.avoid(actor.position(), velocity, yaw(false, thrust), (float) Math.clamp(pitch, -32, 35), thrust);
        if (slot >= 0 && !look.clear()) {
            look = cave.avoid(actor.position(), velocity, yaw(false, false), -10, false);
            slot = -1;
        }
        actor.applyNavigationInput(0, 0, look.yaw(), look.pitch(), false, false, false);
        if (slot >= 0) boost(slot);
    }

    private void showPath() {
        if (result.isDone() || surfacing || ticks < nextParticleTick || groundTicks > 0 || launchWalk != null) return;
        // 只有本刻复核过的航线才画实线。即使没有可飞航线，也要能看到搜索停在哪里。
        boolean route = search == null && leg != null && !leg.waiting() && lastPlan == ticks;
        if (!route && !probes.pending()) return;
        var from = actor.position();
        var line = new KikoPathParticles(from, true);
        probes.plot(line);
        if (route) {
            if (trail.target() != null) line.backtrack(trail.target());
            else if (leg.confined()) cave.plot(line, leg, landing);
            else leg.plotOpen(line, from, landing.atY(approachY()));
        }
        line.send(level);
        nextParticleTick = ticks + KikoPathParticles.INTERVAL;
    }

    public static void tick(MinecraftServer server) {
        if (ACTIVE.isEmpty()) return;
        for (var flight : List.copyOf(ACTIVE.values())) {
            try {
                flight.advance(server);
                if (flight.particles) flight.showPath();
            } catch (RuntimeException failure) {
                LogUtils.getLogger().warn("麦泽鞘翅飞行中断", failure);
                flight.finish("interrupted", "飞行操作异常，请核对实际位置。");
            }
        }
    }

    public static void cancel(KikoPlayer actor) {
        var flight = ACTIVE.get(actor);
        if (flight != null) flight.finish("interrupted", "飞行已取消。");
    }

    public static void close() {
        for (var flight : List.copyOf(ACTIVE.values())) flight.finish("interrupted", "服务器正在关闭。");
    }

    private void finish(String status, String reason) {
        if (!ACTIVE.remove(actor, this)) return;
        if (launchWalk != null && !launchWalk.isDone()) KikoNavigator.cancel(actor);
        actor.stopNavigationInput();
        // 中途取消只松开输入并平视，不在高空强制收翼。
        if (actor.isFallFlying()) actor.setXRot(0);
        var inv = actor.getInventory();
        if (selectedRocket >= 0 && inv.getSelectedSlot() == selectedRocket) inv.setSelectedSlot(originalSlot);
        result.complete(report(status, reason));
    }

    private Map<String, Object> report(String status, String reason) {
        var out = new LinkedHashMap<String, Object>();
        out.put("status", status);
        out.put(status.equals("interrupted") ? "error" : "reason", reason);
        out.put("player", KikoFabric.playerPosition(actor));
        out.put("goal", List.of(goal.getX(), goal.getY(), goal.getZ()));
        out.put("landing_target", List.of(landing.getX(), landing.getY(), landing.getZ()));
        out.put("flight_ticks", glidingTicks);
        out.put("boosts", boosts);
        out.put("rockets_consumed", consumed);
        out.put("on_ground", actor.onGround());
        out.put("fall_flying", actor.isFallFlying());
        out.put("horizontal_distance", Math.round(distance() * 10) / 10.0);
        out.put("detours", detours);
        out.put("ridge_climbs", ridgeClimbs);
        out.put("route_recoveries", recoveries);
        out.put("relaunches", relaunches);
        out.put("launch_moves", launchMoves);
        out.put("failed_takeoffs", failedTakeoffs);
        out.put("vertical_launches", verticalLaunches);
        out.put("surface_launches", surfaceLaunches);
        out.put("cave_plans", cave.plans());
        out.put("backtracks", trail.backtracks());
        out.put("ceiling_hits", ceilingHits);
        out.put("blocked_recoveries", replansAfterBlock);
        out.put("blocked_ticks", blockedTicks);
        if (noLaunchSite) out.put("no_launch_site", true);
        out.put("chunk_wait_ticks", waitingTicks);
        out.put("damage_taken", damageTaken);
        out.put("landing_damage", landingDamage);
        return out;
    }
}
