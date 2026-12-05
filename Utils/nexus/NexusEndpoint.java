package org.mage.proxy;

import mage.interfaces.MageClient;
import mage.remote.SessionImpl;
import mage.server.EmbeddedClientEndpoint;
import org.java_websocket.WebSocket;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Hosts the Nexus wire protocol in the XMage JVM; no Remoting client or separate process. */
public final class NexusEndpoint implements EmbeddedClientEndpoint {
    @Override
    public AutoCloseable start(int port, int remotingPort, Function<MageClient, SessionImpl> sessions) throws Exception {
        String origins = System.getProperty("xmage.nexus.origins", "http://localhost:5173,http://127.0.0.1:5173");
        if (origins.trim().isEmpty()) {
            throw new IllegalArgumentException("xmage.nexus.origins must name at least one browser origin");
        }
        Config config = Config.parse(new String[]{"--bind", "127.0.0.1", "--host", "127.0.0.1", "--port",
                Integer.toString(remotingPort), "--wsPort", Integer.toString(port), "--allowedOrigins", origins});
        CompletableFuture<Void> started = new CompletableFuture<>();
        Gateway gateway = new Gateway(config, sessions) {
            @Override
            boolean originAllowed(String origin) {
                return origin != null && config.getAllowedOrigins().contains(origin);
            }

            @Override
            public void onStart() {
                super.onStart();
                started.complete(null);
            }

            @Override
            public void onError(WebSocket conn, Exception error) {
                if (!started.completeExceptionally(error)) {
                    super.onError(conn, error);
                }
            }
        };
        DeckValidation.useServerCardDatabase();
        gateway.start();
        try {
            started.get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
            gateway.stop(1000);
            throw ex;
        }
        return () -> {
            try {
                for (ProxyClient session : gateway.getSessions()) {
                    session.shutdown();
                }
            } finally {
                gateway.stop(1000);
            }
        };
    }
}
