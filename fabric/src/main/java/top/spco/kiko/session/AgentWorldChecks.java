package top.spco.kiko.session;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import org.sqlite.JDBC;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.world.KikoSchematics;
import top.spco.kiko.world.KikoWarehouses;
import top.spco.kiko.world.KikoWorld;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static top.spco.kiko.session.AgentRules.*;

/** 文件和仓库目录在后台读取，世界数据只在服务器主线程采样。查询不会主动加载区块。 */
final class AgentWorldChecks {
    private static final org.slf4j.Logger LOG=LogUtils.getLogger();
    private AgentWorldChecks() {}

    /** 只有检查麦泽自身时才请求上线。玩家是否在线的条件必须原样观测，不能为了检查而改变结果。 */
    static boolean needsPlayer(Rule rule) {
        return switch (rule.type()) {
            case "equipment", "position" -> true;
            case "inventory" -> rule.target().isBlank() || rule.target().equalsIgnoreCase(KikoPlayer.NAME)
                || rule.target().equalsIgnoreCase(KikoPlayer.ID.toString());
            default -> false;
        };
    }

    static Report measure(MinecraftServer server, List<Rule> rules, String mode,
                          Supplier<KikoPlayer.IdleState> idleState, BooleanSupplier live)
        throws InterruptedException, ExecutionException, TimeoutException {
        var prepared=new HashMap<Rule,Reading>();
        var warehouses=new HashMap<String,JsonObject>();
        for(var rule:rules) {
            if(!live.getAsBoolean())throw new CancellationException();
            if(prepared.containsKey(rule))continue;
            if(rule.type().equals("schematic")){
                var args=new JsonObject();
                args.addProperty("placement_id",rule.target());
                args.addProperty("mode","strict");
                args.addProperty("axis","y");
                args.addProperty("limit",1);
                prepared.put(rule,schematic(KikoSchematics.query(server,"compare_schematic",args,live)));
            }else if(rule.type().equals("warehouse")){
                if(warehouses.containsKey(rule.target()))continue;
                try {
                    var path=KikoTools.configuredPath("KIKO_MEMORY_DB",Path.of("kiko-memory.sqlite3"));
                    if(path!=null && Files.isRegularFile(path)){
                        try(var db=new JDBC().connect("jdbc:sqlite:"+path.toAbsolutePath(),new Properties())){
                            var info=KikoWarehouses.resolve(db,rule.target());
                            if(info!=null)warehouses.put(rule.target(),OpenAi.JSON.toJsonTree(info).getAsJsonObject());
                        }
                    }
                    if(!warehouses.containsKey(rule.target()))prepared.put(rule,Reading.unknown("找不到仓库"));
                }catch(java.sql.SQLException ex){
                    prepared.put(rule,Reading.unknown("仓库目录暂不可读"));
                }
            }
        }
        return server.submit(()->{
            if(!live.getAsBoolean())throw new CancellationException();
            var readings=new ArrayList<Reading>();
            var idle=idleState.get();
            for(var rule:rules) {
                if(!live.getAsBoolean())throw new CancellationException();
                try{
                    readings.add(prepared.computeIfAbsent(rule,r->read(server,r,warehouses.get(r.target()),idle)));
                }catch(RuntimeException ex){
                    // 一项不可用不应阻止“任一满足”中的其他条件生效。
                    LOG.debug("现场条件 {} 暂不可用",rule.type(),ex);
                    readings.add(Reading.unknown("现场读取失败"));
                }
            }
            return evaluate(rules,readings,mode);
        }).get(10,TimeUnit.SECONDS);
    }

    static Reading schematic(Map<String,?> data) {
        if(data.containsKey("error"))return Reading.unknown(String.valueOf(data.get("error")));
        if(!(data.get("total_errors") instanceof Number errors) ||
           !(data.get("unloaded_chunks") instanceof Number absent) || absent.intValue()!=0 ||
           !(data.get("unverified_counts") instanceof Map<?,?> missing) || !missing.isEmpty() ||
           !Set.of("match","different").contains(String.valueOf(data.get("status"))))
            return Reading.unknown("投影范围未完全加载或有未核实项目");
        return Reading.of(errors.intValue());
    }

    private static ServerPlayer player(MinecraftServer server,String target) {
        try { return server.getPlayerList().getPlayer(UUID.fromString(target)); }
        catch(IllegalArgumentException ignored){return server.getPlayerList().getPlayerByName(target);}
    }
    private static String item(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }
    private static int count(Container inventory,String id) {
        int n=0;
        for(int i=0;i<inventory.getContainerSize();i++){
            var stack=inventory.getItem(i);
            if(!stack.isEmpty() && item(stack).equals(id))n+=stack.getCount();
        }
        return n;
    }

    static Reading read(MinecraftServer server,Rule rule,JsonObject warehouse) {
        return read(server,rule,warehouse,null);
    }

