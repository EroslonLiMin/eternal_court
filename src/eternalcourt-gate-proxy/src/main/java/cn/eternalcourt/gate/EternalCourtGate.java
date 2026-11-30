package cn.eternalcourt.gate;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import net.elytrium.limboapi.api.Limbo;
import net.elytrium.limboapi.api.LimboFactory;
import net.elytrium.limboapi.api.chunk.Dimension;
import net.elytrium.limboapi.api.chunk.VirtualWorld;
import net.elytrium.limboapi.api.event.LoginLimboRegisterEvent;
import net.elytrium.limboapi.api.player.GameMode;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class EternalCourtGate {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDir;

    private volatile GateConfig config;
    private AuthDatabase database;
    private CryptoUtil crypto;
    private ZoneMonitor zoneMonitor;
    private Limbo gateLimbo;

    private final Set<UUID> authenticatedSessions = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> ipLockouts = new ConcurrentHashMap<>();

    @Inject
    public EternalCourtGate(ProxyServer proxy, Logger logger, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDir = dataDir;
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
        try {
            this.config = GateConfig.load(dataDir);
            this.database = new AuthDatabase(config);
            this.crypto = new CryptoUtil();
            this.zoneMonitor = new ZoneMonitor(proxy, config);

            LimboFactory factory = (LimboFactory) proxy.getPluginManager()
                    .getPlugin("limboapi")
                    .flatMap(PluginContainer::getInstance)
                    .orElseThrow(() -> new IllegalStateException("LimboAPI is not loaded"));

            VirtualWorld voidWorld = factory.createVirtualWorld(Dimension.THE_END, 0.0, 100.0, 0.0, 0.0f, 0.0f);
            this.gateLimbo = factory.createLimbo(voidWorld)
                    .setName("EternalCourtGate")
                    .setGameMode(GameMode.ADVENTURE)
                    .setViewDistance(2)
                    .setSimulationDistance(2)
                    .setWorldTime(18000L)
                    .setShouldRejoin(false)
                    .setMaxSuppressPacketLength(8192);

            proxy.getChannelRegistrar().register(MinecraftChannelIdentifier.from(GateSessionHandler.CHANNEL));

            // Background zone health polling every 2s
            proxy.getScheduler().buildTask(this, () -> zoneMonitor.refreshReachability())
                    .repeat(2, TimeUnit.SECONDS)
                    .schedule();

            // Rotate RSA keypair every 15 minutes
            proxy.getScheduler().buildTask(this, () -> crypto.rotateKeyPair())
                    .delay(15, TimeUnit.MINUTES)
                    .repeat(15, TimeUnit.MINUTES)
                    .schedule();

            // Register admin reload command
            proxy.getCommandManager().register(
                    proxy.getCommandManager().metaBuilder("ecgate").build(),
                    (SimpleCommand) invocation -> {
                        if (!invocation.source().hasPermission("eternalcourt.gate.admin")) {
                            invocation.source().sendMessage(Component.text("无权限执行此指令。", NamedTextColor.RED));
                            return;
                        }
                        try {
                            this.config = GateConfig.load(dataDir);
                            this.zoneMonitor.updateConfig(this.config);
                            invocation.source().sendMessage(Component.text("[EternalCourtGate] 配置与分区列表已重载。", NamedTextColor.GREEN));
                        } catch (Exception e) {
                            invocation.source().sendMessage(Component.text("[EternalCourtGate] 重载失败: " + e.getMessage(), NamedTextColor.RED));
                        }
                    }
            );

            logger.info("[EternalCourtGate] Enabled cleanly! Zones configured: {}", config.zones.size());
        } catch (Exception e) {
            logger.error("[EternalCourtGate] Failed to initialize!", e);
        }
    }

    @Subscribe
    public void onLoginLimboRegister(LoginLimboRegisterEvent event) {
        if (gateLimbo == null) return;
        UUID uuid = event.getPlayer().getUniqueId();
        if (!authenticatedSessions.contains(uuid)) {
            event.addOnJoinCallback(() ->
                    gateLimbo.spawnPlayer(event.getPlayer(), new GateSessionHandler(this, event.getPlayer()))
            );
        }
    }

    @Subscribe
    public void onServerPreConnect(ServerPreConnectEvent event) {
        if (gateLimbo == null) return;
        var player = event.getPlayer();
        if (!authenticatedSessions.contains(player.getUniqueId())) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            return;
        }
        // Also enforce zone capacity / offline limits on in-game /server switches
        var targetOpt = event.getResult().getServer();
        if (targetOpt.isPresent() && !player.hasPermission("eternalcourt.gate.bypass")) {
            String targetId = targetOpt.get().getServerInfo().getName();
            boolean managedZone = config.zones.stream().anyMatch(z -> z.id().equals(targetId));
            if (managedZone && zoneMonitor.tryResolveEnterableServer(targetId).isEmpty()) {
                event.setResult(ServerPreConnectEvent.ServerResult.denied());
                player.sendMessage(Component.text("[永续王庭] 目标分区当前已爆满或维护中，无法切换进入。", NamedTextColor.RED));
            }
        }
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        authenticatedSessions.remove(event.getPlayer().getUniqueId());
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) {
        if (database != null) {
            database.close();
        }
    }

    public void markAuthenticated(UUID uuid) {
        authenticatedSessions.add(uuid);
    }

    public boolean isLockedOut(String ip) {
        Long until = ipLockouts.get(ip);
        if (until == null) return false;
        if (System.currentTimeMillis() > until) {
            ipLockouts.remove(ip);
            return false;
        }
        return true;
    }

    public void recordLockout(String ip) {
        ipLockouts.put(ip, System.currentTimeMillis() + (config.lockoutSeconds * 1000L));
    }

    public GateConfig getConfig() { return config; }
    public AuthDatabase getDatabase() { return database; }
    public CryptoUtil getCrypto() { return crypto; }
    public ZoneMonitor getZoneMonitor() { return zoneMonitor; }
    public Logger getLogger() { return logger; }
}
