/* 世界事件统计、订阅及共用对话页的事件内容。 */
(() => {
  "use strict";
  const admin = window.KikoAdmin;
  const { $, api, state, esc, filterQuery, safeParseJson, fmtTime, fmtShortTime, fmtInt, fmtUsd,
    statusBadge, setBoxHtmlIfChanged, showToast, eventEditor, TOOL_LABELS } = admin;
  const types = { attacked: "被攻击", hunger: "饥饿度", mixed: "混合通知" };
  const keys = Object.keys(types);
  const label = id => Object.hasOwn(TOOL_LABELS, id) ? TOOL_LABELS[id] : id;
  const cost = d => d.unpriced && d.requests === d.unpriced ? "未计价" :
    fmtUsd(d.costNanos / 1e9) + (d.unpriced ? " *" : "");
  const tokens = d => d.input + d.output;
  let report, offset = 0, kind = "", metric = "tokens", seq = 0, loading = false;
  const fields = $("event-fields");
  let revision = "", dirty = false, saving = false, configSeq = 0;

  function eventLine(e, full) {
    const time = e.occurred_at ? `<time>${esc(fmtTime(e.occurred_at))}</time>` : "";
    if (e.event === "hunger") {
      return `<div class="event-line"><span class="badge badge-info">饥饿度</span>
        <strong>${esc(e.previousFoodLevel ?? "?")} → ${esc(e.foodLevel ?? "?")}</strong>${time}</div>`;
    }
    const name = e.attacker_name || e.attacker_type || "未知攻击者";
    const extra = full ? `<div class="event-origin">${e.attacker_name ? esc(e.attacker_type) : ""}
      ${e.attacker_uuid ? " UUID " + esc(e.attacker_uuid) : ""}
      ${e.direct_entity_type && e.direct_entity_uuid !== e.attacker_uuid ? " · 直接命中 " + esc(e.direct_entity_type) : ""}</div>` : "";
    return `<div class="event-line"><span class="badge badge-err">被攻击</span><strong>${esc(name)}</strong>
      <span>伤害 ${esc(e.damage ?? "?")} · ${esc(e.damage_type || "未知类型")}</span>${time}${extra}</div>`;
  }

  function eventBrief(text) {
    const events = safeParseJson(text)?.events;
    if (!Array.isArray(events)) return "世界事件";
    const attacks = events.filter(e => e?.event === "attacked").length;
    const hunger = events.filter(e => e?.event === "hunger").length;
    return [attacks && `被攻击 ${attacks} 次`,hunger && `饥饿度下降 ${hunger} 次`].filter(Boolean).join(" · ") || "世界事件";
  }

  function eventPrompt(text) {
    const data = safeParseJson(text);
    if (!Array.isArray(data?.events)) return "";
    return data.events.filter(e => e && Object.hasOwn(types, e.event)).map(e => eventLine(e, true)).join("") +
      (data.omitted > 0 ? `<p class="muted-note">队列溢出，省略 ${fmtInt(data.omitted)} 次触发。</p>` : "") +
      `<details class="event-raw"><summary>原始通知</summary><pre>${esc(text)}</pre></details>`;
  }

  function eventSpeech(calls) {
    return calls.filter(c => c.tool === "send_public_chat" && c.status === "ok").map(c => {
      const message = safeParseJson(c.arguments)?.message;
      return `<div class="msg-block event-speech"><div class="msg-label">公屏发言 · 已提交</div>${esc(message || "可在工具调用轨迹中查看完整内容")}</div>`;
    }).join("");
  }

  function renderSummary(d, auto) {
    const cards = [
      ["事件触发", fmtInt(d.attacks + d.hunger + d.omitted),
        `被攻击 ${fmtInt(d.attacks)} · 饥饿度 ${fmtInt(d.hunger)} · 溢出 ${fmtInt(d.omitted)}`],
      ["通知轮数", fmtInt(d.notifications), `主动响应 ${fmtInt(d.responses)} 轮 · 公屏发言 ${fmtInt(d.messages)} 次 · 未发送 ${fmtInt(d.skipped)} 轮`],
      ["Token 用量", fmtInt(tokens(d)), `输入 ${fmtInt(d.input)}（缓存 ${fmtInt(d.cached)}） · 输出 ${fmtInt(d.output)}`],
      ["预估费用 (USD)", cost(d), `API 请求 ${fmtInt(d.requests)} 次 · 未计价 ${fmtInt(d.unpriced)} 次`]
    ];
    setBoxHtmlIfChanged($("event-kpis"), cards.map(([name, value, sub]) =>
      `<div class="kpi-card"><div class="kpi-label">${name}</div><div class="kpi-value">${value}</div><div class="kpi-sub">${sub}</div></div>`
    ).join(""), auto);
    const rows = keys.map(key => {
      const v = report.byType[key];
      return `<tr><td><span class="event-key ${key}"></span>${types[key]}</td>
        <td>${fmtInt(v?.notifications)}</td><td>${fmtInt(v?.responses)}</td><td>${fmtInt(v?.requests)}</td>
        <td>${fmtInt(v?.input)}</td><td>${fmtInt(v?.output)}</td><td>${v ? cost(v) : "—"}</td></tr>`;
    }).join("");
    setBoxHtmlIfChanged($("event-breakdown"), `<table><thead><tr><th>通知类型</th><th>通知轮数</th><th>主动响应</th>
      <th>API 请求</th><th>输入 Token</th><th>输出 Token</th><th>预估费用</th></tr></thead><tbody>${rows}</tbody></table>
      <p class="card-sub">主动响应按成功调用操作或发言工具的轮次统计。触发数来自已登记的通知和溢出计数。${d.unpriced ? " * 费用仅含已计价请求。" : ""}</p>`, auto);
  }

  function renderChart() {
    if (!report) return;
    const data = [];
    const times = Object.keys(report.timeline).map(Number).sort((a,b) => a-b);
    const stepMs = report.bucketMs;
    for (const ms of times) {
      const previous = data.at(-1)?.[0];
      if (previous != null && ms - previous > 2 * stepMs && ms - times[0] > 180 * stepMs) {
        data.push([previous + stepMs, {}, true]);
      } else if (previous != null) {
        for (let gap = previous + stepMs; gap < ms; gap += stepMs) data.push([gap, {}]);
      }
      data.push([ms,report.timeline[ms]]);
    }
    const value = d => !d ? 0 : metric === "cost" ? d.costNanos / 1e9 : metric === "requests" ? d.requests : tokens(d);
    const fmt = metric === "cost" ? fmtUsd : fmtInt;
    const peak = data.reduce((max, [,row]) => Math.max(max, keys.reduce((sum,k) => sum + value(row[k]), 0)),0);
    if (!peak) {
      setBoxHtmlIfChanged($("event-chart"), '<p class="empty-state">所选时段暂无可绘制的消耗数据。</p>');
      return;
    }
    const width = Math.max(520, $("event-chart").clientWidth, data.length * 42 + 90);
    const step = (width - 90) / data.length;
    const bar = Math.min(50, step * .65);
    const lines = [0, .5, 1].map(r => `<line x1="85" y1="${164-r*144}" x2="${width}" y2="${164-r*144}"/>
      <text x="78" y="${168-r*144}" text-anchor="end">${fmt(peak*r)}</text>`).join("");
    const bars = data.map(([ms,row,gap],i) => {
      const center = 85 + step*(i+.5);
      if (gap) return `<text x="${center}" y="150" text-anchor="middle">…</text>`;
      let y = 164;
      const parts = keys.map(k => {
        const amount = value(row[k]);
        if (!amount) return "";
        const height = amount/peak*144;
        y -= height;
        return `<rect class="${k}" x="${center-bar/2}" y="${y}" width="${bar}" height="${height}">
          <title>${fmtTime(+ms)} · ${types[k]} · ${fmt(amount)}</title></rect>`;
      }).join("");
      return parts + (i % Math.ceil(106/step) ? "" :
        `<text x="${Math.min(center,width-46)}" y="187" text-anchor="middle">${fmtShortTime(+ms,report.bucketMs)}</text>`);
    }).join("");
    setBoxHtmlIfChanged($("event-chart"), `<svg width="${width}" height="200" role="img" aria-label="各有事件时段的消耗">
      ${lines}${bars}</svg>`);
  }

  function historyRow(r) {
    const events = (r.events || []).filter(e => e && Object.hasOwn(types,e.event));
    const lines = events.map(e => eventLine(e, false));
    const actions = Object.entries(r.actions).map(([id,n]) =>
      `<span class="badge badge-ok">${esc(label(id))} × ${fmtInt(n)}</span>`).join("");
    return `<article class="event-row">
      <div class="event-info"><div class="event-tags">${statusBadge(r.status)}<span class="muted-note">
        ${r.status === "skipped" ? "登记" : "通知"}于 ${fmtTime(r.createdAt)} · 轮次 #${r.turn}</span>${actions}</div>
        ${lines.slice(0,2).join("")}
        ${lines.length > 2 ? `<details data-card-key="events-${r.turn}"><summary>另有 ${lines.length-2} 条事件</summary>${lines.slice(2).join("")}</details>` : ""}
        ${r.preview && r.status !== "running" ? `<div class="event-preview">${esc(r.preview)}</div>` : ""}
      </div>
      <div class="event-open"><span class="muted-note">${fmtInt(tokens(r.usage))} Token · ${cost(r.usage)}</span>
        <button type="button" class="btn btn-secondary btn-sm" data-event-chat="${r.chat}" data-turn="${r.turn}">查看对话</button></div>
    </article>`;
  }

  function renderHistory(auto) {
    const {history, matched, limit} = report;
    const html = history.map(historyRow).join("") || '<div class="empty-state">没有匹配的事件记录。</div>';
    const rows = $("event-rows");
    if (rows.dataset.renderedSig !== html && admin.setHtmlPreservingDetails(rows,html,auto)) rows.dataset.renderedSig = html;
    $("event-pages").textContent = `共 ${fmtInt(matched)} 轮 · 第 ${1+Math.floor(offset/limit)} / ${Math.max(1,Math.ceil(matched/limit))} 页`;
    $("event-prev").disabled = offset === 0;
    $("event-next").disabled = offset + limit >= matched;
  }

  function renderSettings(data) {
    const v = data.values;
    const hunger = v.event_hunger === "off" ? "已关闭" : v.event_hunger === "any" ? "每次下降" : "低于 " + v.event_hunger_threshold;
    const tag = (name, active, condition, disabled) => `<span class="badge ${active ? "badge-ok" : "badge-neutral"}">
      ${name} · ${esc(condition)} · ${disabled?.length ? "禁用 " + disabled.length + " 项工具" : "全部工具开放"}</span>`;
    setBoxHtmlIfChanged($("event-subscriptions"), tag("被攻击",v.event_attack,v.event_attack ? "已开启" : "已关闭",v.event_attack_disabled_tools)
      + tag("饥饿度",v.event_hunger !== "off",hunger,v.event_hunger_disabled_tools)
      + (v.enabled ? "" : '<span class="badge badge-warn">麦泽服务已关闭</span>'));
    if (revision === data.revision) return;
    if (dirty) {
      $("event-settings-state").textContent = "配置文件已更新。请重新读取后再编辑。";
      return;
    }
    revision = data.revision;
    fields.innerHTML = eventEditor.eventFields(v);
    fields.querySelectorAll('[data-list="tools"]').forEach(eventEditor.updateDisabledList);
    eventEditor.syncThreshold(fields);
    $("event-settings-state").textContent = "已同步 service.toml";
    $("event-save").disabled = true;
  }

  async function loadSettings() {
    if (saving) return;
    const id = ++configSeq;
    try {
      const data = await api("/api/config/service");
      if (id === configSeq) renderSettings(data);
    } catch (e) {
      if (id === configSeq) $("event-settings-state").textContent = e.message;
    }
  }

  fields.addEventListener("input", e => {
    if (e.target.hasAttribute("data-find")) return eventEditor.filterTools(e.target);
    const field = e.target.closest("[data-key]");
    if (!field) return;
    field.dataset.changed = "1";
    if (field.dataset.list === "tools") eventEditor.updateDisabledList(field);
    if (field.dataset.key === "event_hunger") eventEditor.syncThreshold(fields);
    dirty = true;
    $("event-settings-state").textContent = "有未保存的改动";
    $("event-save").disabled = false;
  });
  $("event-settings-toggle").addEventListener("click", () => {
    const hidden = $("event-settings").classList.toggle("hidden");
    $("event-settings-toggle").setAttribute("aria-expanded", String(!hidden));
    if (!hidden) loadSettings();
  });
  $("event-reload").addEventListener("click", () => {
    if (dirty && !confirm("重新读取将放弃本页未保存的订阅改动。继续吗？")) return;
    dirty = false;
    revision = "";
    $("event-save").disabled = true;
    loadSettings();
  });
  $("event-save").addEventListener("click", async () => {
    if (!dirty || !revision || saving) return;
    if (eventEditor.serviceEditing()) {
      showToast("请先在系统配置中处理 service.toml 的未保存改动。");
      return;
    }
    const id = ++configSeq;
    fields.inert = saving = $("event-save").disabled = $("event-reload").disabled = true;
    try {
      const values = eventEditor.readChanges(fields);
      const data = await api("/api/config/service", {method:"POST",body:JSON.stringify({revision,values})});
      if (id !== configSeq) return;
      dirty = false;
      revision = "";
      renderSettings(data);
      showToast("事件订阅已保存并应用");
    } catch (e) {
      if (id === configSeq) $("event-settings-state").textContent = e.message;
    } finally {
      if (id === configSeq) {
        fields.inert = saving = $("event-reload").disabled = false;
        $("event-save").disabled = !dirty;
      }
    }
  });
  window.addEventListener("beforeunload",e => {
    if (dirty) { e.preventDefault(); e.returnValue = ""; }
  });

  async function loadEvents(auto = false, reset = false) {
    if (auto && loading) return;
    if (reset) offset = 0;
    loading = true;
    const id = ++seq;
    loadSettings();
    try {
      const data = await api("/api/events" + filterQuery({kind,offset}));
      if (id !== seq) return;
      if (offset && offset >= data.matched) return loadEvents(false,true);
      report = data;
      $("event-error").classList.add("hidden");
      renderSummary(data.summary,auto);
      renderChart();
      renderHistory(auto);
    } catch (e) {
      if (id !== seq || e.message === "unauthorized") return;
      $("event-error").textContent = e.message;
      $("event-error").classList.remove("hidden");
    } finally {
      if (id === seq) loading = false;
    }
  }

  function resetEvents() {
    ++seq;
    ++configSeq;
    loading = dirty = saving = fields.inert = $("event-reload").disabled = false;
    revision = "";
    offset = 0;
    report = null;
    fields.replaceChildren();
    for (const id of ["event-kpis","event-chart","event-breakdown","event-rows","event-subscriptions"]) {
      $(id).replaceChildren();
      delete $(id).dataset.renderedSig;
    }
  }

  function scrollToEvent(target) {
    target.scrollIntoView({block:"start"});
    const gap = target.getBoundingClientRect().top - document.querySelector(".filter-bar").getBoundingClientRect().bottom;
    if (gap < 12) window.scrollBy(0, gap - 12);
  }

  function openChat(chatId = 0, turnId = 0) {
    $("chat-owner-filter").value = "kiko:events";
    $("chat-keyword-filter").value = "";
    state.chatsPage.offset = 0;
    state.selectedChatId = chatId;
    state.focusTurn = 0;
    admin.switchTab("chats",turnId);
  }

  $("event-chats").addEventListener("click",() => openChat());
  document.addEventListener("click", e => {
    const btn = e.target.closest("[data-event-chat]");
    if (btn) openChat(Number(btn.dataset.eventChat),Number(btn.dataset.turn));
  });
  $("chat-detail-pane").addEventListener("click", e => {
    if (e.target.closest("[data-event-back]")) {
      admin.switchTab("events");
      scrollToEvent($("event-history"));
    }
    if (e.target.closest("[data-event-latest]")) admin.loadChatDetail(state.selectedChatId);
  });
  for (const id of ["event-kinds","event-metrics"]) {
    $(id).addEventListener("click", e => {
      const btn = e.target.closest("button");
      if (!btn) return;
      $(id).querySelectorAll("button").forEach(b => b.classList.toggle("active",b === btn));
      if (id === "event-metrics") {
        metric = btn.dataset.value;
        renderChart();
      } else {
        kind = btn.dataset.value;
        loadEvents(false,true);
      }
    });
  }
  for (const [id,step] of [["event-prev",-1],["event-next",1]]) {
    $(id).addEventListener("click",() => {
      if (!report || loading) return;
      offset = Math.max(0,offset + step * report.limit);
      loadEvents();
      scrollToEvent($("event-history"));
    });
  }
  new ResizeObserver(() => {
    if (state.activeTab === "events") renderChart();
  }).observe($("event-chart"));
  Object.assign(admin,{loadEvents,resetEvents,eventPrompt,eventSpeech,eventBrief,scrollToEvent});
})();
