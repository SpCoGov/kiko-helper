package top.spco.kiko.session;

import com.google.gson.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentRules.*;

/** 使用真实 SQLite 文件与可推进时钟，覆盖重启、父级撤销、并发执行和陈旧检查结果。 */
final class AgentFlowChecks {
    private static final Actor OWNER=new Actor("builder","小林",21,4,false);
    private static final Actor OTHER=new Actor("second","小周",22,1,false);
    private static final String BASE="""
        {"title":"东站补货","goal":"使目标箱有 640 个玻璃","acceptance":"复查东站箱子","priority":1,
         "steps":"盘点\\n补齐","retry_limit":2,"retry_seconds":5,
         "checks":[{"type":"container","item":"glass","value":640,"x":3,"y":63,"z":9}]}
        """;
    private static final String PLAN="""
        {"reason":"先分工再交付","nodes":[
         {"key":"deliver","title":"交付","goal":"按差额交付","acceptance":"查箱","depends_on":["stock","transport"]},
         {"key":"stock","title":"库存","goal":"清点现货","acceptance":"有库存结果"},
         {"key":"transport","title":"运输","goal":"准备潜影盒","acceptance":"已备好"}]}
        """;
    private AgentFlowChecks(){}
    private static JsonObject json(String text){return JsonParser.parseString(text).getAsJsonObject();}
    private static JsonObject key(long id){var arg=new JsonObject();arg.addProperty("id",id);return arg;}
    private static JsonObject task(AgentStore db,long id) throws Exception{return db.call(OWNER,"task",key(id));}
    private static JsonObject request(AgentStore db,long id) throws Exception{
        var p=key(id);p.addProperty("version",num(task(db,id),"version"));return p;
    }
    private static JsonObject plan(AgentStore db,long id) throws Exception{
        var q=request(db,id);q.add("nodes",json(PLAN).get("nodes"));return q;
    }
    private static Run start(AgentStore db,long id) throws Exception{
        var run=db.claim(id,num(task(db,id),"version"));
        assert run!=null:task(db,id);
        return run;
    }
    private static long child(JsonObject task,String name){
        for(var x:task.getAsJsonArray("children"))if(name.equals(str(x.getAsJsonObject(),"node_key")))return num(x.getAsJsonObject(),"id");
        throw new AssertionError(name);
    }
    private interface Action{void run() throws Exception;}
    private static void denied(Action action) throws Exception {
        try{action.run();throw new AssertionError("unexpected success");}
        catch(IllegalArgumentException | Conflict expected){}
    }
    private static Report read(AgentFlow.Probe probe,int value){
        return evaluate(probe.rules(),List.of(value<0?Reading.unknown("未加载"):Reading.of(value)),probe.mode());
    }
    static void check(Path root) throws Exception {
        var ticks=new AtomicLong(10);
        var now=new AtomicLong(1760000000000L);
        var file=root.resolve("flow.sqlite3");
        long stock,transport,deliver;
        try(var db=new AgentStore(file,now::get,ticks::get)){
            db.call(OWNER,"create",json(BASE));
            var args=plan(db,1);
            denied(()->db.call(OTHER,"plan",args));
            var cycle=args.deepCopy();
            cycle.getAsJsonArray("nodes").get(1).getAsJsonObject().add("depends_on",JsonParser.parseString("[\"deliver\"]"));
            denied(()->db.call(OWNER,"plan",cycle));
            var missing=args.deepCopy();
            missing.getAsJsonArray("nodes").get(1).getAsJsonObject().add("depends_on",JsonParser.parseString("[\"absent\"]"));
            denied(()->db.call(OWNER,"plan",missing));
            assert db.eligible().size()==1;
            var parent=db.call(OWNER,"plan",args);
            denied(()->db.call(OWNER,"plan",args));
            assert str(parent,"state").equals("waiting_children") && db.eligible().size()==2;
            deliver=child(parent,"deliver");stock=child(parent,"stock");transport=child(parent,"transport");
            assert db.claim(1,num(parent,"version"))==null;
            assert str(task(db,deliver),"state").equals("blocked");
            assert db.claim(deliver,1)==null;
            var a=start(db,stock);var b=start(db,transport);
            assert db.valid(a) && db.valid(b);
            var paused=db.call(OWNER,"pause",request(db,1));
            assert db.eligible().isEmpty() && !db.valid(a) && !db.valid(b);
            assert db.claim(stock,num(task(db,stock),"version"))==null;
            db.call(OWNER,"resume",paused);
            denied(()->db.finish(a,"completed","陈旧的执行结果",0,0));
            db.finish(start(db,stock),"completed","已有 300 个",0,0);
            assert db.eligible().size()==1 && num(task(db,1),"children_remaining")==2;
            db.failure(start(db,transport),"permanent","潜影盒损坏");
            assert !str(task(db,1),"replan_reason").isEmpty();
            var parentRun=start(db,1);
            denied(()->db.finish(parentRun,"completed","跳过未完成的分支",0,0));
            var replacement=json("""
                {"reason":"改用背包","nodes":[
                 {"key":"carry","title":"背包运送","goal":"按余量分批搬运","acceptance":"每批交付都有回执","depends_on":["stock"]}]}
                """);
            db.installPlan(parentRun,replacement);
            assert !db.valid(parentRun);
            var next=task(db,1);
            assert num(next,"children_done")==1 && num(next,"children_remaining")==1;
            assert num(task(db,transport),"retired")==1 && num(task(db,deliver),"retired")==1;
            assert child(next,"stock")==stock && db.eligible().size()==1;
            db.finish(start(db,child(next,"carry")),"completed","已交付",0,0);
            assert str(task(db,1),"state").equals("queued");
            db.finish(start(db,1),"completed","模型声称完工",2,0,"应先查差额");
            assert db.eligible().isEmpty() && str(task(db,1),"state").equals("verifying");
            assert db.call(OWNER,"memories",json("{\"scope\":\"self\"}")).getAsJsonArray("items").isEmpty();
        }
        try(var db=new AgentStore(file,now::get,ticks::get)){
            var inspect=db.dueProbes().getFirst();
            var readout=read(inspect,384);
            assert readout.observations().get(0).getAsJsonObject().get("remaining").getAsDouble()==256;
            db.sampled(inspect,readout);
            assert db.dueProbes().isEmpty() && db.eligible().isEmpty();
            assert num(task(db,1),"retries")==1;
            db.sampled(inspect,read(inspect,640));
            assert !str(task(db,1),"state").equals("completed");
            ticks.addAndGet(100);
            var retry=db.dueProbes().getFirst();
            db.sampled(retry,read(retry,640));
            assert str(task(db,1),"state").equals("completed") && db.eligible().isEmpty();
            assert db.call(OWNER,"memories",json("{\"scope\":\"self\"}")).getAsJsonArray("items").size()==1;
        }
        conditions(root.resolve("conditions.sqlite3"),now);
        retries(root.resolve("retries.sqlite3"),now);
        branches(root.resolve("branches.sqlite3"),now);
        manualResolution(root.resolve("intervention.sqlite3"),now);
        measurements();
        System.out.println("Kiko graph planning, condition wakeup, verified completion and recovery checks passed.");
    }

