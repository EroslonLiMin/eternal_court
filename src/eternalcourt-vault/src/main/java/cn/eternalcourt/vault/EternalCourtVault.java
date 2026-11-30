package cn.eternalcourt.vault;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class EternalCourtVault extends JavaPlugin implements CommandExecutor, TabCompleter {
    private VaultDatabase database;
    private VaultLockManager lockManager;
    private HuskSyncHook huskSyncHook;
    private CategoryMatcher categoryMatcher;
    private VaultGuiManager guiManager;
    private PickupFilterManager pickupFilterManager;
    private ArcartXVaultBridge arcartXBridge;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        File catFile = new File(getDataFolder(), "categories.yml");
        if (!catFile.exists()) {
            saveResource("categories.yml", false);
        }

        try {
            this.database = new VaultDatabase(getConfig());
            this.lockManager = new VaultLockManager(getConfig());
            this.huskSyncHook = new HuskSyncHook();
            this.categoryMatcher = new CategoryMatcher(catFile);
            this.guiManager = new VaultGuiManager(this);
            this.pickupFilterManager = new PickupFilterManager(this);
            VaultAPI.init(this);

            Bukkit.getPluginManager().registerEvents(guiManager, this);
            Bukkit.getPluginManager().registerEvents(pickupFilterManager, this);
            Bukkit.getMessenger().registerOutgoingPluginChannel(this, VaultGuiManager.CHANNEL);
            Bukkit.getMessenger().registerOutgoingPluginChannel(this, VaultClientUi.CHANNEL);
            Bukkit.getMessenger().registerIncomingPluginChannel(this, VaultGuiManager.CHANNEL, guiManager);
            var cmd = getCommand("ecvault");
            if (cmd != null) {
                cmd.setExecutor(this);
                cmd.setTabCompleter(this);
            }

            if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                new VaultPlaceholderExpansion(this).register();
                getLogger().info("Registered PlaceholderAPI expansion %ecvault_*% (ready for ArcartX UI).");
            }
            if (Bukkit.getPluginManager().isPluginEnabled("ArcartX")) {
                this.arcartXBridge = new ArcartXVaultBridge(this);
                Bukkit.getPluginManager().registerEvents(this.arcartXBridge, this);
                getLogger().info("Hooked ArcartX v2 UI bridge (ec_vault).");
            }
            getLogger().info("EternalCourtVault enabled! MariaDB + Redis lock ready. HuskSync hook=" + huskSyncHook.isAvailable());
        } catch (Exception e) {
            getLogger().severe("Failed to enable EternalCourtVault: " + e.getMessage());
            e.printStackTrace();
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (guiManager != null) guiManager.shutdownAllSessions();
        if (lockManager != null) lockManager.close();
        if (database != null) database.close();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("admin")) {
            return handleAdminCommand(sender, args);
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("仅玩家可打开个人仓库。");
            return true;
        }
        if (!player.hasPermission("ecvault.use")) {
            player.sendMessage(Component.text("[永续王庭] 你没有权限使用个人仓库。", NamedTextColor.RED));
            return true;
        }
        if (args.length >= 1) {
            String sub = args[0].toLowerCase();
            if (sub.equals("sort")) {
                guiManager.handleClientAction(player, "SORT", "");
                return true;
            }
            if (sub.equals("deposit")) {
                guiManager.handleClientAction(player, "DEPOSIT_ALL", "");
                return true;
            }
            if (sub.equals("search") && args.length >= 2) {
                String kw = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
                guiManager.handleClientAction(player, "SEARCH", kw);
                return true;
            }
            if (sub.equals("wl") || sub.equals("whitelist")) {
                if (args.length >= 2 && args[1].equalsIgnoreCase("add")) {
                    pickupFilterManager.addHeldItemToFilter(player, true);
                } else {
                    pickupFilterManager.openFilterGui(player, true);
                }
                return true;
            }
            if (sub.equals("bl") || sub.equals("blacklist")) {
                if (args.length >= 2 && args[1].equalsIgnoreCase("add")) {
                    pickupFilterManager.addHeldItemToFilter(player, false);
                } else {
                    pickupFilterManager.openFilterGui(player, false);
                }
                return true;
            }
        }
        int page = 1;
        if (args.length >= 1) {
            try {
                page = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                player.sendMessage(Component.text("[永续王庭] 用法: /ck [页码]", NamedTextColor.YELLOW));
                return true;
            }
        }
        guiManager.openPage(player, page);
        return true;
    }

    private boolean handleAdminCommand(CommandSender sender, String[] args) {
        if (!sender.hasPermission("ecvault.admin")) {
            sender.sendMessage(Component.text("[永续王庭] 无管理员权限。", NamedTextColor.RED));
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(Component.text("用法: /ecvault admin <setpages|addpages|unlockcat|lockcat|info|reload>", NamedTextColor.YELLOW));
            return true;
        }
        String sub = args[1].toLowerCase();
        if (sub.equals("reload")) {
            reloadConfig();
            categoryMatcher.reload(new File(getDataFolder(), "categories.yml"));
            sender.sendMessage(Component.text("[EternalCourtVault] 配置与分类规则已重载。", NamedTextColor.GREEN));
            return true;
        }
        if (args.length < 3) {
            sender.sendMessage(Component.text("请指定目标玩家名。", NamedTextColor.YELLOW));
            return true;
        }
        OfflinePlayer target = Bukkit.getOfflinePlayer(args[2]);
        UUID targetUuid = target.getUniqueId();

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                switch (sub) {
                    case "info" -> {
                        VaultDatabase.PlayerProfile prof = VaultAPI.getProfile(targetUuid);
                        sender.sendMessage(Component.text("[仓库档案] " + args[2]
                                + " | 已解锁页数: " + prof.unlockedPages() + "/" + getMaxPages()
                                + " | 已解锁分类: " + (prof.unlockedCategories().isEmpty() ? "无" : String.join(", ", prof.unlockedCategories())),
                                NamedTextColor.AQUA));
                    }
                    case "setpages" -> {
                        if (args.length < 4) { sender.sendMessage("缺少页数参数"); return; }
                        int res = VaultAPI.setUnlockedPages(targetUuid, Integer.parseInt(args[3]));
                        sender.sendMessage(Component.text("[仓库管理] 已设置 " + args[2] + " 可用页数为 " + res + " 页。", NamedTextColor.GREEN));
                    }
                    case "addpages" -> {
                        if (args.length < 4) { sender.sendMessage("缺少增加页数"); return; }
                        int res = VaultAPI.addUnlockedPages(targetUuid, Integer.parseInt(args[3]));
                        sender.sendMessage(Component.text("[仓库管理] " + args[2] + " 当前可用页数已更新为 " + res + " 页。", NamedTextColor.GREEN));
                    }
                    case "unlockcat" -> {
                        if (args.length < 4) { sender.sendMessage("缺少分类ID (weapon|material|consumable|misc|all)"); return; }
                        boolean ok = VaultAPI.unlockCategory(targetUuid, args[3]);
                        sender.sendMessage(Component.text(ok ? "[仓库管理] 已为 " + args[2] + " 解锁分类: " + args[3]
                                : "[仓库管理] 未知分类ID: " + args[3], ok ? NamedTextColor.GREEN : NamedTextColor.RED));
                    }
                    case "lockcat" -> {
                        if (args.length < 4) { sender.sendMessage("缺少分类ID (weapon|material|consumable|misc|all)"); return; }
                        VaultAPI.lockCategory(targetUuid, args[3]);
                        sender.sendMessage(Component.text("[仓库管理] 已锁定 " + args[2] + " 的分类: " + args[3], NamedTextColor.YELLOW));
                    }
                    default -> sender.sendMessage(Component.text("未知子指令: " + sub, NamedTextColor.RED));
                }
            } catch (Exception e) {
                sender.sendMessage(Component.text("[仓库管理] 执行异常: " + e.getMessage(), NamedTextColor.RED));
            }
        });
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                                @NotNull String alias, @NotNull String[] args) {
        List<String> list = new ArrayList<>();
        if (args.length == 1) {
            list.addAll(List.of("1", "wl", "bl"));
            if (sender.hasPermission("ecvault.admin")) list.add("admin");
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("wl") || args[0].equalsIgnoreCase("bl"))) {
            list.add("add");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("admin") && sender.hasPermission("ecvault.admin")) {
            list.addAll(List.of("setpages", "addpages", "unlockcat", "lockcat", "info", "reload"));
        } else if (args.length == 4 && (args[1].equalsIgnoreCase("unlockcat") || args[1].equalsIgnoreCase("lockcat"))) {
            list.add("all");
            for (var c : categoryMatcher.getAllCategories()) list.add(c.id());
        }
        return list;
    }

    public int getMaxPages() { return Math.max(1, getConfig().getInt("vault.max-pages", 10)); }
    public VaultDatabase getDatabase() { return database; }
    public VaultLockManager getLockManager() { return lockManager; }
    public HuskSyncHook getHuskSyncHook() { return huskSyncHook; }
    public CategoryMatcher getCategoryMatcher() { return categoryMatcher; }
    public VaultGuiManager getGuiManager() { return guiManager; }
    public PickupFilterManager getPickupFilterManager() { return pickupFilterManager; }
    public @Nullable ArcartXVaultBridge getArcartXBridge() { return arcartXBridge; }
}
