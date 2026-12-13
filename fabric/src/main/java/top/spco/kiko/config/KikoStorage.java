package top.spco.kiko.config;

import top.spco.kiko.session.KikoHistory;
import com.google.gson.JsonObject;
import org.sqlite.JDBC;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.util.Properties;
import java.util.Set;

/**
 * 统计磁盘分区可用容量、麦泽 SQLite 数据库（含 WAL/SHM 与空闲碎片页）、配置目录及关联目录占用。
 */
public final class KikoStorage {
    private static final long CACHE_TTL_MILLIS = 15_000L;
    private static final int MAX_WALK_FILES = 20_000;

    private record Cached(long computedAt, JsonObject payload) {}
    private record DirSize(long bytes, int files, boolean exists, boolean truncated) {}

    /**
     * 待巡检的各项服务端数据与目录路径集合。
     */
    public record Paths(
        Path rootDir,
        Path chatsDb,
        Path memoryDb,
        Path configDir,
        Path quotaSnapshot,
        Path syncmaticaDir,
        Path logsDir
    ) {}

    private volatile Cached cached;

    /**
     * 获取磁盘与数据库占用快照（默认带 15 秒缓存，传入 {@code forceRefresh=true} 时立即重算）。
     */
    public synchronized JsonObject inspect(Paths paths, boolean forceRefresh, long nowMillis) {
        Cached prev = cached;
        if (!forceRefresh && prev != null && nowMillis - prev.computedAt < CACHE_TTL_MILLIS) {
            return prev.payload.deepCopy();
        }
        JsonObject report = compute(paths, nowMillis);
        cached = new Cached(nowMillis, report);
        return report.deepCopy();
    }

    /**
     * 立即扫描并计算全部存储指标。
     */
    public static JsonObject compute(Paths paths, long nowMillis) {
        var out = new JsonObject();
        out.addProperty("measuredAt", nowMillis);

        // 1. 所在磁盘分区总容量与剩余空间
        var partition = new JsonObject();
        try {
            Path anchor = paths.rootDir() != null ? paths.rootDir().toAbsolutePath() : Path.of("").toAbsolutePath();
            while (anchor != null && !Files.exists(anchor)) {
                anchor = anchor.getParent();
            }
            if (anchor != null) {
                FileStore store = Files.getFileStore(anchor);
                long total = store.getTotalSpace();
                long usable = store.getUsableSpace();
                long unallocated = store.getUnallocatedSpace();
                long used = Math.max(0L, total - unallocated);
                partition.addProperty("totalBytes", total);
                partition.addProperty("usedBytes", used);
                partition.addProperty("usableBytes", usable);
                partition.addProperty("usedPercent", total > 0 ? Math.round((used * 1000.0) / total) / 10.0 : 0.0);
                partition.addProperty("lowSpace",
                    usable > 0 && (usable < 5L * 1024 * 1024 * 1024 || (total > 0 && usable * 10 < total)));
            }
        } catch (IOException | SecurityException _) {
        }
        out.add("partition", partition);

        // 2. 对话历史与调用遥测 SQLite 数据库
        var kiko = new JsonObject();
        long kikoTotal = 0L;

        var chatsDbJson = sqliteFileInfo(paths.chatsDb());
        kikoTotal += chatsDbJson.get("totalBytes").getAsLong();
        if (paths.chatsDb() != null && Files.isRegularFile(paths.chatsDb())) {
            try (var history = new KikoHistory(paths.chatsDb())) {
                var stats = history.databaseStats();
                long dataBytes = Math.max(0L, stats.pageCount() - stats.freelistCount()) * stats.pageSize();
                long freeBytes = stats.freelistCount() * stats.pageSize();
                chatsDbJson.addProperty("sqliteDataBytes", dataBytes);
                chatsDbJson.addProperty("sqliteFreeBytes", freeBytes);
                var rows = new JsonObject();
                rows.addProperty("chats", stats.chatCount());
                rows.addProperty("turns", stats.turnCount());
                rows.addProperty("chatNotes", stats.noteCount());
                rows.addProperty("modelCalls", stats.modelCallCount());
                rows.addProperty("toolCalls", stats.toolCallCount());
                chatsDbJson.add("rows", rows);
            } catch (SQLException _) {
            }
        }
        kiko.add("chatsDb", chatsDbJson);

        // 3. 共享地标与仓库区域 SQLite 数据库
        var memoryDbJson = sqliteFileInfo(paths.memoryDb());
        kikoTotal += memoryDbJson.get("totalBytes").getAsLong();
        if (paths.memoryDb() != null && Files.isRegularFile(paths.memoryDb())) {
            memoryDbJson.addProperty("locationCount", countLocations(paths.memoryDb()));
        } else {
            memoryDbJson.addProperty("locationCount", 0);
        }
        kiko.add("memoryDb", memoryDbJson);

        // 4. 配置文件与自定义技能目录（ai.toml、service.toml、skills/）
        var configJson = new JsonObject();
        long configFilesBytes = 0L;
        DirSize skillsSize = new DirSize(0, 0, false, false);
        if (paths.configDir() != null && Files.exists(paths.configDir())) {
            configFilesBytes += fileSize(paths.configDir().resolve("ai.toml"));
            configFilesBytes += fileSize(paths.configDir().resolve("service.toml"));
            configFilesBytes += fileSize(paths.configDir().resolve("ai.properties"));
            configFilesBytes += fileSize(paths.configDir().resolve("service.properties"));
            skillsSize = walkDir(paths.configDir().resolve("skills"), MAX_WALK_FILES);
        }
        long configTotal = configFilesBytes + skillsSize.bytes();
        configJson.addProperty("configFilesBytes", configFilesBytes);
        configJson.addProperty("skillsBytes", skillsSize.bytes());
        configJson.addProperty("skillFiles", skillsSize.files());
        configJson.addProperty("totalBytes", configTotal);
        kikoTotal += configTotal;
        kiko.add("config", configJson);

        long snapshotBytes = paths.quotaSnapshot() != null ? fileSize(paths.quotaSnapshot()) : 0L;
        if (snapshotBytes > 0) {
            kiko.addProperty("quotaSnapshotBytes", snapshotBytes);
            kikoTotal += snapshotBytes;
        }
        kiko.addProperty("totalBytes", kikoTotal);
        out.add("kiko", kiko);

        // 5. 关联服务端目录（Syncmatica 投影目录与服务端日志目录）
        var related = new JsonObject();
        related.add("syncmatica", dirToJson(walkDir(paths.syncmaticaDir(), MAX_WALK_FILES)));
        related.add("logs", dirToJson(walkDir(paths.logsDir(), MAX_WALK_FILES)));
        out.add("related", related);

        return out;
    }