    private static void measurements() throws Exception {
        assert AgentWorldChecks.schematic(Map.of("status","match","total_errors",0,"unverified_counts",Map.of(),"unloaded_chunks",0)).actual()==0;
        assert AgentWorldChecks.schematic(Map.of("status","different","total_errors",3,"unverified_counts",Map.of(),"unloaded_chunks",0)).actual()==3;
        assert AgentWorldChecks.schematic(Map.of("status","different","total_errors",3,"unverified_counts",Map.of("entity",2),"unloaded_chunks",0)).actual()==null;
        assert AgentWorldChecks.schematic(Map.of("status","match","total_errors",0,"unverified_counts",Map.of(),"unloaded_chunks",1)).actual()==null;
        var args=new JsonObject();
        AgentRuleCommands.rules(args,"warehouse 北仓 glass > 1000 && position 8 63 -1 3 @minecraft:the_end",false);
        var checks=rules(parse(args,"checks",true).toString());
        assert checks.getLast().dimension().equals("minecraft:the_end");
        var obs=evaluate(checks,List.of(Reading.of(1000),Reading.of(3.5)),"all");
        assert obs.observations().get(0).getAsJsonObject().get("remaining").getAsDouble()==1;
        assert obs.observations().get(1).getAsJsonObject().get("remaining").getAsDouble()==0.5;
        denied(()->AgentRuleCommands.rules(args,"online Alex || weather rain && online Steve",true));
        denied(()->AgentRuleCommands.rules(args,"online Alex || weather rain",false));
        denied(()->AgentRuleCommands.rules(args,"container 2 0",true));
    }

