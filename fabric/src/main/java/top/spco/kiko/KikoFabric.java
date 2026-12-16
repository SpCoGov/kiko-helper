package top.spco.kiko;

import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.KikoIntent.Action;
import top.spco.kiko.ai.WorkerDrops;
import top.spco.kiko.session.KikoConversations;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.world.AuraRules;
import top.spco.kiko.world.KikoBlockData;
import top.spco.kiko.world.KikoBlockInteract;
import top.spco.kiko.world.KikoCarpet;
import top.spco.kiko.world.KikoConsume;
import top.spco.kiko.world.KikoElytra;
import top.spco.kiko.world.KikoContainerOps;
import top.spco.kiko.world.KikoCrafting;
import top.spco.kiko.world.KikoEntities;
import top.spco.kiko.world.KikoItemDrop;
import top.spco.kiko.world.KikoNavigator;
import top.spco.kiko.world.KikoNavigator.Travel;
import top.spco.kiko.world.KikoRecipes;
import top.spco.kiko.world.KikoSeedSearch;
import top.spco.kiko.world.KikoSpecialSlots;
import top.spco.kiko.world.WorldReadQueue;
import top.spco.kiko.world.KikoVillagers;
import top.spco.kiko.world.KikoWarehouseVisualizer;
import top.spco.kiko.world.KikoWorld;
import ch.endte.syncmatica.Syncmatica;
import ch.endte.syncmatica.extended_core.PlayerIdentifier;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Mob;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ToIntBiFunction;

/**
 * 麦泽 Fabric 专服入口类。
 *
 * <p>负责注册服务端生命周期钩子、每刻调度循环、公屏聊天监听、{@code /kiko} 命令树以及世界工具分发。
 */
public final class KikoFabric implements DedicatedServerModInitializer {
    private final KikoService service = new KikoService();
    private final KikoConversations chats = new KikoConversations(service);
    private final KikoAutoStop autoStop = new KikoAutoStop();

