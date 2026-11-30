package cn.eternalcourt.gate;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.proxy.protocol.packet.PluginMessagePacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.elytrium.limboapi.api.Limbo;
import net.elytrium.limboapi.api.LimboSessionHandler;
import net.elytrium.limboapi.api.player.LimboPlayer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class GateSessionHandler implements LimboSessionHandler {
    public static final String CHANNEL = "eternalcourt:gate";
    private static final Gson GSON = new Gson();

    private final EternalCourtGate plugin;
    private final Player player;
    private final String nonce;
    private final AtomicBoolean clientModDetected = new AtomicBoolean(false);
    private final AtomicBoolean authenticating = new AtomicBoolean(false);
    private final AtomicBoolean completed = new AtomicBoolean(false);

    private volatile LimboPlayer limboPlayer;
    private volatile boolean registered;
    private volatile String lastZone = "";
    private volatile int failedAttempts = 0;

    private ScheduledFuture<?> syncTask;
    private ScheduledFuture<?> fallbackTask;
    private ScheduledFuture<?> timeoutTask;

    public GateSessionHandler(EternalCourtGate plugin, Player player) {
        this.plugin = plugin;
        this.player = player;
        this.nonce = plugin.getCrypto().generateNonce();
    }

    @Override
    public void onSpawn(Limbo server, LimboPlayer limboPlayer) {
        this.limboPlayer = limboPlayer;
        limboPlayer.disableFalling();

        GateConfig cfg = plugin.getConfig();
        timeoutTask = limboPlayer.getScheduledExecutor().schedule(() -> {
            if (!completed.get()) {
                player.disconnect(Component.text("[永续王庭] 登录超时，请重新连接服务器。", NamedTextColor.RED));
            }
        }, cfg.timeoutSeconds, TimeUnit.SECONDS);

        plugin.getDatabase().findAccount(player.getUsername()).whenComplete((opt, err) -> {
            if (completed.get()) return;
            if (err != null) {
                plugin.getLogger().error("Database lookup failed for {}", player.getUsername(), err);
                player.disconnect(Component.text("[永续王庭] 认证服务暂时不可用，请稍后重试。", NamedTextColor.RED));
                return;
            }
            this.registered = opt.isPresent();
            this.lastZone = opt.map(AuthDatabase.AccountRecord::lastZone).orElse("");

            sendInitPacket();

            syncTask = limboPlayer.getScheduledExecutor().scheduleAtFixedRate(
                    this::sendZoneSyncPacket, 3, 3, TimeUnit.SECONDS
            );

            if (cfg.allowFallbackChatLogin) {
                fallbackTask = limboPlayer.getScheduledExecutor().schedule(() -> {
                    if (!completed.get() && !clientModDetected.get()) {
                        sendFallbackChatPrompt();
                    }
                }, cfg.fallbackDelaySeconds, TimeUnit.SECONDS);
            }
        });
    }

    private void sendInitPacket() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "INIT");
        payload.put("protocol", 1);
        payload.put("username", player.getUsername());
        payload.put("registered", registered);
        payload.put("lastZone", lastZone);
        payload.put("publicKey", plugin.getCrypto().getPublicKeyBase64());
        payload.put("nonce", nonce);
        payload.put("zones", plugin.getZoneMonitor().getZoneViews());
        sendPacket(payload);
    }

    private void sendZoneSyncPacket() {
        if (completed.get()) return;
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "ZONE_SYNC");
        payload.put("zones", plugin.getZoneMonitor().getZoneViews());
        sendPacket(payload);
    }

    private void sendResult(boolean ok, String message) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "RESULT");
        payload.put("ok", ok);
        payload.put("message", message);
        payload.put("zones", plugin.getZoneMonitor().getZoneViews());
        sendPacket(payload);
    }

    private void sendPacket(Map<String, Object> payload) {
        LimboPlayer lp = this.limboPlayer;
        if (lp == null || completed.get()) return;
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        lp.writePacketAndFlush(new PluginMessagePacket(CHANNEL, Unpooled.wrappedBuffer(bytes)));
    }

    @Override
    public void onGeneric(Object packet) {
        if (!(packet instanceof PluginMessagePacket pm)) return;
        if (!CHANNEL.equals(pm.getChannel())) return;

        ByteBuf buf = pm.content().slice();
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        String raw = new String(bytes, StandardCharsets.UTF_8);

        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            String type = json.has("type") ? json.get("type").getAsString() : "";
            switch (type) {
                case "HELLO" -> clientModDetected.set(true);
                case "REFRESH" -> sendZoneSyncPacket();
                case "SUBMIT" -> handleModSubmit(json);
                default -> { /* ignore unknown */ }
            }
        } catch (Exception e) {
            plugin.getLogger().warn("Malformed gate packet from {}: {}", player.getUsername(), e.getMessage());
        }
    }

    private void handleModSubmit(JsonObject json) {
        clientModDetected.set(true);
        if (completed.get() || !authenticating.compareAndSet(false, true)) {
            return;
        }
        String targetZone = json.has("zoneId") ? json.get("zoneId").getAsString() : "";
        String encPayload = json.has("enc") ? json.get("enc").getAsString() : "";

        try {
            String decrypted = plugin.getCrypto().decryptPayload(encPayload);
            JsonObject inner = JsonParser.parseString(decrypted).getAsJsonObject();
            String recvNonce = inner.has("nonce") ? inner.get("nonce").getAsString() : "";
            String password = inner.has("password") ? inner.get("password").getAsString() : "";
            if (!nonce.equals(recvNonce)) {
                authenticating.set(false);
                sendResult(false, "安全校验过期，请重试。");
                return;
            }
            processAuthAndConnect(password, targetZone, true);
        } catch (Exception e) {
            authenticating.set(false);
            sendResult(false, "加密数据解析失败，请重新点击确认。");
        }
    }

    @Override
    public void onChat(String chat) {
        if (completed.get()) return;
        GateConfig cfg = plugin.getConfig();
        if (!cfg.allowFallbackChatLogin) return;
        String trimmed = chat.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        String[] parts = trimmed.split("\\s+");
        if (parts.length == 0) return;
        String cmd = parts[0].toLowerCase();
        if ((cmd.equals("login") || cmd.equals("l")) && registered) {
            if (parts.length < 2) {
                player.sendMessage(Component.text("[永续王庭] 用法: /login <密码> [区ID]", NamedTextColor.YELLOW));
                return;
            }
            if (!authenticating.compareAndSet(false, true)) return;
            String zoneId = parts.length >= 3 ? parts[2] : lastZone;
            processAuthAndConnect(parts[1], zoneId, false);
        } else if ((cmd.equals("register") || cmd.equals("reg")) && !registered) {
            if (parts.length < 3) {
                player.sendMessage(Component.text("[永续王庭] 用法: /register <密码> <确认密码> [区ID]", NamedTextColor.YELLOW));
                return;
            }
            if (!parts[1].equals(parts[2])) {
                player.sendMessage(Component.text("[永续王庭] 两次输入的密码不一致。", NamedTextColor.RED));
                return;
            }
            if (!authenticating.compareAndSet(false, true)) return;
            String zoneId = parts.length >= 4 ? parts[3] : "";
            processAuthAndConnect(parts[1], zoneId, false);
        } else {
            sendFallbackChatPrompt();
        }
    }

    private void processAuthAndConnect(String password, String requestedZoneId, boolean fromMod) {
        GateConfig cfg = plugin.getConfig();
        String ip = player.getRemoteAddress().getAddress().getHostAddress();

        if (plugin.isLockedOut(ip)) {
            authenticating.set(false);
            notifyFailure(fromMod, "尝试失败次数过多，请稍后再试。");
            return;
        }
        if (password == null || password.length() < cfg.minPasswordLength) {
            authenticating.set(false);
            notifyFailure(fromMod, "密码长度至少需要 " + cfg.minPasswordLength + " 位。");
            return;
        }
        if (password.length() > cfg.maxPasswordLength) {
            authenticating.set(false);
            notifyFailure(fromMod, "密码长度不能超过 " + cfg.maxPasswordLength + " 位。");
            return;
        }

        // Strict server-side admission check BEFORE touching DB write/transfer
        Optional<RegisteredServer> targetOpt = fromMod
                ? plugin.getZoneMonitor().tryResolveEnterableServer(requestedZoneId)
                : plugin.getZoneMonitor().findBestAvailableServer(requestedZoneId);

        if (targetOpt.isEmpty()) {
            authenticating.set(false);
            notifyFailure(fromMod, "所选分区当前已爆满或维护中，请选择其他空闲分区。");
            return;
        }
        RegisteredServer targetServer = targetOpt.get();
        String resolvedZoneId = targetServer.getServerInfo().getName();

        if (!registered) {
            plugin.getDatabase().registerAccount(player.getUsername(), player.getUniqueId(), password, resolvedZoneId, ip)
                    .whenComplete((ok, err) -> {
                        if (err != null || !Boolean.TRUE.equals(ok)) {
                            authenticating.set(false);
                            notifyFailure(fromMod, "注册失败（账号可能已被注册），请重试。");
                            return;
                        }
                        finishAndTransfer(targetServer, fromMod);
                    });
        } else {
            plugin.getDatabase().verifyAndTouchLogin(player.getUsername(), password, resolvedZoneId, ip)
                    .whenComplete((ok, err) -> {
                        if (err != null) {
                            authenticating.set(false);
                            notifyFailure(fromMod, "验证服务异常，请稍后重试。");
                            return;
                        }
                        if (!Boolean.TRUE.equals(ok)) {
                            failedAttempts++;
                            authenticating.set(false);
                            if (failedAttempts >= cfg.maxLoginAttempts) {
                                plugin.recordLockout(ip);
                                player.disconnect(Component.text("[永续王庭] 密码连续错误次数过多，请稍后重连。", NamedTextColor.RED));
                            } else {
                                int left = cfg.maxLoginAttempts - failedAttempts;
                                notifyFailure(fromMod, "密码错误，剩余尝试次数：" + left);
                            }
                            return;
                        }
                        finishAndTransfer(targetServer, fromMod);
                    });
        }
    }

    private void finishAndTransfer(RegisteredServer targetServer, boolean fromMod) {
        // Final server-side capacity re-check right before transfer
        String zoneId = targetServer.getServerInfo().getName();
        if (plugin.getZoneMonitor().tryResolveEnterableServer(zoneId).isEmpty()) {
            authenticating.set(false);
            notifyFailure(fromMod, "该分区刚刚达到人数上限，请重新选择其他分区。");
            return;
        }
        if (fromMod) {
            sendResult(true, "认证成功，正在进入分区...");
        } else {
            player.sendMessage(Component.text("[永续王庭] 认证成功，正在进入分区...", NamedTextColor.GREEN));
        }
        completed.set(true);
        cancelTasks();
        plugin.markAuthenticated(player.getUniqueId());
        LimboPlayer lp = this.limboPlayer;
        if (lp != null) {
            lp.disconnect(targetServer);
        }
    }

    private void notifyFailure(boolean fromMod, String msg) {
        if (fromMod) {
            sendResult(false, msg);
        } else {
            player.sendMessage(Component.text("[永续王庭] " + msg, NamedTextColor.RED));
        }
    }

    private void sendFallbackChatPrompt() {
        if (registered) {
            player.sendMessage(Component.text("[永续王庭] 未检测到专属登录界面，请输入 /login <密码> [zone-a|zone-b] 登录。", NamedTextColor.GOLD));
        } else {
            player.sendMessage(Component.text("[永续王庭] 未检测到专属登录界面，请输入 /register <密码> <确认密码> [zone-a|zone-b] 注册。", NamedTextColor.GOLD));
        }
    }

    @Override
    public void onDisconnect() {
        completed.set(true);
        cancelTasks();
    }

    private void cancelTasks() {
        if (syncTask != null) syncTask.cancel(false);
        if (fallbackTask != null) fallbackTask.cancel(false);
        if (timeoutTask != null) timeoutTask.cancel(false);
    }
}
