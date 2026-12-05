package mage.server;

import mage.interfaces.MageServer;
import mage.interfaces.callback.ClientCallback;
import mage.remote.SessionImpl;
import mage.server.managers.SessionManager;

import java.util.function.Consumer;

/** Calls the same authenticated server API as Remoting, without opening a socket. */
final class LocalClientTransport implements SessionImpl.LocalTransport {
    private final MageServer server;
    private final SessionManager sessions;

    LocalClientTransport(MageServer server, SessionManager sessions) {
        this.server = server;
        this.sessions = sessions;
    }

    @Override
    public MageServer server() {
        return server;
    }

    @Override
    public String open(Consumer<ClientCallback> callbacks) {
        return sessions.createLocalSession(callbacks);
    }

    @Override
    public void close(String sessionId, boolean keepMySessionActive) {
        sessions.disconnect(sessionId, keepMySessionActive ? DisconnectReason.DisconnectedByUserButKeepTables
                : DisconnectReason.DisconnectedByUser, true);
    }

    @Override
    public boolean isOpen(String sessionId) {
        return sessions.isValidSession(sessionId);
    }
}
