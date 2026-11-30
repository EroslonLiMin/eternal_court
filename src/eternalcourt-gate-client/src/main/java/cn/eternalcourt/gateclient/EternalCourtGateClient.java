package cn.eternalcourt.gateclient;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class EternalCourtGateClient implements ClientModInitializer {
    static final Logger LOGGER = LoggerFactory.getLogger("EternalCourtGate");
    public static final Identifier CHANNEL_ID = new Identifier("eternalcourt", "gate");

    @Override
    public void onInitializeClient() {
        VaultClient.register();
        ClientPlayNetworking.registerGlobalReceiver(CHANNEL_ID, (client, handler, buf, responseSender) -> {
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            String raw = new String(bytes, StandardCharsets.UTF_8);

            client.execute(() -> handleServerPacket(client, raw));
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            // Ensure screen state resets cleanly on disconnect
        });
    }

    private static void handleServerPacket(MinecraftClient client, String rawJson) {
        try {
            JsonObject obj = JsonParser.parseString(rawJson).getAsJsonObject();
            String type = obj.has("type") ? obj.get("type").getAsString() : "";

            switch (type) {
                case "INIT" -> {
                    sendSimplePacket("HELLO");
                    String username = obj.get("username").getAsString();
                    boolean registered = obj.get("registered").getAsBoolean();
                    String lastZone = obj.has("lastZone") ? obj.get("lastZone").getAsString() : "";
                    String publicKey = obj.get("publicKey").getAsString();
                    String nonce = obj.get("nonce").getAsString();
                    List<ZoneEntry> zones = parseZones(obj);

                    ServerInfo srv = client.getCurrentServerEntry();
                    String serverKey = srv != null ? srv.address : "local";

                    client.setScreen(new GateScreen(serverKey, username, registered, lastZone, publicKey, nonce, zones));
                }
                case "ZONE_SYNC" -> {
                    if (client.currentScreen instanceof GateScreen gateScreen) {
                        gateScreen.updateZones(parseZones(obj));
                    }
                }
                case "RESULT" -> {
                    if (client.currentScreen instanceof GateScreen gateScreen) {
                        boolean ok = obj.has("ok") && obj.get("ok").getAsBoolean();
                        String msg = obj.has("message") ? obj.get("message").getAsString() : "";
                        List<ZoneEntry> zones = parseZones(obj);
                        gateScreen.handleAuthResult(ok, msg, zones);
                    }
                }
                default -> { /* ignore */ }
            }
        } catch (Exception ignored) {
        }
    }

    private static List<ZoneEntry> parseZones(JsonObject obj) {
        List<ZoneEntry> list = new ArrayList<>();
        if (!obj.has("zones") || !obj.get("zones").isJsonArray()) return list;
        JsonArray arr = obj.getAsJsonArray("zones");
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject z = el.getAsJsonObject();
            list.add(new ZoneEntry(
                    z.get("id").getAsString(),
                    z.get("name").getAsString(),
                    z.get("status").getAsString(),
                    z.get("label").getAsString(),
                    z.get("selectable").getAsBoolean()
            ));
        }
        return list;
    }

    public static void sendSimplePacket(String type) {
        JsonObject json = new JsonObject();
        json.addProperty("type", type);
        json.addProperty("protocol", 1);
        sendJson(json);
    }

    public static void sendSubmitPacket(String zoneId, String encryptedPayload) {
        JsonObject json = new JsonObject();
        json.addProperty("type", "SUBMIT");
        json.addProperty("zoneId", zoneId);
        json.addProperty("enc", encryptedPayload);
        sendJson(json);
    }

    private static void sendJson(JsonObject json) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBytes(json.toString().getBytes(StandardCharsets.UTF_8));
        ClientPlayNetworking.send(CHANNEL_ID, buf);
    }
}
