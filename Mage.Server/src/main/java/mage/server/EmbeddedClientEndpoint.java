package mage.server;

import mage.interfaces.MageClient;
import mage.remote.SessionImpl;

import java.util.function.Function;

/** An optional, in-process browser endpoint, discovered from the server classpath. */
public interface EmbeddedClientEndpoint {
    AutoCloseable start(int port, int remotingPort, Function<MageClient, SessionImpl> sessions) throws Exception;
}
