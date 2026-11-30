package cn.eternalcourt.gate;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class GateConfig {
    public final String dbHost;
    public final int dbPort;
    public final String dbName;
    public final String dbUser;
    public final String dbPassword;
    public final int dbMaxPoolSize;
    public final int dbMinIdle;

    public final int timeoutSeconds;
    public final int minPasswordLength;
    public final int maxPasswordLength;
    public final int maxLoginAttempts;
    public final int lockoutSeconds;
    public final boolean allowFallbackChatLogin;
    public final int fallbackDelaySeconds;

    public final int normalPercent;
    public final int busyPercent;
    public final int fullPercent;

    public final List<ZoneDef> zones;

    public record ZoneDef(String id, String name, int maxPlayers, boolean enabled) {}

    private GateConfig(Map<String, Object> root) {
        Map<String, Object> db = asMap(root.get("database"));
        this.dbHost = str(db.get("host"), "127.0.0.1");
        this.dbPort = num(db.get("port"), 3306);
        this.dbName = str(db.get("database"), "ec_auth");
        this.dbUser = str(db.get("username"), "ec_admin");
        this.dbPassword = str(db.get("password"), "");
        this.dbMaxPoolSize = num(db.get("max-pool-size"), 6);
        this.dbMinIdle = num(db.get("min-idle"), 2);

        Map<String, Object> auth = asMap(root.get("auth"));
        this.timeoutSeconds = num(auth.get("timeout-seconds"), 120);
        this.minPasswordLength = num(auth.get("min-password-length"), 4);
        this.maxPasswordLength = num(auth.get("max-password-length"), 64);
        this.maxLoginAttempts = num(auth.get("max-login-attempts"), 5);
        this.lockoutSeconds = num(auth.get("lockout-seconds"), 180);
        this.allowFallbackChatLogin = bool(auth.get("allow-fallback-chat-login"), true);
        this.fallbackDelaySeconds = num(auth.get("fallback-delay-seconds"), 3);

        Map<String, Object> th = asMap(root.get("load-thresholds"));
        this.normalPercent = num(th.get("normal-percent"), 50);
        this.busyPercent = num(th.get("busy-percent"), 80);
        this.fullPercent = num(th.get("full-percent"), 100);

        List<ZoneDef> parsedZones = new ArrayList<>();
        Object rawZones = root.get("zones");
        if (rawZones instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> zm = asMap(item);
                String id = str(zm.get("id"), "");
                if (!id.isEmpty()) {
                    parsedZones.add(new ZoneDef(
                            id,
                            str(zm.get("name"), id),
                            Math.max(1, num(zm.get("max-players"), 80)),
                            bool(zm.get("enabled"), true)
                    ));
                }
            }
        }
        this.zones = Collections.unmodifiableList(parsedZones);
    }

    public static GateConfig load(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        Path cfgPath = dataDir.resolve("config.yml");
        if (!Files.exists(cfgPath)) {
            try (InputStream in = GateConfig.class.getResourceAsStream("/config.yml")) {
                if (in != null) {
                    Files.copy(in, cfgPath);
                }
            }
        }
        Yaml yaml = new Yaml();
        try (InputStream in = Files.newInputStream(cfgPath)) {
            Object loaded = yaml.load(in);
            return new GateConfig(asMap(loaded));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Collections.emptyMap();
    }

    private static String str(Object obj, String def) {
        return obj == null ? def : String.valueOf(obj);
    }

    private static int num(Object obj, int def) {
        return obj instanceof Number n ? n.intValue() : def;
    }

    private static boolean bool(Object obj, boolean def) {
        return obj instanceof Boolean b ? b : def;
    }
}
