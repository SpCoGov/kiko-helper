package top.spco.kiko;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.result;

import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.KikoWorkers;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.session.TaskPreservingMessageWindow;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.web.KikoWebAuth;
import top.spco.kiko.world.KikoWarehouses;
import com.google.gson.JsonArray;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Style;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * 自定义技能创作与用户范围隔离、QQ/Discord 外部桥接沙盒及权限回归测试。
 */
public final class KikoBridgeChecks {
    private KikoBridgeChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        checkSkillCreation(dir, memory, false);
        checkSkillCreation(dir, memory, true);
        checkExternalBridge(memory);
    }

    private static void checkSkillCreation(Path dir, Path memory, boolean qq) throws Exception {
        Path root = dir.resolve("authored-skills");
        var original = SkillCatalog.load(root);
        String body = "1. 列出箱子。\n2. 读取各箱子的漏斗数量。\n".repeat(20).strip();
        var updated = new AtomicReference<>(original);
        String args = OpenAi.JSON.toJson(Map.of(
            "name", "hopper_stock", "description", "统计漏斗库存", "instructions", body, "scope_users", List.of()));
        try (var tools = qq ? KikoTools.forExternalCaller(memory, null, null, original)
                            : new KikoTools(memory, null, null, true, original)) {
            tools.enableSkillCreation((toolName, input) -> switch (toolName) {
                case "create_skill" -> {
                    var scope = new ArrayList<String>();
                    for (var el : input.getAsJsonArray("scope_users")) scope.add(el.getAsString());
                    updated.set(updated.get().create(root, input.get("name").getAsString(),
                        input.get("description").getAsString(), input.get("instructions").getAsString(), scope));
                    tools.updateSkills(updated.get());
                    yield Map.of("created", input.get("name").getAsString());
                }
                case "update_skill" -> {
                    var scope = new ArrayList<String>();
                    for (var el : input.getAsJsonArray("scope_users")) scope.add(el.getAsString());
                    SkillCatalog.updateCustomSkill(root, input.get("name").getAsString(),
                        input.get("description").getAsString(), input.get("instructions").getAsString(), scope);
                    updated.set(SkillCatalog.load(root));
                    tools.updateSkills(updated.get());
                    yield Map.of("updated", input.get("name").getAsString());
                }
                case "set_skill_scope" -> {
                    var scope = new ArrayList<String>();
                    for (var el : input.getAsJsonArray("scope_users")) scope.add(el.getAsString());
                    List<String> saved = SkillCatalog.setSkillUsers(root, input.get("name").getAsString(), scope);
                    updated.set(SkillCatalog.load(root));
                    tools.updateSkills(updated.get());
                    yield Map.of("skill", input.get("name").getAsString(), "scope_users", saved);
                }
                case "delete_skill" -> {
                    SkillCatalog.deleteCustomSkill(root, input.get("name").getAsString());
                    updated.set(SkillCatalog.load(root));
                    tools.updateSkills(updated.get());
                    yield Map.of("deleted", input.get("name").getAsString());
                }
                case "inspect_skill" -> Map.of("count", SkillCatalog.inspectAll(root).size());
                default -> Map.of("error", "unknown");
            });
            assert result(tools.call("create_skill", args)).get("created").getAsString().equals("hopper_stock");
            assert !original.entries.containsKey("hopper_stock");
            assert updated.get().entries.get("hopper_stock").body().equals(body);
            assert updated.get().entries.get("hopper_stock").allowedUsers().isEmpty();
            assert SkillCatalog.load(root).entries.equals(updated.get().entries);
            assert result(tools.call("load_skill", "{\"name\":\"hopper_stock\"}")).get("instructions").getAsString().equals(body);
            String editedBody = "1. 先查东仓漏斗。\n2. 再核对西仓漏斗。";
            String updateArgs = OpenAi.JSON.toJson(Map.of(
                "name", "hopper_stock", "description", "统计东西两仓漏斗", "instructions", editedBody, "scope_users", List.of()));
            assert result(tools.call("update_skill", updateArgs)).get("updated").getAsString().equals("hopper_stock");
            assert result(tools.call("load_skill", "{\"name\":\"hopper_stock\"}")).get("instructions").getAsString().equals(editedBody);
            assert result(tools.call("inspect_skill", "{\"name\":\"\"}")).get("count").getAsInt() == 3;
            var flight = result(tools.call("load_skill", "{\"name\":\"elytra_flight\"}"));
            assert flight.get("instructions").getAsString().contains("manage_special_slot");
            assert flight.get("instructions").getAsString().contains("minecraft:firework_rocket");

            // 用户限定技能可见性、@s 归一化、防昵称冒充及内置技能 .users 旁路限定
            assert SkillCatalog.resolveAndNormalizeUsers(List.of("@s"), "uuid-alice", "Alice").equals(List.of("Alice"));
            assert SkillCatalog.resolveAndNormalizeUsers(List.of("@s"), "qq:10086", "QQ:Alice").equals(List.of("qq:10086"));
            assert SkillCatalog.resolveAndNormalizeUsers(List.of("Alice", "all"), "uuid-alice", "Alice").isEmpty();

            assert result(tools.call("set_skill_scope",
                "{\"name\":\"hopper_stock\",\"scope_users\":[\"Alice\",\"550e8400-e29b-41d4-a716-446655440000\",\"qq:10086\"]}"))
                .getAsJsonArray("scope_users").size() == 3;
            var reloadedScoped = SkillCatalog.load(root);
            assert reloadedScoped.entries.get("hopper_stock").allowedUsers()
                .equals(List.of("Alice", "550e8400-e29b-41d4-a716-446655440000", "qq:10086"));
            assert reloadedScoped.forOwner("uuid-other", "alice").entries.containsKey("hopper_stock");
            assert reloadedScoped.forOwner("550e8400e29b41d4a716446655440000", "RenamedPlayer").entries.containsKey("hopper_stock");
            assert reloadedScoped.forOwner("qq:10086", "QQ:昵称").entries.containsKey("hopper_stock");
            var bobCatalog = reloadedScoped.forOwner("uuid-bob", "Bob");
            assert !bobCatalog.entries.containsKey("hopper_stock") && bobCatalog.entries.containsKey("blueprint_lookup");
            assert !reloadedScoped.forOwner("console", "Console").entries.containsKey("hopper_stock");
            assert !reloadedScoped.forOwner("qq:99999", "QQ:Alice").entries.containsKey("hopper_stock");
            try (var bobTools = new KikoTools(memory, null, null, true, bobCatalog)) {
                assert !bobTools.definitions(null).toString().contains("hopper_stock");
                assert result(bobTools.call("load_skill", "{\"name\":\"hopper_stock\"}")).has("error");
            }
            SkillCatalog.setSkillUsers(root, "blueprint_lookup", List.of("Alice"));
            var builtinScoped = SkillCatalog.load(root);
            assert !builtinScoped.forOwner("uuid-bob", "Bob").entries.containsKey("blueprint_lookup");
            assert builtinScoped.forOwner("uuid-alice", "Alice").entries.containsKey("blueprint_lookup");
            SkillCatalog.setSkillUsers(root, "blueprint_lookup", List.of());
            assert !Files.exists(root.resolve("blueprint_lookup"));
            assert result(tools.call("set_skill_scope", "{\"name\":\"hopper_stock\",\"scope_users\":[]}"))
                .getAsJsonArray("scope_users").isEmpty();

            var folder = root.resolve("hopper_stock");
            var file = folder.resolve("SKILL.md");
            String saved = Files.readString(file);
            Files.createFile(folder.resolve(".disabled"));
            for (String id : List.of("hopper_stock", "blueprint_lookup", "elytra_flight")) {
                try { original.create(root, id, "覆盖测试", "新步骤"); throw new AssertionError("duplicate accepted"); }
                catch (FileAlreadyExistsException expected) { assert Files.readString(file).equals(saved); }
            }
            for (var invalid : List.of(List.of("../escape", "描述", body), List.of("new_skill", "一行\n两行", body),
                    List.of("new_skill", "描述", "  "), List.of("new_skill", "描述", "箱".repeat(12000)))) {
                try { original.create(root, invalid.get(0), invalid.get(1), invalid.get(2)); throw new AssertionError("invalid skill"); }
                catch (IllegalArgumentException expected) { assert !Files.exists(root.resolve("new_skill")); }
            }
            try (var reader = new KikoTools(memory, null, null, false, updated.get())) {
                assert result(reader.call("load_skill", "{\"name\":\"hopper_stock\"}")).get("instructions").getAsString().equals(editedBody);
                assert result(reader.call("create_skill", args)).has("error");
                assert result(reader.call("update_skill", updateArgs)).has("error");
                assert result(reader.call("delete_skill", "{\"name\":\"hopper_stock\"}")).has("error");
            }
            assert result(tools.call("delete_skill", "{\"name\":\"hopper_stock\"}")).get("deleted").getAsString().equals("hopper_stock");
            assert !Files.exists(folder);
            assert result(tools.call("load_skill", "{\"name\":\"hopper_stock\"}")).has("error");
            Files.delete(root);
        }
    }

    private static void checkExternalBridge(Path memory) throws Exception {
        // 1. 跨平台来源与触发词过滤
        assert KikoExternalBridge.shouldIntercept("qq", "/kiko warehouse", "/kiko warehouse");
        for(var platform : List.of("qq","discord")) {
            assert KikoExternalBridge.shouldIntercept(platform, "Kiko answer 12 2 补充一条", "");
            assert KikoExternalBridge.shouldIntercept(platform, "", "kiko questions");
            assert !KikoExternalBridge.shouldIntercept(platform, "2", "");
        }
        assert "answer 12 2".equals(KikoExternalBridge.commandBody("/kiko answer 12 2"));
        assert "answer #12 1,3".equals(KikoExternalBridge.commandBody("KiKo answer #12 1,3"));
        assert "answer 12 送去东站\n请放门口".equals(KikoExternalBridge.commandBody("麦泽，answer 12 送去东站\n请放门口"));
        assert "questions 12".equals(KikoExternalBridge.commandBody("Kiko questions 12"));
        assert "task plan 7 a 备料 | b<a 送货".equals(KikoExternalBridge.commandBody("Kiko task plan 7 a 备料 | b<a 送货"));
        assert "until online Steve || weather rain | 查库存".equals(KikoExternalBridge.commandBody("麦泽，until online Steve || weather rain | 查库存"));
        assert "timers".equals(KikoExternalBridge.commandBody("Kiko timers"));
        assert KikoExternalBridge.commandBody("请解释 Kiko task cancel 42")==null;
        assert KikoExternalBridge.commandBody("Kiko tasks are fun")==null;
        assert KikoExternalBridge.commandBody("请解释 Kiko answer 12 1")==null;
        assert KikoExternalBridge.commandBody("Kiko answers 12")==null;
        assert KikoExternalBridge.commandBody("Kiko cancel")==null;
        assert KikoExternalBridge.commandBody("2")==null;
        assert KikoExternalBridge.shouldIntercept("qq", "  /KIKO  ", "");
        assert KikoExternalBridge.shouldIntercept("discord", "麦泽 帮我查一下东仓铁锭", "");
        assert KikoExternalBridge.shouldIntercept("DISCORD", "請問 kiko 紅石比較器怎麼做", "");
        assert !KikoExternalBridge.shouldIntercept("minecraft", "麦泽 你好", "");
        assert !KikoExternalBridge.shouldIntercept("", "/kiko warehouse", "/kiko warehouse");
        assert !KikoExternalBridge.shouldIntercept("qq", "普通群聊消息", "");
        assert !KikoExternalBridge.shouldIntercept("qq", "/list", "/list");
        assert !KikoExternalBridge.shouldIntercept("discord", "/ping", "/ping");
        assert !KikoExternalBridge.shouldIntercept("qq", "!!qb make", "");
        assert !KikoExternalBridge.shouldIntercept("qq", "", "");
        assert !KikoExternalBridge.isSilentWorkerEntity(null);
        assert !KikoExternalBridge.isSilentWorkerEntity("not-a-worker");

        // 2. 消息组件清洗：剥离仅限游戏内的命令按钮，保留超链接与正文排版
        var taskMsg = KikoMessages.taskQueued(2, "搬运红石");
        assert taskMsg.getString().contains("[查看待办]") && taskMsg.getString().contains("[取消全部]");
        var cleanedTaskMsg = KikoExternalBridge.sanitizeComponent(taskMsg);
        assert cleanedTaskMsg.getString().contains("已排入个人待办第 2 位")
            && !cleanedTaskMsg.getString().contains("[查看待办]")
            && !cleanedTaskMsg.getString().contains("[取消全部]");

        var extReply = KikoMessages.externalReply("**红石比较器**可用于比较容器信号〔1〕，详见[官网](https://minecraft.net)。");
        var cleanedReply = KikoExternalBridge.sanitizeComponent(extReply);
        String replyPlain = cleanedReply.getString();
        assert replyPlain.contains("红石比较器可用于比较容器信号，详见官网。")
            && !replyPlain.contains("〔1〕")
            && !replyPlain.contains("✦ 麦泽");
        var foundUrls = new ArrayList<String>();
        cleanedReply.visit((style, text) -> {
            if (style.getClickEvent() instanceof ClickEvent.OpenUrl open) {
                foundUrls.add(open.uri().toString());
            }
            return Optional.empty();
        }, Style.EMPTY);
        assert foundUrls.equals(List.of("https://minecraft.net"));

        // 3. 外部调用方（QQ/Discord）工具沙盒权限边界
        try (var extTools = KikoTools.forExternalCaller(memory, AI, (name, args) -> Map.of("ok", name), null)) {
            extTools.enableResearch((ignored, args) -> Map.of());
            extTools.enableWorkers(4, (ignored, args) -> Map.of());
            var unlocked = result(extTools.call("enable_toolset",
                "{\"toolsets\":[\"logistics_action\",\"world_scan\",\"assistant_ext\",\"warehouse_admin\"]}"));
            assert !unlocked.has("error") && unlocked.getAsJsonArray("enabled_toolsets").size() == 4;
            assert result(extTools.call("enable_toolset", "{\"toolsets\":[\"carpet_bot\"]}")).has("error");

            Set<String> names = extTools.definitions(null).stream()
                .map(d -> d.get("name").getAsString())
                .collect(Collectors.toSet());
            for (String allowed : List.of(
                "read_warehouse", "find_warehouses", "take_from_container", "batch_take_from_container",
                "put_into_container", "shulker_box_transfer", "container_shulker_transfer",
                "kiko_walk_to", "find_crafting_tables", "find_stonecutters", "craft_items",
                "lookup_recipes", "calculate_crafting_materials", "get_missing_materials",
                "parallel_research", "dispatch_workers")) {
                assert names.contains(allowed) : "Missing allowed external tool: " + allowed;
            }
            for (String forbidden : List.of(
                "execute_command", "drop_items", "interact_blocks", "manage_special_slot", "consume_item", "fake_player_spawn", "fake_player_action",
                "warehouse_create", "warehouse_update_meta", "warehouse_edit_regions",
                "warehouse_set_crafting_tables", "warehouse_set_stonecutters",
                "remember_location", "forget_location",
                "create_skill", "update_skill", "delete_skill", "inspect_skill", "set_skill_scope", "read_api_usage")) {
                assert !names.contains(forbidden) : "Forbidden tool exposed to external caller: " + forbidden;
                assert result(extTools.call(forbidden, "{}")).get("error").getAsString().contains("未注册");
            }
        }

        // 4. 外部平台控制动作门禁与系统提示词平台上下文注入
        var qq = new KikoExternalBridge.ExternalCaller("qq:123", "QQ:群友", "QQ", "群友", message -> {});
        var discord = new KikoExternalBridge.ExternalCaller("discord:123", "Discord:QQ", "Discord", "QQ", message -> {});
        assert qq.canManageSkills() && !discord.canManageSkills();
        for (var command : Map.of("reload", KikoIntent.Action.SKILL_RELOAD, "enable demo", KikoIntent.Action.SKILL_ENABLE,
                "disable demo", KikoIntent.Action.SKILL_DISABLE, "delete demo", KikoIntent.Action.SKILL_DELETE,
                "remove demo", KikoIntent.Action.SKILL_DELETE, "scope demo @s", KikoIntent.Action.SKILL_SCOPE).entrySet()) {
            var intent = KikoExternalBridge.parseSkillCommand(command.getKey());
            assert intent.action() == command.getValue();
            assert KikoIntent.isAllowedForExternal(intent.action(), qq.canManageSkills());
            assert !KikoIntent.isAllowedForExternal(intent.action(), discord.canManageSkills());
        }
        assert KikoExternalBridge.parseSkillCommand("scope demo @s").argument().equals("demo @s");
        assert KikoExternalBridge.parseSkillCommand("").action() == KikoIntent.Action.SKILL_LIST;
        for (String invalid : List.of("delete", "reload demo", "delete demo extra", "unknown")) {
            assert KikoExternalBridge.parseSkillCommand(invalid) == null;
        }
        for (var blocked : List.of(KikoIntent.Action.START, KikoIntent.Action.STOP, KikoIntent.Action.SPAWNPOINT,
                KikoIntent.Action.SCOREBOARD)) {
            assert !KikoIntent.isAllowedForExternal(blocked, qq.canManageSkills());
            assert !KikoIntent.isAllowedForExternal(blocked, discord.canManageSkills());
        }
        for (var allowed : List.of(
            KikoIntent.Action.ASK, KikoIntent.Action.CANCEL, KikoIntent.Action.STEER,
            KikoIntent.Action.PROGRESS, KikoIntent.Action.QUEUE, KikoIntent.Action.NEW,
            KikoIntent.Action.RESUME, KikoIntent.Action.HISTORY, KikoIntent.Action.TRANSCRIPT,
            KikoIntent.Action.DELETE, KikoIntent.Action.COMPACT, KikoIntent.Action.CONTEXT,
            KikoIntent.Action.MODEL, KikoIntent.Action.SKILL_LIST, KikoIntent.Action.OFF_TOPIC)) {
            assert KikoIntent.isAllowedForExternal(allowed, qq.canManageSkills());
            assert KikoIntent.isAllowedForExternal(allowed, discord.canManageSkills());
        }

        var extJob = new KikoJob<>("qq:123456", "帮我准备一组活塞", null, KikoJob.Kind.QUESTION);
        extJob.externalPlatform = "QQ";
        extJob.externalUserName = "测试群友";
        String sysPrompt = KikoAgent.instructions("test", AI, extJob);
        assert sysPrompt.contains("QQ") && sysPrompt.contains("测试群友") && sysPrompt.contains("不要丢在地面");

        // 5. LuckPerms 分身权限组增量同步幂等性与事件过滤（防止看门狗死循环）
        assert KikoService.shouldRefreshForUserRecalculate(KikoPlayer.ID);
        assert !KikoService.shouldRefreshForUserRecalculate(null);
        assert !KikoService.shouldRefreshForUserRecalculate(UUID.randomUUID());

        var emptyMainPlan = KikoWorkers.computeGroupSyncPlan(
            List.<String>of(), List.of("group.default"),
            List.<String>of(), List.<String>of(),
            "default", "default");
        assert !emptyMainPlan.hasChanges();

        var alreadySyncedPlan = KikoWorkers.computeGroupSyncPlan(
            List.of("group.default", "group.bot"), List.of("group.bot", "group.default"),
            List.of("group.temp"), List.of("group.temp"),
            "bot", "BOT");
        assert !alreadySyncedPlan.hasChanges();

        var deltaPlan = KikoWorkers.computeGroupSyncPlan(
            List.of("group.default", "group.bot"), List.of("group.default", "group.old"),
            List.of("group.temp_new"), List.of("group.temp_old"),
            "bot", "default");
        assert deltaPlan.hasChanges();
        assert deltaPlan.dataToAdd().equals(List.of("group.bot"));
        assert deltaPlan.dataToRemove().equals(List.of("group.old"));
        assert deltaPlan.transientToAdd().equals(List.of("group.temp_new"));
        assert deltaPlan.transientToRemove().equals(List.of("group.temp_old"));
        assert "bot".equals(deltaPlan.newPrimaryGroup());

        var afterSyncData = new LinkedHashSet<>(List.of("group.default", "group.old"));
        afterSyncData.addAll(deltaPlan.dataToAdd());
        afterSyncData.removeAll(deltaPlan.dataToRemove());
        var afterSyncTransient = new LinkedHashSet<>(List.of("group.temp_old"));
        afterSyncTransient.addAll(deltaPlan.transientToAdd());
        afterSyncTransient.removeAll(deltaPlan.transientToRemove());
        var secondPassPlan = KikoWorkers.computeGroupSyncPlan(
            List.of("group.default", "group.bot"), afterSyncData,
            List.of("group.temp_new"), afterSyncTransient,
            "bot", deltaPlan.newPrimaryGroup());
        assert !secondPassPlan.hasChanges();

        // 6. 跨模块安全边界回归校验：外部发起的分身回收丢物与方块交互权限
        try (var normalWorkerTools = KikoTools.forWorker(memory, AI, (name, args) -> Map.of("ok", name), null, "Kiko_norm", false);
             var extWorkerTools = KikoTools.forWorker(memory, AI, (name, args) -> Map.of("ok", name), null, "Kiko_ext", true)) {
            Set<String> normalNames = normalWorkerTools.definitions(null).stream()
                .map(d -> d.get("name").getAsString()).collect(Collectors.toSet());
            Set<String> extWorkerNames = extWorkerTools.definitions(null).stream()
                .map(d -> d.get("name").getAsString()).collect(Collectors.toSet());
            assert normalNames.contains("interact_blocks") && normalNames.contains("drop_items") && normalNames.contains("handover_to_kiko");
            assert !extWorkerNames.contains("interact_blocks") && !extWorkerNames.contains("drop_items") && extWorkerNames.contains("handover_to_kiko");
            assert !extWorkerNames.contains("manage_special_slot") && !extWorkerNames.contains("consume_item");
            assert result(extWorkerTools.call("interact_blocks", "{}")).get("error").getAsString().contains("未注册");
            assert result(extWorkerTools.call("drop_items", "{}")).get("error").getAsString().contains("未注册");
        }

        // 多模式种子检索工具在严格 Schema 下允许对未启用模式的字段传入占位值 0
        try (var fullTools = new KikoTools(memory, AI, (name, args) -> Map.of("called", name), true, null)) {
            assert !result(fullTools.call("enable_toolset", "{\"toolsets\":[\"seed_search\"]}")).has("error");
            assert "locate_structures".equals(result(fullTools.call("locate_structures",
                "{\"mode\":\"list_types\",\"dimension\":\"\",\"structure\":\"\",\"use_custom_center\":false,\"center_x\":0,\"center_y\":0,\"center_z\":0,\"radius\":0,\"limit\":0,\"require_end_ship\":false,\"require_igloo_basement\":false,\"min_fortress_crossings\":0,\"min_cluster_size\":0,\"cluster_radius\":0}"))
                .get("called").getAsString());
            assert "find_slime_chunks".equals(result(fullTools.call("find_slime_chunks",
                "{\"mode\":\"check\",\"dimension\":\"\",\"use_custom_center\":false,\"center_x\":0,\"center_y\":0,\"center_z\":0,\"radius\":0,\"limit\":0,\"grid_radius\":4,\"cluster_type\":\"contiguous_box\",\"box_size\":0,\"min_slime_chunks\":0}"))
                .get("called").getAsString());
        }

        // 租约交接瞬间前序等待线程被中断时，后续排队的管理员 goto 回调依然正常触发
        {
            var lease = new KikoEntityLease();
            Object holderA = new Object();
            Object holderB = new Object();
            lease.acquire(holderA, 1000L, null);
            var bEntered = new CountDownLatch(1);
            var bThread = new Thread(() -> {
                try {
                    lease.acquire(holderB, 5000L, pos -> bEntered.countDown());
                } catch (Exception ignored) {
                }
            });
            bThread.start();
            assert bEntered.await(2, TimeUnit.SECONDS);
            var adminToken = new KikoEntityLease.AdminGotoToken();
            var adminGranted = new AtomicBoolean(false);
            assert lease.acquireOrEnqueueAdmin(adminToken, () -> adminGranted.set(true)) == 2;
            synchronized (lease) {
                bThread.interrupt();
                lease.release(holderA);
            }
            bThread.join(2000L);
            assert adminGranted.get() : "AdminGotoToken callback must fire even if preceding waiter was interrupted during handoff";
            assert lease.releaseActiveAdminGoto();
            assert !lease.isHolding(adminToken);
        }

        // 剥离 OpenAI rs_ 加密推理块时同步擦除配对的 fc_ ID，避免跨模型报孤立引用错误
        {
            var win = new TaskPreservingMessageWindow(new JsonArray());
            win.addUserMessage("hi");
            var ex = new JsonArray();
            ex.add(json("{\"id\":\"rs_123\",\"type\":\"reasoning\",\"encrypted_content\":\"enc\"}"));
            ex.add(json("{\"id\":\"fc_456\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"read_chest\",\"arguments\":\"{}\"}"));
            ex.add(json("{\"type\":\"function_call_output\",\"call_id\":\"call_1\",\"output\":\"{}\"}"));
            win.addExchange(ex, true, true);
            win.stripModelSpecificReasoning();
            var built = win.messages();
            boolean sawFcWithoutId = false;
            for (var el : built) {
                if (el.isJsonObject() && "function_call".equals(el.getAsJsonObject().get("type") != null ? el.getAsJsonObject().get("type").getAsString() : "")) {
                    assert !el.getAsJsonObject().has("id") : "Paired fc_ id must be stripped when rs_ reasoning is stripped";
                    assert "call_1".equals(el.getAsJsonObject().get("call_id").getAsString());
                    sawFcWithoutId = true;
                }
            }
            assert sawFcWithoutId;
        }

        // coveredChunks 自动剔除已被完全 subtract 挖空的区块
        {
            var regions = List.of(
                new KikoWarehouses.RegionBox("add", 0, 64, 0, 31, 70, 15),
                new KikoWarehouses.RegionBox("subtract", 16, 60, 0, 31, 80, 15)
            );
            var chunks = KikoWarehouses.coveredChunks(regions);
            assert chunks.contains(KikoWarehouses.packChunk(0, 0));
            assert !chunks.contains(KikoWarehouses.packChunk(1, 0));
        }

        // 多色块与混合单色+渐变头衔模板解析
        {
            var multiColor = KikoNameStyle.parseSimpleDisplayTemplate(
                "<#ffaa00>[AI]</#ffaa00> <#55ffff>${name}</#55ffff>", "Kiko", Style.EMPTY);
            assert multiColor != null && "[AI] Kiko".equals(multiColor.getString());
            var mixedGrad = KikoNameStyle.parseSimpleDisplayTemplate(
                "<#888888>[AI]</#888888> <gr:#55ffff:#00aaaa>${name}</gr>", "Kiko", Style.EMPTY);
            assert mixedGrad != null && "[AI] Kiko".equals(mixedGrad.getString());
        }

        // 共享反代 IP 触发暴力破解限流时仍放行有效的控制台一次性登录码，且轮换密钥后立即失效旧会话
        {
            var auth = new KikoWebAuth();
            long now = 1_000_000L;
            String otc = auth.issueOneTimeCode(now);
            for (int i = 0; i < KikoWebAuth.MAX_FAILED_ATTEMPTS; i++) {
                assert !auth.login("127.0.0.1", "wrong-pass", "0123456789abcdef", now).ok();
            }
            assert auth.login("127.0.0.1", "0123456789abcdef", "0123456789abcdef", now).status() == 429;
            var consoleLogin = auth.login("127.0.0.1", otc, "0123456789abcdef", now);
            assert consoleLogin.ok() && auth.validSession(consoleLogin.sessionId(), now + 1000L);
            auth.clearSessionsOnly();
            assert !auth.validSession(consoleLogin.sessionId(), now + 2000L);
        }
    }
}
