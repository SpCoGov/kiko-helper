/* 麦泽管理面板 · 系统配置。按文件保存改动，不把凭据或草稿写入浏览器存储。 */
(() => {
  "use strict";
  const admin = window.KikoAdmin;
  const { $, esc, api, showToast, TOOL_LABELS } = admin;
  const box = $("cfg-fields");
  const state = $("cfg-state");
  let file = "service", snapshot = null, dirty = false, busy = false, polling = false, seq = 0;
  let profiles = [];
  const removed = [];
  const labels = new Map(Object.entries(TOOL_LABELS));
  const options = (entries, selected) => entries.map(([key, label]) =>
    `<option value="${esc(key)}"${String(selected) === String(key) ? " selected" : ""}>${esc(label)}</option>`).join("");
  const card = (title, sub, body) => `<div class="card"><div class="card-header"><div><h2>${esc(title)}</h2>
    ${sub ? `<p class="card-sub">${esc(sub)}</p>` : ""}</div></div>${body}</div>`;
  const grid = (html, extra = "") => `<div class="cfg-grid ${extra}">${html}</div>`;
  const button = (action, label, danger = false) => `<button type="button" class="btn btn-sm ${danger ? "btn-danger" : "btn-secondary"}" data-act="${action}">${esc(label)}</button>`;

  function setState(text = "") {
    state.dataset.dirty = String(dirty);
    state.textContent = text || (dirty ? "有未保存的改动" : "已同步");
    $("cfg-save").disabled = busy || !dirty || !snapshot;
    $("cfg-reload").disabled = busy;
    box.inert = busy;
    $("cfg-files").querySelectorAll("button").forEach(btn => {
      btn.disabled = busy;
      btn.classList.toggle("active", btn.dataset.file === file);
    });
  }
  function markDirty(field) {
    if (field) field.dataset.changed = "1";
    dirty = true;
    setState();
  }
  function displayError(text = "") {
    const el = $("cfg-error");
    el.textContent = text;
    el.classList.toggle("hidden", !text);
    if (text) el.scrollIntoView({block:"center"});
  }
  function resetConfig() {
    seq++;
    dirty = busy = false;
    snapshot = null;
    profiles = [];
    removed.length = 0;
    box.replaceChildren();
    displayError();
    setState("");
  }

  function field(values, key, label, type = "text", hint = "", attrs = "") {
    const value = values[key] ?? "";
    let control;
    if (Array.isArray(type)) {
      control = `<select data-kind="choice">${options(type, value)}</select>`;
    } else if (type === "list") {
      control = `<textarea rows="3" data-kind="list" spellcheck="false">${esc((values[key] || []).join("\n"))}</textarea>`;
    } else if (type === "secret") {
      control = `<input type="password" data-kind="secret" autocomplete="new-password" placeholder="${value ? "已设置，留空保留原值" : "尚未设置"}">`;
    } else {
      control = `<input type="${type}" data-kind="${type}" value="${esc(value)}" ${attrs} autocomplete="off" spellcheck="false">`;
    }
    return `<div class="cfg-field" data-key="${key}"><label class="cfg-field"><span>${esc(label)}</span>${control}
      ${hint ? `<small>${esc(hint)}</small>` : ""}</label>${type === "secret" && value
        ? '<label class="cfg-clear"><input type="checkbox" data-clear>清除已保存的密钥</label>' : ""}</div>`;
  }

  function toggle(values, key, label) {
    return `<label class="cfg-toggle" data-key="${key}"><input type="checkbox" data-kind="flag" ${values[key] ? "checked" : ""}>${esc(label)}</label>`;
  }

  function disabledList(values, key) {
    const chosen = new Set(values[key] || []);
    const ids = [...new Set([...chosen, ...labels.keys()])];
    return `<div data-key="${key}" data-list="tools">
      <details class="cfg-tools"><summary></summary>
      <input type="search" data-find aria-label="筛选工具" placeholder="搜索工具名称或 ID">
      <div class="cfg-list">${ids.map(id => `<label class="cfg-tool">
        <input type="checkbox" value="${esc(id)}" ${chosen.has(id) ? "checked" : ""}>
        <span>${esc(labels.get(id) || "自定义工具")}<small>${esc(id)}</small></span></label>`).join("")}</div>
      </details><div class="cfg-tags"></div></div>`;
  }
  const checkedIds = el => [...el.querySelectorAll('input[type="checkbox"]:checked')].map(c => c.value);
  function updateDisabledList(el) {
    const ids = checkedIds(el);
    el.querySelector("summary").textContent = ids.length ? `禁用工具 · 已选 ${ids.length} 项` : "禁用工具 · 全部开放";
    el.querySelector(".cfg-tags").innerHTML = ids.map(id => `<span>${esc(labels.get(id) || id)}</span>`).join("");
  }
  function eventFields(v) {
    return `<div class="cfg-grid">
        ${card("被攻击", "有实体对麦泽造成实际伤害时通知麦泽。",
          toggle(v,"event_attack","接收被攻击通知") + disabledList(v,"event_attack_disabled_tools"))}
        ${card("饥饿度", "低于阈值时通知一次，恢复到阈值或以上后可再次触发。",
          grid(field(v,"event_hunger","通知方式",[["below","低于阈值"],["any","每次下降"],["off","关闭"]]) +
          field(v,"event_hunger_threshold","饥饿值阈值","number","","min=1 max=20 required")) + disabledList(v,"event_hunger_disabled_tools"))}
      </div>`;
  }
  function renderService(v) {
    const spawn = [["x","X"],["y","Y"],["z","Z"],["yaw","水平朝向 yaw"],["pitch","俯仰角 pitch"]];
    return `<div class="cfg-scope">
      ${card("麦泽服务", "停用服务会取消当前任务。启用按需上线后，空闲时仍能接收消息和调度任务。",
        grid(toggle(v,"enabled","启用麦泽") + toggle(v,"task_only_online","仅在执行任务时上线")))}
      ${eventFields(v)}
      ${card("出生点", "麦泽下次上线或重生时使用。维度留空使用世界出生点。",
        grid(field(v,"dimension","维度 ID","text","",'placeholder="minecraft:overworld"') +
        spawn.map(([key,title]) => field(v,key,title,"number","","step=any")).join(""),"cfg-grid-3"))}
      ${card("网页管理面板","修改监听地址或端口后将自动重新监听。修改访问密钥会使现有登录失效。",
        toggle(v,"web_enabled","启用管理面板") + '<div class="cfg-foot"></div>' +
        grid(field(v,"web_host","监听地址","text","0.0.0.0 监听全部网卡，127.0.0.1 仅本机访问。","required") +
          field(v,"web_port","端口","number","","min=1 max=65535 required") +
          field(v,"web_admin_token","固定访问密钥","secret","16–256 个可见 ASCII 字符。清除后可使用 /kiko web 登录。"), "cfg-grid-3"))}
    </div>`;
  }

  function windowRow(name = "", count = "") {
    return `<div class="cfg-row"><input type="text" aria-label="模型 ID" placeholder="模型 ID" value="${esc(name)}">
      <input type="number" aria-label="上下文窗口" min="1" placeholder="Token 数" value="${esc(count)}">
      ${button("remove-window","移除")}</div>`;
  }

  function renderAiScope(v, index) {
    const protocols = [["","默认 · OpenAI"],["openai","OpenAI"],["anthropic","Anthropic"],["gemini","Gemini"]];
    const inherit = index ? "继承顶层" : "使用默认值";
    const bool = [["",inherit],["true","开启"],["false","关闭"]];
    const limits = [
      ["max_output_tokens","单次输出上限",0,2147483647,"0 为不限制，其余至少 16。"],
      ["max_tool_calls","工具调用上限",0,5000,"每项任务最多 5000 次，0 为不限制。"],
      ["max_workers","工作分身上限",0,16,"0 停用分身，最多 16 个。"],
      ["compact_threshold_tokens","压缩阈值",1,2147483647,"达到此 Token 数后压缩上下文。"],
      ["history_turns","携带历史轮数",0,50,"0 只使用当前消息，最多 50 轮。"],
      ["conversation_idle_minutes","对话空闲时间",1,2147483647,"超过指定分钟数后自动开启新对话。"]
    ];
    const subs = v.subagent_models || [];
    return `<div class="cfg-scope" data-index="${index}">
      ${card("供应商与认证", index ? "模型、密钥和接口地址使用本组设置。代理、搜索及任务参数可继承顶层。" : "启用供应商配置组时，顶层仍提供共享参数。",
        grid(field(v,"provider","接口协议",protocols) +
          field(v,"base_url","API 根地址","text","留空使用该协议的默认地址。",'placeholder="https://…/v1"') +
          field(v,"api_key","API 密钥","secret") +
          field(v,"proxy","HTTP 代理","text","填写 http://主机:端口，direct 表示直连。",`placeholder="${index ? "继承顶层" : "使用环境或系统代理"}"`) +
          field(v,"default_model","默认模型 ID") +
          field(v,"reasoning_effort","思考强度",[["","模型默认"], ...["none","minimal","low","medium","high","xhigh","max"].map(s=>[s,s])]) +
          field(v,"web_search","托管联网搜索",bool) + field(v,"mcw_wiki","Minecraft Wiki 查询",bool)))}
      ${card("模型与上下文","配置文件保存后，下一项任务自动读取。正在执行的任务保留原配置。",
        grid(field(v,"models","模型梯队","list","每行一个模型 ID，按能力从低到高排列。默认模型自动排首位。") +
          `<div class="cfg-field" data-key="subagent_models" data-list="agents"><span>并行调查子代理</span>
          ${[0,1].map(i=>`<input type="text" value="${esc(subs[i])}" aria-label="子代理 ${i+1}" placeholder="子代理 ${i+1} · 沿用主模型">`).join("")}</div>` +
          `<div class="cfg-field cfg-wide" data-key="context_window_tokens" data-list="windows">
          <span>模型上下文窗口</span><div class="cfg-windows">${Object.entries(v.context_window_tokens || {}).map(([name,size])=>windowRow(name,size)).join("")}</div>
          <div>${button("add-window","＋ 添加模型窗口")}</div></div>`))}
      ${card("任务参数",index ? "留空继承顶层设置。" : "留空恢复系统默认值。",
        grid(limits.map(([key,title,min,max,hint])=>field(v,key,title,"number", hint,`min="${min}" max="${max}" placeholder="${inherit}"`)).join(""),"cfg-grid-3"))}
      ${card("额度与计费","项目 ID 和管理员密钥均留空时，使用本地额度快照。",
        grid(field(v,"openai_project_id","OpenAI 项目 ID") + field(v,"openai_admin_key","OpenAI 管理员密钥","secret") +
          field(v,"quota_snapshot","额度快照路径","text","相对路径以服务端启动目录为准。"),"cfg-grid-3"))}
    </div>`;
  }

  function profileOptions(active, editing) {
    const choices = profiles.flatMap((p,i) => p.deleted ? [] : [[i, p.name || "顶层配置"]]);
    $("cfg-active").innerHTML = options(choices,active);
    $("cfg-edit").innerHTML = options(choices,editing);
    chooseScope();
  }
  function chooseScope() {
    const current = Number($("cfg-edit").value);
    box.querySelectorAll("[data-index]").forEach(el => el.classList.toggle("hidden",Number(el.dataset.index) !== current));
    $("cfg-remove-profile").disabled = current === 0;
    $("cfg-edit-note").textContent = $("cfg-active").value === $("cfg-edit").value
      ? "正在编辑当前选中的配置" : "正在编辑其他配置，保存不会自动切换到此组";
  }
  function render(data, editing) {
    snapshot = data;
    dirty = false;
    removed.length = 0;
    if (file === "service") {
      box.innerHTML = renderService(data.values);
      box.querySelectorAll("[data-list=tools]").forEach(updateDisabledList);
      syncServiceFields();
    } else {
      profiles = [{name:"",values:data.values}, ...data.profiles];
      const active = Math.max(0, profiles.findIndex(p=>p.name === data.activeProfile));
      box.innerHTML = card("供应商配置组","选择生效组和编辑对象。修改多个组后，可一次保存到同一文件。",
        grid(`<label class="cfg-field"><span>保存后启用</span><select id="cfg-active"></select></label>
          <label class="cfg-field"><span>正在编辑</span><select id="cfg-edit"></select><small id="cfg-edit-note"></small></label>`) +
        `<div class="cfg-row cfg-foot"><input id="cfg-group-name" placeholder="新配置组名称" aria-label="新配置组名称">
          ${button("create","添加配置组")}<button type="button" id="cfg-remove-profile" class="btn btn-danger btn-sm" data-act="delete">移除当前组</button></div>`)
        + profiles.map((p,i)=>renderAiScope(p.values,i)).join("");
      const match = profiles.findIndex(p=>p.name === editing);
      profileOptions(active, match < 0 ? active : match);
    }
    $("cfg-path").textContent = `config/kiko/${file}.toml`;
  }

  function syncServiceFields() {
    const custom = !!box.querySelector('[data-key="dimension"] input').value.trim();
    for (const key of ["x","y","z","yaw","pitch"]) {
      const input = box.querySelector(`[data-key="${key}"] input`);
      input.disabled = !custom;
      input.required = custom;
      if (custom && !input.value && (key==="yaw" || key==="pitch")) {
        input.value = "0";
        input.closest("[data-key]").dataset.changed = "1";
      }
    }
    syncThreshold(box);
  }
  function syncThreshold(container) {
    container.querySelector('[data-key="event_hunger_threshold"] input').disabled =
      container.querySelector('[data-key="event_hunger"] select').value !== "below";
  }

  function readChanges(container) {
    const result = Object.create(null);
    for (const field of container.querySelectorAll('[data-key][data-changed="1"]')) {
      const {key, list} = field.dataset;
      if (list === "tools") {
        result[key] = checkedIds(field);
      } else if (list === "agents") {
        const names = [...field.querySelectorAll("input")].map(el=>el.value.trim());
        while (names.length && !names.at(-1)) names.pop();
        result[key] = names;
      } else if (list === "windows") {
        const table = Object.create(null);
        for (const row of field.querySelectorAll(".cfg-windows .cfg-row")) {
          const [model,count] = row.querySelectorAll("input");
          const name = model.value.trim();
          if (!name && !count.value) continue;
          if (!name || !count.value || !count.checkValidity() || Object.hasOwn(table,name))
            throw new Error("每个上下文窗口需要唯一的模型 ID 和正整数 Token 数。");
          table[name] = Number(count.value);
        }
        result[key] = table;
      } else {
        const input = field.querySelector("[data-kind]");
        const value = input.value.trim();
        if (!input.checkValidity()) throw new Error("请检查「" + field.querySelector("span").textContent + "」的值和范围。");
        switch (input.dataset.kind) {
          case "secret":
            if (field.querySelector("[data-clear]")?.checked) result[key] = "";
            else if (value) result[key] = value;
            break;
          case "flag": result[key] = input.checked; break;
          case "number": result[key] = value ? Number(value) : null; break;
          case "list": result[key] = value.split(/\r?\n/).map(s=>s.trim()).filter(Boolean); break;
          case "choice":
            result[key] = value === "" ? null : value === "true" ? true : value === "false" ? false : value;
            break;
          default: result[key] = !value && ["base_url","proxy"].includes(key) ? null : value;
        }
      }
    }
    return result;
  }
  function collect() {
    if (file === "service") {
      const values = readChanges(box);
      if (values.dimension) {
        for (const key of ["x","y","z","yaw","pitch"]) {
          const input = box.querySelector(`[data-key="${key}"] input`);
          if (!input.checkValidity()) throw new Error("请填写完整的出生点坐标与朝向。");
          values[key] = Number(input.value);
        }
      }
      return {revision:snapshot.revision, values};
    }
    const body = {revision:snapshot.revision, activeProfile:profiles[Number($("cfg-active").value)].name,
      profiles:removed.map(name=>({name, remove:true}))};
    profiles.forEach((p,i)=>{
      if (p.deleted) return;
      const values = readChanges(box.querySelector(`[data-index="${i}"]`));
      if (!i) body.values = values;
      else if (p.created || Object.keys(values).length) body.profiles.push({name:p.name,values});
    });
    return body;
  }

  function discardOK() {
    return !dirty || window.confirm("当前文件还有未保存的改动。要放弃这些改动吗？");
  }
  async function syncConfig() {
    if (!snapshot || busy || polling) return;
    polling = true;
    const id = seq;
    try {
      const data = await api("/api/config/"+file);
      if (id !== seq || !snapshot || data.revision === snapshot.revision || admin.state.activeTab !== "config") return;
      if (dirty || box.contains(document.activeElement) || $("cfg-group-name")?.value) {
        setState("文件已更新，请重新读取");
        return;
      }
      const editing = file === "ai" ? profiles[Number($("cfg-edit").value)].name : "";
      render(data,editing);
      setState();
      admin.loadDashboard(true);
    } catch (e) {
      if (id === seq && e.message !== "unauthorized") setState("读取失败，请重试");
    } finally {
      polling = false;
    }
  }
  async function loadConfig(manual = false, next = file) {
    if (busy || (dirty && ((!manual && next === file) || !discardOK()))) return;
    const id = ++seq;
    file = next;
    snapshot = null;
    dirty = false;
    busy = true;
    box.replaceChildren();
    displayError();
    $("cfg-path").textContent = `config/kiko/${file}.toml`;
    setState("正在读取…");
    try {
      const data = await api("/api/config/"+file);
      if (id !== seq) return;
      render(data);
    } catch (e) {
      if (id === seq) displayError(e.message);
    } finally {
      if (id === seq) { busy = false; setState(snapshot ? "" : "读取失败"); }
    }
  }
  async function save() {
    if (busy || !dirty || !snapshot) return;
    const id = ++seq;
    displayError();
    try {
      const request = collect();
      const edits = request.values;
      const prior = snapshot.values;
      if (file === "service") {
        const alerts = [];
        if (prior.enabled && edits.enabled === false) alerts.push("麦泽将下线，正在进行的任务将被取消。");
        if (edits.web_enabled === false) alerts.push("网页面板将关闭，需在 service.toml 中将 web_enabled 改回 true 才能重新启用。");
        else if (["web_host","web_port","web_admin_token"].some(k=>k in edits && edits[k] !== prior[k]))
          alerts.push("面板访问设置将更新，需要重新登录。");
        if (alerts.length && !window.confirm(alerts.join("\n")+"\n确认保存吗？")) return;
      }
      busy = true;
      setState("正在保存…");
      const editing = file === "ai" ? profiles[Number($("cfg-edit").value)].name : "";
      const data = await api("/api/config/"+file,{method:"POST",body:JSON.stringify(request)});
      if (id !== seq) return;
      if (data.reauthenticate) {
        const v = data.values;
        const host = ["0.0.0.0","::","[::]"].includes(v.web_host) ? location.hostname : v.web_host;
        const display = host.includes(":") && !host.startsWith("[") ? "["+host+"]" : host;
        admin.showLogin(!v.web_enabled ? "设置已保存，网页面板已关闭。可在 service.toml 中重新启用。" :
          data.listenerChanged ? `已保存。面板正在切换监听地址，请稍后访问 ${display}:${v.web_port} 并重新登录。`
            : "访问密钥已更新，请重新登录。");
        return;
      }
      render(data,editing);
      showToast(file === "ai" ? "ai.toml 已保存，新任务将使用新配置" : "service.toml 已保存，设置已应用");
      admin.loadDashboard();
    } catch(e) {
      if (seq === id) displayError(e.message);
    } finally {
      if (id === seq) { busy = false; setState(); }
    }
  }

  $("cfg-files").addEventListener("click", e=>{
    const next = e.target.closest("[data-file]")?.dataset.file;
    if (next && next !== file) loadConfig(true,next);
  });
  $("cfg-reload").addEventListener("click",()=>loadConfig(true));
  $("cfg-save").addEventListener("click",save);
  function filterTools(el) {
    const term = el.value.trim().toLowerCase();
    el.closest("details").querySelectorAll(".cfg-tool").forEach(row=>
      row.classList.toggle("hidden",!row.textContent.toLowerCase().includes(term)));
  }
  box.addEventListener("input",e=>{
    const el = e.target;
    if (el.hasAttribute("data-find")) {
      filterTools(el);
      return;
    }
    const field = el.closest("[data-key]");
    if (!field) return;
    if (el.hasAttribute("data-clear")) {
      const input = field.querySelector("[data-kind=secret]");
      input.disabled = el.checked;
      if (el.checked) input.value = "";
    }
    if (field.dataset.list === "tools") updateDisabledList(field);
    if (file==="service" && ["dimension","event_hunger"].includes(field.dataset.key)) syncServiceFields();
    markDirty(field);
  });
  box.addEventListener("change",e=>{
    if (e.target.id === "cfg-edit") chooseScope();
    if (e.target.id === "cfg-active") { chooseScope(); markDirty(); }
  });
  box.addEventListener("click",e=>{
    const button = e.target.closest("[data-act]");
    if (!button) return;
    const action = button.dataset.act;
    const field = button.closest("[data-key]");
    if (action === "add-window") {
      field.querySelector(".cfg-windows").insertAdjacentHTML("beforeend",windowRow());
      field.querySelector(".cfg-row:last-child input").focus();
    } else if (action === "remove-window") {
      button.closest(".cfg-row").remove();
    } else if (action === "create") {
      const name = $("cfg-group-name").value.trim();
      if (!name || ["profiles","context_window_tokens"].includes(name) || profiles.some(p=>p.name===name)) {
        displayError("请填写尚未使用的配置组名称。");
        return;
      }
      const index = profiles.length;
      profiles.push({name,created:true});
      box.insertAdjacentHTML("beforeend",renderAiScope({}, index));
      $("cfg-group-name").value = "";
      profileOptions(Number($("cfg-active").value),index);
    } else if (action === "delete") {
      const i = Number($("cfg-edit").value);
      const p = profiles[i];
      if (!i || !window.confirm(`移除配置组「${p.name}」及该组密钥？保存后生效。`)) return;
      if (!p.created) removed.push(p.name);
      p.deleted = true;
      box.querySelector(`[data-index="${i}"]`).remove();
      const active = Number($("cfg-active").value);
      profileOptions(i === active ? 0 : active,0);
    }
    displayError();
    markDirty(field);
  });
  window.addEventListener("beforeunload",e=>{
    if (dirty) { e.preventDefault(); e.returnValue = ""; }
  });
  Object.assign(admin,{loadConfig,resetConfig,syncConfig,
    eventEditor: {eventFields, updateDisabledList, readChanges, filterTools, syncThreshold,
      serviceEditing: () => file === "service" && (busy || dirty)}});
})();
