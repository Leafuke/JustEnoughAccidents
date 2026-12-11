package com.leafuke.jea.runtime;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.config.JeaConfigManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

public final class JeaRuntime {
    private static final JeaSessions sessions = new JeaSessions();

    private JeaRuntime() {
    }

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTING.register(JeaRuntime::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(sessions::stopping);
        ServerLifecycleEvents.SERVER_STOPPED.register(sessions::stopped);
        ServerTickEvents.END_SERVER_TICK.register(JeaRuntime::tick);
    }

    public static void signalTotem(ServerPlayer player) {
        var current = sessions.active(player.level().getServer());
        if (current != null) {
            current.signalTotem(player);
        }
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
