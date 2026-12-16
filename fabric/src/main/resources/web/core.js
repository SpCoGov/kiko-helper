/* 麦泽 Kiko 管理后台核心状态、DOM 工具、格式化函数与 API 客户端 */
(() => {
  "use strict";

  const KikoAdmin = (window.KikoAdmin = window.KikoAdmin || {});

  const SOURCE_LABELS = {
    main: "主对话与选模 (main)",
    subagent: "并行子代理 (subagent)",
    compact: "上下文摘要压缩 (compact)",
    intent: "忙时消息分流 (intent)"
  };

  const CHAT_TURNS_PAGE_SIZE = 30;
  const MSG_PREVIEW_LIMIT = 8000;
  const IO_PREVIEW_LIMIT = 24000;

  const state = {
    authenticated: false,
    activeTab: "overview",
    timeRange: "7d",
    customFrom: 0,
    customTo: 0,
    model: "",
    chartMetric: "tokens",
    dashboard: null,
    chatsPage: { offset: 0, limit: 25, total: 0, items: [] },
    lastChatsListHtml: "",
    selectedChatId: 0,
    selectedChatDetail: null,
    renderedChatId: 0,
    chatDetailRev: "",
    loadedTurns: [],
    firstTurnIndex: 0,
    olderTurnsCount: 0,
    oldestTurnId: 0,
    loadingOlderTurns: false,
    sysPromptOpen: false,
    openTraceKeys: new Set(),
    closedTraceKeys: new Set(),
    openToolKeys: new Set(),
    toolIoCache: new Map(),
    toolRecords: new Map(),
    turnTraces: new Map(),
    longTexts: new Map(),
    toolFilter: "",
    filteredToolCalls: null,
    skillsData: null,
    skillSearch: "",
    skillStatusFilter: "all",
    creatingSkill: false,
    editingSkillName: "",
    editingSkillDraft: null,
    scopingSkillName: "",
    scopingSkillDraft: null,
    quota: null,
    storage: null,
    refreshTimer: null,
    toastTimer: null,
    reqSeq: { dashboard: 0, chats: 0, detail: 0, older: 0, tools: 0, skills: 0, quota: 0, storage: 0 }
  };

  const loadingPanels = new Set();
  const $ = (id) => document.getElementById(id);

  /**
   * 将调用来源标识转换为可读中文标签，支持动态后台分身 worker:<tag>。
   */
  function formatSourceLabel(source) {
    const s = String(source || "");
    if (SOURCE_LABELS[s]) return SOURCE_LABELS[s];
    if (s.startsWith("worker:")) {
      const tag = s.slice("worker:".length);
      return tag ? `后台分身 ${tag} (${s})` : `后台分身 (${s})`;
    }
    return s || "—";
  }

  /**
   * 渲染调用来源徽章，对 worker:<tag>、subagent、compact 等区分配色。
   */
  function renderSourceBadge(source) {
    const s = String(source || "");
    if (s.startsWith("worker:")) {
      const tag = s.slice("worker:".length);
      return `<span class="badge badge-purple" title="${esc(formatSourceLabel(s))}">${esc(tag ? `分身:${tag}` : "后台分身")}</span>`;
    }
    if (s === "subagent") return `<span class="badge badge-warn">子代理</span>`;
    if (s === "compact") return `<span class="badge badge-info">摘要压缩</span>`;
    if (s === "intent") return `<span class="badge badge-neutral">忙时分流</span>`;
    return `<span class="badge badge-neutral">${esc(s || "—")}</span>`;
  }

  function hasSelectionInside(el) {
    if (!el || !window.getSelection) return false;
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || !sel.toString().trim()) return false;
    return (sel.anchorNode && el.contains(sel.anchorNode))
      || (sel.focusNode && el.contains(sel.focusNode));
  }

  /**
   * 刷新容器 HTML，同时保留带有文本选区的区域及已展开/收起的 details 折叠状态。
   */
  function setHtmlPreservingDetails(el, html, isAuto = false) {
    if (!el) return false;
    if (isAuto && hasSelectionInside(el)) return false;
    const openKeys = new Set();
    const closedKeys = new Set();
    el.querySelectorAll("details[data-card-key]").forEach((d) => {
      const k = d.dataset.cardKey;
      if (!k) return;
      if (d.open) openKeys.add(k);
      else closedKeys.add(k);
    });
    el.innerHTML = html;
    if (openKeys.size > 0 || closedKeys.size > 0) {
      el.querySelectorAll("details[data-card-key]").forEach((d) => {
        const k = d.dataset.cardKey;
        if (openKeys.has(k)) d.open = true;
        else if (closedKeys.has(k)) d.open = false;
      });
    }
    return true;
  }

  function setBoxHtmlIfChanged(el, nextHtml, isAuto = false) {
    if (!el) return true;
    if (isAuto && hasSelectionInside(el)) {
      return el.dataset.renderedSig === nextHtml;
    }
    if (el.dataset.renderedSig === nextHtml) return true;
    el.innerHTML = nextHtml;
    el.dataset.renderedSig = nextHtml;
    return true;
  }

  function putBoundedMap(map, key, value, maxSize) {
    if (map.has(key)) map.delete(key);
    map.set(key, value);
    while (map.size > maxSize) {
      const oldest = map.keys().next().value;
      map.delete(oldest);
    }
  }

  function esc(val) {
    if (val === null || val === undefined) return "";
    return String(val)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function fmtInt(n) {
    return Number(n || 0).toLocaleString("zh-CN");
  }

  function fmtUsd(strOrNum) {
    const n = Number(strOrNum || 0);
    if (!Number.isFinite(n)) return "$0.000000";
    if (n >= 1) return "$" + n.toFixed(4);
    return "$" + n.toFixed(6);
  }

  function fmtBytes(bytes) {
    const b = Number(bytes || 0);
    if (b <= 0) return "0 B";
    const units = ["B", "KiB", "MiB", "GiB", "TiB"];
    let idx = 0;
    let v = b;
    while (v >= 1024 && idx < units.length - 1) {
      v /= 1024;
      idx++;
    }
    return (idx === 0 ? v.toString() : v.toFixed(idx >= 3 ? 2 : 1)) + " " + units[idx];
  }

  function fmtTime(ms) {
    if (!ms || ms <= 0) return "旧版记录 (无时间戳)";
    const d = new Date(ms);
    const pad = (x) => String(x).padStart(2, "0");
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  }

  function fmtShortTime(ms, bucketMs) {
    const d = new Date(ms);
    const pad = (x) => String(x).padStart(2, "0");
    if (bucketMs >= 86400000) return `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
    return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  function fmtStepTime(ms) {
    return ms > 0 ? `${fmtTime(ms)}.${String(new Date(ms).getMilliseconds()).padStart(3, "0")}` : "—";
  }

  function fmtDurationSec(sec) {
    const s = Math.max(0, Math.floor(Number(sec || 0)));
    if (s < 60) return `${s}s`;
    const m = Math.floor(s / 60);
    const r = s % 60;
    if (m < 60) return `${m}m ${r}s`;
    return `${Math.floor(m / 60)}h ${m % 60}m`;
  }

  function statusBadge(status) {
    switch (status) {
      case "completed": return `<span class="badge badge-ok">已完成</span>`;
      case "running": return `<span class="badge badge-warn">执行中</span>`;
      case "cancelled": return `<span class="badge badge-neutral">已取消</span>`;
      case "failed": return `<span class="badge badge-err">失败</span>`;
      case "skipped": return `<span class="badge badge-neutral">未发送</span>`;
      default: return `<span class="badge badge-neutral">${esc(status)}</span>`;
    }
  }

  function timingSummary(timings) {
    const running = timings.filter((s) => s.status === "running");
    if (running.length) {
      const latest = running[running.length - 1];
      return ` · 当前：${esc(latest.name)}（${esc(latest.source)}，已用 ${fmtInt(latest.durationMs)} ms）`;
    }
    if (!timings.length) return "";
    const slowest = timings.reduce((a, b) => Number(a.durationMs) >= Number(b.durationMs) ? a : b);
    return ` · 最长阶段：${esc(slowest.name)} ${fmtInt(slowest.durationMs)} ms`;
  }

  function renderTimings(timings) {
    if (!timings.length) return `<p class="muted-note">该记录未采集阶段耗时；下方保留已有调用耗时。</p>`;
    const rows = [...timings].sort((a, b) => a.startedAt - b.startedAt);
    return `<div class="timing-section">
      <strong>阶段耗时</strong>
      <p class="muted-note">按开始时间排列；嵌套或并行阶段不能直接相加。进行中耗时随自动刷新更新。模型请求包含网络与服务商处理，无法单独判断服务商内部排队或推理耗时。</p>
      <div class="table-wrap"><table class="timing-table">
        <thead><tr><th>阶段 / 来源</th><th>开始 → 结束</th><th class="num">耗时</th><th>状态 / 说明</th></tr></thead>
        <tbody>${rows.map((s) => `<tr data-timing-status="${esc(s.status)}" title="计时 ID: ${esc(s.id)}">
          <td><strong>${esc(s.name)}</strong><div class="muted-note">${esc(s.source)}</div></td>
          <td class="muted-note">${esc(fmtStepTime(s.startedAt))}<br>→ ${s.status === "running" ? "进行中…" : esc(fmtStepTime(s.finishedAt))}</td>
          <td class="num">${Number(s.durationMs) === 0 ? "&lt; 1" : fmtInt(s.durationMs)} ms</td>
          <td>${statusBadge(s.status === "ok" ? "completed" : s.status === "error" ? "failed" : s.status)}<div class="muted-note">${esc(s.detail)}</div></td>
        </tr>`).join("")}</tbody>
      </table></div>
    </div>`;
  }

  function safeParseJson(raw) {
    if (!raw || typeof raw !== "string") return null;
    try {
      return JSON.parse(raw);
    } catch (_) {
      return null;
    }
  }

  function showToast(msg) {
    const el = $("global-toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => el.classList.add("hidden"), 3200);
  }

  function computeWindow() {
    const now = Date.now();
    switch (state.timeRange) {
      case "1h":
        return { from: now - 3600_000, to: 0 };
      case "today": {
        const d = new Date(now);
        d.setHours(0, 0, 0, 0);
        return { from: d.getTime(), to: 0 };
      }
      case "24h":
        return { from: now - 24 * 3600_000, to: 0 };
      case "7d":
        return { from: now - 7 * 86400_000, to: 0 };
      case "month": {
        const d = new Date(now);
        d.setDate(1);
        d.setHours(0, 0, 0, 0);
        return { from: d.getTime(), to: 0 };
      }
      case "custom":
        return { from: state.customFrom || 0, to: state.customTo || 0 };
      case "all":
      default:
        return { from: 0, to: 0 };
    }
  }

  function filterQuery(extra = {}) {
    const win = computeWindow();
    const params = new URLSearchParams();
    if (win.from > 0) params.set("from", String(win.from));
    if (win.to > 0) params.set("to", String(win.to));
    if (state.model) params.set("model", state.model);
    params.set("tzOffset", String(new Date().getTimezoneOffset()));
    for (const [k, v] of Object.entries(extra)) {
      if (v !== undefined && v !== null && v !== "") params.set(k, String(v));
    }
    const qs = params.toString();
    return qs ? "?" + qs : "";
  }

  async function api(path, options = {}) {
    const headers = Object.assign({}, options.headers || {});
    if (options.method && options.method !== "GET") {
      headers["X-Kiko-Admin"] = "1";
      headers["Content-Type"] = "application/json";
    }
    const res = await fetch(path, Object.assign({}, options, { headers, credentials: "same-origin" }));
    let data = {};
    try {
      data = await res.json();
    } catch (_) {}
    if (!data || typeof data !== "object") data = {};
    if (res.status === 401 && path !== "/api/auth/login") {
      if (typeof KikoAdmin.showLogin === "function") KikoAdmin.showLogin();
      throw new Error("unauthorized");
    }
    if (!res.ok) {
      const err = new Error(data.error || `请求失败 (${res.status})`);
      err.status = res.status;
      err.data = data;
      throw err;
    }
    return data;
  }

  function syncViewportLock() {
    const locked = Boolean(state.authenticated && state.activeTab === "chats");
    document.documentElement.classList.toggle("chats-viewport-locked", locked);
    document.body.classList.toggle("chats-viewport-locked", locked);
  }

  /**
   * 渲染顶部服务状态栏，当启用命名配置组时展示“配置组: <activeProfile>”。
   */
  function renderTopbar(data) {
    const svc = data.service || {};
    const badge = $("service-badge");
    badge.textContent = svc.status || "未知";
    badge.className = "badge " + (svc.status === "在线" ? "badge-ok" : svc.enabled ? "badge-warn" : "badge-neutral");

    const parts = [];
    if (svc.activeProfile) parts.push(`配置组: ${svc.activeProfile}`);
    if (svc.provider) parts.push(`协议: ${svc.provider}`);
    if (svc.defaultModel) parts.push(`默认模型: ${svc.defaultModel}`);
    parts.push(`在线玩家: ${fmtInt(svc.onlinePlayers)} · Carpet假人: ${fmtInt(svc.onlineFakePlayers)}`);
    parts.push(`联网搜索: ${svc.webSearch ? "开启" : "关闭"} · Wiki: ${svc.mcwWiki ? "开启" : "关闭"}`);
    $("service-meta").textContent = parts.join(" ｜ ");

    const liveCount = (data.liveJobs || []).length;
    const pill = $("live-count-pill");
    if (liveCount > 0) {
      pill.textContent = String(liveCount);
      pill.classList.remove("hidden");
    } else {
      pill.classList.add("hidden");
    }
  }

  function syncModelSelect(models) {
    const sel = $("filter-model");
    const current = state.model;
    const set = new Set(models);
    if (current) set.add(current);
    const sorted = Array.from(set);
    sel.innerHTML = `<option value="">全部模型 (${sorted.length})</option>` +
      sorted.map((m) => `<option value="${esc(m)}"${m === current ? " selected" : ""}>${esc(m)}</option>`).join("");
    $("btn-reset-model").classList.toggle("hidden", !current);
  }

  Object.assign(KikoAdmin, {
    SOURCE_LABELS,
    CHAT_TURNS_PAGE_SIZE,
    MSG_PREVIEW_LIMIT,
    IO_PREVIEW_LIMIT,
    state,
    loadingPanels,
    $,
    formatSourceLabel,
    renderSourceBadge,
    hasSelectionInside,
    setHtmlPreservingDetails,
    setBoxHtmlIfChanged,
    putBoundedMap,
    esc,
    fmtInt,
    fmtUsd,
    fmtBytes,
    fmtTime,
    fmtShortTime,
    fmtStepTime,
    fmtDurationSec,
    statusBadge,
    timingSummary,
    renderTimings,
    safeParseJson,
    showToast,
    computeWindow,
    filterQuery,
    api,
    syncViewportLock,
    renderTopbar,
    syncModelSelect
  });
})();
