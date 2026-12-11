package com.leafuke.jea.runtime;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.config.JeaConfigManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

public final class JeaRuntime {
    private static final JeaSessions sessions = new JeaSessions();

    private JeaRuntime() {
    }

    public static void register(IEventBus modBus) {
        // Register to the game event bus (NeoForge events)
        NeoForge.EVENT_BUS.addListener(JeaRuntime::onServerStarting);
        NeoForge.EVENT_BUS.addListener(JeaRuntime::onServerStopping);
        NeoForge.EVENT_BUS.addListener(JeaRuntime::onServerStopped);
        NeoForge.EVENT_BUS.addListener(JeaRuntime::onServerTick);
    }

    public static void signalTotem(ServerPlayer player) {
        var current = sessions.active(player.level().getServer());
        if (current != null) {
            current.signalTotem(player);
        }
    }

    private static void onServerStarting(ServerStartingEvent event) {
        start(event.getServer());
    }

    private static void onServerStopping(ServerStoppingEvent event) {
        sessions.stopping(event.getServer());
    }

    private static void onServerStopped(ServerStoppedEvent event) {
        sessions.stopped(event.getServer());
    }

    private static void onServerTick(ServerTickEvent.Post event) {
        tick(event.getServer());
    }

    private static void start(MinecraftServer server) {
        var result = JeaConfigManager.load();
        if (!result.isSuccess()) {
            JustEnoughAccidents.LOGGER.error(
                    "JEA is disabled for this server session because its configuration is invalid: {}",
                    result.error());
            return;
        }

        if (server.isDedicatedServer()) {
            JustEnoughAccidents.LOGGER.warn(
                    "This JEA build only supports integrated servers; all detection and backup requests are disabled.");
            return;
        }

        if (!result.config().enabled) {
            JustEnoughAccidents.LOGGER.info("JEA is disabled by configuration for this server session.");
            return;
        }

        sessions.open(server, result.config());
    }

    private static void tick(MinecraftServer server) {
        var current = sessions.active(server);
        if (current != null) {
            current.tick();
        }
    }
}
