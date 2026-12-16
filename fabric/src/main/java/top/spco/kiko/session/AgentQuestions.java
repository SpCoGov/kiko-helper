package top.spco.kiko.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.*;
import java.util.regex.Pattern;
import static top.spco.kiko.session.AgentStore.*;

/** 选项编号从 1 开始。自由回答来自用户输入，推荐项永远不会自动提交。 */
final class AgentQuestions {
    private AgentQuestions() {}
    private static final Pattern CHOICE=Pattern.compile(
        "^([0-9]+(?:[\\s,，、]+[0-9]+)*)(?:\\s+(.+))?$",Pattern.DOTALL);

    static List<JsonObject> validate(JsonObject p) {
        if(!(p.get("questions") instanceof JsonArray list) || list.isEmpty() || list.size()>5)
            throw new IllegalArgumentException("每次请提出 1 到 5 个问题。");
        var out=new ArrayList<JsonObject>();
        for(var e:list) {
            if(!(e instanceof JsonObject q))throw new IllegalArgumentException("问题格式无效。");
            String mode=str(q,"mode");
            if(!Set.of("single","multiple","confirm","text").contains(mode))
                throw new IllegalArgumentException("问题类型无效。");
            field(q,"question",400,true);
            field(q,"reason",200,false);
            if(!(q.get("options") instanceof JsonArray options) || options.size()>8)
                throw new IllegalArgumentException("每题最多 8 个选项。");
            if(mode.equals("confirm")) {
                options=new JsonArray();
                options.add("确认");options.add("拒绝");
                q.add("options",options);
            }
            if(mode.equals("text")?!options.isEmpty():options.size()<2)
                throw new IllegalArgumentException("选择题至少提供两个选项，自由回答无需选项。");
            var unique=new HashSet<String>();
            for(int i=0;i<options.size();i++){
                var entry=options.get(i);
                if(!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString())
                    throw new IllegalArgumentException("请填写文字选项。");
                var v=new JsonObject();
                v.add("value",entry);
                String label=field(v,"value",100,true);
                if(!unique.add(label))throw new IllegalArgumentException("请移除重复选项。");
                options.set(i,new com.google.gson.JsonPrimitive(label));
            }
            if(num(q,"recommended")<0 || num(q,"recommended")>options.size())
                throw new IllegalArgumentException("推荐编号应在选项范围内，0 表示无推荐。");
            out.add(q);
        }
        return out;
    }

    static String resolve(JsonObject q,JsonObject args) {
        String text=field(args,"answer",1000,true);
        return switch(str(args,"answer_format")){
            case "", "command" -> resolve(q,text);
            case "text" -> {
                require(!str(q,"mode").equals("confirm"),"确认题必须选择确认或拒绝。");
                yield text;
            }
            case "options" -> {
                require(!str(q,"mode").equals("text") && text.matches("[1-8](?:,[1-8])*"),"请提交有效的选项编号。");
                yield resolve(q,text);
            }
            default -> throw new IllegalArgumentException("未知的回答格式。");
        };
    }

    static String resolve(JsonObject q, String text) {
        var choices=q.getAsJsonArray("options");
        String mode=str(q,"mode");
        if(mode.equals("text"))return text;
        if(mode.equals("confirm")) {
            return switch(text.toLowerCase(Locale.ROOT)){
                case "1","确认","同意","是","yes" -> "确认";
                case "2","拒绝","不同意","否","no" -> "拒绝";
                default -> throw new IllegalArgumentException("请明确选择确认或拒绝。");
            };
        }
        var selection=CHOICE.matcher(text);
        if(selection.matches()){
            String[] parts=selection.group(1).split("[\\s,，、]+");
            if(parts.length>1 && !mode.equals("multiple"))throw new IllegalArgumentException("此题只能单选。");
            var result=new LinkedHashSet<String>();
            for(String part:parts){
                if(part.length()!=1 || part.charAt(0)<'1' || part.charAt(0)-'0'>choices.size())
                    throw new IllegalArgumentException("请填写有效选项编号，或用「其他 内容」提交自定义回答。");
                result.add(choices.get(part.charAt(0)-'1').getAsString());
            }
            String extra=selection.group(2);
            return String.join("、",result)+(extra==null?"":"（补充说明）"+extra.strip());
        }
        require(!text.equals("其他"),"请在「其他」后填写自定义内容。");
        return text.startsWith("其他 ")?text.substring(3).strip():text;
    }

    static String summary(JsonObject q) {
        StringBuilder text=new StringBuilder("问题 #").append(num(q,"id")).append(" · ").append(str(q,"question"));
        var options=q.getAsJsonArray("options");
        for(int i=0;i<options.size();i++) {
            text.append("\n").append(i+1).append(". ").append(options.get(i).getAsString());
            if(i+1==num(q,"recommended"))text.append("（推荐）");
        }
        if(!str(q,"reason").isBlank())text.append("\n").append(str(q,"reason"));
        return text.toString();
    }
}
