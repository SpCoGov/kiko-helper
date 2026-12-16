/* 计划、等待和实测共用同一套条件编辑器。编辑过程中只收集当前类型可见的字段。 */
(() => {
  "use strict";
  const A=window.KikoAdmin;
  const {esc,fmtTime}=A;
  const ticksPerSecond=20;
  const gameTimer=target=>`<span data-game-due="${Number(target)}"></span>`;
  // 倒计时只使用来自同一存档的游戏刻，浏览器时间和刷新间隔都不能推进游戏。
  function refreshTimers(root,tick) {
    for(const node of root.querySelectorAll("[data-game-due]")){
      const left=Math.max(0,Number(node.dataset.gameDue)-tick);
      node.textContent=left?`剩余 ${left} tick（${left/ticksPerSecond} 游戏秒）`:"已到期";
    }
  }
  const types={container:"容器数量",warehouse:"仓库总量",inventory:"背包数量",furnace:"熔炼完成",block:"指定方块",
    position:"到达位置",equipment:"已装备",schematic:"投影差异",player_online:"玩家在线",weather:"天气",time:"游戏时间"};
  const ops={gte:"≥",gt:">",eq:"=",lte:"≤",lt:"<"};
  const weather={rain:"下雨",clear:"晴天",thunder:"雷暴"};
  const slots={head:"头部",chest:"胸部",legs:"腿部",feet:"脚部",mainhand:"主手",offhand:"副手"};
  const failures={transient:"临时故障",blocked:"方案受阻",permanent:"方案不可行",uncertain:"操作未确认",
    unavailable:"暂时无法读取",timeout:"执行超时",wait_timeout:"等待超时",verification:"未达标"};
  const numeric=["container","warehouse","inventory","time"];
  const spatial=["container","block","furnace","position"];
  const limits={position:"最大距离（格）",schematic:"最多差异数",furnace:"最少产物数"};
  const targets={warehouse:"仓库名",player_online:"玩家名或 UUID",inventory:"玩家名或 UUID · 留空为 Kiko",schematic:"投影放置 UUID"};
  const smallBtn=(attr,text)=>`<button type="button" class="btn btn-ghost btn-sm" ${attr}>${text}</button>`;
  const select=(label,key,values,chosen)=>`<label>${label}<select class="select-input" data-field="${key}">${
    Object.entries(values).map(([k,v])=>`<option value="${k}" ${chosen===k?"selected":""}>${esc(v)}</option>`).join("")
  }</select></label>`;
  const text=(label,key,value="",length=100,optional=false,hint="")=>
    `<label>${label}<input class="text-input" data-field="${key}" value="${esc(value)}" maxlength="${length}" placeholder="${esc(hint)}" ${optional?"":"required"}></label>`;
  const number=(label,key,value="",min=0,max=2147483647)=>
    `<label>${label}<input class="text-input" type="number" data-field="${key}" value="${esc(value)}" min="${min}" max="${max}" required></label>`;
  const group=(...items)=>`<div class="agent-pair">${items.join("")}</div>`;

  function ruleFields(r) {
    const {type:t}=r;
    let lines="";
    if(spatial.includes(t)||t==="weather"||t==="time")
      lines+=text("维度","dimension",r.dimension||"minecraft:overworld",128);
    if(spatial.includes(t))lines+=`<div class="flow-xyz">${["x","y","z"].map(k=>number(k.toUpperCase(),k,r[k],-30000000,30000000)).join("")}</div>`;
    if(targets[t])lines+=text(targets[t],"target",r.target,100,t==="inventory");
    if(t==="weather")lines+=select("天气","target",weather,r.target);
    if(t==="equipment")lines+=select("装备栏","target",slots,r.target);
    if(["block","inventory","warehouse","container","furnace","equipment"].includes(t))
      lines+=text(t==="block"?"方块 ID":t==="furnace"?"产物 ID · 可不指定":"物品 ID","item",r.item,160,t==="furnace","minecraft:glass");
    if(numeric.includes(t))lines+=group(select("比较方式","op",ops,r.op),number(t==="time"?"日内刻数":"目标数量","value",r.value,0,t==="time"?23999:2147483647));
    if(limits[t])lines+=number(limits[t],"value",r.value??(t==="furnace"?1:t==="position"?2:0),t==="furnace"?1:0);
    const hint={
      furnace:"输入槽为空，且输出槽里有足量产物时通过。",
      warehouse:"统计已登记仓库的直接库存。容器未加载时会继续等待核实。",
      schematic:"按已放置的投影严格比对。未加载的区域不会计为通过。",
      position:"按 Kiko 所在维度与目标坐标计算直线距离。"
    }[t];
    return lines+(hint?`<small>${hint}</small>`:"");
  }
  function rule(r={type:"inventory"}) {
    return `<div class="flow-rule">
      <div class="flow-row">${select("条件类型","type",types,r.type)}${smallBtn("data-drop-rule","移除条件")}</div>
      <div class="flow-fields">${ruleFields(r)}</div></div>`;
  }
  function rules(list=[]) {
    return `<div class="flow-rules"><div class="flow-stack">${list.map(rule).join("")}</div>
      ${smallBtn("data-add-rule","＋ 添加条件")}</div>`;
  }
  function node(n={}) {
    return `<section class="flow-node">
      <div class="flow-row"><strong>子任务</strong>${smallBtn("data-drop-node","移除子任务")}</div>
      ${group(text("代号","key",n.node_key,40,false,"例如 stock"),text("前置代号 · 用逗号分隔","depends",n.depends_on?.join(", "),500,true,"无依赖可留空"))}
      ${text("标题","title",n.title,120)}
      ${text("执行目标","goal",n.goal,1000)}
      ${text("验收要求","acceptance",n.acceptance,500)}
      ${text("受阻时的替代方案 · 可选","fallback",n.fallback,500,true)}
      <details ${n.checks?.length?"open":""}><summary>自动验收条件</summary>${rules(n.checks)}</details>
    </section>`;
  }

  function policy(item) {
    return `<div class="flow-policy">
      <small>全部条件达标后才会完成。清空条件后，将使用文字验收要求和操作回执。</small>
      ${rules(item.checks)}
      ${group(number("最多自动重试次数","retry_limit",item.retry_limit??2,0,8),
        number("首次重试间隔（游戏秒）","retry_seconds",item.retry_seconds??30,1,86400))}
      ${text("受阻时的替代方案 · 可选","fallback",item.fallback,500,true,"例如先查备用库，只补齐实际差额")}
      <small>每次失败后间隔加倍，最长一天。缺少操作回执时暂停，等待人工核实。</small>
    </div>`;
  }

  function waitFields(item,optional=false) {
    const ttl=item.deadline_tick ? Math.max(1,Math.ceil((item.deadline_tick-item.game_tick)/ticksPerSecond)) : 0;
    return `<div class="flow-wait">
      <small>${optional?"与定时、延迟启动三选一。不添加条件即按时间启动。":"服务器检查条件，满足后自动继续。超时会转为待核实。"}</small>
      ${group(select("触发方式","wait_mode",{all:"全部满足",any:"任一满足"},item.wait_mode),
        number("超时（游戏秒） · 0 表示一直等","timeout_seconds",ttl,0,315360000))}
      ${rules(item.conditions?.length?item.conditions:optional?[]:[{type:"player_online"}])}</div>`;
  }
  function fields(key,item) {
    if(key==="criteria")return policy(item);
    if(key==="condition")return waitFields(item);
    if(key==="create")return `<details class="flow-extra"><summary>满足条件后启动</summary>${waitFields(item,true)}</details>`;
    if(key==="plan"){
      const completed=item.children.filter(n=>n.state==="completed");
      const todo=item.children.filter(n=>n.state!=="completed");
      return `<small>无依赖的分支可同时推进。提交后按新计划处理未完成分支，保留已完成的工作和历史记录。</small>
        ${completed.length?`<div class="agent-note">可直接依赖已完成的代号 · ${esc(completed.map(n=>n.node_key).join("、"))}</div>`:""}
        <div id="flow-nodes" class="flow-stack">${todo.length?todo.map(node).join(""):node()}</div>
        ${smallBtn("data-add-node","＋ 添加子任务")}
        <label>调整说明<input class="text-input" name="reason" maxlength="500" placeholder="说明剩余工作或已经发生的交付"></label>`;
    }
    if(key==="verify")return "<p>按已设置的条件读取现场。若未达标，将按重试设置处理剩余工作。</p>"+outcome(item,"checks");
    return "";
  }

  function connect(form,item) {
    const decision=form.elements.check_policy;
    if(decision){
      const details=form.querySelector(".flow-policy").closest("details");
      const {goal,acceptance}=form.elements;
      const sync=()=>{
        const changed=goal.value.trim()!==item.goal || acceptance.value.trim()!==item.acceptance;
        decision.closest("[data-check-policy]").classList.toggle("hidden",!changed);
        decision.disabled=!changed;
        decision.required=changed;
        decision.value="";
        if(changed)details.open=true;
      };
      goal.addEventListener("input",sync);
      acceptance.addEventListener("input",sync);
    }
    form.addEventListener("change",e=>{
      if(e.target.matches('[data-field="type"]'))
        e.target.closest(".flow-rule").querySelector(".flow-fields").innerHTML=ruleFields({type:e.target.value});
    });
    form.addEventListener("click",e=>{
      const b=e.target.closest("button");
      if(!b)return;
      if(b.hasAttribute("data-add-rule")) {
        const list=b.closest(".flow-rules").querySelector(".flow-stack");
        if(list.children.length>=8)return A.showToast("每组最多八条条件");
        list.insertAdjacentHTML("beforeend",rule());
        list.lastElementChild.querySelector("select").focus();
      }
      if(b.hasAttribute("data-drop-rule"))b.closest(".flow-rule").remove();
      if(b.hasAttribute("data-add-node")){
        const list=form.querySelector("#flow-nodes");
        if(list.children.length>=16)return A.showToast("每层最多十六个子任务");
        list.insertAdjacentHTML("beforeend",node());
        list.lastElementChild.querySelector("input").focus();
      }
      if(b.hasAttribute("data-drop-node"))b.closest(".flow-node").remove();
    });
    form.addEventListener("invalid",e=>{
      for(let el=e.target.parentElement;el&&el!==form;el=el.parentElement)if(el.tagName==="DETAILS")el.open=true;
    },true);
  }

  function read(root) {
    const values={};
    for(const el of root.querySelectorAll("[data-field]")){
      if(root!==el.closest(".flow-rule,.flow-node,.flow-wait,.flow-policy"))continue;
      values[el.dataset.field]=el.type==="number"?el.valueAsNumber:el.value.trim();
    }
    return values;
  }
  const collectRules=root=>Array.from(root.querySelectorAll(".flow-rule"),read);
  function collect(form,key,args,item) {
    const p=form.querySelector(".flow-policy");
    if(p){
      const next=collectRules(p);
      const original=item.checks||[];
      const rulesChanged=next.length!==original.length ||
        next.some((r,i)=>Object.keys(r).some(k=>r[k]!==original[i][k]));
      const changed=key==="edit" && (args.goal.trim()!==item.goal || args.acceptance.trim()!==item.acceptance);
      if(changed && original.length){
        if(!args.check_policy)throw new Error("请确认如何处理原来的自动验收条件。");
        if(args.check_policy==="keep" && rulesChanged)throw new Error("已编辑条件，请选择使用修改后的条件或撤销编辑。");
        if(args.check_policy==="replace" && (!rulesChanged || !next.length))throw new Error("请更新自动验收条件，或选择保留或移除原条件。");
        if(args.check_policy==="clear")args.checks=[];
        else if(args.check_policy==="replace")args.checks=next;
      }else if(key!=="edit" || rulesChanged)args.checks=next;
      Object.assign(args,read(p));
    }
    if(key==="condition"||key==="create"){
      const group=form.querySelector(".flow-wait");
      args.conditions=collectRules(group);
      if(!args.conditions.length && (key==="condition" || read(group).timeout_seconds))throw new Error("请添加至少一条等待条件。");
      if(args.conditions.length && (Number(args.seconds)>0||args.start_at||args.schedule && args.schedule!=="once"))
        throw new Error("已设置启动条件，请清空延迟秒数和定时启动时间，日历重复选单次。");
      Object.assign(args,read(group));
    }
    if(key==="plan"){
      const used=new Set(item.children.filter(n=>n.state==="completed").map(n=>n.node_key));
      args.nodes=Array.from(form.querySelectorAll(".flow-node"),el=>{
        const {depends,...n}=read(el);
        if(used.has(n.key))throw new Error("请更换重复或已完成的代号 "+n.key);
        used.add(n.key);
        n.depends_on=depends.split(/[\s,，、]+/u).filter(Boolean);
        n.checks=collectRules(el);
        return n;
      });
      if(!args.nodes.length)throw new Error("请添加至少一个待执行的子任务。");
      for(const n of args.nodes)for(const dep of n.depends_on)if(!used.has(dep))throw new Error("找不到前置代号 "+dep);
    }
  }

  function label(r) {
    const parts=[types[r.type]];
    if(r.dimension)parts.push(r.dimension.replace(/^minecraft:/,""));
    if(spatial.includes(r.type))parts.push([r.x,r.y,r.z].join(" "));
    if(r.target)parts.push(r.type==="weather"?weather[r.target]:r.type==="equipment"?slots[r.target]:r.target);
    else if(r.type==="inventory")parts.push("Kiko");
    if(r.item)parts.push(r.item.replace(/^minecraft:/,""));
    return parts.join(" · ");
  }
  const metric=n=>Number(n.toFixed(2));
  function outcome(item,key) {
    const check=key==="checks";
    const list=item[key];
    if(!list?.length)return "";
    const report=check?item.check_result:item.wait_result;
    const any=!check && item.wait_mode==="any";
    const stats=list.map((r,i)=>{
      const value=report?.observations?.[i];
      const compare=numeric.includes(r.type)||limits[r.type];
      const tail=compare?`${ops[r.op]} ${r.value}${r.type==="position"?" 格":""}`:"";
      const status={PASS:"符合",FAIL:"未达标",UNKNOWN:"未核实"}[value?.status]||"待检查";
      const actual=compare&&value?.actual!=null?`实测 ${metric(value.actual)}${value.remaining>0?" · 相差 "+metric(value.remaining):""}`:"";
      const info=[actual,value?.detail].filter(Boolean).join(" · ");
      return `<div class="flow-observation">
          <span class="agent-badge" data-state="${value?.status==="PASS"?"completed":value?.status==="FAIL"?"failed":"pending"}">${status}</span>
          <div>${esc(label(r))} <b>${esc(tail)}</b>${info?`<small>${esc(info)}</small>`:""}</div></div>`;
    }).join("");
    return `<section class="flow-card">
      <div class="flow-row"><b>${check?"自动验收":"等待条件"}</b><small>${any?"任一":"全部"}满足 · ${list.length} 项</small></div>
      ${stats}
      ${!check && item.deadline_tick?`<small>等待超时 · ${gameTimer(item.deadline_tick)}</small>`:""}
      ${report && (report.at || item.probed_at)?`<small>上次检查 · ${esc(fmtTime(report.at||item.probed_at))}</small>`:""}
      ${check && item.state==="verifying" && item.probe_after_tick?`<small>下次复查 · ${gameTimer(item.probe_after_tick)}</small>`:""}
    </section>`;
  }
  function details(item,badge) {
    const link=(n,heading="")=>`<button type="button" class="flow-link" data-relative="${n.id}">
      <span>${esc(heading)}#${n.id} ${n.node_key?esc(n.node_key)+" · ":""}${esc(n.title)}${n.depends_on?.length?`<small>前置 · ${esc(n.depends_on.join("、"))}</small>`:""}</span>
      ${badge(n)}<span aria-hidden="true">›</span></button>`;
    let body="";
    if(item.retired)body+='<p class="agent-note">该分支已归档，仅供核对历史。</p>';
    if(item.parent_task)body+=link(item.parent_task,"父任务 ");
    if(item.held_by)body+=`<small>上级任务 #${item.held_by.id} 暂未放行此分支。</small>`;
    if(item.dependencies?.length)body+=`<section class="flow-card"><b>前置任务</b>${item.dependencies.map(n=>link(n)).join("")}</section>`;
    if(item.children?.length)body+=`<section class="flow-card">
      <div class="flow-row"><b>子任务计划</b><progress max="${item.children.length}" value="${item.children_done}"></progress>
      <span>完成 ${item.children_done} / ${item.children.length}</span></div>
      ${item.children.map(n=>link(n)).join("")}</section>`;
    if(item.previous_children?.length)body+=`<details class="agent-log"><summary>查看已替换的分支 · ${item.previous_children.length}</summary>${item.previous_children.map(n=>link(n)).join("")}</details>`;
    if(item.replan_reason)body+=`<p class="agent-note">待重新规划 · ${esc(item.replan_reason)}</p>`;
    body+=outcome(item,"conditions")+outcome(item,"checks");
    if(item.kind==="task"){
      const summary=`已重试 ${item.retries} / ${item.retry_limit} 次${item.retry_limit?" · 首次间隔 "+item.retry_seconds+" 游戏秒":""}${item.replans?" · 已重排 "+item.replans+" 次":""}`;
      body+=`<div class="agent-field"><span>失败处理</span><div>${item.failure_kind?esc(failures[item.failure_kind]||item.failure_kind)+" · ":""}${summary}${item.fallback?`<br>替代方案 · ${esc(item.fallback)}`:""}</div></div>`;
    }
    return body;
  }
  A.agentFlow={fields,policy,connect,collect,details,gameTimer,refreshTimers};
})();
