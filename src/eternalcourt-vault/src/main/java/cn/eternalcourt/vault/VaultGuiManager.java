package cn.eternalcourt.vault;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.jetbrains.annotations.NotNull;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class VaultGuiManager implements Listener, PluginMessageListener {
    public static final String CHANNEL = "eternalcourt:vault";
    public static final int GUI_SIZE = 54;
    public static final int STORAGE_SLOTS = VaultDatabase.PAGE_SLOTS; // All 54 slots are real storage!

    private final EternalCourtVault plugin;
    private final Set<UUID> opening = ConcurrentHashMap.newKeySet();
    // Start the database read immediately. Bukkit's async scheduler would first wait
    // for a server tick, then the inventory open would wait for a second tick.
    private final ThreadPoolExecutor openWorker = new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "EternalCourtVault-open");
                thread.setDaemon(true);
                return thread;
            });
    private final Map<UUID, ActiveSession> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, VaultDatabase.PlayerProfile> profileCache = new ConcurrentHashMap<>();
    private int nextViewRevision;

    public static final class VaultHolder implements InventoryHolder {
        final UUID owner;
        Inventory inv;

        VaultHolder(UUID owner) {
            this.owner = owner;
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    public record SearchMatch(int sourcePage, int sourceSlot, ItemStack originalItem) {}

    private record SortedStack(ItemStack item, List<Integer> sources) {}

    public static final class ActiveSession {
        final UUID uuid;
        final String lockToken;
        VaultDatabase.PlayerProfile profile;
        int currentPage;
        long currentVersion;
        Inventory currentInv;
        boolean switching = false;
        boolean closed;
        // Keep the active warehouse page while the rule panel is showing.
        ItemStack[] parkedView;
        Boolean filterWhitelist;
        List<VaultDatabase.FilterRule> displayedRules = List.of();
        boolean closing;
        int reopenPage;
        ItemStack[] savedItems;
        int searchPage;
        int viewRevision;
        long capacityCheckedAt;
        boolean countingCapacity;
        volatile int cachedOtherPagesUsed;
        // Non-null when viewing cross-page category or keyword search
        String searchCategoryId = null;
        String searchQuery = "";
        String pendingSearch;
        List<SearchMatch> searchMatches = List.of();

        ActiveSession(UUID uuid, String lockToken, VaultDatabase.PlayerProfile profile, int page, long version) {
            this.uuid = uuid;
            this.lockToken = lockToken;
            this.profile = profile;
            this.currentPage = page;
            this.currentVersion = version;
        }

        public boolean isSearchView() {
            return (searchCategoryId != null && !searchCategoryId.isEmpty())
                    || (searchQuery != null && !searchQuery.isEmpty());
        }

        public int getCurrentPageUsed() {
            if (currentInv == null || isSearchView()) return 0;
            int count = 0;
            for (int i = 0; i < STORAGE_SLOTS; i++) {
                ItemStack it = parkedView == null ? currentInv.getItem(i) : parkedView[i];
                if (it != null && !it.getType().isAir()) count++;
            }
            return count;
        }

        public int getTotalUsed() {
            return cachedOtherPagesUsed + getCurrentPageUsed();
        }
    }

    public VaultGuiManager(EternalCourtVault plugin) {
        this.plugin = plugin;
        openWorker.allowCoreThreadTimeOut(true);
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::renewAllLocks, 100L, 100L);
        long saveTicks = Math.max(200L, plugin.getConfig().getInt("vault.auto-save-interval-seconds", 30) * 20L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::autoSaveAllOpenSessions, saveTicks, saveTicks);
    }

    public VaultDatabase.PlayerProfile getCachedProfile(UUID uuid) {
        return profileCache.get(uuid);
    }

    public ActiveSession getActiveSession(UUID uuid) {
        return sessions.get(uuid);
    }

    public void refreshProfileCache(UUID uuid, VaultDatabase.PlayerProfile profile) {
        profileCache.put(uuid, profile);
        ActiveSession s = sessions.get(uuid);
        if (s != null) {
            s.profile = profile;
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null && isViewing(player, s) && s.filterWhitelist == null) sendStatePacket(player, s);
            });
        }
    }

    public void openPage(Player player, int requestedPage) {
        UUID uuid = player.getUniqueId();
        if (plugin.getHuskSyncHook().isPlayerTransferLocked(player)) {
            player.sendMessage(Component.text("[永续王庭] 跨服数据同步中，请稍后再打开仓库。", NamedTextColor.RED));
            return;
        }

        ActiveSession existing = sessions.get(uuid);
        if (existing != null) {
            if (existing.closed) {
                existing.reopenPage = Math.max(1, requestedPage);
            } else if (existing.filterWhitelist == null
                    || restoreVault(player, existing)) {
                switchToPageInternal(player, existing, requestedPage);
            }
            return;
        }

        if (!opening.add(uuid)) return;
        try {
            openWorker.execute(() -> loadInitialPage(player, requestedPage));
        } catch (RejectedExecutionException e) {
            opening.remove(uuid);
            player.sendMessage(Component.text("[永续王庭] 仓库请求较多，请稍后重试。", NamedTextColor.YELLOW));
        }
    }

    private void loadInitialPage(Player player, int requestedPage) {
        UUID uuid = player.getUniqueId();
        String lockToken;
        try {
            lockToken = plugin.getLockManager().tryAcquire(uuid);
        } catch (Exception e) {
            opening.remove(uuid);
            plugin.getLogger().warning("Failed acquiring vault lock for " + uuid + ": " + e.getMessage());
            Bukkit.getScheduler().runTask(plugin, () ->
                    player.sendMessage(Component.text("[永续王庭] 仓库连接失败，请稍后重试。", NamedTextColor.RED)));
            return;
        }
        if (lockToken == null) {
            opening.remove(uuid);
            Bukkit.getScheduler().runTask(plugin, () ->
                    player.sendMessage(Component.text("[永续王庭] 仓库正在另一分区同步保存中，请稍后重试。", NamedTextColor.YELLOW)));
            return;
        }
        try {
            VaultDatabase.InitialOpenData data = plugin.getDatabase().loadInitialOpenData(uuid, requestedPage);
            VaultDatabase.PlayerProfile profile = data.profile();
            int targetPage = data.targetPage();
            VaultDatabase.PageData page = data.page();
            Bukkit.getScheduler().runTask(plugin, () -> {
                opening.remove(uuid);
                if (!player.isOnline() || plugin.getHuskSyncHook().isPlayerTransferLocked(player)) {
                    releaseAsync(uuid, lockToken);
                    return;
                }
                profileCache.put(uuid, profile);
                ActiveSession session = new ActiveSession(uuid, lockToken, profile, targetPage, page.version());
                sessions.put(uuid, session);
                showPage(player, session, page);
            });
        } catch (Exception e) {
            plugin.getLockManager().release(uuid, lockToken);
            opening.remove(uuid);
            plugin.getLogger().severe("Failed to open vault for " + player.getName() + ": " + e.getMessage());
            Bukkit.getScheduler().runTask(plugin, () ->
                    player.sendMessage(Component.text("[永续王庭] 仓库加载失败，请联系管理员。", NamedTextColor.RED)));
        }
    }

    private void releaseAsync(UUID uuid, String token) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> plugin.getLockManager().release(uuid, token));
    }

    private boolean isViewing(Player player, ActiveSession session) {
        return !session.closed && sessions.get(session.uuid) == session && player.isOnline()
                && player.getOpenInventory().getTopInventory() == session.currentInv;
    }

    @Override
    public void onPluginMessageReceived(@NotNull String channel, @NotNull Player player, byte @NotNull [] message) {
        if (!CHANNEL.equals(channel)) return;
        try {
            String raw = new String(message, StandardCharsets.UTF_8);
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            if (json.has("args")) {
                List<String> args = new ArrayList<>();
                for (var arg : json.getAsJsonArray("args")) args.add(arg.getAsString());
                handleArcartXAction(player, json.get("action").getAsString(), args);
            } else {
                handleClientJsonAction(player, json);
            }
        } catch (Exception ignored) {
        }
    }

    public void handleClientAction(Player player, String action, String arg) {
        JsonObject json = new JsonObject();
        json.addProperty("action", action);
        if (arg != null && !arg.isEmpty()) {
            json.addProperty("query", arg);
            json.addProperty("categoryId", arg);
            json.addProperty("name", arg);
            try { json.addProperty("page", Integer.parseInt(arg)); } catch (NumberFormatException ignored) {}
            try { json.addProperty("slot", Integer.parseInt(arg)); } catch (NumberFormatException ignored) {}
        }
        handleClientJsonAction(player, json);
    }

    public void handleArcartXAction(Player player, String action, List<String> args) {
        if (action == null || action.isEmpty()) return;
        String upper = action.toUpperCase(Locale.ROOT);
        if ("VIEW_CLICK".equals(upper) || "VIEW_SHIFT".equals(upper)) {
            handlePreviewAction(player, args, "VIEW_SHIFT".equals(upper));
            return;
        }
        if ("SYNC".equals(upper)) {
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof PickupFilterManager.FilterHolder fh) {
                VaultDatabase.PlayerProfile prof = profileCache.get(player.getUniqueId());
                if (prof != null) sendFilterStatePacket(player, prof, fh);
                return;
            }
            ActiveSession session = sessions.get(player.getUniqueId());
            if (session != null && isViewing(player, session)) sendStatePacket(player, session);
            return;
        }
        if ("CLOSE".equals(upper)) {
            Inventory top = player.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof VaultHolder || top.getHolder() instanceof PickupFilterManager.FilterHolder) {
                player.closeInventory();
            }
            return;
        }
        if ("PREV_PAGE".equals(upper) || "NEXT_PAGE".equals(upper)) {
            ActiveSession session = sessions.get(player.getUniqueId());
            if (session == null || session.switching || session.filterWhitelist != null || !isViewing(player, session)) return;
            int delta = "PREV_PAGE".equals(upper) ? -1 : 1;
            if (session.isSearchView()) {
                int resultPage = session.searchPage + delta;
                if (resultPage < 0) {
                    switchToPageInternal(player, session, session.currentPage);
                } else if (resultPage * STORAGE_SLOTS < session.searchMatches.size()) {
                    session.searchPage = resultPage;
                    session.viewRevision = newViewRevision();
                    sendStatePacket(player, session);
                }
                return;
            }
            int target = Math.max(1, Math.min(session.profile.unlockedPages(), session.currentPage + delta));
            if (target != session.currentPage) {
                switchToPageInternal(player, session, target);
            }
            return;
        }
        if ("RENAME_PAGE".equals(upper)) {
            JsonObject json = new JsonObject();
            json.addProperty("action", "RENAME_PAGE");
            if (args.size() >= 2) {
                try { json.addProperty("page", Integer.parseInt(args.get(0))); } catch (NumberFormatException ignored) {}
                json.addProperty("name", args.get(1));
            } else if (args.size() == 1) {
                json.addProperty("name", args.get(0));
            }
            handleClientJsonAction(player, json);
            return;
        }
        String arg0 = args.isEmpty() ? "" : args.get(0);
        handleClientAction(player, upper, arg0);
    }

    private void handlePreviewAction(Player player, List<String> args, boolean sweep) {
        if (args.size() != 2 || args.get(1).length() > 269 || !player.getItemOnCursor().getType().isAir()) return;
        int revision;
        Set<Integer> slots = new LinkedHashSet<>();
        try {
            revision = Integer.parseInt(args.get(0));
            for (String slot : args.get(1).split(",")) {
                int raw = Integer.parseInt(slot);
                if (raw < 0 || raw >= STORAGE_SLOTS + 36) return;
                slots.add(raw);
            }
        } catch (NumberFormatException e) {
            return;
        }
        if (slots.isEmpty() || (!sweep && slots.size() != 1)) return;
        boolean upperGrid = slots.iterator().next() < STORAGE_SLOTS;
        if (slots.stream().anyMatch(slot -> (slot < STORAGE_SLOTS) != upperGrid)) return;
        var view = player.getOpenInventory();
        if (view.getTopInventory().getHolder() instanceof PickupFilterManager.FilterHolder holder
                && holder.owner.equals(player.getUniqueId()) && revision == holder.viewRevision) {
            plugin.getPickupFilterManager().editSelectedRules(player, holder.whitelist, slots, holder.displayedRules);
            return;
        }
        ActiveSession session = sessions.get(player.getUniqueId());
        if (session == null || !isViewing(player, session) || session.switching || revision != session.viewRevision) return;
        if (session.filterWhitelist != null) {
            plugin.getPickupFilterManager().editSelectedRules(player, session.filterWhitelist, slots, session.displayedRules);
        } else if (session.isSearchView()) {
            if (upperGrid) {
                withdrawFromSearchMatches(player, session, slots);
            } else if (sweep && session.searchCategoryId != null) {
                depositToCategory(player, session, slots);
            }
        }
    }

    private void handleClientJsonAction(Player player, JsonObject json) {
        String action = json.has("action") ? json.get("action").getAsString() : "";
        String upperAction = action.toUpperCase(Locale.ROOT);

        if (player.getOpenInventory().getTopInventory().getHolder() instanceof PickupFilterManager.FilterHolder filterHolder) {
            switch (upperAction) {
                case "RETURN_VAULT" -> {
                    if (!plugin.getPickupFilterManager().isEditing(player.getUniqueId())) openPage(player, 1);
                }
                case "OPEN_BLACKLIST" -> plugin.getPickupFilterManager().openFilterGui(player, false);
                case "OPEN_WHITELIST" -> plugin.getPickupFilterManager().openFilterGui(player, true);
                case "CLEAR_FILTER" -> plugin.getPickupFilterManager().clearCurrentFilter(player, filterHolder.whitelist);
                default -> { /* ignore */ }
            }
            return;
        }

        ActiveSession session = sessions.get(player.getUniqueId());
        if (session == null || !isViewing(player, session)) return;

        if ("SEARCH".equals(upperAction) && session.filterWhitelist == null) {
            String query = json.has("query") ? json.get("query").getAsString().strip() : "";
            if (query.length() > 36) query = query.substring(0, 36);
            requestKeywordSearch(player, session, query);
            return;
        }
        if (session.switching) return;

        if (session.filterWhitelist != null) {
            switch (upperAction) {
                case "RETURN_VAULT" -> restoreVault(player, session);
                case "OPEN_BLACKLIST" -> showFilter(player, false);
                case "OPEN_WHITELIST" -> showFilter(player, true);
                case "CLEAR_FILTER" -> plugin.getPickupFilterManager().clearCurrentFilter(player, session.filterWhitelist);
                default -> { }
            }
            return;
        }

        switch (upperAction) {
            case "PAGE" -> {
                if (!json.has("page")) return;
                int target = json.get("page").getAsInt();
                if (target < 1 || target > session.profile.unlockedPages()) {
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
                    player.sendMessage(Component.text("[永续王庭] 第 " + target + " 页尚未解锁（当前已解锁 "
                            + session.profile.unlockedPages() + "/" + plugin.getMaxPages() + " 页）。", NamedTextColor.YELLOW));
                    return;
                }
                switchToPageInternal(player, session, target);
            }
            case "RETURN_NORMAL" -> switchToPageInternal(player, session, session.currentPage);
            case "SORT" -> {
                if (session.isSearchView()) {
                    player.sendMessage(Component.text("[永续王庭] 请先退出搜索/分类检索视图再整理当前页。", NamedTextColor.YELLOW));
                    return;
                }
                sortCurrentPage(player, session);
            }
            case "DEPOSIT_ALL" -> {
                if (session.isSearchView()) {
                    player.sendMessage(Component.text("[永续王庭] 请先返回普通仓库页再一键存入。", NamedTextColor.YELLOW));
                    return;
                }
                depositFromInventory(player, session, false);
            }
            case "DEPOSIT_MATCH" -> {
                if (session.isSearchView()) {
                    player.sendMessage(Component.text("[永续王庭] 请先返回普通仓库页再快速堆叠存入。", NamedTextColor.YELLOW));
                    return;
                }
                depositFromInventory(player, session, true);
            }
            case "CATEGORY" -> {
                String catId = json.has("categoryId") ? json.get("categoryId").getAsString().trim() : "";
                if (catId.isEmpty() || "all".equalsIgnoreCase(catId)) {
                    switchToPageInternal(player, session, session.currentPage);
                    return;
                }
                CategoryMatcher.CategoryDef def = plugin.getCategoryMatcher().getCategory(catId);
                if (def == null) return;
                if (!session.profile.unlockedCategories().contains(catId)) {
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
                    player.sendMessage(Component.text("[永续王庭] 分类 [" + def.name() + "] 尚未解锁，后续可在商店购买解锁。", NamedTextColor.RED));
                    return;
                }
                openSearchView(player, session, catId, "");
            }
            case "RENAME_PAGE" -> {
                int targetPage = json.has("page") ? json.get("page").getAsInt() : session.currentPage;
                if (targetPage < 1 || targetPage > session.profile.unlockedPages()) return;
                String rawName = json.has("name") ? json.get("name").getAsString().trim() : "";
                if (rawName.length() > 16) rawName = rawName.substring(0, 16);
                if (rawName.isEmpty()) {
                    session.profile.pageNames().remove(targetPage);
                } else {
                    session.profile.pageNames().put(targetPage, rawName);
                }
                VaultDatabase.PlayerProfile profCopy = session.profile;
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                    try {
                        plugin.getDatabase().saveProfile(profCopy);
                        plugin.getDatabase().logAudit(profCopy.uuid(), "RENAME_PAGE", targetPage,
                                profCopy.pageNames().getOrDefault(targetPage, ""));
                    } catch (SQLException ignored) {
                    }
                });
                player.playSound(player.getLocation(), Sound.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 0.7f, 1.2f);
                sendStatePacket(player, session);
            }
            case "TOGGLE_LOCK_SLOT" -> {
                if (!json.has("slot")) return;
                int rawSlot = json.get("slot").getAsInt();
                // Accept both Container slot (54..80) and Bukkit inventory slot (9..35)
                int slot = (rawSlot >= 54 && rawSlot <= 80) ? (rawSlot - 45) : rawSlot;
                if (slot < 9 || slot > 35) return;
                boolean locked;
                if (session.profile.lockedSlots().contains(slot)) {
                    session.profile.lockedSlots().remove(slot);
                    locked = false;
                } else {
                    session.profile.lockedSlots().add(slot);
                    locked = true;
                }
                VaultDatabase.PlayerProfile profCopy = session.profile;
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                    try {
                        plugin.getDatabase().saveProfile(profCopy);
                    } catch (SQLException ignored) {
                    }
                });
                player.playSound(player.getLocation(), locked ? Sound.BLOCK_CHAIN_PLACE : Sound.BLOCK_CHAIN_BREAK, 0.6f, 1.3f);
                sendStatePacket(player, session);
            }
            case "OPEN_BLACKLIST", "OPEN_WHITELIST" -> showFilter(player, "OPEN_WHITELIST".equals(upperAction));
            default -> { /* ignore */ }
        }
    }

    boolean showFilter(Player player, boolean isWhitelist) {
        ActiveSession session = sessions.get(player.getUniqueId());
        if (session == null || !isViewing(player, session)) return false;
        if (session.switching || !player.getItemOnCursor().getType().isAir()
                || plugin.getPickupFilterManager().isEditing(session.uuid)) return true;
        if (session.filterWhitelist == null && !session.isSearchView()) {
            session.parkedView = extractStorageSlots(session.currentInv);
            session.currentInv.clear();
        }
        session.filterWhitelist = isWhitelist;
        refreshFilter(player, isWhitelist);
        return true;
    }

    boolean refreshFilter(Player player, boolean isWhitelist) {
        ActiveSession session = sessions.get(player.getUniqueId());
        if (session == null || !isViewing(player, session)
                || !Boolean.valueOf(isWhitelist).equals(session.filterWhitelist)) return false;
        session.viewRevision = newViewRevision();
        sendSessionState(player, session);
        return true;
    }

    private boolean restoreVault(Player player, ActiveSession session) {
        if (session.switching || !isViewing(player, session)
                || plugin.getPickupFilterManager().isEditing(session.uuid)) return false;
        if (session.parkedView != null) session.currentInv.setContents(session.parkedView);
        session.parkedView = null;
        session.filterWhitelist = null;
        session.viewRevision = newViewRevision();
        sendSessionState(player, session);
        return true;
    }

    private void switchToPageInternal(Player player, ActiveSession session, int targetPage) {
        if (session.switching || !isViewing(player, session)) return;
        int clamped = Math.max(1, Math.min(session.profile.unlockedPages(), targetPage));
        if (!session.isSearchView() && clamped == session.currentPage) {
            sendStatePacket(player, session);
            return;
        }
        loadView(player, session, clamped, null, "");
    }

    public void openSearchView(Player player, ActiveSession session, String categoryId, String keyword) {
        loadView(player, session, session.currentPage, categoryId, keyword.trim());
    }

    private void requestKeywordSearch(Player player, ActiveSession session, String query) {
        if (session.switching) {
            session.pendingSearch = query;
        } else if (session.searchCategoryId == null && query.equals(session.searchQuery)) {
            sendStatePacket(player, session);
        } else {
            loadView(player, session, session.currentPage, null, query);
        }
    }

    private void loadView(Player player, ActiveSession session, int page, String category, String query) {
        if (!player.getItemOnCursor().getType().isAir()) return;
        int previousPage = session.currentPage;
        long version = session.currentVersion;
        ItemStack[] snapshot = dirtyPage(session);
        int unlockedPages = session.profile.unlockedPages();
        boolean search = category != null || !query.isEmpty();
        session.switching = true;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            boolean saved = false;
            try {
                if (snapshot != null) {
                    savePage(session.uuid, previousPage, snapshot, version);
                    saved = true;
                }
                if (search) {
                    String lowerQuery = query.toLowerCase(Locale.ROOT);
                    List<SearchMatch> matches = new ArrayList<>();
                    boolean localized = lowerQuery.chars().anyMatch(c -> c > 127);
                    for (VaultDatabase.PageData data : plugin.getDatabase().loadSearchPages(session.uuid, unlockedPages)) {
                        for (int slot = 0; slot < STORAGE_SLOTS; slot++) {
                            ItemStack item = data.items()[slot];
                            if (item == null || item.getType().isAir()) continue;
                            if (category != null && !category.equals(plugin.getCategoryMatcher().classify(item))) continue;
                            if (!lowerQuery.isEmpty() && !matchesKeyword(item, lowerQuery, localized)) continue;
                            matches.add(new SearchMatch(data.pageIndex(), slot, item));
                        }
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (snapshot != null) acknowledgeSave(session, snapshot, version);
                        if (isViewing(player, session) && session.pendingSearch == null) {
                            session.capacityCheckedAt = 0;
                            session.searchCategoryId = category;
                            session.searchQuery = query;
                            session.searchMatches = matches;
                            session.searchPage = 0;
                            session.currentInv.clear();
                            session.viewRevision = newViewRevision();
                            sendStatePacket(player, session);
                        }
                        finishOperation(player, session);
                    });
                } else {
                    VaultDatabase.PageData next = plugin.getDatabase().loadPage(session.uuid, page);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (isViewing(player, session)) {
                            session.searchCategoryId = null;
                            session.searchQuery = "";
                            session.searchPage = 0;
                            session.searchMatches = List.of();
                            session.currentPage = page;
                            showPage(player, session, next);
                        } else if (snapshot != null) {
                            acknowledgeSave(session, snapshot, version);
                        }
                        finishOperation(player, session);
                    });
                }
            } catch (Exception e) {
                boolean pageSaved = saved;
                operationFailed(player, session, e, pageSaved ? snapshot : null, version);
            }
        });
    }

    private List<List<Object>> searchEntries(ActiveSession session) {
        List<List<Object>> entries = new ArrayList<>();
        int first = session.searchPage * STORAGE_SLOTS;
        for (int slot = 0; slot < STORAGE_SLOTS && first + slot < session.searchMatches.size(); slot++) {
            SearchMatch match = session.searchMatches.get(first + slot);
            entries.add(List.of(slot, ArcartXVaultBridge.itemIcon(match.originalItem()), match.sourcePage()));
        }
        return entries;
    }

    private void withdrawFromSearchMatches(Player player, ActiveSession session, Set<Integer> slots) {
        int first = session.searchPage * STORAGE_SLOTS;
        Map<Integer, List<SearchMatch>> byPage = new LinkedHashMap<>();
        Map<SearchMatch, Integer> sourceSlots = new LinkedHashMap<>();
        ItemStack[] simulated = player.getInventory().getStorageContents();
        for (int raw : slots) {
            if (raw < 0 || raw >= STORAGE_SLOTS || first + raw >= session.searchMatches.size()) continue;
            SearchMatch match = session.searchMatches.get(first + raw);
            ItemStack[] planned = simulated.clone();
            if (placeInStorage(planned, match.originalItem()) != 0) continue;
            simulated = planned;
            sourceSlots.put(match, raw);
            byPage.computeIfAbsent(match.sourcePage(), ignored -> new ArrayList<>()).add(match);
        }
        if (byPage.isEmpty()) return;

        session.switching = true;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<SearchMatch> withdrawn = new ArrayList<>();
            try {
                for (var entry : byPage.entrySet()) {
                    VaultDatabase.PageData page = plugin.getDatabase().loadPage(session.uuid, entry.getKey());
                    for (SearchMatch match : entry.getValue()) {
                        if (!match.originalItem().equals(page.items()[match.sourceSlot()])) {
                            throw new SQLException("Search result changed");
                        }
                        page.items()[match.sourceSlot()] = null;
                    }
                    savePage(session.uuid, entry.getKey(), page.items(), page.version());
                    withdrawn.addAll(entry.getValue());
                }
            } catch (Exception e) {
                if (withdrawn.isEmpty()) {
                    operationFailed(player, session, e, null, 0);
                    return;
                }
                plugin.getLogger().warning("Partial vault withdrawal for " + session.uuid + ": " + e.getMessage());
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                PlayerInventory inventory = player.getInventory();
                ItemStack[] before = cloneItems(inventory.getStorageContents());
                ItemStack[] planned = before.clone();
                List<ItemStack> leftovers = new ArrayList<>();
                List<ArcartXVaultBridge.ViewMove> moves = new ArrayList<>();
                for (SearchMatch match : withdrawn) {
                    ItemStack stack = match.originalItem();
                    ItemStack[] previousSlots = planned.clone();
                    int remaining = placeInStorage(planned, stack);
                    if (remaining > 0) leftovers.add(stack.asQuantity(remaining));
                    for (int i = 0; i < previousSlots.length; i++) {
                        ItemStack after = planned[i];
                        if (after == null || !after.isSimilar(stack)) continue;
                        ItemStack previousStack = previousSlots[i];
                        int previous = previousStack != null && previousStack.isSimilar(stack) ? previousStack.getAmount() : 0;
                        if (after.getAmount() > previous) {
                            moves.add(new ArcartXVaultBridge.ViewMove(sourceSlots.get(match), playerRawSlot(i),
                                    previous == 0 ? 1 : 0, 0, stack));
                        }
                    }
                }
                boolean viewing = isViewing(player, session);
                if (viewing) sendViewMotion(player, moves);
                for (int i = 0; i < before.length; i++) {
                    if (!java.util.Objects.equals(before[i], planned[i])) inventory.setItem(i, planned[i]);
                }
                leftovers.forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
                if (viewing) {
                    session.searchMatches.removeAll(withdrawn);
                    session.searchPage = Math.min(session.searchPage, (Math.max(1, session.searchMatches.size()) - 1) / STORAGE_SLOTS);
                    session.viewRevision = newViewRevision();
                    sendStatePacket(player, session);
                } else if (!player.isOnline()) {
                    player.saveData();
                }
                finishOperation(player, session);
            });
        });
    }

    private void depositToCategory(Player player, ActiveSession session, Set<Integer> slots) {
        var view = player.getOpenInventory();
        PlayerInventory inventory = player.getInventory();
        String category = session.searchCategoryId;
        int targetPage = session.currentPage;
        Map<Integer, ItemStack> reserved = new LinkedHashMap<>();
        for (int raw : slots) {
            if (raw < STORAGE_SLOTS || raw >= STORAGE_SLOTS + 36) continue;
            int index = view.convertSlot(raw);
            if (session.profile.lockedSlots().contains(index)) continue;
            ItemStack item = inventory.getItem(index);
            if (item != null && !item.getType().isAir() && category.equals(plugin.getCategoryMatcher().classify(item))) {
                reserved.put(raw, item.clone());
            }
        }
        if (reserved.isEmpty()) return;

        session.switching = true;
        reserved.keySet().forEach(raw -> inventory.setItem(view.convertSlot(raw), null));

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<Integer, Integer> remainders = new LinkedHashMap<>();
            Map<Integer, Integer> destinations = new LinkedHashMap<>();
            ItemStack[] committed = null;
            try {
                VaultDatabase.PageData page = plugin.getDatabase().loadPage(session.uuid, targetPage);
                for (var entry : reserved.entrySet()) {
                    ItemStack[] before = page.items().clone();
                    int remaining = placeInStorage(page.items(), entry.getValue());
                    remainders.put(entry.getKey(), remaining);
                    if (remaining == entry.getValue().getAmount()) continue;
                    for (int slot = 0; slot < before.length; slot++) {
                        if (!java.util.Objects.equals(before[slot], page.items()[slot])) {
                            destinations.put(entry.getKey(), slot);
                            break;
                        }
                    }
                }
                if (!destinations.isEmpty()) {
                    savePage(session.uuid, targetPage, page.items(), page.version());
                    committed = page.items();
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Category deposit failed for " + session.uuid + ": " + e.getMessage());
            }
            ItemStack[] saved = committed;
            Bukkit.getScheduler().runTask(plugin, () -> {
                reserved.forEach((raw, item) -> {
                    int remaining = saved == null ? item.getAmount() : remainders.get(raw);
                    if (remaining == 0) return;
                    ItemStack refund = item.asQuantity(remaining);
                    int index = view.convertSlot(raw);
                    if (inventory.getItem(index) == null) {
                        inventory.setItem(index, refund);
                    } else {
                        inventory.addItem(refund).values().forEach(
                                left -> player.getWorld().dropItemNaturally(player.getLocation(), left));
                    }
                });
                if (saved != null && isViewing(player, session)) {
                    session.searchMatches.removeIf(match -> match.sourcePage() == targetPage);
                    Map<Integer, SearchMatch> pageMatches = new LinkedHashMap<>();
                    for (int slot = 0; slot < saved.length; slot++) {
                        ItemStack item = saved[slot];
                        if (item != null && category.equals(plugin.getCategoryMatcher().classify(item))) {
                            SearchMatch match = new SearchMatch(targetPage, slot, item);
                            session.searchMatches.add(match);
                            pageMatches.put(slot, match);
                        }
                    }
                    session.searchMatches.sort(Comparator.comparingInt(SearchMatch::sourcePage).thenComparingInt(SearchMatch::sourceSlot));
                    int first = session.searchPage * STORAGE_SLOTS;
                    List<ArcartXVaultBridge.ViewMove> moves = new ArrayList<>();
                    destinations.forEach((from, slot) -> {
                        int to = session.searchMatches.indexOf(pageMatches.get(slot)) - first;
                        if (to >= 0 && to < STORAGE_SLOTS) {
                            moves.add(new ArcartXVaultBridge.ViewMove(from, to, 1, 0, reserved.get(from)));
                        }
                    });
                    sendViewMotion(player, moves);
                    session.viewRevision = newViewRevision();
                    sendStatePacket(player, session);
                } else if (!player.isOnline()) {
                    player.saveData();
                }
                finishOperation(player, session);
            });
        });
    }

    private void sendViewMotion(Player player, List<ArcartXVaultBridge.ViewMove> moves) {
        ArcartXVaultBridge bridge = plugin.getArcartXBridge();
        if (bridge != null && !VaultClientUi.supported(player)) bridge.sendViewMotion(player, moves);
    }

    private static int playerRawSlot(int index) {
        return index < 9 ? index + 81 : index + 45;
    }

    private static int placeInStorage(ItemStack[] slots, ItemStack item) {
        int remaining = item.getAmount();
        for (int i = 0; i < slots.length && remaining > 0; i++) {
            ItemStack existing = slots[i];
            if (existing == null || !existing.isSimilar(item) || existing.getAmount() >= existing.getMaxStackSize()) continue;
            int moved = Math.min(remaining, existing.getMaxStackSize() - existing.getAmount());
            slots[i] = existing.asQuantity(existing.getAmount() + moved);
            remaining -= moved;
        }
        for (int i = 0; i < slots.length && remaining > 0; i++) {
            if (slots[i] != null && !slots[i].getType().isAir()) continue;
            int moved = Math.min(remaining, item.getMaxStackSize());
            slots[i] = item.asQuantity(moved);
            remaining -= moved;
        }
        return remaining;
    }

    /**
     * Merges stackable identical items and sorts all 54 slots cleanly.
     */
    public void sortCurrentPage(Player player, ActiveSession session) {
        if (session.isSearchView() || session.currentInv == null) return;
        ItemStack[] before = session.currentInv.getContents();
        List<SortedStack> merged = new ArrayList<>();
        for (int i = 0; i < STORAGE_SLOTS; i++) {
            ItemStack item = before[i];
            if (item == null || item.getType().isAir()) continue;
            ItemStack remaining = item.clone();
            for (SortedStack stack : merged) {
                if (remaining.getAmount() <= 0) break;
                ItemStack existing = stack.item();
                if (existing.isSimilar(remaining) && existing.getAmount() < existing.getMaxStackSize()) {
                    int space = existing.getMaxStackSize() - existing.getAmount();
                    int move = Math.min(space, remaining.getAmount());
                    existing.setAmount(existing.getAmount() + move);
                    remaining.setAmount(remaining.getAmount() - move);
                    stack.sources().add(i);
                }
            }
            if (remaining.getAmount() > 0) {
                merged.add(new SortedStack(remaining, new ArrayList<>(List.of(i))));
            }
        }

        CategoryMatcher matcher = plugin.getCategoryMatcher();
        boolean hasCat = !session.profile.unlockedCategories().isEmpty();
        merged.sort(Comparator
                .comparingInt((SortedStack stack) -> hasCat ? matcher.getCategoryOrder(matcher.classify(stack.item())) : 0)
                .thenComparing(stack -> stack.item().getType().name())
                .thenComparingInt(stack -> -stack.item().getAmount()));

        ItemStack[] after = new ItemStack[STORAGE_SLOTS];
        List<List<Integer>> moves = new ArrayList<>();
        for (int to = 0; to < merged.size(); to++) {
            SortedStack stack = merged.get(to);
            after[to] = stack.item();
            if (after[to].equals(before[to])) continue;
            for (int from : stack.sources()) {
                if (from != to) moves.add(List.of(from, to));
            }
        }
        ArcartXVaultBridge bridge = plugin.getArcartXBridge();
        if (bridge != null && !moves.isEmpty() && !VaultClientUi.supported(player)) {
            bridge.sendSortMotion(player, session.currentPage, moves);
        }
        session.currentInv.setContents(after);
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.3f);
        player.sendMessage(Component.text("[永续王庭] 已自动合并堆叠并整理当前页仓库。", NamedTextColor.GREEN));
    }

    /**
     * Deposits items from main player inventory (slots 9..35, strictly protecting hotbar 0..8 & player-locked slots),
     * automatically overflowing into subsequent unlocked pages when the current page fills up.
     */
    public void depositFromInventory(Player player, ActiveSession session, boolean matchOnly) {
        if (session.isSearchView() || session.currentInv == null) return;
        PlayerInventory pInv = player.getInventory();
        Inventory vInv = session.currentInv;

        int movedOnCurrent = 0;
        Map<Integer, ItemStack> overflowCandidates = new LinkedHashMap<>();

        for (int slot = 9; slot <= 35; slot++) {
            if (session.profile.lockedSlots().contains(slot)) continue;
            ItemStack item = pInv.getItem(slot);
            if (item == null || item.getType().isAir()) continue;

            if (matchOnly) {
                boolean hasSimilar = false;
                for (int v = 0; v < STORAGE_SLOTS; v++) {
                    ItemStack cur = vInv.getItem(v);
                    if (cur != null && cur.isSimilar(item)) {
                        hasSimilar = true;
                        break;
                    }
                }
                if (!hasSimilar) {
                    overflowCandidates.put(slot, item.clone());
                    continue;
                }
            }

            ItemStack rem = item.clone();
            for (int v = 0; v < STORAGE_SLOTS && rem.getAmount() > 0; v++) {
                ItemStack cur = vInv.getItem(v);
                if (cur != null && cur.isSimilar(rem) && cur.getAmount() < cur.getMaxStackSize()) {
                    int space = cur.getMaxStackSize() - cur.getAmount();
                    int take = Math.min(space, rem.getAmount());
                    cur.setAmount(cur.getAmount() + take);
                    rem.setAmount(rem.getAmount() - take);
                }
            }
            if (rem.getAmount() > 0) {
                for (int v = 0; v < STORAGE_SLOTS; v++) {
                    ItemStack cur = vInv.getItem(v);
                    if (cur == null || cur.getType().isAir()) {
                        vInv.setItem(v, rem.clone());
                        rem.setAmount(0);
                        break;
                    }
                }
            }
            if (rem.getAmount() < item.getAmount()) {
                movedOnCurrent++;
                pInv.setItem(slot, rem.getAmount() > 0 ? rem : null);
            }
            if (rem.getAmount() > 0) {
                overflowCandidates.put(slot, rem.clone());
            }
        }

        // If no overflow needed or only 1 page unlocked, report immediately
        if (overflowCandidates.isEmpty() || session.profile.unlockedPages() <= 1) {
            finishDepositReport(player, session, matchOnly, movedOnCurrent, 0);
            return;
        }

        // Overflow remaining items into subsequent unlocked pages asynchronously (safely guarded)
        // Take the candidates out of the movable player inventory until the worker commits.
        for (int slot : overflowCandidates.keySet()) {
            pInv.setItem(slot, null);
        }
        final int curMoved = movedOnCurrent;
        final int unlockedPages = session.profile.unlockedPages();
        final int currentPage = session.currentPage;
        session.switching = true;

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<Integer, Integer> consumedPerSlot = new LinkedHashMap<>();
            int overflowPagesUsed = 0;
            try {
                for (int offset = 1; offset < unlockedPages; offset++) {
                    int p = ((currentPage - 1 + offset) % unlockedPages) + 1;
                    boolean hasRemaining = false;
                    for (Map.Entry<Integer, ItemStack> candidate : overflowCandidates.entrySet()) {
                        if (candidate.getValue().getAmount() > consumedPerSlot.getOrDefault(candidate.getKey(), 0)) {
                            hasRemaining = true;
                            break;
                        }
                    }
                    if (!hasRemaining) break;

                    VaultDatabase.PageData pd = plugin.getDatabase().loadPage(session.uuid, p);
                    ItemStack[] pageItems = pd.items();
                    Map<Integer, Integer> pageMoves = new LinkedHashMap<>();

                    for (Map.Entry<Integer, ItemStack> entry : overflowCandidates.entrySet()) {
                        int remaining = entry.getValue().getAmount() - consumedPerSlot.getOrDefault(entry.getKey(), 0);
                        if (remaining <= 0) continue;
                        ItemStack rem = entry.getValue().asQuantity(remaining);

                        if (matchOnly) {
                            boolean hasSim = false;
                            for (ItemStack cur : pageItems) {
                                if (cur != null && cur.isSimilar(rem)) { hasSim = true; break; }
                            }
                            if (!hasSim) continue;
                        }

                        int beforeAmt = rem.getAmount();
                        for (int s = 0; s < STORAGE_SLOTS && rem.getAmount() > 0; s++) {
                            ItemStack cur = pageItems[s];
                            if (cur != null && cur.isSimilar(rem) && cur.getAmount() < cur.getMaxStackSize()) {
                                int space = cur.getMaxStackSize() - cur.getAmount();
                                int take = Math.min(space, rem.getAmount());
                                cur.setAmount(cur.getAmount() + take);
                                rem.setAmount(rem.getAmount() - take);
                            }
                        }
                        if (rem.getAmount() > 0) {
                            for (int s = 0; s < STORAGE_SLOTS; s++) {
                                if (pageItems[s] == null || pageItems[s].getType().isAir()) {
                                    pageItems[s] = rem.clone();
                                    rem.setAmount(0);
                                    break;
                                }
                            }
                        }
                        int movedAmt = beforeAmt - rem.getAmount();
                        if (movedAmt > 0) {
                            pageMoves.put(entry.getKey(), movedAmt);
                        }
                    }

                    if (!pageMoves.isEmpty()) {
                        savePage(session.uuid, p, pageItems, pd.version());
                        pageMoves.forEach((slot, amount) -> consumedPerSlot.merge(slot, amount, Integer::sum));
                        overflowPagesUsed++;
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Deposit overflow error: " + e.getMessage());
            }
            int pagesUsed = overflowPagesUsed;
            Bukkit.getScheduler().runTask(plugin, () -> {
                overflowCandidates.forEach((slot, item) -> {
                    int remaining = item.getAmount() - consumedPerSlot.getOrDefault(slot, 0);
                    if (remaining <= 0) return;
                    ItemStack refund = item.asQuantity(remaining);
                    ItemStack current = pInv.getItem(slot);
                    if (current == null || current.getType().isAir()) {
                        pInv.setItem(slot, refund);
                    } else {
                        pInv.addItem(refund).values().forEach(left ->
                                player.getWorld().dropItemNaturally(player.getLocation(), left));
                    }
                });
                if (player.isOnline()) {
                    finishDepositReport(player, session, matchOnly, curMoved + consumedPerSlot.size(), pagesUsed);
                } else {
                    player.saveData();
                }
                finishOperation(player, session);
            });
        });
    }

    private void finishDepositReport(Player player, ActiveSession session, boolean matchOnly, int movedStacks, int overflowPages) {
        if (movedStacks > 0) {
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.4f);
            String extra = overflowPages > 0 ? ("（含自动顺延至另外 " + overflowPages + " 页）") : "";
            player.sendMessage(Component.text("[永续王庭] " + (matchOnly ? "同类快存" : "一键存入")
                    + "完成：已存入 " + movedStacks + " 格背包物品" + extra + "（快捷栏与锁定格已保护）。", NamedTextColor.GREEN));
        } else {
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.6f, 1.1f);
            player.sendMessage(Component.text("[永续王庭] " + (matchOnly ? "背包中没有与仓库匹配的同类物品可存入。" : "全部已解锁页均已满或未锁定主背包为空。"),
                    NamedTextColor.YELLOW));
        }
    }

    private void showPage(Player player, ActiveSession session, VaultDatabase.PageData page) {
        session.capacityCheckedAt = 0;
        session.viewRevision = newViewRevision();
        session.currentVersion = page.version();
        session.savedItems = cloneItems(page.items());
        if (session.currentInv != null) {
            session.currentInv.setContents(page.items());
            sendStatePacket(player, session);
            return;
        }
        VaultHolder holder = new VaultHolder(session.uuid);
        String title = plugin.getConfig().getString("vault.gui-title-prefix", "永续王庭 · 个人仓库");
        Inventory inventory = Bukkit.createInventory(holder, GUI_SIZE, VaultClientUi.title(player, title));
        holder.inv = inventory;
        session.currentInv = inventory;
        inventory.setContents(page.items());
        // Ax caches packets for this UI until its container opens.
        boolean nativeUi = VaultClientUi.supported(player);
        if (!nativeUi) sendSessionState(player, session);
        if (player.openInventory(inventory) == null) {
            sessions.remove(session.uuid, session);
            releaseAsync(session.uuid, session.lockToken);
        } else if (nativeUi) {
            sendSessionState(player, session);
        }
    }

    public void sendStatePacket(Player player, ActiveSession session) {
        if (isViewing(player, session)) sendSessionState(player, session);
    }

    private void sendSessionState(Player player, ActiveSession session) {
        if (session.filterWhitelist != null) {
            session.displayedRules = PickupFilterManager.snapshotRules(session.profile, session.filterWhitelist);
            sendProfileStatePacket(player, session.profile, session.currentPage,
                    session.filterWhitelist ? "WHITELIST" : "BLACKLIST", "", "", 0, 0, session.viewRevision,
                    PickupFilterManager.filterEntries(session.displayedRules, session.filterWhitelist));
            return;
        }
        String category = session.searchCategoryId == null ? "" : session.searchCategoryId;
        String mode = !category.isEmpty() ? "CATEGORY" : session.isSearchView() ? "SEARCH" : "NORMAL";
        sendProfileStatePacket(player, session.profile, session.currentPage, mode, category, session.searchQuery,
                session.searchPage, (session.searchMatches.size() + STORAGE_SLOTS - 1) / STORAGE_SLOTS,
                session.viewRevision, session.isSearchView() ? searchEntries(session) : List.of());
    }

    int newViewRevision() {
        return ++nextViewRevision;
    }

    public void sendFilterStatePacket(Player player, VaultDatabase.PlayerProfile profile, PickupFilterManager.FilterHolder holder) {
        if (!player.isOnline()) return;
        holder.displayedRules = PickupFilterManager.snapshotRules(profile, holder.whitelist);
        sendProfileStatePacket(player, profile, 1, holder.whitelist ? "WHITELIST" : "BLACKLIST", "", "", 0, 0,
                holder.viewRevision, PickupFilterManager.filterEntries(holder.displayedRules, holder.whitelist));
    }

    private void sendProfileStatePacket(Player player, VaultDatabase.PlayerProfile profile,
                                        int currentPage, String viewMode, String activeCategory,
                                        String searchQuery, int resultPage, int resultPages, int viewRevision,
                                        List<List<Object>> entries) {
        boolean isBlacklist = "BLACKLIST".equals(viewMode);
        boolean isWhitelist = "WHITELIST".equals(viewMode);
        boolean isFilter = isBlacklist || isWhitelist;
        boolean searchMode = "SEARCH".equals(viewMode) || "CATEGORY".equals(viewMode);
        boolean canPrev = !isFilter && (searchMode || currentPage > 1);
        boolean canNext = !isFilter && (searchMode ? resultPage + 1 < resultPages : currentPage < profile.unlockedPages());

        String pageTitle;
        if (isBlacklist) {
            pageTitle = "拾取黑名单 · 禁止拾取";
        } else if (isWhitelist) {
            pageTitle = "拾取白名单 · 自动入库";
        } else if ("SEARCH".equals(viewMode)) {
            pageTitle = "检索: " + searchQuery;
        } else if ("CATEGORY".equals(viewMode)) {
            var catDef = plugin.getCategoryMatcher().getCategory(activeCategory);
            pageTitle = "分类: " + (catDef != null ? catDef.name() : activeCategory);
        } else {
            String custom = profile.pageNames().get(currentPage);
            pageTitle = (custom != null && !custom.isEmpty())
                    ? custom
                    : ("第 " + currentPage + " 页");
        }

        if (searchMode && resultPages > 1) pageTitle += "  " + (resultPage + 1) + "/" + resultPages;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "STATE");
        payload.put("viewMode", viewMode);
        payload.put("isFilter", isFilter);
        payload.put("isBlacklist", isBlacklist);
        payload.put("isWhitelist", isWhitelist);
        payload.put("isSearch", searchMode);
        payload.put("page", currentPage);
        payload.put("resultPage", resultPage);
        payload.put("viewRevision", viewRevision);
        payload.put("entries", entries);
        payload.put("unlockedPages", profile.unlockedPages());
        payload.put("maxPages", plugin.getMaxPages());
        payload.put("canPrev", canPrev);
        payload.put("canNext", canNext);
        payload.put("pageTitle", pageTitle);
        payload.put("activeCategory", activeCategory);
        payload.put("searchQuery", searchQuery);
        payload.put("searchFirst", resultPage == 0);
        payload.put("searchEmpty", searchMode && resultPages == 0);
        payload.put("categoryLabels", plugin.getCategoryMatcher().getAllCategories().stream()
                .map(def -> List.of(def.id(), def.name())).toList());

        Map<String, Boolean> lockedContainerMap = new LinkedHashMap<>();
        for (Integer s : profile.lockedSlots()) {
            if (s != null && s >= 9 && s <= 35) {
                lockedContainerMap.put(String.valueOf(s + 45), Boolean.TRUE);
            }
        }
        payload.put("lockedContainerMap", lockedContainerMap);

        Map<String, Boolean> catUnlockedMap = new LinkedHashMap<>();
        for (CategoryMatcher.CategoryDef def : plugin.getCategoryMatcher().getAllCategories()) {
            catUnlockedMap.put(def.id(), profile.unlockedCategories().contains(def.id()));
        }
        payload.put("catUnlockedMap", catUnlockedMap);

        ArcartXVaultBridge bridge = plugin.getArcartXBridge();
        if (VaultClientUi.supported(player)) {
            VaultClientUi.sendState(plugin, player, payload);
        } else if (bridge != null) {
            bridge.sendState(player, payload);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof VaultHolder holder)) return;

        ActiveSession session = sessions.get(player.getUniqueId());
        if (session == null || session.switching || !holder.owner.equals(player.getUniqueId())) {
            event.setCancelled(true);
            return;
        }

        if (session.filterWhitelist != null) {
            event.setCancelled(true);
            return;
        }
        if (session.isSearchView()) {
            int rawSlot = event.getRawSlot();
            // The empty upper grid stays inaccessible while results are displayed.
            boolean simpleClick = event.getClick() == ClickType.LEFT || event.getClick() == ClickType.RIGHT
                    || event.getClick() == ClickType.NUMBER_KEY || event.getClick() == ClickType.SWAP_OFFHAND
                    || event.getClick() == ClickType.DROP || event.getClick() == ClickType.CONTROL_DROP;
            if (rawSlot >= STORAGE_SLOTS && simpleClick && event.getAction() != InventoryAction.COLLECT_TO_CURSOR) return;
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof VaultHolder holder)) return;
        ActiveSession session = sessions.get(holder.owner);
        if (session == null || session.switching || session.filterWhitelist != null
                || (session.isSearchView() && event.getRawSlots().stream().anyMatch(slot -> slot < STORAGE_SLOTS))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        ActiveSession session = sessions.get(player.getUniqueId());
        if (session == null || event.getInventory() != session.currentInv) return;
        session.closed = true;
        if (!session.switching) closeSession(session);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                VaultDatabase.PlayerProfile prof = plugin.getDatabase().loadOrCreateProfile(uuid);
                profileCache.put(uuid, prof);
            } catch (SQLException ignored) {
            }
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        profileCache.remove(uuid);
        ActiveSession session = sessions.get(uuid);
        if (session == null) return;
        session.reopenPage = 0;
        session.closed = true;
        if (!session.switching) closeSession(session);
    }

    private ItemStack[] dirtyPage(ActiveSession session) {
        if (session.isSearchView() || session.currentInv == null) return null;
        ItemStack[] items = session.parkedView == null ? extractStorageSlots(session.currentInv) : session.parkedView;
        return Arrays.equals(items, session.savedItems) ? null : items;
    }

    private void finishOperation(Player player, ActiveSession session) {
        session.switching = false;
        String pending = session.pendingSearch;
        session.pendingSearch = null;
        if (!isViewing(player, session)) {
            closeSession(session);
        } else if (pending != null && session.filterWhitelist == null) {
            requestKeywordSearch(player, session, pending);
        }
    }

    private void operationFailed(Player player, ActiveSession session, Exception error,
                                 ItemStack[] saved, long version) {
        plugin.getLogger().warning("Vault operation failed for " + session.uuid + ": " + error.getMessage());
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (saved != null) acknowledgeSave(session, saved, version);
            if (isViewing(player, session)) {
                player.sendMessage(Component.text("[永续王庭] 仓库操作失败，请稍后重试。", NamedTextColor.RED));
            }
            finishOperation(player, session);
        });
    }

    private void acknowledgeSave(ActiveSession session, ItemStack[] snapshot, long version) {
        session.currentVersion = version + 1;
        session.savedItems = snapshot;
    }

    private void savePage(UUID uuid, int page, ItemStack[] snapshot, long version) throws SQLException {
        if (!plugin.getDatabase().savePage(uuid, page, snapshot, version)) {
            throw new SQLException("Conflicting vault page version: " + page);
        }
    }

    private void closeSession(ActiveSession session) {
        if (session.closing || sessions.get(session.uuid) != session) return;
        session.closed = true;
        session.closing = true;
        ItemStack[] snapshot = dirtyPage(session);
        Runnable releaseTask = () -> {
            closeAndRelease(session, snapshot);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!sessions.remove(session.uuid, session) || session.reopenPage == 0) return;
                Player player = Bukkit.getPlayer(session.uuid);
                if (player != null && player.isOnline()) openPage(player, session.reopenPage);
            });
        };
        if (snapshot == null) {
            try {
                openWorker.execute(releaseTask);
                return;
            } catch (RejectedExecutionException ignored) {
                // Fall back to Bukkit async scheduler if openWorker queue is full.
            }
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, releaseTask);
    }

    public void shutdownAllSessions() {
        openWorker.shutdownNow();
        for (ActiveSession session : List.copyOf(sessions.values())) {
            if (!sessions.remove(session.uuid, session) || session.closing) continue;
            ItemStack[] snapshot = dirtyPage(session);
            Player player = Bukkit.getPlayer(session.uuid);
            if (player != null && player.getOpenInventory().getTopInventory() == session.currentInv) player.closeInventory();
            closeAndRelease(session, snapshot);
        }
    }

    private void closeAndRelease(ActiveSession session, ItemStack[] snapshot) {
        try {
            if (snapshot != null) {
                savePage(session.uuid, session.currentPage, snapshot, session.currentVersion);
                plugin.getDatabase().logAudit(session.uuid, "SAVE_CLOSE", session.currentPage, "ok");
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("Failed to save vault on close for " + session.uuid + ": " + e.getMessage());
        } finally {
            plugin.getLockManager().release(session.uuid, session.lockToken);
        }
    }

    private void renewAllLocks() {
        for (ActiveSession s : sessions.values()) {
            boolean ok = plugin.getLockManager().renew(s.uuid, s.lockToken);
            if (!ok) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    Player p = Bukkit.getPlayer(s.uuid);
                    if (p != null && isViewing(p, s)) {
                        p.closeInventory();
                        p.sendMessage(Component.text("[永续王庭] 仓库同步锁已过期，已安全关闭以防数据异常。", NamedTextColor.YELLOW));
                    }
                });
            }
        }
    }

    private void autoSaveAllOpenSessions() {
        for (ActiveSession session : sessions.values()) {
            if (session.switching) continue;
            Player player = Bukkit.getPlayer(session.uuid);
            if (player == null || !isViewing(player, session)) continue;
            ItemStack[] snapshot = dirtyPage(session);
            if (snapshot == null) continue;
            int page = session.currentPage;
            long version = session.currentVersion;
            session.switching = true;
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    savePage(session.uuid, page, snapshot, version);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        acknowledgeSave(session, snapshot, version);
                        finishOperation(player, session);
                    });
                } catch (SQLException e) {
                    operationFailed(player, session, e, null, version);
                }
            });
        }
    }

    // Keep the legacy PlaceholderAPI statistic available without scanning the vault on open.
    public int getTotalUsed(ActiveSession session) {
        if (!Bukkit.isPrimaryThread()) return session.cachedOtherPagesUsed;
        long now = System.currentTimeMillis();
        if (!session.countingCapacity && now - session.capacityCheckedAt >= 5000) {
            session.countingCapacity = true;
            int page = session.isSearchView() ? 0 : session.currentPage;
            int unlocked = session.profile.unlockedPages();
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    int other = plugin.getDatabase().countTotalUsedSlots(session.uuid, unlocked, page);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        session.countingCapacity = false;
                        if (page == (session.isSearchView() ? 0 : session.currentPage)) {
                            session.cachedOtherPagesUsed = other;
                            session.capacityCheckedAt = now;
                        }
                    });
                } catch (SQLException e) {
                    Bukkit.getScheduler().runTask(plugin, () -> session.countingCapacity = false);
                }
            });
        }
        return session.getTotalUsed();
    }

    private static ItemStack[] cloneItems(ItemStack[] items) {
        ItemStack[] clone = new ItemStack[items.length];
        for (int i = 0; i < clone.length; i++) {
            ItemStack item = items[i];
            if (item != null && !item.getType().isAir()) clone[i] = item.clone();
        }
        return clone;
    }

    private static boolean matchesKeyword(ItemStack item, String lowerQuery, boolean localized) {
        if (item.getType().name().toLowerCase(Locale.ROOT).contains(lowerQuery)) return true;
        String overtureId = CategoryMatcher.overtureId(item);
        if (overtureId != null && overtureId.toLowerCase(Locale.ROOT).contains(lowerQuery)) return true;
        if (localized) {
            String name = ChineseNames.BY_KEY.get(item.translationKey());
            if (name != null && name.contains(lowerQuery)) return true;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        if (meta.hasDisplayName() && meta.displayName() != null) {
            String name = PlainTextComponentSerializer.plainText().serialize(meta.displayName()).toLowerCase(Locale.ROOT);
            if (name.contains(lowerQuery)) return true;
        }
        if (meta.hasLore() && meta.lore() != null) {
            for (var line : meta.lore()) {
                String txt = PlainTextComponentSerializer.plainText().serialize(line).toLowerCase(Locale.ROOT);
                if (txt.contains(lowerQuery)) return true;
            }
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        for (var k : pdc.getKeys()) {
            if (k.asString().toLowerCase(Locale.ROOT).contains(lowerQuery)) return true;
        }
        return false;
    }

    private static final class ChineseNames {
        private static final Map<String, String> BY_KEY = load();

        private static Map<String, String> load() {
            var resource = VaultGuiManager.class.getResourceAsStream("/minecraft-1.20.1-zh_cn-items.json");
            if (resource == null) throw new IllegalStateException("Missing bundled Chinese item names");
            try (var reader = new InputStreamReader(resource, StandardCharsets.UTF_8)) {
                Map<String, String> names = new LinkedHashMap<>();
                JsonParser.parseReader(reader).getAsJsonObject().entrySet().forEach(entry ->
                        names.put(entry.getKey(), entry.getValue().getAsString().toLowerCase(Locale.ROOT)));
                return Map.copyOf(names);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    private static ItemStack[] extractStorageSlots(Inventory inv) {
        ItemStack[] arr = new ItemStack[STORAGE_SLOTS];
        for (int i = 0; i < STORAGE_SLOTS; i++) {
            ItemStack it = inv.getItem(i);
            arr[i] = (it == null || it.getType().isAir()) ? null : it.clone();
        }
        return arr;
    }
}
