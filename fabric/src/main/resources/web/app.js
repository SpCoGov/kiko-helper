/* 麦泽 Kiko 管理后台生命周期控制、自动刷新调度、全局事件委托与启动入口 */
(() => {
  "use strict";

  const KikoAdmin = window.KikoAdmin;
  const {
    state, loadingPanels, $, putBoundedMap, showToast, filterQuery, api, syncViewportLock,
    populateToolCardIo, loadFilteredToolCalls, renderToolsTab,
    loadChats, loadChatDetail, loadOlderChatTurns, buildTraceBodyHtml,
    renderTopbar, syncModelSelect, renderOverview, renderTimelineChart,
    loadQuota, loadStorage, loadSkills, parseScopeTokens,
    buildKnownUserChipsHtml, renderSkillCreateBox, renderSkillsCatalogList
  } = KikoAdmin;

  function stopAutoRefresh() {
    if (state.refreshTimer) {
      clearInterval(state.refreshTimer);
      state.refreshTimer = null;
    }
  }

  function showLogin(errMsg = "") {
    state.authenticated = false;
    KikoAdmin.resetConfig();
    KikoAdmin.resetEvents();
    KikoAdmin.resetAgent();
    syncViewportLock();
    stopAutoRefresh();
    $("app-view").classList.add("hidden");
    $("login-view").classList.remove("hidden");
    const errEl = $("login-error");
    if (errMsg) {
      errEl.textContent = errMsg;
      errEl.classList.remove("hidden");
    } else {
      errEl.classList.add("hidden");
    }
  }

  function showApp() {
    state.authenticated = true;
    syncViewportLock();
    $("login-view").classList.add("hidden");
    $("app-view").classList.remove("hidden");
    syncAutoRefresh();
    refreshActiveData();
  }

  function syncAutoRefresh() {
    stopAutoRefresh();
    if (state.authenticated && $("auto-refresh").checked) {
      state.refreshTimer = setInterval(() => {
        if (document.hidden) return;
        if (state.activeTab === "overview" || state.activeTab === "tools") {
          loadDashboard(true);
          if (state.activeTab === "tools" && state.toolFilter) loadFilteredToolCalls(true);
        } else if (state.activeTab === "chats") {
          loadChats(false, true);
          if (state.selectedChatId > 0) loadChatDetail(state.selectedChatId, true);
        } else if (state.activeTab === "agent") {
          KikoAdmin.loadAgent(true);
        } else if (state.activeTab === "events") {
          KikoAdmin.loadEvents(true);
        } else if (state.activeTab === "skills") {
          loadSkills(true);
        } else if (state.activeTab === "config") {
          KikoAdmin.syncConfig();
        }
      }, 5000);
    }
  }

  async function loadDashboard(isAuto = false) {
    if (isAuto && loadingPanels.has("dashboard")) return;
    const seq = ++state.reqSeq.dashboard;
    loadingPanels.add("dashboard");
    try {
      const data = await api("/api/dashboard" + filterQuery());
      if (seq !== state.reqSeq.dashboard) return;
      state.dashboard = data;
      renderTopbar(data);
      syncModelSelect(data.knownModels || []);
      renderOverview(data, isAuto);
      renderToolsTab(data, isAuto);
    } catch (e) {
      if (e.message !== "unauthorized") console.error(e);
    } finally {
      if (seq === state.reqSeq.dashboard) loadingPanels.delete("dashboard");
    }
  }

  async function refreshActiveData(manual = false, resetChatOffset = false) {
    state.filteredToolCalls = null;
    if (resetChatOffset) state.chatsPage.offset = 0;
    await loadDashboard(false);
    if (state.activeTab === "config") {
      if (state.authenticated) await KikoAdmin.loadConfig(manual);
      return;
    }
    if (state.activeTab === "chats") {
      await loadChats(resetChatOffset, false);
      if (state.selectedChatId > 0) await loadChatDetail(state.selectedChatId, false, resetChatOffset ? 0 : state.focusTurn);
    } else if (state.activeTab === "agent") {
      await KikoAdmin.loadAgent();
    } else if (state.activeTab === "events") {
      await KikoAdmin.loadEvents(false, resetChatOffset);
    } else if (state.activeTab === "skills") {
      await loadSkills(false);
    } else if (state.activeTab === "quota") {
      await loadQuota(false);
    } else if (state.activeTab === "storage") {
      await loadStorage(manual);
    }
    if (manual) showToast("数据已刷新");
  }

  function switchTab(tab, focusTurn = 0) {
    state.activeTab = tab;
    syncViewportLock();
    document.querySelectorAll("#nav-tabs button").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.tab === tab);
    });
    document.querySelector(".filter-bar").classList.toggle("hidden", tab === "config" || tab === "agent");
    ["overview", "chats", "agent", "events", "tools", "skills", "quota", "storage", "config"].forEach((name) => {
      $("tab-" + name).classList.toggle("hidden", name !== tab);
    });
    if (tab === "chats") {
      loadChats(false);
      if (state.selectedChatId > 0) loadChatDetail(state.selectedChatId, false, focusTurn);
    } else if (tab === "agent") {
      KikoAdmin.loadAgent();
    } else if (tab === "events") {
      KikoAdmin.loadEvents();
    } else if (tab === "tools" && state.toolFilter) {
      loadFilteredToolCalls();
    } else if (tab === "skills") {
      loadSkills();
    } else if (tab === "quota") {
      loadQuota(false);
    } else if (tab === "storage") {
      loadStorage(false);
    } else if (tab === "config") {
      KikoAdmin.loadConfig();
    }
  }

  /**
   * 绑定全部顶层表单、筛选器及全局委托交互事件。
   */
  function bindEvents() {
    $("login-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const token = $("login-token").value.trim();
      if (!token) return;
      $("login-submit").disabled = true;
      try {
        await api("/api/auth/login", { method: "POST", body: JSON.stringify({ token }) });
        $("login-token").value = "";
        showApp();
      } catch (err) {
        showLogin(err.message);
      } finally {
        $("login-submit").disabled = false;
      }
    });

    $("btn-logout").addEventListener("click", async () => {
      try {
        await api("/api/auth/logout", { method: "POST", body: "{}" });
      } catch (_) {}
      showLogin();
    });

    $("btn-refresh").addEventListener("click", () => refreshActiveData(true));
    $("auto-refresh").addEventListener("change", () => syncAutoRefresh());

    $("nav-tabs").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-tab]");
      if (btn) switchTab(btn.dataset.tab);
    });

    $("time-presets").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-range]");
      if (!btn) return;
      state.timeRange = btn.dataset.range;
      document.querySelectorAll("#time-presets button").forEach((b) => b.classList.toggle("active", b === btn));
      $("custom-time-box").classList.toggle("hidden", state.timeRange !== "custom");
      if (state.timeRange !== "custom") refreshActiveData(false, true);
    });

    $("btn-apply-custom").addEventListener("click", () => {
      const rawFrom = $("filter-from").value;
      const rawTo = $("filter-to").value;
      let f = rawFrom ? new Date(rawFrom).getTime() : 0;
      let t = rawTo ? new Date(rawTo).getTime() : 0;
      if (Number.isFinite(t) && t > 0 && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(rawTo)) {
        t += 59_999;
      }
      f = Number.isFinite(f) ? f : 0;
      t = Number.isFinite(t) ? t : 0;
      if (f > 0 && t > 0 && f > t) {
        const tmp = f;
        f = t;
        t = tmp;
      }
      state.customFrom = f;
      state.customTo = t;
      refreshActiveData(false, true);
    });

    $("filter-model").addEventListener("change", (e) => {
      state.model = e.target.value;
      $("btn-reset-model").classList.toggle("hidden", !state.model);
      refreshActiveData(false, true);
    });

    $("btn-reset-model").addEventListener("click", () => {
      state.model = "";
      $("filter-model").value = "";
      $("btn-reset-model").classList.add("hidden");
      refreshActiveData(false, true);
    });

    $("chart-metric-switch").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-metric]");
      if (!btn) return;
      state.chartMetric = btn.dataset.metric;
      document.querySelectorAll("#chart-metric-switch button").forEach((b) => b.classList.toggle("active", b === btn));
      if (state.dashboard) renderTimelineChart(state.dashboard.timeline || { buckets: [] });
    });

    $("btn-search-chats").addEventListener("click", () => {
      state.selectedChatId = 0;
      loadChats(true);
    });
    $("chat-keyword-filter").addEventListener("keydown", (e) => {
      if (e.key === "Enter") {
        state.selectedChatId = 0;
        loadChats(true);
      }
    });
    $("chat-owner-filter").addEventListener("keydown", (e) => {
      if (e.key === "Enter") {
        state.selectedChatId = 0;
        loadChats(true);
      }
    });

    $("chats-prev").addEventListener("click", () => {
      state.chatsPage.offset = Math.max(0, state.chatsPage.offset - state.chatsPage.limit);
      loadChats(false);
    });
    $("chats-next").addEventListener("click", () => {
      state.chatsPage.offset += state.chatsPage.limit;
      loadChats(false);
    });

    $("chats-list").addEventListener("click", (e) => {
      const item = e.target.closest(".chat-item[data-chat-id]");
      if (item) loadChatDetail(Number(item.dataset.chatId));
    });

    $("btn-refresh-quota").addEventListener("click", () => loadQuota(true));
    $("btn-refresh-storage").addEventListener("click", () => loadStorage(true));

    $("filter-tool-name").addEventListener("change", (e) => {
      state.toolFilter = e.target.value;
      $("btn-reset-tool-filter").classList.toggle("hidden", !state.toolFilter);
      loadFilteredToolCalls();
    });

    $("btn-reset-tool-filter").addEventListener("click", () => {
      state.toolFilter = "";
      $("filter-tool-name").value = "";
      $("btn-reset-tool-filter").classList.add("hidden");
      loadFilteredToolCalls();
    });

    $("skill-search-input").addEventListener("input", (e) => {
      state.skillSearch = e.target.value;
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
    });

    $("skill-status-filter").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-skill-status]");
      if (!btn) return;
      state.skillStatusFilter = btn.dataset.skillStatus;
      document.querySelectorAll("#skill-status-filter button").forEach((b) => b.classList.toggle("active", b === btn));
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
    });

    $("btn-new-skill").addEventListener("click", () => {
      state.creatingSkill = !state.creatingSkill;
      if (state.creatingSkill) {
        state.editingSkillName = "";
        state.scopingSkillName = "";
      }
      renderSkillCreateBox();
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
    });

    $("btn-reload-skills").addEventListener("click", async () => {
      const btn = $("btn-reload-skills");
      btn.disabled = true;
      try {
        await api("/api/skills/manage", { method: "POST", body: JSON.stringify({ action: "reload", name: "" }) });
        showToast("已重新加载技能目录");
        await loadSkills();
      } catch (err) {
        showToast(err.message);
      } finally {
        btn.disabled = false;
      }
    });

    window.addEventListener("resize", () => {
      if (state.dashboard && state.activeTab === "overview") {
        renderTimelineChart(state.dashboard.timeline || { buckets: [] });
      }
    });

    document.addEventListener("toggle", (e) => {
      const el = e.target;
      if (!(el instanceof HTMLDetailsElement)) return;
      if (el.id === "chat-sys-prompt") {
        state.sysPromptOpen = el.open;
        return;
      }
      const traceKey = el.dataset.traceKey;
      if (traceKey) {
        if (el.open) {
          state.openTraceKeys.add(traceKey);
          state.closedTraceKeys.delete(traceKey);
          const slot = el.querySelector(":scope > .trace-body-slot");
          if (slot && !slot.firstElementChild) {
            const meta = state.turnTraces.get(traceKey);
            if (meta) {
              slot.innerHTML = buildTraceBodyHtml(meta.chatId, meta.turnId, meta.mCalls, meta.tCalls, meta.showContext, meta.timings);
            }
          }
        } else {
          state.openTraceKeys.delete(traceKey);
          state.closedTraceKeys.add(traceKey);
        }
        return;
      }
      if (el.classList.contains("tool-call-card")) {
        const key = el.dataset.cardKey;
        if (key) {
          if (el.open) {
            state.openToolKeys.add(key);
            populateToolCardIo(el);
          } else {
            state.openToolKeys.delete(key);
          }
        }
      }
    }, true);

    document.body.addEventListener("input", (e) => {
      const target = e.target;
      if (target && target.id) {
        const chipsEl = document.getElementById(`${target.id}-chips`);
        if (chipsEl) {
          chipsEl.innerHTML = buildKnownUserChipsHtml(target.id, target.value);
        }
      }
      const scopeBox = target.closest?.(".skill-editor-box[data-skill-scope-draft]");
      if (scopeBox) {
        const sName = scopeBox.dataset.skillScopeDraft;
        if (sName && state.scopingSkillName === sName) {
          state.scopingSkillDraft = {
            name: sName,
            scope: document.getElementById(`only-skill-scope-${sName}`)?.value ?? ""
          };
        }
        return;
      }
      const box = target.closest?.(".skill-editor-box[data-skill-draft]");
      if (!box) return;
      const name = box.dataset.skillDraft;
      if (!name || state.editingSkillName !== name) return;
      state.editingSkillDraft = {
        name,
        desc: document.getElementById(`edit-skill-desc-${name}`)?.value ?? "",
        scope: document.getElementById(`edit-skill-scope-${name}`)?.value ?? "",
        body: document.getElementById(`edit-skill-body-${name}`)?.value ?? ""
      };
    });

    document.body.addEventListener("click", handleDelegatedClick);
  }

  async function handleDelegatedClick(e) {
    const loadOlderBtn = e.target.closest("button[data-load-older]");
    if (loadOlderBtn) {
      await loadOlderChatTurns(Number(loadOlderBtn.dataset.loadOlder));
      return;
    }

    const expandMsgBtn = e.target.closest("button[data-expand-msg]");
    if (expandMsgBtn) {
      const key = expandMsgBtn.dataset.expandMsg;
      const full = state.longTexts.get(key);
      const prev = expandMsgBtn.previousElementSibling;
      const target = (prev && prev.classList.contains("msg-body")) ? prev : document.getElementById("msg-" + key);
      if (target && full !== undefined) {
        target.textContent = full;
        expandMsgBtn.remove();
      }
      return;
    }

    const expandPreBtn = e.target.closest("button[data-expand-pre]");
    if (expandPreBtn) {
      const key = expandPreBtn.dataset.expandPre;
      const full = state.longTexts.get(key);
      const target = expandPreBtn.closest(".tool-io-box")?.querySelector(".tool-io-pre")
        || document.getElementById("pre-" + key);
      if (target && full !== undefined) {
        target.textContent = full;
        expandPreBtn.remove();
      }
      return;
    }

    const toggleAllBtn = e.target.closest("button[data-toggle-all-cards]");
    if (toggleAllBtn) {
      const selector = toggleAllBtn.dataset.toggleAllCards;
      const container = document.querySelector(selector);
      if (container) {
        const cards = Array.from(container.querySelectorAll("details.tool-call-card"));
        const shouldOpen = cards.some((d) => !d.open);
        if (shouldOpen) {
          const chatId = Number(toggleAllBtn.dataset.chatId || container.dataset.chatId || 0);
          const hasTurnAttr = toggleAllBtn.dataset.turnId !== undefined || container.dataset.turnId !== undefined;
          const turnId = Number(toggleAllBtn.dataset.turnId ?? container.dataset.turnId ?? 0);
          const needsBatchFetch = chatId > 0 && hasTurnAttr && cards.some((d) => {
            const raw = state.toolRecords.get(d.dataset.cardKey);
            return raw && raw.ioDeferred && raw.id > 0 && !state.toolIoCache.has(raw.id);
          });
          if (needsBatchFetch) {
            toggleAllBtn.disabled = true;
            try {
              const res = await api(`/api/tools/io?chatId=${encodeURIComponent(chatId)}&turnId=${encodeURIComponent(turnId)}`);
              (res.items || []).forEach((item) => {
                putBoundedMap(state.toolIoCache, Number(item.id), {
                  arguments: item.arguments || "",
                  output: item.output || ""
                }, 600);
              });
            } catch (err) {
              if (err.message !== "unauthorized") showToast(err.message);
            } finally {
              toggleAllBtn.disabled = false;
            }
          }
        }
        const liveContainer = document.querySelector(selector);
        const liveCards = liveContainer ? Array.from(liveContainer.querySelectorAll("details.tool-call-card")) : cards;
        liveCards.forEach((d) => {
          const wasOpen = d.open;
          d.open = shouldOpen;
          if (shouldOpen && wasOpen) populateToolCardIo(d);
        });
      }
      return;
    }

    const pickTool = e.target.closest("button[data-pick-tool]");
    if (pickTool) {
      state.toolFilter = pickTool.dataset.pickTool;
      const sel = $("filter-tool-name");
      if (sel) sel.value = state.toolFilter;
      $("btn-reset-tool-filter").classList.toggle("hidden", !state.toolFilter);
      await loadFilteredToolCalls();
      const box = $("recent-tool-calls-box");
      if (box) box.scrollIntoView({ behavior: "smooth", block: "nearest" });
      return;
    }

    const jumpSkill = e.target.closest("button[data-jump-skill-chats]");
    if (jumpSkill) {
      $("chat-owner-filter").value = "";
      $("chat-keyword-filter").value = jumpSkill.dataset.jumpSkillChats || "";
      state.chatsPage.offset = 0;
      state.selectedChatId = 0;
      switchTab("chats");
      return;
    }

    const toggleUserChip = e.target.closest("button[data-toggle-scope-user]");
    if (toggleUserChip) {
      const inputId = toggleUserChip.dataset.scopeInput || "";
      const val = toggleUserChip.dataset.toggleScopeUser || "";
      const inputEl = document.getElementById(inputId);
      if (inputEl && val) {
        const tokens = parseScopeTokens(inputEl.value);
        const idx = tokens.findIndex((t) => t.toLowerCase() === val.toLowerCase());
        if (idx >= 0) tokens.splice(idx, 1);
        else tokens.push(val);
        inputEl.value = tokens.join(", ");
        inputEl.dispatchEvent(new Event("input", { bubbles: true }));
      }
      return;
    }

    const clearScopeBtn = e.target.closest("button[data-clear-scope-input]");
    if (clearScopeBtn) {
      const inputEl = document.getElementById(clearScopeBtn.dataset.clearScopeInput || "");
      if (inputEl) {
        inputEl.value = "";
        inputEl.dispatchEvent(new Event("input", { bubbles: true }));
      }
      return;
    }

    const scopeOnlyBtn = e.target.closest("button[data-skill-scope-only]");
    if (scopeOnlyBtn) {
      state.scopingSkillName = scopeOnlyBtn.dataset.skillScopeOnly || "";
      state.scopingSkillDraft = null;
      state.editingSkillName = "";
      state.editingSkillDraft = null;
      state.creatingSkill = false;
      renderSkillCreateBox();
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
      return;
    }

    const cancelScopeBtn = e.target.closest("button[data-skill-cancel-scope]");
    if (cancelScopeBtn) {
      state.scopingSkillName = "";
      state.scopingSkillDraft = null;
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
      return;
    }

    const saveScopeBtn = e.target.closest("button[data-skill-save-scope]");
    if (saveScopeBtn) {
      const name = saveScopeBtn.dataset.skillSaveScope || "";
      const allowedUsers = parseScopeTokens(document.getElementById(`only-skill-scope-${name}`)?.value || "");
      saveScopeBtn.disabled = true;
      try {
        await api("/api/skills/manage", { method: "POST", body: JSON.stringify({ action: "scope", name, allowedUsers }) });
        state.scopingSkillName = "";
        state.scopingSkillDraft = null;
        showToast(allowedUsers.length > 0 ? `已将 ${name} 限定为 ${allowedUsers.join("、")}` : `已将 ${name} 恢复为全部用户可用`);
        await loadSkills();
      } catch (err) {
        showToast(err.message);
      } finally {
        saveScopeBtn.disabled = false;
      }
      return;
    }

    const editSkillBtn = e.target.closest("button[data-skill-edit]");
    if (editSkillBtn) {
      state.editingSkillName = editSkillBtn.dataset.skillEdit || "";
      state.editingSkillDraft = null;
      state.scopingSkillName = "";
      state.scopingSkillDraft = null;
      state.creatingSkill = false;
      renderSkillCreateBox();
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
      return;
    }

    const cancelEditBtn = e.target.closest("button[data-skill-cancel-edit]");
    if (cancelEditBtn) {
      state.editingSkillName = "";
      state.editingSkillDraft = null;
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
      return;
    }

    const cancelCreateBtn = e.target.closest("button[data-skill-cancel-create]");
    if (cancelCreateBtn) {
      state.creatingSkill = false;
      renderSkillCreateBox();
      if (state.skillsData) renderSkillsCatalogList(state.skillsData.catalog || []);
      return;
    }

    const saveCreateBtn = e.target.closest("button[data-skill-save-create]");
    if (saveCreateBtn) {
      const name = ($("new-skill-name")?.value || "").trim();
      const description = ($("new-skill-desc")?.value || "").trim();
      const allowedUsers = parseScopeTokens($("new-skill-scope")?.value || "");
      const instructions = ($("new-skill-body")?.value || "").trim();
      saveCreateBtn.disabled = true;
      try {
        await api("/api/skills/manage", {
          method: "POST",
          body: JSON.stringify({ action: "create", name, description, instructions, allowedUsers })
        });
        state.creatingSkill = false;
        renderSkillCreateBox();
        showToast(`已创建技能 ${name}`);
        await loadSkills();
      } catch (err) {
        showToast(err.message);
      } finally {
        saveCreateBtn.disabled = false;
      }
      return;
    }

    const saveUpdateBtn = e.target.closest("button[data-skill-save-update]");
    if (saveUpdateBtn) {
      const name = saveUpdateBtn.dataset.skillSaveUpdate || "";
      const description = (document.getElementById(`edit-skill-desc-${name}`)?.value || "").trim();
      const allowedUsers = parseScopeTokens(document.getElementById(`edit-skill-scope-${name}`)?.value || "");
      const instructions = (document.getElementById(`edit-skill-body-${name}`)?.value || "").trim();
      saveUpdateBtn.disabled = true;
      try {
        await api("/api/skills/manage", {
          method: "POST",
          body: JSON.stringify({ action: "update", name, description, instructions, allowedUsers })
        });
        state.editingSkillName = "";
        state.editingSkillDraft = null;
        showToast(`已保存技能 ${name} 的修改`);
        await loadSkills();
      } catch (err) {
        showToast(err.message);
      } finally {
        saveUpdateBtn.disabled = false;
      }
      return;
    }

    const skillManageBtn = e.target.closest("button[data-skill-manage]");
    if (skillManageBtn) {
      const action = skillManageBtn.dataset.skillManage;
      const name = skillManageBtn.dataset.skillName || "";
      if (action === "delete") {
        const isOverridden = skillManageBtn.dataset.skillOverridden === "1";
        const confirmText = isOverridden
          ? `确定要移除技能「${name}」的服内自定义覆盖并恢复内置版本吗？`
          : `确定要永久删除自定义技能「${name}」吗？此操作不可撤销。`;
        if (!window.confirm(confirmText)) return;
        if (state.editingSkillName === name) {
          state.editingSkillName = "";
          state.editingSkillDraft = null;
        }
        if (state.scopingSkillName === name) {
          state.scopingSkillName = "";
          state.scopingSkillDraft = null;
        }
      }
      skillManageBtn.disabled = true;
      try {
        await api("/api/skills/manage", { method: "POST", body: JSON.stringify({ action, name }) });
        showToast(
          action === "delete" ? `已删除技能 ${name}` : action === "disable" ? `已停用技能 ${name}` : `已启用技能 ${name}`
        );
        await loadSkills();
      } catch (err) {
        showToast(err.message);
      } finally {
        skillManageBtn.disabled = false;
      }
      return;
    }

    const cancelBtn = e.target.closest("button[data-cancel-owner]");
    if (cancelBtn) {
      const owner = cancelBtn.dataset.cancelOwner;
      const name = cancelBtn.dataset.cancelName || owner;
      if (!window.confirm(`确定要取消玩家「${name}」当前正在运行的任务并清空其待办队列吗？`)) return;
      cancelBtn.disabled = true;
      try {
        const res = await api("/api/jobs/cancel", { method: "POST", body: JSON.stringify({ owner }) });
        showToast(res.cancelled ? `已取消 ${name} 的任务` : `${name} 的任务已结束`);
        await loadDashboard();
      } catch (err) {
        showToast(err.message);
      } finally {
        cancelBtn.disabled = false;
      }
      return;
    }

    const pickModel = e.target.closest("button[data-pick-model]");
    if (pickModel) {
      state.model = pickModel.dataset.pickModel;
      $("filter-model").value = state.model;
      $("btn-reset-model").classList.toggle("hidden", !state.model);
      refreshActiveData(false, true);
      return;
    }

    const jumpOwner = e.target.closest("button[data-jump-owner]");
    if (jumpOwner) {
      $("chat-owner-filter").value = jumpOwner.dataset.jumpOwner;
      $("chat-keyword-filter").value = "";
      state.chatsPage.offset = 0;
      state.selectedChatId = 0;
      switchTab("chats");
      return;
    }

    const openChat = e.target.closest("button[data-open-chat]");
    if (openChat) {
      const chatId = Number(openChat.dataset.openChat);
      switchTab("chats");
      await loadChatDetail(chatId);
    }
  }

  async function init() {
    bindEvents();
    try {
      const session = await api("/api/auth/session");
      if (session.authenticated) {
        showApp();
      } else {
        showLogin();
      }
    } catch (_) {
      showLogin();
    }
  }

  Object.assign(KikoAdmin, {
    showLogin,
    showApp,
    syncAutoRefresh,
    stopAutoRefresh,
    loadDashboard,
    refreshActiveData,
    switchTab,
    bindEvents,
    init
  });

  init();
})();
