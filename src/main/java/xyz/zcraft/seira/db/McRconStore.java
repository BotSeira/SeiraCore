package xyz.zcraft.seira.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public class McRconStore {
    public static void bindGroup(String groupId, String serverHost, int serverPort, String rconSecret, boolean allowAi) {
        SqliteDatabase.ensureInitialized();
        String sql = """
                INSERT INTO minecraft_rcons(group_id, server_host, server_port, rcon_secret, allow_ai, updated_at)
                VALUES(?, ?, ?, ?, ?, ?)
                ON CONFLICT(group_id) DO UPDATE SET
                    server_host = excluded.server_host,
                    server_port = excluded.server_port,
                    allow_ai = excluded.allow_ai,
                    rcon_secret = excluded.rcon_secret,
                    updated_at = excluded.updated_at
                """;

        try (Connection conn = SqliteDatabase.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, groupId);
            stmt.setString(2, serverHost);
            stmt.setInt(3, serverPort);
            stmt.setString(4, rconSecret);
            stmt.setInt(5, allowAi ? 1 : 0);
            stmt.setLong(6, System.currentTimeMillis());
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to bind group", e);
        }
    }

    public static void unbindGroup(String groupId) {
        SqliteDatabase.ensureInitialized();
        String sql = """
                DELETE FROM minecraft_rcons WHERE group_id = ?;
                """;

        try (Connection conn = SqliteDatabase.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, groupId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to unbind group", e);
        }
    }

    public static GroupRconConfig getGroupBoundServer(String groupId) {
        SqliteDatabase.ensureInitialized();
        String sql = """
                SELECT * FROM minecraft_rcons
                WHERE group_id = ?;
                """;

        try (var conn = SqliteDatabase.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, groupId);
            var rs = stmt.executeQuery();
            if (rs.next()) {
                return new GroupRconConfig(
                        rs.getString("group_id"),
                        rs.getString("server_host"),
                        rs.getInt("server_port"),
                        rs.getString("rcon_secret"),
                        rs.getInt("allow_ai") == 1,
                        rs.getLong("updated_at")
                );
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get group bound ID", e);
        }
        return null;
    }

    public static void createTablesIfNeeded(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS minecraft_rcons (
                        group_id            TEXT PRIMARY KEY,
                        server_host         TEXT NOT NULL,
                        server_port         INTEGER NOT NULL,
                        rcon_secret         TEXT NOT NULL,
                        allow_ai            INTEGER NOT NULL,
                        updated_at          BIGINT NOT NULL
                    );
                    """);
        }
    }

    public record GroupRconConfig(String groupId, String serverHost, int serverPort, String rconSecret, boolean allowAi,
                                  long updatedAt) {
    }
}
