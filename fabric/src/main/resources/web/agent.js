/* 长期任务与记忆。以编号和版本提交更改，编辑时暂停自动刷新。 */
(() => {
  "use strict";
  const A = window.KikoAdmin;
  const { $, esc, api, fmtTime, showToast } = A;
  const dialog = $("agent-dialog");
  const flow=A.agentFlow;
  const states = { queued:"待执行",running:"执行中",waiting:"等待时间",waiting_user:"待回答",waiting_condition:"等待条件",blocked:"等待前置",
    waiting_children:"等待子任务",verifying:"等待验收",paused:"已暂停",review:"待核实",failed:"失败",completed:"已完成",cancelled:"已取消" };
  const cycles = {once:"单次",daily:"每天",weekdays:"周一至周五",weekly:"每周"};
  const modes = {single:"单选",multiple:"多选",text:"自由回答",confirm:"确认"};
  let view="tasks", zone="", clockOffset=0;
  const scopes = { user:"个人记忆",self:"Kiko 经验",world:"世界知识" };
  const verbs = { create:"新建任务",edit:"编辑任务",share:"管理协作",resume:"恢复执行",retry:"核实并恢复",complete:"验收完成",pause:"暂停",cancel:"取消任务",remember:"新增记忆",correct:"更正记忆",forget:"遗忘",confirm:"确认记忆" };
  let tasks = true, page = 1, selected = null, seq = 0, busy = false, filters = {}, lastSignature = "";
  Object.assign(verbs,{answer:"管理员代答",wake:"立即唤醒",reschedule:"调整唤醒时间",wait_for:"会话计时",ask_user:"提问",cycle:"本次完成"});
  Object.assign(verbs,{plan:"子任务计划",criteria:"验收与重试",condition:"设置等待条件",verify:"现场验收",wait_until:"等待现场条件",
    condition_met:"条件满足",clear_condition:"结束条件等待",timeout:"等待超时",failure:"任务受阻",auto_retry:"自动重试",
    children:"子任务汇总",replan:"重新规划",parent:"上级任务变更",goal_change:"更改前的目标与验收条件"});
  const request = (action, fields={}) => api("/api/agent",{ method:"POST", body:JSON.stringify({...fields,action}) });
  const options = (values, current="") => Object.entries(values).map(([k,v])=>`<option value="${esc(k)}"${k===String(current)?" selected":""}>${esc(v)}</option>`).join("");
  const time = ms => ms ? esc(fmtTime(ms)) : "—";
  const badge = item => {
    const key = tasks ? item.state : item.expires && item.expires<=Date.now()+clockOffset ? "expired" : item.confidence;
    const title = states[key] || {confirmed:"已确认",candidate:"待确认",expired:"已过期"}[key] || key;
    return `<span class="agent-badge" data-state="${esc(key)}">${esc(title)}</span>`;
  };
  const actionButton = (key, color="secondary") => `<button type="button" class="btn btn-${color} btn-sm" data-act="${key}">${verbs[key]}</button>`;
  const description = (label,value) => `<div class="agent-field"><span>${esc(label)}</span><div>${esc(value||"—")}</div></div>`;

  function questionCards(item) {
    if(!item.questions?.length)return "";
    return `<section class="agent-questions">${[...item.questions].sort((a,b)=>Number(b.state==="pending")-Number(a.state==="pending")).map(q=>{
      const open=q.state==="pending";
      return `<article class="agent-question" data-active="${open}">
        <div class="agent-bar"><small>问题 #${q.id} · ${modes[q.mode]} · ${time(q.created)}</small>
          ${open?`<button class="btn btn-primary btn-sm" data-act="answer" data-question="${q.id}">代答</button>`:""}</div>
        <strong>${esc(q.question)}</strong>
        ${q.options?.length?`<ol>${q.options.map((x,i)=>`<li>${esc(x)} ${q.recommended===i+1?"<em>推荐</em>":""}</li>`).join("")}</ol>`:""}
        ${q.reason?`<div class="agent-muted">${esc(q.reason)}</div>`:""}
        ${open?"":q.state==="cancelled"?"<small>已取消</small>":`<p>${q.answered_by===item.owner?"本人回答":"管理员代答"} · ${esc(q.answer)}</p><small>${esc(q.answered_by)} · ${q.scope==="remember"?"已选择长期记住":q.scope==="chat"?"本对话沿用":"仅本次"} · ${time(q.updated)}</small>`}
      </article>`;
    }).join("")}</section>`;
  }
  function wakeTime(ms) {
    try{return new Intl.DateTimeFormat("zh-CN",{timeZone:zone,year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",second:"2-digit",hourCycle:"h23"}).format(ms);}
    catch{return new Date(ms).toISOString();}
  }
  function details(item) {
    if(!item) return `<div class="agent-empty"><strong>${view==="questions"?"暂无匹配的问题":view==="timers"?"暂无定时任务或等待中的会话":tasks?"还没有匹配的任务":"还没有匹配的记忆"}</strong>${view==="questions"?"可切换到全部状态查看历史回答。":"可以调整筛选条件，或使用右上角的新增按钮。"}</div>`;
    const { id,version,name,owner,created,updated,history } = item;
    const actions = [];
    let body = "";
    if(tasks) {
      if(!item.retired && !["cancelled","completed"].includes(item.state)) {
        if(item.state!=="waiting_user"){
          if(["paused","review","failed"].includes(item.state)) actions.push(actionButton(item.checked?"retry":"resume","primary"));
          if(item.state==="waiting")actions.push(actionButton("wake","primary"),actionButton("reschedule"));
          if(item.state!=="paused") actions.push(actionButton("pause"));
          const waiting=item.state==="waiting_condition" || (item.state==="paused" && item.suspended_state==="waiting_condition");
          if(waiting && !item.checked)actions.push(actionButton("condition"),actionButton("clear_condition"));
          if(item.kind!=="chat" && item.state!=="verifying"){
            actions.push(actionButton("edit"),actionButton("share"));
            if(!item.checked){
              if(item.depth<4)actions.push(actionButton("plan"));
              actions.push(actionButton("criteria"));
              if(!waiting && !item.wake && !item.wake_tick && !item.replan_reason && (!item.children_remaining || item.state==="paused"))
                actions.push(actionButton("condition"));
              if(!item.children_remaining && !item.replan_reason){
                if(!item.held_by && ["queued","running","failed"].includes(item.state))
                  actions.push(actionButton(item.checks.length?"verify":"complete"));
              }
            }
          }
        }
        actions.push(actionButton("cancel","danger"));
      }
      const done=item.steps.filter(x=>x.done).length;
      body=questionCards(item);
      if(item.wake_tick)body+=`<div class="agent-wake"><small>${item.state==="paused"?"任务已暂停 · 原倒计时":"下次唤醒"} · 20 tick = 1 游戏秒</small><strong>${flow.gameTimer(item.wake_tick)}</strong><small>按服务器游戏进度刷新，世界暂停时停止计时。</small></div>`;
      else if(item.wake)body+=`<div class="agent-wake"><small>${item.state==="paused"?"已暂停 · 原唤醒时间":"下次唤醒"} · ${esc(zone)}</small><strong>${esc(wakeTime(item.wake))}</strong><span data-due="${item.wake}"></span></div>`;
      body+=description("目标与约束",item.goal)+description("验收条件",item.acceptance);
      if(item.reason) body+=`<p class="agent-note">${esc(item.reason)}</p>`;
      body+=flow.details(item,badge);
      if(item.steps.length) body+=`<div class="agent-bar"><b>执行计划</b><progress value="${done}" max="${item.steps.length}"></progress><span>${done} / ${item.steps.length}</span></div>
        <ol class="agent-steps">${item.steps.map(x=>`<li class="${x.done?"done":""}">${x.done?"✓":x.pos}　${esc(x.text)}</li>`).join("")}</ol>`;
      body+=description("最新进度",item.progress||"尚无执行回执")
        +description("任务设置",`优先级 ${item.priority} · ${["kiko:events","console"].includes(owner)?"独立执行":item.offline?"允许离线执行":"在线执行"}`)
        +description("执行周期", item.repeat_seconds ? `每次完成后等待 ${item.repeat_seconds} 游戏秒` : item.schedule!=="once"?`${cycles[item.schedule]} · 从 ${item.start_at.replace("T"," ")} 起 · ${item.zone}` : "单次任务")
        +description("关联对话",item.chats.map(c=>"#"+c.chat).join("、"))
        +description("协作者",item.collaborators.map(c=>c.actor+" · "+(c.role==="plan"?"计划":"控制")).join("，"));
      if(item.reservations.length)body+=description("物资预留",item.reservations.map(r=>`${r.resource} · ${r.item} × ${r.count} · ${fmtTime(r.expires)} 到期`).join("\n"));
    } else {
      if(item.confidence==="candidate")actions.push(actionButton("confirm","primary"));
      actions.push(actionButton("correct"), actionButton("forget","danger"));
      body=description("内容",item.content)+description("适用条件",item.context||"不限")
        +description("记忆范围",scopes[item.scope])+description("有效期",item.expires?fmtTime(item.expires):"长期");
    }
    const entries=history.map((h,i)=>{
      const label=tasks?(verbs[h.kind] || {claim:"领取步骤",checkpoint:"进度记录"}[h.kind] || h.kind):"版本 "+h.version;
      const meta = [h.actor, h.chat?"对话 #"+h.chat:"", h.turn?"轮次 #"+h.turn:"", h.task && !tasks?"任务 #"+h.task:""].filter(Boolean).join(" · ");
      return `<details class="agent-log"${i===0?" open":""}><summary>${esc(label)} <small>${time(h.created)}</small></summary>
        <div class="agent-muted">${esc(meta)}</div><p>${esc(tasks?h.detail:h.source)}</p>
        <pre>${esc(tasks?(states[h.result] || h.result || "尚未收到回执"):h.content)}</pre></details>`;
    }).join("");
    return `<div class="agent-bar">${badge(item)} <span class="agent-muted">#${id} · 版本 ${version}</span></div>
      <h2>${esc(tasks?item.title:item.topic)}</h2>
      <div class="agent-muted">${esc(name)}${owner!==name?" · "+esc(owner):""} · 建立于 ${time(created)} · 更新于 ${time(updated)}</div>
      <div class="agent-bar agent-actions">${actions.join("")}</div>
      ${body}
      <h3>${tasks?"执行记录":"来源与修订"} <small>最近 ${history.length} 条</small></h3>${entries}`;
  }
  function warn(message=""){
    $("agent-warning").textContent=message;
    $("agent-warning").classList.toggle("hidden",!message);
  }
  async function load(auto=false,id=selected?.id) {
    if(dialog.open || busy || (auto && document.activeElement?.closest("#agent-search")))return;
    const ticket=++seq;
    try {
      const list=await request(tasks?"tasks":"memories",{owner:"*",state:tasks?"":"all",view,...filters,page});
      if(ticket!==seq || dialog.open)return;
      if(list.server_time)clockOffset=list.server_time-Date.now();
      if(page>1 && !list.items.length) { page=Math.max(1,Math.ceil(list.total/20));return load(false,null); }
      id=tasks && id && view==="tasks"?id:list.items.find(x=>x.id===id)?.id || list.items[0]?.id;
      const item=id?await request(tasks?"task":"memory",{id}):null;
      if(ticket!==seq || dialog.open)return;
      warn();
      if(tasks){
        zone=list.zone;
        $("agent-pending").textContent=list.pending || "";
      }
      $("agent-status").textContent=tasks?list.scheduler+(view==="timers"?" · "+zone:""):"全员可查询 · 按归属管理";
      const signature=JSON.stringify([tasks,list.items,list.total,page,item],(key,value)=>key==="game_tick"?undefined:value);
      selected=item;
      const refreshGameTimers=()=>{
        if(!tasks)return;
        flow.refreshTimers($("agent-items"),list.game_tick);
        if(item)flow.refreshTimers($("agent-detail"),item.game_tick);
      };
      if(auto && signature===lastSignature){
        refreshGameTimers();
        return;
      }
      lastSignature=signature;
      $("agent-count").textContent=`共 ${list.total} 条 · 第 ${page} 页`;
      $("agent-prev").disabled=page===1;
      $("agent-next").disabled=page*20>=list.total;
      $("agent-items").innerHTML=list.items.map(x=>`<button type="button" class="agent-item" data-id="${x.id}" aria-pressed="${x.id===id}">
        <span class="agent-bar">${badge(x)}<small>#${x.id} · ${esc(tasks?x.name:scopes[x.scope])}</small></span>
        <strong>${tasks && x.parent?"↳ #"+x.parent+" · ":""}${esc(tasks?x.title:x.topic)}</strong>
        <span class="agent-snippet">${esc(tasks?(x.progress||x.goal):(x.name+" · "+x.content))}</span>
        <small>${tasks && x.wake_tick?flow.gameTimer(x.wake_tick):tasks && x.wake?"唤醒 · "+esc(wakeTime(x.wake)):time(x.updated)}</small></button>`).join("") || '<div class="agent-empty">暂无记录</div>';
      $("agent-detail").innerHTML=details(item);
      refreshGameTimers();
      countdown();
    } catch(e) { if(ticket===seq)warn(e.message); }
  }

  function countdown(){
    const node=$("agent-detail").querySelector("[data-due]");
    if(!node || selected?.state==="paused")return;
    const seconds=Math.ceil((Number(node.dataset.due)-Date.now()-clockOffset)/1000);
    const days=Math.floor(seconds/86400);
    node.textContent=seconds<=0?"已到时，等待调度":`剩余 ${days?days+" 天 ":""}${Math.floor(seconds/3600)%24} 时 ${Math.floor(seconds/60)%60} 分 ${seconds%60} 秒`;
  }
  setInterval(countdown,1000);

  function edit(key,questionId) {
    const fresh=key==="create" || key==="remember", item=fresh?{}:selected;
    if(!item || busy || dialog.open)return;
    seq++;
    const input=(title,name,value="",limit=120,required=true,multi=false)=>`<label>${title}
      ${multi?`<textarea class="text-input" name="${name}" maxlength="${limit}" ${required?"required":""}>${esc(value)}</textarea>`:
        `<input class="text-input" name="${name}" value="${esc(value)}" maxlength="${limit}" ${required?"required":""}>`}</label>`;
    const seconds=(title,value,name="seconds")=>`<label>${title}<input class="text-input" type="number" name="${name}" min="0" max="315360000" value="${value}" required></label>`;
    const dateInput=(label,value="")=>`<label>${label} · ${esc(zone)}<input class="text-input" name="start_at" type="datetime-local" step="1" value="${esc(value)}"></label>`;
    let fields="";
    if(key==="edit"||key==="create"){
      if(fresh)fields+=input("委托身份 · Kiko 为 kiko:events，玩家请填 UUID 或平台账号","owner","kiko:events",100);
      fields+=input("标题","title",item.title)+input("目标与约束","goal",item.goal,2000,true,true)
        +input("验收条件","acceptance",item.acceptance,500)
        +input("执行计划 · 每行一步","steps",item.steps?.map(s=>s.text).join("\n"),3000,false,true)
        +`<div class="agent-pair"><label>优先级<select class="select-input" name="priority">${options({"0":"低","1":"普通","2":"高","3":"紧急"},item.priority??1)}</select></label>
          ${seconds(item.wake_tick || item.wake || ["waiting","waiting_condition"].includes(item.suspended_state||item.state)
            ?"延迟（游戏秒） · 0 保留原等待":"延迟（游戏秒） · 0 为立即",0)}</div>
          <div class="agent-pair">${dateInput("指定启动时间",item.start_at)}
            <label>日历重复<select class="select-input" name="schedule">${options(cycles,item.schedule||"once")}</select></label></div>
          ${seconds("完成后重复间隔（游戏秒） · 0 表示单次，重复至少 60 游戏秒",item.repeat_seconds||0,"repeat_seconds")}
          <label class="agent-check"><input type="checkbox" name="offline" ${item.offline?"checked":""}>允许玩家离线后继续独立工作</label>
        <label class="agent-check"><input type="checkbox" name="paused" ${["paused","failed","review"].includes(item.state)?"checked":""}>保存为暂停状态</label>`;
      if(fresh)fields+=flow.fields("create",item);
      if(!fresh && item.checks?.length)fields+=`<label class="agent-note hidden" data-check-policy>
        目标或验收要求有变化，请核对下方的 ${item.checks.length} 条自动验收条件
        <select class="select-input" name="check_policy" disabled>
          <option value="">请选择处理方式</option>
          <option value="replace">使用修改后的条件</option>
          <option value="keep">已核对，继续使用原条件</option>
          <option value="clear">移除全部自动验收条件</option>
        </select></label>`;
      fields+=`<details class="flow-extra"><summary>自动验收与重试${item.checks?.length?" · "+item.checks.length+" 项":""}</summary>${flow.policy(item)}</details>`;
      if(!fresh)fields+='<p>修改目标或验收要求后会重新规划。请同步核对自动验收条件，已发生的操作不会回滚。</p>';
    } else if(key==="clear_condition"){
      fields="<p>系统会移除等待条件，继续前需要重新核实现场。已暂停的任务仍会保持暂停。</p>";
    } else if(["plan","criteria","condition","verify"].includes(key)){
      fields=flow.fields(key,item);
    } else if(key==="correct"||key==="remember"){
      if(fresh)fields+=`<label>记忆范围<select name="scope" class="select-input">${options(scopes,"self")}</select></label>`
        +input("个人记忆所属 UUID 或平台账号","owner","",100,false);
      fields+=input("主题","topic",item.topic,90)+input("内容","content",item.content,1200,true,true)
        +input("适用条件","context",item.context,160,false)+input("依据或备注","source","",400,false)
        +seconds("有效时间（现实秒） · 0 为长期",item.expires?Math.max(1,Math.ceil((item.expires-Date.now()-clockOffset)/1000)):0)
        +`<label class="agent-check"><input type="checkbox" name="candidate" ${item.confidence==="candidate"?"checked":""}>待确认，暂不自动召回</label>`;
      if(fresh)fields+='<label class="agent-check"><input type="checkbox" name="explicit">允许重新记录已遗忘的同一主题</label>';
    } else if(key==="reschedule"){
      fields=seconds("从现在起等待的游戏秒数",300)+dateInput("或指定本次唤醒时间")+"<small>只改下次唤醒，后续仍按原周期执行。</small>";
    } else if(key==="answer"){
      const q=item.questions.find(x=>x.id===questionId && x.state==="pending");
      if(!q)return;
      fields=`<strong>问题 #${q.id} · ${esc(q.question)}</strong><small>${esc(q.reason)}</small>`
        +q.options.map((v,i)=>`<label class="agent-check"><input type="${q.mode==="multiple"?"checkbox":"radio"}" name="choice" value="${i+1}">${esc(v)}${q.recommended===i+1?"（推荐）":""}</label>`).join("")
        +(q.mode==="confirm"?"":input(q.mode==="text"?"回答":"或自定义回答","answer","",1000,q.mode==="text",true))
        +"<small>会记录为管理员代答。所有问题答完后，系统将自动继续原任务。</small>";
    } else if(key==="share") {
      fields=input("协作者 UUID 或平台账号","member","",100)+`<label>权限<select class="select-input" name="role">${options({plan:"提交计划",control:"暂停、恢复和取消",none:"移除权限"})}</select></label>`;
    } else if(key==="forget"){
      fields="<p>会移除这条记忆及修订内容，阻止自动重新提取该主题。历史对话仍可查询。</p>";
    } else if(key==="confirm")fields=description("即将参与自动召回",item.content);
    else fields=(key==="cancel"?"<p>取消后无法恢复，已经完成的操作不会撤销。</p>":"")
      +input(key==="retry"?"现场核实结果":key==="complete"?"验收依据":"操作说明","reason","",500,["retry","complete"].includes(key),true);

    dialog.innerHTML=`<form id="agent-editor"><h2 id="agent-dialog-title">${verbs[key]}${fresh?"":" #"+item.id}</h2>
      ${fresh?"":`<p>${esc(item.topic || item.title)}</p>`}${fields}
      <div class="agent-warning hidden" id="agent-error" role="alert"></div>
      <div class="agent-bar"><button class="btn btn-ghost" type="button" id="agent-close">返回</button>
      <button class="btn ${["cancel","forget"].includes(key)?"btn-danger":"btn-primary"}">确认${verbs[key]}</button></div></form>`;
    $("agent-close").onclick=()=>dialog.close();
    const form=$("agent-editor");
    dialog.classList.toggle("flow-wide",["plan","condition","criteria","edit","create"].includes(key));
    flow.connect(form,item);
    if(form.elements.start_at){
      const {start_at,seconds,schedule,repeat_seconds}=form.elements;
      function syncClock(){
        const calendar=schedule && schedule.value!=="once";
        seconds.disabled=!!start_at.value || !!calendar;
        start_at.required=!!calendar || (key==="create" && view==="timers" && !Number(seconds.value) && !form.querySelector(".flow-wait .flow-rule"));
        if(repeat_seconds)repeat_seconds.disabled=calendar;
      }
      if(schedule)schedule.onchange=syncClock;
      seconds.oninput=syncClock;
      start_at.oninput=syncClock;
      form.addEventListener("click",syncClock);
      syncClock();
    }
    if(form.elements.scope) {
      const sync=()=>{
        const user=form.elements.scope.value==="user";
        form.elements.owner.closest("label").classList.toggle("hidden",!user);
        form.elements.owner.required=user;
        form.elements.owner.disabled=!user;
      };
      form.elements.scope.onchange=sync;
      sync();
    }
    form.onsubmit=async e=>{
      e.preventDefault();
      if(busy)return;
      const args=Object.fromEntries(new FormData(form));
      if((key==="correct"||key==="edit") && form.elements.seconds.value===form.elements.seconds.defaultValue)delete args.seconds;
      for(const box of form.querySelectorAll("input[type=checkbox][name]:not([name=choice])"))args[box.name]=box.checked;
      if(!fresh)Object.assign(args,{id:item.id,version:item.version});
      if(form.elements.repeat_seconds?.disabled)args.repeat_seconds=0;
      if(key==="answer"){
        args.id=questionId;
        const choices=new FormData(form).getAll("choice");
        delete args.choice;
        if(!!args.answer?.trim()===!!choices.length){
          $("agent-error").textContent="请勾选选项或填写自定义回答，两种方式选一种。";
          $("agent-error").classList.remove("hidden");
          return;
        }
        args.answer=args.answer?.trim()||choices.join(",");
        args.answer_format=choices.length?"options":"text";
      }
      busy=true;
      form.querySelectorAll("button").forEach(b=>b.disabled=true);
      try {
        flow.collect(form,key,args,item);
        const saved=key==="clear_condition"?await request("condition",{...args,clear:true}):await request(key,args);
        dialog.close();
        if(fresh)setBoard(view);
        busy=false;
        showToast(verbs[key]+"成功");
        await load(false,saved.id);
      }catch(error){
        $("agent-error").textContent=error.message;
        $("agent-error").classList.remove("hidden");
      }finally{
        busy=false;
        form.querySelectorAll("button").forEach(b=>b.disabled=false);
      }
    };
    dialog.showModal();
  }
  function setBoard(next){
    seq++;
    view=next; tasks=next!=="memories"; selected=null;page=1;lastSignature="";
    filters=view==="questions"?{state:"waiting_user"}:view==="timers"?{state:"active"}:{};
    for(const button of document.querySelectorAll("[data-board]"))button.setAttribute("aria-pressed",String(button.dataset.board===view));
    $("agent-new").classList.toggle("hidden",view==="questions");
    $("agent-new").textContent=view==="timers"?"新建定时任务":tasks?"新建任务":"新增记忆";
    $("agent-filter").innerHTML=options(tasks?{"":"全部状态",...(view==="tasks"?{roots:"仅顶层任务"}:{}),active:"未完成",...states}:{"":"全部记忆",...scopes,candidate:"待确认",expired:"已过期"});
    $("agent-filter").value=filters.state||"";
    $("agent-q").placeholder=view==="questions"?"搜索问题、回答或任务编号 #42":tasks?"搜索标题、目标、进度或编号 #42":"搜索主题、内容或编号 #17";
    $("agent-q").value=""; $("agent-owner").value="";
    $("agent-items").replaceChildren();$("agent-detail").replaceChildren();
    warn();
  }
  $("agent-search").onsubmit=e=>{
    e.preventDefault();
    const q=$("agent-q").value.trim(), filter=$("agent-filter").value;
    filters={owner:$("agent-owner").value.trim()||"*",...(/^#\d+$/.test(q)?{id:Number(q.slice(1))}:{q})};
    if(tasks && filter==="roots")filters.view="roots";
    else if(tasks)filters.state=filter;
    else if(Object.hasOwn(scopes,filter))filters.scope=filter;
    else filters.state=filter||"all";
    page=1;load(false,null);
  };
  $("agent-search").onreset=e=>{e.preventDefault();setBoard(view);load();};
  $("agent-prev").onclick=()=>{page--;load(false,null);};
  $("agent-next").onclick=()=>{page++;load(false,null);};
  $("agent-new").onclick=()=>edit(tasks?"create":"remember");
  dialog.oncancel=e=>{if(busy)e.preventDefault();};
  $("tab-agent").addEventListener("click",async e=>{
    const button=e.target.closest("button");
    if(!button)return;
    const {board,id,act,relative}=button.dataset;
    if(board){setBoard(board);await load();}
    if(relative){
      if(view!=="tasks")setBoard("tasks");
      await load(false,Number(relative));
      $("agent-detail").scrollIntoView({block:"start"});
    }
    if(id){await load(false,Number(id)); if(innerWidth<860)$("agent-detail").scrollIntoView({block:"start"});}
    if(act)edit(act,Number(button.dataset.question));
  });
  A.resetAgent=()=>{dialog.close();dialog.replaceChildren();$("agent-pending").textContent="";setBoard("tasks");};
  A.loadAgent=load;
  setBoard("tasks");
})();