    private static JsonObject sqliteFileInfo(Path dbFile) {
        var info = new JsonObject();
        if (dbFile == null) {
            info.addProperty("exists", false);
            info.addProperty("fileName", "");
            info.addProperty("mainBytes", 0L);
            info.addProperty("walBytes", 0L);
            info.addProperty("shmBytes", 0L);
            info.addProperty("totalBytes", 0L);
            return info;
        }
        String name = dbFile.getFileName() != null ? dbFile.getFileName().toString() : dbFile.toString();
        long main = fileSize(dbFile);
        long wal = fileSize(dbFile.resolveSibling(name + "-wal"));
        long shm = fileSize(dbFile.resolveSibling(name + "-shm"));
        info.addProperty("exists", Files.isRegularFile(dbFile));
        info.addProperty("fileName", name);
        info.addProperty("mainBytes", main);
        info.addProperty("walBytes", wal);
        info.addProperty("shmBytes", shm);
        info.addProperty("totalBytes", main + wal + shm);
        return info;
    }

    private static long countLocations(Path memoryDb) {
        if (memoryDb == null || !Files.isRegularFile(memoryDb, LinkOption.NOFOLLOW_LINKS)) {
            return 0L;
        }
        try (var conn = new JDBC().connect("jdbc:sqlite:" + memoryDb.toAbsolutePath(), new Properties());
             var stmt = conn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout = 2000");
            try (var rs = stmt.executeQuery("SELECT count(*) FROM locations")) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException _) {
            return 0L;
        }
    }

    private static JsonObject dirToJson(DirSize dir) {
        var json = new JsonObject();
        json.addProperty("exists", dir.exists());
        json.addProperty("bytes", dir.bytes());
        json.addProperty("files", dir.files());
        json.addProperty("truncated", dir.truncated());
        return json;
    }

    private static long fileSize(Path file) {
        try {
            return file != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : 0L;
        } catch (IOException | SecurityException _) {
            return 0L;
        }
    }

    private static DirSize walkDir(Path dir, int maxFiles) {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return new DirSize(0L, 0, false, false);
        }
        long[] bytes = {0L};
        int[] files = {0};
        boolean[] truncated = {false};
        try {
            Files.walkFileTree(dir, Set.of(), 8, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        bytes[0] += attrs.size();
                        if (++files[0] >= maxFiles) {
                            truncated[0] = true;
                            return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | SecurityException _) {
        }
        return new DirSize(bytes[0], files[0], true, truncated[0]);
    }
}
