package com.leafuke.jea.runtime;

import com.leafuke.jea.JustEnoughAccidents;
import com.leafuke.jea.anchor.SafeAnchorCoordinator;
import com.leafuke.jea.config.JeaConfigManager;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;

import java.util.UUID;

public final class JeaRuntime {
    private static final JeaSessions SESSIONS = new JeaSessions();

    private JeaRuntime() {
    }

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTING.register(JeaRuntime::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(SESSIONS::stopping);
        ServerLifecycleEvents.SERVER_STOPPED.register(SESSIONS::stopped);
        ServerTickEvents.END_SERVER_TICK.register(JeaRuntime::tick);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            var current = SESSIONS.active(server);
            if (current != null && canManageAnchors(handler.player.createCommandSourceStack())) {
                current.safeAnchorCoordinator().unconfirmedNoticeFor(handler.player.getUUID())
                        .ifPresent(record -> handler.player.sendSystemMessage(resolveHint(record)));
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) ->
                dispatcher.register(Commands.literal("jea")
                        .requires(PermissionPredicates.custom(JeaRuntime::canManageAnchors, false))
                        .then(Commands.literal("anchor")
                                .then(Commands.literal("status")
                                        .executes(context -> anchorStatus(context.getSource())))
                                .then(Commands.literal("resolve")
                                        .then(Commands.argument("record", UuidArgument.uuid())
                                                .executes(context -> resolveAnchor(context.getSource(),
                                                        UuidArgument.getUuid(context, "record"))))))));
    }

    public static void signalTotem(ServerPlayer player) {
        var current = SESSIONS.active(player.level().getServer());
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

        if (!result.config().enabled) {
            JustEnoughAccidents.LOGGER.info("JEA is disabled by configuration for this server session.");
            return;
        }

        SESSIONS.open(server, result.config());
    }

    private static void tick(MinecraftServer server) {
        var current = SESSIONS.active(server);
        if (current != null) {
            current.tick();
            var coordinator = current.safeAnchorCoordinator();
            if (coordinator.takeUnconfirmedNotice().isPresent()) {
                for (var player : server.getPlayerList().getPlayers()) {
                    if (canManageAnchors(player.createCommandSourceStack())) {
                        coordinator.unconfirmedNoticeFor(player.getUUID())
                                .ifPresent(record -> player.sendSystemMessage(resolveHint(record)));
                    }
                }
            }
        }
    }

    private static boolean canManageAnchors(PermissionContext context) {
        Object source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
        if (source instanceof CommandSourceStack stack) {
            return canManageAnchors(stack);
        }
        return context.get(PermissionContext.ENTITY) instanceof ServerPlayer player
                && canManageAnchors(player.createCommandSourceStack());
    }

    private static boolean canManageAnchors(CommandSourceStack source) {
        var server = source.getServer();
        if (server == null) {
            return false;
        }
        var player = source.getPlayer();
        var owner = server.getSingleplayerProfile();
        return player != null && owner != null && owner.id().equals(player.getUUID())
                || source.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
    }

    private static int anchorStatus(CommandSourceStack source) {
        var coordinator = commandCoordinator(source);
        if (coordinator == null) {
            source.sendFailure(anchorText("no_session"));
            return 0;
        }
        var status = coordinator.status();
        Component message = switch (status.state()) {
            case CHECKING_RECORD -> anchorText("checking_record");
            case WRITING -> anchorText("running", status.record().orElseThrow());
            case UNCONFIRMED -> status.record().map(JeaRuntime::resolveHint)
                    .orElseGet(() -> anchorText("storage_unavailable"));
            case IDLE -> anchorText(coordinator.enabled() ? "idle" : "disabled");
        };
        source.sendSuccess(() -> message, false);
        if (status.storageUnavailable() && status.record().isPresent()) {
            source.sendFailure(anchorText("storage_unavailable"));
        }
        return 1;
    }

    private static int resolveAnchor(CommandSourceStack source, UUID record) {
        var coordinator = commandCoordinator(source);
        if (coordinator == null) {
            source.sendFailure(anchorText("no_session"));
            return 0;
        }
        return coordinator.resolve(record, resolution -> reportResolution(source, record, resolution)) ? 1 : 0;
    }

    private static void reportResolution(CommandSourceStack source, UUID record,
                                         SafeAnchorCoordinator.Resolution resolution) {
        switch (resolution) {
            case CLEARED -> {
                source.sendSuccess(() -> anchorText("cleared", record), false);
                JustEnoughAccidents.LOGGER.info("{} resolved JEA safe anchor operation {}",
                        source.getTextName(), record);
            }
            case NO_MATCH -> source.sendFailure(anchorText("no_match", record));
            case ACTIVE -> source.sendFailure(anchorText("running", record));
            case STORAGE_UNAVAILABLE -> source.sendFailure(anchorText("storage_unavailable"));
        }
    }

    private static SafeAnchorCoordinator commandCoordinator(CommandSourceStack source) {
        if (!canManageAnchors(source)) {
            return null;
        }
        var current = SESSIONS.active(source.getServer());
        return current == null ? null : current.safeAnchorCoordinator();
    }

    private static Component resolveHint(UUID record) {
        return anchorText("unconfirmed", record, "/jea anchor status", "/jea anchor resolve " + record)
                .withStyle(ChatFormatting.YELLOW);
    }

    private static MutableComponent anchorText(String key, Object... args) {
        return Component.translatable("just_enough_accidents.anchor." + key, args);
    }
}
