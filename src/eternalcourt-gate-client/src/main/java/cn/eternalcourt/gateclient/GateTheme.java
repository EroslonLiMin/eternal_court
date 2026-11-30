package cn.eternalcourt.gateclient;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.MinecraftClient;
import net.minecraft.resource.Resource;
import net.minecraft.util.Identifier;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Data-driven UI theme loaded from assets/eternalcourt_gate/ui_theme.json.
 * Any resource pack can override textures (bg.png, panel.png, logo.png) or ui_theme.json
 * to reskin the full-screen login & zone selector with zero code changes.
 */
public final class GateTheme {
    private static final Identifier THEME_ID = new Identifier("eternalcourt_gate", "ui_theme.json");

    public String title = "永续王庭";
    public String subtitleLogin = "身份验证 · 请选择进入分区";
    public String subtitleRegister = "新玩家注册 · 设置密码并选择分区";
    public int panelWidth = 280;
    public int panelHeight = 236;
    public int panelHeightRegister = 268;

    public int titleColor = 0xF5D57A;
    public int subtitleColor = 0xA8B2C8;
    public int labelColor = 0xD0D8E8;
    public int accentColor = 0xD4AF37;
    public int inputBgColor = 0xE010141F;
    public int inputBorderColor = 0xFF4A556E;
    public int readonlyBgColor = 0xCC181C26;
    public int dropdownBgColor = 0xF5141824;
    public int dropdownHoverColor = 0xFF28324A;

    public final Map<String, Integer> statusColors = new HashMap<>();

    public Identifier backgroundTexture = new Identifier("eternalcourt_gate", "textures/gui/bg.png");
    public Identifier panelTexture = new Identifier("eternalcourt_gate", "textures/gui/panel.png");
    public Identifier logoTexture = new Identifier("eternalcourt_gate", "textures/gui/logo.png");

    private GateTheme() {
        statusColors.put("IDLE", 0x55FF55);
        statusColors.put("NORMAL", 0xFFE066);
        statusColors.put("BUSY", 0xFF9933);
        statusColors.put("FULL", 0xFF5555);
        statusColors.put("OFFLINE", 0x888888);
    }

    public int getStatusColor(String status) {
        return statusColors.getOrDefault(status, 0xCCCCCC);
    }

    public static GateTheme load(MinecraftClient client) {
        GateTheme theme = new GateTheme();
        try {
            Optional<Resource> resOpt = client.getResourceManager().getResource(THEME_ID);
            if (resOpt.isEmpty()) return theme;
            try (InputStreamReader reader = new InputStreamReader(resOpt.get().getInputStream(), StandardCharsets.UTF_8)) {
                JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                theme.title = getStr(obj, "title", theme.title);
                theme.subtitleLogin = getStr(obj, "subtitleLogin", theme.subtitleLogin);
                theme.subtitleRegister = getStr(obj, "subtitleRegister", theme.subtitleRegister);
                theme.panelWidth = getInt(obj, "panelWidth", theme.panelWidth);
                theme.panelHeight = getInt(obj, "panelHeight", theme.panelHeight);
                theme.panelHeightRegister = getInt(obj, "panelHeightRegister", theme.panelHeightRegister);

                theme.titleColor = getHex(obj, "titleColor", theme.titleColor);
                theme.subtitleColor = getHex(obj, "subtitleColor", theme.subtitleColor);
                theme.labelColor = getHex(obj, "labelColor", theme.labelColor);
                theme.accentColor = getHex(obj, "accentColor", theme.accentColor);
                theme.inputBgColor = getHex(obj, "inputBgColor", theme.inputBgColor);
                theme.inputBorderColor = getHex(obj, "inputBorderColor", theme.inputBorderColor);
                theme.readonlyBgColor = getHex(obj, "readonlyBgColor", theme.readonlyBgColor);
                theme.dropdownBgColor = getHex(obj, "dropdownBgColor", theme.dropdownBgColor);
                theme.dropdownHoverColor = getHex(obj, "dropdownHoverColor", theme.dropdownHoverColor);

                if (obj.has("statusColors") && obj.get("statusColors").isJsonObject()) {
                    JsonObject sc = obj.getAsJsonObject("statusColors");
                    for (String k : sc.keySet()) {
                        theme.statusColors.put(k, parseColor(sc.get(k).getAsString(), 0xCCCCCC));
                    }
                }
                if (obj.has("textures") && obj.get("textures").isJsonObject()) {
                    JsonObject tx = obj.getAsJsonObject("textures");
                    if (tx.has("background")) theme.backgroundTexture = new Identifier(tx.get("background").getAsString());
                    if (tx.has("panel")) theme.panelTexture = new Identifier(tx.get("panel").getAsString());
                    if (tx.has("logo")) theme.logoTexture = new Identifier(tx.get("logo").getAsString());
                }
            }
        } catch (Exception ignored) {
            // Fall back cleanly to built-in defaults if a resource pack has malformed json
        }
        return theme;
    }

    private static String getStr(JsonObject obj, String k, String def) {
        return obj.has(k) ? obj.get(k).getAsString() : def;
    }

    private static int getInt(JsonObject obj, String k, int def) {
        return obj.has(k) ? obj.get(k).getAsInt() : def;
    }

    private static int getHex(JsonObject obj, String k, int def) {
        return obj.has(k) ? parseColor(obj.get(k).getAsString(), def) : def;
    }

    private static int parseColor(String hex, int def) {
        try {
            String clean = hex.trim();
            if (clean.startsWith("0x") || clean.startsWith("0X")) clean = clean.substring(2);
            else if (clean.startsWith("#")) clean = clean.substring(1);
            return (int) Long.parseLong(clean, 16);
        } catch (Exception e) {
            return def;
        }
    }
}
