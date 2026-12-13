package top.spco.kiko.tool;

import top.spco.kiko.world.KikoWarehouses;
import org.sqlite.JDBC;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 麦泽记忆库（{@code kiko-memory.sqlite3}）连接初始化器及地标/箱子别名（{@code locations} 表）持久化存储。
 */
final class KikoLocationStore {
    private static final Set<Path> INITIALIZED_MEMORY_FILES = ConcurrentHashMap.newKeySet();

    private KikoLocationStore() {}

    /**
     * 打开并按需初始化麦泽记忆 SQLite 数据库（含 {@code locations} 表及仓库表结构）。
     */
    static Connection openMemoryDatabase(Path memoryPath) throws SQLException {
        Path normalized = memoryPath.toAbsolutePath().normalize();
        boolean alreadyInit = false;
        try {
            alreadyInit = INITIALIZED_MEMORY_FILES.contains(normalized)
                && Files.isRegularFile(normalized)
                && Files.size(normalized) > 0L;
        } catch (IOException ignored) {
        }
        Connection db = new JDBC().connect("jdbc:sqlite:" + normalized, new Properties());
        try (var statement = db.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 5000");
            if (!alreadyInit) {
                statement.execute("PRAGMA journal_mode = WAL");
                statement.execute("""
                    CREATE TABLE IF NOT EXISTS locations (
                        name TEXT PRIMARY KEY NOT NULL,
                        kind TEXT NOT NULL CHECK (kind IN ('landmark', 'chest')),
                        dimension TEXT NOT NULL,
                        x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL
                    )
                    """);
                KikoWarehouses.init(db);
                INITIALIZED_MEMORY_FILES.add(normalized);
            }
            return db;
        } catch (SQLException | RuntimeException error) {
            try {
                db.close();
            } catch (SQLException closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    static List<KikoTools.Location> listLocations(Connection database) throws SQLException {
        List<KikoTools.Location> locations = new ArrayList<>();
        try (var query = database.prepareStatement("SELECT * FROM locations ORDER BY name");
             var rows = query.executeQuery()) {
            while (rows.next()) locations.add(readLocation(rows));
        }
        return locations;
    }

    static KikoTools.Location findLocation(Connection database, String name) throws SQLException {
        try (var query = database.prepareStatement("SELECT * FROM locations WHERE name = ?")) {
            query.setString(1, name);
            try (var rows = query.executeQuery()) {
                return rows.next() ? readLocation(rows) : null;
            }
        }
    }

    static Object remember(Connection database, KikoTools.Location location) throws SQLException {
        if (!location.name().matches("[\\p{L}\\p{N}_-]{1,32}")
            || !location.dimension().matches("[a-z0-9_.-]+:[a-z0-9/_.-]+")) {
            return KikoTools.error("别名须为 1–32 个字母、数字、汉字、下划线或连字符。维度须含命名空间。");
        }
        try (var update = database.prepareStatement("""
            INSERT INTO locations (name, kind, dimension, x, y, z) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(name) DO UPDATE SET kind = excluded.kind, dimension = excluded.dimension,
                x = excluded.x, y = excluded.y, z = excluded.z
            """)) {
            update.setString(1, location.name());
            update.setString(2, location.kind());
            update.setString(3, location.dimension());
            update.setInt(4, location.x());
            update.setInt(5, location.y());
            update.setInt(6, location.z());
            update.executeUpdate();
        }
        return Map.of("saved", location);
    }

    static boolean forget(Connection database, String name) throws SQLException {
        try (var delete = database.prepareStatement("DELETE FROM locations WHERE name = ?")) {
            delete.setString(1, name);
            return delete.executeUpdate() == 1;
        }
    }

    private static KikoTools.Location readLocation(ResultSet row) throws SQLException {
        return new KikoTools.Location(
            row.getString("name"),
            row.getString("kind"),
            row.getString("dimension"),
            row.getInt("x"),
            row.getInt("y"),
            row.getInt("z")
        );
    }
}
