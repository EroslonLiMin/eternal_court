package cn.eternalcourt.gate;

import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class ZoneMonitor {
    public enum LoadStatus {
        IDLE("空闲", true),
        NORMAL("良好", true),
        BUSY("拥挤", true),
        FULL("爆满", false),
        OFFLINE("维护中", false);

        public final String label;
        public final boolean selectable;

        LoadStatus(String label, boolean selectable) {
            this.label = label;
            this.selectable = selectable;
        }
    }

    public record ZoneView(String id, String name, String status, String label, boolean selectable) {}

    private final ProxyServer proxy;
    private volatile GateConfig config;
    private final Map<String, Boolean> reachableMap = new ConcurrentHashMap<>();

    public ZoneMonitor(ProxyServer proxy, GateConfig config) {
        this.proxy = proxy;
        this.config = config;
        refreshReachability();
    }

    public void updateConfig(GateConfig newConfig) {
        this.config = newConfig;
        refreshReachability();
    }

    public void refreshReachability() {
        GateConfig cfg = this.config;
        for (GateConfig.ZoneDef def : cfg.zones) {
            if (!def.enabled()) {
                reachableMap.put(def.id(), false);
                continue;
            }
            Optional<RegisteredServer> srvOpt = proxy.getServer(def.id());
            if (srvOpt.isEmpty()) {
                reachableMap.put(def.id(), false);
                continue;
            }
            srvOpt.get().ping().orTimeout(1500, TimeUnit.MILLISECONDS).whenComplete((ping, err) -> {
                reachableMap.put(def.id(), err == null && ping != null);
            });
        }
    }

    public List<ZoneView> getZoneViews() {
        GateConfig cfg = this.config;
        List<ZoneView> views = new ArrayList<>(cfg.zones.size());
        for (GateConfig.ZoneDef def : cfg.zones) {
            LoadStatus status = evaluateStatus(cfg, def);
            views.add(new ZoneView(def.id(), def.name(), status.name(), status.label, status.selectable));
        }
        return views;
    }

    public Optional<RegisteredServer> tryResolveEnterableServer(String zoneId) {
        GateConfig cfg = this.config;
        for (GateConfig.ZoneDef def : cfg.zones) {
            if (def.id().equals(zoneId)) {
                LoadStatus status = evaluateStatus(cfg, def);
                if (!status.selectable) {
                    return Optional.empty();
                }
                return proxy.getServer(def.id());
            }
        }
        return Optional.empty();
    }

    public Optional<RegisteredServer> findBestAvailableServer(String preferredZoneId) {
        if (preferredZoneId != null && !preferredZoneId.isEmpty()) {
            Optional<RegisteredServer> pref = tryResolveEnterableServer(preferredZoneId);
            if (pref.isPresent()) return pref;
        }
        GateConfig cfg = this.config;
        for (GateConfig.ZoneDef def : cfg.zones) {
            if (evaluateStatus(cfg, def).selectable) {
                Optional<RegisteredServer> srv = proxy.getServer(def.id());
                if (srv.isPresent()) return srv;
            }
        }
        return Optional.empty();
    }

    private LoadStatus evaluateStatus(GateConfig cfg, GateConfig.ZoneDef def) {
        if (!def.enabled()) {
            return LoadStatus.OFFLINE;
        }
        Optional<RegisteredServer> srvOpt = proxy.getServer(def.id());
        if (srvOpt.isEmpty()) {
            return LoadStatus.OFFLINE;
        }
        boolean up = reachableMap.getOrDefault(def.id(), false);
        if (!up) {
            return LoadStatus.OFFLINE;
        }
        int online = srvOpt.get().getPlayersConnected().size();
        int max = Math.max(1, def.maxPlayers());
        double pct = (online * 100.0) / max;
        if (online >= max || pct >= cfg.fullPercent) {
            return LoadStatus.FULL;
        }
        if (pct >= cfg.busyPercent) {
            return LoadStatus.BUSY;
        }
        if (pct >= cfg.normalPercent) {
            return LoadStatus.NORMAL;
        }
        return LoadStatus.IDLE;
    }
}
