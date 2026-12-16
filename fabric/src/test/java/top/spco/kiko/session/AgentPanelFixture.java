package top.spco.kiko.session;
import com.google.gson.JsonParser;
import top.spco.kiko.TestWorkspace;
import top.spco.kiko.config.*;
import top.spco.kiko.web.*;
import java.nio.file.*;
import java.util.*;
/** 仅供 Playwright 使用的回环管理服务。所有数据保存在临时目录。 */
public final class AgentPanelFixture {
    public static void main(String[] unused) throws Exception {
        try(var workspace=new TestWorkspace("web-checks")){
            run(workspace.root());
        }
    }

    private static void run(Path dir) throws Exception {
        var login=UUID.randomUUID().toString();
        var clock=new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        var ticks=new java.util.concurrent.atomic.AtomicLong(12345);
        var path=dir.resolve("kiko-chats.sqlite3");
        try(var history=new KikoHistory(path);
            var data=new AgentStore(dir.resolve("kiko-agent.sqlite3"),clock::get,ticks::get);
            var web=new KikoWebServer("127.0.0.1",0,new KikoWebServer.Backend(){
                private volatile KikoSettings service = new KikoSettings(true, null);
                public KikoSettings serviceSettings(){return service;}
                public synchronized String saveServiceSettings(KikoSettings expected, KikoSettings next){
                    if (!service.equals(expected)) return "服务配置已修改";
                    service = next;
                    return null;
                }
                public String adminToken(){return login;}
                public Path configFile(){return dir.resolve("ai.toml");}
                public AgentStore agentStore(){return data;}
                public String agentStatus(){return "等待新任务";}
                public KikoStorage.Paths storagePaths(){return new KikoStorage.Paths(dir,path,null,dir,null,null,null);}
                public KikoWebServer.LiveSnapshot liveSnapshot(){return new KikoWebServer.LiveSnapshot("在线",true,0,0,List.of(),Set.of());}
                public boolean cancelJob(String owner){return false;}
                public Map<String,String> knownPlayerNames(){return Map.of();}
            })){
            var who=AgentStore.Actor.web();
            var ids=new ArrayList<Long>();
            for(int width: List.of(1280,390)){
                var user=new AgentStore.Actor("owner-"+width,"小林",width,1,false);
                data.suspend(user,null,"送货",true,JsonParser.parseString("""
                    {"progress":"等待答复","questions":[{"mode":"single","question":"每次送几组-%d","options":["16 组","32 组"],"recommended":1,"reason":""}]}
                    """.formatted(width)).getAsJsonObject());
                data.call(who,"create",JsonParser.parseString("""
                    {"title":"父计划-%d","goal":"分工","acceptance":"核对","paused":true,
                    "nodes":[{"key":"east","title":"东站送货","goal":"送64个玻璃","acceptance":"盘点"}]}
                    """.formatted(width)).getAsJsonObject());
                var t=data.call(who,"create",JsonParser.parseString("""
                    {"title":"交付任务-%d","goal":"把东站库存补到 64 个玻璃","acceptance":"东站箱内达到 64",
                     "checks":[{"type":"container","x":10,"y":64,"z":-5,"item":"glass","value":64}]}
                    """.formatted(width)).getAsJsonObject());
                ids.add(AgentStore.num(t,"id"));
                data.call(who,"create",JsonParser.parseString("""
                    {"title":"倒计时-%d","goal":"清点物资","acceptance":"库存正确","seconds":3600}
                    """.formatted(width)).getAsJsonObject());
                data.call(who,"remember",JsonParser.parseString("""
                    {"scope":"world","topic":"惯用交付箱-%d","content":"东站","seconds":1}
                    """.formatted(width)).getAsJsonObject());
            }
            clock.addAndGet(2000);
            ticks.addAndGet(21);
            System.out.println("READY "+web.address().getPort()+" "+login);
            System.out.flush();
            System.in.read();
            var pending=data.dueProbes();
            assert pending.size()==ids.size():"未收到两次验收请求";
            for(var probe:pending){
                assert probe.rules().size()==1;
                var rule=probe.rules().getFirst();
                assert rule.x()==20 && rule.value()==640:rule;
                data.sampled(probe,AgentRules.evaluate(probe.rules(),List.of(AgentRules.Reading.of(64)),"all"));
            }
            for(var id:ids) {
                var d=data.call(who,"task",JsonParser.parseString("{id:"+id+"}").getAsJsonObject());
                assert !AgentStore.str(d,"state").equals("completed");
            }
            for(int width:List.of(1280,390))assert data.recall(who,"惯用交付箱-"+width).contains("惯用交付箱-"+width);
        }
    }
}
