package top.spco.kiko.session;

import com.google.gson.*;
import java.util.*;
import static top.spco.kiko.session.AgentStore.*;

/** 等待与验收共用的有类型条件。无法读取的数值不参与比较，尤其不能按 0 处理。 */
public final class AgentRules {
    public static final List<String> TYPES = List.of("container","warehouse","inventory","furnace","block",
        "player_online","weather","time","position","equipment","schematic");
    public static final List<String> OPS = List.of("gte","gt","eq","lte","lt");
    public static final int MAX_CHECKS = 8;
    static final Set<String> COORDINATES = Set.of("container","furnace","block","position");
    static final Set<String> FLAGS = Set.of("player_online","weather","equipment","block");
    private static final Set<String> KEYS = Set.of("type","target","item","dimension","x","y","z","op","value");
    private static final Gson GSON = new Gson();
    private AgentRules() {}

    record Rule(String type,String target,String item,String dimension,int x,int y,int z,String op,int value) {
        boolean slow() { return type.equals("schematic") || type.equals("warehouse"); }
        String label() {
            String pos=dimension+" "+x+" "+y+" "+z;
            return switch(type) {
                case "container" -> "容器 "+pos+" "+item;
                case "warehouse" -> "仓库 "+target+" "+item;
                case "inventory" -> (target.isBlank()?"Kiko":target)+" 背包 "+item;
                case "furnace" -> "熔炉烧完 "+pos+" "+item;
                case "block" -> "方块 "+pos+" 为 "+item;
                case "player_online" -> "玩家 "+target+" 在线";
                case "weather" -> dimension+" 天气 "+target;
                case "time" -> dimension+" 日内刻数";
                case "position" -> "Kiko 到 "+pos+" 的距离（格）";
                case "equipment" -> "Kiko "+target+" 装备 "+item;
                case "schematic" -> "投影 "+target+" 差异数";
                default -> throw new IllegalStateException(type);
            };
        }
    }
    record Reading(Double actual,String detail) {
        static Reading of(double n) {return new Reading(n,"");}
        static Reading flag(boolean yes,String detail) {return new Reading(yes?1.0:0.0,detail);}
        static Reading unknown(String reason) {return new Reading(null,reason);}
    }
    enum Status { PASS, FAIL, UNKNOWN }
    record Report(Status status, JsonArray observations, String detail) {
        boolean passed() {return status==Status.PASS;}
        String json(long at) {
            var report=GSON.toJsonTree(this).getAsJsonObject();
            report.addProperty("at",at);
            return report.toString();
        }
    }
    static int number(JsonObject obj,String key,int fallback,int min,int max) {
        long n=obj.has(key)?num(obj,key):fallback;
        if(n<min || n>max)throw new IllegalArgumentException(key+" 应在 "+min+" 到 "+max+" 之间。");
        return (int)n;
    }
    static String mode(JsonObject obj) {
        String mode=str(obj,"wait_mode");
        if(mode.isBlank() || mode.equals("all"))return "all";
        if(mode.equals("any"))return mode;
        throw new IllegalArgumentException("条件关系只能是 all 或 any。");
    }
    private static String resource(String text) {
        if(!text.matches("(?:[a-z0-9._-]+:)?[a-z0-9._/\\-]+"))
            throw new IllegalArgumentException("请提供有效的游戏 ID，例如 minecraft:glass。");
        return text.contains(":")?text:"minecraft:"+text;
    }
    static JsonArray parse(JsonObject p,String key,boolean required) {
        if(!p.has(key) && !required)return new JsonArray();
        if(!(p.get(key) instanceof JsonArray list) || list.size()>MAX_CHECKS || (required && list.isEmpty()))
            throw new IllegalArgumentException("请提供 "+(required?"1":"0")+" 至 "+MAX_CHECKS+" 项条件。");
        var out=new JsonArray();
        for(var e:list){
            if(!(e instanceof JsonObject q) || !KEYS.containsAll(q.keySet()))throw new IllegalArgumentException("条件格式或字段无效。");
            String type=field(q,"type",32,true);
            if(!TYPES.contains(type))throw new IllegalArgumentException("未知的条件类型 "+type);
            boolean pos=COORDINATES.contains(type);
            String dim=field(q,"dimension",128,false);
            if(pos || type.equals("weather") || type.equals("time"))dim=resource(dim.isEmpty()?"minecraft:overworld":dim);
            else dim="";
            if(pos && !(q.has("x") && q.has("y") && q.has("z")))throw new IllegalArgumentException("此条件需要 x、y、z 坐标。");
            int x=pos?number(q,"x",0,-30000000,30000000):0;
            int y=pos?number(q,"y",0,-30000000,30000000):0;
            int z=pos?number(q,"z",0,-30000000,30000000):0;
            String target=field(q,"target",100,Set.of("warehouse","player_online","weather","equipment","schematic").contains(type));
            String item=field(q,"item",160,false);
            if(Set.of("inventory","container","warehouse","equipment","block").contains(type) ||
               (type.equals("furnace") && !item.isBlank()))item=resource(item);
            else item="";
            switch(type) {
                case "weather" -> {
                    if(!Set.of("rain","clear","thunder").contains(target))throw new IllegalArgumentException("天气可选 rain、clear 或 thunder。");
                }
                case "equipment" -> {
                    if(!Set.of("head","chest","legs","feet","mainhand","offhand").contains(target))
                        throw new IllegalArgumentException("请指定有效的装备栏。");
                }
                case "schematic" -> {
                    try { if(!UUID.fromString(target).toString().equalsIgnoreCase(target))throw new IllegalArgumentException(); }
                    catch(IllegalArgumentException ex){throw new IllegalArgumentException("投影验收需要放置 UUID。");}
                }
                case "inventory","warehouse","player_online" -> {}
                default -> target="";
            }
            String op=str(q,"op");
            int value=number(q,"value",1,0,Integer.MAX_VALUE);
            if(FLAGS.contains(type)){ op="eq";value=1; }
            else if(type.equals("furnace")){ op="gte";value=Math.max(1,value); }
            else if(type.equals("position") || type.equals("schematic")){ op="lte";if(!q.has("value"))value=0; }
            else {
                if(!q.has("value"))throw new IllegalArgumentException("请填写条件的比较数值。");
                if(op.isEmpty())op="gte";
                if(!OPS.contains(op))throw new IllegalArgumentException("无效的比较方式。");
                if(type.equals("time") && value>23999)throw new IllegalArgumentException("日内刻数为 0 到 23999。");
                if(op.equals("lt") && value==0)throw new IllegalArgumentException("不能要求数量小于零。");
            }
            out.add(GSON.toJsonTree(new Rule(type,target,item,dim,x,y,z,op,value)));
        }
        return out;
    }

