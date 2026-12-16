/* 麦泽 Kiko 管理后台工具标签目录、调用参数摘要、按需 IO 加载与工具排行视图 */
(() => {
  "use strict";

  const KikoAdmin = window.KikoAdmin;
  const {
    IO_PREVIEW_LIMIT, state, loadingPanels, $, esc, fmtInt, fmtUsd, fmtBytes,
    fmtTime, fmtStepTime, safeParseJson, putBoundedMap, setHtmlPreservingDetails,
    renderSourceBadge, filterQuery, api
  } = KikoAdmin;

  const TOOL_LABELS = {
    enable_toolset: "按需解锁工具分组",
    load_skill: "读取技能说明",
    inspect_skill: "查看或列出技能详情",
    read_chat: "读取玩家会话",
    create_skill: "创建自定义技能",
    update_skill: "修改现有技能",
    set_skill_scope: "设置技能作用用户范围",
    delete_skill: "删除自定义技能",
    find_schematics: "查找 Syncmatica 投影",
    get_schematic_info: "读取投影详情",
    read_schematic_blocks: "读取投影方块布局",
    read_schematic_block_data: "读取投影方块状态与方块实体",
    read_schematic_entities: "读取投影实体",
    compare_schematic: "比对投影与现场",
    get_missing_materials: "统计投影缺料",
    get_player_info: "查询玩家状态与位置",
    get_player_inventory: "读取玩家背包",
    get_kiko_inventory: "读取麦泽自身背包",
    get_kiko_status: "查看麦泽状态",
    send_public_chat: "在公屏发言",
    manage_event_subscriptions: "管理麦泽事件订阅",
    get_aura_status: "查看杀戮光环",
    list_tasks: "查找长期任务", get_task: "查看任务单", create_task: "建立长期任务",
    edit_task: "调整任务目标", manage_task: "管理长期任务", task_checkpoint: "提交任务进度",
    ask_user: "主动提问", wait_for: "等待后继续", wait_until: "等待现场条件",
    plan_task: "拆分或重排子任务", bind_task_checks: "补充验收条件", report_task_failure: "报告任务受阻",
    set_task_plan: "调整子任务计划", set_task_criteria: "设置验收与重试", set_task_condition: "设置任务等待条件",
    reserve_material: "预留物资", search_memories: "检索长期记忆", read_memory: "查看记忆来源",
    save_memory: "维护长期记忆", forget_memory: "遗忘记忆",
    set_aura_preset: "选择杀戮光环预设",
    set_aura: "开启或调整杀戮光环",
    stop_aura: "关闭杀戮光环",
    manage_special_slot: "管理装备栏与副手",
    consume_item: "进食或饮用",
    kiko_fly_to: "鞘翅飞行",
    get_world_info: "查询世界时间与天气",
    read_blocks: "扫描世界方块区域",
    read_block_data: "批量读取方块状态与数据",
    read_container: "按坐标读取容器库存",
    read_containers: "批量读取区域容器库存",
    read_warehouse: "拉取仓库物品",
    find_warehouses: "搜索已登记仓库",
    find_crafting_tables: "查询可用工作台",
    check_warehouse_duplicates: "检查仓库重名与区域重叠",
    warehouse_create: "创建仓库",
    warehouse_update_meta: "管理仓库名称与别名",
    warehouse_edit_regions: "修改仓库区域",
    warehouse_set_crafting_tables: "设置仓库可用工作台",
    warehouse_set_stonecutters: "设置仓库可用切石机",
    read_shulker_boxes: "读取潜影盒物品内容",
    lookup_recipes: "查询服务端配方",
    calculate_crafting_materials: "折算合成备料清单",
    read_chest: "按别名读取登记箱子",
    take_from_container: "从容器取出物品",
    batch_take_from_container: "批量从容器取出物品",
    put_into_container: "向容器放入物品",
    shulker_box_transfer: "存取潜影盒物品",
    container_shulker_transfer: "容器与潜影盒批量搬运",
    drop_items: "向地面丢出物品",
    craft_items: "合成或切石制作物品",
    find_stonecutters: "查询可用切石机",
    list_fake_players: "列出在线 Carpet 假人",
    list_nearby_entities: "扫描周围实体",
    get_entities_info: "批量查询实体详情",
    search_villagers: "区域搜索村民与交易项",
    trade_with_villager: "与村民或流浪商人交易",
    cycle_villager_trades: "透视刷新未交易村民交易",
    locate_structures: "种子定位世界结构",
    locate_biomes: "种子搜索生物群系",
    find_slime_chunks: "搜索史莱姆区块与多联点",
    locate_features: "种子定位紫水晶洞与装饰物",
    fake_player_spawn: "召唤 Carpet 假人",
    fake_player_despawn: "断开 Carpet 假人",
    fake_player_move: "控制假人方向移动",
    fake_player_walk_to: "假人寻路至坐标",
    fake_player_action: "控制假人持续动作",
    fake_player_transfer: "麦泽与假人物品交接",
    dispatch_workers: "派遣后台分身并行作业",
    handover_to_kiko: "分身与麦泽主控交接",
    kiko_walk_to: "麦泽自动寻路前往目标",
    interact_blocks: "与世界方块交互",
    execute_command: "执行服务端命令",
    remember_location: "保存地标或箱子别名",
    forget_location: "删除地标或箱子记录",
    list_locations: "列出已登记地点",
    get_location: "查询单个地点详情",
    get_model_pricing: "查询内置模型单价",
    read_api_usage: "查询官方 API 用量",
    mcw_wiki_search: "搜索 Minecraft Wiki",
    mcw_wiki_read: "阅读 Minecraft Wiki",
    parallel_research: "并行只读子代理调查",
    escalate_task: "模型主动升档交接",
    manage_kiko: "会话管理与忙时分流",
    web_search: "服务商托管联网搜索"
  };

  function formatToolPayload(raw) {
    if (raw === null || raw === undefined) return "";
    const trimmed = String(raw).trim();
    if (!trimmed) return "";
    const parsed = safeParseJson(trimmed);
    if (parsed === null) return trimmed;
    let formatted = JSON.stringify(parsed, null, 2);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      const multilineKey = ["instructions", "content", "extract", "text"].find(
        (k) => typeof parsed[k] === "string" && parsed[k].includes("\n")
      );
      if (multilineKey) {
        formatted += `\n\n--- ${multilineKey} 多行正文预览 ---\n${String(parsed[multilineKey]).trim()}`;
      }
    }
    return formatted;
  }

  /**
   * 提取工具请求参数的一行紧凑摘要，便于在折叠卡片标题栏快速审阅。
   */
  function summarizeToolArgs(tool, rawArgs) {
    const trimmed = String(rawArgs || "").trim();
    if (!trimmed) return "";
    const obj = safeParseJson(trimmed);
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
      return trimmed.length > 90 ? trimmed.slice(0, 90) + "…" : trimmed;
    }
    let summary = "";
    switch (tool) {
      case "enable_toolset":
        summary = Array.isArray(obj.toolsets) && obj.toolsets.length > 0
          ? `toolsets: [${obj.toolsets.join(", ")}]`
          : "";
        break;
      case "dispatch_workers": {
        const workers = Array.isArray(obj.workers) ? obj.workers : (Array.isArray(obj.tasks) ? obj.tasks : null);
        summary = workers
          ? `${workers.length} 个分身 (${workers.map((w) => w.tag || w.name || "?").join(", ")})`
          : "";
        break;
      }
      case "handover_to_kiko":
        summary = `${obj.action || ""}${Array.isArray(obj.items) && obj.items.length ? ` (${obj.items.length} 项)` : ""}`;
        break;
      case "load_skill":
      case "delete_skill":
        summary = obj.name ? `skill: ${obj.name}` : "";
        break;
      case "inspect_skill":
        summary = obj.name ? `skill: ${obj.name}` : "(全部技能列表)";
        break;
      case "create_skill":
      case "update_skill": {
        const scopeNote = Array.isArray(obj.scope_users) && obj.scope_users.length > 0
          ? ` [仅限: ${obj.scope_users.join(", ")}]`
          : "";
        summary = obj.name ? `name: ${obj.name}${scopeNote}${obj.description ? ` — ${obj.description}` : ""}` : "";
        break;
      }
      case "set_skill_scope":
        summary = obj.name
          ? `skill: ${obj.name} → ${Array.isArray(obj.scope_users) && obj.scope_users.length > 0 ? obj.scope_users.join(", ") : "全部用户"}`
          : "";
        break;
      case "mcw_wiki_search":
        summary = obj.query !== undefined
          ? `${obj.lang && obj.lang !== "zh" ? `[${obj.lang}] ` : ""}query: "${obj.query}"`
          : "";
        break;
      case "get_model_pricing":
      case "find_schematics":
        summary = obj.query !== undefined ? `query: "${obj.query}"` : "";
        break;
      case "get_schematic_info":
      case "get_missing_materials":
        summary = obj.placement_id ? `放置 UUID ${obj.placement_id}` : "";
        break;
      case "read_schematic_entities":
      case "compare_schematic":
        summary = `${String(obj.axis || "y").toUpperCase()} 轴 · ${Array.isArray(obj.layers) && obj.layers.length ? "层 " + obj.layers.join(", ") : "全部层"} · ${obj.placement_id || ""}`;
        break;
      case "mcw_wiki_read":
        summary = obj.title
          ? `${obj.lang && obj.lang !== "zh" ? `[${obj.lang}] ` : ""}title: "${obj.title}"`
          : "";
        break;
      case "read_chest":
      case "get_location":
      case "forget_location":
        summary = obj.name ? `name: "${obj.name}"` : "";
        break;
      case "remember_location":
        summary = `${obj.kind || ""} "${obj.name || ""}" (${obj.x}, ${obj.y}, ${obj.z})`;
        break;
      case "kiko_walk_to":
      case "fake_player_walk_to": {
        const prefix = tool === "fake_player_walk_to" && obj.name ? `${obj.name} → ` : "";
        if (Array.isArray(obj.waypoints) && obj.waypoints.length > 0) {
          const first = obj.waypoints[0];
          const last = obj.waypoints[obj.waypoints.length - 1];
          if (first && typeof first === "object" && last && typeof last === "object") {
            summary = obj.waypoints.length === 1
              ? `${prefix}(${first.x}, ${first.y}, ${first.z}) range=${first.range >= 0 ? first.range : (obj.range ?? 0)}`
              : `${prefix}${obj.waypoints.length} 节点: (${first.x},${first.y},${first.z}) → … → (${last.x},${last.y},${last.z})`;
          } else {
            summary = `${prefix}${obj.waypoints.length} 节点`;
          }
        } else {
          summary = `${prefix}(${obj.x}, ${obj.y}, ${obj.z}) range=${obj.range ?? 0}`;
        }
        break;
      }
      case "read_container":
        summary = `(${obj.x}, ${obj.y}, ${obj.z})`;
        break;
      case "take_from_container":
        summary = `${obj.item || ""} ×${obj.count ?? ""} @ (${obj.x}, ${obj.y}, ${obj.z})`;
        break;
      case "batch_take_from_container":
      case "put_into_container":
        summary = `${Array.isArray(obj.items) ? obj.items.length : 0} 项物品 @ (${obj.x}, ${obj.y}, ${obj.z})`;
        break;
      case "read_containers":
        summary = `(${obj.x1},${obj.y1},${obj.z1}) → (${obj.x2},${obj.y2},${obj.z2}) [${obj.mode || "summary"}]`;
        break;
      case "read_warehouse":
        summary = `"${obj.name || ""}"${obj.item ? ` filter=${obj.item}` : ""} [${obj.mode || "summary"}]`;
        break;
      case "find_warehouses":
        summary = `query: "${obj.query || ""}"`;
        break;
      case "find_crafting_tables":
      case "find_stonecutters":
        summary = `${obj.mode || "list"}${obj.warehouse ? ` · "${obj.warehouse}"` : ""} (center=${obj.center || "kiko"})`;
        break;
      case "warehouse_set_crafting_tables":
      case "warehouse_set_stonecutters":
        summary = `"${obj.name || ""}" [${obj.action || ""}]${Array.isArray(obj.positions) && obj.positions.length ? ` (${obj.positions.length} 处)` : ""}`;
        break;
      case "read_schematic_block_data":
      case "read_block_data":
        summary = obj.mode === "positions"
          ? `positions (${Array.isArray(obj.positions) ? obj.positions.length : 0} 处)`
          : `region (${obj.x1},${obj.y1},${obj.z1}) → (${obj.x2},${obj.y2},${obj.z2})`;
        if (obj.placement_id) summary = `${obj.placement_id} · ${summary}`;
        break;
      case "shulker_box_transfer":
        summary = `${obj.action || ""} ${obj.item || ""} ×${obj.count ?? ""} (slot ${obj.slot ?? ""})`;
        break;
      case "container_shulker_transfer":
        summary = `${obj.direction || ""} (${Array.isArray(obj.items) ? obj.items.length : 0} 项, slot ${obj.shulker_slot ?? ""})`;
        break;
      case "send_public_chat":
        summary = obj.message || "";
        break;
      case "manage_event_subscriptions":
        summary = {status: "查询订阅", attack_on: "开启被攻击通知", attack_off: "关闭被攻击通知",
          hunger_any: "每次饥饿度下降都通知", hunger_off: "关闭饥饿通知",
          hunger_below: `饥饿度降到 ${obj.threshold} 以下时通知`}[obj.action] || obj.action;
        break;
      case "set_aura_preset":
        summary = [({defense: "主动防御", retaliate: "主动反击"})[obj.preset] || obj.preset,
          obj.duration_seconds ? `限时 ${obj.duration_seconds} 游戏秒` : "持续开启"].join(" · ");
        break;
      case "set_aura":
        summary = [obj.duration_seconds ? `限时 ${obj.duration_seconds} 游戏秒` : "持续开启",
          ...(obj.categories || []), ...(obj.types || [])].join(" · ");
        break;
      case "kiko_fly_to":
        summary = `落点 (${obj.x}, ${obj.y}, ${obj.z}) · ${obj.max_rockets ? "最多 " + obj.max_rockets + " 次烟花助推" : "无动力滑翔"}`;
        break;
      case "consume_item":
        summary = `${obj.item || ""} ×1 · ${obj.slot === 40 ? "副手" : "背包格 " + obj.slot}`;
        break;
      case "manage_special_slot": {
        const slot = { head: "头部", chest: "胸部", legs: "腿部", feet: "脚部", offhand: "副手" }[obj.slot] || obj.slot;
        const bag = obj.inventory_slot === -1 ? "背包" : `背包格 ${obj.inventory_slot}`;
        summary = obj.action === "swap_hands" ? "交换主副手"
          : obj.action === "put" ? `${bag} → ${slot}` : `${slot} → ${bag}`;
        break;
      }
      case "drop_items":
        summary = `${Array.isArray(obj.items) ? obj.items.length : 0} 项物品 · aim=${obj.aim_mode || ""}`;
        break;
      case "craft_items":
        summary = `${obj.item || obj.recipe_id || ""} ×${obj.times ?? 1}`;
        break;
      case "lookup_recipes":
        summary = `${obj.mode || ""}: ${obj.item || ""} (${obj.recipe_type || "all"})`;
        break;
      case "calculate_crafting_materials":
        summary = `${Array.isArray(obj.targets) ? obj.targets.length : 0} 项目标 · depth=${obj.max_depth ?? ""}`;
        break;
      case "list_nearby_entities":
        summary = `center=${obj.center || ""} r=${obj.radius ?? ""}`;
        break;
      case "get_entities_info":
        summary = `${Array.isArray(obj.uuids) ? obj.uuids.length : 0} 个实体 UUID`;
        break;
      case "search_villagers":
        summary = `r=${obj.radius ?? ""}${obj.profession ? ` · ${obj.profession}` : ""}${obj.wanted_item ? ` · 求购:${obj.wanted_item}` : ""}`;
        break;
      case "trade_with_villager":
        summary = `${obj.villager_uuid || ""} · offer#${obj.offer_index ?? ""} ×${obj.times ?? 1}`;
        break;
      case "cycle_villager_trades":
        summary = `${obj.villager_uuid || ""} · max=${obj.max_attempts ?? ""}`;
        break;
      case "locate_structures":
        summary = obj.mode === "list_types"
          ? `list_types (${obj.dimension || "current"})`
          : `${obj.structure || ""} [${obj.mode || "nearest"}] r=${obj.radius ?? ""}`;
        break;
      case "locate_biomes":
        summary = obj.mode === "list_types"
          ? `list_types (${obj.dimension || "current"})`
          : `${obj.biome || ""} r=${obj.radius ?? ""}`;
        break;
      case "find_slime_chunks":
        summary = obj.mode === "cluster"
          ? `cluster (${obj.cluster_type || "contiguous_box"}) r=${obj.radius ?? ""}`
          : `${obj.mode || "nearest"} r=${obj.radius ?? ""}`;
        break;
      case "locate_features":
        summary = obj.mode === "list_types"
          ? `list_types (${obj.dimension || "current"})`
          : `${obj.feature || ""} [${obj.mode || "nearest"}] r=${obj.radius ?? ""}`;
        break;
      case "read_schematic_blocks":
      case "read_blocks":
        summary = `(${obj.x1},${obj.y1},${obj.z1}) → (${obj.x2},${obj.y2},${obj.z2})`;
        if (obj.placement_id) summary = `${obj.placement_id} · ${summary}`;
        break;
      case "execute_command":
        summary = obj.command ? String(obj.command) : "";
        break;
      case "get_player_info":
      case "get_player_inventory":
        summary = `player: "${obj.name || "@s"}"`;
        break;
      case "web_search":
        summary = obj.query ? `query: "${obj.query}"` : (obj.url ? `url: ${obj.url}` : "");
        break;
      case "parallel_research":
        summary = `1) ${obj.first || ""} | 2) ${obj.second || ""}`;
        break;
      case "escalate_task":
        summary = obj.difficulty ? `difficulty: ${obj.difficulty}` : "";
        break;
      case "manage_kiko":
        summary = `${obj.action || ""}${obj.argument ? ` (${obj.argument})` : ""}${obj.number ? ` #${obj.number}` : ""}`;
        break;
      default:
        summary = trimmed;
        break;
    }
    if (!summary) summary = trimmed;
    return summary.length > 96 ? summary.slice(0, 96) + "…" : summary;
  }

  function resolveToolCallData(tc) {
    if (!tc) return tc;
    if (tc.id > 0 && state.toolIoCache.has(tc.id)) {
      const cached = state.toolIoCache.get(tc.id);
      return Object.assign({}, tc, {
        arguments: cached.arguments,
        output: cached.output,
        ioDeferred: false
      });
    }
    return tc;
  }

  function renderTruncatablePre(text, keyPrefix, emptyPlaceholder) {
    if (!text) return `<pre class="tool-io-pre">${emptyPlaceholder}</pre>`;
    if (text.length <= IO_PREVIEW_LIMIT) {
      return `<pre class="tool-io-pre">${esc(text)}</pre>`;
    }
    putBoundedMap(state.longTexts, keyPrefix, text, 300);
    return `<pre class="tool-io-pre" id="pre-${esc(keyPrefix)}">${esc(text.slice(0, IO_PREVIEW_LIMIT))}…</pre>
      <div><button type="button" class="btn btn-ghost btn-xs msg-expand-btn" data-expand-pre="${esc(keyPrefix)}">显示完整内容（共 ${fmtInt(text.length)} 字符）</button></div>`;
  }

  function buildToolIoGridHtml(rawTc, cardKey) {
    const tc = resolveToolCallData(rawTc);
    if (tc.ioDeferred && tc.id > 0) {
      return `<div class="tool-io-loading muted-note">正在按需加载工具请求与返回数据…</div>`;
    }
    const reqText = formatToolPayload(tc.arguments);
    const resText = formatToolPayload(tc.output);
    return `
      <div class="tool-io-grid">
        <div class="tool-io-box">
          <div class="tool-io-label"><span>调用请求参数 (Request)</span></div>
          ${renderTruncatablePre(reqText, `${cardKey}-req`, "（旧版记录未保存调用参数）")}
        </div>
        <div class="tool-io-box">
          <div class="tool-io-label"><span>工具返回结果 (Response)</span></div>
          ${renderTruncatablePre(resText, `${cardKey}-res`, "（旧版记录未保存返回内容）")}
        </div>
      </div>
    `;
  }

  /**
   * 当管理员展开延迟加载的工具调用折叠卡时，按需请求 /api/tools/io 填充参数与返回结果。
   */
  async function populateToolCardIo(detailsEl) {
    if (!detailsEl || !detailsEl.open) return;
    const cardKey = detailsEl.dataset.cardKey;
    const slot = detailsEl.querySelector(":scope > .tool-io-slot");
    if (!slot || !cardKey) return;
    const rawTc = state.toolRecords.get(cardKey);
    if (!rawTc) return;
    const tc = resolveToolCallData(rawTc);
    if (!tc.ioDeferred || !(tc.id > 0)) {
      if (!slot.querySelector(".tool-io-grid")) {
        slot.innerHTML = buildToolIoGridHtml(tc, cardKey);
      }
      return;
    }
    slot.innerHTML = `<div class="tool-io-loading muted-note">正在加载工具请求与返回数据…</div>`;
    try {
      const io = await api(`/api/tools/io?id=${encodeURIComponent(tc.id)}`);
      putBoundedMap(state.toolIoCache, Number(tc.id), {
        arguments: io.arguments || "",
        output: io.output || ""
      }, 600);
      if (detailsEl.isConnected && detailsEl.open) {
        slot.innerHTML = buildToolIoGridHtml(rawTc, cardKey);
        const previewEl = detailsEl.querySelector(":scope > summary .tool-arg-preview");
        const updatedPreview = summarizeToolArgs(rawTc.tool, io.arguments || "");
        if (previewEl && updatedPreview) {
          previewEl.textContent = updatedPreview;
          previewEl.title = updatedPreview;
        }
      }
    } catch (err) {
      if (detailsEl.isConnected && detailsEl.open) {
        slot.innerHTML = `<div class="tool-io-loading alert-error" style="margin:8px 12px;">加载失败：${esc(err.message)}</div>`;
      }
    }
  }

  function renderToolCallCard(tc, opts = {}) {
    const isSkill = tc.tool === "load_skill" || tc.tool === "create_skill" || tc.tool === "set_skill_scope"
      || tc.tool === "inspect_skill" || tc.tool === "update_skill" || tc.tool === "delete_skill";
    const isWiki = typeof tc.tool === "string" && tc.tool.startsWith("mcw_wiki_");
    const isWeb = tc.tool === "web_search";
    const isWorker = typeof tc.source === "string" && tc.source.startsWith("worker:");
    const workerTag = isWorker ? tc.source.slice("worker:".length) : "";
    const badgeHtml = isSkill
      ? `<span class="badge badge-purple">技能</span>`
      : isWeb
      ? `<span class="badge badge-info">联网搜索</span>`
      : isWiki
      ? `<span class="badge badge-info">Wiki</span>`
      : isWorker
      ? `<span class="badge badge-purple">${esc(workerTag ? `分身:${workerTag}` : "分身工具")}</span>`
      : tc.source === "subagent"
      ? `<span class="badge badge-warn">子代理工具</span>`
      : `<span class="badge badge-info">工具</span>`;

    const statusCls = tc.status === "ok"
      ? "badge-ok"
      : tc.status === "error"
      ? "badge-err"
      : tc.status === "limit"
      ? "badge-purple"
      : "badge-warn";

    const resolvedTc = resolveToolCallData(tc);
    const preview = summarizeToolArgs(resolvedTc.tool, resolvedTc.arguments);

    const ctxPrefix = opts.showContext
      ? `<span class="muted-note">${esc(fmtTime(tc.createdAt))}</span>
         <span>${esc(tc.ownerName || tc.owner || "—")}${tc.chatId > 0 ? ` <button type="button" class="link-btn" data-open-chat="${tc.chatId}">#${tc.chatId}</button>` : ""}</span>`
      : "";

    const actionExtra = opts.skillAction
      ? `<span class="badge badge-neutral">${esc(opts.skillAction)}</span>`
      : "";

    const idxSuffix = opts.index !== undefined ? `-${opts.index}` : "";
    const cardKey = tc.id > 0
      ? `tc-${tc.id}`
      : `tc-live-${tc.chatId || 0}-${tc.turnId || 0}-${tc.createdAt || 0}-${tc.tool || ""}${idxSuffix}`;
    const existingTc = state.toolRecords.get(cardKey);
    if (!existingTc || existingTc.ioDeferred || !tc.ioDeferred) {
      putBoundedMap(state.toolRecords, cardKey, tc, 4000);
    }

    const isOpen = state.openToolKeys.has(cardKey);
    const outLen = Number(tc.outputLength ?? (tc.output ? String(tc.output).length : 0));
    const ioLabel = outLen > 1024 ? `请求/返回 (${fmtBytes(outLen)}) ▾` : "请求/返回 ▾";

    return `
      <details class="tool-call-card" data-card-key="${esc(cardKey)}" data-tool-id="${tc.id || 0}"${isOpen ? " open" : ""}>
        <summary class="tool-call-summary">
          <span class="tool-call-left">
            ${ctxPrefix}
            ${badgeHtml}
            ${actionExtra}
            <code>${esc(tc.tool)}</code>
            <span class="muted-note">${esc(TOOL_LABELS[tc.tool] || "")}</span>
            ${preview ? `<span class="tool-arg-preview" title="${esc(preview)}">${esc(preview)}</span>` : ""}
          </span>
          <span class="tool-call-right">
            <span class="muted-note" title="调用结束时间">${esc(fmtStepTime(tc.createdAt))}</span>
            <span>模型 <code>${esc(tc.model || "—")}</code></span>
            <span class="badge ${statusCls}">${esc(tc.status)}</span>
            <span>${fmtInt(tc.durationMs)}ms</span>
            <span>${ioLabel}</span>
          </span>
        </summary>
        <div class="tool-io-slot">${isOpen ? buildToolIoGridHtml(resolvedTc, cardKey) : ""}</div>
      </details>
    `;
  }

  function syncToolFilterSelect(tools) {
    const sel = $("filter-tool-name");
    if (!sel) return;
    const names = new Set(Object.keys(TOOL_LABELS));
    (tools || []).forEach((t) => { if (t.tool) names.add(t.tool); });
    if (state.toolFilter) names.add(state.toolFilter);
    const sorted = Array.from(names);
    sel.innerHTML = `<option value="">全部工具（最新 40 条）</option>` +
      sorted.map((name) => `<option value="${esc(name)}"${name === state.toolFilter ? " selected" : ""}>${esc(name)}${TOOL_LABELS[name] ? " — " + esc(TOOL_LABELS[name]) : ""}</option>`).join("");
    $("btn-reset-tool-filter").classList.toggle("hidden", !state.toolFilter);
  }

  async function loadFilteredToolCalls(isAuto = false) {
    if (isAuto && loadingPanels.has("tools")) return;
    const seq = ++state.reqSeq.tools;
    if (!state.toolFilter) {
      loadingPanels.delete("tools");
      state.filteredToolCalls = null;
      renderRecentToolCallsList((state.dashboard && state.dashboard.recentToolCalls) || [], isAuto);
      return;
    }
    loadingPanels.add("tools");
    try {
      const res = await api("/api/tools/calls" + filterQuery({ tool: state.toolFilter, limit: 60 }));
      if (seq !== state.reqSeq.tools) return;
      state.filteredToolCalls = res.calls || [];
      renderRecentToolCallsList(state.filteredToolCalls, isAuto);
    } catch (e) {
      if (e.message !== "unauthorized") console.error(e);
    } finally {
      if (seq === state.reqSeq.tools) loadingPanels.delete("tools");
    }
  }

  function renderRecentToolCallsList(calls, isAuto = false) {
    const box = $("recent-tool-calls-box");
    if (!box) return;
    if (!calls || calls.length === 0) {
      setHtmlPreservingDetails(box, `<div class="empty-state">当前筛选条件下暂无工具调用记录。</div>`, isAuto);
      return;
    }
    setHtmlPreservingDetails(box, `
      <div class="trace-toolbar" style="margin-bottom:10px;">
        <span class="muted-note">共展示最新 ${calls.length} 条工具调用${state.toolFilter ? `（已筛选: ${esc(state.toolFilter)}）` : ""}</span>
        <button type="button" class="btn btn-ghost btn-xs" data-toggle-all-cards="#recent-tool-calls-box">全部展开 / 收起请求与返回</button>
      </div>
      <div class="trace-list">
        ${calls.map((tc) => renderToolCallCard(tc, { showContext: true })).join("")}
      </div>
    `, isAuto);
  }

  function renderToolsTab(data, isAuto = false) {
    const tools = data.tools || [];
    const totalCalls = tools.reduce((a, t) => a + Number(t.calls || 0), 0);
    const okCalls = tools.reduce((a, t) => a + Number(t.okCalls || 0), 0);
    const errCalls = tools.reduce((a, t) => a + Number(t.errorCalls || 0), 0);
    const skippedCalls = tools.reduce((a, t) => a + Number(t.skippedCalls || 0), 0);
    const limitCalls = tools.reduce((a, t) => a + Number(t.limitCalls || 0), 0);
    const okPct = totalCalls > 0 ? ((okCalls * 100) / totalCalls).toFixed(1) : "100.0";

    $("tools-kpis").innerHTML = `
      <div class="kpi-card">
        <div class="kpi-label">工具总调用次数</div>
        <div class="kpi-value">${fmtInt(totalCalls)}</div>
        <div class="kpi-sub">涉及 ${tools.length} 种工具</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">执行成功率</div>
        <div class="kpi-value">${okPct}%</div>
        <div class="kpi-sub">成功 ${fmtInt(okCalls)} 次 · 返回错误 ${fmtInt(errCalls)} 次</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">引导跳过 / 触达上限</div>
        <div class="kpi-value">${fmtInt(skippedCalls)} / ${fmtInt(limitCalls)}</div>
        <div class="kpi-sub">玩家补充要求跳过 vs 工具调用上限截断</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">托管联网搜索请求</div>
        <div class="kpi-value">${fmtInt((data.usage || {}).webSearches)}</div>
        <div class="kpi-sub">服务商侧 web_search 计次</div>
      </div>
    `;

    if (tools.length === 0) {
      $("tools-ranking-table").innerHTML = `<div class="empty-state">所选时间与模型条件下暂无工具调用记录。</div>`;
    } else {
      const maxCalls = Math.max(...tools.map((t) => Number(t.calls || 0)), 1);
      $("tools-ranking-table").innerHTML = `<table>
        <thead>
          <tr>
            <th>工具标识与用途</th>
            <th style="min-width:160px;">状态比例</th>
            <th class="num">总次数</th>
            <th class="num">成功</th>
            <th class="num">报错</th>
            <th class="num">跳过 / 触顶</th>
            <th class="num">平均耗时</th>
          </tr>
        </thead>
        <tbody>${tools.map((t) => {
          const widthPct = Math.max(4, Math.round((t.calls * 100) / maxCalls));
          const okW = t.calls > 0 ? (t.okCalls * 100) / t.calls : 0;
          const errW = t.calls > 0 ? (t.errorCalls * 100) / t.calls : 0;
          const skipW = t.calls > 0 ? (t.skippedCalls * 100) / t.calls : 0;
          const limW = t.calls > 0 ? (t.limitCalls * 100) / t.calls : 0;
          return `<tr>
            <td>
              <button type="button" class="link-btn" data-pick-tool="${esc(t.tool)}" title="点击过滤该工具的请求与返回明细">${esc(t.tool)}</button>
              <div class="muted-note">${esc(TOOL_LABELS[t.tool] || "自定义或扩展工具")}</div>
            </td>
            <td>
              <div class="progress-track" style="width:${widthPct}%">
                <div class="progress-seg" style="width:${okW}%;background:var(--green)"></div>
                <div class="progress-seg" style="width:${errW}%;background:var(--red)"></div>
                <div class="progress-seg" style="width:${skipW}%;background:var(--accent)"></div>
                <div class="progress-seg" style="width:${limW}%;background:var(--purple)"></div>
              </div>
            </td>
            <td class="num"><strong>${fmtInt(t.calls)}</strong></td>
            <td class="num">${fmtInt(t.okCalls)}</td>
            <td class="num">${t.errorCalls > 0 ? `<span class="badge badge-err">${fmtInt(t.errorCalls)}</span>` : "0"}</td>
            <td class="num">${fmtInt(t.skippedCalls)} / ${t.limitCalls > 0 ? `<span class="badge badge-purple">${fmtInt(t.limitCalls)}</span>` : "0"}</td>
            <td class="num">${fmtInt(t.avgDurationMs)} ms</td>
          </tr>`;
        }).join("")}</tbody>
      </table>`;
    }

    syncToolFilterSelect(tools);
    if (!state.toolFilter) {
      renderRecentToolCallsList(data.recentToolCalls || [], isAuto);
    } else if (state.filteredToolCalls === null) {
      loadFilteredToolCalls(isAuto);
    }

    const recent = data.recentCalls || [];
    if (recent.length === 0) {
      $("recent-calls-table").innerHTML = `<div class="empty-state">暂无近期 API 调用记录。</div>`;
    } else {
      $("recent-calls-table").innerHTML = `<table>
        <thead>
          <tr>
            <th>时间</th>
            <th>玩家 / 会话</th>
            <th>来源</th>
            <th>模型</th>
            <th class="num">输入 / 缓存</th>
            <th class="num">输出 / 推理</th>
            <th class="num">耗时</th>
            <th class="num">费用</th>
            <th>状态</th>
          </tr>
        </thead>
        <tbody>${recent.map((c) => `<tr>
          <td class="muted-note">${esc(fmtTime(c.createdAt))}</td>
          <td>
            ${esc(c.ownerName || c.owner || "—")}
            ${c.chatId > 0 ? `<button type="button" class="link-btn" data-open-chat="${c.chatId}">#${c.chatId}</button>` : ""}
          </td>
          <td>${renderSourceBadge(c.source)}</td>
          <td><code>${esc(c.model)}</code></td>
          <td class="num">${fmtInt(c.inputTokens)} <span class="muted-note">(${fmtInt(c.cachedInputTokens)})</span></td>
          <td class="num">${fmtInt(c.outputTokens)} <span class="muted-note">(${fmtInt(c.reasoningTokens)})</span></td>
          <td class="num">${fmtInt(c.durationMs)} ms</td>
          <td class="num">${c.priced ? fmtUsd(c.costUsd) : `<span class="muted-note">未收录</span>`}</td>
          <td><span class="badge ${c.status === "completed" ? "badge-ok" : "badge-err"}">${c.status === "completed" ? "完成" : esc(c.status)}</span></td>
        </tr>`).join("")}</tbody>
      </table>`;
    }
  }

  Object.assign(KikoAdmin, {
    TOOL_LABELS,
    formatToolPayload,
    summarizeToolArgs,
    resolveToolCallData,
    renderTruncatablePre,
    buildToolIoGridHtml,
    populateToolCardIo,
    renderToolCallCard,
    syncToolFilterSelect,
    loadFilteredToolCalls,
    renderRecentToolCallsList,
    renderToolsTab
  });
})();
