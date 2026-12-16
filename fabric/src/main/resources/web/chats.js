/* 麦泽 Kiko 管理后台所有用户对话列表、增量详情渲染与向上加载历史轮次模块 */
(() => {
  "use strict";

  const KikoAdmin = window.KikoAdmin;
  const {
    CHAT_TURNS_PAGE_SIZE, MSG_PREVIEW_LIMIT, state, loadingPanels, $, esc, fmtInt,
    fmtUsd, fmtTime, fmtStepTime, statusBadge, timingSummary, renderTimings,
    renderSourceBadge, safeParseJson, hasSelectionInside, setBoxHtmlIfChanged,
    putBoundedMap, showToast, filterQuery, api, resolveToolCallData, renderToolCallCard
  } = KikoAdmin;

  async function loadChats(resetOffset = false, isAuto = false) {
    if (isAuto && loadingPanels.has("chats")) return;
    if (resetOffset) state.chatsPage.offset = 0;
    const seq = ++state.reqSeq.chats;
    const owner = $("chat-owner-filter").value.trim();
    const q = $("chat-keyword-filter").value.trim();
    loadingPanels.add("chats");
    try {
      const data = await api("/api/chats" + filterQuery({
        owner,
        q,
        limit: state.chatsPage.limit,
        offset: state.chatsPage.offset
      }));
      if (seq !== state.reqSeq.chats) return;
      state.chatsPage.total = data.total || 0;
      if (typeof data.offset === "number") state.chatsPage.offset = data.offset;
      state.chatsPage.items = data.chats || [];
      renderChatsList(isAuto);
      if (state.chatsPage.items.length === 0 && state.selectedChatId === 0) {
        state.renderedChatId = 0;
        $("chat-detail-pane").innerHTML = `<div class="empty-state">没有匹配的对话记录。</div>`;
      } else if (state.selectedChatId === 0 && state.chatsPage.items.length > 0) {
        await loadChatDetail(state.chatsPage.items[0].id, isAuto);
      }
    } catch (e) {
      if (e.message !== "unauthorized") console.error(e);
    } finally {
      if (seq === state.reqSeq.chats) loadingPanels.delete("chats");
    }
  }

  function renderChatsList(isAuto = false) {
    const { items, total, offset, limit } = state.chatsPage;
    $("chat-filter-summary").textContent = `共匹配 ${fmtInt(total)} 段对话` +
      (state.model ? ` · 模型: ${state.model}` : "");

    const box = $("chats-list");
    if (!isAuto || !hasSelectionInside(box)) {
      const nextHtml = items.length === 0
        ? `<div class="empty-state">没有匹配的对话记录。</div>`
        : items.map((c) => `
          <div class="chat-item${c.id === state.selectedChatId ? " selected" : ""}" data-chat-id="${c.id}">
            <div class="chat-item-top">
              <div>
                ${c.owner === "kiko:events" ? "" : `<span class="dot ${c.online ? "dot-online" : "dot-offline"}"></span>`}
                <strong>${esc(c.ownerName)}</strong>
                <span class="muted-note">#${c.id}</span>
              </div>
              ${c.active ? `<span class="badge badge-ok">当前对话</span>` : ""}
            </div>
            <div class="chat-item-preview">${esc(c.preview)}</div>
            <div class="chat-item-meta">
              <span>${fmtInt(c.turnCount)} 轮${c.model ? ` · <code>${esc(c.model)}</code>` : ""}</span>
              <span>${c.updatedAt > 0 ? esc(fmtTime(c.updatedAt).slice(5, 16)) : "旧版记录"}</span>
            </div>
          </div>
        `).join("");
      if (nextHtml !== state.lastChatsListHtml) {
        box.innerHTML = nextHtml;
        state.lastChatsListHtml = nextHtml;
      }
    }

    const totalPages = Math.max(1, Math.ceil(total / limit));
    const currentPage = Math.floor(offset / limit) + 1;
    $("chats-page-info").textContent = `第 ${currentPage} / ${totalPages} 页`;
    $("chats-prev").disabled = offset <= 0;
    $("chats-next").disabled = offset + limit >= total;
  }

  /**
   * 加载单段对话详情，在自动刷新时携带 revision 校验并保持详情面板滚动位置。
   */
  async function loadChatDetail(chatId, isAuto = false, focusTurn = 0) {
    if (isAuto && loadingPanels.has("detail") && state.selectedChatId === chatId) return;
    const switchingChat = state.selectedChatId !== chatId;
    if (!isAuto || switchingChat) state.focusTurn = focusTurn;
    state.selectedChatId = chatId;
    if (switchingChat || !isAuto) {
      ++state.reqSeq.older;
      state.loadingOlderTurns = false;
    }
    if (switchingChat) {
      state.chatDetailRev = "";
      state.loadedTurns = [];
      state.firstTurnIndex = 0;
      state.olderTurnsCount = 0;
      state.oldestTurnId = 0;
    }
    renderChatsList(isAuto);
    const seq = ++state.reqSeq.detail;
    loadingPanels.add("detail");
    try {
      const qs = new URLSearchParams({
        id: String(chatId),
        turnLimit: String(CHAT_TURNS_PAGE_SIZE),
        omitToolIo: "1"
      });
      if (state.focusTurn) qs.set("beforeTurn", String(state.focusTurn + 1));
      if (isAuto && !switchingChat && state.chatDetailRev && state.renderedChatId === chatId) {
        qs.set("rev", state.chatDetailRev);
      }
      const detail = await api(`/api/chats/detail?${qs.toString()}`);
      if (seq !== state.reqSeq.detail || state.selectedChatId !== chatId) return;
      if (detail.unchanged) {
        if (detail.revision) state.chatDetailRev = detail.revision;
        return;
      }
      state.selectedChatDetail = detail;
      const preserveScroll = isAuto && !switchingChat && state.renderedChatId === chatId;
      const pane = $("chat-detail-pane");
      const paneScrollTop = pane.scrollTop;
      const pageScrollTop = document.scrollingElement.scrollTop;
      const fullyApplied = renderChatDetail(detail, isAuto && !switchingChat);
      if (focusTurn && state.activeTab === "chats") {
        const target = $("turn-card-" + focusTurn);
        if (target) {
          target.classList.add("event-focus");
          KikoAdmin.scrollToEvent(target);
        } else {
          showToast("该轮对话已不存在");
        }
      }
      if (preserveScroll) {
        pane.scrollTop = paneScrollTop;
        document.scrollingElement.scrollTop = pageScrollTop;
      }
      state.chatDetailRev = fullyApplied ? (detail.revision || "") : "";
    } catch (e) {
      if (e.message !== "unauthorized" && seq === state.reqSeq.detail) {
        state.renderedChatId = 0;
        $("chat-detail-pane").innerHTML = `<div class="empty-state">${esc(e.message)}</div>`;
      }
    } finally {
      if (seq === state.reqSeq.detail) loadingPanels.delete("detail");
    }
  }

  /**
   * 向上加载更早的历史问答轮次，并通过锚点元素偏移量补偿滚动位置以防视口跳动。
   */
  async function loadOlderChatTurns(stepCount) {
    const chatId = state.selectedChatId;
    const requestedBeforeTurn = state.oldestTurnId;
    if (!chatId || state.loadingOlderTurns || !(state.olderTurnsCount > 0) || !(requestedBeforeTurn > 0)) return;
    state.loadingOlderTurns = true;
    updateOlderTurnsBar();
    const seq = ++state.reqSeq.older;
    try {
      const limit = Math.max(1, Math.min(500, Number(stepCount) || CHAT_TURNS_PAGE_SIZE));
      const qs = new URLSearchParams({
        id: String(chatId),
        beforeTurn: String(requestedBeforeTurn),
        turnLimit: String(limit),
        omitToolIo: "1",
        onlyTurns: "1"
      });
      const res = await api(`/api/chats/detail?${qs.toString()}`);
      if (seq !== state.reqSeq.older || state.selectedChatId !== chatId
          || state.renderedChatId !== chatId || state.oldestTurnId !== requestedBeforeTurn) return;
      const older = res.turns || [];
      const firstIndex = Number(res.firstTurnIndex || 0);
      state.firstTurnIndex = firstIndex;
      state.olderTurnsCount = Number(res.olderTurnsCount || 0);
      state.oldestTurnId = Number(res.oldestTurnId || 0);

      if (older.length > 0) {
        const existingIds = new Set(state.loadedTurns.map((t) => t.id));
        const uniqueOlder = older.filter((t) => !existingIds.has(t.id));
        state.loadedTurns = [...uniqueOlder, ...state.loadedTurns];

        const turnsListEl = $("chat-turns-list");
        const pane = $("chat-detail-pane");
        if (turnsListEl && pane && uniqueOlder.length > 0) {
          const anchorCard = turnsListEl.firstElementChild;
          const prevOffsetTop = anchorCard ? anchorCard.offsetTop : 0;
          const olderHtml = uniqueOlder.map((t, i) =>
            renderTurnCardHtml(chatId, t, firstIndex + i + 1, false)
          ).join("");
          turnsListEl.insertAdjacentHTML("afterbegin", olderHtml);
          if (anchorCard) {
            pane.scrollTop += (anchorCard.offsetTop - prevOffsetTop);
          }
        }
      }
    } catch (err) {
      if (err.message !== "unauthorized") showToast(err.message);
    } finally {
      if (state.selectedChatId === chatId) {
        state.loadingOlderTurns = false;
        updateOlderTurnsBar();
      }
    }
  }

  function renderContextWindowCard(ctx, event = false) {
    if (!ctx) return "";
    const hasInput = Number(ctx.lastInputTokens) >= 0;
    const compactThreshold = Number(ctx.compactThresholdTokens || 0);
    const compactPct = hasInput && ctx.compactPercent !== null && ctx.compactPercent !== undefined
      ? Number(ctx.compactPercent) : 0;
    const barColor = compactPct >= 95 ? "var(--red)" : compactPct >= 75 ? "var(--accent)" : "var(--cyan)";

    const modelWin = ctx.modelWindowTokens ? Number(ctx.modelWindowTokens) : 0;
    const modelWinPct = hasInput && ctx.modelWindowPercent !== null && ctx.modelWindowPercent !== undefined
      ? Number(ctx.modelWindowPercent) : 0;

    let modelWinBar = "";
    if (modelWin > 0) {
      modelWinBar = `
        <div class="context-bar-block">
          <div class="context-bar-row">
            <span>模型总上下文窗口上限 (<code>context_window_tokens</code>)</span>
            <span>${hasInput ? fmtInt(ctx.lastInputTokens) : "0"} / ${fmtInt(modelWin)} tokens (${modelWinPct}%)</span>
          </div>
          <div class="progress-track">
            <div class="progress-seg" style="width:${Math.min(100, Math.max(0, modelWinPct))}%;background:${modelWinPct >= 90 ? "var(--red)" : "var(--green)"}"></div>
          </div>
        </div>
      `;
    }

    return `
      <div class="context-card">
        <div class="context-header">
          <div class="context-title">
            <span>${event ? "上下文窗口与事件用量" : "上下文窗口与会话记忆详情"}</span>
            <span class="muted-note">(${esc(ctx.tokenSource || "—")})</span>
          </div>
          <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
            ${ctx.willFoldBeforeNextTurn ? `<span class="badge badge-warn">下轮提问前将折叠旧轮次</span>` : ""}
            ${hasInput && compactPct >= 100 && Number(ctx.pendingTurns) > 0 ? `<span class="badge badge-warn">已达自动压缩水位</span>` : ""}
            ${ctx.model ? `<code>${esc(ctx.model)}</code>` : ""}
          </div>
        </div>

        <div class="context-bar-block">
          <div class="context-bar-row">
            <span>当前上下文输入：${hasInput
              ? `<strong>${fmtInt(ctx.lastInputTokens)}</strong> tokens${ctx.inputEstimated ? " (估算)" : ""}${ctx.lastCachedTokens > 0 ? ` · 缓存命中 ${fmtInt(ctx.lastCachedTokens)}` : ""}`
              : "尚无主模型输入计数"}</span>
            <span>自动摘要压缩阈值：${fmtInt(compactThreshold)} tokens${hasInput && ctx.compactPercent !== null
              ? ` (${compactPct}% · 距压缩余量 ${fmtInt(ctx.remainingBeforeCompact)})`
              : ""}</span>
          </div>
          <div class="progress-track">
            <div class="progress-seg" style="width:${hasInput ? Math.min(100, Math.max(1, compactPct)) : 0}%;background:${barColor}"></div>
          </div>
        </div>

        ${modelWinBar}

        <div class="context-grid">
          <div class="context-item">
            ${event ? `<div class="context-item-label">事件上下文</div>
              <div class="context-item-value">每轮独立处理</div>
              <div class="context-item-sub">不会自动带入之前的通知和回复</div>` : `
            <div class="context-item-label">携带原始轮次 / 记忆窗口</div>
            <div class="context-item-value">${fmtInt(ctx.carriedRawTurns)} / ${fmtInt(ctx.historyTurnsLimit)} 轮</div>
            <div class="context-item-sub">总计 ${fmtInt(ctx.totalTurns)} 轮 · 已摘要 ${fmtInt(ctx.summarizedTurns)} · 未摘要 ${fmtInt(ctx.pendingTurns)}</div>
            `}
          </div>
          <div class="context-item">
            <div class="context-item-label">模型窗口与单轮配额</div>
            <div class="context-item-value">${modelWin > 0 ? `${fmtInt(modelWin)} tokens` : "未配置模型总窗口"}</div>
            <div class="context-item-sub">最大输出 ${ctx.maxOutputTokens > 0 ? fmtInt(ctx.maxOutputTokens) : "不限"} · 工具上限 ${ctx.maxToolCalls > 0 ? `${fmtInt(ctx.maxToolCalls)} 次` : "不限"}</div>
          </div>
          <div class="context-item">
            <div class="context-item-label">最近主请求输入 / 输出</div>
            <div class="context-item-value">${hasInput ? `${fmtInt(ctx.lastInputTokens)} / ${fmtInt(ctx.lastOutputTokens)}` : "—"}</div>
            <div class="context-item-sub">${hasInput ? `Prompt 缓存读取 ${fmtInt(ctx.lastCachedTokens)} tokens` : "等待产生首次主模型请求"}</div>
          </div>
          <div class="context-item">
            <div class="context-item-label">本会话累计消耗</div>
            <div class="context-item-value">${fmtUsd(ctx.sessionCostUsd)}</div>
            <div class="context-item-sub">${fmtInt(ctx.sessionRequests)} 次请求 · 入 ${fmtInt(ctx.sessionInputTokens)} / 出 ${fmtInt(ctx.sessionOutputTokens)}</div>
          </div>
        </div>
      </div>
    `;
  }

  function renderMsgBodyHtml(text, keyPrefix) {
    if (text.length <= MSG_PREVIEW_LIMIT) {
      return `<div class="msg-body">${esc(text)}</div>`;
    }
    putBoundedMap(state.longTexts, keyPrefix, text, 300);
    return `<div class="msg-body" id="msg-${esc(keyPrefix)}">${esc(text.slice(0, MSG_PREVIEW_LIMIT))}…</div>
      <button type="button" class="btn btn-ghost btn-xs msg-expand-btn" data-expand-msg="${esc(keyPrefix)}">展开完整内容（共 ${fmtInt(text.length)} 字符）</button>`;
  }

  function buildTraceBodyHtml(chatId, turnId, mCalls, tCalls, showContext = false, timings = []) {
    const traceBoxId = turnId > 0 ? `turn-trace-${turnId}` : `turn-trace-unattached-${chatId}`;
    const calls = [
      ...mCalls.map((call) => ({ model: true, call })),
      ...tCalls.map((call, index) => ({ model: false, call, index }))
    ].sort((a, b) => Number(a.call.createdAt || 0) - Number(b.call.createdAt || 0));
    return `
      ${renderTimings(timings)}
      <p class="muted-note">调用记录按完成时间排列；0 ms 可能表示不足 1 ms 或未单独计时。</p>
      ${tCalls.length > 0 ? `
        <div class="trace-toolbar">
          <span class="muted-note">点击任意工具行展开查看请求 JSON 参数与返回结果</span>
          <button type="button" class="btn btn-ghost btn-xs" data-toggle-all-cards="#${traceBoxId}" data-chat-id="${chatId}" data-turn-id="${turnId}">全部展开 / 收起请求与返回</button>
        </div>
      ` : ""}
      <div id="${traceBoxId}" class="trace-list" data-chat-id="${chatId}" data-turn-id="${turnId}">
        ${calls.map(({ model, call: m, index }) => model ? `<div class="trace-row">
          <span><span class="muted-note" title="请求结束时间">${esc(fmtStepTime(m.createdAt))}</span> · ${renderSourceBadge(m.source)} <code>${esc(m.model)}</code></span>
          <span>${statusBadge(m.status)} · 入 ${fmtInt(m.inputTokens)} (缓 ${fmtInt(m.cachedInputTokens)}) / 出 ${fmtInt(m.outputTokens)} (推 ${fmtInt(m.reasoningTokens)}) · ${fmtInt(m.durationMs)}ms · ${m.priced ? fmtUsd(m.costUsd) : "未计价"}</span>
        </div>` : renderToolCallCard(m, { showContext, index })).join("")}
      </div>
    `;
  }

  function computeTurnFingerprint(t, turnNumber, defaultOpenTrace) {
    const mCalls = t.modelCalls || [];
    const tCalls = t.toolCalls || [];
    const lastTc = tCalls.length > 0 ? tCalls[tCalls.length - 1] : null;
    const lastMc = mCalls.length > 0 ? mCalls[mCalls.length - 1] : null;
    return [
      turnNumber,
      t.status || "",
      t.model || "",
      t.finishedAt || 0,
      (t.prompt || "").length,
      (t.answer || "").length,
      mCalls.length,
      lastMc ? `${lastMc.id}:${lastMc.outputTokens}:${lastMc.status}` : "",
      tCalls.length,
      lastTc ? `${lastTc.id}:${lastTc.status}:${lastTc.durationMs}` : "",
      (t.timings || []).map((s) => `${s.id}:${s.status}:${s.durationMs}`).join(","),
      defaultOpenTrace ? "1" : "0"
    ].join("|");
  }

  function renderTurnCardHtml(chatId, t, turnNumber, defaultOpenTrace) {
    const mCalls = t.modelCalls || [];
    const tCalls = t.toolCalls || [];
    const timings = t.timings || [];
    const turnCost = mCalls.reduce((s, m) => s + (m.priced ? Number(m.costUsd || 0) : 0), 0);
    const durText = t.createdAt > 0 && t.finishedAt >= t.createdAt
      ? `${((t.finishedAt - t.createdAt) / 1000).toFixed(1)}s` : "";

    const skillBadges = [];
    tCalls.forEach((tc) => {
      if (tc.tool === "load_skill" || tc.tool === "create_skill"
          || tc.tool === "update_skill" || tc.tool === "delete_skill") {
        const resolved = resolveToolCallData(tc);
        const parsed = safeParseJson(resolved.arguments);
        const sName = parsed && parsed.name ? parsed.name : "";
        const prefix = tc.tool === "load_skill" ? "使用技能"
          : tc.tool === "create_skill" ? "创建技能"
          : tc.tool === "update_skill" ? "修改技能"
          : "删除技能";
        skillBadges.push(`<span class="badge badge-purple">${esc(prefix + (sName ? ": " + sName : ""))}</span>`);
      }
    });

    let traceHtml = "";
    if (mCalls.length > 0 || tCalls.length > 0 || timings.length > 0) {
      const traceKey = `trace-${t.id}`;
      putBoundedMap(state.turnTraces, traceKey, { chatId, turnId: t.id, mCalls, tCalls, timings, showContext: false }, 1200);
      const isOpen = state.openTraceKeys.has(traceKey)
        ? true
        : state.closedTraceKeys.has(traceKey)
        ? false
        : Boolean(defaultOpenTrace && (tCalls.length > 0 || timings.length > 0));
      traceHtml = `
        <details class="trace-details" data-card-key="${esc(traceKey)}" data-trace-key="${esc(traceKey)}"${isOpen ? " open" : ""}>
          <summary>本轮调用轨迹：${mCalls.length} 次模型请求 · ${tCalls.length} 次工具调用 · 预估 ${fmtUsd(turnCost)}${timingSummary(timings)}</summary>
          <div class="trace-body-slot">${isOpen ? buildTraceBodyHtml(chatId, t.id, mCalls, tCalls, false, timings) : ""}</div>
        </details>
      `;
    }

    const promptText = String(t.prompt || "").trim();
    const event = state.selectedChatDetail?.chat.owner === "kiko:events";
    const eventContent = event && KikoAdmin.eventPrompt(promptText);
    const answerText = String(t.answer || "").trim() || (t.status === "running" ? "（正在执行中…）" : "（无文本回复）");
    const fp = computeTurnFingerprint(t, turnNumber, defaultOpenTrace);

    return `
      <div class="turn-card" id="turn-card-${t.id}" data-turn-id="${t.id}" data-turn-fp="${esc(fp)}">
        <div class="turn-meta">
          <span><strong>第 ${turnNumber} 轮</strong> (Turn #${t.id}) · ${esc(fmtTime(t.createdAt))}${durText ? ` · 耗时 ${durText}` : ""}</span>
          <span style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
            ${skillBadges.join("")}
            ${t.model ? `<code>${esc(t.model)}</code>` : ""}
            ${statusBadge(t.status)}
          </span>
        </div>
        <div class="msg-block msg-user">
          <div class="msg-label">${event ? (t.status === "skipped" ? "未发送的通知" : "世界事件通知") : "玩家提问"}</div>
          ${eventContent || renderMsgBodyHtml(promptText, `turn-${t.id}-u`)}
        </div>
        <div class="msg-block msg-assistant">
          <div class="msg-label">${event ? "麦泽处理记录 · 仅内部可见" : "麦泽回复"}</div>
          ${renderMsgBodyHtml(answerText, `turn-${t.id}-a`)}
        </div>
        ${event ? KikoAdmin.eventSpeech(tCalls) : ""}
        ${traceHtml}
      </div>
    `;
  }

  function buildOlderTurnsBarHtml() {
    if (!(state.olderTurnsCount > 0)) return "";
    const loadedCount = state.loadedTurns.length;
    const startNo = state.firstTurnIndex + 1;
    const endNo = state.firstTurnIndex + loadedCount;
    const step1 = Math.min(CHAT_TURNS_PAGE_SIZE, state.olderTurnsCount);
    const step2 = Math.min(200, state.olderTurnsCount);
    return `
      <div class="older-turns-bar">
        <span class="muted-note">当前展示第 ${fmtInt(startNo)}–${fmtInt(endNo)} 轮，更早还有 <strong>${fmtInt(state.olderTurnsCount)}</strong> 轮历史问答未展开</span>
        <div style="display:flex;gap:8px;flex-wrap:wrap;">
          <button type="button" class="btn btn-secondary btn-xs" data-load-older="${step1}"${state.loadingOlderTurns ? " disabled" : ""}>
            ${state.loadingOlderTurns ? "正在加载…" : `加载更早 ${fmtInt(step1)} 轮`}
          </button>
          ${state.olderTurnsCount > CHAT_TURNS_PAGE_SIZE ? `
            <button type="button" class="btn btn-ghost btn-xs" data-load-older="${step2}"${state.loadingOlderTurns ? " disabled" : ""}>
              加载更早 ${fmtInt(step2)} 轮
            </button>
          ` : ""}
        </div>
      </div>
    `;
  }

  function updateOlderTurnsBar() {
    const box = $("older-turns-box");
    if (box) setBoxHtmlIfChanged(box, buildOlderTurnsBarHtml(), false);
  }

  /**
   * 渲染对话详情面板；自动刷新且同一对话已挂载时采用增量指纹比对，避免重置历史轮次 DOM。
   */
  function renderChatDetail(detail, isAuto = false) {
    const c = detail.chat;
    const event = c.owner === "kiko:events";
    const note = detail.note;
    const sys = detail.systemPrompt;
    const ctx = detail.contextWindow;
    const incomingTurns = detail.turns || [];
    const pane = $("chat-detail-pane");

    let canPatchInPlace = isAuto && state.renderedChatId === c.id && Boolean($("chat-turns-list"));

    if (canPatchInPlace && state.loadedTurns.length > 0 && incomingTurns.length > 0) {
      const minIncomingId = incomingTurns[0].id;
      const incomingFirstIdx = Number(detail.firstTurnIndex || 0);
      const preservedOlder = state.loadedTurns.filter((t) => t.id < minIncomingId);
      if (preservedOlder.length > 0 && state.firstTurnIndex + preservedOlder.length === incomingFirstIdx) {
        state.loadedTurns = [...preservedOlder, ...incomingTurns];
      } else {
        if (preservedOlder.length > 0) {
          canPatchInPlace = false;
        }
        state.loadedTurns = incomingTurns;
        state.firstTurnIndex = incomingFirstIdx;
        state.olderTurnsCount = Number(detail.olderTurnsCount || 0);
        state.oldestTurnId = Number(detail.oldestTurnId || 0);
      }
    } else {
      state.loadedTurns = incomingTurns;
      state.firstTurnIndex = Number(detail.firstTurnIndex || 0);
      state.olderTurnsCount = Number(detail.olderTurnsCount || 0);
      state.oldestTurnId = Number(detail.oldestTurnId || 0);
    }

    const headerHtml = `
      <div class="detail-header">
        <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap;">
          <h3>对话 #${c.id} · ${esc(c.ownerName)}</h3>
          <div>
            ${event ? '<button type="button" class="btn btn-secondary btn-xs" data-event-back>返回世界事件</button>' : ""}
            ${c.active ? `<span class="badge badge-ok">${event ? "事件会话" : "玩家当前选中会话"}</span>` : `<span class="badge badge-neutral">历史归档会话</span>`}
            ${c.model ? `<span class="badge badge-info">${esc(c.model)}</span>` : ""}
          </div>
        </div>
        <div class="muted-note">
          ${event ? "事件来源" : "玩家标识"} <code>${esc(c.owner)}</code> · 共 ${fmtInt(c.turnCount)} 轮对话 · 创建: ${esc(fmtTime(c.createdAt))} · 最近更新: ${esc(fmtTime(c.updatedAt))}
        </div>
      </div>
    `;

    const ctxHtml = renderContextWindowCard(ctx, event);

    let sysHtml = "";
    if (sys && sys.text) {
      const sysTrimmed = String(sys.text).trim();
      const skillsTrimmed = sys.enabledSkills ? String(sys.enabledSkills).trim() : "";
      const builtinCnt = Number(sys.builtinSkillsCount || 0);
      const customCnt = Number(sys.customSkillsCount || 0);
      const scopedCnt = Number(sys.scopedSkillsCount || 0);
      const totalSkillCnt = builtinCnt + customCnt || (skillsTrimmed ? skillsTrimmed.split("\n").filter(Boolean).length : 0);
      const skillSummaryLabel = totalSkillCnt > 0
        ? `对本会话启用 ${totalSkillCnt} 项技能（内置 ${builtinCnt} · 自定义 ${customCnt}${scopedCnt > 0 ? ` · 含用户专属 ${scopedCnt}` : ""}）`
        : "当前无已启用技能";
      sysHtml = `
        <details id="chat-sys-prompt" class="sys-box"${state.sysPromptOpen ? " open" : ""}>
          <summary>系统提示词与可用技能目录（生效模型: <code>${esc(sys.model || "默认")}</code> · ${fmtInt(sysTrimmed.length)} 字符 · ${skillSummaryLabel} · 点击展开/收起）</summary>
          <div class="sys-section-label">${event ? "事件" : "主对话"}系统提示词（System Prompt）</div>
          ${event ? `<p class="muted-note">${sys.permissionKnown ? "按当前查看范围最后一轮的发言权限重建。" : "旧记录没有保存发言权限，以下按默认权限展示。"}</p>` : ""}
          <div class="sys-text">${esc(sysTrimmed)}</div>
          ${skillsTrimmed
            ? `<div class="sys-section-label">已启用技能检索目录（注入至 load_skill 工具定义，供模型发现并按需读取步骤）</div><div class="sys-text">${esc(skillsTrimmed)}</div>`
            : `<div class="sys-section-label">当前没有启用的技能（load_skill 工具未挂载）</div>`}
        </details>
      `;
    }

    let noteHtml = "";
    if (note && note.text) {
      const noteKey = `note-${c.id}`;
      const noteOpen = !state.closedTraceKeys.has(noteKey);
      noteHtml = `
        <details class="note-box" data-card-key="${noteKey}" data-trace-key="${noteKey}"${noteOpen ? " open" : ""}>
          <summary>上下文压缩摘要笔记（已归纳至轮次 ID #${note.throughTurn}${note.updatedAt > 0 ? ` · 更新于 ${esc(fmtTime(note.updatedAt))}` : ""}）</summary>
          <div class="note-text">${esc(String(note.text).trim())}</div>
        </details>
      `;
    }

    const extraM = detail.unattachedModelCalls || [];
    const extraT = detail.unattachedToolCalls || [];
    const extraTimings = detail.unattachedTimings || [];
    let unattachedHtml = "";
    if (extraM.length > 0 || extraT.length > 0 || extraTimings.length > 0) {
      const unKey = `trace-unattached-${c.id}`;
      putBoundedMap(state.turnTraces, unKey, { chatId: c.id, turnId: 0, mCalls: extraM, tCalls: extraT, timings: extraTimings, showContext: true }, 1200);
      const unOpen = state.openTraceKeys.has(unKey);
      unattachedHtml = `
        <details class="trace-details" data-card-key="${unKey}" data-trace-key="${unKey}"${unOpen ? " open" : ""}>
          <summary>会话级独立调用（手动压缩 / 忙时分流等，共 ${extraM.length} 次模型 · ${extraT.length} 次工具）${timingSummary(extraTimings)}</summary>
          <div class="trace-body-slot">${unOpen ? buildTraceBodyHtml(c.id, 0, extraM, extraT, true, extraTimings) : ""}</div>
        </details>
      `;
    }

    const turns = state.loadedTurns;
    if (!canPatchInPlace) {
      const turnsContent = turns.length === 0
        ? `<div class="empty-state" id="chat-empty-turns">该对话尚未产生问答记录。</div>`
        : turns.map((t, idx) => {
            const defaultOpen = idx === turns.length - 1 || t.status === "running";
            return renderTurnCardHtml(c.id, t, state.firstTurnIndex + idx + 1, defaultOpen);
          }).join("");

      pane.innerHTML = `
        <div id="chat-detail-header-box">${headerHtml}</div>
        <div id="chat-context-card-box">${ctxHtml}</div>
        <div id="chat-sys-prompt-box">${sysHtml}</div>
        <div id="chat-note-box">${noteHtml}</div>
        <div id="older-turns-box">${buildOlderTurnsBarHtml()}</div>
        <div id="chat-turns-list">${turnsContent}</div>
        ${state.focusTurn ? '<div class="event-nav"><button type="button" class="btn btn-secondary btn-sm" data-event-back>返回事件历史</button><button type="button" class="btn btn-ghost btn-sm" data-event-latest>查看最新对话</button></div>' : ""}
        <div id="chat-unattached-box">${unattachedHtml}</div>
      `;
      $("chat-detail-header-box").dataset.renderedSig = headerHtml;
      $("chat-context-card-box").dataset.renderedSig = ctxHtml;
      $("chat-sys-prompt-box").dataset.renderedSig = sysHtml;
      $("chat-note-box").dataset.renderedSig = noteHtml;
      $("older-turns-box").dataset.renderedSig = buildOlderTurnsBarHtml();
      $("chat-unattached-box").dataset.renderedSig = unattachedHtml;
      state.renderedChatId = c.id;
      pane.scrollTop = 0;
      return true;
    }

    // 自动刷新期间按区块与轮次指纹增量修补，未发生变化的旧轮次 DOM 原地保留
    let allApplied = true;
    if (!setBoxHtmlIfChanged($("chat-detail-header-box"), headerHtml, true)) allApplied = false;
    if (!setBoxHtmlIfChanged($("chat-context-card-box"), ctxHtml, true)) allApplied = false;
    if (!setBoxHtmlIfChanged($("chat-sys-prompt-box"), sysHtml, true)) allApplied = false;
    if (!setBoxHtmlIfChanged($("chat-note-box"), noteHtml, true)) allApplied = false;
    if (!setBoxHtmlIfChanged($("older-turns-box"), buildOlderTurnsBarHtml(), true)) allApplied = false;
    if (!setBoxHtmlIfChanged($("chat-unattached-box"), unattachedHtml, true)) allApplied = false;

    const turnsListEl = $("chat-turns-list");
    if (turns.length === 0) {
      if (!$("chat-empty-turns")) {
        turnsListEl.innerHTML = `<div class="empty-state" id="chat-empty-turns">该对话尚未产生问答记录。</div>`;
      }
      return allApplied;
    }
    const emptyEl = $("chat-empty-turns");
    if (emptyEl) emptyEl.remove();

    turns.forEach((t, idx) => {
      const turnNo = state.firstTurnIndex + idx + 1;
      const defaultOpen = idx === turns.length - 1 || t.status === "running";
      const fp = computeTurnFingerprint(t, turnNo, defaultOpen);
      const existing = document.getElementById(`turn-card-${t.id}`);
      if (!existing) {
        turnsListEl.insertAdjacentHTML("beforeend", renderTurnCardHtml(c.id, t, turnNo, defaultOpen));
      } else if (existing.dataset.turnFp !== fp) {
        if (hasSelectionInside(existing)) {
          allApplied = false;
        } else {
          existing.outerHTML = renderTurnCardHtml(c.id, t, turnNo, defaultOpen);
        }
      }
    });
    return allApplied;
  }

  Object.assign(KikoAdmin, {
    loadChats,
    renderChatsList,
    loadChatDetail,
    loadOlderChatTurns,
    renderContextWindowCard,
    renderMsgBodyHtml,
    buildTraceBodyHtml,
    computeTurnFingerprint,
    renderTurnCardHtml,
    buildOlderTurnsBarHtml,
    updateOlderTurnsBar,
    renderChatDetail
  });
})();
