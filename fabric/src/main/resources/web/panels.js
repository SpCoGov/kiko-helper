/* 麦泽 Kiko 管理后台总览图表、技能目录管理、额度核算与存储监控面板 */
(() => {
  "use strict";

  const KikoAdmin = window.KikoAdmin;
  const {
    state, loadingPanels, $, esc, fmtInt, fmtUsd, fmtBytes, fmtTime, fmtShortTime,
    fmtDurationSec, formatSourceLabel, setHtmlPreservingDetails, showToast,
    filterQuery, api, renderToolCallCard
  } = KikoAdmin;

  function renderOverview(data) {
    const jobs = data.liveJobs || [];
    const tag = $("live-summary-tag");
    if (jobs.length === 0) {
      tag.textContent = "当前空闲";
      tag.className = "badge badge-neutral";
      $("live-jobs-container").innerHTML = `<div class="empty-state">当前没有正在执行或排队的任务。</div>`;
    } else {
      tag.textContent = `${jobs.length} 个任务运行中`;
      tag.className = "badge badge-warn";
      const rows = jobs.map((j) => {
        const event = j.owner === "kiko:events";
        const prompt = event ? KikoAdmin.eventBrief(j.prompt) : esc(j.prompt);
        const queuedInfo = j.queued && j.queued.length > 0
          ? `<div class="muted-note">排队待办 (${j.queued.length})：${esc(j.queued[0])}${j.queued.length > 1 ? " …" : ""}</div>`
          : "";
        return `<tr>
          <td>
            ${event ? "" : `<span class="dot ${j.online ? "dot-online" : "dot-offline"}"></span>`}
            <strong>${esc(j.ownerName)}</strong>
            ${j.chatId > 0 ? `<span class="badge badge-neutral">#${j.chatId}</span>` : ""}
          </td>
          <td><code>${esc(j.model || "默认")}</code> ${j.modelRound > 0 ? `<span class="muted-note">第${j.modelRound}轮</span>` : ""}</td>
          <td>${event && j.chatId && j.turnId ? `<button type="button" class="link-btn" data-event-chat="${j.chatId}" data-turn="${j.turnId}">${prompt}</button>` : prompt}${queuedInfo}</td>
          <td><span class="badge badge-info">${esc(j.progress)}</span></td>
          <td class="num">${fmtDurationSec(j.elapsedSeconds)}</td>
          <td class="num">
            <button type="button" class="btn btn-danger btn-xs" data-cancel-owner="${esc(j.owner)}" data-cancel-name="${esc(j.ownerName)}">取消任务</button>
          </td>
        </tr>`;
      }).join("");
      $("live-jobs-container").innerHTML = `<div class="table-wrap">
        <table>
          <thead><tr><th>玩家 / 会话</th><th>模型</th><th>当前任务与待办</th><th>实时进度</th><th class="num">已耗时</th><th class="num">操作</th></tr></thead>
          <tbody>${rows}</tbody>
        </table>
      </div>`;
    }

    const u = data.usage || {};
    const totalTokens = Number(u.inputTokens || 0) + Number(u.outputTokens || 0);
    const cacheRate = u.inputTokens > 0 ? ((u.cachedInputTokens * 100) / u.inputTokens).toFixed(1) : "0.0";
    const okRate = u.requests > 0 ? ((u.completedRequests * 100) / u.requests).toFixed(1) : "100.0";
    const totalToolCalls = (data.tools || []).reduce((acc, t) => acc + Number(t.calls || 0), 0);
    const limitHits = (data.tools || []).reduce((acc, t) => acc + Number(t.limitCalls || 0), 0);

    $("overview-kpis").innerHTML = `
      <div class="kpi-card">
        <div class="kpi-label">本地预估总花费 (USD)</div>
        <div class="kpi-value">${fmtUsd(u.costUsd)}</div>
        <div class="kpi-sub">缓存命中已省 ${fmtUsd(u.cacheSavedUsd)} · 已计价 ${fmtInt(u.pricedRequests)} / 未收录 ${fmtInt(u.unpricedRequests)} 次</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">输入 Token 总量</div>
        <div class="kpi-value">${fmtInt(u.inputTokens)}</div>
        <div class="kpi-sub">缓存读取 ${fmtInt(u.cachedInputTokens)} (${cacheRate}%) · 缓存写入 ${fmtInt(u.cacheWriteTokens)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">输出 Token 总量</div>
        <div class="kpi-value">${fmtInt(u.outputTokens)}</div>
        <div class="kpi-sub">含推理 Token ${fmtInt(u.reasoningTokens)} · 总吞吐 ${fmtInt(totalTokens)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">API 请求与工具调用</div>
        <div class="kpi-value">${fmtInt(u.requests)} <span style="font-size:14px;color:var(--text-muted);font-weight:500;">次请求 / ${fmtInt(totalToolCalls)} 次工具</span></div>
        <div class="kpi-sub">成功率 ${okRate}% (失败 ${fmtInt(u.failedRequests)}) · 联网搜索 ${fmtInt(u.webSearches)} 次 · 触顶 ${fmtInt(limitHits)} 次</div>
      </div>
    `;

    renderTimelineChart(data.timeline || { bucketMillis: 3600000, buckets: [] });

    const models = data.byModel || [];
    $("overview-models-table").innerHTML = models.length === 0
      ? `<div class="empty-state">所选时间与筛选范围内暂无模型调用记录。</div>`
      : `<table>
        <thead><tr><th>模型 ID</th><th class="num">请求数</th><th class="num">输入 (含缓存)</th><th class="num">输出</th><th class="num">预估费用</th></tr></thead>
        <tbody>${models.map((m) => {
          const hitPct = m.inputTokens > 0 ? Math.round((m.cachedInputTokens * 100) / m.inputTokens) : 0;
          return `<tr>
            <td>
              <button type="button" class="link-btn" data-pick-model="${esc(m.model)}"><code>${esc(m.model)}</code></button>
              ${m.unitPrice ? `<div class="muted-note">入 $${m.unitPrice.input} / 出 $${m.unitPrice.output} / 缓 $${m.unitPrice.cached_input ?? m.unitPrice.input}</div>` : `<div class="muted-note">未收录单价</div>`}
            </td>
            <td class="num">${fmtInt(m.requests)}${m.failedRequests > 0 ? ` <span class="badge badge-err">${m.failedRequests} 败</span>` : ""}</td>
            <td class="num">${fmtInt(m.inputTokens)}<div class="muted-note">缓存 ${hitPct}%</div></td>
            <td class="num">${fmtInt(m.outputTokens)}</td>
            <td class="num"><strong>${fmtUsd(m.costUsd)}</strong></td>
          </tr>`;
        }).join("")}</tbody>
      </table>`;

    const owners = data.byOwner || [];
    $("overview-owners-table").innerHTML = owners.length === 0
      ? `<div class="empty-state">暂无对话消耗数据。</div>`
      : `<table>
        <thead><tr><th>来源</th><th class="num">对话轮数</th><th class="num">API请求</th><th class="num">总Token</th><th class="num">预估费用</th></tr></thead>
        <tbody>${owners.map((o) => `<tr>
          <td>
            ${o.owner === "kiko:events" ? "" : `<span class="dot ${o.online ? "dot-online" : "dot-offline"}"></span>`}
            <button type="button" class="link-btn" data-jump-owner="${esc(o.owner)}" title="${esc(o.owner)}">${esc(o.ownerName || o.owner)}</button>
          </td>
          <td class="num">${fmtInt(o.turnCount)}</td>
          <td class="num">${fmtInt(o.requests)}</td>
          <td class="num">${fmtInt(Number(o.inputTokens) + Number(o.outputTokens))}</td>
          <td class="num">${fmtUsd(o.costUsd)}</td>
        </tr>`).join("")}</tbody>
      </table>`;

    const sources = data.bySource || [];
    $("overview-sources-table").innerHTML = sources.length === 0
      ? `<div class="empty-state">暂无来源分布数据。</div>`
      : `<table>
        <thead><tr><th>调用来源</th><th class="num">请求数</th><th class="num">输入Token</th><th class="num">输出Token</th><th class="num">费用</th></tr></thead>
        <tbody>${sources.map((s) => `<tr>
          <td>${esc(formatSourceLabel(s.source))}</td>
          <td class="num">${fmtInt(s.requests)}</td>
          <td class="num">${fmtInt(s.inputTokens)}</td>
          <td class="num">${fmtInt(s.outputTokens)}</td>
          <td class="num">${fmtUsd(s.costUsd)}</td>
        </tr>`).join("")}</tbody>
      </table>`;
  }

  /**
   * 绘制自适应宽度的 SVG 用量/费用/请求柱状趋势图。
   */
  function renderTimelineChart(timeline) {
    const buckets = timeline.buckets || [];
    const bucketMs = timeline.bucketMillis || 3600000;
    const box = $("timeline-chart");
    if (buckets.length === 0) {
      box.innerHTML = `<div class="empty-state">所选时间区间内暂无按时间分桶的调用记录。</div>`;
      return;
    }

    const metric = state.chartMetric;
    const values = buckets.map((b) => {
      if (metric === "cost") return Number(b.costUsd || 0);
      if (metric === "requests") return Number(b.requests || 0);
      return Number(b.inputTokens || 0) + Number(b.outputTokens || 0);
    });
    const maxVal = Math.max(...values, metric === "cost" ? 0.000001 : 1);

    const width = Math.max(720, Math.floor(box.clientWidth || 1200));
    const height = 290;
    const padLeft = 72, padRight = 22, padTop = 18, padBottom = 36;
    const plotW = width - padLeft - padRight;
    const plotH = height - padTop - padBottom;
    const step = plotW / buckets.length;
    const barW = Math.max(5, Math.min(44, step * 0.68));

    let gridSvg = "";
    for (let i = 0; i <= 4; i++) {
      const ratio = i / 4;
      const y = padTop + plotH - ratio * plotH;
      const v = maxVal * ratio;
      const label = metric === "cost" ? "$" + v.toFixed(v >= 0.1 ? 3 : 5)
        : v >= 1000 ? (v / 1000).toFixed(1) + "k" : Math.round(v).toString();
      gridSvg += `<line x1="${padLeft}" y1="${y}" x2="${width - padRight}" y2="${y}" stroke="#26334d" stroke-dasharray="3 3"/>`;
      gridSvg += `<text x="${padLeft - 10}" y="${y + 4}" text-anchor="end" fill="#64748b" font-size="12">${esc(label)}</text>`;
    }

    const labelEvery = Math.max(1, Math.ceil(buckets.length / Math.max(6, Math.floor(width / 150))));
    let barsSvg = "";
    buckets.forEach((b, i) => {
      const cx = padLeft + i * step + step / 2;
      const x = cx - barW / 2;
      const titleText = `${fmtTime(b.bucketStart)}\n请求: ${fmtInt(b.requests)} 次\n输入: ${fmtInt(b.inputTokens)} (缓存 ${fmtInt(b.cachedInputTokens)})\n输出: ${fmtInt(b.outputTokens)}\n费用: ${fmtUsd(b.costUsd)}`;

      if (metric === "tokens") {
        const inTok = Number(b.inputTokens || 0);
        const outTok = Number(b.outputTokens || 0);
        const total = inTok + outTok;
        const totalH = (total / maxVal) * plotH;
        const outH = total > 0 ? (outTok / total) * totalH : 0;
        const inH = totalH - outH;
        const yIn = padTop + plotH - inH;
        const yOut = yIn - outH;
        barsSvg += `<g><title>${esc(titleText)}</title>
          <rect x="${x}" y="${yIn}" width="${barW}" height="${Math.max(0, inH)}" fill="#06b6d4" rx="3"/>
          <rect x="${x}" y="${yOut}" width="${barW}" height="${Math.max(0, outH)}" fill="#f59e0b" rx="3"/>
        </g>`;
      } else {
        const v = values[i];
        const barH = v > 0 ? Math.max(2, (v / maxVal) * plotH) : 0;
        const y = padTop + plotH - barH;
        const color = metric === "cost" ? "#10b981" : "#a855f7";
        barsSvg += `<g><title>${esc(titleText)}</title>
          <rect x="${x}" y="${y}" width="${barW}" height="${barH}" fill="${color}" rx="3"/>
        </g>`;
      }

      if (i % labelEvery === 0 || i === buckets.length - 1) {
        barsSvg += `<text x="${cx}" y="${height - 10}" text-anchor="middle" fill="#94a3b8" font-size="12">${esc(fmtShortTime(b.bucketStart, bucketMs))}</text>`;
      }
    });

    const legend = metric === "tokens"
      ? `<div class="chart-legend">
          <span class="legend-item"><span class="legend-swatch" style="background:#06b6d4"></span>输入 Token</span>
          <span class="legend-item"><span class="legend-swatch" style="background:#f59e0b"></span>输出 Token</span>
         </div>`
      : "";

    box.innerHTML = `<svg class="chart-svg" viewBox="0 0 ${width} ${height}">${gridSvg}${barsSvg}</svg>${legend}`;
  }

  async function loadQuota(forceRefresh = false) {
    const seq = ++state.reqSeq.quota;
    try {
      const data = await api("/api/quota" + filterQuery(forceRefresh ? { refresh: "true" } : {}));
      if (seq !== state.reqSeq.quota) return;
      state.quota = data;
      renderQuota(data);
      if (forceRefresh) showToast("官方账单数据已刷新");
    } catch (e) {
      if (e.message !== "unauthorized") console.error(e);
    }
  }

  function renderQuota(data) {
    $("price-snapshot-note").textContent = `内置 Models.dev 价格表快照日期：${data.priceSnapshotDate || "—"}（直接按模型 ID 匹配）`;
    const local = data.local || {};
    $("local-billing-summary").innerHTML = `
      <div class="kv-list" style="margin-bottom:14px;">
        <div class="kv-row">
          <div>
            <div class="kv-title">所选范围本地预估总计</div>
            <div class="kv-sub">已匹配单价请求 ${fmtInt(local.pricedRequests)} 次 · 未收录单价 ${fmtInt(local.unpricedRequests)} 次 · 联网搜索 ${fmtInt(local.webSearches)} 次（搜索另计）</div>
          </div>
          <div style="font-size:22px;font-weight:700;color:var(--green);">${fmtUsd(local.costUsd)}</div>
        </div>
        <div class="kv-row">
          <div>
            <div class="kv-title">Prompt 缓存命中节省估算</div>
            <div class="kv-sub">缓存读取 ${fmtInt(local.cachedInputTokens)} tokens，对比标准输入价节省金额</div>
          </div>
          <div style="font-size:16px;font-weight:700;color:var(--cyan);">${fmtUsd(local.cacheSavedUsd)}</div>
        </div>
      </div>
    `;

    const models = local.byModel || [];
    $("local-billing-table").innerHTML = models.length === 0
      ? `<div class="empty-state">当前筛选条件下暂无计费明细。</div>`
      : `<table>
        <thead><tr><th>模型 ID</th><th>匹配费率 ($/1M)</th><th class="num">未缓存输入</th><th class="num">缓存读取</th><th class="num">输出</th><th class="num">小计</th></tr></thead>
        <tbody>${models.map((m) => {
          const uncached = Math.max(0, Number(m.inputTokens || 0) - Number(m.cachedInputTokens || 0));
          const p = m.unitPrice;
          return `<tr>
            <td><code>${esc(m.model)}</code></td>
            <td class="muted-note">${p ? `${esc(p.provider)}: 入${p.input} / 缓${p.cached_input ?? p.input} / 出${p.output}` : "未收录"}</td>
            <td class="num">${fmtInt(uncached)}</td>
            <td class="num">${fmtInt(m.cachedInputTokens)}</td>
            <td class="num">${fmtInt(m.outputTokens)}</td>
            <td class="num"><strong>${fmtUsd(m.costUsd)}</strong></td>
          </tr>`;
        }).join("")}</tbody>
      </table>`;

    const off = data.official || {};
    const box = $("official-quota-box");
    if (!off.configured) {
      box.innerHTML = `<div class="empty-state">
        尚未在 <code>config/kiko/ai.toml</code> 配置 <code>openai_project_id</code> + <code>openai_admin_key</code> 或 <code>quota_snapshot</code>。<br>
        无论使用 OpenAI、Anthropic、Gemini 还是第三方兼容网关，左侧基于本地 Token 明细与内置价格表的计费统计均可正常使用。
      </div>`;
      return;
    }
    if (off.error) {
      box.innerHTML = `<div class="alert-error">${esc(off.error)}</div>`;
      return;
    }
    const rep = off.report || {};
    const comp = rep.completions || {};
    const costs = rep.costs || {};
    const limit = rep.projectSpendLimit || {};
    const est = rep.estimatedCompletionCost || null;
    const usdReported = costs.usd ? `$${costs.usd}` : (est && est.usd ? `$${est.usd} (估算)` : "$0.00");

    let limitBar = "";
    if (limit.monthlyLimitUsd) {
      const limVal = Number(limit.monthlyLimitUsd);
      const usedVal = Number(costs.usd || (est && est.usd) || 0);
      const pct = limVal > 0 ? Math.min(100, (usedVal * 100) / limVal) : 0;
      const remLabel = limit.remainingByReportedCostsUsd
        ? "$" + esc(limit.remainingByReportedCostsUsd)
        : limit.remainingByEstimatedCompletionCostUsd
        ? "$" + esc(limit.remainingByEstimatedCompletionCostUsd) + " (估算)"
        : "—";
      limitBar = `
        <div style="margin:12px 0;">
          <div style="display:flex;justify-content:space-between;font-size:12.5px;margin-bottom:5px;">
            <span>月度硬支出上限 ($${esc(limit.monthlyLimitUsd)})</span>
            <span>剩余预算: ${remLabel}</span>
          </div>
          <div class="progress-track">
            <div class="progress-seg" style="width:${pct.toFixed(1)}%;background:${pct > 85 ? "var(--red)" : "var(--green)"}"></div>
          </div>
        </div>
      `;
    } else if (limit.status === "not_configured") {
      limitBar = `<div class="muted-note" style="margin:8px 0;">OpenAI 项目尚未配置月度硬支出上限 (not_configured)。</div>`;
    } else if (limit.status === "inactive") {
      limitBar = `<div class="muted-note" style="margin:8px 0;">OpenAI 项目月度硬支出上限当前未启用 (inactive)。</div>`;
    } else if (limit.status === "unavailable") {
      limitBar = `<div class="muted-note" style="margin:8px 0;">未能读取项目支出上限${limit.detail ? `：${esc(limit.detail)}` : ""}。</div>`;
    }

    box.innerHTML = `
      <div class="kv-list">
        <div class="kv-row">
          <div>
            <div class="kv-title">本月官方账单报告费用</div>
            <div class="kv-sub">${esc(rep.startTime || "")} 至 ${esc(rep.endTime || "")}</div>
          </div>
          <div style="font-size:22px;font-weight:700;">${esc(usdReported)}</div>
        </div>
        ${limitBar}
        <div class="kv-row"><div class="kv-title">官方统计请求次数</div><div>${fmtInt(comp.requests)} 次</div></div>
        <div class="kv-row"><div class="kv-title">官方统计输入 / 输出 Token</div><div>${fmtInt(comp.inputTokens)} / ${fmtInt(comp.outputTokens)}</div></div>
      </div>
    `;
  }

  async function loadStorage(forceRefresh = false) {
    const seq = ++state.reqSeq.storage;
    try {
      const data = await api("/api/storage" + (forceRefresh ? "?refresh=true" : ""));
      if (seq !== state.reqSeq.storage) return;
      state.storage = data;
      renderStorage(data);
      if (forceRefresh) showToast("磁盘占用已重新扫描");
    } catch (e) {
      if (e.message !== "unauthorized") console.error(e);
    }
  }

  function renderStorage(data) {
    $("storage-measured-at").textContent = `最近扫描时间：${fmtTime(data.measuredAt)}`;
    const part = data.partition || {};
    if (part.totalBytes > 0) {
      const pct = Number(part.usedPercent || 0);
      $("partition-box").innerHTML = `
        <div style="display:flex;justify-content:space-between;align-items:baseline;flex-wrap:wrap;gap:10px;margin-bottom:8px;">
          <div>
            <span style="font-size:22px;font-weight:700;">已用 ${fmtBytes(part.usedBytes)}</span>
            <span class="muted-note"> / 总计 ${fmtBytes(part.totalBytes)} (${pct}%)</span>
          </div>
          <div>
            ${part.lowSpace ? `<span class="badge badge-err">磁盘空间偏低</span>` : `<span class="badge badge-ok">空间充足</span>`}
            <span style="margin-left:8px;">剩余可用：<strong>${fmtBytes(part.usableBytes)}</strong></span>
          </div>
        </div>
        <div class="progress-track" style="height:14px;">
          <div class="progress-seg" style="width:${Math.min(100, pct)}%;background:${part.lowSpace ? "var(--red)" : "var(--cyan)"}"></div>
        </div>
      `;
    } else {
      $("partition-box").innerHTML = `<div class="empty-state">无法读取当前分区容量信息。</div>`;
    }

    const kiko = data.kiko || {};
    const chatsDb = kiko.chatsDb || {};
    const memDb = kiko.memoryDb || {};
    const cfg = kiko.config || {};

    $("kiko-storage-box").innerHTML = `
      <div class="kv-list">
        <div class="kv-row">
          <div><div class="kv-title">麦泽数据总占用</div><div class="kv-sub">所有数据库、配置、自定义技能与提取的二进制总和</div></div>
          <div style="font-size:19px;font-weight:700;color:var(--accent);">${fmtBytes(kiko.totalBytes)}</div>
        </div>
        <div class="kv-row">
          <div>
            <div class="kv-title">对话与遥测数据库 (<code>${esc(chatsDb.fileName || "kiko-chats.sqlite3")}</code>)</div>
            <div class="kv-sub">主文件 ${fmtBytes(chatsDb.mainBytes)} · WAL ${fmtBytes(chatsDb.walBytes)} · SHM ${fmtBytes(chatsDb.shmBytes)}</div>
          </div>
          <strong>${fmtBytes(chatsDb.totalBytes)}</strong>
        </div>
        <div class="kv-row">
          <div>
            <div class="kv-title">共享地点数据库 (<code>${esc(memDb.fileName || "kiko-memory.sqlite3")}</code>)</div>
            <div class="kv-sub">已登记地标/箱子 ${fmtInt(memDb.locationCount)} 处 · WAL ${fmtBytes(memDb.walBytes)}</div>
          </div>
          <strong>${fmtBytes(memDb.totalBytes)}</strong>
        </div>
        <div class="kv-row">
          <div>
            <div class="kv-title">自定义技能目录 (<code>config/kiko/skills/</code>)</div>
            <div class="kv-sub">共 ${fmtInt(cfg.skillFiles)} 个文件 · 配置文件 ${fmtBytes(cfg.configFilesBytes)}</div>
          </div>
          <strong>${fmtBytes(cfg.skillsBytes)}</strong>
        </div>
      </div>
    `;

    const rows = chatsDb.rows || {};
    const rel = data.related || {};
    const syncDir = rel.syncmatica || {};
    const logsDir = rel.logs || {};

    $("related-storage-box").innerHTML = `
      <div class="kv-list">
        <div class="kv-row">
          <div>
            <div class="kv-title">SQLite 内部有效页 / 空闲碎片页</div>
            <div class="kv-sub">删除对话释放的页会留在文件内供后续新记录直接复用</div>
          </div>
          <div>有效 ${fmtBytes(chatsDb.sqliteDataBytes)} · 空闲 ${fmtBytes(chatsDb.sqliteFreeBytes)}</div>
        </div>
        <div class="kv-row"><div class="kv-title">会话与问答记录行数</div><div>会话 ${fmtInt(rows.chats)} · 问答轮次 ${fmtInt(rows.turns)} · 摘要笔记 ${fmtInt(rows.chatNotes)}</div></div>
        <div class="kv-row"><div class="kv-title">模型与工具统计表行数</div><div>模型请求 ${fmtInt(rows.modelCalls)} 条 · 工具调用 ${fmtInt(rows.toolCalls)} 条</div></div>
        <div class="kv-row">
          <div>
            <div class="kv-title">Syncmatica 共享投影目录 (<code>world/syncmatica/</code>)</div>
            <div class="kv-sub">${syncDir.exists ? `共 ${fmtInt(syncDir.files)} 个文件` : "目录尚未创建"}</div>
          </div>
          <strong>${fmtBytes(syncDir.bytes)}</strong>
        </div>
        <div class="kv-row">
          <div>
            <div class="kv-title">服务端日志目录 (<code>logs/</code>)</div>
            <div class="kv-sub">${logsDir.exists ? `共 ${fmtInt(logsDir.files)} 个日志文件${logsDir.truncated ? " (已达扫描上限)" : ""}` : "目录不存在"}</div>
          </div>
          <strong>${fmtBytes(logsDir.bytes)}</strong>
        </div>
      </div>
    `;
  }

  async function loadSkills(isAuto = false) {
    if (isAuto && loadingPanels.has("skills")) return;
    const seq = ++state.reqSeq.skills;
    loadingPanels.add("skills");
    try {
      const data = await api("/api/skills" + filterQuery());
      if (seq !== state.reqSeq.skills) return;
      state.skillsData = data;
      renderSkills(data, isAuto);
    } catch (e) {
      if (e.message !== "unauthorized") console.error(e);
    } finally {
      if (seq === state.reqSeq.skills) loadingPanels.delete("skills");
    }
  }

  function renderSkills(data, isAuto = false) {
    const sum = (data && data.summary) || {};
    const catalog = (data && data.catalog) || [];
    const events = (data && data.recentEvents) || [];

    $("skills-kpis").innerHTML = `
      <div class="kpi-card">
        <div class="kpi-label">已收录技能总数</div>
        <div class="kpi-value">${fmtInt(sum.totalSkills)}</div>
        <div class="kpi-sub">启用 ${fmtInt(sum.enabledSkills)} · 停用 ${fmtInt(sum.disabledSkills)} · 自定义 ${fmtInt(sum.customSkills)} · 限定用户 ${fmtInt(sum.scopedSkills)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">技能读取次数 (load_skill)</div>
        <div class="kpi-value">${fmtInt(sum.totalLoadCalls)}</div>
        <div class="kpi-sub">成功读取 ${fmtInt(sum.okLoadCalls)} 次（随顶部时间/模型筛选）</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">新建自定义技能 (create_skill)</div>
        <div class="kpi-value">${fmtInt(sum.totalCreateCalls)}</div>
        <div class="kpi-sub">自然语言创建并落盘的技能调用次数</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">使用技能的对话数</div>
        <div class="kpi-value">${fmtInt(sum.uniqueChats)}</div>
        <div class="kpi-sub">技能目录管理指令 ${fmtInt(sum.manageSkillCalls)} 次</div>
      </div>
    `;

    renderSkillsCatalogList(catalog, isAuto);
    if (state.creatingSkill) {
      const createChips = $("new-skill-scope-chips");
      const createScopeInput = $("new-skill-scope");
      if (createChips && createScopeInput) {
        createChips.innerHTML = buildKnownUserChipsHtml("new-skill-scope", createScopeInput.value);
      }
    }

    const usedRows = [...catalog].sort((a, b) => {
      const diff = Number(b.loadCalls || 0) - Number(a.loadCalls || 0);
      return diff !== 0 ? diff : Number(b.createCalls || 0) - Number(a.createCalls || 0);
    });

    $("skills-usage-table").innerHTML = usedRows.length === 0
      ? `<div class="empty-state">暂无技能目录或使用记录。</div>`
      : `<table>
        <thead>
          <tr><th>技能名称</th><th>状态</th><th class="num">读取次数</th><th class="num">成功 / 失败</th><th class="num">创建</th><th class="num">涉及会话</th><th>最近使用</th></tr>
        </thead>
        <tbody>${usedRows.map((s) => `<tr>
          <td><button type="button" class="link-btn" data-jump-skill-chats="${esc(s.name)}" title="在所有用户对话中搜索该技能">${esc(s.name)}</button></td>
          <td>${!s.installed
            ? `<span class="badge badge-neutral">仅历史记录</span>`
            : s.error
            ? `<span class="badge badge-err">格式错误</span>`
            : s.enabled
            ? `<span class="badge badge-ok">已启用</span>`
            : `<span class="badge badge-neutral">已停用</span>`}</td>
          <td class="num"><strong>${fmtInt(s.loadCalls)}</strong></td>
          <td class="num">${fmtInt(s.okLoads)} / ${s.errorLoads > 0 ? `<span class="badge badge-err">${fmtInt(s.errorLoads)}</span>` : "0"}</td>
          <td class="num">${fmtInt(s.createCalls)}</td>
          <td class="num">${fmtInt(s.uniqueChats)}</td>
          <td class="muted-note">${s.lastUsedAt > 0 ? esc(fmtTime(s.lastUsedAt)) : "未使用"}</td>
        </tr>`).join("")}</tbody>
      </table>`;

    if (events.length === 0) {
      setHtmlPreservingDetails($("skills-recent-events"), `<div class="empty-state">所选时间与模型条件下暂无技能读取、创建或管理记录。</div>`, isAuto);
    } else {
      setHtmlPreservingDetails($("skills-recent-events"), `
        <div class="trace-toolbar" style="margin-bottom:10px;">
          <span class="muted-note">最新 ${events.length} 条技能相关调用</span>
          <button type="button" class="btn btn-ghost btn-xs" data-toggle-all-cards="#skills-recent-events">全部展开 / 收起</button>
        </div>
        <div class="trace-list">
          ${events.map((ev) => renderToolCallCard(ev, { showContext: true, skillAction: ev.skillAction })).join("")}
        </div>
      `, isAuto);
    }
  }

  function parseScopeTokens(raw) {
    if (!raw) return [];
    const seen = new Set();
    const result = [];
    String(raw).split(/[,，;；\r\n]+/).forEach((part) => {
      const t = part.trim().replace(/^["']|["']$/g, "").trim();
      if (!t) return;
      const lower = t.toLowerCase();
      if (["*", "all", "global", "everyone", "clear", "全部", "所有", "所有人", "所有用户", "全部用户"].includes(lower)) {
        seen.clear();
        result.length = 0;
        return;
      }
      if (!seen.has(lower)) {
        seen.add(lower);
        result.push(t);
      }
    });
    return result;
  }

  function buildKnownUserChipsHtml(targetInputId, currentRaw) {
    const known = (state.skillsData && state.skillsData.knownUsers) || [];
    const selectedLower = new Set(parseScopeTokens(currentRaw).map((x) => x.toLowerCase()));
    const clearChip = `<button type="button" class="skill-user-chip${selectedLower.size === 0 ? " active" : ""}" data-clear-scope-input="${esc(targetInputId)}" title="清空用户限制，对所有用户的对话生效">全部用户</button>`;
    if (known.length === 0) return clearChip;
    const chips = known.slice(0, 30).map((u) => {
      const val = String(u.value || "");
      const label = String(u.label || val);
      const isSelected = selectedLower.has(val.toLowerCase());
      return `<button type="button" class="skill-user-chip${isSelected ? " active" : ""}" data-toggle-scope-user="${esc(val)}" data-scope-input="${esc(targetInputId)}" title="点击切换是否允许 ${esc(label)} 使用">${esc(label)}</button>`;
    }).join("");
    return `<span class="muted-note" style="font-size:12px;">快捷点选：</span>${clearChip}${chips}`;
  }

  function renderSkillCreateBox() {
    const box = $("skill-create-box");
    if (!box) return;
    box.classList.toggle("hidden", !state.creatingSkill);
    if (!state.creatingSkill) {
      box.innerHTML = "";
      return;
    }
    box.innerHTML = `
      <div style="font-weight:700;font-size:14.5px;color:var(--accent);">新建自定义技能</div>
      <div class="skill-editor-field">
        <label for="new-skill-name">技能标识（小写英文字母、数字、下划线或连字符，1–64 字符）</label>
        <input id="new-skill-name" type="text" class="text-input" maxlength="64" placeholder="例如：redstone_pack">
      </div>
      <div class="skill-editor-field">
        <label for="new-skill-desc">一句话用途描述（1–256 字符）</label>
        <input id="new-skill-desc" type="text" class="text-input" maxlength="256" placeholder="简述何时使用该技能及其目标">
      </div>
      <div class="skill-editor-field">
        <label for="new-skill-scope">作用用户范围（留空表示对全部用户的对话生效；多个用户用逗号分隔，支持玩家名、UUID、console、qq:账号、discord:账号）</label>
        <input id="new-skill-scope" type="text" class="text-input" placeholder="留空对所有用户开放，例如：SpCo, hai_mian_du">
        <div id="new-skill-scope-chips" class="skill-scope-chips">${buildKnownUserChipsHtml("new-skill-scope", "")}</div>
      </div>
      <div class="skill-editor-field">
        <label for="new-skill-body">Markdown 操作步骤正文（省略 YAML 文件头）</label>
        <textarea id="new-skill-body" class="skill-textarea" placeholder="1. 先调用 read_warehouse 查询库存…&#10;2. 按数量装入潜影盒…"></textarea>
      </div>
      <div style="display:flex;justify-content:flex-end;gap:8px;">
        <button type="button" class="btn btn-ghost btn-xs" data-skill-cancel-create="1">取消</button>
        <button type="button" class="btn btn-primary btn-xs" data-skill-save-create="1">保存新技能</button>
      </div>
    `;
  }

  function renderSkillsCatalogList(catalog, isAuto = false) {
    const box = $("skills-catalog-list");
    if (!box) return;
    if (isAuto && (state.editingSkillName || state.scopingSkillName)) return;
    const kw = (state.skillSearch || "").trim().toLowerCase();
    const st = state.skillStatusFilter || "all";

    const filtered = (catalog || []).filter((s) => {
      const users = Array.isArray(s.allowedUsers) ? s.allowedUsers : [];
      const userLabels = Array.isArray(s.allowedUserLabels) ? s.allowedUserLabels : users;
      if (!s.installed && st !== "all") return false;
      if (st === "enabled" && (!s.enabled || s.error)) return false;
      if (st === "disabled" && s.enabled && !s.error) return false;
      if (st === "scoped" && users.length === 0) return false;
      if (!kw) return true;
      return String(s.name || "").toLowerCase().includes(kw)
        || String(s.description || "").toLowerCase().includes(kw)
        || String(s.body || "").toLowerCase().includes(kw)
        || users.some((u) => String(u).toLowerCase().includes(kw))
        || userLabels.some((u) => String(u).toLowerCase().includes(kw));
    });

    if (filtered.length === 0) {
      setHtmlPreservingDetails(box, `<div class="empty-state">没有匹配的技能条目。</div>`, isAuto);
      return;
    }

    setHtmlPreservingDetails(box, filtered.map((s) => {
      const originBadge = !s.installed
        ? `<span class="badge badge-neutral">已移除/旧记录</span>`
        : s.builtin && s.overridden
        ? `<span class="badge badge-warn">自定义覆盖内置</span>`
        : s.builtin
        ? `<span class="badge badge-info">内置 Skill</span>`
        : `<span class="badge badge-purple">自定义 Skill</span>`;

      const stateBadge = !s.installed ? "" : s.error
        ? `<span class="badge badge-err">配置错误</span>`
        : s.enabled ? `<span class="badge badge-ok">已启用</span>` : `<span class="badge badge-neutral">已停用</span>`;

      const users = Array.isArray(s.allowedUsers) ? s.allowedUsers : [];
      const userLabels = Array.isArray(s.allowedUserLabels) && s.allowedUserLabels.length > 0 ? s.allowedUserLabels : users;
      const scopeBadge = !s.installed ? "" : users.length > 0
        ? `<span class="badge badge-warn" title="仅在以下用户的对话中生效：${esc(userLabels.join("、"))}">仅限: ${esc(userLabels.length <= 2 ? userLabels.join("、") : `${userLabels.slice(0, 2).join("、")} 等 ${userLabels.length} 人`)}</span>`
        : `<span class="badge badge-neutral" title="对所有用户的对话生效">全部用户</span>`;

      const isEditing = s.installed && state.editingSkillName === s.name;
      const isScoping = s.installed && !isEditing && state.scopingSkillName === s.name;
      const scopeBtn = s.installed && !isEditing && !isScoping && !s.error
        ? `<button type="button" class="btn btn-ghost btn-xs" data-skill-scope-only="${esc(s.name)}">限定用户</button>` : "";
      const editBtn = s.installed && !isEditing
        ? `<button type="button" class="btn btn-secondary btn-xs" data-skill-edit="${esc(s.name)}">${s.builtin && !s.overridden ? "自定义覆盖" : "编辑"}</button>` : "";
      const toggleBtn = s.installed
        ? `<button type="button" class="btn ${s.enabled ? "btn-ghost" : "btn-secondary"} btn-xs" data-skill-manage="${s.enabled ? "disable" : "enable"}" data-skill-name="${esc(s.name)}">${s.enabled ? "停用" : "启用"}</button>` : "";
      const deleteBtn = s.installed && (!s.builtin || s.overridden)
        ? `<button type="button" class="btn btn-danger btn-xs" data-skill-manage="delete" data-skill-name="${esc(s.name)}" data-skill-overridden="${s.overridden ? "1" : "0"}">${s.overridden ? "移除覆盖" : "删除"}</button>` : "";

      const draft = isEditing && state.editingSkillDraft && state.editingSkillDraft.name === s.name ? state.editingSkillDraft : null;
      const initialDesc = draft ? draft.desc : (s.error ? "" : (s.description || ""));
      const initialScope = draft ? draft.scope : users.join(", ");
      const initialBody = draft ? draft.body : String(s.body || "").trim();
      const editScopeInputId = `edit-skill-scope-${s.name}`;
      const editorHtml = isEditing ? `
        <div class="skill-editor-box" data-skill-draft="${esc(s.name)}">
          <div style="font-weight:700;font-size:14px;color:var(--accent);">编辑技能 <code>${esc(s.name)}</code></div>
          <div class="skill-editor-field"><label>一句话用途描述（1–256 字符）</label><input id="edit-skill-desc-${esc(s.name)}" type="text" class="text-input" maxlength="256" value="${esc(initialDesc)}"></div>
          <div class="skill-editor-field">
            <label>作用用户范围（留空对所有用户生效；多个用户用逗号分隔，支持玩家名、UUID、console、qq:账号、discord:账号）</label>
            <input id="${esc(editScopeInputId)}" type="text" class="text-input" value="${esc(initialScope)}" placeholder="留空表示全部用户">
            <div id="${esc(editScopeInputId)}-chips" class="skill-scope-chips">${buildKnownUserChipsHtml(editScopeInputId, initialScope)}</div>
          </div>
          <div class="skill-editor-field"><label>Markdown 操作步骤正文（省略 YAML 文件头）</label><textarea id="edit-skill-body-${esc(s.name)}" class="skill-textarea">${esc(initialBody)}</textarea></div>
          <div style="display:flex;justify-content:flex-end;gap:8px;">
            <button type="button" class="btn btn-ghost btn-xs" data-skill-cancel-edit="1">取消</button>
            <button type="button" class="btn btn-primary btn-xs" data-skill-save-update="${esc(s.name)}">保存修改</button>
          </div>
        </div>` : "";

      const scopeDraftVal = isScoping && state.scopingSkillDraft && state.scopingSkillDraft.name === s.name
        ? state.scopingSkillDraft.scope : users.join(", ");
      const onlyScopeInputId = `only-skill-scope-${s.name}`;
      const scopeOnlyHtml = isScoping ? `
        <div class="skill-editor-box" data-skill-scope-draft="${esc(s.name)}">
          <div style="font-weight:700;font-size:14px;color:var(--accent);">设置技能 <code>${esc(s.name)}</code> 的作用用户范围</div>
          <div class="skill-editor-field">
            <label>仅在以下用户的对话中加载此技能（留空表示对全部用户生效；多个用户用逗号分隔）</label>
            <input id="${esc(onlyScopeInputId)}" type="text" class="text-input" value="${esc(scopeDraftVal)}" placeholder="留空表示全部用户，例如：SpCo, hai_mian_du">
            <div id="${esc(onlyScopeInputId)}-chips" class="skill-scope-chips">${buildKnownUserChipsHtml(onlyScopeInputId, scopeDraftVal)}</div>
          </div>
          <div style="display:flex;justify-content:flex-end;gap:8px;">
            <button type="button" class="btn btn-ghost btn-xs" data-skill-cancel-scope="1">取消</button>
            <button type="button" class="btn btn-primary btn-xs" data-skill-save-scope="${esc(s.name)}">保存范围</button>
          </div>
        </div>` : "";

      return `
        <div class="skill-card">
          <div class="skill-card-head">
            <div class="skill-card-title">
              <code>${esc(s.name)}</code>${originBadge}${stateBadge}${scopeBadge}
              <span class="badge badge-neutral">读取 ${fmtInt(s.loadCalls)} 次</span>
            </div>
            <div class="skill-card-actions">
              <button type="button" class="btn btn-ghost btn-xs" data-jump-skill-chats="${esc(s.name)}">查关联对话</button>
              ${scopeBtn}${editBtn}${toggleBtn}${deleteBtn}
            </div>
          </div>
          <div class="skill-card-desc">${esc(s.description || "—")}</div>
          <div class="skill-card-meta">
            ${s.installed ? `大小 ${fmtBytes(s.bytes)}${s.updatedAt > 0 ? ` · 文件更新于 ${esc(fmtTime(s.updatedAt))}` : " · 随 JAR 内置"}` : "目录中未找到对应 SKILL.md"}
            ${users.length > 0 ? ` · 生效对话用户：${esc(userLabels.join("、"))}` : ""}
            ${s.lastUsedAt > 0 ? ` · 最近调用 ${esc(fmtTime(s.lastUsedAt))}` : ""}
          </div>
          ${s.error ? `<div class="alert-error" style="margin:6px 0;">${esc(s.error)}</div>` : ""}
          ${editorHtml}${scopeOnlyHtml}
          ${!isEditing && s.body ? `
            <details class="skill-body-details" data-card-key="skill-body-${esc(s.name)}">
              <summary>查看完整 SKILL.md 操作步骤（${fmtInt(String(s.body).length)} 字符）</summary>
              <pre class="skill-body-pre">${esc(String(s.body).trim())}</pre>
            </details>` : ""}
        </div>`;
    }).join(""), isAuto);
  }

  Object.assign(KikoAdmin, {
    renderOverview,
    renderTimelineChart,
    loadQuota,
    renderQuota,
    loadStorage,
    renderStorage,
    loadSkills,
    renderSkills,
    parseScopeTokens,
    buildKnownUserChipsHtml,
    renderSkillCreateBox,
    renderSkillsCatalogList
  });
})();
