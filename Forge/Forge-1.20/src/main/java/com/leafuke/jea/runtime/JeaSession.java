package com.leafuke.jea.runtime;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.config.JeaConfig;
import com.leafuke.jea.incident.CreateNowBackupStrategy;
import com.leafuke.jea.incident.IncidentCoordinator;
import com.leafuke.jea.incident.IncidentNotifier;
import com.leafuke.jea.incident.IncidentSignal;
import com.leafuke.jea.incident.IncidentType;
import com.leafuke.jea.incident.PlayerDangerScanner;
import com.leafuke.jea.incident.ScoreboardTrigger;
import com.leafuke.jea.incident.evidence.IncidentEvidence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

public final class JeaSession implements AutoCloseable {
    private final MinecraftServer server;
    private final JeaConfig config;
    private final PlayerDangerScanner scanner;
    private final ScoreboardTrigger scoreboardTrigger;
    private final IncidentCoordinator coordinator;
    private final IncidentEvidence evidence;
    private boolean closed;

    public JeaSession(MinecraftServer server, JeaConfig config) {
        this.server = server;
        this.config = config;
        this.scanner = new PlayerDangerScanner(config.detectors);
        this.evidence = new IncidentEvidence(server);
        this.scoreboardTrigger = new ScoreboardTrigger();
        this.coordinator = new IncidentCoordinator(
                server,
                evidence.recording(new CreateNowBackupStrategy(config.backup), scanner::isStillActive),
                new IncidentNotifier(server),
                config.cooldownSeconds);
    }

    public void start() {
        JustEnoughAccidents.LOGGER.info(
                "JEA session enabled for '{}': mode={}, compression={} level={}",
                server.getWorldData().getLevelName(),
                config.backup.mode,
                config.backup.compressionMethod,
                config.backup.compressionLevel);
    }

    public void tick() {
        if (config.scoreboard.enabled && scoreboardTrigger.consume(server)) {
            coordinator.signal(IncidentSignal.global(IncidentType.SCOREBOARD));
        }
        scanner.scan(server, this::signal, evidence::sampled);
        coordinator.flush();
        evidence.tick();
    }

    public void signalTotem(ServerPlayer player) {
        if (config.detectors.totem.enabled && scanner.isEligible(player)) {
            coordinator.signal(IncidentSignal.player(IncidentType.TOTEM, player));
        }
    }

    private void signal(IncidentSignal signal) {
        if (!evidence.suppress(signal)) {
            coordinator.signal(signal);
        }
    }

    boolean isClosed() {
        return closed;
    }

    void afterStop() {
        evidence.afterStop();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        evidence.close();
        scanner.clear();
        coordinator.close();
    }
}