    private static void manualResolution(Path file,AtomicLong now) throws Exception {
        var ticks=new AtomicLong(10);
        try(var db=new AgentStore(file,now::get,ticks::get)){
            db.call(OWNER,"create",json(BASE));
            var group=db.call(OWNER,"plan",plan(db,1));
            long stock=child(group,"stock"),travel=child(group,"transport"),deliver=child(group,"deliver");
            var condition=request(db,deliver);
            AgentRuleCommands.configure("until","online Alex",condition);
            db.call(OWNER,"condition",condition);
            assert db.dueProbes().isEmpty();
            db.finish(start(db,stock),"completed","有 64 片",0,0);
            db.failure(start(db,travel),"permanent","没有可用潜影盒");
            assert str(task(db,1),"state").equals("queued");
            var planning=start(db,1);
            db.call(OWNER,"resume",request(db,travel));
            assert str(task(db,1),"state").equals("waiting_children") && !db.valid(planning);
            denied(()->db.installPlan(planning,json(PLAN)));
            assert db.eligible().size()==1;
            db.finish(start(db,travel),"completed","玩家已补充空盒",0,0);
            var probe=db.dueProbes().getFirst();
            assert probe.task()==deliver;
            db.sampled(probe,read(probe,1));
            db.finish(start(db,deliver),"completed","核实交付",0,0);
            db.finish(start(db,1),"completed","核实箱子",0,0);
            var verify=db.dueProbes().getFirst();
            db.sampled(verify,read(verify,640));
            assert str(task(db,1),"state").equals("completed");
            assert num(task(db,1),"replans")==0;
            // 在等待条件满足前，不放行计划。失败后每次必须调整方案，且不能无限循环。
            var initial=json(BASE);
            AgentRuleCommands.rules(initial,"weather rain --timeout 3600",true);
            var attempt=json("""
                {"nodes":[{"key":"route","title":"路径","goal":"先用北路","acceptance":"到达东站"}]}
                """);
            initial.add("nodes",attempt.get("nodes"));
            var root=db.call(OWNER,"create",initial);
            long project=num(root,"id");
            assert db.eligible().isEmpty() && db.dueProbes().size()==1;
            var hold=db.call(OWNER,"pause",request(db,project));
            assert num(db.call(OWNER,"tasks",json("{\"view\":\"timers\",\"state\":\"active\"}")),"total")==1;
            db.call(OWNER,"resume",hold);
            var rain=db.dueProbes().getFirst();
            db.sampled(rain,read(rain,1));
            assert db.eligible().size()==1;
            for(int i=0;i<3;i++){
                var current=task(db,project);
                db.failure(start(db,child(current,"route")),"permanent","无法通行");
                if(i==2)break;
                var retry=start(db,project);
                denied(()->db.installPlan(retry,attempt));
                attempt.getAsJsonArray("nodes").get(0).getAsJsonObject().addProperty("goal","改用路线 "+i);
                db.installPlan(retry,attempt);
            }
            assert str(task(db,project),"state").equals("review") && num(task(db,project),"replans")==2;
            assert db.eligible().isEmpty();
        }
    }

