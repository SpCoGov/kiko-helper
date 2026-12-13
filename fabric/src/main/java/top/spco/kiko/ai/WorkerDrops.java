package top.spco.kiko.ai;

import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.slf4j.Logger;
import java.util.ArrayDeque;
import java.util.List;

/**
 * 工作分身下线时未成功落地的残留物品世界存档（{@link SavedData}）。
 *
 * <p>当分身所在区块尚未就绪或实体生成受阻时，将待掉落物品持久化至维度存档并在后续服务端刻定期重试投递。
 */
public final class WorkerDrops extends SavedData {
    private static final Logger LOG = LogUtils.getLogger();
    private record Drop(BlockPos pos, ItemStack stack) {
        static final Codec<Drop> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            BlockPos.CODEC.fieldOf("pos").forGetter(Drop::pos),
            ItemStack.CODEC.fieldOf("stack").forGetter(Drop::stack)
        ).apply(instance, Drop::new));
    }

    static final SavedDataType<WorkerDrops> TYPE = new SavedDataType<>(
        Identifier.fromNamespaceAndPath("kiko_helper", "worker_drops"), () -> new WorkerDrops(List.of()),
        Drop.CODEC.listOf().xmap(WorkerDrops::new, data -> List.copyOf(data.pending)).fieldOf("items").codec(),
        DataFixTypes.SAVED_DATA_COMMAND_STORAGE);
    private final ArrayDeque<Drop> pending;

    private WorkerDrops(List<Drop> items) { pending = new ArrayDeque<>(items); }

    static boolean spawn(ServerLevel level, BlockPos pos, ItemStack stack) {
        var entity = new ItemEntity(level, pos.getX() + 0.5, pos.getY() + 0.2, pos.getZ() + 0.5, stack.copy());
        entity.setDefaultPickUpDelay();
        try {
            return level.addFreshEntity(entity);
        } catch (RuntimeException failure) {
            LOG.warn("生成分身掉落物时出现异常：{}", pos, failure);
            return level.getEntity(entity.getUUID()) == entity;
        }
    }

    static void keep(SavedDataStorage storage, BlockPos pos, ItemStack stack) {
        var data = storage.computeIfAbsent(TYPE);
        data.pending.addLast(new Drop(pos.immutable(), stack.copy()));
        data.setDirty();
        stack.setCount(0);
    }

    public static void retry(ServerLevel level) {
        var data = level.getDataStorage().get(TYPE);
        if (data == null) return;
        int attempts = Math.min(16, data.pending.size());
        for (int i = 0; i < attempts; i++) {
            Drop next = data.pending.getFirst();
            if (level.hasChunkAt(next.pos) && spawn(level, next.pos, next.stack)) {
                data.pending.removeFirst();
                data.setDirty();
            } else {
                data.pending.addLast(data.pending.removeFirst());
            }
        }
    }
}
