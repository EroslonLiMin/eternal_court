package cn.eternalcourt.vault;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.inventory.ItemStack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Type;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class VaultDatabase {
    public static final int PAGE_SLOTS = 54;
    private static final Gson GSON = new Gson();
    private static final Type PAGE_NAMES_TYPE = new TypeToken<Map<Integer, String>>() {}.getType();
    private static final Type FILTER_LIST_TYPE = new TypeToken<List<FilterRule>>() {}.getType();

    public record FilterRule(String key, String label, String icon) {}

    public record PlayerProfile(
            UUID uuid,
            int unlockedPages,
            Set<String> unlockedCategories,
            Map<Integer, String> pageNames,
            Set<Integer> lockedSlots,
            List<FilterRule> whitelist,
            List<FilterRule> blacklist
    ) {
        public boolean hasWhitelistKey(String key) {
            if (key == null) return false;
            for (FilterRule r : whitelist) {
                if (key.equals(r.key())) return true;
            }
            return false;
        }

        public boolean hasBlacklistKey(String key) {
            if (key == null) return false;
            for (FilterRule r : blacklist) {
                if (key.equals(r.key())) return true;
            }
            return false;
        }

        public PlayerProfile withPagesAndCategories(int pages, Set<String> cats) {
            return new PlayerProfile(uuid, pages, cats, pageNames, lockedSlots, whitelist, blacklist);
        }
    }

    public record PageData(int pageIndex, ItemStack[] items, long version) {}

    public record InitialOpenData(PlayerProfile profile, int targetPage, PageData page) {}

    private final HikariDataSource dataSource;
    private final String serverId;
    private final int defaultUnlockedPages;
    private final Set<String> defaultUnlockedCategories;

    public VaultDatabase(FileConfiguration cfg) throws SQLException {
        this.serverId = cfg.getString("server-id", "zone-a");
        this.defaultUnlockedPages = Math.max(1, cfg.getInt("vault.default-unlocked-pages", 2));
        this.defaultUnlockedCategories = new LinkedHashSet<>(cfg.getStringList("vault.default-unlocked-categories"));

        HikariConfig hc = new HikariConfig();
        hc.setDriverClassName("cn.eternalcourt.vault.libs.mariadb.Driver");
        String host = cfg.getString("database.host", "127.0.0.1");
        int port = cfg.getInt("database.port", 3306);
        String db = cfg.getString("database.database", "ec_vault");
        hc.setJdbcUrl("jdbc:mariadb://" + host + ":" + port + "/" + db
                + "?useUnicode=true&characterEncoding=utf8&allowPublicKeyRetrieval=true&useSSL=false");
        hc.setUsername(cfg.getString("database.username", "ec_admin"));
        hc.setPassword(cfg.getString("database.password", ""));
        hc.setMaximumPoolSize(cfg.getInt("database.max-pool-size", 6));
        hc.setMinimumIdle(cfg.getInt("database.min-idle", 2));
        hc.setConnectionTimeout(5000);
        hc.setPoolName("EternalCourtVault-Pool");
        this.dataSource = new HikariDataSource(hc);
        initSchema();
    }

    private void initSchema() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS ec_vault_profiles (
                        player_uuid VARCHAR(36) NOT NULL PRIMARY KEY,
                        unlocked_pages INT NOT NULL DEFAULT 2,
                        unlocked_categories TEXT NOT NULL,
                        page_names TEXT NULL,
                        locked_slots TEXT NULL,
                        whitelist_items MEDIUMTEXT NULL,
                        blacklist_items MEDIUMTEXT NULL,
                        updated_at BIGINT NOT NULL
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
                    """);
            // Idempotent column migrations for existing tables
            st.execute("ALTER TABLE ec_vault_profiles ADD COLUMN IF NOT EXISTS page_names TEXT NULL;");
            st.execute("ALTER TABLE ec_vault_profiles ADD COLUMN IF NOT EXISTS locked_slots TEXT NULL;");
            st.execute("ALTER TABLE ec_vault_profiles ADD COLUMN IF NOT EXISTS whitelist_items MEDIUMTEXT NULL;");
            st.execute("ALTER TABLE ec_vault_profiles ADD COLUMN IF NOT EXISTS blacklist_items MEDIUMTEXT NULL;");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS ec_vault_pages (
                        player_uuid VARCHAR(36) NOT NULL,
                        page_index INT NOT NULL,
                        items_blob MEDIUMBLOB NOT NULL,
                        version BIGINT NOT NULL DEFAULT 1,
                        updated_at BIGINT NOT NULL,
                        PRIMARY KEY (player_uuid, page_index)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS ec_vault_audit (
                        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        player_uuid VARCHAR(36) NOT NULL,
                        server_id VARCHAR(32) NOT NULL,
                        action VARCHAR(32) NOT NULL,
                        page_index INT NOT NULL DEFAULT 0,
                        detail VARCHAR(255) DEFAULT '',
                        created_at BIGINT NOT NULL,
                        INDEX idx_vault_audit_uuid (player_uuid, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
                    """);
        }
    }

    public InitialOpenData loadInitialOpenData(UUID uuid, int requestedPage) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            PlayerProfile profile = loadOrCreateProfile(c, uuid);
            int targetPage = Math.max(1, Math.min(profile.unlockedPages(), requestedPage));
            PageData page = loadPage(c, uuid, targetPage);
            return new InitialOpenData(profile, targetPage, page);
        }
    }

    public PlayerProfile loadOrCreateProfile(UUID uuid) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return loadOrCreateProfile(c, uuid);
        }
    }

    private PlayerProfile loadOrCreateProfile(Connection c, UUID uuid) throws SQLException {
        String sel = """
                SELECT unlocked_pages, unlocked_categories, page_names, locked_slots, whitelist_items, blacklist_items
                FROM ec_vault_profiles WHERE player_uuid = ?
                """;
        try (PreparedStatement ps = c.prepareStatement(sel)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    int pages = rs.getInt(1);
                    Set<String> cats = parseCategories(rs.getString(2));
                    Map<Integer, String> pageNames = parsePageNames(rs.getString(3));
                    Set<Integer> lockedSlots = parseLockedSlots(rs.getString(4));
                    List<FilterRule> whitelist = parseFilterList(rs.getString(5));
                    List<FilterRule> blacklist = parseFilterList(rs.getString(6));
                    return new PlayerProfile(uuid, pages, cats, pageNames, lockedSlots, whitelist, blacklist);
                }
            }
            long now = System.currentTimeMillis();
            PlayerProfile fresh = new PlayerProfile(
                    uuid,
                    defaultUnlockedPages,
                    new LinkedHashSet<>(defaultUnlockedCategories),
                    new LinkedHashMap<>(),
                    new LinkedHashSet<>(),
                    new ArrayList<>(),
                    new ArrayList<>()
            );
            String ins = """
                    INSERT IGNORE INTO ec_vault_profiles
                    (player_uuid, unlocked_pages, unlocked_categories, page_names, locked_slots, whitelist_items, blacklist_items, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """;
            try (PreparedStatement ip = c.prepareStatement(ins)) {
                ip.setString(1, uuid.toString());
                ip.setInt(2, fresh.unlockedPages());
                ip.setString(3, joinCategories(fresh.unlockedCategories()));
                ip.setString(4, GSON.toJson(fresh.pageNames()));
                ip.setString(5, joinLockedSlots(fresh.lockedSlots()));
                ip.setString(6, GSON.toJson(fresh.whitelist()));
                ip.setString(7, GSON.toJson(fresh.blacklist()));
                ip.setLong(8, now);
                ip.executeUpdate();
            }
            return fresh;
        }
    }

    public void saveProfile(PlayerProfile profile) throws SQLException {
        String sql = """
                INSERT INTO ec_vault_profiles
                (player_uuid, unlocked_pages, unlocked_categories, page_names, locked_slots, whitelist_items, blacklist_items, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE unlocked_pages = VALUES(unlocked_pages),
                                        unlocked_categories = VALUES(unlocked_categories),
                                        page_names = VALUES(page_names),
                                        locked_slots = VALUES(locked_slots),
                                        whitelist_items = VALUES(whitelist_items),
                                        blacklist_items = VALUES(blacklist_items),
                                        updated_at = VALUES(updated_at)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, profile.uuid().toString());
            ps.setInt(2, profile.unlockedPages());
            ps.setString(3, joinCategories(profile.unlockedCategories()));
            ps.setString(4, GSON.toJson(profile.pageNames()));
            ps.setString(5, joinLockedSlots(profile.lockedSlots()));
            ps.setString(6, GSON.toJson(profile.whitelist()));
            ps.setString(7, GSON.toJson(profile.blacklist()));
            ps.setLong(8, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    public PageData loadPage(UUID uuid, int pageIndex) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return loadPage(c, uuid, pageIndex);
        }
    }

    private PageData loadPage(Connection c, UUID uuid, int pageIndex) throws SQLException {
        String sql = "SELECT items_blob, version FROM ec_vault_pages WHERE player_uuid = ? AND page_index = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, pageIndex);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    byte[] blob = rs.getBytes(1);
                    long version = rs.getLong(2);
                    return new PageData(pageIndex, deserializeItems(blob), version);
                }
            }
        }
        return new PageData(pageIndex, new ItemStack[PAGE_SLOTS], 0L);
    }

    public List<PageData> loadSearchPages(UUID uuid, int unlockedPages) throws SQLException {
        String sql = "SELECT page_index, items_blob, version FROM ec_vault_pages"
                + " WHERE player_uuid = ? AND page_index BETWEEN 1 AND ? ORDER BY page_index";
        List<PageData> pages = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, unlockedPages);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pages.add(new PageData(rs.getInt(1), deserializeItems(rs.getBytes(2)), rs.getLong(3)));
                }
            }
        }
        return pages;
    }

    public int countTotalUsedSlots(UUID uuid, int unlockedPages, int excludedPage) throws SQLException {
        int total = 0;
        String sql = "SELECT page_index, items_blob FROM ec_vault_pages WHERE player_uuid = ? AND page_index <= ? AND page_index <> ?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, unlockedPages);
            ps.setInt(3, excludedPage);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ItemStack[] items = deserializeItems(rs.getBytes(2));
                    for (ItemStack it : items) {
                        if (it != null && !it.getType().isAir()) total++;
                    }
                }
            }
        }
        return total;
    }

    public boolean savePage(UUID uuid, int pageIndex, ItemStack[] items, long expectedVersion) throws SQLException {
        byte[] blob = serializeItems(items);
        long now = System.currentTimeMillis();
        try (Connection c = dataSource.getConnection()) {
            if (expectedVersion == 0L) {
                String ins = "INSERT IGNORE INTO ec_vault_pages (player_uuid, page_index, items_blob, version, updated_at) VALUES (?, ?, ?, 1, ?)";
                try (PreparedStatement ps = c.prepareStatement(ins)) {
                    ps.setString(1, uuid.toString());
                    ps.setInt(2, pageIndex);
                    ps.setBytes(3, blob);
                    ps.setLong(4, now);
                    if (ps.executeUpdate() > 0) return true;
                }
            }
            String upd = "UPDATE ec_vault_pages SET items_blob = ?, version = version + 1, updated_at = ? WHERE player_uuid = ? AND page_index = ? AND version = ?";
            try (PreparedStatement ps = c.prepareStatement(upd)) {
                ps.setBytes(1, blob);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.setInt(4, pageIndex);
                ps.setLong(5, expectedVersion);
                return ps.executeUpdate() > 0;
            }
        }
    }

    public void logAudit(UUID uuid, String action, int pageIndex, String detail) {
        String sql = "INSERT INTO ec_vault_audit (player_uuid, server_id, action, page_index, detail, created_at) VALUES (?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setString(2, serverId);
            ps.setString(3, action);
            ps.setInt(4, pageIndex);
            ps.setString(5, detail != null && detail.length() > 250 ? detail.substring(0, 250) : detail);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    private static byte[] serializeItems(ItemStack[] items) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gzip = new GZIPOutputStream(baos);
             DataOutputStream dos = new DataOutputStream(gzip)) {
            dos.writeInt(PAGE_SLOTS);
            for (int i = 0; i < PAGE_SLOTS; i++) {
                ItemStack item = (items != null && i < items.length) ? items[i] : null;
                if (item == null || item.getType().isAir()) {
                    dos.writeInt(0);
                } else {
                    byte[] raw = item.serializeAsBytes();
                    dos.writeInt(raw.length);
                    dos.write(raw);
                }
            }
            dos.flush();
            gzip.finish();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize vault items", e);
        }
    }

    private static ItemStack[] deserializeItems(byte[] blob) {
        ItemStack[] result = new ItemStack[PAGE_SLOTS];
        if (blob == null || blob.length == 0) return result;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(blob);
             GZIPInputStream gzip = new GZIPInputStream(bais);
             DataInputStream dis = new DataInputStream(gzip)) {
            int count = Math.min(PAGE_SLOTS, dis.readInt());
            for (int i = 0; i < count; i++) {
                int len = dis.readInt();
                if (len > 0) {
                    byte[] raw = new byte[len];
                    dis.readFully(raw);
                    result[i] = ItemStack.deserializeBytes(raw);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to deserialize vault items", e);
        }
        return result;
    }

    private static Set<String> parseCategories(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return set;
        Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .forEach(set::add);
        return set;
    }

    private static String joinCategories(Set<String> cats) {
        return String.join(",", cats);
    }

    private static Map<Integer, String> parsePageNames(String raw) {
        if (raw == null || raw.isBlank()) return new LinkedHashMap<>();
        try {
            Map<Integer, String> parsed = GSON.fromJson(raw, PAGE_NAMES_TYPE);
            return parsed != null ? new LinkedHashMap<>(parsed) : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static Set<Integer> parseLockedSlots(String raw) {
        Set<Integer> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return set;
        for (String part : raw.split(",")) {
            try {
                int s = Integer.parseInt(part.trim());
                if (s >= 9 && s <= 35) set.add(s);
            } catch (NumberFormatException ignored) {
            }
        }
        return set;
    }

    private static String joinLockedSlots(Set<Integer> slots) {
        List<String> list = new ArrayList<>();
        for (Integer s : slots) list.add(String.valueOf(s));
        return String.join(",", list);
    }

    private static List<FilterRule> parseFilterList(String raw) {
        if (raw == null || raw.isBlank()) return new ArrayList<>();
        try {
            List<FilterRule> parsed = GSON.fromJson(raw, FILTER_LIST_TYPE);
            return parsed != null ? new ArrayList<>(parsed) : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
