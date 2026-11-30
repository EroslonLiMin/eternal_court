package cn.eternalcourt.vault;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import priv.seventeen.artist.arcartx.api.ArcartXAPI;
import priv.seventeen.artist.arcartx.event.client.ClientCustomPacketEvent;
import priv.seventeen.artist.arcartx.event.client.ClientSimpleKeyPressEvent;

import java.util.List;
import java.util.Map;

/**
 * Bridges EternalCourtVault server state/actions with ArcartX v2 native UI (ec_vault).
 */
public final class ArcartXVaultBridge implements Listener {
    public static final String UI_ID = "ec_vault";
    public static final String OPEN_KEY_NAME = "打开个人仓库";
    public static final String PACKET_STATE = "state";

    private final EternalCourtVault plugin;

    public ArcartXVaultBridge(EternalCourtVault plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onClientCustomPacket(ClientCustomPacketEvent event) {
        if (!UI_ID.equalsIgnoreCase(event.getId())) return;
        Player player = event.getPlayer();
        List<String> data = event.getData();
        if (player == null || data == null || data.isEmpty()) return;

        String action = data.get(0);
        List<String> args = data.size() > 1 ? data.subList(1, data.size()) : List.of();
        Bukkit.getScheduler().runTask(plugin, () ->
                plugin.getGuiManager().handleArcartXAction(player, action, args));
    }

    @EventHandler
    public void onSimpleKeyPress(ClientSimpleKeyPressEvent event) {
        if (!OPEN_KEY_NAME.equals(event.getKeyName())) return;
        Player player = event.getPlayer();
        if (player == null || !player.isOnline()) return;
        Runnable openTask = () -> {
            if (!player.isOnline()) return;
            if (!player.hasPermission("ecvault.use")) {
                player.sendMessage(Component.text("[永续王庭] 你没有权限使用个人仓库。", NamedTextColor.RED));
                return;
            }
            plugin.getGuiManager().openPage(player, 1);
        };
        if (Bukkit.isPrimaryThread()) {
            openTask.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, openTask);
        }
    }

    public void sendState(Player player, Map<String, Object> payload) {
        send(player, PACKET_STATE, payload);
    }

    public void sendSortMotion(Player player, int page, List<List<Integer>> moves) {
        send(player, "sortMotion", Map.of("page", page, "moves", moves));
    }

    record ViewMove(int from, int to, int hideTarget, int shrink, ItemStack item) {}

    void sendViewMotion(Player player, List<ViewMove> moves) {
        List<List<Object>> rows = moves.stream().map(move -> List.<Object>of(
                move.from(), move.to(), move.hideTarget(), move.shrink(), itemIcon(move.item()))).toList();
        send(player, "viewMotion", Map.of("moves", rows));
    }

    static String itemIcon(ItemStack item) {
        String prefix = "{id:\"" + item.getType().getKey() + "\",Count:" + Math.min(127, item.getAmount()) + "b";
        try {
            var nbt = item.asHoverEvent().value().nbt();
            if (nbt != null && nbt.string().length() <= 4096) return prefix + ",tag:" + nbt.string() + "}";
        } catch (RuntimeException ignored) {
            // The animation can still use the base icon when custom metadata cannot be serialized.
        }
        return prefix + "}";
    }

    private void send(Player player, String type, Map<String, Object> payload) {
        if (player == null || !player.isOnline()) return;
        try {
            ArcartXAPI.getUIRegistry().sendPacket(player, UI_ID, type, payload);
        } catch (Throwable ignored) {
            // UI may not be registered or player has no ArcartX client; fail safely
        }
    }
}
