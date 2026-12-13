package top.spco.kiko.ai;

import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.SavedDataStorage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * 工作分身紧急撤离遗留物品持久化存档（{@link WorkerDrops}）读写校验。
 */
public final class WorkerDropsChecks {
    private WorkerDropsChecks() {}

    public static void check(Path root) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path folder = Files.createTempDirectory(root, "worker-drops");
        var registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        try {
            // 将未能交接给麦泽或丢出的分身物品暂存进世界 SavedData 并清空原物品栈
            try (var disk = new SavedDataStorage(folder, DataFixers.getDataFixer(), registries)) {
                var left = new ItemStack(Items.IRON_INGOT, 4);
                WorkerDrops.keep(disk, new BlockPos(1, 64, -9), left);
                assert left.isEmpty();
            }
            // 重新加载磁盘存档并验证物品种类、数量与坐标完整恢复
            try (var disk = new SavedDataStorage(folder, DataFixers.getDataFixer(), registries)) {
                var restored = disk.get(WorkerDrops.TYPE);
                assert restored != null;
                var tree = WorkerDrops.TYPE.codec().encodeStart(registries.createSerializationContext(JsonOps.INSTANCE), restored)
                    .getOrThrow().getAsJsonObject().getAsJsonArray("items");
                var drop = tree.get(0).getAsJsonObject();
                assert tree.size() == 1 && drop.getAsJsonObject("stack").get("count").getAsInt() == 4 : tree;
                assert drop.getAsJsonObject("stack").get("id").getAsString().equals("minecraft:iron_ingot");
                assert drop.getAsJsonArray("pos").get(2).getAsInt() == -9;
            }
        } finally {
            try (var all = Files.walk(folder)) {
                for (Path path : all.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }
}