    private static Reading read(MinecraftServer server,Rule rule,JsonObject warehouse,KikoPlayer.IdleState idle) {
        String type=rule.type(),target=rule.target(),id=rule.item();
        if(!id.isEmpty()){
            var key=Identifier.tryParse(id);
            if(key==null || !(type.equals("block")?BuiltInRegistries.BLOCK.containsKey(key):BuiltInRegistries.ITEM.containsKey(key)))
                return Reading.unknown("服务器未注册的 ID "+id);
        }
        var kiko=KikoPlayer.online(server);
        switch(type) {
            case "player_online" -> { return Reading.flag(player(server,target)!=null,""); }
            case "inventory" -> {
                if (kiko==null && idle!=null && needsPlayer(rule))
                    return new Reading(idle.items().getOrDefault(id,0).doubleValue(),"待命时的背包");
                ServerPlayer p=target.isBlank() || target.equalsIgnoreCase("Kiko")?kiko:player(server,target);
                if(p==null || !p.isAlive())return Reading.unknown("背包所属玩家当前不可用");
                return Reading.of(count(p.getInventory(),id));
            }
            case "equipment" -> {
                var slot=EquipmentSlot.valueOf(target.toUpperCase(Locale.ROOT));
                if (kiko==null && idle!=null) {
                    var actual=idle.equipment().get(slot);
                    return Reading.flag(actual.equals(id),"待命时装备 "+actual);
                }
                if(kiko==null || !kiko.isAlive())return Reading.unknown("麦泽未就绪");
                var stack=kiko.getItemBySlot(slot);
                String actual=stack.isEmpty()?"minecraft:air":item(stack);
                return Reading.flag(actual.equals(id),actual);
            }
            case "warehouse" -> {
                if(warehouse==null)return Reading.unknown("未找到仓库");
                var args=warehouse.deepCopy();
                args.addProperty("mode","summary");
                args.addProperty("item",id);
                var result=KikoWorld.readWarehouse(server.createCommandSourceStack(),args);
                if(result.containsKey("error"))return Reading.unknown(String.valueOf(result.get("error")));
                if(!(result.get("skipped_containers") instanceof Number skipped) || skipped.intValue()!=0 ||
                   !(result.get("totals") instanceof Map<?,?> totals))return Reading.unknown("仓库中存在无法核对的容器");
                return Reading.of(totals.get(id) instanceof Number n?n.intValue():0);
            }
        }
        var key=Identifier.tryParse(rule.dimension());
        var level=key==null?null:server.getLevel(ResourceKey.create(Registries.DIMENSION,key));
        if(level==null)return Reading.unknown("维度未加载");
        var pos=new BlockPos(rule.x(),rule.y(),rule.z());
        if(COORDINATES.contains(type) && !level.isInWorldBounds(pos))return Reading.unknown("坐标超出世界范围");
        if(type.equals("position")){
            if (kiko==null && idle!=null) {
                var point=idle.location();
                if(!point.dimension().equals(rule.dimension()))return Reading.unknown("麦泽所在维度不同");
                var at=BlockPos.containing(point.x(),point.y(),point.z());
                return new Reading(Math.sqrt(at.distSqr(pos)),"待命位置 "+at.toShortString());
            }
            if(kiko==null || !kiko.isAlive())return Reading.unknown("麦泽未就绪");
            if(kiko.level()!=level)return Reading.unknown("麦泽所在维度不同");
            return new Reading(Math.sqrt(kiko.blockPosition().distSqr(pos)),kiko.blockPosition().toShortString());
        }
        if(type.equals("weather")){
            String actual=level.isThundering()?"thunder":level.isRaining()?"rain":"clear";
            return Reading.flag(target.equals(actual) || (target.equals("rain") && level.isRaining()),actual);
        }
        if(type.equals("time"))return level.dimensionType().defaultClock().isEmpty()?
            Reading.unknown("该维度没有日夜时钟"):Reading.of(Math.floorMod(level.getDefaultClockTime(),24000));
        if(!level.isLoaded(pos))return Reading.unknown("目标所在区块未加载");
        return switch(type) {
            case "container" -> {
                var opened=KikoWorld.openContainer(level,pos,null,false);
                yield opened.error()!=null?Reading.unknown(opened.error()):Reading.of(count(opened.inventory(),id));
            }
            case "block" -> {
                String actual=BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
                yield Reading.flag(actual.equals(id),actual);
            }
            case "furnace" -> {
                if(!(level.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity furnace))
                    yield Reading.unknown("目标位置没有熔炉、烟熏炉或高炉");
                var output=furnace.getItem(2);
                if(!furnace.getItem(0).isEmpty())yield new Reading(0.0,"还有原料待烧");
                if(output.isEmpty())yield new Reading(0.0,"产物槽为空");
                yield new Reading(id.isEmpty() || id.equals(item(output))?(double)output.getCount():0.0,
                    item(output)+" × "+output.getCount());
            }
            default -> Reading.unknown("不支持的条件");
        };
    }
}
