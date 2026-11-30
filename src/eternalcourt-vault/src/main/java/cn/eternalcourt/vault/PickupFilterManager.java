package cn.eternalcourt.vault;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles ground pickup Blacklist (deny pickup into inventory or vault)
 * and Whitelist (auto-route picked items straight into unlocked warehouse pages).
 */
public final class PickupFilterManager implements Listener {
    public static final int GUI_SIZE = 54;
    public static final int LIST_SLOTS = 54;

    private final EternalCourtVault plugin;
    private final Set<UUID> editing = ConcurrentHashMap.newKeySet();

    public static final class FilterHolder implements InventoryHolder {
        final UUID owner;
        boolean whitelist;
        int viewRevision;
        List<VaultDatabase.FilterRule> displayedRules = List.of();
        Inventory inv;

        FilterHolder(UUID owner, boolean whitelist) {
            this.owner = owner;
            this.whitelist = whitelist;
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    public PickupFilterManager(EternalCourtVault plugin) {
        this.plugin = plugin;
    }

    public static String computeItemKey(ItemStack item) {
        if (item == null || item.getType().isAir()) return "";
        ItemMeta meta = item.getItemMeta();
        if (meta != null && meta.hasDisplayName() && meta.displayName() != null) {
            String plain = PlainTextComponentSerializer.plainText().serialize(meta.displayName()).trim();
            if (!plain.isEmpty()) {
                return "NAME:" + item.getType().name() + ":" + plain;
            }
        }
        return "MAT:" + item.getType().name();
    }

    public static VaultDatabase.FilterRule toFilterRule(ItemStack item) {
        String key = computeItemKey(item);
        String label = item.getType().name();
        ItemMeta meta = item.getItemMeta();
        if (meta != null && meta.hasDisplayName() && meta.displayName() != null) {
            String plain = PlainTextComponentSerializer.plainText().serialize(meta.displayName()).trim();
            if (!plain.isEmpty()) label = plain;
        }
        return new VaultDatabase.FilterRule(key, label, item.getType().name());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        VaultDatabase.PlayerProfile profile = plugin.getGuiManager().getCachedProfile(uuid);
        if (profile == null) return;

        ItemStack stack = event.getItem().getItemStack();
        String key = computeItemKey(stack);
        if (key.isEmpty()) return;

        // 1. Blacklist: completely prevent pickup into inventory or vault
        if (profile.hasBlacklistKey(key)) {
            event.setCancelled(true);
            return;
        }

        // 2. Whitelist: auto-deposit straight into warehouse without opening GUI
        if (!profile.hasWhitelistKey(key)) return;
        if (plugin.getHuskSyncHook().isPlayerTransferLocked(player)
                || plugin.getGuiManager().getActiveSession(uuid) != null) {
            // Do not fight active warehouse or transfer lock; allow normal pickup
            return;
        }

        event.setCancelled(true);
        ItemStack picked = stack.clone();
        event.getItem().remove();
        player.playSound(player.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.45f, 1.35f);

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String lockToken = plugin.getLockManager().tryAcquire(uuid);
            if (lockToken == null) {
                returnRemainderToPlayer(player, picked, false);
                return;
            }
            try {
                VaultDatabase.PlayerProfile fresh = plugin.getDatabase().loadOrCreateProfile(uuid);
                ItemStack rem = picked.clone();
                boolean anySaved = false;

                for (int p = 1; p <= fresh.unlockedPages() && rem.getAmount() > 0; p++) {
                    VaultDatabase.PageData pd = plugin.getDatabase().loadPage(uuid, p);
                    ItemStack[] items = pd.items();
                    boolean pageDirty = false;

                    // Pass 1: stack onto existing similar items
                    for (int s = 0; s < VaultDatabase.PAGE_SLOTS && rem.getAmount() > 0; s++) {
                        ItemStack cur = items[s];
                        if (cur != null && cur.isSimilar(rem) && cur.getAmount() < cur.getMaxStackSize()) {
                            int space = cur.getMaxStackSize() - cur.getAmount();
                            int move = Math.min(space, rem.getAmount());
                            cur.setAmount(cur.getAmount() + move);
                            rem.setAmount(rem.getAmount() - move);
                            pageDirty = true;
                        }
                    }
                    // Pass 2: place into empty slots
                    if (rem.getAmount() > 0) {
                        for (int s = 0; s < VaultDatabase.PAGE_SLOTS; s++) {
                            if (items[s] == null || items[s].getType().isAir()) {
                                items[s] = rem.clone();
                                rem.setAmount(0);
                                pageDirty = true;
                                break;
                            }
                        }
                    }

                    if (pageDirty) {
                        if (plugin.getDatabase().savePage(uuid, p, items, pd.version())) {
                            anySaved = true;
                        }
                    }
                }

                if (anySaved) {
                    plugin.getDatabase().logAudit(uuid, "AUTO_PICKUP", 0, "item=" + key);
                }

                if (rem.getAmount() > 0) {
                    returnRemainderToPlayer(player, rem, true);
                } else {
                    String itemName = toFilterRule(picked).label();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (player.isOnline()) {
                            player.sendActionBar(Component.text("✦ 白名单自动入库: " + itemName + " x" + picked.getAmount(),
                                    NamedTextColor.GREEN));
                        }
                    });
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Whitelist auto-pickup failed for " + player.getName() + ": " + e.getMessage());
                returnRemainderToPlayer(player, picked, false);
            } finally {
                plugin.getLockManager().release(uuid, lockToken);
            }
        });
    }

    private void returnRemainderToPlayer(Player player, ItemStack item, boolean warehouseFull) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(item);
            overflow.values().forEach(it -> player.getWorld().dropItemNaturally(player.getLocation(), it));
            if (warehouseFull) {
                player.sendActionBar(Component.text("⚠ 仓库已满，部分白名单物品已暂存背包", NamedTextColor.YELLOW));
            }
        });
    }

    public void addHeldItemToFilter(Player player, boolean isWhitelist) {
        ItemStack held = player.getInventory().getItemInMainHand();
        if (held.getType().isAir()) {
            player.sendMessage(Component.text("[永续王庭] 请先手持一件物品再添加到"
                    + (isWhitelist ? "白名单" : "黑名单") + "。", NamedTextColor.YELLOW));
            return;
        }
        VaultDatabase.FilterRule rule = toFilterRule(held);
        UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                VaultDatabase.PlayerProfile prof = plugin.getDatabase().loadOrCreateProfile(uuid);
                addRuleExclusive(prof, rule, isWhitelist);
                plugin.getDatabase().saveProfile(prof);
                plugin.getGuiManager().refreshProfileCache(uuid, prof);
                Bukkit.getScheduler().runTask(plugin, () ->
                        player.sendMessage(Component.text("[永续王庭] 已将 [" + rule.label() + "] 加入拾取"
                                + (isWhitelist ? "白名单（自动进仓）" : "黑名单（禁止拾取）") + "。", NamedTextColor.GREEN)));
            } catch (SQLException e) {
                plugin.getLogger().warning("Failed updating filter: " + e.getMessage());
            }
        });
    }

    public void clearCurrentFilter(Player player, boolean isWhitelist) {
        modifyFilterAsync(player, isWhitelist, prof -> {
            if (isWhitelist) prof.whitelist().clear();
            else prof.blacklist().clear();
        });
    }

    public boolean isEditing(UUID uuid) {
        return editing.contains(uuid);
    }

    public void openFilterGui(Player player, boolean isWhitelist) {
        UUID uuid = player.getUniqueId();
        Inventory previous = player.getOpenInventory().getTopInventory();
        if (editing.contains(uuid) || plugin.getGuiManager().showFilter(player, isWhitelist)) return;
        VaultDatabase.PlayerProfile cached = plugin.getGuiManager().getCachedProfile(uuid);
        if (cached != null) {
            renderAndOpenFilterGui(player, cached, isWhitelist);
            return;
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                VaultDatabase.PlayerProfile profile = plugin.getDatabase().loadOrCreateProfile(uuid);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!player.isOnline() || player.getOpenInventory().getTopInventory() != previous) return;
                    plugin.getGuiManager().refreshProfileCache(uuid, profile);
                    renderAndOpenFilterGui(player, profile, isWhitelist);
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("Failed opening filter GUI: " + e.getMessage());
            }
        });
    }

    private void renderAndOpenFilterGui(Player player, VaultDatabase.PlayerProfile prof, boolean isWhitelist) {
        Inventory current = player.getOpenInventory().getTopInventory();
        boolean reuse = current.getHolder() instanceof FilterHolder filter && filter.owner.equals(prof.uuid());
        Inventory inv;
        if (reuse) {
            ((FilterHolder) current.getHolder()).whitelist = isWhitelist;
            inv = current;
        } else {
            FilterHolder holder = new FilterHolder(prof.uuid(), isWhitelist);
            inv = Bukkit.createInventory(holder, GUI_SIZE, VaultClientUi.title(player, "永续王庭 · 拾取规则"));
            holder.inv = inv;
        }
        FilterHolder holder = (FilterHolder) inv.getHolder();
        holder.viewRevision = plugin.getGuiManager().newViewRevision();
        boolean nativeUi = VaultClientUi.supported(player);
        if (!reuse && nativeUi && player.openInventory(inv) == null) return;
        plugin.getGuiManager().sendFilterStatePacket(player, prof, holder);
        if (!reuse && !nativeUi) player.openInventory(inv);
    }

    static List<VaultDatabase.FilterRule> snapshotRules(VaultDatabase.PlayerProfile profile, boolean isWhitelist) {
        var rules = isWhitelist ? profile.whitelist() : profile.blacklist();
        return List.copyOf(rules.subList(0, Math.min(LIST_SLOTS, rules.size())));
    }

    static List<List<Object>> filterEntries(List<VaultDatabase.FilterRule> rules, boolean isWhitelist) {
        List<List<Object>> entries = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            var rule = rules.get(i);
            entries.add(List.of(i, ArcartXVaultBridge.itemIcon(ruleIcon(rule, isWhitelist)), rule.label()));
        }
        return entries;
    }

    private static ItemStack ruleIcon(VaultDatabase.FilterRule rule, boolean isWhitelist) {
        Material material = Material.matchMaterial(rule.icon());
        ItemStack icon = new ItemStack(material == null || material.isAir() ? Material.PAPER : material);
        icon.editMeta(meta -> {
            meta.displayName(Component.text(rule.label(), isWhitelist ? NamedTextColor.GREEN : NamedTextColor.RED)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(
                    Component.text(isWhitelist ? "拾取后自动入库" : "禁止拾取", NamedTextColor.GRAY),
                    Component.text("左键点击移除规则", NamedTextColor.YELLOW)));
        });
        return icon;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFilterClick(InventoryClickEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof FilterHolder) event.setCancelled(true);
    }

    void editSelectedRules(Player player, boolean isWhitelist, Set<Integer> slots,
                           List<VaultDatabase.FilterRule> displayedRules) {
        var view = player.getOpenInventory();
        Map<Integer, VaultDatabase.FilterRule> removals = new LinkedHashMap<>();
        Map<Integer, VaultDatabase.FilterRule> additions = new LinkedHashMap<>();
        Map<Integer, ItemStack> icons = new LinkedHashMap<>();
        for (int raw : slots) {
            if (raw < 0 || raw >= view.countSlots()) continue;
            if (raw < LIST_SLOTS) {
                if (raw < displayedRules.size()) {
                    removals.put(raw, displayedRules.get(raw));
                }
            } else if (raw >= GUI_SIZE) {
                ItemStack clicked = view.getItem(raw);
                if (clicked == null || clicked.getType().isAir()) continue;
                icons.put(raw, clicked.clone());
                additions.put(raw, toFilterRule(clicked));
            }
        }
        if (removals.isEmpty() && additions.isEmpty()) return;
        removals.forEach((raw, rule) -> icons.put(raw, ruleIcon(rule, isWhitelist)));
        List<ArcartXVaultBridge.ViewMove> moves = new ArrayList<>();
        modifyFilterAsync(player, isWhitelist, prof -> {
            List<VaultDatabase.FilterRule> target = isWhitelist ? prof.whitelist() : prof.blacklist();
            removals.forEach((raw, rule) -> {
                if (target.removeIf(existing -> existing.key().equals(rule.key()))) {
                    moves.add(new ArcartXVaultBridge.ViewMove(raw, raw, 0, 1, icons.get(raw)));
                }
            });
            additions.forEach((raw, rule) -> {
                int size = target.size();
                addRuleExclusive(prof, rule, isWhitelist);
                if (target.size() > size) moves.add(new ArcartXVaultBridge.ViewMove(raw, size, 1, 0, icons.get(raw)));
            });
        }, moves);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFilterDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof FilterHolder) {
            event.setCancelled(true);
        }
    }

    private interface ProfileMutator {
        void mutate(VaultDatabase.PlayerProfile profile);
    }

    private void modifyFilterAsync(Player player, boolean isWhitelist, ProfileMutator mutator) {
        modifyFilterAsync(player, isWhitelist, mutator, List.of());
    }

    private void modifyFilterAsync(Player player, boolean isWhitelist, ProfileMutator mutator,
                                   List<ArcartXVaultBridge.ViewMove> moves) {
        UUID uuid = player.getUniqueId();
        if (!editing.add(uuid)) return;
        Inventory previous = player.getOpenInventory().getTopInventory();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                VaultDatabase.PlayerProfile profile = plugin.getDatabase().loadOrCreateProfile(uuid);
                mutator.mutate(profile);
                plugin.getDatabase().saveProfile(profile);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    editing.remove(uuid);
                    if (!player.isOnline()) return;
                    plugin.getGuiManager().refreshProfileCache(uuid, profile);
                    if (player.getOpenInventory().getTopInventory() != previous) return;
                    ArcartXVaultBridge bridge = plugin.getArcartXBridge();
                    if (bridge != null && !VaultClientUi.supported(player)) bridge.sendViewMotion(player, moves);
                    if (plugin.getGuiManager().refreshFilter(player, isWhitelist)) {
                        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
                    } else if (previous.getHolder() instanceof FilterHolder holder && holder.whitelist == isWhitelist) {
                        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
                        renderAndOpenFilterGui(player, profile, isWhitelist);
                    }
                });
            } catch (Exception e) {
                editing.remove(uuid);
                plugin.getLogger().warning("Failed modifying filter list: " + e.getMessage());
            }
        });
    }

    private static void addRuleExclusive(VaultDatabase.PlayerProfile prof, VaultDatabase.FilterRule rule, boolean toWhitelist) {
        List<VaultDatabase.FilterRule> target = toWhitelist ? prof.whitelist() : prof.blacklist();
        List<VaultDatabase.FilterRule> other = toWhitelist ? prof.blacklist() : prof.whitelist();
        if (!containsKey(target, rule.key()) && target.size() < LIST_SLOTS) {
            removeByKey(other, rule.key());
            target.add(rule);
        }
    }

    private static boolean containsKey(List<VaultDatabase.FilterRule> list, String key) {
        for (VaultDatabase.FilterRule r : list) {
            if (key.equals(r.key())) return true;
        }
        return false;
    }

    private static void removeByKey(List<VaultDatabase.FilterRule> list, String key) {
        Iterator<VaultDatabase.FilterRule> it = list.iterator();
        while (it.hasNext()) {
            if (key.equals(it.next().key())) it.remove();
        }
    }
}
