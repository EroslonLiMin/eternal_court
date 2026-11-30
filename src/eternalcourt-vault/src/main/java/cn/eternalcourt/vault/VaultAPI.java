package cn.eternalcourt.vault;

import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Public API reserved for future Store / ArcartX Shop / NPC integration.
 * Allows external plugins to unlock warehouse pages or item categories seamlessly.
 */
public final class VaultAPI {
    private static EternalCourtVault plugin;

    static void init(EternalCourtVault instance) {
        plugin = instance;
    }

    public static int getMaxPages() {
        return plugin.getMaxPages();
    }

    public static VaultDatabase.PlayerProfile getProfile(UUID uuid) throws SQLException {
        return plugin.getDatabase().loadOrCreateProfile(uuid);
    }

    public static int setUnlockedPages(UUID uuid, int pages) throws SQLException {
        int clamped = Math.max(1, Math.min(plugin.getMaxPages(), pages));
        VaultDatabase.PlayerProfile old = plugin.getDatabase().loadOrCreateProfile(uuid);
        VaultDatabase.PlayerProfile updated = old.withPagesAndCategories(clamped, old.unlockedCategories());
        plugin.getDatabase().saveProfile(updated);
        plugin.getDatabase().logAudit(uuid, "SET_PAGES", 0, "pages=" + clamped);
        plugin.getGuiManager().refreshProfileCache(uuid, updated);
        return clamped;
    }

    public static int addUnlockedPages(UUID uuid, int delta) throws SQLException {
        VaultDatabase.PlayerProfile old = plugin.getDatabase().loadOrCreateProfile(uuid);
        return setUnlockedPages(uuid, old.unlockedPages() + delta);
    }

    public static boolean unlockCategory(UUID uuid, String categoryId) throws SQLException {
        VaultDatabase.PlayerProfile old = plugin.getDatabase().loadOrCreateProfile(uuid);
        Set<String> cats = new LinkedHashSet<>(old.unlockedCategories());
        boolean changed;
        if ("all".equalsIgnoreCase(categoryId)) {
            changed = false;
            for (CategoryMatcher.CategoryDef def : plugin.getCategoryMatcher().getAllCategories()) {
                changed |= cats.add(def.id());
            }
        } else {
            if (plugin.getCategoryMatcher().getCategory(categoryId) == null) return false;
            changed = cats.add(categoryId);
        }
        if (changed) {
            VaultDatabase.PlayerProfile updated = old.withPagesAndCategories(old.unlockedPages(), cats);
            plugin.getDatabase().saveProfile(updated);
            plugin.getDatabase().logAudit(uuid, "UNLOCK_CAT", 0, "cat=" + categoryId);
            plugin.getGuiManager().refreshProfileCache(uuid, updated);
        }
        return true;
    }

    public static boolean lockCategory(UUID uuid, String categoryId) throws SQLException {
        VaultDatabase.PlayerProfile old = plugin.getDatabase().loadOrCreateProfile(uuid);
        Set<String> cats = new LinkedHashSet<>(old.unlockedCategories());
        if ("all".equalsIgnoreCase(categoryId)) {
            cats.clear();
        } else {
            cats.remove(categoryId);
        }
        VaultDatabase.PlayerProfile updated = old.withPagesAndCategories(old.unlockedPages(), cats);
        plugin.getDatabase().saveProfile(updated);
        plugin.getDatabase().logAudit(uuid, "LOCK_CAT", 0, "cat=" + categoryId);
        plugin.getGuiManager().refreshProfileCache(uuid, updated);
        return true;
    }

    public static void openVault(Player player, int page) {
        plugin.getGuiManager().openPage(player, page);
    }
}
