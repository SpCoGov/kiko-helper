package top.spco.kiko;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.protocol.configuration.ServerConfigurationPacketListener;
import net.minecraft.network.protocol.login.ServerLoginPacketListener;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import top.spco.kiko.session.KikoConversations;
import top.spco.kiko.world.KikoWorld;

/**
 * 一次性的空服停机请求。命令与判定均在服务器线程执行，重启、手动停服和取消都不留下持久化标记。
 * 有人重新加入时恢复调度，保留请求直到下一次无人在线或管理员明确取消。
 */
final class KikoAutoStop {
    private static final Logger LOG = LogUtils.getLogger();
    private boolean armed;

    /** 与原版 stop 使用相同权限。重复开启仍然只登记一次。 */
    LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("autostop")
            .requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
            .executes(ctx -> configure(ctx.getSource(), true))
            .then(Commands.literal("on").executes(ctx -> configure(ctx.getSource(), true)))
            .then(Commands.literal("off").executes(ctx -> configure(ctx.getSource(), false)))
            .then(Commands.literal("status").executes(ctx -> {
                KikoMessages.send(ctx.getSource(), KikoMessages.info(armed
                    ? "已预约本次空服停机。等待真人离线和当前任务结束，可用 /kiko autostop off 取消。"
                    : "未预约空服停机。"));
                return 1;
            }));
    }

    private int configure(CommandSourceStack source, boolean enabled) {
        armed = enabled;
        KikoMessages.send(source, KikoMessages.info(enabled
            ? "已预约一次停服。真人全部离线且当前任务结束后，服务器将保存并停止。重启后失效。"
            : "已取消本次空服停机。"));
        return 1;
    }

    /** 即使在同一个 JVM 内重开存档，也不能继承上一次运行的请求。 */
    void reset() {
        armed = false;
    }

    /** 断线事件可能发生在原版将离线玩家移出列表之前。只在已预约且最后一个真人离开时保留本轮对话。 */
    boolean finishCurrentTurn(MinecraftServer server, ServerPlayer leaving) {
        return armed && KikoWorld.isRealPlayer(leaving) && !hasHuman(server, leaving);
    }

    private static boolean hasHuman(MinecraftServer server, ServerPlayer leaving) {
        for (var player : server.getPlayerList().getPlayers()) {
            if (player != leaving && KikoWorld.isRealPlayer(player)) return true;
        }
        return false;
    }

    /**
     * 在后台领取新任务之前检查。已开始登录或配置客户端的连接也有机会完成入服。
     *
     * @return 是否应暂停领取新的后台任务并等当前工作收尾
     */
    boolean tick(MinecraftServer server, KikoConversations chats) {
        if (!armed || !server.isRunning()) return false;
        if (hasHuman(server, null) || joining(server)) return false;
        if (!chats.hasActiveWork()) {
            armed = false;
            LOG.info("一次性空服停机条件已满足，正在保存并停止服务器。");
            // 与原版 /stop 相同，由主循环完成正常存档、关闭模组与退出。
            server.halt(false);
        }
        return true;
    }

    private static boolean joining(MinecraftServer server) {
        var listener = server.getConnection();
        if (listener == null) return false;
        var connections = listener.getConnections();
        synchronized (connections) {
            for (var connection : connections) {
                if (!connection.isConnected() || connection.isMemoryConnection()) continue;
                var handler = connection.getPacketListener();
                if (handler instanceof ServerLoginPacketListener || handler instanceof ServerConfigurationPacketListener)
                    return true;
            }
        }
        return false;
    }
}
