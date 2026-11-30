package cn.eternalcourt.vault;

import com.google.gson.Gson;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;

final class VaultClientUi {
    static final String CHANNEL = "eternalcourt:vault_ui";
    private static final String TITLE_MARKER = "ecvault:v2 ";
    private static final int CHUNK_SIZE = 30_000;
    private static final Gson GSON = new Gson();

    private VaultClientUi() {}

    static boolean supported(Player player) {
        return player.getListeningPluginChannels().contains(CHANNEL);
    }

    static Component title(Player player, String title) {
        return Component.text(supported(player) ? TITLE_MARKER + title : title);
    }

    static void sendState(Plugin plugin, Player player, Map<String, Object> state) {
        byte[] json = GSON.toJson(state).getBytes(StandardCharsets.UTF_8);
        for (int offset = 0; offset < json.length; offset += CHUNK_SIZE) {
            int size = Math.min(CHUNK_SIZE, json.length - offset);
            boolean first = offset == 0;
            var message = ByteBuffer.allocate(size + (first ? 5 : 1));
            message.put((byte) (first ? 0 : 1));
            if (first) message.putInt(json.length);
            message.put(json, offset, size);
            player.sendPluginMessage(plugin, CHANNEL, message.array());
        }
    }
}
