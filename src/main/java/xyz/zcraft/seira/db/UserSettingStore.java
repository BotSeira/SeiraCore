package xyz.zcraft.seira.db;

import lombok.Getter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.*;
import java.util.HashMap;
import java.util.Map;

public final class UserSettingStore {
    private static final Logger LOG = LogManager.getLogger(UserSettingStore.class);

    public static void createTablesIfNeeded(Connection connection) throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS user_settings (
                    open_id TEXT NOT NULL,
                    setting_key TEXT NOT NULL,
                    setting_value TEXT NOT NULL,
                    PRIMARY KEY (open_id, setting_key)
                )
                """;

        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    public static void setSetting(String openId, UserSetting setting, String value) {
        final String key = setting.getKey();
        String sql = """
                INSERT INTO user_settings (open_id, setting_key, setting_value)
                VALUES (?, ?, ?)
                ON CONFLICT(open_id, setting_key)
                DO UPDATE SET setting_value = excluded.setting_value
                """;

        try (Connection c = SqliteDatabase.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, openId);
            ps.setString(2, key);
            ps.setString(3, value);
            ps.executeUpdate();
        } catch (SQLException exception) {
            LOG.error("Failed to set setting {} for {}", setting.key, openId, exception);
            throw new RuntimeException("Failed to set setting", exception);
        }
    }

    public static String getSetting(String openId, UserSetting setting) {
        final String key = setting.getKey();
        final String defaultValue = setting.getDefaultValue();

        String sql = """
                SELECT setting_value FROM user_settings
                WHERE open_id = ? AND setting_key = ?
                """;

        try (Connection c = SqliteDatabase.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, openId);
            ps.setString(2, key);

            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("setting_value") : defaultValue;
            }
        } catch (SQLException exception) {
            LOG.error("Failed to get setting {} for {}", setting.key, openId, exception);
            throw new RuntimeException("Failed to get setting", exception);
        }
    }

    public static Map<String, String> getAllSettings(String openId) {
        String sql = """
                SELECT setting_key, setting_value FROM user_settings
                WHERE open_id = ?
                """;

        Map<String, String> settings = new HashMap<>();

        try (Connection c = SqliteDatabase.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, openId);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    settings.put(
                            rs.getString("setting_key"),
                            rs.getString("setting_value")
                    );
                }
            }
        } catch (SQLException exception) {
            LOG.error("Failed to get settings for {}", openId, exception);
            throw new RuntimeException("Failed to get settings", exception);
        }

        return settings;
    }

    public static void removeSetting(String openId, UserSetting setting) {
        final String key = setting.getKey();

        String sql = """
                DELETE FROM user_settings
                WHERE open_id = ? AND setting_key = ?
                """;

        try (Connection c = SqliteDatabase.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, openId);
            ps.setString(2, key);
            ps.executeUpdate();
        } catch (SQLException exception) {
            LOG.error("Failed to remove setting {} for {}", setting.key, openId, exception);
            throw new RuntimeException("Failed to remove setting", exception);
        }
    }

    @Getter
    public enum UserSetting {
        REPLAY_SKIN("replay_skin", "default");

        private final String key;
        private final String defaultValue;

        UserSetting(String key, String defaultValue) {
            this.key = key;
            this.defaultValue = defaultValue;
        }
    }
}

