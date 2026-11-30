package cn.eternalcourt.gate;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.mindrot.jbcrypt.BCrypt;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AuthDatabase {
    private final HikariDataSource dataSource;
    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "ec-gate-db");
        t.setDaemon(true);
        return t;
    });

    public record AccountRecord(String usernameLower, String username, String uuid, String passwordHash, String lastZone) {}

    public AuthDatabase(GateConfig cfg) throws SQLException {
        HikariConfig hc = new HikariConfig();
        hc.setDriverClassName("cn.eternalcourt.gate.libs.mariadb.Driver");
        hc.setJdbcUrl("jdbc:mariadb://" + cfg.dbHost + ":" + cfg.dbPort + "/" + cfg.dbName
                + "?useUnicode=true&characterEncoding=utf8&allowPublicKeyRetrieval=true&useSSL=false");
        hc.setUsername(cfg.dbUser);
        hc.setPassword(cfg.dbPassword);
        hc.setMaximumPoolSize(cfg.dbMaxPoolSize);
        hc.setMinimumIdle(cfg.dbMinIdle);
        hc.setConnectionTimeout(5000);
        hc.setPoolName("EternalCourtGate-Pool");
        this.dataSource = new HikariDataSource(hc);
        initSchema();
    }

    private void initSchema() throws SQLException {
        String ddl = """
                CREATE TABLE IF NOT EXISTS ec_gate_accounts (
                    username_lower VARCHAR(32) NOT NULL PRIMARY KEY,
                    username VARCHAR(32) NOT NULL,
                    uuid VARCHAR(36) NOT NULL,
                    password_hash VARCHAR(100) NOT NULL,
                    last_zone VARCHAR(64) DEFAULT '',
                    last_ip VARCHAR(64) DEFAULT '',
                    reg_time BIGINT NOT NULL,
                    last_login_time BIGINT NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
                """;
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
        }
    }

    public CompletableFuture<Optional<AccountRecord>> findAccount(String username) {
        String key = username.toLowerCase(Locale.ROOT);
        return CompletableFuture.supplyAsync(() -> {
            String sql = "SELECT username_lower, username, uuid, password_hash, last_zone FROM ec_gate_accounts WHERE username_lower = ?";
            try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new AccountRecord(
                                rs.getString(1), rs.getString(2), rs.getString(3),
                                rs.getString(4), rs.getString(5)
                        ));
                    }
                    return Optional.empty();
                }
            } catch (SQLException e) {
                throw new RuntimeException("Failed to query account " + username, e);
            }
        }, executor);
    }

    public CompletableFuture<Boolean> registerAccount(String username, UUID uuid, String plainPassword, String zoneId, String ip) {
        String key = username.toLowerCase(Locale.ROOT);
        return CompletableFuture.supplyAsync(() -> {
            String hash = BCrypt.hashpw(plainPassword, BCrypt.gensalt(10));
            long now = System.currentTimeMillis();
            String sql = "INSERT IGNORE INTO ec_gate_accounts (username_lower, username, uuid, password_hash, last_zone, last_ip, reg_time, last_login_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, key);
                ps.setString(2, username);
                ps.setString(3, uuid.toString());
                ps.setString(4, hash);
                ps.setString(5, zoneId);
                ps.setString(6, ip);
                ps.setLong(7, now);
                ps.setLong(8, now);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new RuntimeException("Failed to register account " + username, e);
            }
        }, executor);
    }

    public CompletableFuture<Boolean> verifyAndTouchLogin(String username, String plainPassword, String zoneId, String ip) {
        String key = username.toLowerCase(Locale.ROOT);
        return CompletableFuture.supplyAsync(() -> {
            String sel = "SELECT password_hash FROM ec_gate_accounts WHERE username_lower = ?";
            try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sel)) {
                ps.setString(1, key);
                String hash;
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return false;
                    hash = rs.getString(1);
                }
                if (!BCrypt.checkpw(plainPassword, hash)) {
                    return false;
                }
                String upd = "UPDATE ec_gate_accounts SET last_zone = ?, last_ip = ?, last_login_time = ? WHERE username_lower = ?";
                try (PreparedStatement up = c.prepareStatement(upd)) {
                    up.setString(1, zoneId);
                    up.setString(2, ip);
                    up.setLong(3, System.currentTimeMillis());
                    up.setString(4, key);
                    up.executeUpdate();
                }
                return true;
            } catch (SQLException e) {
                throw new RuntimeException("Failed to verify account " + username, e);
            }
        }, executor);
    }

    public void close() {
        executor.shutdownNow();
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