    @Override
    public void onInitializeServer() {
        chats.prepareConfig();
        service.prepareConfig("kiko_helper");
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            autoStop.reset();
            chats.openAgent(server);
            service.open(server, chats);
            KikoExternalBridge.attach(server, chats);
        });
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, parameters) -> {
            if (service.enabled() && !(sender instanceof KikoPlayer) && KikoIntent.mentionsKiko(message.signedContent()))
                chats.publicMessage(sender.createCommandSourceStack(), message.signedContent());
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> chats.playerJoined(handler.player));
        // 网络断开回调可能来自 Netty 线程。玩家列表移除前在主线程判定最后一名真人并处理会话。
        ServerPlayerEvents.LEAVE.register(player ->
            chats.playerDisconnected(player, autoStop.finishCurrentTurn(player.level().getServer(), player)));
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> chats.forgetAttacker(entity.getUUID()));
        // 自然刷走的怪物没有死亡事件。跨维度或随区块卸载的生物仍可能回来。
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (entity instanceof Mob && entity.getRemovalReason() != null && entity.getRemovalReason().shouldDestroy())
                chats.forgetAttacker(entity.getUUID());
        });
        ServerTickEvents.END_LEVEL_TICK.register(chats::publishGameTick);
        ServerTickEvents.END_SERVER_TICK.register(service::tick);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 100 == 0) server.getAllLevels().forEach(WorkerDrops::retry);
        });
        ServerTickEvents.END_SERVER_TICK.register(KikoCarpet::tick);
        ServerTickEvents.END_SERVER_TICK.register(KikoNavigator::tick);
        ServerTickEvents.END_SERVER_TICK.register(KikoBlockInteract::tick);
        ServerTickEvents.END_SERVER_TICK.register(KikoConsume::tick);
        ServerTickEvents.END_SERVER_TICK.register(KikoElytra::tick);
        ServerTickEvents.END_SERVER_TICK.register(KikoVillagers::tick);
        ServerTickEvents.END_SERVER_TICK.register(server -> WorldReadQueue.tick());
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resources, success) -> {
            if (success) KikoRecipes.clearIndex();
        });
        ServerTickEvents.END_SERVER_TICK.register(KikoWarehouseVisualizer::tick);
        ServerTickEvents.END_SERVER_TICK.register(this::finishTick);
        EmptyServerTick.EVENT.register(server -> {
            service.tick(server);
            finishTick(server);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            autoStop.reset();
            KikoExternalBridge.detach();
            chats.close();
            KikoCarpet.close();
            WorldReadQueue.close();
            KikoRecipes.clearIndex();
            KikoWarehouseVisualizer.close();
            // service.close 内部会统一关闭村民交互、方块交互与寻路控制器并下线 Kiko 实体。
            service.close(server);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("kiko")
                .then(top.spco.kiko.session.AgentCommands.build(chats,true))
                .then(top.spco.kiko.session.AgentCommands.build(chats,false))
                .then(top.spco.kiko.session.AgentInteractions.build(chats,"questions"))
                .then(top.spco.kiko.session.AgentInteractions.build(chats,"answer"))
                .then(top.spco.kiko.session.AgentInteractions.build(chats,"wait"))
                .then(top.spco.kiko.session.AgentInteractions.build(chats,"until"))
                .then(top.spco.kiko.session.AgentInteractions.build(chats,"timers"))
                .then(Commands.literal("start")
                    .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                    .executes(context -> service.setEnabled(context.getSource(), true)))
                .then(Commands.literal("stop")
                    .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                    .executes(context -> {
                        int result = service.setEnabled(context.getSource(), false);
                        if (!service.enabled()) chats.cancelAll();
                        return result;
                    }))
                .then(Commands.literal("web")
                    .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                    .executes(context -> service.webInfo(context.getSource())))
                .then(autoStop.command())
                .then(killAuraCommand())
                .then(Commands.literal("events")
                    .executes(context -> chats.eventCommand(context.getSource(), "status", 0))
                    .then(Commands.literal("attack")
                        .then(Commands.literal("on").executes(context -> chats.eventCommand(context.getSource(), "attack_on", 0)))
                        .then(Commands.literal("off").executes(context -> chats.eventCommand(context.getSource(), "attack_off", 0))))
                    .then(Commands.literal("hunger")
                        .then(Commands.literal("off").executes(context -> chats.eventCommand(context.getSource(), "hunger_off", 0)))
                        .then(Commands.literal("any").executes(context -> chats.eventCommand(context.getSource(), "hunger_any", 0)))
                        .then(Commands.literal("below")
                            .then(Commands.argument("threshold", IntegerArgumentType.integer(1, 20))
                                .executes(context -> chats.eventCommand(context.getSource(), "hunger_below",
                                    IntegerArgumentType.getInteger(context, "threshold")))))))
                .then(Commands.literal("spawnpoint")
                    .executes(context -> service.setSpawn(context.getSource(), context.getSource().getPosition()))
                    .then(Commands.argument("pos", Vec3Argument.vec3(false)).executes(context ->
                        service.setSpawn(context.getSource(), Vec3Argument.getVec3(context, "pos")))))
                .then(gotoTargets("goto", Travel.AUTO)
                    .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                    .then(Commands.literal("stop").executes(context -> runGotoStop(context.getSource())))
                    .then(gotoTargets("walk", Travel.WALK))
                    .then(gotoTargets("fly", Travel.FLY)))
                .then(Commands.literal("progress").executes(context -> runAction(context.getSource(), Action.PROGRESS)))
                .then(Commands.literal("queue")
                    .executes(context -> runAction(context.getSource(), Action.QUEUE, "", 0))
                    .then(Commands.argument("index", IntegerArgumentType.integer(1)).executes(context ->
                        runAction(context.getSource(), Action.QUEUE, "", IntegerArgumentType.getInteger(context, "index")))))
                .then(Commands.literal("cancel").executes(context -> runAction(context.getSource(), Action.CANCEL)))
                .then(Commands.literal("steer")
                    .then(Commands.argument("message", StringArgumentType.greedyString()).executes(context ->
                        runAction(context.getSource(), Action.STEER, StringArgumentType.getString(context, "message"), 0))))
                .then(Commands.literal("enqueue")
                    .then(Commands.argument("question", StringArgumentType.greedyString()).executes(context ->
                        runAction(context.getSource(), Action.ASK, StringArgumentType.getString(context, "question"), 0))))
                .then(Commands.literal("new").executes(context -> runAction(context.getSource(), Action.NEW)))
                .then(Commands.literal("clear").executes(context -> runAction(context.getSource(), Action.NEW)))
                .then(Commands.literal("resume")
                    .executes(context -> runAction(context.getSource(), Action.RESUME))
                    .then(Commands.argument("id", LongArgumentType.longArg(1)).executes(context ->
                        runAction(context.getSource(), Action.RESUME, "", LongArgumentType.getLong(context, "id")))))
                .then(Commands.literal("history")
                    .executes(context -> runAction(context.getSource(), Action.HISTORY))
                    .then(Commands.argument("keyword", StringArgumentType.greedyString()).executes(context ->
                        runAction(context.getSource(), Action.HISTORY, StringArgumentType.getString(context, "keyword"), 0))))
                .then(Commands.literal("transcript")
                    .executes(context -> runAction(context.getSource(), Action.TRANSCRIPT, "", 1))
                    .then(Commands.argument("page", IntegerArgumentType.integer(1)).executes(context ->
                        runAction(context.getSource(), Action.TRANSCRIPT, "", IntegerArgumentType.getInteger(context, "page")))))
                .then(Commands.literal("delete")
                    .then(Commands.argument("id", LongArgumentType.longArg(1)).executes(context ->
                        runAction(context.getSource(), Action.DELETE, "", LongArgumentType.getLong(context, "id")))))
                .then(Commands.literal("compact").executes(context -> runAction(context.getSource(), Action.COMPACT)))
                .then(Commands.literal("context").executes(context -> runAction(context.getSource(), Action.CONTEXT)))
                .then(Commands.literal("scoreboard")
                    .executes(context -> chats.toggleSidebar(context.getSource(), service.enabled()))
                    .then(Commands.literal("gold").executes(context ->
                        chats.configureSidebar(context.getSource(), "gold", service.enabled())))
                    .then(Commands.literal("blue").executes(context ->
                        chats.configureSidebar(context.getSource(), "blue", service.enabled())))
                    .then(Commands.literal("pink").executes(context ->
                        chats.configureSidebar(context.getSource(), "pink", service.enabled())))
                    .then(Commands.literal("green").executes(context ->
                        chats.configureSidebar(context.getSource(), "green", service.enabled())))
                    .then(Commands.literal("on").executes(context ->
                        chats.configureSidebar(context.getSource(), "on", service.enabled())))
                    .then(Commands.literal("off").executes(context ->
                        chats.configureSidebar(context.getSource(), "off", service.enabled()))))
                .then(Commands.literal("model")
                    .executes(context -> runAction(context.getSource(), Action.MODEL))
                    .then(Commands.argument("target", StringArgumentType.greedyString())
                        .executes(context -> runAction(context.getSource(), Action.MODEL,
                            StringArgumentType.getString(context, "target"), 0))))
                .then(Commands.literal("skill")
                    .executes(context -> runAction(context.getSource(), Action.SKILL_LIST))
                    .then(Commands.literal("list").executes(context -> runAction(context.getSource(), Action.SKILL_LIST)))
                    .then(Commands.literal("reload").executes(context -> runAction(context.getSource(), Action.SKILL_RELOAD)))
                    .then(Commands.literal("enable")
                        .then(Commands.argument("name", StringArgumentType.word())
                            .suggests((context, builder) -> chats.suggestSkills(builder, false))
                            .executes(context ->
                                runAction(context.getSource(), Action.SKILL_ENABLE, StringArgumentType.getString(context, "name"), 0))))
                    .then(Commands.literal("disable")
                        .then(Commands.argument("name", StringArgumentType.word())
                            .suggests((context, builder) -> chats.suggestSkills(builder, false))
                            .executes(context ->
                                runAction(context.getSource(), Action.SKILL_DISABLE, StringArgumentType.getString(context, "name"), 0))))
                    .then(Commands.literal("delete")
                        .then(Commands.argument("name", StringArgumentType.word())
                            .suggests((context, builder) -> chats.suggestSkills(builder, true))
                            .executes(context ->
                                runAction(context.getSource(), Action.SKILL_DELETE, StringArgumentType.getString(context, "name"), 0))))
                    .then(Commands.literal("remove")
                        .then(Commands.argument("name", StringArgumentType.word())
                            .suggests((context, builder) -> chats.suggestSkills(builder, true))
                            .executes(context ->
                                runAction(context.getSource(), Action.SKILL_DELETE, StringArgumentType.getString(context, "name"), 0))))
                    .then(Commands.literal("scope")
                        .then(Commands.argument("name", StringArgumentType.word())
                            .suggests((context, builder) -> chats.suggestSkills(builder, false))
                            .executes(context ->
                                runAction(context.getSource(), Action.SKILL_SCOPE, StringArgumentType.getString(context, "name"), 0))
                            .then(Commands.argument("targets", StringArgumentType.greedyString())
                                .suggests((context, builder) -> chats.suggestSkillScopeTargets(context.getSource(), builder))
                                .executes(context ->
                                    runAction(context.getSource(), Action.SKILL_SCOPE,
                                        StringArgumentType.getString(context, "name") + " "
                                            + StringArgumentType.getString(context, "targets"), 0))))))
                .then(Commands.literal("warehouse")
                    .executes(context -> KikoWarehouseVisualizer.list(context.getSource()))
                    .then(Commands.literal("list")
                        .executes(context -> KikoWarehouseVisualizer.list(context.getSource())))
                    .then(Commands.literal("show")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                        .executes(context -> KikoWarehouseVisualizer.showAll(
                            context.getSource(), KikoWarehouseVisualizer.DEFAULT_DURATION_SECONDS))
                        .then(Commands.argument("target", StringArgumentType.greedyString())
                            .suggests(KikoWarehouseVisualizer::suggestTargets)
                            .executes(context -> KikoWarehouseVisualizer.showByCommand(
                                context.getSource(), StringArgumentType.getString(context, "target")))))
                    .then(Commands.literal("hide")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                        .executes(context -> KikoWarehouseVisualizer.stop(context.getSource())))
                    .then(Commands.literal("stop")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
                        .executes(context -> KikoWarehouseVisualizer.stop(context.getSource()))))
                .then(Commands.literal("warehouses")
                    .executes(context -> KikoWarehouseVisualizer.list(context.getSource())))
                .then(Commands.argument("prompt", StringArgumentType.greedyString())
                    .executes(context -> chats.message(context.getSource(), StringArgumentType.getString(context, "prompt"))))
        ));
    }

    /** 游戏时钟暂停时仍需处理到期任务、管理命令和一次性停服。 */
    private void finishTick(MinecraftServer server) {
        boolean draining = autoStop.tick(server, chats);
        if (!server.isRunning()) return;
        chats.tick(server, service.enabled(), draining);
        service.releaseIdlePlayer(server);
    }

    private LiteralArgumentBuilder<CommandSourceStack> killAuraCommand() {
        var command = Commands.literal("killaura")
            .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
            .executes(context -> chats.auraCommand(context.getSource(), "status"));
        for (var preset : AuraRules.PRESETS)
            command.then(Commands.literal(preset).executes(context -> chats.auraCommand(context.getSource(), preset)));
        return command.then(Commands.literal("off").executes(context -> chats.auraCommand(context.getSource(), "off")));
    }

    private int runAction(CommandSourceStack source, Action action) {
        return runAction(source, action, "", 0);
    }

    private int runAction(CommandSourceStack source, Action action, String argument, long number) {
        if (!service.enabled()) {
            KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
            return 0;
        }
        return chats.accept(source, action, argument, number);
    }

    private LiteralArgumentBuilder<CommandSourceStack> gotoTargets(String name, Travel travel) {
        var pos = gotoEndpoint(Commands.argument("pos", BlockPosArgument.blockPos()),
            (ctx, show) -> runGoto(ctx.getSource(), BlockPosArgument.getBlockPos(ctx, "pos"), 0, travel.withParticles(show)));
        var range = gotoEndpoint(Commands.argument("range", IntegerArgumentType.integer(0, KikoNavigator.MAX_RANGE)),
            (ctx, show) -> runGoto(ctx.getSource(), BlockPosArgument.getBlockPos(ctx, "pos"),
                IntegerArgumentType.getInteger(ctx, "range"), travel.withParticles(show)));
        if (travel.mode() == Travel.Mode.FLY) {
            range.then(gotoEndpoint(Commands.argument("max_rockets", IntegerArgumentType.integer(0)),
                (ctx, show) -> runGoto(ctx.getSource(), BlockPosArgument.getBlockPos(ctx, "pos"),
                    IntegerArgumentType.getInteger(ctx, "range"), Travel.fly(IntegerArgumentType.getInteger(ctx, "max_rockets")).withParticles(show))));
        }
        var targets = Commands.literal(name).then(pos.then(range));
        for (String route : new String[]{"route", "path"}) {
            targets.then(Commands.literal(route).then(Commands.argument("waypoints", StringArgumentType.greedyString())
                .executes(ctx -> runGotoRoute(ctx.getSource(), StringArgumentType.getString(ctx, "waypoints"), travel))));
        }
        return targets;
    }

    // 每个原本可执行的节点都能直接追加开关，无需先填半径或烟花预算。
    private static <T> RequiredArgumentBuilder<CommandSourceStack, T> gotoEndpoint(
        RequiredArgumentBuilder<CommandSourceStack, T> node, ToIntBiFunction<CommandContext<CommandSourceStack>, Boolean> run) {
        return node.executes(ctx -> run.applyAsInt(ctx, false))
            .then(Commands.argument("particles", BoolArgumentType.bool())
                .executes(ctx -> run.applyAsInt(ctx, BoolArgumentType.getBool(ctx, "particles"))));
    }

    private int runGoto(CommandSourceStack source, BlockPos pos, int range, Travel travel) {
        if (!service.enabled()) {
            KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
            return 0;
        }
        return chats.adminGoto(source, pos, range, travel);
    }

    private int runGotoRoute(CommandSourceStack source, String waypoints, Travel travel) {
        if (!service.enabled()) {
            KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
            return 0;
        }
        return chats.adminGotoRoute(source, waypoints, travel);
    }

    private int runGotoStop(CommandSourceStack source) {
        if (!service.enabled()) {
            KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
            return 0;
        }
        return chats.adminGotoStop(source);
    }

    public static Object worldTool(CommandSourceStack source, String name, JsonObject args) {
        return worldTool(source, KikoPlayer.online(source.getServer()), name, args);
    }

    /**
     * 将模型请求的世界交互与只读查询工具按工具名路由至对应的服务端处理器。
     */
    public static Object worldTool(CommandSourceStack source, KikoPlayer actor, String name, JsonObject args) {
        var server = source.getServer();
        if (KikoConsume.active(actor) && (KikoEntityLease.requiresBodyLease(name) || "handover_to_kiko".equals(name))) {
            return Map.of("error", "当前正在进食或饮用，请等本次使用结束。");
        }
        if (KikoElytra.active(actor) && KikoEntityLease.requiresBodyLease(name)) {
            return Map.of("error", "正在鞘翅飞行，请等待本次飞行结束。");
        }
        // 使用槽号的工具看到的物品应与背包查询一致，不能读写光环临时交换的格子。
        if (actor != null && (KikoEntityLease.requiresBodyLease(name) || "handover_to_kiko".equals(name)
            || "read_shulker_boxes".equals(name) || ("get_player_inventory".equals(name)
                && actor.getGameProfile().name().equalsIgnoreCase(args.get("name").getAsString())))) {
            actor.aura().restore();
        }
        return switch (name) {
            case "fake_player_spawn", "fake_player_despawn", "fake_player_action", "fake_player_move",
                 "fake_player_walk_to", "fake_player_transfer" -> KikoCarpet.control(source, name, args);
            case "syncmatica_placements" -> {
                var context = Syncmatica.getContext(Syncmatica.SERVER_CONTEXT);
                if (context == null || !context.isStarted()) {
                    yield Map.of("error", "Syncmatica 服务端尚未就绪。");
                }
                JsonArray placements = new JsonArray();
                for (var placement : context.getSyncmaticManager().getAll()) {
                    JsonObject row = new JsonObject();
                    row.addProperty("id", placement.getId().toString());
                    row.addProperty("display_name", placement.getName());
                    row.addProperty("file_name", placement.getFileName());
                    var owner = placement.getOwner();
                    if (owner != null && !PlayerIdentifier.MISSING_PLAYER_UUID.equals(owner.uuid)) {
                        var sharedBy = new JsonObject();
                        sharedBy.addProperty("name", owner.getName());
                        sharedBy.addProperty("uuid", owner.uuid == null ? null : owner.uuid.toString());
                        row.add("owner", sharedBy);
                    }
                    row.add("origin", placement.getOrigin().toJson());
                    placements.add(row);
                }
                yield Map.of("placements", placements);
            }
            case "list_fake_players" -> Map.of("players", server.getPlayerList().getPlayers().stream()
                .filter(KikoWorld::isCarpetFakePlayer)
                .map(KikoFabric::playerPosition)
                .toList());
            case "list_nearby_entities" -> KikoEntities.listNearbyEntities(source, actor, args);
            case "get_entities_info" -> KikoEntities.getEntitiesInfo(source, args);
            case "search_villagers" -> KikoVillagers.searchVillagers(source, actor, args);
            case "trade_with_villager" -> KikoVillagers.tradeWithVillager(source, actor, args);
            case "cycle_villager_trades" -> KikoVillagers.cycleVillagerTrades(source, actor, args);
            case "locate_structures" -> KikoSeedSearch.locateStructures(source, actor, args);
            case "locate_biomes" -> KikoSeedSearch.locateBiomes(source, actor, args);
            case "find_slime_chunks" -> KikoSeedSearch.findSlimeChunks(source, actor, args);
            case "locate_features" -> KikoSeedSearch.locateFeatures(source, actor, args);
            case "get_player_info", "get_player_inventory" -> KikoWorld.queryPlayer(source,
                args.get("name").getAsString(), name.equals("get_player_inventory"));
            case "get_world_info" -> KikoWorld.worldInfo(source, args.get("dimension").getAsString());
            case "read_blocks" -> KikoWorld.readBlocks(source, args);
            case "read_block_data" -> KikoBlockData.readBlockData(source, args);
            case "read_container" -> KikoWorld.readContainer(source, args);
            case "read_containers" -> KikoWorld.readContainers(source, args);
            case "read_warehouse" -> KikoWorld.readWarehouse(source, args);
            case "lookup_recipes" -> KikoRecipes.lookupRecipes(source, args);
            case "calculate_crafting_materials" -> KikoRecipes.calculateCraftingMaterials(source, args);
            case "read_shulker_boxes" -> KikoWorld.readShulkerBoxes(source, actor, args);
            case "take_from_container" -> KikoWorld.takeFromContainer(source, actor, args);
            case "batch_take_from_container" -> KikoContainerOps.batchTakeFromContainer(source, actor, args);
            case "put_into_container" -> KikoContainerOps.putIntoContainer(source, actor, args);
            case "manage_special_slot" -> KikoSpecialSlots.manage(source, actor, args);
            case "consume_item" -> KikoConsume.start(source, actor, args);
            case "kiko_fly_to" -> KikoElytra.start(source, actor, args);
            case "shulker_box_transfer" -> KikoWorld.shulkerBoxTransfer(source, actor, args);
            case "container_shulker_transfer" -> KikoContainerOps.containerShulkerTransfer(source, actor, args);
            case "handover_to_kiko" -> KikoContainerOps.handoverToKiko(source, actor, args);
            case "drop_items" -> KikoItemDrop.dropItems(source, actor, args);
            case "craft_items" -> KikoCrafting.craftItems(source, actor, args);
            case "validate_crafting_tables" -> KikoCrafting.validateCraftingTables(source, args);
            case "scan_warehouse_crafting_tables" -> KikoCrafting.scanWarehouseCraftingTables(source, args);
            case "inspect_crafting_tables" -> KikoCrafting.inspectCraftingTables(source, actor, args);
            case "validate_stonecutters" -> KikoCrafting.validateStonecutters(source, args);
            case "scan_warehouse_stonecutters" -> KikoCrafting.scanWarehouseStonecutters(source, args);
            case "inspect_stonecutters" -> KikoCrafting.inspectStonecutters(source, actor, args);
            case "kiko_walk_to" -> KikoNavigator.walkTo(source, actor, args);
            case "interact_blocks" -> KikoBlockInteract.interact(source, actor, args);
            case "execute_command" -> KikoWorld.execute(source, args.get("command").getAsString());
            case "read_chest" -> readChest(server, args);
            default -> Map.of("error", "Fabric 未注册这个工具。");
        };
    }

    private static Map<String, Object> readChest(MinecraftServer server, JsonObject location) {
        String dimension = location.get("dimension").getAsString();
        var dimId = Identifier.tryParse(dimension.strip());
        if (dimId == null) return Map.of("error", "无效的维度 ID：" + dimension);
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        BlockPos pos = new BlockPos(location.get("x").getAsInt(), location.get("y").getAsInt(), location.get("z").getAsInt());
        var data = KikoWorld.readContainerAt(level, pos);
        if (data.containsKey("error")) return data;
        var result = new LinkedHashMap<String, Object>();
        result.put("name", location.get("name").getAsString());
        result.putAll(data);
        return result;
    }

    public static Map<String, Object> playerPosition(ServerPlayer player) {
        return Map.of("name", player.getGameProfile().name(), "dimension", player.level().dimension().identifier().toString(),
            "position", new double[]{player.getX(), player.getY(), player.getZ()});
    }
}
