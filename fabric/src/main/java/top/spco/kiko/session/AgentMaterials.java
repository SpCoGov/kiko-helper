package top.spco.kiko.session;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.world.KikoWorld;

import java.sql.SQLException;
import java.util.*;

/** 在服务端主线程重新开箱核实余量。双箱两侧共享一个预留标识。 */
final class AgentMaterials {
    private record Inventory(String resource,Container container) {
        int count(String item) {
            int available=0;
            for(int i=0;i<container.getContainerSize();i++) {
                var stack=container.getItem(i);
                if(!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(item))
                    available+=stack.getCount();
            }
            return available;
        }
    }
    private static Inventory inventory(KikoPlayer player,JsonObject args) {
        if(player==null)throw new IllegalArgumentException("麦泽尚未就位。");
        var level=player.level();
        var pos=new BlockPos(args.get("x").getAsInt(),args.get("y").getAsInt(),args.get("z").getAsInt());
        var opened=KikoWorld.openContainer(level,pos,player,true);
        if(opened.error()!=null)throw new IllegalArgumentException(opened.error());
        var state=level.getBlockState(pos);
        if(state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE)!=ChestType.SINGLE) {
            var mate=pos.relative(ChestBlock.getConnectedDirection(state));
            if(mate.compareTo(pos)<0) pos=mate;
        }
        return new Inventory(level.dimension().identifier()+"/"+pos.toShortString(),opened.inventory());
    }
    private static String key(JsonObject p) {
        var item=Identifier.tryParse(AgentStore.str(p,"item"));
        if(item==null || !BuiltInRegistries.ITEM.containsKey(item))throw new IllegalArgumentException("请指定物品 ID。");
        return item.toString();
    }
    static Object reserve(AgentStore store,AgentStore.Run run,KikoPlayer player,JsonObject p) throws SQLException {
        var inv=inventory(player,p);
        String item=key(p);
        int count=p.get("count").getAsInt();
        if(count<=0)throw new IllegalArgumentException("预留数量必须为正整数。");
        return Map.of("granted",store.reserve(run,inv.resource,item,inv.count(item),count),"resource",inv.resource);
    }

    /** 取货工具均同步修改容器。对照前后库存，兼容按槽位取货、批量请求和潜影盒。 */
    record Withdrawal(Inventory inventory,Map<String,Integer> before) {
        void settle(AgentStore store,AgentStore.Run run,Object response) throws SQLException {
            if(!(response instanceof Map<?,?> result) || result.containsKey("error"))return;
            Object total=result.containsKey("moved")?result.get("moved"):result.get("total_moved");
            if(!(total instanceof Number moved) || moved.longValue()<=0)return;
            var taken=new HashMap<String,Integer>();
            long sum=0;
            for(var e:before.entrySet()){
                int delta=e.getValue()-inventory.count(e.getKey());
                if(delta>0){taken.put(e.getKey(),delta);sum+=delta;}
            }
            // 无法与实际回执对应时保留预留，交由后续盘点确认。
            if(sum<=moved.longValue())store.consumeReserved(run,inventory.resource,taken);
        }
    }

    static Withdrawal check(AgentStore store,long task,KikoPlayer player,String tool,JsonObject p) throws SQLException {
        if(!Set.of("take_from_container","batch_take_from_container","container_shulker_transfer").contains(tool)
            || !store.hasReservations())return null;
        var inv=inventory(player,p);
        if(store.reservedByOther(task,inv.resource))checkOtherReservations(store,task,tool,p,inv);
        var before=new HashMap<String,Integer>();
        for(String item:store.reservedItems(task,inv.resource))before.put(item,inv.count(item));
        return before.isEmpty()?null:new Withdrawal(inv,before);
    }

    private static void checkOtherReservations(AgentStore store,long task,String tool,JsonObject p,Inventory inv) throws SQLException {
        if(tool.equals("container_shulker_transfer"))
            throw new IllegalArgumentException("其他任务已预留此容器物资，暂缓整盒转移。");
        var counts=new HashMap<String,Long>();
        if(tool.equals("take_from_container"))counts.put(key(p),AgentStore.num(p,"count"));
        else for(var row:p.getAsJsonArray("items")){
            var obj=row.getAsJsonObject();
            counts.merge(key(obj),AgentStore.num(obj,"count"),Long::sum);
        }
        for(var e:counts.entrySet()) {
            int free=store.free(task,inv.resource,e.getKey(),inv.count(e.getKey()));
            if(e.getValue()>free)throw new IllegalArgumentException("扣除其他任务的预留后，"+e.getKey()+" 可用 "+free+" 个，请调整数量。");
        }
    }
}
