package cn.eternalcourt.vault;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import priv.seventeen.artist.overture.api.OvertureAPI;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Classifies items by Overture ID, material, or existing name and lore rules.
 */
public final class CategoryMatcher {
    public record CategoryDef(
            String id,
            String name,
            Material icon,
            int slot,
            List<String> materialPatterns,
            List<String> overtureIds,
            List<String> itemKeywords,
            List<String> loreKeywords,
            boolean catchAll
    ) {}

    private final Map<String, CategoryDef> categories = new LinkedHashMap<>();

    public CategoryMatcher(File categoriesFile) {
        reload(categoriesFile);
    }

    public void reload(File file) {
        categories.clear();
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection root = yml.getConfigurationSection("categories");
        if (root == null) return;
        for (String id : root.getKeys(false)) {
            ConfigurationSection sec = root.getConfigurationSection(id);
            if (sec == null) continue;
            Material icon = Material.matchMaterial(sec.getString("icon", "CHEST"));
            if (icon == null) icon = Material.CHEST;
            List<String> itemKeywords = sec.getStringList("item-keywords");
            if (!sec.contains("item-keywords")) itemKeywords = sec.getStringList("neige-keywords");
            categories.put(id, new CategoryDef(
                    id,
                    sec.getString("name", id),
                    icon,
                    sec.getInt("slot", 46),
                    sec.getStringList("materials"),
                    sec.getStringList("overture-ids"),
                    itemKeywords,
                    sec.getStringList("lore-keywords"),
                    sec.getBoolean("catch-all", false)
            ));
        }
    }

    public List<CategoryDef> getAllCategories() {
        return new ArrayList<>(categories.values());
    }

    public CategoryDef getCategory(String id) {
        return categories.get(id);
    }

    public String classify(ItemStack item) {
        if (item == null || item.getType().isAir()) return "";
        String overtureId = overtureId(item);
        if (overtureId != null) {
            for (CategoryDef def : categories.values()) {
                if (!def.catchAll() && def.overtureIds().contains(overtureId)) return def.id();
            }
        }
        String matName = item.getType().name();
        String pdcBlob = extractPdcText(item).toLowerCase(Locale.ROOT);
        String loreBlob = extractLoreText(item).toLowerCase(Locale.ROOT);
        String catchAllId = "misc";

        for (CategoryDef def : categories.values()) {
            if (def.catchAll()) {
                catchAllId = def.id();
                continue;
            }
            if (matchesAnyKeyword(pdcBlob, def.itemKeywords())) return def.id();
            if (matchesAnyKeyword(loreBlob, def.loreKeywords())) return def.id();
            if (matchesAnyMaterial(matName, def.materialPatterns())) return def.id();
        }
        return catchAllId;
    }

    // A read of the supplied stack's NBT, also used on private stacks loaded by vault search.
    static String overtureId(ItemStack item) {
        if (!item.hasItemMeta() || !Bukkit.getPluginManager().isPluginEnabled("Overture")) return null;
        return OvertureAPI.getOvertureId(item);
    }

    public int getCategoryOrder(String catId) {
        int idx = 0;
        for (String k : categories.keySet()) {
            if (k.equals(catId)) return idx;
            idx++;
        }
        return 999;
    }

    private static boolean matchesAnyMaterial(String matName, List<String> patterns) {
        for (String p : patterns) {
            if (p == null || p.isEmpty()) continue;
            if (p.startsWith("*") && matName.endsWith(p.substring(1))) return true;
            if (p.endsWith("*") && matName.startsWith(p.substring(0, p.length() - 1))) return true;
            if (matName.equalsIgnoreCase(p)) return true;
        }
        return false;
    }

    private static boolean matchesAnyKeyword(String haystack, List<String> keywords) {
        if (haystack.isEmpty() || keywords.isEmpty()) return false;
        for (String kw : keywords) {
            if (kw != null && !kw.isEmpty() && haystack.contains(kw.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String extractPdcText(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return "";
        StringBuilder sb = new StringBuilder();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        for (NamespacedKey key : pdc.getKeys()) {
            sb.append(key.asString()).append(' ');
        }
        if (meta.hasDisplayName() && meta.displayName() != null) {
            sb.append(PlainTextComponentSerializer.plainText().serialize(meta.displayName())).append(' ');
        }
        return sb.toString();
    }

    private static String extractLoreText(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        if (meta == null || !meta.hasLore() || meta.lore() == null) return "";
        StringBuilder sb = new StringBuilder();
        for (var line : meta.lore()) {
            sb.append(PlainTextComponentSerializer.plainText().serialize(line)).append('\n');
        }
        return sb.toString();
    }
}
