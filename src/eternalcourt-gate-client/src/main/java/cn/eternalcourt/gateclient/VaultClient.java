package cn.eternalcourt.gateclient;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public final class VaultClient {
    private static final String TITLE_MARKER = "ecvault:v2 ";
    private static final Identifier STATE = new Identifier("eternalcourt", "vault_ui");
    private static final Identifier ACTION = new Identifier("eternalcourt", "vault");
    private static final int MAX_STATE_BYTES = 2 * 1024 * 1024;

    private VaultClient() {}

    static void register() {
        ClientPlayNetworking.registerGlobalReceiver(STATE, (client, handler, buffer, sender) -> {
            int size = buffer.readableBytes();
            if (size == 0 || size > 30_005) return;
            byte[] chunk = new byte[size];
            buffer.readBytes(chunk);
            client.execute(() -> {
                if (client.getNetworkHandler() == handler && client.currentScreen instanceof VaultScreen vault) {
                    vault.acceptStateChunk(chunk);
                }
            });
        });
    }

    public static Screen decorate(Screen screen) {
        if (!(screen instanceof GenericContainerScreen chest)) return screen;
        var handler = chest.getScreenHandler();
        String title = chest.getTitle().getString();
        var player = MinecraftClient.getInstance().player;
        if (player == null || handler.getRows() != 6 || !title.startsWith(TITLE_MARKER)) return screen;
        return new VaultScreen(handler, player.getInventory(), Text.literal(title.substring(TITLE_MARKER.length())));
    }

    static void send(String action, String... args) {
        var json = new JsonObject();
        json.addProperty("action", action);
        var values = new JsonArray();
        for (String arg : args) values.add(arg);
        json.add("args", values);
        var buffer = PacketByteBufs.create();
        buffer.writeBytes(json.toString().getBytes(StandardCharsets.UTF_8));
        ClientPlayNetworking.send(ACTION, buffer);
    }

    static final class StateReader {
        private ByteBuffer state;

        JsonObject accept(byte[] bytes) {
            var packet = ByteBuffer.wrap(bytes);
            int type = packet.get();
            if (type == 0) {
                state = null;
                if (packet.remaining() < 4) return null;
                int size = packet.getInt();
                if (size <= 0 || size > MAX_STATE_BYTES) return null;
                state = ByteBuffer.allocate(size);
            }
            if ((type != 0 && type != 1) || state == null || packet.remaining() > state.remaining()) {
                state = null;
                return null;
            }
            state.put(packet);
            if (state.hasRemaining()) return null;
            byte[] complete = state.array();
            state = null;
            return JsonParser.parseString(new String(complete, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }
}
