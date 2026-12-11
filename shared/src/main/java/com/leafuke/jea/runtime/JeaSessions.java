package com.leafuke.jea.runtime;

import com.leafuke.jea.config.JeaConfig;
import net.minecraft.server.MinecraftServer;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** A stopping server keeps its evidence until its own final world save has completed. */
final class JeaSessions {
    private final ConcurrentMap<MinecraftServer, JeaSession> sessions = new ConcurrentHashMap<>();

    void open(MinecraftServer server, JeaConfig config) {
        sessions.computeIfAbsent(server, owner -> {
            var session = new JeaSession(owner, config);
            session.start();
            return session;
        });
    }

    JeaSession active(MinecraftServer server) {
        var session = server == null ? null : sessions.get(server);
        return session != null && !session.isClosed() ? session : null;
    }

    void stopping(MinecraftServer server) {
        var session = sessions.get(server);
        if (session != null) {
            session.close();
        }
    }

    void stopped(MinecraftServer server) {
        var session = sessions.remove(server);
        if (session != null) {
            session.close();
            session.afterStop();
        }
    }
}
