package cn.eternalcourt.vault;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public final class VaultPlaceholderExpansion extends PlaceholderExpansion {
    private final EternalCourtVault plugin;

    public VaultPlaceholderExpansion(EternalCourtVault plugin) {
        this.plugin = plugin;
    }

    @Override
    public @NotNull String getIdentifier() { return "ecvault"; }

    @Override
    public @NotNull String getAuthor() { return "EternalCourt"; }

    @Override
    public @NotNull String getVersion() { return "1.1.0"; }

    @Override
    public boolean persist() { return true; }

    @Override
    public @Nullable String onPlaceholderRequest(Player player, @NotNull String params) {
        if (player == null) return "";
        VaultDatabase.PlayerProfile profile = plugin.getGuiManager().getCachedProfile(player.getUniqueId());
        VaultGuiManager.ActiveSession session = plugin.getGuiManager().getActiveSession(player.getUniqueId());
        int unlockedPages = profile != null ? profile.unlockedPages()
                : plugin.getConfig().getInt("vault.default-unlocked-pages", 2);

        switch (params.toLowerCase()) {
            case "max_pages": return String.valueOf(plugin.getMaxPages());
            case "page": return session != null ? String.valueOf(session.currentPage) : "1";
            case "unlocked_pages": return String.valueOf(unlockedPages);
            case "page_used": return session != null ? String.valueOf(session.getCurrentPageUsed()) : "0";
            case "page_cap": return String.valueOf(VaultGuiManager.STORAGE_SLOTS);
            case "total_used": return session != null ? String.valueOf(plugin.getGuiManager().getTotalUsed(session)) : "0";
            case "total_cap": return String.valueOf(unlockedPages * VaultGuiManager.STORAGE_SLOTS);
            case "search_query": return session != null && session.searchQuery != null ? session.searchQuery : "";
            case "active_category": return session != null && session.searchCategoryId != null ? session.searchCategoryId : "";
            case "unlocked_categories": return profile != null ? String.valueOf(profile.unlockedCategories().size()) : "0";
            default:
                if (params.toLowerCase().startsWith("cat_unlocked_")) {
                    String catId = params.substring("cat_unlocked_".length());
                    boolean unlocked = profile != null && profile.unlockedCategories().contains(catId);
                    return String.valueOf(unlocked);
                }
                return null;
        }
    }
}