    private static void conditions(Path file,AtomicLong now) throws Exception {
        var ticks=new AtomicLong(10);
        var wait=json("""
            {"progress":"到货时继续","wait_mode":"all","timeout_seconds":60,"conditions":[
              {"type":"inventory","item":"glass","op":"gt","value":10},
              {"type":"player_online","target":"Steve"}]}
            """);
        try(var db=new AgentStore(file,now::get,ticks::get)){
            var entry=db.suspend(OWNER,null,"发货", "wait_until",wait);
            assert str(entry,"state").equals("waiting_condition") && db.eligible().isEmpty();
            var check=db.dueProbes().getFirst();
            var values=List.of(Reading.of(11),Reading.of(0));
            assert evaluate(check.rules(),values,"any").passed();
            var incomplete=evaluate(check.rules(),values,"all");
            db.sampled(check,incomplete);
            assert db.dueProbes().isEmpty() && db.eligible().isEmpty();
            db.call(OWNER,"pause",request(db,1));
            ticks.addAndGet(40);
            assert db.dueProbes().isEmpty();
            db.call(OWNER,"resume",request(db,1));
            db.sampled(check,evaluate(check.rules(),List.of(Reading.of(11),Reading.of(1)),"all"));
            assert db.eligible().isEmpty() && db.dueProbes().size()==1;
        }
        try(var db=new AgentStore(file,now::get,ticks::get)){
            var pending=db.dueProbes().getFirst();
            var pass=evaluate(pending.rules(),List.of(Reading.of(11),Reading.of(1)),"all");
            db.sampled(pending,pass);db.sampled(pending,pass);
            assert db.eligible().size()==1 && db.dueProbes().isEmpty();
            var r=start(db,1);
            assert db.continuation(r).contains("Steve");
            db.suspend(OWNER,r,"","wait_until",wait);
            now.addAndGet(61000);
            ticks.addAndGet(1200);
            var late=db.dueProbes().getFirst();
            db.sampled(late,pass);
            assert str(task(db,1),"state").equals("review") && db.eligible().isEmpty();
            denied(()->db.call(OWNER,"resume",request(db,1)));
            var invalid=json("{\"checks\":[{\"type\":\"container\",\"value\":1}]}");
            denied(()->parse(invalid,"checks",true));
            denied(()->parse(json("{\"checks\":[{\"type\":\"command\"}]}"),"checks",true));
        }
    }

