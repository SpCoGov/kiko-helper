package top.spco.kiko.session;

import top.spco.kiko.config.KikoTelemetry;
import com.google.gson.Gson;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 异步遥测数据持久化写入器。
 *
 * <p>在独立单虚拟线程中将模型调用、工具回执与阶段耗时写入 SQLite；当数据库忙锁或暂不可用时，
 * 自动落盘至 {@code .pending/*.json} 备份文件并周期性幂等重放，避免阻塞主线程且防止丢数或重复计费。
 */
final class TelemetryWriter implements AutoCloseable {
    private record Entry(String owner, String name, long chat, long turn, KikoTelemetry.Batch calls) {}

    private static final Logger LOG = LogUtils.getLogger();
    private static final Gson JSON = new Gson();

    private final Path file;
    private final Path recovery;
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(
        Thread.ofVirtual().name("kiko-telemetry").factory());
    private final ArrayDeque<Entry> unsaved = new ArrayDeque<>();
    private boolean databaseUnavailable;

    TelemetryWriter(Path file) {
        this.file = file;
        this.recovery = file.resolveSibling(file.getFileName() + ".pending");
        writer.scheduleWithFixedDelay(this::retry, 0, 10, TimeUnit.SECONDS);
    }

    void submit(String owner, String name, long chat, long turn, KikoTelemetry telemetry) {
        var entry = new Entry(owner, name, chat, turn, telemetry.takeBatch());
        writer.execute(() -> save(entry));
    }

    private void save(Entry entry) {
        if (!databaseUnavailable) {
            boolean committed = false;
            try (var db = new KikoHistory(file)) {
                db.writeTelemetry(entry.owner, entry.name, entry.chat, entry.turn, entry.calls, null);
                committed = true;
                return;
            } catch (SQLException failure) {
                if (committed) {
                    LOG.warn("调用统计已提交，关闭数据库连接时出错", failure);
                    return;
                }
                // 标记数据库暂不可用，使队列后续批次直接快速落盘为备份文件，无需逐批等待 SQLite busy_timeout。
                databaseUnavailable = true;
                LOG.warn("调用统计写库失败，保存待重试批次", failure);
            }
        }
        try {
            Files.createDirectories(recovery);
            String id = UUID.randomUUID().toString();
            Path tmp = recovery.resolve(id + ".tmp");
            Files.writeString(tmp, JSON.toJson(entry));
            Path ready = recovery.resolve(id + ".json");
            try {
                Files.move(tmp, ready, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, ready);
            }
        } catch (IOException | RuntimeException failure) {
            unsaved.addLast(entry);
            LOG.error("调用统计备份写入失败，将保留内存批次并重试", failure);
        }
    }

    private void retry() {
        databaseUnavailable = false;
        int count = unsaved.size();
        for (int i = 0; i < count; i++) save(unsaved.removeFirst());
        if (!Files.isDirectory(recovery)) return;
        try (var files = Files.newDirectoryStream(recovery, "*.json"); var db = new KikoHistory(file)) {
            for (Path path : files) {
                try {
                    var entry = JSON.fromJson(Files.readString(path), Entry.class);
                    db.writeTelemetry(entry.owner, entry.name, entry.chat, entry.turn, entry.calls, path.getFileName().toString());
                    Files.delete(path);
                } catch (IOException | RuntimeException failure) {
                    LOG.error("无法恢复调用统计批次 {}", path, failure);
                }
            }
        } catch (IOException | SQLException failure) {
            databaseUnavailable = failure instanceof SQLException;
            LOG.warn("调用统计仍待恢复：{}", recovery, failure);
        }
    }

    @Override
    public void close() {
        writer.execute(this::retry);
        writer.shutdown();
        try {
            if (!writer.awaitTermination(3, TimeUnit.SECONDS)) {
                LOG.warn("等待调用统计后台线程退出超时（3 秒），未写入批次将在下次启动时从 {} 恢复", recovery);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!unsaved.isEmpty()) {
            LOG.error("关闭时仍有 {} 个调用统计批次无法写入数据库或备份目录 {}", unsaved.size(), recovery);
        }
    }
}
