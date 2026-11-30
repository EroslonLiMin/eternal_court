package cn.eternalcourt.vault;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Soft integration with HuskSync 3.8.7: uses HuskSync#isLocked(UUID) to block
 * opening the cross-server warehouse while HuskSync is actively locking a player during zone switch.
 */
public final class HuskSyncHook {
    private boolean available = false;
    private Object pluginInstance;
    private Method isLockedMethod;

    public HuskSyncHook() {
        Plugin hs = Bukkit.getPluginManager().getPlugin("HuskSync");
        if (hs == null) return;
        try {
            this.pluginInstance = hs;
            this.isLockedMethod = hs.getClass().getMethod("isLocked", UUID.class);
            this.available = true;
        } catch (Exception ignored) {
            this.available = false;
        }
    }

    public boolean isPlayerTransferLocked(Player player) {
        if (!available || pluginInstance == null || isLockedMethod == null) return false;
        try {
            Object res = isLockedMethod.invoke(pluginInstance, player.getUniqueId());
            return Boolean.TRUE.equals(res);
        } catch (Exception ignored) {
        }
        return false;
    }

    public boolean isAvailable() {
        return available;
    }
}