    private static void retries(Path file,AtomicLong now) throws Exception {
        var ticks=new AtomicLong(10);
        try(var db=new AgentStore(file,now::get,ticks::get)){
            db.call(OWNER,"create",json(BASE));
            var claim=start(db,1);
            db.finish(claim,"completed","已提交",0,0);
            for(int i=0;i<3;i++){
                var probe=db.dueProbes().getFirst();
                db.sampled(probe,read(probe,-1));
                assert db.eligible().isEmpty();
                if(i<2){
                    long delay=100L<<i;
                    assert num(task(db,1),"probe_after_tick")==ticks.get()+delay;
                    now.addAndGet(60000);
                    ticks.addAndGet(delay-1);
                    assert db.dueProbes().isEmpty();
                    ticks.incrementAndGet();
                }
            }
            assert str(task(db,1),"state").equals("review");
            var reason=request(db,1);reason.addProperty("reason","已核对两批物资，未重复发送");
            db.call(OWNER,"retry",reason);
            var manualRetry=db.dueProbes().getFirst();
            assert db.eligible().isEmpty();
            db.sampled(manualRetry,read(manualRetry,20));
            var r=start(db,1);
            long intent=db.intent(r,"put_into_container","交付 1 组");
            db.failure(r,"transient","世界回执缺失");
            assert str(task(db,1),"state").equals("review") && db.eligible().isEmpty();
            db.receipt(intent,"已查证");
            db.call(OWNER,"cancel",request(db,1));
            var base=json(BASE);base.addProperty("retry_limit",1);
            var manual=db.call(OWNER,"create",base);
            manual.addProperty("reason","发起复查");
            assert str(db.call(OWNER,"complete",manual),"state").equals("verifying");
            var probe=db.dueProbes().getFirst();
            db.sampled(probe,read(probe,100));
            ticks.addAndGet(100);
            var second=db.dueProbes().getFirst();
            db.sampled(second,read(second,200));
            assert db.eligible().size()==1 && db.dueProbes().isEmpty();
            db.finish(start(db,2),"completed","不应通过",0,0);
            var last=db.dueProbes().getFirst();
            db.sampled(last,read(last,639));
            assert str(task(db,2),"state").equals("failed");
            assert db.eligible().isEmpty();
        }
    }
    private static void branches(Path file,AtomicLong now) throws Exception {
        var ticks=new AtomicLong(10);
        try(var db=new AgentStore(file,now::get,ticks::get)){
            var begin=json(BASE);
            begin.add("nodes",json(PLAN).get("nodes"));
            begin.addProperty("seconds",10);
            db.call(OWNER,"create",begin);
            assert db.eligible().isEmpty();
            ticks.addAndGet(199);
            assert db.eligible().isEmpty();
            ticks.incrementAndGet();
            assert db.eligible().size()==2;
            long sub=child(task(db,1),"stock");
            var plan=db.call(OWNER,"plan",plan(db,sub));
            assert db.eligible().size()==3;
            var run=start(db,child(plan,"stock"));
            var edit=json(BASE);
            edit.addProperty("id",1);edit.addProperty("version",num(task(db,1),"version"));
            edit.addProperty("goal","改送到西站");
            edit.remove("checks");
            var modified=db.call(OWNER,"edit",edit);
            assert modified.getAsJsonArray("children").isEmpty();
            assert modified.getAsJsonArray("checks").isEmpty() && !db.valid(run);
            assert db.eligible().size()==1;
            var owner=start(db,1);
            db.installPlan(owner,json(PLAN));
            var first=start(db,child(task(db,1),"stock"));
            db.suspend(OWNER,first,"","ask_user",json("""
                {"progress":"待确认","questions":[{"mode":"confirm","question":"是否继续？","options":[]}]}
                """));
            assert db.pending(OWNER.id()).size()==1;
            db.call(OWNER,"cancel",request(db,1));
            assert db.pending(OWNER.id()).isEmpty() && db.eligible().isEmpty();
            var next=db.call(OWNER,"create",json(BASE));
            long project=num(next,"id");
            var before=db.call(OWNER,"plan",plan(db,project));
            long branch=child(before,"stock");
            var wait=request(db,branch);
            AgentRuleCommands.configure("until","weather rain || online Alex --timeout 120",wait);
            db.call(OWNER,"condition",wait);
            var prior=db.dueProbes().getFirst();
            var rearrange=plan(db,project);
            rearrange.getAsJsonArray("nodes").get(2).getAsJsonObject().addProperty("goal","使用空余背包");
            var after=db.call(OWNER,"plan",rearrange);
            assert child(after,"stock")==branch && child(after,"transport")!=child(before,"transport");
            assert child(after,"deliver")!=child(before,"deliver");
            assert str(task(db,branch),"state").equals("waiting_condition");
            db.call(OWNER,"pause",request(db,project));
            db.call(OWNER,"resume",request(db,project));
            assert !db.applies(prior);
            var current=db.dueProbes().getFirst();
            var partial=evaluate(current.rules(),List.of(Reading.unknown("不可用"),Reading.of(0)),"any");
            assert partial.status()==Status.UNKNOWN;
            db.sampled(prior,evaluate(prior.rules(),List.of(Reading.of(1),Reading.of(0)),"any"));
            assert db.applies(current);
            var update=request(db,branch);
            AgentRuleCommands.configure("until","clear",update);
            db.call(OWNER,"condition",update);
            assert db.dueProbes().isEmpty() && db.eligible().size()==2;
            var running=start(db,branch);var stale=request(db,branch);
            var checks=new JsonObject();
            AgentRuleCommands.rules(checks,"inventory glass >= 4 && equipment chest elytra",false);
            db.bindChecks(running,checks);
            denied(()->db.call(OWNER,"pause",stale));
            assert db.valid(running) && num(task(db,branch),"version")==running.version();
            db.finish(running,"completed","核实装备和背包",0,0);
            db.call(OWNER,"pause",request(db,branch));
            var clear=request(db,branch);
            AgentRuleCommands.configure("check","clear",clear);
            db.call(OWNER,"criteria",clear);
            assert str(db.call(OWNER,"resume",request(db,branch)),"state").equals("queued");
            assert db.dueProbes().isEmpty();
            denied(()->db.call(OWNER,"verify",request(db,branch)));
            db.call(OWNER,"cancel",request(db,project));
        }
    }
}