    static List<Rule> rules(String raw) {
        return List.of(GSON.fromJson(raw,Rule[].class));
    }

    static Report evaluate(List<Rule> rules,List<Reading> readings,String mode) {
        if(rules.isEmpty() || rules.size()!=readings.size())throw new IllegalArgumentException("缺少条件的现场读数。");
        var observations=new JsonArray();
        var messages=new StringJoiner(" · ");
        int passed=0,unknown=0;
        for(int i=0;i<rules.size();i++){
            Rule r=rules.get(i);
            Reading read=readings.get(i);
            int goal=r.value();
            String label=r.label();
            var entry=new JsonObject();
            entry.addProperty("label",label);
            entry.addProperty("op",r.op());
            entry.addProperty("expected",goal);
            entry.addProperty("detail",read.detail());
            if(read.actual()==null || !Double.isFinite(read.actual())){
                unknown++;
                entry.addProperty("status","UNKNOWN");
                messages.add(label+" 暂未核实（"+read.detail()+"）");
            }else{
                double n=read.actual();
                double left=switch(r.op()){
                    case "gte" -> Math.max(0,goal-n);
                    case "lte" -> Math.max(0,n-goal);
                    case "gt" -> Math.max(0,(double)goal+1-n);
                    case "lt" -> Math.max(0,n-goal+1);
                    case "eq" -> Math.abs(n-goal);
                    default -> throw new IllegalArgumentException("无效的比较方式。");
                };
                if(left==0)passed++;
                entry.addProperty("actual",n);
                entry.addProperty("remaining",left);
                entry.addProperty("status",left==0?"PASS":"FAIL");
                String compare=FLAGS.contains(r.type())?(left==0?"符合":"不符"):
                    "实测 "+format(n)+"，目标 "+symbol(r.op())+goal+(left>0?"，相差 "+format(left):"");
                messages.add(label+" "+compare+(read.detail().isBlank()?"":"（"+read.detail()+"）"));
            }
            observations.add(entry);
        }
        boolean any=mode.equals("any");
        Status state=(any?passed>0:passed==rules.size())?Status.PASS:
            unknown>0?Status.UNKNOWN:Status.FAIL;
        return new Report(state,observations,messages.toString());
    }

    static String symbol(String op) {
        return switch(op){case "lte"->"≤";case "gte"->"≥";case "lt"->"<";case "gt"->">";default->"=";};
    }
    private static String format(double n) {
        return n==Math.rint(n)?Long.toString((long)n):String.format(Locale.ROOT,"%.2f",n);
    }
}
